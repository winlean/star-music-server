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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue

/** 真实 SDK → Ktor 测试引擎 → 生产仓储 → PostgreSQL。邮件和 COS 仅在内存中保存。 */
class PostgresSdkIntegrationTest {
    private val tag = UUID.randomUUID().toString()
    private val emailA = "sdk-a-$tag@example.test"
    private val emailB = "sdk-b-$tag@example.test"
    private val password = "Test!9-$tag"
    private var clockOffset = 0L
    private val server = CloudTestServer(ORIGIN) { epochMillis() + clockOffset }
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
        val audio = audio()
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

    private fun audio() = checkNotNull(javaClass.getResourceAsStream("/silence.flac")).use { it.readBytes() }

    @Test
    fun `expired access token refreshes once and a new stream ticket resumes at the same offset`() =
        withServer { _, nodes ->
            val calls = mutableListOf<Pair<String, Int>>()
            val storage = SessionStorage()
            val account = sdk(client, storage) { path, status -> calls += path to status }
            account.register(emailA)
            val owner = assertNotNull(account.user).id
            val bytes = audio()
            val track = upload(account, nodes, bytes)
            val first = account.play(track.id)
            assertContentEquals(bytes.copyOfRange(0, 64), client.get(first.url) {
                header(HttpHeaders.Range, "bytes=0-63")
            }.bodyAsBytes())
            // Advance only this fixture's token and ticket clock, never the host clock.
            clockOffset = assertNotNull(first.expiresAtEpochMs) - epochMillis() + 1_000L
            assertEquals(HttpStatusCode.Forbidden, client.get(first.url).status)
            calls.clear()
            assertEquals(track.id, account.tracks().tracks.single().id)
            assertEquals(listOf(
                StarMusicApiPaths.TRACKS to 401,
                StarMusicApiPaths.AUTH_REFRESH to 200,
                StarMusicApiPaths.TRACKS to 200,
            ), calls)
            nodes.heartbeat(node, MediaNodeLoad())
            val resumed = account.play(track.id)
            assertNotEquals(first.url, resumed.url)
            val range = client.get(resumed.url) { header(HttpHeaders.Range, "bytes=64-") }
            assertEquals(HttpStatusCode.PartialContent, range.status)
            assertContentEquals(bytes.copyOfRange(64, bytes.size), range.bodyAsBytes())
            assertEquals(bytes.size.toLong(), account.usage(DAY, DAY).days.single().bytesOut)
            val restored = sdk(client, storage)
            assertTrue(restored.restoreSession())
            assertEquals(owner, restored.user?.id)
        }

    @Test
    fun `an upload finishing after an account switch cannot enter the new session`() = withServer { _, nodes ->
        val account = sdk(client)
        account.register(emailA)
        val owner = assertNotNull(account.user).id
        val generation = account.generation
        val bytes = audio()
        nodes.heartbeat(node, MediaNodeLoad())
        assertFailsWith<CancellationException> {
            account.upload(bytes.size.toLong()) { url, authorization ->
                // The media node has committed A's file but the client has not processed the response yet.
                val result = client.post(url) {
                    header(HttpHeaders.Authorization, authorization)
                    contentType(ContentType.parse("audio/flac"))
                    setBody(bytes)
                }.cloudResponse()
                assertEquals(201, result.status)
                account.logout()
                account.register(emailB)
                result
            }
        }
        assertNotEquals(owner, assertNotNull(account.user).id)
        val stale = account.uploadRequest(ORIGIN, generation, bytes.size.toLong()) { _, _ ->
            error("A stale upload must not send any bytes")
        }
        assertEquals(401, stale.status)
        assertTrue(account.tracks().tracks.isEmpty())
        assertEquals(0L, account.quota().usedBytes)
        assertEquals(0L, account.quota().pendingBytes)
        account.logout()
        assertTrue(account.login(emailA, password))
        assertEquals(1, account.tracks().tracks.size)
        assertEquals(bytes.size.toLong(), account.quota().usedBytes)
    }

    @Test
    fun `replaying one upload grant cannot duplicate the track or charge twice`() = withServer { _, nodes ->
        val account = sdk(client)
        account.register(emailA)
        val bytes = audio()
        nodes.heartbeat(node, MediaNodeLoad())
        val track = account.upload(bytes.size.toLong()) { url, authorization ->
            suspend fun submit() = client.post(url) {
                header(HttpHeaders.Authorization, authorization)
                contentType(ContentType.parse("audio/flac"))
                setBody(bytes)
            }
            val accepted = submit().cloudResponse()
            assertEquals(201, accepted.status)
            assertEquals(HttpStatusCode.Unauthorized, submit().status)
            accepted
        }
        assertEquals(track.id, account.tracks().tracks.single().id)
        assertEquals(0L, account.quota().pendingBytes)
        assertEquals(bytes.size.toLong(), account.quota().usedBytes)
        assertEquals(bytes.size.toLong(), account.usage(DAY, DAY).days.single().bytesIn)
    }

    @Test
    fun `restart Ktor and reopen PostgreSQL before restoring the session and reading media`() {
        val storage = SessionStorage()
        val bytes = audio()
        lateinit var trackId: String
        lateinit var owner: String
        withServer(afterRestart = { _, nodes ->
            nodes.heartbeat(node, MediaNodeLoad())
            val restored = sdk(client, storage)
            assertTrue(restored.restoreSession(), restored.lastError.toString())
            assertEquals(owner, restored.user?.id)
            assertEquals(trackId, restored.tracks().tracks.single().id)
            assertEquals(bytes.size.toLong(), restored.quota().usedBytes)
            assertEquals(0L, restored.quota().pendingBytes)
            assertContentEquals(bytes, client.get(restored.download(trackId).url).bodyAsBytes())
        }) { _, nodes ->
            val account = sdk(client, storage)
            account.register(emailA)
            owner = assertNotNull(account.user).id
            trackId = upload(account, nodes, bytes).id
        }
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

    private fun withServer(
        afterRestart: (suspend ApplicationTestBuilder.(ServerDatabase, PgMediaNodeRegistry) -> Unit)? = null,
        block: suspend ApplicationTestBuilder.(ServerDatabase, PgMediaNodeRegistry) -> Unit,
    ) {
        val url = System.getenv("STAR_TEST_DATABASE_URL")
        assumeTrue("STAR_TEST_DATABASE_URL required", !url.isNullOrBlank())
        // Each phase gets a fresh Ktor engine, connection pool and repositories. Keep only the
        // persisted PostgreSQL data, external object store and server identity across the restart.
        val phases = listOfNotNull(block, afterRestart)
        phases.forEachIndexed { index, phase ->
            testApplication {
                val db = openDatabase(
                    requireNotNull(url),
                    System.getenv("STAR_TEST_DATABASE_USER") ?: "starmusic",
                    System.getenv("STAR_TEST_DATABASE_PASSWORD").orEmpty(),
                    "migrate",
                )
                var completed = false
                try {
                    val nodes = PgMediaNodeRegistry(db.postgres, ORIGIN)
                    application { server.install(this, db, nodes) }
                    phase(db, nodes)
                    completed = true
                } finally {
                    withContext(NonCancellable) {
                        try {
                            if (!completed || index == phases.lastIndex) cleanup(db)
                        } finally {
                            db.storm.close()
                        }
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

    private suspend fun sdk(
        client: HttpClient, storage: SessionStorage = SessionStorage(),
        onResponse: (String, Int) -> Unit = { _, _ -> },
    ): StarMusicCloudSdk {
        val transport = object : CloudTransport {
            override suspend fun request(
                method: String, url: String, headers: Map<String, String>, body: String?,
            ) = client.request(url) {
                this.method = HttpMethod.parse(method)
                headers.forEach { (key, value) -> header(key, value) }
                if (body != null) setBody(body)
            }.cloudResponse().also { onResponse(url.removePrefix(ORIGIN), it.status) }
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
