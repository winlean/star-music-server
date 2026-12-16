package com.zxhhyj.starmusic.maintenance

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 按 prefix 返回预置对象的内存列举器。 */
private class FakeLister(
    private val byPrefix: MutableMap<String, List<StoredObject>> = mutableMapOf(),
) : ObjectLister {
    fun put(userId: String, objects: List<StoredObject>) {
        byPrefix[ReconcileService.prefixOf(userId)] = objects
    }

    override suspend fun list(prefix: String): List<StoredObject> = byPrefix[prefix].orEmpty()
}

class ReconcileServiceTest {

    /** 封面是服务端生成的附属对象，上传时没有计入配额，对账时也不该计入。 */
    @Test
    fun ignoresCoverObjectsWhenReconciling() = runBlocking<Unit> {
        val repository = InMemoryMaintenanceRepository().apply { seedUsedBytes("u1", 0) }
        val lister = FakeLister().apply {
            put("u1", listOf(
                StoredObject("u/u1/a", 300),
                StoredObject("u/u1/a.cover", 50_000),
            ))
        }
        val service = ReconcileService(repository, lister)
        service.reconcileUser("u1")
        assertEquals(300, repository.usedBytesOf("u1"))
    }

    @Test
    fun correctsUsedBytesToWhatObjectStorageActuallyHas() = runBlocking<Unit> {
        val repository = InMemoryMaintenanceRepository().apply {
            seedUsedBytes("u1", 999)
            seedUsedBytes("u2", 100)
        }
        val lister = FakeLister().apply {
            put("u1", listOf(StoredObject("u/u1/a", 300), StoredObject("u/u1/b", 200)))
            put("u2", listOf(StoredObject("u/u2/a", 100)))
        }
        val service = ReconcileService(repository, lister)

        val report = service.reconcileAll()

        assertEquals(2, report.usersExamined)
        assertEquals(1, report.usersCorrected)
        assertEquals(500, repository.usedBytesOf("u1"))
        assertEquals(100, repository.usedBytesOf("u2"))
        assertEquals(1099, report.bytesBefore)
        assertEquals(600, report.bytesAfter)
        assertEquals(-499, report.deltaBytes)
    }

    /** 对象全没了（例如被手工删掉）：计数归零，而不是留着虚高的数字卡住用户。 */
    @Test
    fun zeroesUserWhoseObjectsAreGone() = runBlocking<Unit> {
        val repository = InMemoryMaintenanceRepository().apply { seedUsedBytes("u1", 4096) }
        val service = ReconcileService(repository, FakeLister())

        service.reconcileAll()

        assertEquals(0, repository.usedBytesOf("u1"))
    }

    @Test
    fun returnsNullForUnknownUser() = runBlocking<Unit> {
        val service = ReconcileService(InMemoryMaintenanceRepository(), FakeLister())
        assertNull(service.reconcileUser("nobody"))
    }

    /** 用户多于一页时必须全部走到，不能只对账第一页。 */
    @Test
    fun pagesThroughEveryUser() = runBlocking<Unit> {
        val repository = InMemoryMaintenanceRepository()
        val lister = FakeLister()
        val ids = (1..5).map { "u$it" }
        ids.forEach {
            repository.seedUsedBytes(it, 0)
            lister.put(it, listOf(StoredObject("u/$it/a", 10)))
        }
        val service = ReconcileService(repository, lister, pageSize = 2)

        val report = service.reconcileAll()

        assertEquals(5, report.usersExamined)
        assertEquals(5, report.usersCorrected)
        assertTrue(ids.all { repository.usedBytesOf(it) == 10L }, "每个用户都应被修正")
    }

    @Test
    fun skipsUsersWithPendingObjects() = runBlocking<Unit> {
        val repository = InMemoryMaintenanceRepository().apply {
            seedUsedBytes("u1", 100)
            addPendingUpload(StaleUpload("up1", "u/u1/up1", "u1", 200), expiresAt = 1000)
        }
        val service = ReconcileService(repository, object : ObjectLister {
            override suspend fun list(prefix: String): List<StoredObject> = error("must not list pending uploads")
        })
        assertNull(service.reconcileUser("u1"))
        assertEquals(100L, repository.usedBytesOf("u1"))
    }

    @Test
    fun discardsSnapshotIfUploadStartsAndFailsDuringListing() = runBlocking<Unit> {
        val repository = InMemoryMaintenanceRepository().apply { seedUsedBytes("u1", 100) }
        val service = ReconcileService(repository, object : ObjectLister {
            override suspend fun list(prefix: String): List<StoredObject> {
                repository.addPendingUpload(StaleUpload("up1", "u/u1/up1", "u1", 200), expiresAt = 1)
                repository.deleteUploads(repository.staleUploads(now = 2, limit = 10))
                return listOf(StoredObject("u/u1/up1", 200))
            }
        })
        assertNull(service.reconcileUser("u1"))
        assertEquals(100L, repository.usedBytesOf("u1"))
    }

    @Test
    fun prefixMatchesUploadServiceConvention() {
        assertEquals("u/abc/", ReconcileService.prefixOf("abc"))
    }
}
