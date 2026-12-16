package com.zxhhyj.starmusic.maintenance

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 未配置对象存储时的安全边界。
 *
 * 回归背景：worker 曾用 [LoggingObjectLister]（返回空列表）做对账，把用户 `used_bytes`
 * 从 1048576 改成 0；也曾用 [LoggingObjectStorage]（谎报删除成功）删掉数据库行而对象仍在。
 * 现在这两个兜底必须 fail closed。
 */
class NoStorageSafetyTest {

    private val now = 1_800_000_000_000L
    private val day = 24L * 60 * 60 * 1000

    @Test
    fun `logging storage refuses deletes so cleanup keeps database rows`() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        repo.addDeletedTrack(
            PurgedTrack("t1", listOf("u/u1/t1", "u/u1/t1.cover")),
            deletedAt = now - 8 * day,
        )
        repo.addPendingUpload(
            StaleUpload("up1", "u/u1/up1", "u1", 100),
            expiresAt = now - day,
        )
        val service = MaintenanceService(repo, LoggingObjectStorage())

        val tracks = service.purgeDeletedTracks(now)
        assertEquals(2, tracks.objectsFailed, "两个对象都必须报告删除失败")
        assertEquals(0, tracks.rowsDeleted, "对象没删掉时不允许删除数据库行")
        assertEquals(1, repo.trackCount())

        val uploads = service.purgeStaleUploads(now)
        assertEquals(1, uploads.objectsFailed)
        assertEquals(0, uploads.rowsDeleted)
        assertEquals(1, repo.uploadCount())
        assertEquals(100L, repo.pendingBytesOf("u1"), "预占不能被释放")
    }

    @Test
    fun `logging lister refuses reconcile and never rewrites used bytes`() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        repo.seedUsedBytes("u1", 1_048_576L)
        val reconcile = ReconcileService(repo, LoggingObjectLister())

        val error = assertFailsWith<IllegalStateException> { reconcile.reconcileAll() }
        assertTrue("not configured" in error.message.orEmpty())
        assertEquals(1_048_576L, repo.usedBytesOf("u1"), "对账失败时 used_bytes 必须保持原值")
    }

    @Test
    fun `orphan objects stay queued while deletes fail and leave after success`() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        val gc = InMemoryGcRepository()
        gc.enqueue("cover/1", "u1", "cover", now)
        gc.enqueue("cover/2", "u1", "cover", now)

        val failing = MaintenanceService(repo, LoggingObjectStorage())
        val blocked = failing.purgeOrphanObjects(gc)
        assertEquals(2, blocked.candidates)
        assertEquals(0, blocked.deleted)
        assertEquals(2, blocked.failed)
        assertEquals(2, gc.due(10).size, "删除失败时记录必须保留")
        assertEquals(listOf(1, 1), gc.due(10).map { it.attempts })

        val working = MaintenanceService(repo, object : ObjectStorage {
            override suspend fun delete(keys: List<String>): Set<String> = emptySet()
        })
        val done = working.purgeOrphanObjects(gc)
        assertEquals(2, done.deleted)
        assertEquals(0, done.failed)
        assertTrue(gc.due(10).isEmpty())
    }
}

/** 测试用 GC 队列：主键幂等语义与 PostgreSQL 实现一致。 */
private class InMemoryGcRepository : ObjectGcRepository {
    private class Entry(val key: String, val userId: String, var attempts: Int, val createdAt: Long)
    private val entries = LinkedHashMap<String, Entry>()

    override suspend fun enqueue(key: String, userId: String, reason: String, now: Long) {
        entries.putIfAbsent(key, Entry(key, userId, 0, now))
    }

    override suspend fun due(limit: Int): List<OrphanObject> =
        entries.values.sortedBy { it.createdAt }.take(limit).map { OrphanObject(it.key, it.userId, it.attempts) }

    override suspend fun markDeleted(keys: List<String>) {
        keys.forEach { entries.remove(it) }
    }

    override suspend fun markFailed(keys: List<String>) {
        keys.forEach { entries[it]?.attempts = (entries[it]?.attempts ?: 0) + 1 }
    }
}
