package com.zxhhyj.starmusic.auth

/** 用户记录。领域层只认这个，不认数据库行。/ Domain-level user; no DB types leak in. */
data class UserRecord(
    val id: String,
    val email: String,
    val passwordHash: String,
    val status: String = STATUS_ACTIVE,
    val createdAt: Long,
) {
    companion object {
        const val STATUS_ACTIVE = "active"
        const val STATUS_DISABLED = "disabled"
    }
}

data class SessionRecord(
    val id: String,
    val userId: String,
    val refreshHash: String,
    val deviceId: String,
    val expiresAt: Long,
    val revokedAt: Long? = null,
)

data class CodeRecord(
    val id: String,
    val target: String,
    val purpose: CodePurpose,
    val codeHash: String,
    val expiresAt: Long,
    val attempts: Int = 0,
    val consumedAt: Long? = null,
)

interface UserRepository {
    suspend fun findByEmail(email: String): UserRecord?
    suspend fun findById(id: String): UserRecord?
    /** false 表示邮箱已存在（唯一约束）。/ false when the email is already taken. */
    suspend fun insert(user: UserRecord): Boolean
    suspend fun updatePassword(userId: String, passwordHash: String)
    suspend fun updateStatus(userId: String, status: String)
}

interface SessionRepository {
    suspend fun insert(session: SessionRecord)
    suspend fun findByHash(refreshHash: String): SessionRecord?
    suspend fun revoke(id: String, now: Long)
    suspend fun revokeAll(userId: String, now: Long)
}

interface CodeRepository {
    suspend fun insert(code: CodeRecord)
    suspend fun findLatest(target: String, purpose: CodePurpose): CodeRecord?
    suspend fun update(code: CodeRecord)
}

/** 内存实现：单元测试与本地开发用；生产走 PostgreSQL 适配器。 */
class InMemoryUserRepository : UserRepository {
    private val byId = mutableMapOf<String, UserRecord>()

    override suspend fun findByEmail(email: String): UserRecord? =
        byId.values.firstOrNull { it.email == email }

    override suspend fun findById(id: String): UserRecord? = byId[id]

    override suspend fun insert(user: UserRecord): Boolean {
        if (byId.values.any { it.email == user.email }) return false
        byId[user.id] = user
        return true
    }

    override suspend fun updatePassword(userId: String, passwordHash: String) {
        byId[userId]?.let { byId[userId] = it.copy(passwordHash = passwordHash) }
    }

    override suspend fun updateStatus(userId: String, status: String) {
        byId[userId]?.let { byId[userId] = it.copy(status = status) }
    }
}

class InMemorySessionRepository : SessionRepository {
    private val byId = mutableMapOf<String, SessionRecord>()

    override suspend fun insert(session: SessionRecord) {
        byId[session.id] = session
    }

    override suspend fun findByHash(refreshHash: String): SessionRecord? =
        byId.values.firstOrNull { it.refreshHash == refreshHash }

    override suspend fun revoke(id: String, now: Long) {
        byId[id]?.let { byId[id] = it.copy(revokedAt = now) }
    }

    override suspend fun revokeAll(userId: String, now: Long) {
        byId.values.filter { it.userId == userId }.forEach {
            byId[it.id] = it.copy(revokedAt = now)
        }
    }
}

class InMemoryCodeRepository : CodeRepository {
    private val codes = mutableListOf<CodeRecord>()

    override suspend fun insert(code: CodeRecord) {
        codes += code
    }

    override suspend fun findLatest(target: String, purpose: CodePurpose): CodeRecord? =
        codes.lastOrNull { it.target == target && it.purpose == purpose }

    override suspend fun update(code: CodeRecord) {
        val idx = codes.indexOfFirst { it.id == code.id }
        if (idx >= 0) codes[idx] = code
    }
}
