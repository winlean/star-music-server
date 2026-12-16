package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.UserRecord
import com.zxhhyj.starmusic.auth.UserRepository
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.error.UniqueConstraintViolation

/**
 * 账号仓储，用 Storm 的 DSL 实现。
 *
 * 与手写 SQL 的版本相比，关联查询、更新条件、事务边界和布尔列都由类型化 DSL 表达，
 * 没有任何原生 SQL。
 */
class PgUserRepository(private val db: ReadWriteDatabase) : UserRepository {

    override suspend fun findByEmail(email: String): UserRecord? =
        db.form(IdentityTable)
            .select(
                UserTable.id,
                UserTable.passwordHash,
                UserTable.status,
                UserTable.createdAt,
                IdentityTable.value,
            )
            .innerJoin(UserTable) { IdentityTable.userId eq UserTable.id }
            .where { (IdentityTable.kind eq KIND_EMAIL) and (IdentityTable.value eq email) }
            .firstOrNull()
            ?.let { row ->
                UserRecord(
                    id = row[UserTable.id],
                    email = row[IdentityTable.value],
                    passwordHash = row.getOrNull(UserTable.passwordHash) ?: "",
                    status = row[UserTable.status],
                    createdAt = row[UserTable.createdAt],
                )
            }

    override suspend fun findById(id: String): UserRecord? =
        db.form(UserTable)
            .select(
                UserTable.id,
                UserTable.passwordHash,
                UserTable.status,
                UserTable.createdAt,
                IdentityTable.value,
            )
            .innerJoin(IdentityTable) { UserTable.id eq IdentityTable.userId }
            .where { (UserTable.id eq id) and (IdentityTable.kind eq KIND_EMAIL) }
            .firstOrNull()
            ?.let { row ->
                UserRecord(
                    id = row[UserTable.id],
                    email = row[IdentityTable.value],
                    passwordHash = row.getOrNull(UserTable.passwordHash) ?: "",
                    status = row[UserTable.status],
                    createdAt = row[UserTable.createdAt],
                )
            }

    override suspend fun insert(user: UserRecord): Boolean =
        try {
            create(user)
            true
        } catch (_: UniqueConstraintViolation) {
            // `t_identity (kind, value)` 是唯一的：让约束来裁决，而不是先查后插。
            false
        }

    private suspend fun create(user: UserRecord) =
        db.transaction {
            // 新账号容量按**当前有效的 free 套餐**显式赋值，不再依赖 `t_user.quota_bytes`
            // 的列默认值：改免费档之后注册的用户才拿得到新容量，历史行保持原样。
            val quotaBytes = freePlanQuotaBytes()
            insert(UserTable) {
                this[UserTable.id] = user.id
                this[UserTable.status] = user.status
                this[UserTable.passwordHash] = user.passwordHash
                this[UserTable.quotaBytes] = quotaBytes
                this[UserTable.createdAt] = user.createdAt
                this[UserTable.updatedAt] = user.createdAt
            }
            insert(IdentityTable) {
                this[IdentityTable.id] = "${user.id}#email"
                this[IdentityTable.userId] = user.id
                this[IdentityTable.kind] = KIND_EMAIL
                this[IdentityTable.value] = user.email
                this[IdentityTable.verifiedAt] = user.createdAt
                this[IdentityTable.isPrimary] = true
                this[IdentityTable.createdAt] = user.createdAt
            }
        }

    /** 注册事务内读取 free 档容量；套餐缺失属于部署/配置错误，必须让注册失败而不是静默用默认值。 */
    private suspend fun freePlanQuotaBytes(): Long =
        db.form(PlanTable)
            .select(PlanTable.quotaBytes)
            .where { (PlanTable.code eq FREE_PLAN_CODE) and (PlanTable.active eq true) }
            .firstOrNull()
            ?.let { row -> row[PlanTable.quotaBytes] }
            ?: error("t_plan 缺少有效的 free 套餐，无法确定新账号容量")

    override suspend fun updatePassword(userId: String, passwordHash: String) {
        db.update(UserTable).set {
            this[UserTable.passwordHash] = passwordHash
            this[UserTable.updatedAt] = epochMillis()
        }.where { UserTable.id eq userId }.execute()
    }

    override suspend fun updateStatus(userId: String, status: String) {
        db.update(UserTable).set {
            this[UserTable.status] = status
            this[UserTable.updatedAt] = epochMillis()
        }.where { UserTable.id eq userId }.execute()
    }

    private companion object {
        const val KIND_EMAIL = "email"
        const val FREE_PLAN_CODE = "free"
    }
}
