@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.TrackDto
import com.zxhhyj.starmusic.cloud.CloudHttpException
import com.zxhhyj.starmusic.cloud.CloudHttpResponse
import com.zxhhyj.starmusic.cloud.CloudStorage
import com.zxhhyj.starmusic.cloud.CloudTransport
import com.zxhhyj.starmusic.cloud.StarMusicCloudSdk
import com.zxhhyj.starmusic.library.AudioProbe
import com.zxhhyj.starmusic.library.MediaNodeLoad
import com.zxhhyj.starmusic.maintenance.MaintenanceRepository
import com.zxhhyj.starmusic.maintenance.MaintenanceService
import com.zxhhyj.starmusic.maintenance.ReconcileService
import com.zxhhyj.starmusic.native.CloudTestServer.Companion.DAY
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
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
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
import org.junit.Assume.assumeTrue

/** 真实 SDK → Ktor 测试引擎 → 生产仓储 → PostgreSQL。邮件和 COS 仅在内存中保存。 */
class PostgresSdkIntegrationTest {
    private val tag = UUID.randomUUID().toString()
    private val emailA = "sdk-a-$tag@example.test"
    private val emailB = "sdk-b-$tag@example.test"
    private val password = "Test!9-$tag"
    private val server = CloudTestServer(ORIGIN)
    private val objects = server.objects
    private val node = server.node

    @Test
    fun `two SDK clients synchronize media and isolate accounts`() = withServer { db, nodes ->
        val first = sdk(client)
        first.register(emailA)
        val owner = assertNotNull(first.user).id
        assertNull(first.subscription().subscription)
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
        assertEquals(node.id, server.tickets.decode(play.substringAfter("ticket="), epochMillis())?.nodeId)
        val range = client.get(play) {
            header(HttpHeaders.Origin, ORIGIN)
            header(HttpHeaders.Range, "bytes=64-127")
        }
        assertEquals(ORIGIN, range.headers[HttpHeaders.AccessControlAllowOrigin])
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
            // 非法来源必须在消费上传票据前被拒绝，同一票据仍能从受信任页面使用。
            suspend fun send(origin: String) = client.post(url) {
                header(HttpHeaders.Origin, origin)
                header(HttpHeaders.Authorization, authorization)
                contentType(ContentType.parse("audio/flac"))
                setBody(audio)
            }
            assertEquals(HttpStatusCode.Forbidden, send("https://other.example.test").status)
            send(ORIGIN).cloudResponse()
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
                application { server.install(this, db, nodes) }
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
        assertTrue(completeRegistration(assertNotNull(server.codes.remove(email)), password), lastError.toString())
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

    private companion object {
        const val ORIGIN = "http://localhost"
    }
}
