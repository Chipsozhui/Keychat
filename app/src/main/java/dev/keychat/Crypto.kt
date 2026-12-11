package dev.keychat

import com.goterl.lazysodium.LazySodiumAndroid
import com.goterl.lazysodium.SodiumAndroid

/** ID = публичный ключ Ed25519 в base32 (52 символа). Знать ID = мочь писать и звонить. */
object Ids {
    private const val A = "abcdefghijklmnopqrstuvwxyz234567"

    fun encode(b: ByteArray): String {
        val sb = StringBuilder(); var buf = 0; var bits = 0
        for (x in b) {
            buf = (buf shl 8) or (x.toInt() and 0xff); bits += 8
            while (bits >= 5) { sb.append(A[(buf shr (bits - 5)) and 31]); bits -= 5 }
            buf = buf and ((1 shl bits) - 1)
        }
        if (bits > 0) sb.append(A[(buf shl (5 - bits)) and 31])
        return sb.toString()
    }

    /** Возвращает 32 байта ключа или null, если ID некорректен. */
    fun decode(s: String): ByteArray? {
        if (s.length != 52) return null
        val out = ArrayList<Byte>(); var buf = 0; var bits = 0
        for (c in s) {
            val v = A.indexOf(c); if (v < 0) return null
            buf = (buf shl 5) or v; bits += 5
            if (bits >= 8) { out.add(((buf shr (bits - 8)) and 0xff).toByte()); bits -= 8 }
            buf = buf and ((1 shl bits) - 1)
        }
        val key = out.take(32).toByteArray()
        return if (encode(key) == s) key else null
    }

    fun normalize(s: String) = s.lowercase().filter { it in A }

    private val pattern = Regex("(?:[a-z2-7]{4}-){12}[a-z2-7]{4}")
    /** Достаёт ID из любого вставленного текста («Мой ID: xxxx-xxxx-…»). */
    fun extract(text: String): String? {
        val t = text.lowercase()
        pattern.find(t)?.let { m -> normalize(m.value).takeIf { decode(it) != null }?.let { return it } }
        return normalize(t).takeIf { decode(it) != null }
    }
    fun pretty(id: String) = id.chunked(4).joinToString("-")
    fun short(id: String) = id.take(6) + "…" + id.takeLast(4)
}

object Crypto {
    private val sodium = LazySodiumAndroid(SodiumAndroid())
    private const val SEAL = 48

    class Identity(val pk: ByteArray, val sk: ByteArray) { val id: String = Ids.encode(pk) }

    fun generate(): Identity {
        val pk = ByteArray(32); val sk = ByteArray(64)
        check(sodium.cryptoSignKeypair(pk, sk)) { "keygen failed" }
        return Identity(pk, sk)
    }

    fun sign(msg: ByteArray, sk: ByteArray): ByteArray {
        val sig = ByteArray(64)
        check(sodium.cryptoSignDetached(sig, msg, msg.size.toLong(), sk))
        return sig
    }

    private fun verify(sig: ByteArray, msg: ByteArray, pk: ByteArray) =
        sodium.cryptoSignVerifyDetached(sig, msg, msg.size, pk)

    /** Шифрует для получателя (sealed box) и подписывает отправителем: [pk(32) | sig(64) | json]. */
    fun pack(me: Identity, toPk: ByteArray, json: String): ByteArray {
        val body = json.toByteArray()
        val sig = sign(toPk + body, me.sk)
        val plain = me.pk + sig + body
        val cpk = ByteArray(32)
        check(sodium.convertPublicKeyEd25519ToCurve25519(cpk, toPk))
        val out = ByteArray(plain.size + SEAL)
        check(sodium.cryptoBoxSeal(out, plain, plain.size.toLong(), cpk))
        return out
    }

    /** Расшифровывает и проверяет подпись. Возвращает (ключ отправителя, json) или null. */
    fun unpack(me: Identity, data: ByteArray): Pair<ByteArray, String>? {
        if (data.size < SEAL + 96) return null
        val cpk = ByteArray(32); val csk = ByteArray(32)
        if (!sodium.convertPublicKeyEd25519ToCurve25519(cpk, me.pk)) return null
        if (!sodium.convertSecretKeyEd25519ToCurve25519(csk, me.sk)) return null
        val plain = ByteArray(data.size - SEAL)
        if (!sodium.cryptoBoxSealOpen(plain, data, data.size.toLong(), cpk, csk)) return null
        if (plain.size < 96) return null
        val spk = plain.copyOfRange(0, 32)
        val sig = plain.copyOfRange(32, 96)
        val body = plain.copyOfRange(96, plain.size)
        if (!verify(sig, me.pk + body, spk)) return null
        return spk to String(body)
    }
}
