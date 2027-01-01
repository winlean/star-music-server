package com.zxhhyj.starmusic.library

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NOW = 1_800_000_000_000L

private class FakeCatalog : ObjectCatalog {
    val sizes = mutableMapOf<String, Long>()
    override suspend fun stat(objectKey: String): Long? = sizes[objectKey]
}

private class Fixture(
    val tracks: InMemoryTrackRepository = InMemoryTrackRepository(),
    val quotas: InMemoryQuotaRepository = InMemoryQuotaRepository().apply { setQuota("u1", Quota(1000, 0, 0)) },
    val plans: InMemoryPlanRepository = InMemoryPlanRepository(),
    capacity: Long = Long.MAX_VALUE,
) {
    var clock = NOW
    val catalog = FakeCatalog()
    val uploads = InMemoryUploadRepository(tracks, quotas)
    val deleted = mutableListOf<String>()
    val orphaned = mutableListOf<Pair<String, String>>()
    var orphanFailures = 0
    val service = TransferService(
        tracks = tracks,
        uploads = uploads,
        quotas = quotas,
        plans = plans,
        catalog = catalog,
        delivery = DeliveryUrlFactory { "https://star.test/api/v1/stream?ticket=${it.kind.wireName}:${it.trackId}:${it.maxKbps}" },
        totalCapacityBytes = capacity,
        nowMillis = { clock },
        orphanObject = { key, _, reason ->
            if (orphanFailures > 0) {
                orphanFailures--
                error("gc unavailable")
            }
            orphaned += key to reason
        },
    )

    suspend fun relay(
        bytes: Long,
        userId: String = "u1",
        id: String = "up1",
        write: suspend (Upload) -> Unit = { catalog.sizes[it.objectKey] = it.sizeBytes },
        delete: suspend (String) -> Boolean = { key -> deleted += key; catalog.sizes.remove(key); true },
    ): Track = service.relayUpload(userId, bytes, clock, { id }, write, delete)
}

class TransferServiceTest {
    @Test
    fun strictUploadRejectsUnparsedAudioAndDeletesObject() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<TransferError.UnsupportedAudio> {
            f.service.relayUpload(
                userId = "u1",
                sizeBytes = 100,
                now = NOW,
                newId = { "strict1" },
                writeObject = { f.catalog.sizes[it.objectKey] = it.sizeBytes },
                deleteObject = { key -> f.deleted += key; f.catalog.sizes.remove(key); true },
                requireParsedMetadata = true,
                readTags = { null },
            )
        }
        assertEquals(listOf("u/u1/strict1"), f.deleted)
        assertEquals(0, f.uploads.count())
    }

    @Test
    fun strictUploadRequiresTitleTag() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<TransferError.UnsupportedAudio> {
            f.service.relayUpload(
                userId = "u1",
                sizeBytes = 100,
                now = NOW,
                newId = { "strict2" },
                writeObject = { f.catalog.sizes[it.objectKey] = it.sizeBytes },
                deleteObject = { key -> f.deleted += key; f.catalog.sizes.remove(key); true },
                requireParsedMetadata = true,
                readTags = { ProbedAudio(AudioFormat.MP3, AudioTags(artist = "only artist")) },
            )
        }
    }

    @Test
    fun strictUploadAcceptsParsedTitle() = runBlocking<Unit> {
        val f = Fixture()
        val track = f.service.relayUpload(
            userId = "u1",
            sizeBytes = 100,
            now = NOW,
            newId = { "strict3" },
            writeObject = { f.catalog.sizes[it.objectKey] = it.sizeBytes },
            deleteObject = { key -> f.deleted += key; f.catalog.sizes.remove(key); true },
            requireParsedMetadata = true,
            readTags = { ProbedAudio(AudioFormat.FLAC, AudioTags(title = "Parsed")) },
        )
        assertEquals("Parsed", track.title)
        assertEquals(AudioFormat.FLAC.mime, track.mime)
    }

    @Test
    fun reservesBeforeWritingThenSettlesExactBytes() = runBlocking<Unit> {
        val f = Fixture()
        val track = f.relay(400, write = { upload ->
            assertEquals("u/u1/up1", upload.objectKey)
            assertEquals(400L, f.quotas.quota("u1").pendingBytes)
            assertEquals(0L, f.quotas.quota("u1").usedBytes)
            assertNull(f.tracks.find("u1", upload.id))
            f.catalog.sizes[upload.objectKey] = 400
        })
        assertEquals("up1", track.id)
        assertEquals(400L, track.sizeBytes)
        assertEquals(Quota(1000, 400, 0), f.quotas.quota("u1"))
        assertEquals(track, f.tracks.find("u1", track.id))
        assertTrue(f.deleted.isEmpty())
        assertEquals(0, f.uploads.count())
    }

    @Test
    fun rejectsInvalidSizeBeforeWriting() = runBlocking<Unit> {
        val f = Fixture()
        for (size in listOf(0L, -1L)) {
            assertFailsWith<IllegalArgumentException> { f.relay(size, write = { error("should not write") }) }
        }
        assertEquals(0, f.uploads.count())
    }

    @Test
    fun rejectsQuotaBeforeWriting() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<TransferError.QuotaExceeded> { f.relay(1001, write = { error("should not write") }) }
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertTrue(f.deleted.isEmpty())
    }

    @Test
    fun rejectsAnotherReservationWhenInFlightUploadOccupiesQuota() = runBlocking<Unit> {
        val f = Fixture()
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            f.relay(600, id = "up1", write = {
                writing.complete(Unit)
                release.await()
                f.catalog.sizes[it.objectKey] = it.sizeBytes
            })
        }
        writing.await()
        assertFailsWith<TransferError.QuotaExceeded> { f.relay(500, id = "up2", write = { error("should not write") }) }
        release.complete(Unit)
        first.await()
        assertEquals(Quota(1000, 600, 0), f.quotas.quota("u1"))
    }

    @Test
    fun missingObjectIsCleanedAndReservationReleased() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<TransferError.ObjectMissing> { f.relay(400, write = {}) }
        assertEquals(listOf("u/u1/up1"), f.deleted)
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(0, f.uploads.count())
        assertNull(f.tracks.find("u1", "up1"))
    }

    @Test
    fun mismatchedSizeIsCleanedAndReservationReleased() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<TransferError.SizeMismatch> {
            f.relay(400, write = { f.catalog.sizes[it.objectKey] = 401 })
        }
        assertEquals(listOf("u/u1/up1"), f.deleted)
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(0, f.uploads.count())
        assertNull(f.tracks.find("u1", "up1"))
    }

    @Test
    fun failedWriteReleasesReservationWhenCleanupSucceeds() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<IllegalStateException> { f.relay(400, write = { error("write failed") }) }
        assertEquals(listOf("u/u1/up1"), f.deleted)
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(0, f.uploads.count())
    }

    @Test
    fun cancelledRequestStillCleansObjectAndReservation() = runBlocking<Unit> {
        val f = Fixture()
        val writing = CompletableDeferred<Unit>()
        val job = launch {
            f.relay(400, write = {
                writing.complete(Unit)
                awaitCancellation()
            })
        }
        writing.await()
        job.cancelAndJoin()
        assertEquals(listOf("u/u1/up1"), f.deleted)
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(0, f.uploads.count())
        assertNull(f.tracks.find("u1", "up1"))
    }

    @Test
    fun failedCleanupRetainsReservationForWorker() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<IllegalStateException> {
            f.relay(400, write = { error("write failed") }, delete = { false })
        }
        assertEquals(Quota(1000, 0, 400), f.quotas.quota("u1"))
        assertEquals(1, f.uploads.count())
        assertNull(f.tracks.find("u1", "up1"))
    }

    private suspend fun failAfterCoverWritten(
        f: Fixture,
        delete: suspend (String) -> Boolean,
    ) {
        assertFailsWith<TransferError.UploadNotFound> {
            f.service.relayUpload(
                userId = "u1",
                sizeBytes = 400,
                now = NOW,
                newId = { "up1" },
                writeObject = {
                    f.catalog.sizes[it.objectKey] = it.sizeBytes
                    f.clock += 20 * 60 * 1000L
                },
                deleteObject = delete,
                readTags = { ProbedAudio(AudioFormat.MP3, AudioTags(title = "带封面", coverBytes = byteArrayOf(1))) },
                writeCover = { _, _ -> "cover/up1" },
            )
        }
    }

    @Test
    fun originalDeleteFailureStillReclaimsCoverAndQueuesOriginal() = runBlocking<Unit> {
        val f = Fixture()
        failAfterCoverWritten(f) { key ->
            f.deleted += key
            if (key == "u/u1/up1") false else true
        }
        assertTrue("u/u1/up1" in f.deleted && "cover/up1" in f.deleted)
        assertEquals(listOf("u/u1/up1" to "original"), f.orphaned)
        // 原件仍未回收：保留 cancelled 上传行与预占，交给 Worker 兜底。
        assertEquals(Quota(1000, 0, 400), f.quotas.quota("u1"))
        assertEquals(1, f.uploads.count())
        assertNull(f.tracks.find("u1", "up1"))
    }

    @Test
    fun coverDeleteFailureIsQueuedIndependentlyAndReservationReleased() = runBlocking<Unit> {
        val f = Fixture()
        failAfterCoverWritten(f) { key ->
            f.deleted += key
            key != "cover/up1"
        }
        assertEquals(listOf("cover/up1" to "cover"), f.orphaned)
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(0, f.uploads.count())
    }

    @Test
    fun originalGcEnqueueFailureKeepsUploadForWorkerButStillReclaimsCover() = runBlocking<Unit> {
        val f = Fixture()
        f.orphanFailures = 3
        failAfterCoverWritten(f) { key ->
            f.deleted += key
            if (key == "u/u1/up1") false else true
        }
        assertTrue("cover/up1" in f.deleted)
        assertTrue(f.orphaned.isEmpty())
        assertEquals(Quota(1000, 0, 400), f.quotas.quota("u1"))
        assertEquals(1, f.uploads.count())
    }

    @Test
    fun coverGcEnqueueFailureRetriesThenRetainsReservationInsteadOfDroppingTracking() = runBlocking<Unit> {
        val f = Fixture()
        f.orphanFailures = 3
        failAfterCoverWritten(f) { key ->
            f.deleted += key
            key != "cover/up1"
        }
        assertEquals(listOf("u/u1/up1", "cover/up1"), f.deleted)
        assertTrue(f.orphaned.isEmpty())
        assertEquals(Quota(1000, 0, 400), f.quotas.quota("u1"))
        assertEquals(1, f.uploads.count())
        // 封面 key 已在写入后登记在 cancelled 上传行，Worker 仍可据此最终回收。
        assertEquals("cover/up1", f.uploads.coverKeyOf("up1"))
    }

    @Test
    fun gcEnqueueRetrySucceedsAfterTransientFailure() = runBlocking<Unit> {
        val f = Fixture()
        f.orphanFailures = 2
        failAfterCoverWritten(f) { key ->
            f.deleted += key
            key != "cover/up1"
        }
        assertEquals(listOf("cover/up1" to "cover"), f.orphaned)
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(0, f.uploads.count())
    }

    @Test
    fun expiredUploadCannotBeCommitted() = runBlocking<Unit> {
        val f = Fixture()
        assertFailsWith<TransferError.UploadNotFound> {
            f.relay(400, write = {
                f.catalog.sizes[it.objectKey] = it.sizeBytes
                f.clock += 15 * 60 * 1000L
            })
        }
        assertEquals(Quota(1000, 0, 0), f.quotas.quota("u1"))
        assertEquals(listOf("u/u1/up1"), f.deleted)
        assertNull(f.tracks.find("u1", "up1"))
    }

    @Test
    fun storesCoverAndExposesCoverUrlForAnyPlan() = runBlocking<Unit> {
        val f = Fixture()
        val cover = ByteArray(256) { 7 }
        val written = mutableListOf<String>()
        val track = f.service.relayUpload(
            userId = "u1", sizeBytes = 100, now = NOW, newId = { "trk1" },
            writeObject = { f.catalog.sizes[it.objectKey] = it.sizeBytes },
            deleteObject = { true },
            readTags = { ProbedAudio(AudioFormat.MP3, AudioTags(title = "T", coverBytes = cover, coverMime = "image/jpeg")) },
            writeCover = { upload, tags ->
                val key = upload.objectKey + ".cover"
                written += key
                f.catalog.sizes[key] = tags.coverBytes!!.size.toLong()
                key
            },
        )
        assertEquals("u/u1/trk1.cover", track.coverKey)
        assertEquals(listOf("u/u1/trk1.cover"), written)
        // 免费套餐也能拿到封面地址
        val url = f.service.coverUrl("u1", "trk1")
        assertTrue(url != null && url.contains(DeliveryKind.COVER.wireName), url)
        assertNull(f.service.coverUrl("u2", "trk1"))
    }

    /** 封面 URL 按天量化：同一天内稳定（才能被客户端缓存），跨天换新。 */
    @Test
    fun coverTicketIsStableWithinTheSameDay() = runBlocking<Unit> {
        val expiries = mutableListOf<Long>()
        var now = NOW
        val tracks = InMemoryTrackRepository(
            listOf(Track("t1", "u1", "u/u1/t1.mp3", "Song", null, null, null, 10, "audio/mpeg", NOW, "u/u1/t1.cover"))
        )
        val service = TransferService(
            tracks = tracks,
            uploads = InMemoryUploadRepository(tracks, InMemoryQuotaRepository()),
            quotas = InMemoryQuotaRepository(),
            plans = InMemoryPlanRepository(),
            catalog = FakeCatalog(),
            delivery = DeliveryUrlFactory { grant -> expiries += grant.expiresAtMillis; "https://star.test/c?t=${grant.expiresAtMillis}" },
            nowMillis = { now },
        )
        now = NOW
        val first = service.coverUrl("u1", "t1")
        now = NOW + 3_600_000
        val second = service.coverUrl("u1", "t1")
        assertEquals(first, second)
        now = NOW + 2 * 86_400_000L
        val third = service.coverUrl("u1", "t1")
        assertTrue(third != first, "跨天后封面票据应当换新")
        assertTrue(expiries.all { it > NOW })
    }

    @Test
    fun coverUrlFromTrackAvoidsRepositoryLookup() = runBlocking<Unit> {
        val track = Track("t1", "u1", "u/u1/t1.mp3", "Song", null, null, null, 10, "audio/mpeg", NOW, "u/u1/t1.cover")
        val noCover = track.copy(id = "t2", coverKey = null)
        // Repository intentionally empty: coverUrl(track) must not query tracks.find().
        val emptyTracks = InMemoryTrackRepository()
        val service = TransferService(
            tracks = emptyTracks,
            uploads = InMemoryUploadRepository(emptyTracks, InMemoryQuotaRepository()),
            quotas = InMemoryQuotaRepository(),
            plans = InMemoryPlanRepository(),
            catalog = FakeCatalog(),
            delivery = DeliveryUrlFactory { grant -> "https://star.test/c?track=${grant.trackId}" },
            nowMillis = { NOW },
        )
        assertEquals("https://star.test/c?track=t1", service.coverUrl(track))
        assertNull(service.coverUrl(noCover))
    }

    /** 真实容器类型与时长来自探测结果，而不是硬编码 audio/mpeg。 */
    @Test
    fun storesDetectedMimeAndDuration() = runBlocking<Unit> {
        val f = Fixture()
        val track = f.service.relayUpload(
            userId = "u1", sizeBytes = 100, now = NOW, newId = { "flac1" },
            writeObject = { f.catalog.sizes[it.objectKey] = it.sizeBytes },
            deleteObject = { true },
            readTags = {
                ProbedAudio(
                    AudioFormat.FLAC,
                    AudioTags(title = "Lossless", artist = "A", album = "B", durationMs = 213_000),
                )
            },
        )
        assertEquals(AudioFormat.FLAC.mime, track.mime)
        assertEquals(213_000, track.durationMs)
        assertEquals("Lossless", track.title)
    }

    @Test
    fun coverFailureDoesNotFailUpload() = runBlocking<Unit> {
        val f = Fixture()
        val track = f.service.relayUpload(
            userId = "u1", sizeBytes = 100, now = NOW, newId = { "trk2" },
            writeObject = { f.catalog.sizes[it.objectKey] = it.sizeBytes },
            deleteObject = { true },
            readTags = { ProbedAudio(AudioFormat.MP3, AudioTags(title = "T", coverBytes = ByteArray(128), coverMime = "image/png")) },
            writeCover = { _, _ -> error("storage down") },
        )
        assertNull(track.coverKey)
        assertEquals("T", track.title)
    }

    /** 方案 A：免费档播放与下载同权，两者都经服务器中转。 */
    @Test
    fun freePlanStreamsAndDownloadsViaServer() = runBlocking<Unit> {
        val f = Fixture(tracks = InMemoryTrackRepository(listOf(seedTrack())))
        assertEquals("https://star.test/api/v1/stream?ticket=play:t1:320", f.service.playUrl("u1", "t1", 320, "2026-12-01"))
        assertEquals("https://star.test/api/v1/stream?ticket=download:t1:0", f.service.downloadUrl("u1", "t1", "2026-12-01"))
        val delivery = f.service.playUrlWithExpiry("u1", "t1", 320, "2026-12-01")
        assertEquals("https://star.test/api/v1/stream?ticket=play:t1:320", delivery.url)
        assertEquals(f.clock + 20 * 60 * 1000, delivery.expiresAtMillis)
        // 免费档 1GB/月：用尽后两者一起被拒，差异只来自流量。
        f.quotas.setUsage("u1", listOf(UsageRow("2026-12-01", 2L * 1024 * 1024 * 1024, 0)))
        assertFailsWith<TransferError.StreamDenied> { f.service.playUrl("u1", "t1", 320, "2026-12-01") }
        assertFailsWith<TransferError.DownloadDenied> { f.service.downloadUrl("u1", "t1", "2026-12-01") }
    }

    @Test
    fun paidPlanStreamsViaServerAndTrafficExhaustionDenies() = runBlocking<Unit> {
        val f = Fixture(tracks = InMemoryTrackRepository(listOf(seedTrack())))
        f.plans.setSubscription(Subscription("u1", "lite", NOW, NOW + 86_400_000, "manual", quotaBytes = 100L * 1024 * 1024 * 1024, trafficBytes = 30L * 1024 * 1024 * 1024, maxDevices = 3, allowStream = true, maxBitrate = 320_000, allowDownload = true))
        f.quotas.setUsage("u1", listOf(UsageRow("2026-12-01", 100, 0)))
        assertEquals("https://star.test/api/v1/stream?ticket=play:t1:320", f.service.playUrl("u1", "t1", 320, "2026-12-01"))
        f.quotas.setUsage("u1", listOf(UsageRow("2026-12-01", 40L * 1024 * 1024 * 1024, 0)))
        assertFailsWith<TransferError.StreamDenied> { f.service.playUrl("u1", "t1", 320, "2026-12-01") }
    }

    private fun seedTrack() = Track("t1", "u1", "u/u1/t1.mp3", "Song", null, null, null, 10, "audio/mpeg", NOW)
}

class TransferServiceCapacityTest {
    @Test
    fun reservesGlobalCapacityAcrossUsersBeforeWriting() = runBlocking<Unit> {
        val f = Fixture(capacity = 100)
        f.quotas.setQuota("u2", Quota(1000, 0, 0))
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            f.relay(60, id = "up1", write = {
                writing.complete(Unit)
                release.await()
                f.catalog.sizes[it.objectKey] = it.sizeBytes
            })
        }
        writing.await()
        assertFailsWith<TransferError.CapacityExhausted> { f.relay(60, userId = "u2", id = "up2", write = { error("should not write") }) }
        release.complete(Unit)
        first.await()
        assertEquals(60L, f.quotas.totalCommittedBytes())
    }

    @Test
    fun capacityCheckCannotOverflow() = runBlocking<Unit> {
        val f = Fixture()
        f.quotas.setQuota("u1", Quota(Long.MAX_VALUE, Long.MAX_VALUE - 1, 0))
        assertFailsWith<TransferError.CapacityExhausted> { f.relay(2, write = { error("should not write") }) }
    }
}

class TransferServiceQuotaLeakTest {
    @Test
    fun duplicateReservationCannotConsumeAnotherUploadQuota() = runBlocking<Unit> {
        val f = Fixture()
        val writing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val first = async {
            f.relay(400, write = {
                writing.complete(Unit)
                release.await()
                f.catalog.sizes[it.objectKey] = it.sizeBytes
            })
        }
        writing.await()
        assertFailsWith<IllegalStateException> { f.relay(400, write = { error("should not write") }) }
        assertEquals(Quota(1000, 0, 400), f.quotas.quota("u1"))
        assertTrue(f.deleted.isEmpty())
        release.complete(Unit)
        first.await()
        assertEquals(Quota(1000, 400, 0), f.quotas.quota("u1"))
    }
}
