package com.zxhhyj.starmusic.storage

/**
 * SHA-1 + HMAC-SHA1。
 *
 * COS 的签名算法规定用 SHA-1，所以这里必须有一份；它只用于**请求签名**，
 * 不碰密码学强度要求高的场景（密码走 PBKDF2，令牌走 HMAC-SHA256）。
 */
internal object Sha1 {

    fun digest(input: ByteArray): ByteArray {
        val h = intArrayOf(0x67452301, -0x10325477, -0x67452302, 0x10325476, -0x3c2d1e10)
        val bitLen = input.size.toLong() * 8
        val pad = (64 - ((input.size + 9) % 64)) % 64
        val msg = ByteArray(input.size + 1 + pad + 8)
        input.copyInto(msg)
        msg[input.size] = 0x80.toByte()
        for (i in 0 until 8) msg[msg.size - 1 - i] = ((bitLen ushr (8 * i)) and 0xFF).toByte()

        val w = IntArray(80)
        var off = 0
        while (off < msg.size) {
            for (i in 0 until 16) {
                w[i] = ((msg[off + i * 4].toInt() and 0xFF) shl 24) or
                        ((msg[off + i * 4 + 1].toInt() and 0xFF) shl 16) or
                        ((msg[off + i * 4 + 2].toInt() and 0xFF) shl 8) or
                        (msg[off + i * 4 + 3].toInt() and 0xFF)
            }
            for (i in 16 until 80) {
                val x = w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16]
                w[i] = (x shl 1) or (x ushr 31)
            }
            var a = h[0]; var b = h[1]; var c = h[2]; var d = h[3]; var e = h[4]
            for (i in 0 until 80) {
                val (f, k) = when {
                    i < 20 -> ((b and c) or (b.inv() and d)) to 0x5A827999
                    i < 40 -> (b xor c xor d) to 0x6ED9EBA1
                    i < 60 -> ((b and c) or (b and d) or (c and d)) to -0x70e44324
                    else -> (b xor c xor d) to -0x359d3e2a
                }
                val temp = ((a shl 5) or (a ushr 27)) + f + e + k + w[i]
                e = d; d = c; c = (b shl 30) or (b ushr 2); b = a; a = temp
            }
            h[0] += a; h[1] += b; h[2] += c; h[3] += d; h[4] += e
            off += 64
        }

        val out = ByteArray(20)
        for (i in 0 until 5) {
            out[i * 4] = (h[i] ushr 24).toByte()
            out[i * 4 + 1] = (h[i] ushr 16).toByte()
            out[i * 4 + 2] = (h[i] ushr 8).toByte()
            out[i * 4 + 3] = h[i].toByte()
        }
        return out
    }

    fun hmac(key: ByteArray, message: ByteArray): ByteArray {
        val block = ByteArray(64)
        (if (key.size > 64) digest(key) else key).copyInto(block)

        val inner = ByteArray(64 + message.size)
        for (i in 0 until 64) inner[i] = (block[i].toInt() xor 0x36).toByte()
        message.copyInto(inner, 64)

        val outer = ByteArray(64 + 20)
        for (i in 0 until 64) outer[i] = (block[i].toInt() xor 0x5c).toByte()
        digest(inner).copyInto(outer, 64)

        return digest(outer)
    }
}

internal fun hexSha1(bytes: ByteArray): String = bytes.joinToString("") {
    val v = it.toInt() and 0xFF
    "0123456789abcdef"[(v shr 4)] .toString() + "0123456789abcdef"[(v and 0x0F)]
}

internal fun hmacSha1Hex(key: ByteArray, message: ByteArray): String = hexSha1(Sha1.hmac(key, message))
