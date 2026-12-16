package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.LyricsDto
import com.zxhhyj.music.protocol.music.PlayHistoryResponse
import com.zxhhyj.music.protocol.music.PlaylistDto
import com.zxhhyj.music.protocol.music.PlaylistsResponse
import com.zxhhyj.music.protocol.music.SearchResponse
import com.zxhhyj.music.protocol.music.TrackDto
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
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.Track
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibraryExtrasRoutesTest {

    private val now = 1_800_000_000_000L
    private var counter = 0

    private val tracks = InMemoryTrackRepository(
        listOf(
            Track("t1", "u1", "u/u1/t1", "晴天", "周杰伦", "叶惠美", 200_000, 10, "audio/mpeg", now),
            Track("t2", "u1", "u/u1/t2", "夜曲", "周杰伦", null, 210_000, 10, "audio/mpeg", now - 1),
            Track("t9", "u2", "u/u2/t9", "晴天", "别人", null, 100_000, 10, "audio/mpeg", now),
        ),
    )
    private val service = LibraryService(
        tracks = tracks,
        quotas = InMemoryQuotaRepository(),
        plans = InMemoryPlanRepository(),
    )

    private val auth = AuthService(
        users = seededUsers(now, "u1", "u2"),
        sessions = InMemorySessionRepository(),
        codes = InMemoryCodeRepository(),
        hasher = object : PasswordHasher {
            override suspend fun hash(raw: String): String = raw
            override suspend fun verify(raw: String, stored: String): Boolean = raw == stored
        },
        clock = object : Clock { override fun nowMillis(): Long = now },
        random = object : RandomSource { override fun bytes(size: Int) = ByteArray(size) { 1 } },
        config = AuthConfig(accessTokenSecret = "0123456789abcdef0123456789abcdef"),
    )

    private val json = Json { ignoreUnknownKeys = true }

    private fun token(userId: String = "u1"): String = runBlocking {
        "Bearer " + auth.accessTokens.issue(userId, now).first
    }

    private fun withApp(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application.libraryExtrasModule(
            service = service,
            auth = auth,
            nowMillis = { now },
            newId = { "id${counter++}" },
        )
        block()
    }

    @Test
    fun searchFindsOwnTracksOnly() = withApp {
        val body = client.get(StarMusicApiPaths.search("周杰伦")) {
            header(HttpHeaders.Authorization, token())
        }.bodyAsText()
        val tracks = json.decodeFromString<SearchResponse>(body).tracks
        assertEquals(listOf("t1", "t2"), tracks.map { it.id })

        val other = json.decodeFromString<SearchResponse>(
            client.get(StarMusicApiPaths.search("晴天")) { header(HttpHeaders.Authorization, token("u2")) }.bodyAsText(),
        )
        assertEquals(listOf("t9"), other.tracks.map { it.id })
    }

    @Test
    fun searchRequiresAuthAndHandlesEmptyQuery() = withApp {
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.get(StarMusicApiPaths.search("x")).status,
        )
        val empty = json.decodeFromString<SearchResponse>(
            client.get(StarMusicApiPaths.search("")) { header(HttpHeaders.Authorization, token()) }.bodyAsText(),
        )
        assertTrue(empty.tracks.isEmpty())
    }

    @Test
    fun lyricsRoundTripWithFormatDetection() = withApp {
        val updated = client.put(StarMusicApiPaths.lyrics("t1")) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.Application.Json)
            setBody("""{"text":"[00:01.00]第一句"}""")
        }
        assertEquals(HttpStatusCode.NoContent, updated.status)

        val lyrics = json.decodeFromString<LyricsDto>(
            client.get(StarMusicApiPaths.lyrics("t1")) { header(HttpHeaders.Authorization, token()) }.bodyAsText(),
        )
        assertEquals("lrc", lyrics.format)
        assertTrue(lyrics.text!!.contains("第一句"))

        assertEquals(
            HttpStatusCode.NotFound,
            client.get(StarMusicApiPaths.lyrics("t9")) { header(HttpHeaders.Authorization, token()) }.status,
        )
    }

    @Test
    fun playlistLifecycle() = withApp {
        val created = client.post(StarMusicApiPaths.PLAYLISTS) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.Application.Json)
            setBody("""{"name":"通勤","trackIds":["t1"]}""")
        }
        assertEquals(HttpStatusCode.Created, created.status)
        val playlist = json.decodeFromString<PlaylistDto>(created.bodyAsText())
        assertEquals("通勤", playlist.name)
        assertEquals(listOf("t1"), playlist.tracks.orEmpty().map { it.id })

        val added = client.post(StarMusicApiPaths.playlistTracks(playlist.id)) {
            header(HttpHeaders.Authorization, token())
            contentType(ContentType.Application.Json)
            setBody("""{"trackIds":["t2","t9"]}""")
        }
        assertEquals(HttpStatusCode.OK, added.status)
        assertTrue("\"added\":1" in added.bodyAsText(), added.bodyAsText())

        val detail = json.decodeFromString<PlaylistDto>(
            client.get(StarMusicApiPaths.playlist(playlist.id)) { header(HttpHeaders.Authorization, token()) }.bodyAsText(),
        )
        assertEquals(listOf("t1", "t2"), detail.tracks.orEmpty().map { it.id })

        assertEquals(
            HttpStatusCode.NoContent,
            client.patch(StarMusicApiPaths.playlist(playlist.id)) {
                header(HttpHeaders.Authorization, token())
                contentType(ContentType.Application.Json)
                setBody("""{"name":"新名字"}""")
            }.status,
        )
        assertEquals(
            HttpStatusCode.NoContent,
            client.delete(StarMusicApiPaths.playlistTrack(playlist.id, "t1")) {
                header(HttpHeaders.Authorization, token())
            }.status,
        )
        val listed = json.decodeFromString<PlaylistsResponse>(
            client.get(StarMusicApiPaths.PLAYLISTS) { header(HttpHeaders.Authorization, token()) }.bodyAsText(),
        )
        assertEquals("新名字", listed.playlists.single().name)
        assertEquals(1, listed.playlists.single().trackCount)

        assertEquals(
            HttpStatusCode.NoContent,
            client.delete(StarMusicApiPaths.playlist(playlist.id)) {
                header(HttpHeaders.Authorization, token())
            }.status,
        )
        assertEquals(
            HttpStatusCode.NotFound,
            client.get(StarMusicApiPaths.playlist(playlist.id)) { header(HttpHeaders.Authorization, token()) }.status,
        )
    }

    @Test
    fun playlistsAreHiddenFromOtherUsers() = withApp {
        val playlistId = json.decodeFromString<PlaylistDto>(
            client.post(StarMusicApiPaths.PLAYLISTS) {
                header(HttpHeaders.Authorization, token())
                contentType(ContentType.Application.Json)
                setBody("""{"name":"私密"}""")
            }.bodyAsText(),
        ).id
        assertEquals(
            HttpStatusCode.NotFound,
            client.get(StarMusicApiPaths.playlist(playlistId)) { header(HttpHeaders.Authorization, token("u2")) }.status,
        )
    }

    @Test
    fun playReportIsRecordedAndListed() = withApp {
        assertEquals(
            HttpStatusCode.NoContent,
            client.post(StarMusicApiPaths.PLAYS) {
                header(HttpHeaders.Authorization, token())
                contentType(ContentType.Application.Json)
                setBody("""{"trackId":"t1","positionMs":1234,"completed":false}""")
            }.status,
        )
        val history = json.decodeFromString<PlayHistoryResponse>(
            client.get(StarMusicApiPaths.PLAYS) { header(HttpHeaders.Authorization, token()) }.bodyAsText(),
        )
        assertEquals("t1", history.plays.single().trackId)
        assertEquals(1234, history.plays.single().positionMs)

        assertEquals(
            HttpStatusCode.NotFound,
            client.post(StarMusicApiPaths.PLAYS) {
                header(HttpHeaders.Authorization, token())
                contentType(ContentType.Application.Json)
                setBody("""{"trackId":"t9"}""")
            }.status,
        )
    }

    @Test
    fun rejectsBlankPlaylistName() = withApp {
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post(StarMusicApiPaths.PLAYLISTS) {
                header(HttpHeaders.Authorization, token())
                contentType(ContentType.Application.Json)
                setBody("""{"name":"   "}""")
            }.status,
        )
    }

    /** 曲目 DTO 的封面字段由 coverUrls 注入，这里只验证搜索返回的是标准 TrackDto。 */
    @Test
    fun searchReturnsTrackDtoShape() = withApp {
        val body = client.get(StarMusicApiPaths.search("晴天")) {
            header(HttpHeaders.Authorization, token())
        }.bodyAsText()
        val dto = json.decodeFromString<SearchResponse>(body).tracks.single()
        assertEquals("audio/mpeg", dto.mime)
        assertTrue(dto.sizeBytes > 0)
    }

    private fun TrackDto.sizeOrZero(): Long = sizeBytes

    @Test
    fun decodesUploadFilenameForTitleFallback() {
        assertEquals("晴天", decodeFileName("%E6%99%B4%E5%A4%A9.mp3"))
        assertEquals("Yours and Mine", decodeFileName("Yours%20and%20Mine.mp3"))
        assertEquals("song", decodeFileName("/tmp/dir/song.flac"))
        assertEquals("song", decodeFileName("C:\\music\\song.mp3"))
        assertNull(decodeFileName("%zz.mp3"))
        assertNull(decodeFileName(".mp3"))
    }
}
