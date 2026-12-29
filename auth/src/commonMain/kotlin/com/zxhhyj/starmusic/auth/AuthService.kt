package com.zxhhyj.starmusic.auth

import kotlin.coroutines.cancellation.CancellationException

/** 一次成功认证的结果。accessToken 由 API 层换发 JWT，领域层只发不透明令牌。 */
data class AuthResult(
    val userId: String,
    val accessToken: String,
    val refreshToken: String,
    val refreshExpiresAt: Long,
)

/**
 * 认证用例：注册 / 登录 / 刷新 / 登出。
 *
 * 所有依赖都是接口，所以这套逻辑可以直接在 JVM 上跑单元测试，
 * 不需要数据库、不需要网络、不需要 Ktor。
 */
class AuthService(
    private val users: UserRepository,
    private val sessions: SessionRepository,
    private val codes: CodeRepository,
    private val hasher: PasswordHasher,
    private val clock: Clock,
    private val random: RandomSource,
    private val config: AuthConfig = AuthConfig(),
    private val policy: PasswordPolicy = PasswordPolicy(config.minPasswordLength),
    /** 设备记录。默认不记，生产注入真实实现；**只记录不限制**。 */
    private val devices: DeviceRecorder = NoopDeviceRecorder,
) {
    /** 访问令牌签发/校验（无状态）。 */
    val accessTokens: AccessToken = AccessToken(config.accessTokenSecret, config.accessTokenTtlMillis)

    private val codeLimiter = RateLimiter(clock, config.codeResendIntervalMillis, 1)
    private val loginFailures = RateLimiter(clock, config.loginFailLockMillis, config.loginFailMaxAttempts)

    /** 生成验证码。生产环境不把 code 返回给调用方，交给邮件通道。 */
    suspend fun requestCode(email: String, purpose: CodePurpose, reserve: suspend (String) -> Unit = {}): String {
        val target = normalizeEmail(email) ?: throw AuthError.InvalidEmail
        if (!codeLimiter.acquire("${purpose.name}:$target")) throw AuthError.CodeTooFrequent
        reserve(target)
        val code = generateCode()
        codes.insert(
            CodeRecord(
                id = newId(),
                target = target,
                purpose = purpose,
                codeHash = hashSecret(code),
                expiresAt = clock.nowMillis() + config.codeTtlMillis,
            )
        )
        return code
    }

    suspend fun register(
        email: String,
        code: String,
        password: String,
        deviceId: String,
    ): AuthResult {
        val target = normalizeEmail(email) ?: throw AuthError.InvalidEmail
        when (policy.check(password)) {
            PasswordCheck.TooShort, PasswordCheck.TooCommon -> throw AuthError.WeakPassword
            PasswordCheck.Ok -> Unit
        }
        consumeCode(target, code, CodePurpose.REGISTER)

        val now = clock.nowMillis()
        val user = UserRecord(
            id = newId(),
            email = target,
            passwordHash = hasher.hash(password),
            createdAt = now,
        )
        if (!users.insert(user)) throw AuthError.EmailTaken
        return issueSession(user, deviceId, now)
    }

    suspend fun login(
        email: String,
        password: String,
        deviceId: String,
    ): AuthResult {
        val target = normalizeEmail(email) ?: throw AuthError.InvalidEmail
        if (loginFailures.isFull(target)) throw AuthError.TooManyLoginAttempts

        val user = users.findByEmail(target)
        // 用户不存在时也做一次哈希校验，避免用响应时间探测邮箱是否注册
        val ok = hasher.verify(password, user?.passwordHash ?: DUMMY_HASH)
        if (user == null || !ok) {
            loginFailures.record(target)
            throw AuthError.WrongPassword
        }
        if (user.status != UserRecord.STATUS_ACTIVE) throw AuthError.UserDisabled

        loginFailures.reset(target)
        return issueSession(user, deviceId, clock.nowMillis())
    }

    /** 刷新令牌：一次性使用，旧的立即作废（轮换）。 */
    /**
     * 校验访问令牌，返回调用者 userId。
     *
     * 除签名与过期外还会确认账号仍处于 active：管理员禁用账号后，已签发的访问令牌
     * 在剩余 TTL 内立即失效，而不是等 15 分钟自然过期。
     */
    suspend fun authenticate(accessToken: String): String {
        val userId = accessTokens.verify(accessToken, clock.nowMillis())
        val user = users.findById(userId) ?: throw AuthError.InvalidSession
        if (user.status != UserRecord.STATUS_ACTIVE) throw AuthError.UserDisabled
        return user.id
    }

    suspend fun refresh(refreshToken: String): AuthResult {
        val now = clock.nowMillis()
        val session = sessions.findByHash(hashSecret(refreshToken)) ?: throw AuthError.InvalidSession
        if (session.revokedAt != null || session.expiresAt <= now) throw AuthError.InvalidSession

        val user = users.findById(session.userId) ?: throw AuthError.InvalidSession
        if (user.status != UserRecord.STATUS_ACTIVE) throw AuthError.UserDisabled

        sessions.revoke(session.id, now)
        return issueSession(user, session.deviceId, now)
    }

    /** 登出。持有 refresh token 本身就是凭证，不需要再传 userId。 */
    suspend fun logout(refreshToken: String) {
        val session = sessions.findByHash(hashSecret(refreshToken)) ?: return
        sessions.revoke(session.id, clock.nowMillis())
    }

    /** 改密/重置后调用：踢掉所有设备。 */
    suspend fun revokeAllSessions(userId: String) {
        sessions.revokeAll(userId, clock.nowMillis())
    }

    /**
     * 忘记密码：邮箱 + 重置验证码 + 新密码。
     *
     * 验证码一次性消费；改密成功后吊销该账号全部刷新会话，避免旧设备继续续期。
     */
    suspend fun resetPassword(email: String, code: String, newPassword: String) {
        val target = normalizeEmail(email) ?: throw AuthError.InvalidEmail
        when (policy.check(newPassword)) {
            PasswordCheck.TooShort, PasswordCheck.TooCommon -> throw AuthError.WeakPassword
            PasswordCheck.Ok -> Unit
        }
        consumeCode(target, code, CodePurpose.RESET)
        val user = users.findByEmail(target) ?: throw AuthError.UserNotFound
        users.updatePassword(user.id, hasher.hash(newPassword))
        sessions.revokeAll(user.id, clock.nowMillis())
    }

    private suspend fun consumeCode(email: String, code: String, purpose: CodePurpose) {
        val now = clock.nowMillis()
        val record = codes.findLatest(email, purpose) ?: throw AuthError.CodeMissing
        if (record.consumedAt != null) throw AuthError.CodeMissing
        if (record.expiresAt <= now) throw AuthError.CodeExpired
        if (record.attempts >= config.codeMaxAttempts) throw AuthError.CodeTooManyAttempts
        if (record.codeHash != hashSecret(code)) {
            codes.update(record.copy(attempts = record.attempts + 1))
            throw AuthError.CodeWrong
        }
        codes.update(record.copy(consumedAt = now))
    }

    private suspend fun issueSession(user: UserRecord, deviceId: String, now: Long): AuthResult {
        val access = accessTokens.issue(user.id, now).first
        val refresh = Base64Url.encode(random.bytes(32))
        val expiresAt = now + config.sessionTtlMillis
        sessions.insert(
            SessionRecord(
                id = newId(),
                userId = user.id,
                refreshHash = hashSecret(refresh),
                deviceId = deviceId,
                expiresAt = expiresAt,
            )
        )
        // 记录设备但不做任何拦截（设备数上限当前未启用）。
        try {
            devices.record(user.id, deviceId, now)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[auth] 记录设备失败：${e::class.simpleName}: ${e.message}")
        }
        return AuthResult(user.id, access, refresh, expiresAt)
    }

    private fun generateCode(): String {
        val n = random.bytes(4).fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xFF) }
        val six = (n and 0x7FFFFFFF) % 1_000_000
        return six.toString().padStart(6, '0')
    }

    private fun newId(): String = Base64Url.encode(random.bytes(16))

    private companion object {
        val DUMMY_HASH = "argon2id\$v=19\$m=65536,t=2,p=1\$AAAAAAAAAAAAAAAA\$AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
        fun hashSecret(value: String): String = Sha256.hex(value.encodeToByteArray())
    }
}

private val EMAIL_REGEX = Regex("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")

/** 归一化：去空白、转小写、校验格式。返回 null 表示非法。 */
internal fun normalizeEmail(raw: String): String? {
    val trimmed = raw.trim().lowercase()
    return trimmed.takeIf { it.length in 3..254 && EMAIL_REGEX.matches(it) }
}
