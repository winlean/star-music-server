package com.zxhhyj.starmusic.auth

/**
 * PBKDF2-HMAC-SHA256（RFC 2898 / RFC 8018）。
 *
 * 为什么不是 Argon2id：Argon2 需要 libsodium 的 cinterop，而那是服务端上线前最后一块
 * 进不来的依赖。PBKDF2 用现有的纯 Kotlin SHA-256 就能实现，配合高迭代次数与每用户独立 salt，
 * 足以挡住离线爆破；等 libsodium 接进来，只要替换 [PasswordHasher] 的实现即可，
 * 存量哈希靠 `pbkdf2-sha256$` 前缀继续可验证。
 */
public object Pbkdf2 {

    private const val HMAC_LEN = 32

    public fun deriveSha256(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int,
        length: Int = HMAC_LEN,
    ): ByteArray {
        require(iterations >= 1) { "iterations must be >= 1" }
        require(length >= 1) { "length must be >= 1" }

        val blocks = (length + HMAC_LEN - 1) / HMAC_LEN
        val out = ByteArray(blocks * HMAC_LEN)

        for (block in 1..blocks) {
            val index = ByteArray(4) {
                ((block ushr (24 - it * 8)) and 0xFF).toByte()
            }
            var u = Hmac.sha256(password, salt + index)
            val acc = u.copyOf()
            for (i in 1 until iterations) {
                u = Hmac.sha256(password, u)
                for (j in 0 until HMAC_LEN) acc[j] = (acc[j].toInt() xor u[j].toInt()).toByte()
            }
            acc.copyInto(out, (block - 1) * HMAC_LEN)
        }
        return if (out.size == length) out else out.copyOf(length)
    }
}
