package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.PlaybackResponse
import com.zxhhyj.music.protocol.music.UploadGrantResponse
import com.zxhhyj.starmusic.library.DeliveryKind
import com.zxhhyj.starmusic.library.MediaDirection
import com.zxhhyj.starmusic.library.MediaNode
import com.zxhhyj.starmusic.library.MediaNodeLoad
import com.zxhhyj.starmusic.library.MediaNodeRegistry
import com.zxhhyj.starmusic.library.MediaUploadGrant
import com.zxhhyj.starmusic.storage.InMemoryObjectReader
import io.ktor.client.request.options
import kotlinx.serialization.json.Json
import kotlin.test.assertNull
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.RandomSource
import com.zxhhyj.starmusic.library.InMemoryPlanRepository
import com.zxhhyj.starmusic.library.InMemoryQuotaRepository
import com.zxhhyj.starmusic.library.InMemoryTrackRepository
import com.zxhhyj.starmusic.library.InMemoryUploadRepository
import com.zxhhyj.starmusic.library.AudioProbe
import com.zxhhyj.starmusic.library.ObjectCatalog
import com.zxhhyj.starmusic.library.Quota
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.storage.ObjectWriteFailed
import com.zxhhyj.starmusic.storage.ObjectWriteSizeMismatch
import com.zxhhyj.starmusic.storage.ObjectWriter
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransferRoutesTest {
    private val now = 1_800_000_000_000L
    private val day = "2026-12-01"
    private var counter = 0
    private val tracks = InMemoryTrackRepository(
        listOf(Track("t1", "u1", "u/u1/t1.mp3", "Song", null, null, null, 10, "audio/mpeg", now)),
    )
    private val quotas = InMemoryQuotaRepository().apply { setQuota("u1", Quota(1000, 0, 0)) }
    private val uploads = InMemoryUploadRepository(tracks, quotas)
    private val stored = mutableMapOf<String, ByteArray>()
    private val storedTypes = mutableMapOf<String, String>()
    private var writerCalls = 0
    private var failWrite = false
    private var writeDelay = 0L
    private val writer = object : ObjectWriter {
        override suspend fun put(
            objectKey: String, sizeBytes: Long, channel: ByteReadChannel,
            contentType: String?, onBytesRead: (Long) -> Unit,
        ) {
            if (contentType != null) storedTypes[objectKey] = contentType
            writerCalls++
            val buffer = ByteArray(64)
            var offset = 0
            val bytes = ByteArray(sizeBytes.toInt())
            while (true) {
                val count = channel.readAvailable(buffer, 0, buffer.size)
                if (count == -1) break
                if (count == 0) continue
                onBytesRead(count.toLong())
                if (offset + count > bytes.size) throw ObjectWriteSizeMismatch()
                buffer.copyInto(bytes, offset, 0, count)
                offset += count
            }
            if (offset != bytes.size) throw ObjectWriteSizeMismatch()
            stored[objectKey] = bytes
            if (failWrite) throw ObjectWriteFailed()
            delay(writeDelay)
        }
        override suspend fun delete(objectKey: String): Boolean {
            stored.remove(objectKey)
            return true
        }
    }
    private val codec = StreamTicketCodec("stream-ticket-secret-0123456789abcdef")
    private val legacyDelivery = SignedDeliveryUrls("https://api.test", codec)
    private val nodeA = MediaNode("a", "https://media-a.api.test", 25_000_000)
    private val nodeB = MediaNode("b", "https://media-b.api.test", 25_000_000)
    private var selectedNode: MediaNode? = nodeA
    private data class FixtureGrant(val userId: String, val nodeId: String, val size: Long)
    private val grants = mutableMapOf<String, FixtureGrant>()
    private val registry = object : MediaNodeRegistry {
        override suspend fun heartbeat(node: MediaNode, load: MediaNodeLoad) = Unit
        override suspend fun withdraw(nodeId: String) { selectedNode = null }
        override suspend fun select(direction: MediaDirection): MediaNode? = selectedNode
        override suspend fun reserveUploadGrant(userId: String, sizeBytes: Long, ticketDigest: String): MediaUploadGrant? {
            val node = selectedNode ?: return null
            grants[ticketDigest] = FixtureGrant(userId, node.id, sizeBytes)
            return MediaUploadGrant(node, now + 60_000)
        }
        override suspend fun claimUploadGrant(nodeId: String, sizeBytes: Long, ticketDigest: String): String? {
            val grant = grants[ticketDigest]?.takeIf { it.nodeId == nodeId && it.size == sizeBytes } ?: return null
            grants.remove(ticketDigest)
            return grant.userId
        }
    }
    private val service = TransferService(
        tracks = tracks,
        uploads = uploads,
        quotas = quotas,
        plans = InMemoryPlanRepository(),
        catalog = object : ObjectCatalog {
            override suspend fun stat(objectKey: String): Long? = stored[objectKey]?.size?.toLong()
        },
        delivery = legacyDelivery,
        nowMillis = { now },
    )
    private val auth = AuthService(
        users = seededUsers(now, "u1", "u2"), sessions = InMemorySessionRepository(), codes = InMemoryCodeRepository(),
        hasher = object : PasswordHasher {
            override suspend fun hash(raw: String): String = raw
            override suspend fun verify(raw: String, stored: String): Boolean = raw == stored
        },
        clock = object : Clock { override fun nowMillis(): Long = now },
        random = object : RandomSource { override fun bytes(size: Int) = ByteArray(size) { 1 } },
        config = AuthConfig(accessTokenSecret = "0123456789abcdef0123456789abcdef"),
    )
    private fun token(userId: String = "u1") = "Bearer ${auth.accessTokens.issue(userId, now).first}"

    /** 最小 ID3v2.3 标签 + 零填充，得到 size 字节的可解析 MP3（strict 模式需要标题标签）。 */
    private fun taggedAudio(size: Int, title: String = "Sample"): ByteArray {
        require(size >= 40) { "size too small for an ID3 header + one frame" }
        val text = title.encodeToByteArray()
        val payload = byteArrayOf(0x00) + text
        val frameSize = payload.size
        val frame = "TIT2".encodeToByteArray() + byteArrayOf(
            (frameSize ushr 24).toByte(), (frameSize ushr 16).toByte(),
            (frameSize ushr 8).toByte(), frameSize.toByte(),
            0, 0,
        ) + payload
        fun syncSafe(n: Int): ByteArray = byteArrayOf(
            ((n ushr 21) and 0x7F).toByte(), ((n ushr 14) and 0x7F).toByte(),
            ((n ushr 7) and 0x7F).toByte(), (n and 0x7F).toByte(),
        )
        val header = "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0) + syncSafe(frame.size)
        val out = ByteArray(size)
        header.copyInto(out)
        frame.copyInto(out, header.size)
        return out
    }

    private fun withApp(
        timeout: Long = 10_000,
        limit: Long = 1024,
        node: MediaNode? = null,
        // 与生产默认一致：没有可解析的标题标签就拒绝入库。
        requireParsedMetadata: Boolean = true,
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        application.transferModule(service, auth, { day }, BalancedDeliveryUrls(registry, codec, legacyDelivery))
        application.mediaGrantModule(auth, registry, { "A".repeat(43) }, maxUploadBytes = limit)
        application.uploadModule(service, auth::authenticate, writer, quotas, { now }, { day }, { "id${counter++}" }, limit, timeout,
            mediaNode = node, nodes = registry, corsOrigin = "https://api.test",
            readTags = { objectKey -> stored[objectKey]?.let(AudioProbe::probe) },
            requireParsedMetadata = requireParsedMetadata)
        application.streamModule(codec, tracks, quotas, InMemoryObjectReader().apply { put("u/u1/t1.mp3", ByteArray(10)) }, { day }, { now }, nodeId = node?.id, corsOrigin = "https://api.test")
        block()
    }

    @Test
    fun uploadRequiresAuthBeforeBodyOrQuota() = withApp {
        val response = client.post(StarMusicApiPaths.UPLOADS) {
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(100))
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
        assertEquals(0, writerCalls)
        assertEquals(Quota(1000, 0, 0), quotas.quota("u1"))
    }

    @Test
    fun uploadsThroughServerAndReturnsOnlyTrackMetadata() = withApp {
        val audio = taggedAudio(400)
        val response = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(audio)
        }
        assertEquals(HttpStatusCode.Created, response.status)
        val body = response.bodyAsText()
        assertTrue("\"sizeBytes\":400" in body, body)
        assertFalse("objectKey" in body || "uploadUrl" in body || "cos.test" in body, body)
        assertTrue(audio.contentEquals(stored.values.single()))
        assertEquals(Quota(1000, 400, 0), quotas.quota("u1"))
        assertEquals(400L, quotas.usage("u1", day, day).single().bytesIn)
        assertEquals(400L, tracks.find("u1", "id0")?.sizeBytes)
    }

    @Test
    // 文件名兜底只在允许「无标签」时生效；生产默认严格，所以这里显式放开。
    fun uploadUsesDecodedFileNameAsFallbackTitle() = withApp(requireParsedMetadata = false) {
        // Web 端用 percent-encoding 传原文件名；无标题标签时以它为兜底，避免列表出现「未知」。
        val response = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            header("X-Star-Filename", "%E6%99%B4%E5%A4%A9.mp3")
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(100))
        }
        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals("晴天", tracks.find("u1", "id0")?.title)
    }

    @Test
    fun rejectsOversizedAndOverQuotaBeforeStorageWrite() = withApp(limit = 2000) {
        val overLimit = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(2001))
        }
        assertEquals(HttpStatusCode.PayloadTooLarge, overLimit.status)
        val overQuota = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(1001))
        }
        assertEquals(HttpStatusCode.PaymentRequired, overQuota.status)
        assertEquals(0, writerCalls)
        assertEquals(Quota(1000, 0, 0), quotas.quota("u1"))
    }

    @Test
    fun upstreamFailureCleansObjectAndReservationAndRecordsInboundBytes() = withApp {
        failWrite = true
        val response = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(400))
        }
        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals(Quota(1000, 0, 0), quotas.quota("u1"))
        assertTrue(stored.isEmpty())
        assertEquals(400L, quotas.usage("u1", day, day).single().bytesIn)
    }

    @Test
    fun timeoutCleansPreviouslyWrittenObjectAndReservation() = withApp(timeout = 100) {
        writeDelay = 5_000
        val response = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(100))
        }
        assertEquals(HttpStatusCode.RequestTimeout, response.status)
        assertEquals(Quota(1000, 0, 0), quotas.quota("u1"))
        assertTrue(stored.isEmpty())
    }

    @Test
    fun legacyPresignedUploadEndpointsNoLongerExist() = withApp {
        assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/uploads/presign") {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.Application.Json)
            setBody("""{"sizeBytes":100}""")
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("/api/v1/uploads/id/complete") {
            header(HttpHeaders.Authorization, token())
        }.status)
        assertEquals(0, writerCalls)
    }

    @Test
    fun freePlanStreamsAndDownloadsThroughRelay() = withApp {
        val play = client.get("/api/v1/tracks/t1/play") { header(HttpHeaders.Authorization, token()) }
        assertEquals(HttpStatusCode.OK, play.status)
        assertTrue("https://api.test/api/v1/stream?ticket=" in play.bodyAsText(), play.bodyAsText())
        val playback = Json.decodeFromString<PlaybackResponse>(play.bodyAsText())
        assertEquals(now + 20 * 60 * 1000, playback.expiresAtEpochMs)
        val download = client.get("/api/v1/tracks/t1/download") { header(HttpHeaders.Authorization, token()) }
        assertEquals(HttpStatusCode.OK, download.status)
        val body = download.bodyAsText()
        assertTrue("https://api.test/api/v1/stream?ticket=" in body, body)
        assertFalse("cos.test" in body || "u/u1/t1.mp3" in body, body)
    }

    @Test
    fun strictUploadWithoutParsedTagsIsRejectedAndDeleted() = withApp(requireParsedMetadata = true) {
        val response = client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(ByteArray(100))
        }
        assertEquals(HttpStatusCode.UnsupportedMediaType, response.status)
        assertTrue(stored.isEmpty(), "unparsed object must be deleted")
        assertEquals(Quota(1000, 0, 0), quotas.quota("u1"))
    }

    @Test
    fun grantsAreBoundToNodeAndSizeAndConsumedOnce() = withApp(node = nodeA) {
        suspend fun issue(size: Long) = client.post(StarMusicApiPaths.MEDIA_UPLOAD_GRANTS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.Application.Json)
            setBody("""{"sizeBytes":$size}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, client.post(StarMusicApiPaths.MEDIA_UPLOAD_GRANTS).status)
        assertEquals(HttpStatusCode.PayloadTooLarge, issue(1025).status)
        selectedNode = nodeB
        val wrong = Json.decodeFromString<UploadGrantResponse>(issue(100).bodyAsText())
        assertEquals(nodeB.origin + StarMusicApiPaths.MEDIA_UPLOAD, wrong.url)
        suspend fun submit(grant: UploadGrantResponse, size: Int, origin: String = "https://api.test") = client.post(StarMusicApiPaths.MEDIA_UPLOAD) {
            header(HttpHeaders.Authorization, "Bearer ${grant.ticket}")
            header(HttpHeaders.Origin, origin)
            contentType(ContentType.parse("audio/mpeg"))
            setBody(taggedAudio(size))
        }
        assertEquals(HttpStatusCode.Unauthorized, submit(wrong, 100).status)
        assertEquals(0, writerCalls)
        selectedNode = nodeA
        val grantResponse = issue(100)
        assertEquals(HttpStatusCode.OK, grantResponse.status)
        assertEquals("no-store", grantResponse.headers[HttpHeaders.CacheControl])
        val grant = Json.decodeFromString<UploadGrantResponse>(grantResponse.bodyAsText())
        assertEquals(nodeA.origin + StarMusicApiPaths.MEDIA_UPLOAD, grant.url)
        assertEquals(HttpStatusCode.Forbidden, submit(grant, 100, "https://untrusted.test").status)
        assertEquals(HttpStatusCode.Unauthorized, submit(grant, 99).status)
        assertEquals(0, writerCalls)
        assertEquals(Quota(1000, 0, 0), quotas.quota("u1"))
        val accepted = submit(grant, 100)
        assertEquals(HttpStatusCode.Created, accepted.status)
        assertEquals("https://api.test", accepted.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(HttpStatusCode.Unauthorized, submit(grant, 100).status)
        assertEquals(1, writerCalls)
        assertEquals(Quota(1000, 100, 0), quotas.quota("u1"))
    }

    @Test
    fun directPlaybackIsNodeBoundAndLegacyRemainsSameOrigin() = withApp(node = nodeA) {
        suspend fun download(direct: Boolean): String = Json.decodeFromString<PlaybackResponse>(client.get("/api/v1/tracks/t1/download" + if (direct) "?delivery=direct" else "") {
            header(HttpHeaders.Authorization, token())
        }.bodyAsText()).url
        val legacy = download(false)
        assertTrue(legacy.startsWith("https://api.test/api/v1/stream?ticket="))
        assertNull(codec.decode(legacy.substringAfter("ticket="), now)?.nodeId)
        selectedNode = nodeB
        val wrong = download(true)
        assertTrue(wrong.startsWith(nodeB.origin + "/api/v1/stream?ticket="))
        val wrongGrant = codec.decode(wrong.substringAfter("ticket="), now)!!
        assertEquals(nodeB.id, wrongGrant.nodeId)
        assertEquals(DeliveryKind.DOWNLOAD, wrongGrant.kind)
        assertEquals(HttpStatusCode.Forbidden, client.get(wrong.substringAfter(nodeB.origin)).status)
        selectedNode = nodeA
        val valid = download(true)
        assertEquals(HttpStatusCode.OK, client.get(valid.substringAfter(nodeA.origin)).status)
        assertEquals(HttpStatusCode.OK, client.get(legacy.substringAfter("https://api.test")).status)
        selectedNode = null
        assertTrue(download(true).startsWith("https://api.test/api/v1/stream?ticket="))
        assertEquals(HttpStatusCode.ServiceUnavailable, client.post(StarMusicApiPaths.MEDIA_UPLOAD_GRANTS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.Application.Json)
            setBody("""{"sizeBytes":100}""")
        }.status)
    }

    @Test
    fun mediaCorsAllowsOnlyConfiguredOriginAndMethods() = withApp(node = nodeA) {
        suspend fun preflight(origin: String, method: String, headers: String) = client.options(StarMusicApiPaths.MEDIA_UPLOAD) {
            header(HttpHeaders.Origin, origin)
            header(HttpHeaders.AccessControlRequestMethod, method)
            header(HttpHeaders.AccessControlRequestHeaders, headers)
        }
        val allowed = preflight("https://api.test", "POST", "authorization,content-type,X-Star-Filename")
        assertEquals(HttpStatusCode.NoContent, allowed.status)
        assertEquals("https://api.test", allowed.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals("POST", allowed.headers[HttpHeaders.AccessControlAllowMethods])
        assertTrue(
            allowed.headers[HttpHeaders.AccessControlAllowHeaders].orEmpty().contains("x-star-filename"),
            "预检必须允许 X-Star-Filename，否则 Web 上传会被 OPTIONS 拦下",
        )
        assertNull(allowed.headers[HttpHeaders.AccessControlAllowCredentials])
        val denied = preflight("https://untrusted.test", "POST", "authorization")
        assertEquals(HttpStatusCode.Forbidden, denied.status)
        assertNull(denied.headers[HttpHeaders.AccessControlAllowOrigin])
        assertEquals(HttpStatusCode.Forbidden, preflight("https://api.test", "PUT", "authorization").status)
        assertEquals(HttpStatusCode.Forbidden, preflight("https://api.test", "POST", "x-other").status)
        val health = client.get(MEDIA_HEALTH_PATH)
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals(nodeA.id, health.bodyAsText())
    }

    @Test
    fun unregisteredNodeRetainsLegacyUploads() = withApp {
        assertEquals(HttpStatusCode.ServiceUnavailable, client.get(MEDIA_HEALTH_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, client.post(StarMusicApiPaths.MEDIA_UPLOAD).status)
        assertEquals(HttpStatusCode.Created, client.post(StarMusicApiPaths.UPLOADS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.parse("audio/mpeg"))
            setBody(taggedAudio(100))
        }.status)
    }

    @Test
    fun loadMeterUsesActiveTransfersAndRecentRate() {
        val meter = MediaLoadMeter()
        assertEquals(MediaNodeLoad(), meter.sample(now))
        meter.uploadStarted()
        meter.streamStarted()
        meter.received(10_000)
        meter.sent(20_000)
        assertEquals(MediaNodeLoad(1, 1, 1_000, 2_000), meter.sample(now + 5_000))
        meter.uploadFinished()
        meter.streamFinished()
        assertEquals(MediaNodeLoad(0, 0, 500, 1000), meter.sample(now + 10_000))
    }
}
