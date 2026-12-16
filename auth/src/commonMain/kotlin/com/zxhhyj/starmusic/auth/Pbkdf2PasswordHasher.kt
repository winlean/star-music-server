package com.zxhhyj.starmusic.auth

/**
 * PBKDF2-HMAC-SHA256 密码哈希。
 *
 * 存储格式（自描述，带算法与参数，便于将来升级）：
 *
 * ```
 * pbkdf2-sha256$<iterations>$<salt-base64url>$<hash-base64url>
 * ```
 *
 * 迭代次数写在哈希里，所以调大默认值不会让存量密码失效——验证时用的是当时那次的参数。
 *
 * @param iterations 迭代次数，默认值见 [DEFAULT_ITERATIONS]（实测约 100ms/次，见模块测试）。
 */
public class Pbkdf2PasswordHasher(
    private val iterations: Int = DEFAULT_ITERATIONS,
    private val saltSize: Int = 16,
    private val random: RandomSource = SecureRandomSource,
) : PasswordHasher {

    init {
        require(iterations >= 10_000) { "iterations too low: $iterations" }
        require(saltSize >= 16) { "salt must be at least 16 bytes, got $saltSize" }
    }

    override suspend fun hash(raw: String): String {
        val salt = random.bytes(saltSize)
        val hash = Pbkdf2.deriveSha256(raw.encodeToByteArray(), salt, iterations)
        return "$PREFIX\$$iterations\$${Base64Url.encode(salt)}\$${Base64Url.encode(hash)}"
    }

    override suspend fun verify(raw: String, stored: String): Boolean {
        val parsed = parse(stored) ?: return false
        val candidate = Pbkdf2.deriveSha256(raw.encodeToByteArray(), parsed.salt, parsed.iterations, parsed.hash.size)
        return constantTimeEquals(candidate, parsed.hash)
    }

    private class Parsed(val iterations: Int, val salt: ByteArray, val hash: ByteArray)

    private fun parse(stored: String): Parsed? {
        val parts = stored.split('$')
        if (parts.size != 4 || parts[0] != PREFIX) return null
        val iterations = parts[1].toIntOrNull() ?: return null
        if (iterations < 1) return null
        val salt = runCatching { Base64Url.decode(parts[2]) }.getOrNull() ?: return null
        val hash = runCatching { Base64Url.decode(parts[3]) }.getOrNull() ?: return null
        if (salt.isEmpty() || hash.isEmpty()) return null
        return Parsed(iterations, salt, hash)
    }

    public companion object {
        public const val PREFIX: String = "pbkdf2-sha256"

        /**
         * 默认迭代次数，取 OWASP 对 PBKDF2-HMAC-SHA256 的建议值 60 万。
         *
         * 纯 Kotlin 实现比原生慢：本机 JVM 实测 10 万次 ≈ 110ms、21 万次 ≈ 190ms、
         * 60 万次 ≈ 490ms（预热后，单核）。也就是说登录/注册会多花约半秒。
         * 如果部署机更慢，可以调小——迭代次数写在哈希串里，调小不影响存量密码验证。
         */
        public const val DEFAULT_ITERATIONS: Int = 600_000
    }
}
