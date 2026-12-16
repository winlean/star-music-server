package com.zxhhyj.starmusic.maintenance

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private class RecordingStorage(private val failing: Set<String> = emptySet()) : ObjectStorage {
    val deleted = mutableListOf<String>()
    override suspend fun delete(keys: List<String>): Set<String> {
        deleted += keys
        return keys.filter { it in failing }.toSet()
    }
}

class MaintenanceServiceTest {

    private val now = 1_800_000_000_000L

    @Test
    fun purgesStalePendingUploadsOnly() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        repo.addPendingUpload(StaleUpload("up1", "u/u1/a.mp3", "u1", 100), expiresAt = now - 1)
        repo.addPendingUpload(StaleUpload("up2", "u/u2/b.mp3", "u2", 200), expiresAt = now + 60_000)

        val storage = RecordingStorage()
        val report = MaintenanceService(repo, storage, uploadTtlMillis = 24 * 60 * 60 * 1000)
            .purgeStaleUploads(now)

        assertEquals(1, report.candidates)
        assertEquals(1, report.rowsDeleted)
        assertEquals(listOf("u/u1/a.mp3"), storage.deleted)
        assertEquals(1, repo.uploadCount(), "未过期的上传必须留下")
        assertEquals(0L, repo.pendingBytesOf("u1"))
        assertEquals(200L, repo.pendingBytesOf("u2"))
    }

    /** 对象删失败时行必须保留，否则对象永远没人认领。 */
    @Test
    fun keepsRowsWhenObjectDeletionFails() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        repo.addPendingUpload(StaleUpload("up1", "u/u1/a.mp3", "u1", 100), expiresAt = now - 1)

        val report = MaintenanceService(repo, RecordingStorage(failing = setOf("u/u1/a.mp3")))
            .purgeStaleUploads(now)

        assertEquals(0, report.rowsDeleted)
        assertEquals(1, report.objectsFailed)
        assertEquals(1, repo.uploadCount())
        assertEquals(100L, repo.pendingBytesOf("u1"))

        val retry = MaintenanceService(repo, RecordingStorage()).purgeStaleUploads(now)
        assertEquals(1, retry.rowsDeleted)
        assertEquals(0, repo.uploadCount())
        assertEquals(0L, repo.pendingBytesOf("u1"))
        assertTrue(MaintenanceService(repo, RecordingStorage()).purgeStaleUploads(now).nothingToDo)
    }

    @Test
    fun coverKeyOfCancelledUploadIsRecoveredByWorkerEvenAfterGcFailure() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        repo.addPendingUpload(
            StaleUpload("up1", "u/u1/a.mp3", "u1", 100, coverKey = "cover/up1"),
            expiresAt = now - 1,
        )
        val failingCover = RecordingStorage(failing = setOf("cover/up1"))
        val first = MaintenanceService(repo, failingCover).purgeStaleUploads(now)
        // 原件可删但封面失败：行与预占必须保留，不能丢失封面登记。
        assertEquals(listOf("u/u1/a.mp3", "cover/up1"), failingCover.deleted)
        assertEquals(0, first.rowsDeleted)
        assertEquals(1, first.objectsFailed)
        assertEquals(1, repo.uploadCount())
        assertEquals(100L, repo.pendingBytesOf("u1"))

        val retryStorage = RecordingStorage()
        val retry = MaintenanceService(repo, retryStorage).purgeStaleUploads(now)
        assertEquals(listOf("u/u1/a.mp3", "cover/up1"), retryStorage.deleted)
        assertEquals(1, retry.rowsDeleted)
        assertEquals(0, repo.uploadCount())
        assertEquals(0L, repo.pendingBytesOf("u1"))
    }

    @Test
    fun purgesSoftDeletedTracksAfterGracePeriod() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        val old = PurgedTrack("t1", listOf("u/u1/a.mp3", "u/u1/a.preview", "u/u1/a.cover"))
        val recent = PurgedTrack("t2", listOf("u/u1/b.mp3"))
        repo.addDeletedTrack(old, deletedAt = now - 8L * 24 * 60 * 60 * 1000)
        repo.addDeletedTrack(recent, deletedAt = now - 1L * 24 * 60 * 60 * 1000)

        val storage = RecordingStorage()
        val report = MaintenanceService(repo, storage).purgeDeletedTracks(now)

        assertEquals(1, report.candidates)
        assertEquals(3, report.objectsDeleted)
        assertEquals(listOf("u/u1/a.mp3", "u/u1/a.preview", "u/u1/a.cover"), storage.deleted)
        assertEquals(1, repo.trackCount(), "保留期内的软删曲目必须留下")
    }

    @Test
    fun emptySweepDoesNothing() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        val storage = RecordingStorage()
        val service = MaintenanceService(repo, storage)

        assertTrue(service.purgeStaleUploads(now).nothingToDo)
        assertTrue(service.purgeDeletedTracks(now).nothingToDo)
        assertTrue(storage.deleted.isEmpty())
    }

    @Test
    fun batchesAreCapped() = runBlocking {
        val repo = InMemoryMaintenanceRepository()
        repeat(5) { repo.addPendingUpload(StaleUpload("up$it", "u/u$it/x.mp3", "u$it", 100), expiresAt = now - 1) }
        val report = MaintenanceService(repo, RecordingStorage(), batchSize = 2).purgeStaleUploads(now)
        assertEquals(2, report.rowsDeleted)
        assertEquals(3, repo.uploadCount())
    }
}
