package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.RandomSource
import com.zxhhyj.starmusic.library.DeliveryGrant
import com.zxhhyj.starmusic.library.DeliveryKind
import com.zxhhyj.starmusic.library.InMemoryPlanRepository
import com.zxhhyj.starmusic.library.InMemoryQuotaRepository
import com.zxhhyj.starmusic.library.InMemoryTrackRepository
import com.zxhhyj.starmusic.library.InMemoryUploadRepository
import com.zxhhyj.starmusic.library.ObjectCatalog
import com.zxhhyj.starmusic.library.Quota
import com.zxhhyj.starmusic.library.Subscription
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.storage.InMemoryObjectReader
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val SECRET = "stream-ticket-secret-0123456789abcdef"
private const val BASE_URL = "https://api.test"

class StreamTicketCodecTest {

    private val codec = StreamTicketCodec(SECRET)
    private val now = 1_800_000_000_000L

    private val grant = com.zxhhyj.starmusic.library.DeliveryGrant(
        userId = "u1",
        trackId = "t1",
        kind = DeliveryKind.PLAY,
        maxKbps = 320,
        expiresAtMillis = now + 60_000,
    )

    @Test
    fun roundTripsGrant() {
        val decoded = codec.decode(codec.encode(grant), now)
        assertEquals(grant, decoded)
    }

    /** 篡改任何一段都必须失败——票据是自证的，不能靠客户端守规矩。 */
    @Test
    fun rejectsTamperedPayload() {
        val token = codec.encode(grant)
        val parts = token.split('.')
        // 改首字符：末位可能只有填充位，改它不一定改变解码结果，改首字符一定改内容。
        val first = parts[0].first()
        val swapped = if (first == 'A') 'B' else 'A'
        val forged = swapped + parts[0].drop(1) + "." + parts[1]

        assertNull(codec.decode(forged, now))
    }

    /** 改了签名段同样过不了。 */
    @Test
    fun rejectsTamperedSignature() {
        val token = codec.encode(grant)
        val parts = token.split('.')
        val first = parts[1].first()
        val swapped = if (first == 'A') 'B' else 'A'
        val forged = parts[0] + "." + swapped + parts[1].drop(1)

        assertNull(codec.decode(forged, now))
    }

    @Test
    fun rejectsWrongSecret() {
        val other = StreamTicketCodec("another-secret-0123456789abcdefgh")
        assertNull(other.decode(codec.encode(grant), now))
    }

    @Test
    fun rejectsExpiredTicket() {
        assertNull(codec.decode(codec.encode(grant), now + 120_000))
    }

    @Test
    fun rejectsGarbage() {
        assertNull(codec.decode("", now))
        assertNull(codec.decode("not-a-ticket", now))
        assertNull(codec.decode("a.b.c", now))
    }

    /** 短密钥直接拒绝构造：签名强度不够等于没签。 */
    @Test
    fun requiresLongEnoughSecret() {
        val failure = runCatching { StreamTicketCodec("too-short") }
        assertTrue(failure.isFailure)
    }
}

class StreamRoutesTest {

    private val now = 1_800_000_000_000L
    private val clock = object : Clock { override fun nowMillis(): Long = now }
    private val day = "2026-12-01"
    private val audio = ByteArray(4_096) { 7 }

    private val tracks = InMemoryTrackRepository(
        listOf(Track("t1", "u1", "u/u1/t1.mp3", "Song", null, null, null, audio.size.toLong(), "audio/mpeg", now)),
    )
    private val quotas = InMemoryQuotaRepository().apply { setQuota("u1", Quota(10_000, 0, 0)) }
    private val plans = InMemoryPlanRepository().apply {
        setSubscription(Subscription("u1", "lite", now, now + 30 * 86_400_000L, "manual", quotaBytes = 100L * 1024 * 1024 * 1024, trafficBytes = 30L * 1024 * 1024 * 1024, maxDevices = 3, allowStream = true, maxBitrate = 320_000, allowDownload = true))
    }
    private val reader = InMemoryObjectReader().apply { put("u/u1/t1.mp3", audio) }
    private val codec = StreamTicketCodec(SECRET)

    private val service = TransferService(
        tracks = tracks,
        uploads = InMemoryUploadRepository(tracks, quotas),
        quotas = quotas,
        plans = plans,
        catalog = object : ObjectCatalog { override suspend fun stat(objectKey: String): Long? = null },
        delivery = SignedDeliveryUrls(BASE_URL, codec),
        nowMillis = { now },
    )

    private val auth = AuthService(
        users = seededUsers(now, "u1", "u2"),
        sessions = InMemorySessionRepository(),
        codes = InMemoryCodeRepository(),
        hasher = object : PasswordHasher {
            override suspend fun hash(raw: String): String = raw
            override suspend fun verify(raw: String, stored: String): Boolean = raw == stored
        },
        clock = clock,
        random = object : RandomSource { override fun bytes(size: Int) = ByteArray(size) { 1 } },
        config = AuthConfig(accessTokenSecret = "0123456789abcdef0123456789abcdef"),
    )

    private fun token(userId: String) = runBlocking { auth.accessTokens.issue(userId, now).first }

    private fun ticketOf(url: String): String =
        Regex("ticket=([^&\"]+)").find(url)!!.groupValues[1]

    @Test
    fun playReturnsUrlPointingAtOurOwnStreamEndpoint() = runBlocking<Unit> {
        val url = service.playUrl("u1", "t1", 320, day)

        assertTrue(url.startsWith("$BASE_URL/api/v1/stream?ticket="), url)
        val grant = codec.decode(ticketOf(url), now)
        assertEquals("u1", grant!!.userId)
        assertEquals("t1", grant.trackId)
        assertEquals(DeliveryKind.PLAY, grant.kind)
        assertEquals(320, grant.maxKbps)
    }

    /** 免费用户请求高码率时，票据里记的是**压过之后**的码率。 */
    @Test
    fun ticketRecordsCappedBitrate() = runBlocking<Unit> {
        val liteOnly = InMemoryPlanRepository().apply {
            setSubscription(Subscription("u1", "lite", now, now + 86_400_000L, "manual", quotaBytes = 100L * 1024 * 1024 * 1024, trafficBytes = 30L * 1024 * 1024 * 1024, maxDevices = 3, allowStream = true, maxBitrate = 320_000, allowDownload = true))
        }
        val liteService = TransferService(
            tracks = tracks,
            uploads = InMemoryUploadRepository(tracks, quotas),
            quotas = quotas,
            plans = liteOnly,
            catalog = object : ObjectCatalog { override suspend fun stat(objectKey: String): Long? = null },
            delivery = SignedDeliveryUrls(BASE_URL, codec),
            nowMillis = { now },
        )

        val grant = codec.decode(ticketOf(liteService.playUrl("u1", "t1", 1_411, day)), now)

        assertEquals(320, grant!!.maxKbps, "lite 套餐上限 320kbps")
    }

    /** 封面：用对象真实的图片 MIME 下发，并且允许客户端缓存到票据过期。 */
    @Test
    fun coverIsServedWithImageContentTypeAndCacheable() = testApplication {
        val coverBytes = ByteArray(256) { 9 }
        val coverTracks = InMemoryTrackRepository(
            listOf(Track("t1", "u1", "u/u1/t1.mp3", "Song", null, null, null, audio.size.toLong(), "audio/mpeg", now,
                coverKey = "u/u1/t1.cover")),
        )
        val pngReader = InMemoryObjectReader(contentType = "image/png").apply {
            put("u/u1/t1.mp3", audio)
            put("u/u1/t1.cover", coverBytes)
        }
        application.streamModule(
            tickets = codec,
            tracks = coverTracks,
            quotas = quotas,
            reader = pngReader,
            today = { day },
            now = { now },
        )
        val ticket = codec.encode(
            DeliveryGrant("u1", "t1", DeliveryKind.COVER, 0, now + 86_400_000L),
        )
        val response = client.get("/api/v1/stream?ticket=$ticket")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("image/png", response.headers[HttpHeaders.ContentType])
        val cacheControl = response.headers[HttpHeaders.CacheControl].orEmpty()
        assertTrue(cacheControl.startsWith("private, max-age="), cacheControl)
        assertTrue("no-store" !in cacheControl, cacheControl)
        assertEquals(coverBytes.size, response.readRawBytes().size)
    }

    @Test
    fun emergencyPreventsDownloadsButNotPlayback() = testApplication {
        val store = GuardFixture().also { it.policy = it.policy.copy(emergency = true) }
        val guard = SecurityGuard(store, { now })
        guard.sync()
        application.installSecurity(guard)
        application.streamModule(codec, tracks, quotas, reader, { day }, { now })
        val download = client.get("/api/v1/stream?ticket=${codec.encode(grant(DeliveryKind.DOWNLOAD))}")
        assertEquals(HttpStatusCode.ServiceUnavailable, download.status)
        assertEquals("15", download.headers["Retry-After"])
        val play = client.get("/api/v1/stream?ticket=${codec.encode(grant(DeliveryKind.PLAY))}")
        assertEquals(HttpStatusCode.OK, play.status)
        assertEquals(audio.size, play.readRawBytes().size)
        assertEquals(0, store.claimed)
    }

    @Test
    fun streamServesBytesAndRecordsTraffic() = testApplication {
        application.streamModule(
            tickets = codec,
            tracks = tracks,
            quotas = quotas,
            reader = reader,
            today = { day },
            now = { now },
        )
        val url = "/api/v1/stream?ticket=${codec.encode(grant(DeliveryKind.DOWNLOAD))}"

        val response = client.get(url)

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.readRawBytes()
        assertEquals(audio.size, body.size)

        // 关键断言：真正写出去的字节数被记进了 t_usage_daily 的口径里。
        assertEquals(audio.size.toLong(), quotas.trafficSince("u1", day))
    }

    @Test
    fun streamRejectsMissingOrBadTicket() = testApplication {
        application.streamModule(codec, tracks, quotas, reader, { day }, { now })

        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/stream").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/stream?ticket=nonsense").status)
    }

    @Test
    fun streamRejectsExpiredTicket() = testApplication {
        application.streamModule(codec, tracks, quotas, reader, { day }, { now + 10 * 60 * 1000 })
        val expired = codec.encode(grant(DeliveryKind.DOWNLOAD))

        assertEquals(
            HttpStatusCode.Forbidden,
            client.get("/api/v1/stream?ticket=$expired").status,
        )
    }

    private fun grant(kind: DeliveryKind) = com.zxhhyj.starmusic.library.DeliveryGrant(
        userId = "u1",
        trackId = "t1",
        kind = kind,
        maxKbps = 0,
        expiresAtMillis = now + 60_000,
    )

    @Test
    fun streamDoesNotLeakAnotherUsersTrack() = testApplication {
        application.streamModule(codec, tracks, quotas, reader, { day }, { now })
        val foreign = com.zxhhyj.starmusic.library.DeliveryGrant(
            userId = "u2",
            trackId = "t1",
            kind = DeliveryKind.DOWNLOAD,
            maxKbps = 0,
            expiresAtMillis = now + 60_000,
        )

        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/v1/stream?ticket=${codec.encode(foreign)}").status,
        )
    }

    @Test
    fun downloadUsesTicketTooWhenProxyEnabled() = runBlocking<Unit> {
        val url = service.downloadUrl("u1", "t1", day)
        val grant = codec.decode(ticketOf(url), now)
        assertEquals(DeliveryKind.DOWNLOAD, grant!!.kind)
    }
}
