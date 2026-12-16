@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.Quota
import com.zxhhyj.starmusic.library.QuotaRepository
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.TransferError
import com.zxhhyj.starmusic.library.Upload
import com.zxhhyj.starmusic.library.UploadRepository
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class PgUploadRepository(
    private val db: ReadWriteDatabase,
    postgres: PostgreSQL,
) : UploadRepository {
    private val quotas = PgUserQuotaRepository(db)
    private val tracks = PgTrackRepository(db, postgres)
    // Storm alpha01 tracks transaction nesting on the database instance, not per coroutine.
    private val transactions = Mutex()

    private suspend fun <T> transaction(block: suspend () -> T): T = transactions.withLock {
        db.transaction {
            db.execSQL("SET LOCAL lock_timeout = '5s'")
            db.execSQL("SET LOCAL statement_timeout = '8s'")
            block()
        }
    }

    override suspend fun reserve(upload: Upload, allowOverQuota: Boolean, totalCapacityBytes: Long) = transaction {
        // Serialize reservations across data instances without holding locks during network transfers.
        db.execSQL("LOCK TABLE t_user IN SHARE ROW EXCLUSIVE MODE")
        val committed = quotas.totalCommittedBytes()
        if (committed > totalCapacityBytes || upload.sizeBytes > totalCapacityBytes - committed) {
            throw TransferError.CapacityExhausted
        }
        if (!quotas.reserve(upload.userId, upload.sizeBytes, allowOverQuota)) throw TransferError.QuotaExceeded
        db.insert(UploadTable) {
            this[UploadTable.id] = upload.id
            this[UploadTable.userId] = upload.userId
            this[UploadTable.objectKey] = upload.objectKey
            this[UploadTable.sizeBytes] = upload.sizeBytes
            this[UploadTable.status] = "pending"
            this[UploadTable.expiresAt] = upload.expiresAt
            this[UploadTable.createdAt] = upload.createdAt
        }
        Unit
    }

    override suspend fun complete(upload: Upload, track: Track, now: Long): Boolean = transaction {
        val claimed = db.execSQL(
            "UPDATE t_upload SET status = 'done' WHERE id = ? AND user_id = ? AND status = 'pending' AND expires_at > ?",
            listOf(upload.id, upload.userId, now),
        ) > 0
        if (!claimed) return@transaction false
        tracks.insert(track)
        quotas.commitPending(upload.userId, upload.sizeBytes)
        true
    }

    override suspend fun attachCover(upload: Upload, coverKey: String): Boolean = db.execSQL(
        "UPDATE t_upload SET cover_key = ? WHERE id = ? AND user_id = ? AND status = 'pending'",
        listOf(coverKey, upload.id, upload.userId),
    ) > 0

    override suspend fun cancel(upload: Upload): Boolean = db.execSQL(
        "UPDATE t_upload SET status = 'cancelled' WHERE id = ? AND user_id = ? AND status = 'pending'",
        listOf(upload.id, upload.userId),
    ) > 0

    override suspend fun releaseCancelled(upload: Upload): Boolean = transaction {
        val deleted = db.execSQL(
            "DELETE FROM t_upload WHERE id = ? AND user_id = ? AND status = 'cancelled'",
            listOf(upload.id, upload.userId),
        ) > 0
        if (!deleted) return@transaction false
        quotas.releasePending(upload.userId, upload.sizeBytes)
        true
    }
}

/** 配额：预占 / 释放 / 结算，全部是单条 UPDATE。 */
class PgUserQuotaRepository(private val db: ReadWriteDatabase) : QuotaRepository {

    override suspend fun quota(userId: String): Quota =
        db.form(UserTable)
            .select(UserTable.quotaBytes, UserTable.usedBytes, UserTable.pendingBytes)
            .where { UserTable.id eq userId }
            .firstOrNull()
            ?.let { Quota(it[UserTable.quotaBytes], it[UserTable.usedBytes], it[UserTable.pendingBytes]) }
            ?: Quota(0, 0, 0)

    override suspend fun reserve(userId: String, bytes: Long, allowOverQuota: Boolean): Boolean =
        db.execSQL(
            """
            UPDATE t_user
               SET pending_bytes = pending_bytes + ?,
                   updated_at = GREATEST(updated_at + 1, ?)
             WHERE id = ?
               AND (? OR used_bytes::numeric + pending_bytes::numeric + ? <= quota_bytes)
            """.trimIndent(),
            listOf(bytes, epochMillis(), userId, allowOverQuota, bytes),
        ) > 0

    override suspend fun releasePending(userId: String, bytes: Long) {
        db.execSQL(
            "UPDATE t_user SET pending_bytes = GREATEST(pending_bytes - ?, 0), updated_at = GREATEST(updated_at + 1, ?) WHERE id = ?",
            listOf(bytes, epochMillis(), userId),
        )
    }

    override suspend fun commitPending(userId: String, bytes: Long) {
        db.execSQL(
            """
            UPDATE t_user
               SET pending_bytes = GREATEST(pending_bytes - ?, 0),
                   used_bytes = used_bytes + ?,
                    updated_at = GREATEST(updated_at + 1, ?)
             WHERE id = ?
            """.trimIndent(),
            listOf(bytes, bytes, epochMillis(), userId),
        )
    }

    override suspend fun usage(userId: String, fromDay: String, toDay: String): List<com.zxhhyj.starmusic.library.UsageRow> =
        db.form(UsageTable)
            .select(UsageTable.day, UsageTable.bytesOut, UsageTable.bytesIn)
            .where { UsageTable.userId eq userId }
            .toList()
            .map { com.zxhhyj.starmusic.library.UsageRow(it[UsageTable.day], it[UsageTable.bytesOut], it[UsageTable.bytesIn]) }
            .filter { it.day in fromDay..toDay }
            .sortedBy { it.day }

    override suspend fun trafficSince(userId: String, fromDay: String): Long =
        usage(userId, fromDay, "9999-12-31").sumOf { it.bytesOut }

    /**
     * 全站已占用。
     *
     * Storm 没有聚合函数，只能把两列拉回来在内存里加。用户量在几千级时一次几十 KB，
     * 相对"桶被悄悄撑爆"的风险完全值得；真到十万级再换 `SUM()` 的原生 SQL。
     */
    override suspend fun totalCommittedBytes(): Long =
        db.form(UserTable)
            .select(UserTable.usedBytes, UserTable.pendingBytes)
            .toList()
            .sumOf { it[UserTable.usedBytes] + it[UserTable.pendingBytes] }

    /**
     * 流量累加：**一条 upsert**，不先查再写。
     *
     * 播放/下载是并发路径，两条语句之间被别的请求插进来就会互相覆盖、丢计数。
     * `day` 是 DATE 列，参数显式转一次型，避免驱动把字符串按 text 传过去。
     */
    override suspend fun recordUsage(userId: String, day: String, bytesOut: Long, bytesIn: Long) {
        db.execSQL(
            """
            INSERT INTO t_usage_daily (user_id, day, bytes_out, bytes_in)
            VALUES (?, ?::date, ?, ?)
            ON CONFLICT (user_id, day) DO UPDATE
               SET bytes_out = t_usage_daily.bytes_out + EXCLUDED.bytes_out,
                   bytes_in  = t_usage_daily.bytes_in  + EXCLUDED.bytes_in
            """.trimIndent(),
            listOf(userId, day, bytesOut, bytesIn),
        )
    }
}
