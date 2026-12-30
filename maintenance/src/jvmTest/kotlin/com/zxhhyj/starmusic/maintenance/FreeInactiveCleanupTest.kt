package com.zxhhyj.starmusic.maintenance

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class RecordingFreeNotifier(
    private val failEmails: Set<String> = emptySet(),
) : FreeInactiveNotifier {
    data class Sent(
        val email: String,
        val kind: FreeCleanupReminderKind,
        val usedBytes: Long,
        val trackCount: Int,
    )

    val sent = mutableListOf<Sent>()

    override suspend fun sendReminder(
        email: String,
        kind: FreeCleanupReminderKind,
        usedBytes: Long,
        trackCount: Int,
    ) {
        if (email in failEmails) error("ses temporary error")
        sent += Sent(email, kind, usedBytes, trackCount)
    }
}

private class RecordingFreeStorage(
    private val failingKeys: MutableSet<String> = mutableSetOf(),
) : ObjectStorage {
    val deleted = mutableListOf<String>()
    override suspend fun delete(keys: List<String>): Set<String> {
        deleted += keys
        return keys.filter { it in failingKeys }.toSet()
    }
}

class FreeInactiveCleanupTest {

    private val day = FreeInactivePolicy.MILLIS_PER_DAY
    private val base = 1_800_000_000_000L

    @Test
    fun fullLifecycle150dReminder173dReminder180dRelease(): Unit = runBlocking {
        val repo = InMemoryFreeInactiveRepository()
        val storage = RecordingFreeStorage()
        val notifier = RecordingFreeNotifier()
        val service = FreeInactiveCleanupService(repo, storage, notifier)

        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u1",
                email = "free@example.com",
                lastActiveAt = base,
                usedBytes = 50L * 1024 * 1024,
                tracks = mutableListOf(
                    PurgedTrack("t1", listOf("audio/u1/t1.flac", "cover/u1/t1.jpg")),
                    PurgedTrack("t2", listOf("audio/u1/t2.mp3")),
                ),
            ),
        )

        // Day 149: still within threshold
        assertTrue(service.sweep(base + 149 * day).nothingToDo)
        assertTrue(notifier.sent.isEmpty())

        // Day 150: sends 30-day warning
        val r150 = service.sweep(base + 150 * day)
        assertEquals(1, r150.reminders30dSent)
        assertEquals(0, r150.usersReleased)
        assertEquals(FreeCleanupReminderKind.DAYS_30, notifier.sent.single().kind)
        assertNotNull(repo.noticeOf("u1")?.notice30dSentAt)

        // Day 172: no duplicate reminder, no premature 7-day reminder
        val r172 = service.sweep(base + 172 * day)
        assertEquals(0, r172.reminders30dSent)
        assertEquals(0, r172.reminders7dSent)
        assertEquals(0, r172.usersReleased)

        // Day 173: sends 7-day final warning
        val r173 = service.sweep(base + 173 * day)
        assertEquals(1, r173.reminders7dSent)
        assertEquals(2, notifier.sent.size)
        assertEquals(FreeCleanupReminderKind.DAYS_7, notifier.sent.last().kind)
        assertNotNull(repo.noticeOf("u1")?.notice7dSentAt)

        // Day 179: still inside final 7-day grace window
        val r179 = service.sweep(base + 179 * day)
        assertEquals(0, r179.usersReleased)
        assertTrue(storage.deleted.isEmpty())

        // Day 180: deletes COS objects first, releases tracks, zeroes usedBytes, records releasedAt
        val r180 = service.sweep(base + 180 * day)
        assertEquals(1, r180.usersReleased)
        assertEquals(2, r180.tracksReleased)
        assertEquals(3, r180.objectsDeleted)
        assertEquals(0, r180.objectsFailed)
        assertEquals(listOf("audio/u1/t1.flac", "cover/u1/t1.jpg", "audio/u1/t2.mp3"), storage.deleted)
        assertTrue(repo.userOf("u1").tracks.isEmpty())
        assertEquals(0L, repo.userOf("u1").usedBytes)
        assertNotNull(repo.noticeOf("u1")?.releasedAt)
    }

    @Test
    fun longDormantAccountStillReceivesBothWarningsBeforeRelease(): Unit = runBlocking {
        val repo = InMemoryFreeInactiveRepository()
        val storage = RecordingFreeStorage()
        val notifier = RecordingFreeNotifier()
        val service = FreeInactiveCleanupService(repo, storage, notifier)

        // Already inactive for 220 days when the feature first turns on
        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u_old",
                email = "old@example.com",
                lastActiveAt = base,
                usedBytes = 10_000,
                tracks = mutableListOf(PurgedTrack("t1", listOf("audio/u_old/t1.mp3"))),
            ),
        )

        val t0 = base + 220 * day
        val first = service.sweep(t0)
        assertEquals(1, first.reminders30dSent)
        assertEquals(0, first.usersReleased)
        assertTrue(storage.deleted.isEmpty())

        // 6 days later: must not send 7d warning yet
        assertEquals(0, service.sweep(t0 + 6 * day).reminders7dSent)

        // 7 days later: sends 7d final warning, still does NOT delete
        val second = service.sweep(t0 + 7 * day)
        assertEquals(1, second.reminders7dSent)
        assertEquals(0, second.usersReleased)

        // 6 days after 7d warning: still does NOT delete
        assertEquals(0, service.sweep(t0 + 13 * day).usersReleased)

        // 7 days after 7d warning: now releases
        val third = service.sweep(t0 + 14 * day)
        assertEquals(1, third.usersReleased)
        assertEquals(listOf("audio/u_old/t1.mp3"), storage.deleted)
    }

    @Test
    fun reactivationResetsNoticeAndPreventsRelease(): Unit = runBlocking {
        val repo = InMemoryFreeInactiveRepository()
        val storage = RecordingFreeStorage()
        val notifier = RecordingFreeNotifier()
        val service = FreeInactiveCleanupService(repo, storage, notifier)

        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u1",
                email = "return@example.com",
                lastActiveAt = base,
                usedBytes = 10_000,
                tracks = mutableListOf(PurgedTrack("t1", listOf("audio/u1/t1.mp3"))),
            ),
        )

        assertEquals(1, service.sweep(base + 150 * day).reminders30dSent)
        assertEquals(1, service.sweep(base + 173 * day).reminders7dSent)

        // User logs in on day 175
        repo.userOf("u1").lastActiveAt = base + 175 * day
        val r180 = service.sweep(base + 180 * day)
        assertEquals(1, r180.resetReactivated)
        assertEquals(0, r180.usersReleased)
        assertNull(repo.noticeOf("u1"))
        assertTrue(storage.deleted.isEmpty())
    }

    @Test
    fun neverTouchesActiveOrFormerPaidUsersOrPendingUploads(): Unit = runBlocking {
        val repo = InMemoryFreeInactiveRepository()
        val storage = RecordingFreeStorage()
        val notifier = RecordingFreeNotifier()
        val service = FreeInactiveCleanupService(repo, storage, notifier)

        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u_paid",
                email = "paid@example.com",
                lastActiveAt = base,
                usedBytes = 10_000,
                activePaid = true,
                everPaid = true,
                tracks = mutableListOf(PurgedTrack("t1", listOf("k1"))),
            ),
        )
        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u_former",
                email = "former@example.com",
                lastActiveAt = base,
                usedBytes = 10_000,
                activePaid = false,
                everPaid = true,
                tracks = mutableListOf(PurgedTrack("t2", listOf("k2"))),
            ),
        )
        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u_pending",
                email = "pending@example.com",
                lastActiveAt = base,
                usedBytes = 10_000,
                pendingBytes = 500,
                tracks = mutableListOf(PurgedTrack("t3", listOf("k3"))),
            ),
        )

        val report = service.sweep(base + 365 * day)
        assertTrue(report.nothingToDo)
        assertTrue(notifier.sent.isEmpty())
        assertTrue(storage.deleted.isEmpty())
    }

    @Test
    fun failedNotificationOrFailedStorageDeleteRetriesSafely(): Unit = runBlocking {
        val repo = InMemoryFreeInactiveRepository()
        val failingKeys = mutableSetOf("audio/u1/t2.mp3")
        val storage = RecordingFreeStorage(failingKeys)
        val failingNotifier = RecordingFreeNotifier(failEmails = setOf("flaky@example.com"))

        repo.putUser(
            InMemoryFreeInactiveRepository.UserState(
                userId = "u1",
                email = "flaky@example.com",
                lastActiveAt = base,
                usedBytes = 20_000,
                tracks = mutableListOf(
                    PurgedTrack("t1", listOf("audio/u1/t1.mp3")),
                    PurgedTrack("t2", listOf("audio/u1/t2.mp3")),
                ),
            ),
        )

        // SES failure must NOT record 30d notice
        val failedSend = FreeInactiveCleanupService(repo, storage, failingNotifier).sweep(base + 150 * day)
        assertEquals(1, failedSend.reminderFailures)
        assertEquals(0, failedSend.reminders30dSent)
        assertNull(repo.noticeOf("u1"))

        // SES recovers: complete 30d + 7d warnings
        val okNotifier = RecordingFreeNotifier()
        val service = FreeInactiveCleanupService(repo, storage, okNotifier)
        assertEquals(1, service.sweep(base + 150 * day).reminders30dSent)
        assertEquals(1, service.sweep(base + 173 * day).reminders7dSent)

        // Release on day 180: t1 succeeds, t2 fails COS delete -> t2 MUST stay in DB
        val partial = service.sweep(base + 180 * day)
        assertEquals(0, partial.usersReleased)
        assertEquals(1, partial.tracksReleased)
        assertEquals(1, partial.objectsDeleted)
        assertEquals(1, partial.objectsFailed)
        assertEquals(listOf("t2"), repo.userOf("u1").tracks.map { it.id })
        assertNull(repo.noticeOf("u1")?.releasedAt)

        // COS recovers next day: t2 deleted and user marked fully released
        failingKeys.clear()
        val retry = service.sweep(base + 181 * day)
        assertEquals(1, retry.usersReleased)
        assertEquals(1, retry.tracksReleased)
        assertTrue(repo.userOf("u1").tracks.isEmpty())
        assertEquals(0L, repo.userOf("u1").usedBytes)
        assertNotNull(repo.noticeOf("u1")?.releasedAt)
    }
}
