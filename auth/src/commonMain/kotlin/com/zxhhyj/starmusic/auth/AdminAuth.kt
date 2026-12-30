package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 管理员账号。与用户账号（`t_user`）**完全隔离**，不共享表、不共享令牌语义。 */
public data class AdminAccount(
    val id: String,
    val email: String,
    val passwordHash: String,
    val createdAt: Long,
    /** owner 可管理管理员账号；admin 可操作业务；viewer 只读。 */
    val role: String = ROLE_ADMIN,
    /** 已启用的 TOTP 密钥；为 null 表示未启用二次验证。 */
    val totpSecret: String? = null,
    /** 令牌版本；改密、登出、禁用都会 +1，旧令牌随即失效。 */
    val tokenVersion: Int = 0,
    val disabled: Boolean = false,
) {
    public companion object {
        public const val ROLE_OWNER: String = "owner"
        public const val ROLE_ADMIN: String = "admin"
        public const val ROLE_VIEWER: String = "viewer"
        public val ROLES: Set<String> = setOf(ROLE_OWNER, ROLE_ADMIN, ROLE_VIEWER)
    }
}

public interface AdminAccountRepository {
    public suspend fun findByEmail(email: String): AdminAccount?
    public suspend fun findById(id: String): AdminAccount?
    public suspend fun insert(account: AdminAccount): Boolean
    public suspend fun count(): Int
    public suspend fun list(): List<AdminAccount>
    /** 覆盖账号的全部可变字段；返回是否命中。 */
    public suspend fun update(account: AdminAccount): Boolean
    public suspend fun delete(id: String): Boolean
}

/** 一次管理员登录的结果。 */
public data class AdminSession(
    val adminId: String,
    val email: String,
    val accessToken: String,
    val expiresAt: Long,
    val role: String = AdminAccount.ROLE_ADMIN,
    val totpEnabled: Boolean = false,
)

/** 通过管理令牌校验后的身份。 */
public data class AdminPrincipal(
    val id: String,
    val email: String,
    val role: String,
    val totpEnabled: Boolean,
) {
    public val canWrite: Boolean get() = role != AdminAccount.ROLE_VIEWER
    public val canManageAdmins: Boolean get() = role == AdminAccount.ROLE_OWNER
}

/**
 * 管理后台认证。
 *
 * 纪律：
 * 1. **账号体系隔离**：管理员在 `t_admin`，用户端升级、改密、注销都碰不到它。
 * 2. **令牌不可混用**：管理令牌的 subject 带 `admin:` 前缀，用户令牌的 subject 是裸 userId。
 * 3. **默认不放行**：没有任何管理员时，只有 `ensureBootstrap` 能建第一个。
 * 4. **令牌可吊销**：subject 里带 tokenVersion，每次校验回查账号；登出/改密/禁用立即失效。
 * 5. **登录限流**：同一邮箱 15 分钟内失败 5 次锁定，管理员入口不再可被暴力尝试。
 */
public class AdminAuthService(
    private val accounts: AdminAccountRepository,
    private val hasher: PasswordHasher,
    private val access: AccessToken,
    private val random: RandomSource = SecureRandomSource,
    private val policy: PasswordPolicy = PasswordPolicy(),
) {

    private val failureLock = Mutex()
    private var sweepAt = 0L
    private val failures = mutableMapOf<String, MutableList<Long>>()

    private fun prune(target: String, now: Long) {
        val list = failures[target] ?: return
        list.removeAll { now - it >= LOGIN_FAILURE_WINDOW_MILLIS }
        if (list.isEmpty()) failures.remove(target)
    }

    private suspend fun isLocked(target: String, now: Long): Boolean = failureLock.withLock {
        if (now >= sweepAt) {
            failures.entries.removeAll { it.value.none { time -> now - time < LOGIN_FAILURE_WINDOW_MILLIS } }
            sweepAt = now + 30_000
        }
        if (failures.size >= 16_384 && target !in failures) return@withLock true
        prune(target, now)
        (failures[target]?.size ?: 0) >= LOGIN_FAILURE_MAX_ATTEMPTS
    }

    private suspend fun recordFailure(target: String, now: Long) = failureLock.withLock {
        prune(target, now)
        if (failures.size >= 16_384 && target !in failures) return@withLock
        val recent = failures.getOrPut(target) { mutableListOf() }
        if (recent.size < LOGIN_FAILURE_MAX_ATTEMPTS) recent += now
    }

    /** 登录成功返回管理令牌；账号不存在与密码错误给同一个错误，避免枚举管理员。 */
    public suspend fun login(
        email: String,
        password: String,
        now: Long,
        totpCode: String? = null,
    ): AdminSession {
        val target = normalizeEmail(email) ?: throw AuthError.InvalidEmail
        if (isLocked(target, now)) throw AuthError.TooManyLoginAttempts
        val account = accounts.findByEmail(target)
        val ok = hasher.verify(password, account?.passwordHash ?: DUMMY_HASH)
        if (account == null || !ok) {
            recordFailure(target, now)
            throw AuthError.WrongPassword
        }
        if (account.disabled) throw AuthError.UserDisabled
        if (account.totpSecret != null && !Totp.verify(account.totpSecret, totpCode.orEmpty(), now)) {
            recordFailure(target, now)
            throw AuthError.TotpInvalid
        }
        failureLock.withLock { failures.remove(target) }
        return issue(account, now)
    }

    /** 校验管理令牌并取回身份；令牌版本、账号状态都必须与库里一致。 */
    public suspend fun authenticate(token: String, now: Long): AdminPrincipal {
        val subject = access.verify(token, now)
        if (!subject.startsWith(ADMIN_SUBJECT_PREFIX)) throw AuthError.InvalidSession
        val rest = subject.removePrefix(ADMIN_SUBJECT_PREFIX)
        val separator = rest.lastIndexOf(':')
        if (separator <= 0) throw AuthError.InvalidSession
        val adminId = rest.substring(0, separator)
        val version = rest.substring(separator + 1).toIntOrNull() ?: throw AuthError.InvalidSession
        val account = accounts.findById(adminId) ?: throw AuthError.InvalidSession
        if (account.disabled || account.tokenVersion != version) throw AuthError.InvalidSession
        if (account.role !in AdminAccount.ROLES) throw AuthError.InvalidSession
        return AdminPrincipal(
            id = account.id,
            email = account.email,
            role = account.role,
            totpEnabled = account.totpSecret != null,
        )
    }

    /** 校验已通过外部强认证（如 WebAuthn Passkey 验签）的管理员并签发会话。 */
    public suspend fun loginVerifiedAdmin(adminId: String, now: Long): AdminSession {
        val account = accounts.findById(adminId) ?: throw AuthError.InvalidSession
        if (account.disabled) throw AuthError.UserDisabled
        return issue(account, now)
    }

    /** 按邮箱查找未禁用管理员 ID（用于 Passkey 登录可选预填邮箱）。 */
    public suspend fun findActiveAdminIdByEmail(email: String): String? {
        val target = normalizeEmail(email) ?: return null
        return accounts.findByEmail(target)?.takeIf { !it.disabled }?.id
    }

    /** 当前管理员的资料（含最新角色/二次验证状态）。 */
    public suspend fun principalOf(adminId: String): AdminPrincipal? =
        accounts.findById(adminId)?.let {
            AdminPrincipal(it.id, it.email, it.role, it.totpSecret != null)
        }

    /** 服务端登出：递增令牌版本，当前管理员所有已签发令牌立即失效。 */
    public suspend fun logout(adminId: String) {
        val account = accounts.findById(adminId) ?: return
        accounts.update(account.copy(tokenVersion = account.tokenVersion + 1))
    }

    public suspend fun changePassword(
        adminId: String,
        currentPassword: String,
        newPassword: String,
        now: Long,
    ): AdminSession {
        val account = accounts.findById(adminId) ?: throw AuthError.InvalidSession
        if (!hasher.verify(currentPassword, account.passwordHash)) throw AuthError.WrongPassword
        checkPolicy(newPassword)
        val updated = account.copy(
            passwordHash = hasher.hash(newPassword),
            tokenVersion = account.tokenVersion + 1,
        )
        if (!accounts.update(updated)) throw AuthError.InvalidSession
        return issue(updated, now)
    }

    // ---------------------------------------------------------------- 管理员账号管理

    public suspend fun adminAccounts(): List<AdminAccount> = accounts.list()

    public suspend fun createAdmin(
        actor: AdminPrincipal,
        email: String,
        password: String,
        role: String,
        now: Long,
    ): AdminAccount {
        requireManage(actor)
        val target = normalizeEmail(email) ?: throw AuthError.InvalidEmail
        checkPolicy(password)
        val normalizedRole = role.trim().lowercase()
        if (normalizedRole !in AdminAccount.ROLES) throw AuthError.Forbidden
        val account = AdminAccount(
            id = "adm_" + Base64Url.encode(random.bytes(12)),
            email = target,
            passwordHash = hasher.hash(password),
            createdAt = now,
            role = normalizedRole,
        )
        if (!accounts.insert(account)) throw AuthError.EmailTaken
        return account
    }

    public suspend fun updateAdmin(
        actor: AdminPrincipal,
        targetId: String,
        role: String?,
        disabled: Boolean?,
    ): AdminAccount {
        requireManage(actor)
        val target = accounts.findById(targetId) ?: throw AuthError.UserNotFound
        val newRole = role?.trim()?.lowercase() ?: target.role
        if (newRole !in AdminAccount.ROLES) throw AuthError.Forbidden
        val newDisabled = disabled ?: target.disabled
        if (targetId == actor.id && (newDisabled || newRole != target.role)) {
            throw AuthError.Forbidden
        }
        if (target.role == AdminAccount.ROLE_OWNER && !target.disabled &&
            (newRole != AdminAccount.ROLE_OWNER || newDisabled) &&
            activeOwnerCount() <= 1
        ) {
            throw AuthError.Forbidden
        }
        val updated = target.copy(role = newRole, disabled = newDisabled)
        if (!accounts.update(updated)) throw AuthError.UserNotFound
        return updated
    }

    public suspend fun deleteAdmin(actor: AdminPrincipal, targetId: String): Boolean {
        requireManage(actor)
        if (targetId == actor.id) throw AuthError.Forbidden
        val target = accounts.findById(targetId) ?: return false
        if (target.role == AdminAccount.ROLE_OWNER && !target.disabled && activeOwnerCount() <= 1) {
            throw AuthError.Forbidden
        }
        return accounts.delete(targetId)
    }

    public suspend fun resetAdminPassword(
        actor: AdminPrincipal,
        targetId: String,
        newPassword: String,
    ): Boolean {
        requireManage(actor)
        val target = accounts.findById(targetId) ?: throw AuthError.UserNotFound
        checkPolicy(newPassword)
        return accounts.update(
            target.copy(
                passwordHash = hasher.hash(newPassword),
                tokenVersion = target.tokenVersion + 1,
            ),
        )
    }

    // ---------------------------------------------------------------- 二次验证

    public suspend fun beginTotpSetup(adminId: String): Pair<String, String> {
        val account = accounts.findById(adminId) ?: throw AuthError.InvalidSession
        val secret = Totp.generateSecret(random)
        return secret to Totp.otpauthUri(account.email, secret)
    }

    public suspend fun enableTotp(adminId: String, secret: String, code: String, now: Long): Boolean {
        val account = accounts.findById(adminId) ?: throw AuthError.InvalidSession
        val normalized = secret.trim().uppercase().replace(" ", "")
        if (Base32.decode(normalized) == null) throw AuthError.TotpInvalid
        if (!Totp.verify(normalized, code, now)) throw AuthError.TotpInvalid
        return accounts.update(account.copy(totpSecret = normalized))
    }

    public suspend fun disableTotp(adminId: String, password: String): Boolean {
        val account = accounts.findById(adminId) ?: throw AuthError.InvalidSession
        if (!hasher.verify(password, account.passwordHash)) throw AuthError.WrongPassword
        return accounts.update(account.copy(totpSecret = null))
    }

    /**
     * 首次启动时用环境变量里的凭据建一个管理员（owner）。
     *
     * 已经有管理员时什么都不做（返回 false）——**绝不覆盖**现有密码，
     * 否则泄露环境变量就等于拿到后台。
     */
    public suspend fun ensureBootstrap(email: String?, password: String?, now: Long): Boolean {
        if (accounts.count() > 0) return false
        if (email.isNullOrBlank() || password.isNullOrBlank()) return false
        val target = normalizeEmail(email) ?: return false
        if (password.length < MIN_BOOTSTRAP_PASSWORD) return false

        val created = accounts.insert(
            AdminAccount(
                id = "adm_" + Base64Url.encode(random.bytes(12)),
                email = target,
                passwordHash = hasher.hash(password),
                createdAt = now,
                role = AdminAccount.ROLE_OWNER,
            ),
        )
        return created
    }

    private suspend fun issue(account: AdminAccount, now: Long): AdminSession {
        val subject = ADMIN_SUBJECT_PREFIX + account.id + ":" + account.tokenVersion
        val (token, expiresAt) = access.issue(subject, now)
        return AdminSession(
            adminId = account.id,
            email = account.email,
            accessToken = token,
            expiresAt = expiresAt,
            role = account.role,
            totpEnabled = account.totpSecret != null,
        )
    }

    private suspend fun activeOwnerCount(): Int =
        accounts.list().count { it.role == AdminAccount.ROLE_OWNER && !it.disabled }

    private fun requireManage(actor: AdminPrincipal) {
        if (!actor.canManageAdmins) throw AuthError.Forbidden
    }

    private fun checkPolicy(raw: String) {
        when (policy.check(raw)) {
            PasswordCheck.TooShort, PasswordCheck.TooCommon -> throw AuthError.WeakPassword
            PasswordCheck.Ok -> Unit
        }
    }

    public companion object {
        /** 管理令牌 subject 前缀。用户端 `AccessToken` 的 subject 是裸 userId，天然不会撞。 */
        public const val ADMIN_SUBJECT_PREFIX: String = "admin:"

        /** 引导账号的最小密码长度。后台权限很高，不给弱密码留口子。 */
        public const val MIN_BOOTSTRAP_PASSWORD: Int = 12

        private const val LOGIN_FAILURE_MAX_ATTEMPTS = 5
        private const val LOGIN_FAILURE_WINDOW_MILLIS: Long = 15L * 60 * 1000

        private val DUMMY_HASH =
            "pbkdf2-sha256\$600000\$AAAAAAAAAAAAAAAAAAAAAA\$" +
                "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
    }
}

/** 内存实现：测试与本地联调用。 */
public class InMemoryAdminAccountRepository(
    private val accounts: MutableMap<String, AdminAccount> = mutableMapOf(),
) : AdminAccountRepository {

    override suspend fun findByEmail(email: String): AdminAccount? =
        accounts.values.firstOrNull { it.email == email.lowercase() }

    override suspend fun findById(id: String): AdminAccount? = accounts[id]

    override suspend fun insert(account: AdminAccount): Boolean {
        if (accounts.values.any { it.email == account.email }) return false
        accounts[account.id] = account
        return true
    }

    override suspend fun count(): Int = accounts.size

    override suspend fun list(): List<AdminAccount> = accounts.values.sortedBy { it.email }

    override suspend fun update(account: AdminAccount): Boolean {
        if (account.id !in accounts) return false
        accounts[account.id] = account
        return true
    }

    override suspend fun delete(id: String): Boolean = accounts.remove(id) != null
}
