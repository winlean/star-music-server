package com.zxhhyj.starmusic.auth

/** 时钟。测试里注入假时钟，生产里用系统时间。 */
interface Clock {
    fun nowMillis(): Long
}

/** 随机源。生产必须是密码学安全的；测试里用确定性实现。 */
interface RandomSource {
    fun bytes(size: Int): ByteArray
}

/**
 * 密码哈希。生产实现走 Argon2id（libsodium），测试用简单实现。
 * 这个接口存在的意义：领域层不需要知道 libsodium 怎么调。
 */
interface PasswordHasher {
    suspend fun hash(raw: String): String
    suspend fun verify(raw: String, stored: String): Boolean
}

/**
 * 设备记录。
 *
 * **只记录，不限制**：产品当前不启用设备数上限（`DEVICE_LIMIT_ENABLED=false`），
 * 但每次登录都把设备写下来，将来要收口时才有历史数据可用——
 * 否则打开开关那天等于从零开始，老用户全是"新设备"。
 */
public interface DeviceRecorder {
    public suspend fun record(userId: String, deviceId: String, now: Long)
}

/** 不记录。用于测试与不需要设备历史的部署。 */
public object NoopDeviceRecorder : DeviceRecorder {
    override suspend fun record(userId: String, deviceId: String, now: Long) = Unit
}

/** 认证配置。默认值即产品默认值。 */data class AuthConfig(
    val minPasswordLength: Int = 12,
    val codeTtlMillis: Long = 10 * 60 * 1000,
    val codeMaxAttempts: Int = 5,
    val codeResendIntervalMillis: Long = 60 * 1000,
    val sessionTtlMillis: Long = 30L * 24 * 60 * 60 * 1000,
    val loginFailLockMillis: Long = 15 * 60 * 1000,
    val loginFailMaxAttempts: Int = 5,
    /** 访问令牌的签名密钥；至少 32 字符，部署时必须从环境变量注入。 */
    val accessTokenSecret: String = DEFAULT_ACCESS_TOKEN_SECRET,
    /** 访问令牌有效期，默认 15 分钟——短命是"无状态"的前提。 */
    val accessTokenTtlMillis: Long = 15L * 60 * 1000,
) {
    public companion object {
        /** 仅用于测试与本地开发；生产必须传真实密钥。 */
        public const val DEFAULT_ACCESS_TOKEN_SECRET: String =
            "dev-only-access-token-secret-change-me!"
    }
}

enum class CodePurpose { REGISTER, LOGIN, RESET, BIND }

/** 统一错误。API 层把它映射成 HTTP 状态码，领域层不关心 HTTP。 */
sealed class AuthError(message: String) : Exception(message) {
    data object InvalidEmail : AuthError("invalid email")
    data object WeakPassword : AuthError("weak password")
    data object CodeMissing : AuthError("code missing")
    data object CodeExpired : AuthError("code expired")
    data object CodeWrong : AuthError("code wrong")
    data object CodeTooManyAttempts : AuthError("code too many attempts")
    data object CodeTooFrequent : AuthError("code requested too frequently")
    data object EmailTaken : AuthError("email already registered")
    data object UserNotFound : AuthError("user not found")
    data object WrongPassword : AuthError("wrong password")
    data object TooManyLoginAttempts : AuthError("too many login attempts")
    data object InvalidSession : AuthError("invalid session")
    data object UserDisabled : AuthError("user disabled")
    data object TotpInvalid : AuthError("totp code missing or invalid")
    data object Forbidden : AuthError("forbidden")
}
