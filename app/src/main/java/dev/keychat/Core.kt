package dev.keychat

import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.room.Room
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import org.webrtc.PeerConnection
import java.io.File
import java.util.UUID

class App : Application() {
    lateinit var core: Core
    override fun onCreate() {
        super.onCreate()
        core = Core(this)
        core.start()
    }
}

class Core(val app: Application) {
    data class Notice(val peer: String, val text: String)

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val prefs = app.getSharedPreferences("keychat", Context.MODE_PRIVATE)

    // Единственная «учётная запись»: ключевая пара, созданная при первом запуске. Хранится только в песочнице приложения.
    val identity: Crypto.Identity = run {
        val pk = prefs.getString("pk", null); val sk = prefs.getString("sk", null)
        if (pk != null && sk != null) {
            Crypto.Identity(Base64.decode(pk, Base64.NO_WRAP), Base64.decode(sk, Base64.NO_WRAP))
        } else {
            Crypto.generate().also {
                prefs.edit()
                    .putString("pk", Base64.encodeToString(it.pk, Base64.NO_WRAP))
                    .putString("sk", Base64.encodeToString(it.sk, Base64.NO_WRAP)).apply()
            }
        }
    }

    val dao = Room.databaseBuilder(app, Db::class.java, "keychat.db").build().dao()

    /** Список брокеров через запятую. По умолчанию — публичные. Можно указать свой (например, свой mosquitto). */
    var brokers: String
        get() = prefs.getString("brokers", BuildConfig.BROKERS)!!
        set(v) { prefs.edit().putString("brokers", v.trim().ifBlank { BuildConfig.BROKERS }).apply(); signal.reconnect() }

    fun iceServers(): List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
        // Публичный бесплатный TURN «на всякий случай» (медиа всё равно зашифровано DTLS-SRTP). Может не работать — замените на свой.
        PeerConnection.IceServer.builder("turn:openrelay.metered.ca:80").setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
        PeerConnection.IceServer.builder("turn:openrelay.metered.ca:443?transport=tcp").setUsername("openrelayproject").setPassword("openrelayproject").createIceServer(),
    )

    val signal = Signal(identity, { brokers.split(',').map { it.trim() }.filter { it.startsWith("wss://") } }, scope)
    val calls = CallManager(this)
    val inbox = MutableSharedFlow<Notice>(extraBufferCapacity = 32)
    val viewing = MutableStateFlow<String?>(null)

    private val imgDir get() = File(app.filesDir, "img").apply { mkdirs() }
    private val seen = LinkedHashSet<String>()                 // дедупликация: пакет приходит со всех брокеров
    private val backoff = HashMap<String, LongArray>()          // key -> [следующая попытка, интервал]
    private val lastReply = HashMap<String, Long>()
    private var helloJob: Job? = null

    fun start() {
        signal.onPacket = { onPacket(it) }
        signal.onReady = { scheduleHello() }
        signal.start()
        scope.launch { while (true) { delay(15_000); if (signal.connected.value) pollPending() } }
    }

    // ---------- отправка ----------
    fun sendJson(peer: String, j: JSONObject): Boolean {
        val pk = Ids.decode(peer) ?: return false
        return signal.send(peer, Crypto.pack(identity, pk, j.toString()))
    }

    private fun kind(peer: String, k: String) = sendJson(peer, JSONObject().put("k", k))

    private fun due(key: String, first: Long = 20_000, max: Long = 1_800_000): Boolean {
        val now = System.currentTimeMillis(); val b = backoff[key]
        if (b == null) { backoff[key] = longArrayOf(now + first, first * 2); return true }
        if (now < b[0]) return false
        b[0] = now + b[1]; b[1] = minOf(b[1] * 2, max); return true
    }

    private suspend fun store(m: Msg, preview: String) {
        dao.insert(m)
        dao.touch(m.peer, m.ts, preview, 0)
    }

    suspend fun sendText(peer: String, text: String) {
        if (dao.peer(peer)?.status != St.OK) return
        val m = Msg(UUID.randomUUID().toString(), peer, true, 0, text, null, System.currentTimeMillis(), 0)
        store(m, text); due("m:" + m.id); trySend(m)
    }

    suspend fun sendPhoto(peer: String, uri: Uri) = withContext(Dispatchers.IO) {
        if (dao.peer(peer)?.status != St.OK) return@withContext
        val bytes = try { Images.compress(app, uri) } catch (_: Exception) { return@withContext }
        val f = File(imgDir, UUID.randomUUID().toString() + ".jpg").also { it.writeBytes(bytes) }
        val m = Msg(UUID.randomUUID().toString(), peer, true, 1, "", f.absolutePath, System.currentTimeMillis(), 0)
        store(m, "📷 Фото"); due("m:" + m.id); trySend(m)
    }

    private fun trySend(m: Msg): Boolean {
        val j = JSONObject().put("id", m.id).put("ts", m.ts)
        if (m.kind == 0) j.put("k", "text").put("t", m.text)
        else {
            val f = File(m.imagePath ?: return false); if (!f.exists()) return false
            j.put("k", "photo").put("img", Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
        }
        return sendJson(m.peer, j)
    }

    /** Недоставленное лежит на телефоне отправителя; повторы с нарастающей паузой + мгновенно, когда собеседник «поздоровался». */
    private suspend fun pollPending() {
        dao.pending().filter { due("m:" + it.id) }.forEach { trySend(it) }
        dao.peersWith(St.OUT).filter { due("r:" + it.id) }.forEach { kind(it.id, "req") }
    }

    private suspend fun flushPending(peer: String) {
        dao.pending().filter { it.peer == peer }.forEach { backoff.remove("m:" + it.id); due("m:" + it.id); trySend(it) }
    }

    private fun scheduleHello() {
        helloJob?.cancel()
        helloJob = scope.launch {
            delay(1500)
            dao.peersWith(St.OK).forEach { kind(it.id, "hi") }
            dao.peersWith(St.OUT).forEach { kind(it.id, "req") }
        }
    }

    // ---------- контакты ----------
    /** Добавление чужого ID: собеседнику уходит запрос. Писать можно только после его подтверждения. */
    suspend fun addContact(id: String) {
        val p = dao.peer(id); val now = System.currentTimeMillis()
        when (p?.status) {
            St.OK, St.OUT -> {}
            St.IN -> accept(id)
            else -> {
                if (p == null) dao.addPeer(Peer(id, "", now, 0, "Запрос отправлен", St.OUT))
                else { dao.setStatus(id, St.OUT); dao.touch(id, now, "Запрос отправлен", 0) }
                backoff.remove("r:$id"); due("r:$id"); kind(id, "req")
            }
        }
    }

    suspend fun accept(id: String) {
        dao.setStatus(id, St.OK); dao.touch(id, System.currentTimeMillis(), "Контакт подтверждён", 0)
        kind(id, "acc"); kind(id, "hi")
    }

    suspend fun decline(id: String) { dao.setStatus(id, St.BLOCKED); kind(id, "dec") }

    /** Удаление контакта: собеседник больше не сможет писать (его пакеты отбрасываются). */
    suspend fun removeContact(id: String) {
        val st = dao.peer(id)?.status
        if (st == St.OK || st == St.OUT) kind(id, "del")
        deleteChat(id)
    }

    suspend fun deleteChat(peer: String) {
        dao.photos(peer).forEach { it.imagePath?.let { p -> File(p).delete() } }
        dao.deleteMessages(peer); dao.deletePeer(peer)
    }

    // ---------- приём ----------
    private fun onPacket(data: ByteArray) {
        if (data.size < 32) return
        val key = Base64.encodeToString(data.copyOfRange(0, 32), Base64.NO_WRAP)
        synchronized(seen) {
            if (!seen.add(key)) return
            if (seen.size > 500) seen.remove(seen.first())
        }
        scope.launch {
            try {
                val (spk, body) = Crypto.unpack(identity, data) ?: return@launch
                val from = Ids.encode(spk)
                if (from == identity.id) return@launch
                handle(from, JSONObject(body))
            } catch (_: Exception) { }
        }
    }

    private suspend fun reply(from: String, st: Int?, k: String) {
        val key = "$from:$k"; val now = System.currentTimeMillis()
        if (now - (lastReply[key] ?: 0) < 30_000) return
        lastReply[key] = now; kind(from, k)
    }

    private suspend fun handle(from: String, j: JSONObject) {
        val k = j.getString("k")
        val p = dao.peer(from); val st = p?.status; val now = System.currentTimeMillis()
        when (k) {
            "req" -> when (st) {
                null -> {
                    dao.addPeer(Peer(from, "", now, 1, "Хочет добавить вас в контакты", St.IN))
                    inbox.emit(Notice(from, "Запрос в контакты"))
                }
                St.OK -> kind(from, "acc")
                St.OUT, St.DECLINED, St.REMOVED -> accept(from)    // взаимный интерес: подтверждаем сразу
                St.BLOCKED -> reply(from, st, "dec")
                else -> {}
            }
            "acc" -> if (st == St.OUT || st == St.IN) {
                dao.setStatus(from, St.OK); dao.touch(from, now, "Контакт подтверждён", 0)
                flushPending(from)
            }
            "dec" -> when (st) {
                St.OUT -> { dao.setStatus(from, St.DECLINED); dao.touch(from, now, "Запрос отклонён", 0); dao.failPending(from) }
                St.OK -> { dao.setStatus(from, St.REMOVED); dao.touch(from, now, "Вас удалили из контактов", 0); dao.failPending(from) }
                else -> {}
            }
            "del" -> when (st) {
                St.OK -> { dao.setStatus(from, St.REMOVED); dao.touch(from, now, "Вас удалили из контактов", 0); dao.failPending(from); calls.dropFrom(from) }
                St.IN -> deleteChat(from)       // запрос отозван
                else -> {}
            }
            else -> {
                if (st != St.OK) {
                    // Не контакт: пакет отбрасывается. Даём знать отправителю (с ограничением частоты), но не на служебные.
                    if (k == "text" || k == "photo" || k == "hi" || k == "c_offer") {
                        when (st) { null, St.REMOVED, St.DECLINED -> reply(from, st, "del"); St.BLOCKED -> reply(from, st, "dec"); else -> {} }
                    }
                    return
                }
                when (k) {
                    "hi" -> { flushPending(from) }
                    "text", "photo" -> receive(from, j)
                    "ack" -> dao.delivered(j.getString("id"))
                    "c_offer", "c_answer", "c_ice", "c_end" -> calls.onSignal(from, j)
                }
            }
        }
    }

    private suspend fun receive(from: String, j: JSONObject) {
        val id = j.getString("id"); if (id.length > 64) return
        val photo = j.getString("k") == "photo"
        var path: String? = null
        if (photo) {
            val b64 = j.getString("img"); if (b64.length > 2_000_000) return
            val f = File(imgDir, UUID.randomUUID().toString() + ".jpg")   // имя файла — наше, не из сети
            withContext(Dispatchers.IO) { f.writeBytes(Base64.decode(b64, Base64.NO_WRAP)) }
            path = f.absolutePath
        }
        val now = System.currentTimeMillis()
        val text = if (photo) "" else j.optString("t").take(10_000)
        val fresh = dao.insert(Msg(id, from, false, if (photo) 1 else 0, text, path, now, 1)) != -1L
        sendJson(from, JSONObject().put("k", "ack").put("id", id))
        if (!fresh) { path?.let { File(it).delete() }; return }
        val viewingNow = viewing.value == from
        val preview = if (photo) "📷 Фото" else text
        dao.touch(from, now, preview, if (viewingNow) 0 else 1)
        if (!viewingNow) inbox.emit(Notice(from, preview))
    }

    fun logCall(peer: String, outgoing: Boolean, text: String, missed: Boolean) {
        scope.launch {
            val now = System.currentTimeMillis()
            dao.insert(Msg(UUID.randomUUID().toString(), peer, outgoing, 2, text, null, now, 1))
            dao.touch(peer, now, "📞 $text", if (missed && viewing.value != peer) 1 else 0)
            if (missed) inbox.emit(Notice(peer, "📞 $text"))
        }
    }
}
