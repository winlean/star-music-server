@file:OptIn(ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.billing.QuotaSnapshot
import com.zxhhyj.starmusic.billing.QuotaStore
import com.zxhhyj.storm.ExperimentalStormApi
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq

/**
 * 配额仓储：靠一条带条件的 UPDATE 保证原子性，绝不「先查再写」。
 *
 * 这三个更新涉及列与列之间的算术（`used + pending + n <= quota`、`GREATEST(...)`），
 * Storm 的 DSL 目前不能表达列间运算，所以用参数化原生 SQL；它仍走 Storm 的驱动，
 * 与其它仓储共用同一个连接池和事务。
 */
class PgQuotaStore(private val db: ReadWriteDatabase) : QuotaStore {

    override suspend fun snapshot(userId: String): QuotaSnapshot? =
        db.form(UserTable)
            .select(UserTable.quotaBytes, UserTable.usedBytes, UserTable.pendingBytes)
            .where { UserTable.id eq userId }
            .firstOrNull()
            ?.let { row ->
                QuotaSnapshot(
                    totalBytes = row[UserTable.quotaBytes],
                    usedBytes = row[UserTable.usedBytes],
                    pendingBytes = row[UserTable.pendingBytes],
                )
            }

    override suspend fun tryReserve(userId: String, bytes: Long): Boolean {
        val affected = db.execSQL(
            """
            UPDATE t_user
               SET pending_bytes = pending_bytes + ?
             WHERE id = ?
               AND used_bytes + pending_bytes + ? <= quota_bytes
            """.trimIndent(),
            listOf(bytes, userId, bytes),
        )
        return affected > 0
    }

    override suspend fun release(userId: String, bytes: Long) {
        db.execSQL(
            "UPDATE t_user SET pending_bytes = GREATEST(pending_bytes - ?, 0) WHERE id = ?",
            listOf(bytes, userId),
        )
    }

    override suspend fun commit(userId: String, reservedBytes: Long, actualBytes: Long): Boolean {
        val affected = db.execSQL(
            """
            UPDATE t_user
               SET pending_bytes = GREATEST(pending_bytes - ?, 0),
                   used_bytes    = used_bytes + ?
             WHERE id = ?
               AND used_bytes + GREATEST(pending_bytes - ?, 0) + ? <= quota_bytes
            """.trimIndent(),
            listOf(reservedBytes, actualBytes, userId, reservedBytes, actualBytes),
        )
        return affected > 0
    }
}
