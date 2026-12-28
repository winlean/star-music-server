@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.AdminAccount
import com.zxhhyj.starmusic.auth.AdminAccountRepository
import com.zxhhyj.starmusic.library.AdminAuditEntry
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.AdminDeviceRow
import com.zxhhyj.starmusic.library.AdminRepository
import com.zxhhyj.starmusic.library.AdminSessionRow
import com.zxhhyj.starmusic.library.AdminUserFilter
import com.zxhhyj.starmusic.library.AdminUserRow
import com.zxhhyj.starmusic.library.AuditFilter
import com.zxhhyj.starmusic.library.AuditRepository
import com.zxhhyj.starmusic.library.Subscription
import com.zxhhyj.starmusic.library.SubscriptionEvent
import com.zxhhyj.starmusic.library.UsageRow
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.Statement
import kotlin.coroutines.cancellation.CancellationException
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL

internal fun adminStatement(sql: String, args: List<Any>): Statement =
    Statement.create(sql).also { statement ->
        args.forEachIndexed { index, value -> statement.bind(index, value) }
    }

internal fun ResultSet.Row.adminString(name: String): String =
    if (get(name).isNull()) "" else get(name).asString()

internal fun ResultSet.Row.adminStringOrNull(name: String): String? =
    if (get(name).isNull()) null else get(name).asString()

internal fun ResultSet.Row.adminLong(name: String): Long = get(name).asLong()

internal fun ResultSet.Row.adminLongOrNull(name: String): Long? =
    if (get(name).isNull()) null else get(name).asLong()

internal fun ResultSet.Row.adminInt(name: String): Int = adminLong(name).toInt()

internal fun ResultSet.Row.adminIntOrNull(name: String): Int? =
    adminLongOrNull(name)?.toInt()

internal fun ResultSet.Row.adminBool(name: String): Boolean = get(name).asString() == "t"

/** 管理员账号表（`t_admin`）。与用户账号完全隔离：不共享表、不共享令牌语义。 */
class PgAdminAccountRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : AdminAccountRepository {

    override suspend fun findByEmail(email: String): AdminAccount? =
        queryOne("WHERE email = ? LIMIT 1", listOf(email))

    override suspend fun findById(id: String): AdminAccount? =
        queryOne("WHERE id = ? LIMIT 1", listOf(id))

    private suspend fun queryOne(where: String, args: List<Any>): AdminAccount? =
        postgres.fetchSql(
            "SELECT id, email, pwd_hash, created_at, role, totp_secret, token_version, disabled " +
                "FROM t_admin $where",
            args,
        ).firstOrNull()?.toAccount()

    private fun ResultSet.Row.toAccount(): AdminAccount = AdminAccount(
        id = adminString("id"),
        email = adminString("email"),
        passwordHash = adminString("pwd_hash"),
        createdAt = adminLong("created_at"),
        role = adminString("role").ifBlank { AdminAccount.ROLE_ADMIN },
        totpSecret = adminStringOrNull("totp_secret"),
        tokenVersion = adminInt("token_version"),
        disabled = adminBool("disabled"),
    )

    override suspend fun insert(account: AdminAccount): Boolean = try {
        db.insert(AdminTable) {
            this[AdminTable.id] = account.id
            this[AdminTable.email] = account.email
            this[AdminTable.passwordHash] = account.passwordHash
            this[AdminTable.createdAt] = account.createdAt
            this[AdminTable.role] = account.role
            this[AdminTable.tokenVersion] = account.tokenVersion
            this[AdminTable.disabled] = account.disabled
            account.totpSecret?.let { this[AdminTable.totpSecret] = it }
        }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        println("[admin] 创建管理员失败：${e::class.simpleName}: ${e.message}")
        false
    }

    override suspend fun count(): Int =
        postgres.fetchSql("SELECT COUNT(*) AS total FROM t_admin", emptyList())
            .firstOrNull()?.adminLong("total")?.toInt() ?: 0

    override suspend fun list(): List<AdminAccount> =
        postgres.fetchSql(
            "SELECT id, email, pwd_hash, created_at, role, totp_secret, token_version, disabled " +
                "FROM t_admin ORDER BY email ASC",
            emptyList(),
        ).map { it.toAccount() }

    override suspend fun update(account: AdminAccount): Boolean =
        db.execSQL(
            """
            UPDATE t_admin
               SET email = ?, pwd_hash = ?, role = ?, token_version = ?, disabled = ?,
                   totp_secret = NULLIF(?, '')
             WHERE id = ?
            """.trimIndent(),
            listOf(
                account.email,
                account.passwordHash,
                account.role,
                account.tokenVersion,
                account.disabled,
                account.totpSecret ?: "",
                account.id,
            ),
        ) > 0

    override suspend fun delete(id: String): Boolean =
        db.execSQL("DELETE FROM t_admin WHERE id = ?", listOf(id)) > 0
}

/**
 * 管理后台的数据访问（PostgreSQL）。
 *
 * 用户列表用一条 SQL 完成邮箱、订阅与筛选，避免 N+1；审计、会话、设备等按 id/时间分页。
 */
class PgAdminRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : AdminRepository {

    override suspend fun usersPage(
        after: String?,
        query: String?,
        limit: Int,
        filter: AdminUserFilter,
    ): List<AdminUserRow> {
        val (where, args) = userWhere(after, query, filter)
        val sql = "$USER_SELECT $where ORDER BY u.id ASC LIMIT ?"
        val rows = postgresFetch(sql, args + limit)
        return rows.mapNotNull { it.toUserRow() }
    }

    override suspend fun user(id: String): AdminUserRow? =
        postgresFetch("$USER_SELECT WHERE u.id = ? LIMIT 1", listOf(id)).firstOrNull()?.toUserRow()

    private fun userWhere(after: String?, query: String?, filter: AdminUserFilter): Pair<String, List<Any>> {
        val clauses = mutableListOf("1 = 1")
        val args = mutableListOf<Any>()
        if (after != null) {
            clauses += "u.id > ?"
            args += after
        }
        if (!query.isNullOrBlank()) {
            clauses += "EXISTS (SELECT 1 FROM t_identity iq WHERE iq.user_id = u.id AND iq.kind = 'email' AND iq.value ILIKE ?)"
            args += "%${query.trim()}%"
        }
        val statusFilter = filter.status
        if (statusFilter != null) {
            clauses += "u.status = ?"
            args += statusFilter
        }
        val now = filter.now
        val planFilter = filter.plan
        if (planFilter != null) {
            clauses += "(CASE WHEN s.expires_at IS NOT NULL AND s.expires_at > ? THEN s.plan ELSE 'free' END) = ?"
            args += now
            args += planFilter
        }
        val expiringDays = filter.expiringDays
        if (expiringDays != null) {
            clauses += "s.expires_at IS NOT NULL AND s.expires_at > ? AND s.expires_at <= ?"
            args += now
            args += now + expiringDays.toLong() * AdminService.MILLIS_PER_DAY
        }
        if (filter.expired == true) {
            clauses += "s.expires_at IS NOT NULL AND s.expires_at <= ?"
            args += now
        } else if (filter.expired == false) {
            clauses += "(s.expires_at IS NULL OR s.expires_at > ?)"
            args += now
        }
        return "WHERE " + clauses.joinToString(" AND ") to args
    }

    override suspend fun userCount(filter: AdminUserFilter, query: String?): Int {
        val (where, args) = userWhere(null, query, filter)
        val sql = """
            SELECT COUNT(*) AS total
              FROM t_user u
              LEFT JOIN t_subscription s ON s.user_id = u.id
              $where
        """.trimIndent()
        return postgresFetch(sql, args).firstOrNull()?.adminLong("total")?.toInt() ?: 0
    }

    private fun ResultSet.Row.toUserRow(): AdminUserRow = AdminUserRow(
        id = adminString("id"),
        email = adminString("email"),
        status = adminString("status"),
        quotaBytes = adminLong("quota_bytes"),
        usedBytes = adminLong("used_bytes"),
        pendingBytes = adminLong("pending_bytes"),
        createdAt = adminLong("created_at"),
        plan = adminStringOrNull("sub_plan"),
        planStartedAt = adminLongOrNull("sub_started_at"),
        planExpiresAt = adminLongOrNull("sub_expires_at"),
        planSource = adminStringOrNull("sub_source"),
    )

    override suspend fun putSubscription(subscription: Subscription) {
        // t_subscription 以 user_id 为主键，一条 upsert 覆盖；快照字段一起写进去。
        db.execSQL(
            """
            INSERT INTO t_subscription (
                user_id, plan, started_at, expires_at, source,
                quota_bytes, traffic_bytes, max_devices,
                allow_stream, max_bitrate, allow_download, grace_until
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (user_id) DO UPDATE
               SET plan = EXCLUDED.plan,
                   started_at = EXCLUDED.started_at,
                   expires_at = EXCLUDED.expires_at,
                   source = EXCLUDED.source,
                   quota_bytes = EXCLUDED.quota_bytes,
                   traffic_bytes = EXCLUDED.traffic_bytes,
                   max_devices = EXCLUDED.max_devices,
                   allow_stream = EXCLUDED.allow_stream,
                   max_bitrate = EXCLUDED.max_bitrate,
                   allow_download = EXCLUDED.allow_download,
                   grace_until = EXCLUDED.grace_until
            """.trimIndent(),
            listOf(
                subscription.userId,
                subscription.plan,
                subscription.startedAt,
                subscription.expiresAt,
                subscription.source,
                subscription.quotaBytes,
                subscription.trafficBytes,
                subscription.maxDevices,
                subscription.allowStream,
                subscription.maxBitrate,
                subscription.allowDownload,
                subscription.graceUntil,
            ),
        )
    }

    override suspend fun deleteSubscription(userId: String) {
        db.execSQL("DELETE FROM t_subscription WHERE user_id = ?", listOf(userId))
    }

    override suspend fun setQuotaBytes(userId: String, quotaBytes: Long): Boolean =
        db.execSQL(
            "UPDATE t_user SET quota_bytes = ?, updated_at = ? WHERE id = ?",
            listOf(quotaBytes, epochMillis(), userId),
        ) > 0

    override suspend fun setStatus(userId: String, status: String): Boolean =
        db.execSQL(
            "UPDATE t_user SET status = ?, updated_at = ? WHERE id = ?",
            listOf(status, epochMillis(), userId),
        ) > 0

    override suspend fun usage(userId: String, fromDay: String, toDay: String): List<UsageRow> =
        db.form(UsageTable)
            .select(UsageTable.day, UsageTable.bytesOut, UsageTable.bytesIn)
            .where { UsageTable.userId eq userId }
            .toList()
            .map { UsageRow(it[UsageTable.day], it[UsageTable.bytesOut], it[UsageTable.bytesIn]) }
            .filter { it.day in fromDay..toDay }
            .sortedBy { it.day }

    override suspend fun sessions(userId: String): List<AdminSessionRow> =
        postgresFetch(
            "SELECT id, device_id, user_agent, expires_at, last_seen_at, created_at, revoked_at " +
                "FROM t_session WHERE user_id = ? ORDER BY created_at DESC LIMIT 200",
            listOf(userId),
        ).map {
            AdminSessionRow(
                id = it.adminString("id"),
                deviceId = it.adminString("device_id"),
                userAgent = it.adminStringOrNull("user_agent"),
                expiresAt = it.adminLong("expires_at"),
                lastSeenAt = it.adminLong("last_seen_at"),
                createdAt = it.adminLong("created_at"),
                revokedAt = it.adminLongOrNull("revoked_at"),
            )
        }

    override suspend fun revokeSession(userId: String, sessionId: String, now: Long): Boolean =
        db.execSQL(
            "UPDATE t_session SET revoked_at = ? WHERE id = ? AND user_id = ? AND revoked_at IS NULL",
            listOf(now, sessionId, userId),
        ) > 0

    override suspend fun revokeAllSessions(userId: String, now: Long): Int =
        db.execSQL(
            "UPDATE t_session SET revoked_at = ? WHERE user_id = ? AND revoked_at IS NULL",
            listOf(now, userId),
        ).toInt()

    override suspend fun devices(userId: String): List<AdminDeviceRow> =
        postgresFetch(
            "SELECT id, name, last_seen, created_at FROM t_device WHERE user_id = ? ORDER BY last_seen DESC LIMIT 200",
            listOf(userId),
        ).map {
            AdminDeviceRow(
                id = it.adminString("id"),
                name = it.adminStringOrNull("name"),
                lastSeen = it.adminLong("last_seen"),
                createdAt = it.adminLong("created_at"),
            )
        }

    override suspend fun subscriptionHistory(userId: String): List<SubscriptionEvent> =
        postgresFetch(
            "SELECT id, user_id, action, plan, days, started_at, expires_at, source, admin_id, detail, created_at " +
                "FROM t_subscription_event WHERE user_id = ? ORDER BY id DESC LIMIT 200",
            listOf(userId),
        ).map {
            SubscriptionEvent(
                id = it.adminLong("id"),
                userId = it.adminString("user_id"),
                action = it.adminString("action"),
                plan = it.adminStringOrNull("plan"),
                days = it.adminIntOrNull("days"),
                startedAt = it.adminLongOrNull("started_at"),
                expiresAt = it.adminLongOrNull("expires_at"),
                source = it.adminStringOrNull("source"),
                adminId = it.adminStringOrNull("admin_id"),
                detail = it.adminStringOrNull("detail"),
                createdAt = it.adminLong("created_at"),
            )
        }

    override suspend fun appendSubscriptionEvent(event: SubscriptionEvent) {
        db.execSQL(
            """
            INSERT INTO t_subscription_event (
                user_id, action, plan, days, started_at, expires_at, source, admin_id, detail, created_at
            ) VALUES (?, ?, NULLIF(?, ''), NULLIF(?, -1), NULLIF(?, -1), NULLIF(?, -1), NULLIF(?, ''), NULLIF(?, ''), ?, ?)
            """.trimIndent(),
            listOf(
                event.userId,
                event.action,
                event.plan ?: "",
                event.days ?: -1,
                event.startedAt ?: -1L,
                event.expiresAt ?: -1L,
                event.source ?: "",
                event.adminId ?: "",
                event.detail ?: "",
                event.createdAt,
            ),
        )
    }

    override suspend fun subscriptionsByPlanCount(code: String): Int =
        postgresFetch("SELECT COUNT(*) AS total FROM t_subscription WHERE plan = ?", listOf(code))
            .firstOrNull()?.adminLong("total")?.toInt() ?: 0

    private suspend fun postgresFetch(sql: String, args: List<Any>): List<ResultSet.Row> =
        postgres.fetchAll(adminStatement(sql, args)).getOrThrow().rows

    private companion object {
        const val USER_SELECT = """
            SELECT u.id, u.status, u.quota_bytes, u.used_bytes, u.pending_bytes, u.created_at,
                   COALESCE((SELECT i.value FROM t_identity i
                              WHERE i.user_id = u.id AND i.kind = 'email'
                              ORDER BY i.is_primary DESC, i.created_at ASC LIMIT 1), '') AS email,
                   s.plan AS sub_plan, s.started_at AS sub_started_at,
                   s.expires_at AS sub_expires_at, s.source AS sub_source
              FROM t_user u
              LEFT JOIN t_subscription s ON s.user_id = u.id
        """
    }
}

/** 审计日志（`t_audit`）。只追加、不修改、不删除。 */
class PgAuditRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : AuditRepository {

    override suspend fun append(
        adminId: String,
        action: String,
        target: String?,
        detail: String?,
        now: Long,
    ) {
        db.execSQL(
            "INSERT INTO t_audit (admin_id, action, target, detail, created_at) VALUES (?, ?, NULLIF(?, ''), NULLIF(?, ''), ?)",
            listOf(adminId, action, target ?: "", detail ?: "", now),
        )
    }

    override suspend fun page(filter: AuditFilter, limit: Int, offset: Int): List<AdminAuditEntry> {
        val (where, args) = auditWhere(filter)
        val rows = postgres.fetchSql(
            "SELECT id, admin_id, action, target, detail, created_at FROM t_audit $where " +
                "ORDER BY id DESC LIMIT ? OFFSET ?",
            args + limit + offset,
        )
        return rows.map {
            AdminAuditEntry(
                id = it.adminLong("id"),
                adminId = it.adminString("admin_id"),
                action = it.adminString("action"),
                target = it.adminStringOrNull("target"),
                detail = it.adminStringOrNull("detail"),
                createdAt = it.adminLong("created_at"),
            )
        }
    }

    override suspend fun count(filter: AuditFilter): Int {
        val (where, args) = auditWhere(filter)
        return postgres.fetchSql("SELECT COUNT(*) AS total FROM t_audit $where", args)
            .firstOrNull()?.adminLong("total")?.toInt() ?: 0
    }

    private fun auditWhere(filter: AuditFilter): Pair<String, List<Any>> {
        val clauses = mutableListOf("1 = 1")
        val args = mutableListOf<Any>()
        val adminId = filter.adminId
        if (adminId != null) {
            clauses += "admin_id = ?"
            args += adminId
        }
        val action = filter.action
        if (action != null) {
            clauses += "action = ?"
            args += action
        }
        val target = filter.target
        if (target != null) {
            clauses += "target = ?"
            args += target
        }
        val from = filter.from
        if (from != null) {
            clauses += "created_at >= ?"
            args += from
        }
        val to = filter.to
        if (to != null) {
            clauses += "created_at <= ?"
            args += to
        }
        return "WHERE " + clauses.joinToString(" AND ") to args
    }
}

/** 直接执行原生查询的薄封装；只有 server-native 内部使用。 */
internal suspend fun PostgreSQL.fetchSql(sql: String, args: List<Any>): List<ResultSet.Row> =
    fetchAll(adminStatement(sql, args)).getOrThrow().rows
