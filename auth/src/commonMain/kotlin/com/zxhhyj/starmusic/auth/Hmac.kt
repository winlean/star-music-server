package com.zxhhyj.starmusic.auth

/**
 * HMAC-SHA256（RFC 2104），建在 [Sha256] 上。
 *
 * 为什么自己实现：Native 上没有现成的 crypto 依赖，而 PBKDF2 与腾讯云 API 签名都只需要
 * 这一个原语。正确性由 RFC 4231 测试向量保证。
 */
public object Hmac {

    private const val BLOCK_SIZE = 64

    public fun sha256(key: ByteArray, message: ByteArray): ByteArray {
        val k = if (key.size > BLOCK_SIZE) Sha256.digest(key) else key
        val block = ByteArray(BLOCK_SIZE)
        k.copyInto(block)

        val inner = ByteArray(BLOCK_SIZE + message.size)
        for (i in 0 until BLOCK_SIZE) inner[i] = (block[i].toInt() xor 0x36).toByte()
        message.copyInto(inner, BLOCK_SIZE)

        val outer = ByteArray(BLOCK_SIZE + 32)
        for (i in 0 until BLOCK_SIZE) outer[i] = (block[i].toInt() xor 0x5c).toByte()
        Sha256.digest(inner).copyInto(outer, BLOCK_SIZE)

        return Sha256.digest(outer)
    }
}

/** 小写十六进制。日志与测试用。 */
public fun ByteArray.toHexLower(): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        out.append(digits[v ushr 4]).append(digits[v and 0x0F])
    }
    return out.toString()
}

/** 常量时间比较：长度不同直接 false，但不再提前返回其它差异。 */
public fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var diff = 0
    for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
    return diff == 0
}
