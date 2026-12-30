package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 一条已绑定的管理员 Passkey（WebAuthn ES256 公钥凭据）。 */
public data class AdminPasskeyRecord(
    val credentialId: String,
    val adminId: String,
    val label: String,
    /** Base64Url 编码的 65 字节未压缩 NIST P-256 公钥（0x04 || x || y）。 */
    val publicKey: String,
    val signCount: Long,
    val transports: String,
    val createdAt: Long,
    val lastUsedAt: Long? = null,
)

/** 一次性 WebAuthn 挑战记录；落库以保证多实例负载均衡下可跨节点校验。 */
public data class AdminWebAuthnChallenge(
    val challenge: String,
    val purpose: String,
    val adminId: String?,
    val expiresAt: Long,
    val createdAt: Long,
) {
    public companion object {
        public const val PURPOSE_REGISTER: String = "register"
        public const val PURPOSE_LOGIN: String = "login"
    }
}

public interface AdminPasskeyRepository {
    public suspend fun saveChallenge(challenge: AdminWebAuthnChallenge)
    /** 原子消费一条未过期且用途匹配的挑战；不存在或过期返回 null。 */
    public suspend fun consumeChallenge(challenge: String, purpose: String, now: Long): AdminWebAuthnChallenge?
    public suspend fun purgeExpiredChallenges(now: Long): Int

    public suspend fun insert(passkey: AdminPasskeyRecord): Boolean
    public suspend fun findByCredentialId(credentialId: String): AdminPasskeyRecord?
    public suspend fun listByAdmin(adminId: String): List<AdminPasskeyRecord>
    public suspend fun updateUsage(credentialId: String, signCount: Long, lastUsedAt: Long): Boolean
    public suspend fun delete(adminId: String, credentialId: String): Boolean
}

/** 内存实现：供单元测试与本地开发使用。 */
public class InMemoryAdminPasskeyRepository : AdminPasskeyRepository {
    private val lock = Mutex()
    private val passkeys = mutableMapOf<String, AdminPasskeyRecord>()
    private val challenges = mutableMapOf<String, AdminWebAuthnChallenge>()

    override suspend fun saveChallenge(challenge: AdminWebAuthnChallenge) = lock.withLock {
        challenges[challenge.challenge] = challenge
    }

    override suspend fun consumeChallenge(challenge: String, purpose: String, now: Long): AdminWebAuthnChallenge? =
        lock.withLock {
            val found = challenges.remove(challenge) ?: return@withLock null
            if (found.purpose != purpose || found.expiresAt <= now) return@withLock null
            found
        }

    override suspend fun purgeExpiredChallenges(now: Long): Int = lock.withLock {
        val before = challenges.size
        challenges.entries.removeAll { it.value.expiresAt <= now }
        before - challenges.size
    }

    override suspend fun insert(passkey: AdminPasskeyRecord): Boolean = lock.withLock {
        if (passkey.credentialId in passkeys) return@withLock false
        passkeys[passkey.credentialId] = passkey
        true
    }

    override suspend fun findByCredentialId(credentialId: String): AdminPasskeyRecord? = lock.withLock {
        passkeys[credentialId]
    }

    override suspend fun listByAdmin(adminId: String): List<AdminPasskeyRecord> = lock.withLock {
        passkeys.values.filter { it.adminId == adminId }.sortedByDescending { it.createdAt }
    }

    override suspend fun updateUsage(credentialId: String, signCount: Long, lastUsedAt: Long): Boolean = lock.withLock {
        val existing = passkeys[credentialId] ?: return@withLock false
        passkeys[credentialId] = existing.copy(signCount = signCount, lastUsedAt = lastUsedAt)
        true
    }

    override suspend fun delete(adminId: String, credentialId: String): Boolean = lock.withLock {
        val existing = passkeys[credentialId] ?: return@withLock false
        if (existing.adminId != adminId) return@withLock false
        passkeys.remove(credentialId)
        true
    }
}
