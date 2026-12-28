package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.music.SubscriptionResponse
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.CodeRepository
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.RandomSource
import com.zxhhyj.starmusic.auth.SessionRepository
import com.zxhhyj.starmusic.auth.UserRepository
import com.zxhhyj.starmusic.library.InMemoryPlanRepository
import com.zxhhyj.starmusic.library.InMemoryQuotaRepository
import com.zxhhyj.starmusic.library.InMemoryTrackRepository
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.Quota
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.UsageRow
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class LibraryRoutesTest {

    private val now = 1_700_000_000_000L
    private val clock = object : Clock {
        override fun nowMillis(): Long = now
    }

    private val tracks = InMemoryTrackRepository(
        listOf(
            Track("t1", "u1", "u/u1/t1.mp3", "First", "A", "Al", 1000, 10, "audio/mpeg", now - 1),
            Track("t2", "u1", "u/u1/t2.mp3", "Second", "B", null, 2000, 20, "audio/mpeg", now - 2),
            Track("t3", "u2", "u/u2/t3.mp3", "Other", null, null, 3000, 30, "audio/mpeg", now - 3),
        ),
    )

    private val quotas = InMemoryQuotaRepository().apply {
        setQuota("u1", Quota(quotaBytes = 1000, usedBytes = 400, pendingBytes = 100))
        setUsage("u1", listOf(UsageRow("2026-12-01", 100, 10), UsageRow("2026-12-02", 200, 20)))
    }

    private val plans = InMemoryPlanRepository()
    private val service = LibraryService(tracks, quotas, plans)

    private val auth = AuthService(
        users = seededUsers(now, "u1", "u2"),
        sessions = InMemorySessionRepository(),
        codes = InMemoryCodeRepository(),
        hasher = object : PasswordHasher {
            override suspend fun hash(raw: String): String = raw
            override suspend fun verify(raw: String, stored: String): Boolean = raw == stored
        },
        clock = clock,
        random = object : RandomSource {
            override fun bytes(size: Int): ByteArray = ByteArray(size) { it.toByte() }
        },
        config = AuthConfig(accessTokenSecret = "0123456789abcdef0123456789abcdef"),
    )

    private fun token(userId: String): String =
        runCatching { runBlocking { auth.authenticate("x") } }
            .let { auth.accessTokens.issue(userId, now).first }

    private fun withApi(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        installApi(api = LibraryTestApi(service, auth, now))
        block()
    }

    @Test
    fun tracksRequiresBearerToken() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val response = client.get("/api/v1/tracks")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun tracksArePaginatedAndScopedToTheCaller() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val response = client.get("/api/v1/tracks?limit=1") {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue("\"t1\"" in body, body)
        assertTrue("\"nextCursor\"" in body, body)
        assertTrue("\"t3\"" !in body, "must not leak another user's track: $body")
    }

    @Test
    fun deleteThenGetReturnsNotFound() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val authHeader = "Bearer ${token("u1")}"
        val deleted = client.delete("/api/v1/tracks/t2") { header(HttpHeaders.Authorization, authHeader) }
        assertEquals(HttpStatusCode.NoContent, deleted.status)
        val fetched = client.get("/api/v1/tracks/t2") { header(HttpHeaders.Authorization, authHeader) }
        assertEquals(HttpStatusCode.NotFound, fetched.status)
    }

    @Test
    fun quotaReportsRemaining() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val body = client.get("/api/v1/me/quota") {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
        }.bodyAsText()
        assertTrue("\"remainingBytes\":500" in body, body)
    }

    @Test
    fun usageRangeIsValidatedAndFiltered() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val authHeader = "Bearer ${token("u1")}"
        val ok = client.get("/api/v1/me/usage?from=2026-12-02&to=2026-12-02") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.OK, ok.status)
        assertTrue("\"2026-12-02\"" in ok.bodyAsText() && "2026-12-01" !in ok.bodyAsText())

        val bad = client.get("/api/v1/me/usage?from=2026-13-99&to=2026-12-01") {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals(HttpStatusCode.BadRequest, bad.status)
    }

    @Test
    fun plansArePublic() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val body = client.get("/api/v1/plans").bodyAsText()
        assertTrue("\"free\"" in body && "\"lite\"" in body, body)
    }

    @Test
    fun trackListCarriesIssuedCoverUrl() = testApplication {
        installApi(
            LibraryTestApi(service, auth, now, coverUrls = { userId, trackId ->
                if (userId == "u1" && trackId == "t1") "https://star.test/api/v1/stream?ticket=cover" else null
            }),
        )
        val response = client.get("/api/v1/tracks") {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
        }
        val body = response.bodyAsText()
        assertTrue("\"coverUrl\":\"https://star.test/api/v1/stream?ticket=cover\"" in body, body)
    }

    @Test
    fun subscriptionIsNullWithoutOne() = testApplication {
        installApi(LibraryTestApi(service, auth, now))
        val body = client.get("/api/v1/subscription") {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
        }.bodyAsText()
        assertNull(Json.decodeFromString<SubscriptionResponse>(body).subscription)
    }
}

/** 把 library 路由装到测试应用上；日期固定，避免跨天抖动。 */
private class LibraryTestApi(
    private val service: com.zxhhyj.starmusic.library.LibraryService,
    private val auth: AuthService,
    private val nowMillis: Long,
    private val coverUrls: (suspend (String, String) -> String?)? = null,
) {
    fun install(app: io.ktor.server.application.Application) {
        app.libraryModule(service, auth, nowMillis = { nowMillis }, today = { "2026-12-02" }, coverUrls = coverUrls)
    }
}

private fun io.ktor.server.testing.ApplicationTestBuilder.installApi(api: LibraryTestApi) {
    api.install(application)
}
