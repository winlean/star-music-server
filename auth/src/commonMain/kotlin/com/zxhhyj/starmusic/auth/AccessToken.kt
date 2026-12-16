package com.zxhhyj.starmusic.auth

/**
 * 访问令牌：无状态、签名、可校验。
 *
 * 格式：`<base64url(payload)>.<base64url(hmac)>`，payload 是 `userId|expiresAtMillis`。
 *
 * 为什么不存库：每个受保护请求都查一次 session 表既慢又把读扩散到数据库；
 * 访问令牌短命、只用来证明身份，签名足够。**refresh token 仍然存库**（要支持吊销与轮换），
 * 所以「注销」依然有效——refresh 被吊销后，最迟一个访问令牌周期后彻底失效。
 */
public class AccessToken(
    private val secret: String,
    private val ttlMillis: Long = 15L * 60 * 1000,
) {
    init {
        require(secret.length >= 32) { "access token secret must be at least 32 chars" }
    }

    /** 签发；返回令牌与过期时间。 */
    public fun issue(userId: String, nowMillis: Long): Pair<String, Long> {
        val expiresAt = nowMillis + ttlMillis
        val payload = "$userId|$expiresAt".encodeToByteArray()
        val encoded = Base64Url.encode(payload)
        val signature = Base64Url.encode(Hmac.sha256(secret.encodeToByteArray(), encoded.encodeToByteArray()))
        return "$encoded.$signature" to expiresAt
    }

    /**
     * 校验并取出 `userId`；签名不对、格式不对、已过期都抛 [AuthError.InvalidSession]。
     *
     * 常量时间比较签名，避免逐字节试探。
     */
    public fun verify(token: String, nowMillis: Long): String {
        val parts = token.split('.')
        if (parts.size != 2) throw AuthError.InvalidSession
        val encoded = parts[0]
        val expected = Hmac.sha256(secret.encodeToByteArray(), encoded.encodeToByteArray())
        val actual = runCatching { Base64Url.decode(parts[1]) }.getOrElse { throw AuthError.InvalidSession }
        if (!constantTimeEquals(expected, actual)) throw AuthError.InvalidSession

        val payload = runCatching { Base64Url.decode(encoded) }.getOrElse { throw AuthError.InvalidSession }
        val text = payload.decodeToString()
        val separator = text.lastIndexOf('|')
        if (separator <= 0) throw AuthError.InvalidSession
        val userId = text.substring(0, separator)
        val expiresAt = text.substring(separator + 1).toLongOrNull() ?: throw AuthError.InvalidSession
        if (expiresAt <= nowMillis) throw AuthError.InvalidSession
        return userId
    }
}
