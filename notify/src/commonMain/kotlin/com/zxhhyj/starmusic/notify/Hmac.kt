package com.zxhhyj.starmusic.notify

import com.zxhhyj.starmusic.auth.Sha256

/**
 * HMAC-SHA256（RFC 2104），建在已有的纯 Kotlin [Sha256] 上。
 *
 * 为什么自己实现：Tencent Cloud 的 TC3 签名要 HMAC，而 Native 上没有现成的 crypto 依赖，
 * 引入一个平台相关的库只为这一个函数不值得。正确性由 RFC 4231 测试向量保证。
 */
internal object Hmac {

    private const val BLOCK_SIZE = 64

    fun sha256(key: ByteArray, message: ByteArray): ByteArray {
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

    fun sha256Hex(key: ByteArray, message: ByteArray): String = hex(sha256(key, message))
}

internal fun hex(bytes: ByteArray): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(bytes.size * 2)
    for (b in bytes) {
        val v = b.toInt() and 0xFF
        out.append(digits[v ushr 4]).append(digits[v and 0x0F])
    }
    return out.toString()
}
