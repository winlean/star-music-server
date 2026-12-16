@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.maintenance.MaintenanceRepository
import com.zxhhyj.starmusic.maintenance.ObjectGcRepository
import com.zxhhyj.starmusic.maintenance.OrphanObject
import com.zxhhyj.starmusic.maintenance.PurgedTrack
import com.zxhhyj.starmusic.maintenance.StaleUpload
import com.zxhhyj.starmusic.maintenance.StorageUsageSnapshot
import com.zxhhyj.storm.crud.delete
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.lte
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.isNotNull
import com.zxhhyj.storm.dsl.SortOrder

/** 维护任务的数据访问：两步都是「查候选 → 删行」，对象删除由 [com.zxhhyj.starmusic.maintenance.ObjectStorage] 负责。 */
class PgMaintenanceRepository(private val db: ReadWriteDatabase) : MaintenanceRepository {

    override suspend fun staleUploads(now: Long, limit: Int): List<StaleUpload> {
        val candidates = db.form(UploadTable)
            .select(UploadTable.id, UploadTable.objectKey, UploadTable.coverKey, UploadTable.userId, UploadTable.sizeBytes)
            .where {
                ((UploadTable.status eq "pending") or (UploadTable.status eq "cancelled")) and (UploadTable.expiresAt lte now)
            }
            .orderBy(UploadTable.expiresAt, SortOrder.ASC)
            .limit(limit)
            .toList()
            .map {
                StaleUpload(
                    it[UploadTable.id],
                    it[UploadTable.objectKey],
                    it[UploadTable.userId],
                    it[UploadTable.sizeBytes],
                    it.getOrNull(UploadTable.coverKey),
                )
            }
        return candidates.filter { upload ->
            db.execSQL(
                "UPDATE t_upload SET status = 'cancelled' WHERE id = ? AND status IN ('pending', 'cancelled') AND expires_at <= ?",
                listOf(upload.id, now),
            ) > 0
        }
    }

    override suspend fun deleteUploads(uploads: List<StaleUpload>): Int {
        if (uploads.isEmpty()) return 0
        val quotas = PgUserQuotaRepository(db)
        return db.transaction {
            var deleted = 0
            for (upload in uploads) {
                val removed = db.execSQL(
                    "DELETE FROM t_upload WHERE id = ? AND user_id = ? AND status = 'cancelled'",
                    listOf(upload.id, upload.userId),
                ) > 0
                if (removed) {
                    quotas.releasePending(upload.userId, upload.sizeBytes)
                    deleted++
                }
            }
            deleted
        }
    }

    override suspend fun tracksDeletedBefore(cutoff: Long, limit: Int): List<PurgedTrack> =
        db.form(TrackTable)
            .select(
                TrackTable.id,
                TrackTable.objectKey,
                TrackTable.previewKey,
                TrackTable.coverKey,
                TrackTable.deletedAt,
            )
            // deleted_at 是可空列，DSL 的比较算子只接受非空 Number；先按"已软删"筛出来，
            // 再用内存里的 cutoff 过滤（软删行数很小，且这里本来就有 limit）。
            .where { TrackTable.deletedAt.isNotNull() }
            .orderBy(TrackTable.deletedAt, SortOrder.ASC)
            .toList()
            .filter { (it.getOrNull(TrackTable.deletedAt) ?: Long.MAX_VALUE) <= cutoff }
            .take(limit)
            .map { row ->
                PurgedTrack(
                    id = row[TrackTable.id],
                    objectKeys = listOfNotNull(
                        row.getOrNull(TrackTable.objectKey),
                        row.getOrNull(TrackTable.previewKey),
                        row.getOrNull(TrackTable.coverKey),
                    ),
                )
            }

    override suspend fun deleteTracks(ids: List<String>) {
        if (ids.isEmpty()) return
        db.transaction {
            for (id in ids) {
                db.delete(TrackTable).where { TrackTable.id eq id }.execute()
            }
        }
    }

    override suspend fun userIdsPage(after: String?, limit: Int): List<String> {
        // Storm 的比较算子只接受 Number，varchar 主键没有 `gt`/`gte`，
        // 所以在内存里按 id 排序后再切页。对账是运维任务，用户量在几千级，
        // 一次多取 SCAN_LIMIT 个 id 的成本可以忽略。
        val ids = db.form(UserTable)
            .select(UserTable.id)
            .orderBy(UserTable.id, SortOrder.ASC)
            .limit(SCAN_LIMIT)
            .toList()
            .map { it[UserTable.id] }
        return ids.filter { after == null || it > after }.take(limit)
    }

    override suspend fun usageSnapshot(userId: String): StorageUsageSnapshot? =
        db.form(UserTable)
            .select(UserTable.usedBytes, UserTable.updatedAt)
            .where { (UserTable.id eq userId) and (UserTable.pendingBytes eq 0L) }
            .firstOrNull()
            ?.let { StorageUsageSnapshot(it[UserTable.usedBytes], it[UserTable.updatedAt]) }

    override suspend fun setUsedBytes(userId: String, snapshot: StorageUsageSnapshot, usedBytes: Long): Boolean =
        db.execSQL(
            """
            UPDATE t_user SET used_bytes = ?, updated_at = GREATEST(updated_at + 1, ?)
            WHERE id = ? AND pending_bytes = 0 AND used_bytes = ? AND updated_at = ?
            """.trimIndent(),
            listOf(usedBytes, epochMillis(), userId, snapshot.usedBytes, snapshot.revision),
        ) > 0

    private companion object {

        /** 对账遍历时一次最多取多少个用户 id。 */
        const val SCAN_LIMIT = 5000
    }
}

/**
 * 孤儿对象回收队列的 PostgreSQL 实现。
 *
 * 入队幂等（主键冲突即 no-op）；worker 删除成功后出队，失败累加 attempts 留待下一轮。
 */
class PgObjectGcRepository(private val db: ReadWriteDatabase) : ObjectGcRepository {

    override suspend fun enqueue(key: String, userId: String, reason: String, now: Long) {
        db.execSQL(
            "INSERT INTO t_object_gc (object_key, user_id, reason, attempts, created_at) " +
                    "VALUES (?, ?, ?, 0, ?) ON CONFLICT (object_key) DO NOTHING",
            listOf(key, userId, reason, now),
        )
    }

    override suspend fun due(limit: Int): List<OrphanObject> =
        db.form(ObjectGcTable)
            .select(ObjectGcTable.objectKey, ObjectGcTable.userId, ObjectGcTable.attempts)
            .orderBy(ObjectGcTable.createdAt, SortOrder.ASC)
            .limit(limit)
            .toList()
            .map { OrphanObject(it[ObjectGcTable.objectKey], it[ObjectGcTable.userId], it[ObjectGcTable.attempts]) }

    override suspend fun markDeleted(keys: List<String>) {
        keys.forEach { key -> db.execSQL("DELETE FROM t_object_gc WHERE object_key = ?", listOf(key)) }
    }

    override suspend fun markFailed(keys: List<String>) {
        keys.forEach { key -> db.execSQL("UPDATE t_object_gc SET attempts = attempts + 1 WHERE object_key = ?", listOf(key)) }
    }
}
