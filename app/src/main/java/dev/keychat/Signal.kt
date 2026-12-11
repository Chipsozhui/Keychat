package dev.keychat

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Транспорт без собственного сервера: публичные MQTT-брокеры (по WebSocket+TLS).
 * Пакеты уже зашифрованы end-to-end, брокер видит только «тему» (ваш ID) и случайные байты.
 * Приложение подключается сразу к нескольким брокерам и публикует во все — отказ одного не страшен,
 * дубликаты отбрасываются выше по стеку.
 */
class Signal(
    private val me: Crypto.Identity,
    private val urls: () -> List<String>,
    private val scope: CoroutineScope,
) {
    val connected = MutableStateFlow(false)
    var onPacket: (ByteArray) -> Unit = {}
    var onReady: () -> Unit = {}

    private val http = OkHttpClient.Builder().pingInterval(25, TimeUnit.SECONDS).build()
    private val brokers = java.util.concurrent.CopyOnWriteArrayList<Broker>()
    private val clientId = "kc-" + MessageDigest.getInstance("SHA-256").digest(me.sk)
        .take(8).joinToString("") { "%02x".format(it) }
    private val myTopic = topic(me.id)

    private fun topic(id: String) = "keychat/v1/$id"

    fun start() { rebuild() }

    /** Пересоздаёт соединения (после смены списка брокеров). */
    fun reconnect() { rebuild() }

    private fun rebuild() {
        brokers.forEach { it.stop() }
        brokers.clear()
        urls().forEach { brokers.add(Broker(it).also { b -> b.start() }) }
        connected.value = false
    }

    private fun refreshState() { connected.value = brokers.any { it.up } }

    /** true, если пакет ушёл хотя бы на один брокер. */
    fun send(toId: String, data: ByteArray): Boolean {
        var ok = false
        val pkt = publishPacket(topic(toId), data)
        for (b in brokers) if (b.up && b.ws?.send(pkt.toByteString()) == true) ok = true
        return ok
    }

    // ---- MQTT 3.1.1, минимальный набор: CONNECT / SUBSCRIBE / PUBLISH(QoS0) / PINGREQ ----
    private fun str(s: String): ByteArray { val b = s.toByteArray(); return byteArrayOf((b.size shr 8).toByte(), b.size.toByte()) + b }

    private fun packet(first: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(); out.write(first)
        var n = body.size
        do { var d = n % 128; n /= 128; if (n > 0) d = d or 0x80; out.write(d) } while (n > 0)
        out.write(body); return out.toByteArray()
    }

    private fun connectPacket() = packet(0x10,
        byteArrayOf(0, 4, 'M'.code.toByte(), 'Q'.code.toByte(), 'T'.code.toByte(), 'T'.code.toByte(), 4, 0x02, 0, 60) + str(clientId))

    private fun subscribePacket() = packet(0x82, byteArrayOf(0, 1) + str(myTopic) + byteArrayOf(0))
    private fun publishPacket(t: String, payload: ByteArray) = packet(0x30, str(t) + payload)
    private val pingPacket = byteArrayOf(0xC0.toByte(), 0)

    private inner class Broker(val url: String) {
        @Volatile var up = false
        @Volatile var ws: WebSocket? = null
        private var job: Job? = null
        private var buf = ByteArray(0)

        fun start() {
            job = scope.launch {
                var backoff = 1000L
                while (isActive) {
                    val done = CompletableDeferred<Unit>()
                    var ping: Job? = null
                    try {
                        buf = ByteArray(0)
                        val req = Request.Builder().url(url).header("Sec-WebSocket-Protocol", "mqtt").build()
                        ws = http.newWebSocket(req, object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send(connectPacket().toByteString())
                            }
                            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                try { feed(webSocket, bytes.toByteArray()) { backoff = 1000L } } catch (_: Exception) { webSocket.cancel() }
                            }
                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { done.complete(Unit) }
                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { done.complete(Unit) }
                        })
                        ping = launch { while (isActive) { delay(30_000); if (up) ws?.send(pingPacket.toByteString()) } }
                    } catch (_: Exception) { done.complete(Unit) }
                    done.await()
                    ping?.cancel()
                    up = false; ws = null; refreshState()
                    delay(backoff); backoff = (backoff * 2).coerceAtMost(60_000)
                }
            }
        }

        fun stop() { job?.cancel(); up = false; ws?.cancel(); ws = null }

        private fun feed(w: WebSocket, data: ByteArray, resetBackoff: () -> Unit) {
            buf += data
            while (buf.size >= 2) {
                var mult = 1; var rem = 0; var i = 1; var complete = false
                while (i < buf.size && i <= 4) {
                    val d = buf[i].toInt() and 0xff; rem += (d and 0x7f) * mult; mult *= 128; i++
                    if (d and 0x80 == 0) { complete = true; break }
                }
                if (!complete) return
                val total = i + rem
                if (buf.size < total) return
                val type = (buf[0].toInt() and 0xf0)
                val body = buf.copyOfRange(i, total)
                buf = buf.copyOfRange(total, buf.size)
                when (type) {
                    0x20 -> if (body.size >= 2 && body[1].toInt() == 0) w.send(subscribePacket().toByteString()) else w.cancel()
                    0x90 -> { up = true; resetBackoff(); refreshState(); onReady() }
                    0x30 -> {
                        val tl = ((body[0].toInt() and 0xff) shl 8) or (body[1].toInt() and 0xff)
                        onPacket(body.copyOfRange(2 + tl, body.size))
                    }
                }
            }
        }
    }
}
