@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.TrackDto
import com.zxhhyj.starmusic.api.BalancedDeliveryUrls
import com.zxhhyj.starmusic.api.CodeSender
import com.zxhhyj.starmusic.api.SignedDeliveryUrls
import com.zxhhyj.starmusic.api.StreamTicketCodec
import com.zxhhyj.starmusic.api.authModule
import com.zxhhyj.starmusic.api.libraryExtrasModule
import com.zxhhyj.starmusic.api.libraryModule
import com.zxhhyj.starmusic.api.mediaGrantModule
import com.zxhhyj.starmusic.api.streamModule
import com.zxhhyj.starmusic.api.transferModule
import com.zxhhyj.starmusic.api.uploadModule
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.Pbkdf2PasswordHasher
import com.zxhhyj.starmusic.auth.SecureRandomSource
import com.zxhhyj.starmusic.billing.Entitlements
import com.zxhhyj.starmusic.cloud.CloudHttpException
import com.zxhhyj.starmusic.cloud.CloudHttpResponse
import com.zxhhyj.starmusic.cloud.CloudStorage
import com.zxhhyj.starmusic.cloud.CloudTransport
import com.zxhhyj.starmusic.cloud.StarMusicCloudSdk
import com.zxhhyj.starmusic.library.AudioProbe
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.MediaNode
import com.zxhhyj.starmusic.library.MediaNodeLoad
import com.zxhhyj.starmusic.library.ObjectCatalog
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.library.toEntitlementPlan
import com.zxhhyj.starmusic.maintenance.MaintenanceRepository
import com.zxhhyj.starmusic.maintenance.MaintenanceService
import com.zxhhyj.starmusic.maintenance.ObjectLister
import com.zxhhyj.starmusic.maintenance.ObjectStorage
import com.zxhhyj.starmusic.maintenance.ReconcileService
import com.zxhhyj.starmusic.maintenance.StoredObject
import com.zxhhyj.starmusic.storage.ObjectPayload
import com.zxhhyj.starmusic.storage.ObjectReader
import com.zxhhyj.starmusic.storage.ObjectWriter
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readRemaining
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import org.junit.Assume.assumeTrue

/** 真实 SDK → Ktor 测试引擎 → 生产仓储 → PostgreSQL。邮件和 COS 仅在内存中保存。 */
class PostgresSdkIntegrationTest {
    private val tag = UUID.randomUUID().toString()
    private val emailA = "sdk-a-$tag@example.test"
    private val emailB = "sdk-b-$tag@example.test"
    private val password = "Test!9-$tag"
    private val codes = ConcurrentHashMap<String, String>()
    private val objects = TestObjects()
    private val node = MediaNode("it-$tag", ORIGIN, 1_000_000L)
    private val tickets = StreamTicketCodec(UUID.randomUUID().toString())

    @Test
    fun `two SDK clients synchronize media and isolate accounts`() = withServer { db, nodes ->
        val first = sdk(client)
        first.register(emailA)
        val owner = assertNotNull(first.user).id
        val initial = first.quota()
        assertEquals(0L, initial.usedBytes)

        // 一秒 8 kHz 单声道静音，含 Vorbis 注释和一张 1×1 PNG 封面。
        val audio = checkNotNull(javaClass.getResourceAsStream("/silence.flac")).use { it.readBytes() }
        val size = audio.size.toLong()
        val track = upload(first, nodes, audio)
        assertEquals(size, track.sizeBytes)
        assertEquals(size, first.quota().usedBytes)
        assertEquals(0L, first.quota().pendingBytes)

        val storage = SessionStorage()
        val second = sdk(client, storage)
        assertTrue(second.login(emailA, password), second.lastError.toString())
        val synced = second.tracks().tracks.single()
        assertEquals(track.id, synced.id)
        assertEquals("静音测试", synced.title)
        assertEquals("Star Music", synced.artist)
        assertEquals(1000, synced.durationMs)
        assertEquals("audio/flac", synced.mime)
        assertEquals(track.id, second.search("静音测试").tracks.single().id)
        assertEquals("[00:00.00]测试用静音", second.lyrics(track.id))
        val cover = client.get(assertNotNull(synced.coverUrl)).bodyAsBytes()
        assertContentEquals(assertNotNull(AudioProbe.probe(audio)?.tags?.coverBytes), cover)

        val play = second.play(track.id).url
        assertEquals(node.id, tickets.decode(play.substringAfter("ticket="), epochMillis())?.nodeId)
        val range = client.get(play) { header(HttpHeaders.Range, "bytes=64-127") }
        assertEquals(HttpStatusCode.PartialContent, range.status)
        assertEquals("bytes 64-127/$size", range.headers[HttpHeaders.ContentRange])
        assertContentEquals(audio.copyOfRange(64, 128), range.bodyAsBytes())
        val download = client.get(second.download(track.id).url)
        assertEquals(HttpStatusCode.OK, download.status)
        assertContentEquals(audio, download.bodyAsBytes())
        val usage = first.usage(DAY, DAY).days.single()
        assertEquals(size, usage.bytesIn)
        assertEquals(cover.size + 64 + size, usage.bytesOut)

        second.logout()
        assertNull(second.user)
        assertFalse(sdk(client, storage).restoreSession())
        second.register(emailB)
        assertNotEquals(owner, assertNotNull(second.user).id)
        assertTrue(second.tracks().tracks.isEmpty())
        assertTrue(second.search("静音测试").tracks.isEmpty())
        assertEquals(0L, second.quota().usedBytes)
        assertTrue(second.usage(DAY, DAY).days.isEmpty())
        assertEquals(404, assertFailsWith<CloudHttpException> { second.play(track.id) }.status)
        assertEquals(404, assertFailsWith<CloudHttpException> { second.download(track.id) }.status)
        assertEquals(404, second.request("DELETE", StarMusicApiPaths.track(track.id)).status)
        assertEquals(track.id, first.tracks().tracks.single().id)

        second.logout()
        assertTrue(second.login(emailA, password), second.lastError.toString())
        val restored = sdk(client, storage)
        assertTrue(restored.restoreSession(), restored.lastError.toString())
        assertEquals(owner, assertNotNull(restored.user).id)
        assertEquals(track.id, restored.tracks().tracks.single().id)
        restored.deleteTrack(track.id)
        assertTrue(first.tracks().tracks.isEmpty())
        assertTrue(restored.tracks().tracks.isEmpty())
        assertEquals(HttpStatusCode.NotFound, client.get(play).status)
        assertEquals(size, first.quota().usedBytes)
        purgeAndReconcile(db, owner, track.id)
        assertEquals(initial, first.quota())
    }

    @Test
    fun `unrecognized upload releases its reservation but counts bytes received`() = withServer { _, nodes ->
        val account = sdk(client)
        account.register(emailA)
        val initial = account.quota()
        val invalid = "invalid FLAC payload".encodeToByteArray()
        val failure = assertFailsWith<CloudHttpException> { upload(account, nodes, invalid) }
        assertEquals(415, failure.status)
        assertEquals(initial, account.quota())
        assertTrue(account.tracks().tracks.isEmpty())
        assertTrue(objects.bytes.isEmpty())
        assertEquals(invalid.size.toLong(), account.usage(DAY, DAY).days.single().bytesIn)
    }

    private suspend fun ApplicationTestBuilder.upload(
        account: StarMusicCloudSdk, nodes: PgMediaNodeRegistry, audio: ByteArray,
    ): TrackDto {
        nodes.heartbeat(node, MediaNodeLoad())
        return account.upload(audio.size.toLong()) { url, authorization ->
            assertEquals(ORIGIN + StarMusicApiPaths.MEDIA_UPLOAD, url)
            client.post(url) {
                header(HttpHeaders.Authorization, authorization)
                contentType(ContentType.parse("audio/flac"))
                setBody(audio)
            }.cloudResponse()
        }
    }

    private fun withServer(block: suspend ApplicationTestBuilder.(ServerDatabase, PgMediaNodeRegistry) -> Unit) {
        val url = System.getenv("STAR_TEST_DATABASE_URL")
        assumeTrue("STAR_TEST_DATABASE_URL required", !url.isNullOrBlank())
        testApplication {
            val db = openDatabase(
                requireNotNull(url),
                System.getenv("STAR_TEST_DATABASE_USER") ?: "starmusic",
                System.getenv("STAR_TEST_DATABASE_PASSWORD").orEmpty(),
                "migrate",
            )
            try {
                val nodes = PgMediaNodeRegistry(db.postgres, ORIGIN)
                application { installServer(db, nodes) }
                block(db, nodes)
            } finally {
                withContext(NonCancellable) {
                    try {
                        cleanup(db)
                    } finally {
                        db.storm.close()
                    }
                }
            }
        }
    }

    private suspend fun cleanup(db: ServerDatabase) {
        db.storm.execSQL("DELETE FROM t_media_node WHERE id = ?", listOf(node.id))
        for (email in listOf(emailA, emailB)) {
            db.storm.execSQL("DELETE FROM t_verify_code WHERE target = ?", listOf(email))
            db.storm.execSQL(
                "DELETE FROM t_user WHERE id IN (SELECT user_id FROM t_identity WHERE kind = 'email' AND value = ?)",
                listOf(email),
            )
        }
    }

    private suspend fun StarMusicCloudSdk.register(email: String) {
        assertTrue(requestRegistrationCode(email), lastError.toString())
        assertTrue(completeRegistration(assertNotNull(codes.remove(email)), password), lastError.toString())
    }

    private fun Application.installServer(db: ServerDatabase, nodes: PgMediaNodeRegistry) {
        val auth = AuthService(
            users = PgUserRepository(db.storm),
            sessions = PgSessionRepository(db.storm),
            codes = PgCodeRepository(db.storm),
            devices = PgDeviceRepository(db.storm),
            hasher = Pbkdf2PasswordHasher(iterations = 10_000),
            clock = object : Clock { override fun nowMillis() = epochMillis() },
            random = SecureRandomSource,
            config = AuthConfig(accessTokenSecret = UUID.randomUUID().toString()),
        )
        val tracks = PgTrackRepository(db.storm, db.postgres)
        val quotas = PgUserQuotaRepository(db.storm)
        val plans = PgPlanRepository(db.storm)
        val library = LibraryService(tracks, quotas, plans)
        val delivery = SignedDeliveryUrls(ORIGIN, tickets)
        val transfer = TransferService(
            tracks, PgUploadRepository(db.storm, db.postgres), quotas, plans, objects, delivery,
            entitlements = { Entitlements(plans.plans().map { it.toEntitlementPlan() }) },
            nowMillis = ::epochMillis,
        )
        authModule(auth, codeSender = CodeSender { email, _, code -> codes[email] = code })
        libraryModule(library, auth, ::epochMillis, { DAY }, transfer::coverUrl)
        libraryExtrasModule(library, auth, ::epochMillis, { UUID.randomUUID().toString() }, transfer::coverUrl)
        transferModule(transfer, auth, { DAY }, BalancedDeliveryUrls(nodes, tickets, delivery))
        mediaGrantModule(auth, nodes)
        uploadModule(
            transfer, auth::authenticate, objects, quotas, ::epochMillis, { DAY },
            newId = { "trk_" + UUID.randomUUID() },
            mediaNode = node, nodes = nodes, readTags = { key -> AudioProbe.probe(objects.bytes.getValue(key)) },
        )
        streamModule(tickets, tracks, quotas, objects, { DAY }, ::epochMillis, nodeId = node.id)
    }

    // 只提前回收本例创建的曲目，避免清理本地测试库里其他账号的数据。
    private suspend fun purgeAndReconcile(db: ServerDatabase, owner: String, trackId: String) {
        val repository = PgMaintenanceRepository(db.storm)
        val scoped = object : MaintenanceRepository by repository {
            override suspend fun tracksDeletedBefore(cutoff: Long, limit: Int) =
                repository.tracksDeletedBefore(cutoff, limit).filter { it.id == trackId }
        }
        val service = MaintenanceService(scoped, objects, deletedTrackGraceMillis = 0)
        assertEquals(1, service.purgeDeletedTracks(epochMillis()).rowsDeleted)
        assertTrue(objects.bytes.isEmpty())
        assertNotNull(ReconcileService(repository, objects).reconcileUser(owner))
    }

    private suspend fun sdk(client: HttpClient, storage: SessionStorage = SessionStorage()): StarMusicCloudSdk {
        val transport = object : CloudTransport {
            override suspend fun request(
                method: String, url: String, headers: Map<String, String>, body: String?,
            ) = client.request(url) {
                this.method = HttpMethod.parse(method)
                headers.forEach { (key, value) -> header(key, value) }
                if (body != null) setBody(body)
            }.cloudResponse()
        }
        return StarMusicCloudSdk(transport, storage, serverUrl = { ORIGIN }).also { it.preload() }
    }

    private suspend fun HttpResponse.cloudResponse() = CloudHttpResponse(status.value, bodyAsText())

    private class SessionStorage : CloudStorage {
        private val values = mutableMapOf<String, String>()
        override fun getString(key: String) = values[key]
        override suspend fun putString(key: String, value: String) { values[key] = value }
        override suspend fun remove(key: String) { values.remove(key) }
    }

    private class TestObjects : ObjectCatalog, ObjectWriter, ObjectReader, ObjectStorage, ObjectLister {
        val bytes = ConcurrentHashMap<String, ByteArray>()

        override suspend fun put(
            objectKey: String, sizeBytes: Long, channel: ByteReadChannel, contentType: String?, onBytesRead: (Long) -> Unit,
        ) {
            val data = channel.readRemaining().readByteArray()
            check(data.size.toLong() == sizeBytes)
            bytes[objectKey] = data
            onBytesRead(sizeBytes)
        }

        override suspend fun open(objectKey: String, rangeHeader: String?): ObjectPayload? {
            val data = bytes[objectKey] ?: return null
            val range = rangeHeader?.let {
                val (start, end) = it.removePrefix("bytes=").split("-").map(String::toInt)
                start..end
            }
            val body = range?.let { data.sliceArray(it) } ?: data
            return ObjectPayload(
                status = if (range == null) 200 else 206,
                contentLength = body.size.toLong(),
                contentType = if (objectKey.endsWith(".cover")) "image/png" else "audio/flac",
                contentRange = range?.let { "bytes ${it.first}-${it.last}/${data.size}" },
                acceptRanges = "bytes", etag = null, channel = ByteReadChannel(body),
            )
        }

        override suspend fun stat(objectKey: String) = bytes[objectKey]?.size?.toLong()
        override suspend fun delete(objectKey: String) = bytes.remove(objectKey) != null
        override suspend fun delete(keys: List<String>) = keys.filterNot { delete(it) }.toSet()
        override suspend fun list(prefix: String) =
            bytes.filterKeys { it.startsWith(prefix) }.map { StoredObject(it.key, it.value.size.toLong()) }
    }

    private companion object {
        const val ORIGIN = "http://localhost"
        const val DAY = "2026-01-01"
    }
}
