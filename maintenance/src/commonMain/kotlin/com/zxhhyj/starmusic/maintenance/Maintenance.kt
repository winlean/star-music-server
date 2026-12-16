package com.zxhhyj.starmusic.maintenance

/** 超时未完成的待上传记录。 */
data class StaleUpload(
    val id: String,
    val objectKey: String,
    val userId: String,
    val sizeBytes: Long,
    val coverKey: String? = null,
)

/** 可以物理删除的软删曲目。 */
data class PurgedTrack(
    val id: String,
    val objectKeys: List<String>,
)

/** 一次清理的结果。 */
data class CleanupReport(
    val candidates: Int,
    val objectsDeleted: Int,
    val objectsFailed: Int,
    val rowsDeleted: Int,
) {
    val nothingToDo: Boolean get() = candidates == 0
}

/** 对象存储（COS）。删除返回失败的对象 key——失败时对应行必须保留，下轮重试。 */
interface ObjectStorage {
    suspend fun delete(keys: List<String>): Set<String>
}

/**
 * 未配置对象存储时的兜底：**拒绝删除**并报告全部 key 失败。
 *
 * 这里不能"报成功"：清理逻辑只在对象确认删除后才删数据库行，谎报成功会造成
 * 「数据库行没了、对象还在」的不可恢复状态。worker 在 COS 缺失时也不会调用到这里。
 */
class LoggingObjectStorage(private val log: (String) -> Unit = ::println) : ObjectStorage {
    override suspend fun delete(keys: List<String>): Set<String> {
        if (keys.isNotEmpty()) log("[storage] 对象存储未配置：拒绝删除 ${keys.size} 个对象，保留数据库记录")
        return keys.toSet()
    }
}

data class StorageUsageSnapshot(val usedBytes: Long, val revision: Long)

/** 一个等待删除的孤儿对象（上传失败后已写入、但没有任何曲目引用的 key）。 */
data class OrphanObject(val key: String, val userId: String, val attempts: Int)

/**
 * 孤儿对象回收队列。
 *
 * 上传/提交失败时如果对象删除也失败，key 必须先落库；否则 worker 永远不知道该删什么。
 * `object_key` 是主键，重复入队应当是 no-op。
 */
interface ObjectGcRepository {
    suspend fun enqueue(key: String, userId: String, reason: String, now: Long)
    suspend fun due(limit: Int): List<OrphanObject>
    suspend fun markDeleted(keys: List<String>)
    suspend fun markFailed(keys: List<String>)
}

data class OrphanReport(
    val candidates: Int,
    val deleted: Int,
    val failed: Int,
) {
    val nothingToDo: Boolean get() = candidates == 0
}

interface MaintenanceRepository {
    /** 原子标记超时 pending 为 cancelled，同时返回待重试清理的超时 cancelled。 */
    suspend fun staleUploads(now: Long, limit: Int): List<StaleUpload>

    /** 仅删除 cancelled 记录，同时释放记录对应的预占；返回实际删除数。 */
    suspend fun deleteUploads(uploads: List<StaleUpload>): Int

    /** 软删时间早于 [cutoff] 的曲目。 */
    suspend fun tracksDeletedBefore(cutoff: Long, limit: Int): List<PurgedTrack>
    suspend fun deleteTracks(ids: List<String>)

    /** 按 id 升序翻页取用户 id，供存储对账遍历。 */
    suspend fun userIdsPage(after: String?, limit: Int): List<String>

    /** 用户没有在途预占时才开始对账。 */
    suspend fun usageSnapshot(userId: String): StorageUsageSnapshot?

    /** 只在快照仍有效且没有在途预占时修正 used，避免覆盖并发上传带来的增量。 */
    suspend fun setUsedBytes(userId: String, snapshot: StorageUsageSnapshot, usedBytes: Long): Boolean
}

/**
 * 两个清理任务。
 *
 * 顺序刻意是「先删对象、再删行」：对象删失败时行还在，下一轮可以重试；
 * 反过来会留下永远没人认领的孤儿对象（也就永远扣着用户的配额）。
 */
class MaintenanceService(
    private val repository: MaintenanceRepository,
    private val storage: ObjectStorage,
    private val uploadTtlMillis: Long = 24L * 60 * 60 * 1000,
    private val deletedTrackGraceMillis: Long = 7L * 24 * 60 * 60 * 1000,
    private val batchSize: Int = 200,
) {

    /** 清理超时未完成的 pending 上传。 */
    suspend fun purgeStaleUploads(now: Long): CleanupReport {
        val stale = repository.staleUploads(now, batchSize)
        if (stale.isEmpty()) return CleanupReport(0, 0, 0, 0)

        val keys = stale.flatMap { listOfNotNull(it.objectKey, it.coverKey) }
        val failed = storage.delete(keys)
        val deletable = stale.filter { upload ->
            upload.objectKey !in failed && upload.coverKey !in failed
        }
        val rowsDeleted = repository.deleteUploads(deletable)
        return CleanupReport(
            candidates = stale.size,
            objectsDeleted = keys.size - failed.size,
            objectsFailed = failed.size,
            rowsDeleted = rowsDeleted,
        )
    }

    /** 物理删除超过保留期的软删曲目（连同原文件、预览、封面）。 */
    suspend fun purgeDeletedTracks(now: Long): CleanupReport {
        val cutoff = now - deletedTrackGraceMillis
        val tracks = repository.tracksDeletedBefore(cutoff, batchSize)
        if (tracks.isEmpty()) return CleanupReport(0, 0, 0, 0)

        val allKeys = tracks.flatMap { it.objectKeys }
        val failed = storage.delete(allKeys)
        val deletable = tracks.filter { track -> track.objectKeys.none { it in failed } }
        repository.deleteTracks(deletable.map { it.id })
        return CleanupReport(
            candidates = tracks.size,
            objectsDeleted = allKeys.size - failed.size,
            objectsFailed = failed.size,
            rowsDeleted = deletable.size,
        )
    }

    /**
     * 回收上传失败遗留的孤儿对象（例如提交失败时删不掉的封面）。
     *
     * 删除成功的 key 从队列移除；失败的累加 attempts 留待下一轮，绝不静默丢弃。
     */
    suspend fun purgeOrphanObjects(gc: ObjectGcRepository, limit: Int = batchSize): OrphanReport {
        val due = gc.due(limit)
        if (due.isEmpty()) return OrphanReport(0, 0, 0)
        val failed = storage.delete(due.map { it.key })
        val deleted = due.map { it.key }.filterNot { it in failed }
        if (deleted.isNotEmpty()) gc.markDeleted(deleted)
        if (failed.isNotEmpty()) gc.markFailed(failed.toList())
        return OrphanReport(candidates = due.size, deleted = deleted.size, failed = failed.size)
    }
}

/** 内存实现：测试用。 */
class InMemoryMaintenanceRepository(
    private val uploads: MutableMap<String, Pair<StaleUpload, Long>> = mutableMapOf(),
    private val tracks: MutableMap<String, Pair<PurgedTrack, Long>> = mutableMapOf(),
    private val usedBytes: MutableMap<String, Long> = mutableMapOf(),
) : MaintenanceRepository {
    private val cancelled = mutableSetOf<String>()
    private val pendingBytes = mutableMapOf<String, Long>()
    private val revisions = mutableMapOf<String, Long>()

    fun addPendingUpload(upload: StaleUpload, expiresAt: Long) {
        uploads[upload.id] = upload to expiresAt
        pendingBytes[upload.userId] = pendingBytesOf(upload.userId) + upload.sizeBytes
        bumpRevision(upload.userId)
    }

    fun pendingBytesOf(userId: String): Long = pendingBytes[userId] ?: 0L

    private fun bumpRevision(userId: String) {
        revisions[userId] = (revisions[userId] ?: 0L) + 1
    }

    fun addDeletedTrack(track: PurgedTrack, deletedAt: Long) {
        tracks[track.id] = track to deletedAt
    }

    override suspend fun staleUploads(now: Long, limit: Int): List<StaleUpload> =
        uploads.values.filter { it.second <= now }.map { it.first }.take(limit).onEach { cancelled.add(it.id) }

    override suspend fun deleteUploads(uploads: List<StaleUpload>): Int {
        var deleted = 0
        for (upload in uploads) {
            if (!cancelled.remove(upload.id)) continue
            if (this.uploads.remove(upload.id) == null) continue
            pendingBytes[upload.userId] = (pendingBytesOf(upload.userId) - upload.sizeBytes).coerceAtLeast(0L)
            bumpRevision(upload.userId)
            deleted++
        }
        return deleted
    }

    override suspend fun tracksDeletedBefore(cutoff: Long, limit: Int): List<PurgedTrack> =
        tracks.values.filter { it.second <= cutoff }.map { it.first }.take(limit)

    override suspend fun deleteTracks(ids: List<String>) {
        ids.forEach { tracks.remove(it) }
    }

    fun uploadCount(): Int = uploads.size

    fun trackCount(): Int = tracks.size

    /** 预置一个用户的已用量，便于对账测试。 */
    fun seedUsedBytes(userId: String, bytes: Long) {
        usedBytes[userId] = bytes
    }

    fun usedBytesOf(userId: String): Long? = usedBytes[userId]

    override suspend fun userIdsPage(after: String?, limit: Int): List<String> =
        usedBytes.keys
            .filter { after == null || it > after }
            .sorted()
            .take(limit)

    override suspend fun usageSnapshot(userId: String): StorageUsageSnapshot? =
        if (pendingBytesOf(userId) != 0L) null else usedBytes[userId]?.let { StorageUsageSnapshot(it, revisions[userId] ?: 0L) }

    override suspend fun setUsedBytes(userId: String, snapshot: StorageUsageSnapshot, usedBytes: Long): Boolean {
        if (usageSnapshot(userId) != snapshot) return false
        this.usedBytes[userId] = usedBytes
        bumpRevision(userId)
        return true
    }
}
