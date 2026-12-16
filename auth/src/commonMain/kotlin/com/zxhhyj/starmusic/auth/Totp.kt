package com.zxhhyj.starmusic.auth

/**
 * SHA-1（RFC 3174）。纯 Kotlin 实现，只为 TOTP 的 HMAC-SHA1 服务。
 *
 * 不用于任何密码或口令摘要——密码走 Argon2id，令牌摘要走 SHA-256。
 */
internal object Sha1 {
    fun digest(input: ByteArray): ByteArray {
        var h0 = 0x67452301
        var h1 = 0xEFCDAB89.toInt()
        var h2 = 0x98BADCFE.toInt()
        var h3 = 0x10325476
        var h4 = 0xC3D2E1F0.toInt()

        val bitLen = input.size.toLong() * 8
        val pad = (64 - ((input.size + 9) % 64)) % 64
        val msg = ByteArray(input.size + 1 + pad + 8)
        input.copyInto(msg)
        msg[input.size] = 0x80.toByte()
        for (i in 0 until 8) {
            msg[msg.size - 1 - i] = ((bitLen ushr (8 * i)) and 0xFF).toByte()
        }

        val w = IntArray(80)
        var off = 0
        while (off < msg.size) {
            for (i in 0 until 16) {
                val p = off + i * 4
                w[i] = ((msg[p].toInt() and 0xFF) shl 24) or
                    ((msg[p + 1].toInt() and 0xFF) shl 16) or
                    ((msg[p + 2].toInt() and 0xFF) shl 8) or
                    (msg[p + 3].toInt() and 0xFF)
            }
            for (i in 16 until 80) {
                w[i] = (w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]).rotateLeft(1)
            }
            var a = h0
            var b = h1
            var c = h2
            var d = h3
            var e = h4
            for (i in 0 until 80) {
                val f: Int
                val k: Int
                when {
                    i < 20 -> { f = (b and c) or (b.inv() and d); k = 0x5A827999 }
                    i < 40 -> { f = b xor c xor d; k = 0x6ED9EBA1 }
                    i < 60 -> { f = (b and c) or (b and d) or (c and d); k = 0x8F1BBCDC.toInt() }
                    else -> { f = b xor c xor d; k = 0xCA62C1D6.toInt() }
                }
                val temp = a.rotateLeft(5) + f + e + k + w[i]
                e = d
                d = c
                c = b.rotateLeft(30)
                b = a
                a = temp
            }
            h0 += a
            h1 += b
            h2 += c
            h3 += d
            h4 += e
            off += 64
        }

        val out = ByteArray(20)
        val hs = intArrayOf(h0, h1, h2, h3, h4)
        for (i in 0 until 5) {
            for (j in 0 until 4) {
                out[i * 4 + j] = (hs[i] ushr (24 - 8 * j)).toByte()
            }
        }
        return out
    }
}

object HmacSha1 {
    private const val BLOCK_SIZE = 64

    fun compute(key: ByteArray, message: ByteArray): ByteArray {
        val k = if (key.size > BLOCK_SIZE) Sha1.digest(key) else key
        val block = ByteArray(BLOCK_SIZE)
        k.copyInto(block)

        val inner = ByteArray(BLOCK_SIZE + message.size)
        for (i in 0 until BLOCK_SIZE) inner[i] = (block[i].toInt() xor 0x36).toByte()
        message.copyInto(inner, BLOCK_SIZE)

        val outer = ByteArray(BLOCK_SIZE + 20)
        for (i in 0 until BLOCK_SIZE) outer[i] = (block[i].toInt() xor 0x5c).toByte()
        Sha1.digest(inner).copyInto(outer, BLOCK_SIZE)

        return Sha1.digest(outer)
    }
}

/** RFC 4648 Base32（无 padding），TOTP 密钥的通用文本编码。 */
object Base32 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    fun encode(bytes: ByteArray): String = buildString {
        var buffer = 0
        var bits = 0
        for (b in bytes) {
            buffer = (buffer shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                append(ALPHABET[(buffer ushr bits) and 0x1F])
            }
        }
        if (bits > 0) append(ALPHABET[(buffer shl (5 - bits)) and 0x1F])
    }

    fun decode(text: String): ByteArray? {
        val clean = text.trim().trimEnd('=').replace(" ", "").uppercase()
        if (clean.isEmpty()) return null
        val out = ArrayList<Byte>()
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val value = ALPHABET.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out += ((buffer ushr bits) and 0xFF).toByte()
            }
        }
        // 剩余位必须全为 0，否则说明输入被截断或不是合法编码。
        if (bits > 0 && (buffer and ((1 shl bits) - 1)) != 0) return null
        return out.toByteArray()
    }
}

/** TOTP（RFC 6238），SHA-1、6 位、30 秒步长。 */
object Totp {
    const val ISSUER: String = "Star Music"
    const val PERIOD_SECONDS: Long = 30
    const val DIGITS: Int = 6

    fun generateSecret(random: RandomSource): String = Base32.encode(random.bytes(20))

    fun code(secret: String, timeMillis: Long, stepOffset: Long = 0): String {
        val key = Base32.decode(secret) ?: error("invalid TOTP secret")
        val step = timeMillis / 1000 / PERIOD_SECONDS + stepOffset
        val message = ByteArray(8) { i -> ((step ushr (8 * (7 - i))) and 0xFF).toByte() }
        val hash = HmacSha1.compute(key, message)
        val offset = hash[hash.size - 1].toInt() and 0x0F
        val binary = ((hash[offset].toInt() and 0x7F).toLong() shl 24) or
            ((hash[offset + 1].toInt() and 0xFF).toLong() shl 16) or
            ((hash[offset + 2].toInt() and 0xFF).toLong() shl 8) or
            (hash[offset + 3].toInt() and 0xFF).toLong()
        var modulo = 1L
        repeat(DIGITS) { modulo *= 10 }
        return (binary % modulo).toString().padStart(DIGITS, '0')
    }

    /** 允许前后各一个时间窗口，容忍客户端与服务器的轻微时钟偏差。 */
    fun verify(secret: String, code: String, timeMillis: Long, window: Long = 1): Boolean {
        val candidate = code.trim()
        if (candidate.length != DIGITS || candidate.any { !it.isDigit() }) return false
        val expected = candidate.encodeToByteArray()
        for (offset in -window..window) {
            val actual = code(secret, timeMillis, offset).encodeToByteArray()
            if (constantTimeEquals(expected, actual)) return true
        }
        return false
    }

    fun otpauthUri(accountEmail: String, secret: String): String {
        val label = urlEncode(ISSUER) + ":" + urlEncode(accountEmail)
        return "otpauth://totp/$label?secret=$secret&issuer=${urlEncode(ISSUER)}" +
            "&algorithm=SHA1&digits=$DIGITS&period=$PERIOD_SECONDS"
    }

    private fun urlEncode(value: String): String = buildString {
        val hex = "0123456789ABCDEF"
        value.encodeToByteArray().forEach { byte ->
            val code = byte.toInt() and 0xFF
            val char = code.toChar()
            if (char in 'a'..'z' || char in 'A'..'Z' || char in '0'..'9' || char in "-._~") {
                append(char)
            } else {
                append('%').append(hex[code shr 4]).append(hex[code and 0x0F])
            }
        }
    }
}
