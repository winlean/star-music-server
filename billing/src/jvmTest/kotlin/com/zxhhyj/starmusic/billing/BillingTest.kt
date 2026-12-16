package com.zxhhyj.starmusic.billing

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val GB = 1024L * 1024 * 1024

class EntitlementsTest {

    private val e = Entitlements()

    /** 方案 A：播放与下载同权，免费档也能在线播放，差异只在流量额度。 */
    @Test
    fun freePlanCanStream() {
        assertEquals(StreamDecision.Allow(128), e.decideStream("free", requestedKbps = 128, usedTrafficBytes = 0))
    }

    @Test
    fun freePlanCanStillDownload() {
        assertEquals(AccessDecision.Allow, e.decideDownload("free", usedTrafficBytes = 0))
    }

    /** 只有两个开关都关掉才算没有媒体访问权。 */
    @Test
    fun bothMediaSwitchesOffDenyPlayAndDownload() {
        val blocked = Plan(
            code = "blocked", name = "Blocked", priceCents = 0,
            quotaBytes = 1L shl 30, trafficBytes = 1L shl 30, maxDevices = 1,
            allowStream = false, maxBitrateKbps = 0, allowDownload = false,
        )
        val blockedEntitlements = Entitlements(listOf(blocked))
        val play = blockedEntitlements.decideStream("blocked", 128, 0)
        assertTrue(play is StreamDecision.Deny)
        assertEquals(DenyReason.STREAM_NOT_ALLOWED, (play as StreamDecision.Deny).reason)
        val download = blockedEntitlements.decideDownload("blocked", 0)
        assertEquals(DenyReason.STREAM_NOT_ALLOWED, (download as AccessDecision.Deny).reason)
    }

    /** 只要还有一个开关开着（任一侧），播放与下载都放行。 */
    @Test
    fun singleSwitchGrantsBothDirections() {
        val downloadOnly = Plan(
            code = "dl", name = "DL", priceCents = 0,
            quotaBytes = 1L shl 30, trafficBytes = 1L shl 30, maxDevices = 1,
            allowStream = false, maxBitrateKbps = 0, allowDownload = true,
        )
        val ent = Entitlements(listOf(downloadOnly))
        assertEquals(StreamDecision.Allow(128), ent.decideStream("dl", 128, 0))
        assertEquals(AccessDecision.Allow, ent.decideDownload("dl", 0))
    }

    @Test
    fun liteCapsBitrate() {
        val decision = e.decideStream("lite", requestedKbps = 1411, usedTrafficBytes = 0)
        assertEquals(StreamDecision.Allow(320), decision)
    }

    @Test
    fun liteKeepsLowerBitrate() {
        assertEquals(StreamDecision.Allow(128), e.decideStream("lite", 128, 0))
    }

    @Test
    fun losslessAllowsFullBitrate() {
        assertEquals(StreamDecision.Allow(1411), e.decideStream("lossless", 1411, 0))
    }

    @Test
    fun trafficExhaustedDeniesStream() {
        val decision = e.decideStream("lite", 320, usedTrafficBytes = Plan.LITE.trafficBytes)
        assertEquals(DenyReason.TRAFFIC_EXHAUSTED, (decision as StreamDecision.Deny).reason)
    }

    @Test
    fun trafficAlmostExhaustedStillAllowed() {
        val decision = e.decideStream("lite", 320, Plan.LITE.trafficBytes - 1)
        assertTrue(decision is StreamDecision.Allow)
    }

    @Test
    fun trafficExhaustedDeniesDownload() {
        val decision = e.decideDownload("lossless", Plan.LOSSLESS.trafficBytes)
        assertEquals(DenyReason.TRAFFIC_EXHAUSTED, (decision as AccessDecision.Deny).reason)
    }

    @Test
    fun unknownPlanFallsBackToFree() {
        assertEquals(Plan.FREE, e.planOf("not-a-plan"))
        // 兜底到免费档：方案 A 下免费档可以播，但流量额度仍是免费档的 1GB。
        assertEquals(StreamDecision.Allow(320), e.decideStream("not-a-plan", 320, 0))
        assertTrue(e.decideStream("not-a-plan", 320, Plan.FREE.trafficBytes) is StreamDecision.Deny)
    }

    @Test
    fun deviceLimits() {
        assertFalse(e.canBindDevice("free", currentDevices = 1))
        assertTrue(e.canBindDevice("free", currentDevices = 0))
        assertTrue(e.canBindDevice("lite", currentDevices = 2))
        assertFalse(e.canBindDevice("lite", currentDevices = 3))
    }
}

class QuotaServiceTest {

    private fun fixture(totalBytes: Long = 100 * GB): Pair<InMemoryQuotaStore, QuotaService> {
        val store = InMemoryQuotaStore()
        store.set("u1", totalBytes)
        // 放开单文件上限，单独验证配额逻辑
        return store to QuotaService(store, maxFileBytes = 4096 * GB)
    }

    @Test
    fun reserveWithinQuota() = runBlocking<Unit> {
        val (store, quota) = fixture()
        assertEquals(Reservation.Ok, quota.reserve("u1", 10 * GB))
        assertEquals(10 * GB, store.snapshot("u1")!!.pendingBytes)
    }

    @Test
    fun reserveOverQuotaRejected() = runBlocking<Unit> {
        val (_, quota) = fixture(totalBytes = 5 * GB)
        assertEquals(Reservation.OverQuota, quota.reserve("u1", 6 * GB))
    }

    @Test
    fun pendingCountsTowardQuota() = runBlocking<Unit> {
        val (_, quota) = fixture(totalBytes = 100 * GB)
        assertEquals(Reservation.Ok, quota.reserve("u1", 60 * GB))
        // 第二个并发上传必须被拦住，否则就是超卖
        assertEquals(Reservation.OverQuota, quota.reserve("u1", 60 * GB))
    }

    @Test
    fun tooLargeFileRejected() = runBlocking<Unit> {
        val store = InMemoryQuotaStore()
        store.set("u1", 500 * GB)
        val quota = QuotaService(store, maxFileBytes = 200L * 1024 * 1024)
        assertEquals(Reservation.TooLarge, quota.reserve("u1", 201L * 1024 * 1024))
        assertEquals(Reservation.TooLarge, quota.reserve("u1", 0))
        assertEquals(Reservation.TooLarge, quota.reserve("u1", -1))
    }

    @Test
    fun unknownUserRejected() = runBlocking<Unit> {
        val (_, quota) = fixture()
        assertEquals(Reservation.NoSuchUser, quota.reserve("ghost", 1))
    }

    @Test
    fun completeMovesPendingToUsed() = runBlocking<Unit> {
        val (store, quota) = fixture()
        quota.reserve("u1", 10 * GB)
        assertTrue(quota.complete("u1", reservedBytes = 10 * GB, actualBytes = 9 * GB))
        val snapshot = store.snapshot("u1")!!
        assertEquals(0, snapshot.pendingBytes)
        assertEquals(9 * GB, snapshot.usedBytes)
    }

    @Test
    fun cancelReleasesPending() = runBlocking<Unit> {
        val (store, quota) = fixture()
        quota.reserve("u1", 10 * GB)
        quota.cancel("u1", 10 * GB)
        assertEquals(0, store.snapshot("u1")!!.pendingBytes)
        // 释放后额度可以再次使用
        assertEquals(Reservation.Ok, quota.reserve("u1", 10 * GB))
    }

    @Test
    fun clientLyingAboutSizeIsRejected() = runBlocking<Unit> {
        val (store, quota) = fixture(totalBytes = 10 * GB)
        quota.reserve("u1", 1 * GB)
        // 声明 1GB，实际传了 20GB
        assertFalse(quota.complete("u1", reservedBytes = 1 * GB, actualBytes = 20 * GB))
        assertEquals(0, store.snapshot("u1")!!.usedBytes)
    }

    @Test
    fun freePlanQuotaMatchesSeedPlan() = runBlocking<Unit> {
        val store = InMemoryQuotaStore()
        store.set("free-user", Plan.FREE.quotaBytes)
        val quota = QuotaService(store, maxFileBytes = 4096 * GB)
        assertEquals(Reservation.Ok, quota.reserve("free-user", 1 * GB))
        assertEquals(Reservation.OverQuota, quota.reserve("free-user", 1))
    }
}
