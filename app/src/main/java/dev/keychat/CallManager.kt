package dev.keychat

import android.content.Context
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.webrtc.*
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID
import java.util.concurrent.Executors

/** Только аудио, только 1-на-1. Сигналинг идёт теми же зашифрованными пакетами, что и сообщения. */
class CallManager(private val core: Core) {
    enum class Phase { OUT_RINGING, IN_RINGING, CONNECTING, ACTIVE }
    data class Ui(
        val peer: String, val callId: String, val outgoing: Boolean, val phase: Phase,
        val muted: Boolean = false, val speaker: Boolean = false, val startedAt: Long = 0,
    )

    val state = MutableStateFlow<Ui?>(null)

    private val ctx = core.app
    private val cs = CoroutineScope(SupervisorJob() + Executors.newSingleThreadExecutor().asCoroutineDispatcher())
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var factory: PeerConnectionFactory? = null
    private var pc: PeerConnection? = null
    private var source: AudioSource? = null
    private var track: AudioTrack? = null
    private var offerSdp: String? = null
    private val iceBuf = mutableListOf<IceCandidate>()
    private var timeout: Job? = null
    private var ringtone: Ringtone? = null
    private var resend: Job? = null

    private fun post(b: () -> Unit) { cs.launch { b() } }

    private fun factory(): PeerConnectionFactory = factory ?: run {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions())
        val adm = JavaAudioDeviceModule.builder(ctx).createAudioDeviceModule()
        PeerConnectionFactory.builder().setAudioDeviceModule(adm).createPeerConnectionFactory().also { factory = it }
    }

    private open class Obs : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState) {}
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(b: Boolean) {}
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) {}
        override fun onIceCandidate(c: IceCandidate) {}
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) {}
        override fun onAddStream(s: MediaStream) {}
        override fun onRemoveStream(s: MediaStream) {}
        override fun onDataChannel(d: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private open class Sdp(val onFail: (String) -> Unit) : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(e: String?) = onFail(e ?: "create")
        override fun onSetFailure(e: String?) = onFail(e ?: "set")
    }

    private fun fail(@Suppress("UNUSED_PARAMETER") msg: String) = post { finish("fail") }

    private fun createPc(cid: String, peer: String): PeerConnection {
        val f = factory()
        val cfg = PeerConnection.RTCConfiguration(core.iceServers()).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        val p = f.createPeerConnection(cfg, object : Obs() {
            override fun onIceCandidate(c: IceCandidate) = post {
                if (state.value?.callId == cid)
                    core.sendJson(peer, JSONObject().put("k", "c_ice").put("cid", cid)
                        .put("mid", c.sdpMid).put("idx", c.sdpMLineIndex).put("c", c.sdp))
            }
            override fun onConnectionChange(s: PeerConnection.PeerConnectionState) = post {
                if (state.value?.callId != cid) return@post
                when (s) {
                    PeerConnection.PeerConnectionState.CONNECTED -> setActive()
                    PeerConnection.PeerConnectionState.FAILED -> finish("fail")
                    PeerConnection.PeerConnectionState.CLOSED -> finish("remote")
                    else -> {}
                }
            }
        })!!
        source = f.createAudioSource(MediaConstraints())
        track = f.createAudioTrack("a0", source)
        p.addTrack(track, listOf("s0"))
        pc = p
        return p
    }

    private fun setActive() {
        val ui = state.value ?: return
        if (ui.phase == Phase.ACTIVE) return
        timeout?.cancel()
        state.value = ui.copy(phase = Phase.ACTIVE, startedAt = System.currentTimeMillis())
    }

    // ---------- исходящий ----------
    fun start(peer: String) = post {
        if (state.value != null) return@post
        val cid = UUID.randomUUID().toString()
        state.value = Ui(peer, cid, true, Phase.OUT_RINGING)
        audioOn()
        val p = createPc(cid, peer)
        p.createOffer(object : Sdp(::fail) {
            override fun onCreateSuccess(d: SessionDescription) {
                p.setLocalDescription(object : Sdp(::fail) {
                    override fun onSetSuccess() = post {
                        val offer = JSONObject().put("k", "c_offer").put("cid", cid).put("sdp", d.description)
                        if (!core.sendJson(peer, offer)) { finish("offline"); return@post }
                        // публичные брокеры доставляют «как получится»: повторяем offer, пока не ответили
                        resend?.cancel()
                        resend = cs.launch {
                            repeat(9) {
                                delay(4000)
                                if (state.value?.callId == cid && state.value?.phase == Phase.OUT_RINGING) core.sendJson(peer, offer) else return@launch
                            }
                        }
                    }
                }, d)
            }
        }, MediaConstraints())
        armTimeout()
    }

    // ---------- входящий ----------
    fun onSignal(from: String, j: JSONObject) = post {
        val cid = j.optString("cid")
        val ui = state.value
        when (j.getString("k")) {
            "c_offer" -> {
                if (ui != null) {
                    if (ui.callId != cid) core.sendJson(from, JSONObject().put("k", "c_end").put("cid", cid).put("r", "busy"))
                    return@post
                }
                offerSdp = j.getString("sdp"); iceBuf.clear()
                state.value = Ui(from, cid, false, Phase.IN_RINGING)
                startRing(); armTimeout()
            }
            "c_answer" -> if (ui != null && ui.callId == cid && ui.peer == from && ui.outgoing && ui.phase == Phase.OUT_RINGING) {
                timeout?.cancel()
                state.value = ui.copy(phase = Phase.CONNECTING)
                val p = pc ?: return@post
                p.setRemoteDescription(object : Sdp(::fail) {
                    override fun onSetSuccess() = post { flushIce(p) }
                }, SessionDescription(SessionDescription.Type.ANSWER, j.getString("sdp")))
            }
            "c_ice" -> if (ui != null && ui.callId == cid && ui.peer == from) {
                val c = IceCandidate(j.getString("mid"), j.getInt("idx"), j.getString("c"))
                val p = pc
                if (p != null && p.remoteDescription != null) p.addIceCandidate(c) else iceBuf.add(c)
            }
            "c_end" -> if (ui != null && ui.callId == cid && ui.peer == from)
                finish(if (j.optString("r") == "busy") "busy" else "remote")
        }
    }

    fun accept() = post {
        val ui = state.value ?: return@post
        if (ui.phase != Phase.IN_RINGING) return@post
        stopRing(); timeout?.cancel(); audioOn()
        state.value = ui.copy(phase = Phase.CONNECTING)
        val p = createPc(ui.callId, ui.peer)
        p.setRemoteDescription(object : Sdp(::fail) {
            override fun onSetSuccess() = post {
                flushIce(p)
                p.createAnswer(object : Sdp(::fail) {
                    override fun onCreateSuccess(d: SessionDescription) {
                        p.setLocalDescription(object : Sdp(::fail) {
                            override fun onSetSuccess() = post {
                                core.sendJson(ui.peer, JSONObject().put("k", "c_answer").put("cid", ui.callId).put("sdp", d.description))
                            }
                        }, d)
                    }
                }, MediaConstraints())
            }
        }, SessionDescription(SessionDescription.Type.OFFER, offerSdp))
        armTimeout(30)   // ждём установки соединения
    }

    fun decline() = post { finish("local") }
    fun hangup() = post { finish("local") }
    /** Контакт удалил нас — обрываем звонок с ним. */
    fun dropFrom(peer: String) = post { if (state.value?.peer == peer) finish("remote") }

    fun toggleMute() = post {
        val ui = state.value ?: return@post
        track?.setEnabled(ui.muted)           // было «выключен» → включаем
        state.value = ui.copy(muted = !ui.muted)
    }

    fun toggleSpeaker() = post {
        val ui = state.value ?: return@post
        @Suppress("DEPRECATION") audio.isSpeakerphoneOn = !ui.speaker
        state.value = ui.copy(speaker = !ui.speaker)
    }

    // ---------- внутреннее ----------
    private fun flushIce(p: PeerConnection) { iceBuf.forEach { p.addIceCandidate(it) }; iceBuf.clear() }

    private fun armTimeout(sec: Long = 45) {
        timeout?.cancel()
        timeout = cs.launch { delay(sec * 1000); finish("timeout") }
    }

    private fun audioOn() { audio.mode = AudioManager.MODE_IN_COMMUNICATION }
    private fun audioOff() {
        @Suppress("DEPRECATION") audio.isSpeakerphoneOn = false
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun startRing() {
        try {
            ringtone = RingtoneManager.getRingtone(ctx, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE))
                ?.also { it.isLooping = true; it.play() }
        } catch (_: Exception) { }
    }
    private fun stopRing() { ringtone?.stop(); ringtone = null }

    private fun finish(reason: String) {
        val ui = state.value ?: return
        if (reason == "local" || reason == "timeout" || reason == "fail")
            core.sendJson(ui.peer, JSONObject().put("k", "c_end").put("cid", ui.callId))
        timeout?.cancel(); resend?.cancel(); stopRing()
        pc?.close(); pc = null
        track?.dispose(); track = null
        source?.dispose(); source = null
        offerSdp = null; iceBuf.clear()
        audioOff()

        val out = ui.outgoing
        val dur = if (ui.startedAt > 0) (System.currentTimeMillis() - ui.startedAt) / 1000 else -1
        val missed = !out && dur < 0 && ui.phase == Phase.IN_RINGING && reason != "local"
        val text = when {
            dur >= 0 -> "Звонок · %d:%02d".format(dur / 60, dur % 60)
            ui.phase == Phase.IN_RINGING -> if (reason == "local") "Отклонённый звонок" else "Пропущенный звонок"
            reason == "offline" -> "Нет подключения к интернету"
            reason == "busy" -> "Абонент занят"
            reason == "fail" -> "Звонок не удался"
            !out -> "Пропущенный звонок"
            reason == "local" -> "Звонок отменён"
            reason == "timeout" -> "Нет ответа"
            else -> "Звонок отклонён"
        }
        core.logCall(ui.peer, out, text, missed || (!out && dur < 0 && reason == "timeout"))
        state.value = null
    }
}
