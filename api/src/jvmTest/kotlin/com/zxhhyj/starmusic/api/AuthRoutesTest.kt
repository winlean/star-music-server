package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.CodePurpose
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.RandomSource
import com.zxhhyj.starmusic.auth.Sha256
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private class TestClock(var now: Long = 1_700_000_000_000) : Clock {
    override fun nowMillis(): Long = now
    fun advance(ms: Long) { now += ms }
}

private class TestRandom : RandomSource {
    private var counter = 0
    override fun bytes(size: Int): ByteArray = ByteArray(size) { (counter++).toByte() }
}

private class TestHasher : PasswordHasher {
    private fun digest(raw: String) = "h:" + Sha256.hex(raw.encodeToByteArray())
    override suspend fun hash(raw: String): String = digest(raw)
    override suspend fun verify(raw: String, stored: String): Boolean = stored == digest(raw)
}

private class Harness {
    val clock = TestClock()
    val users = InMemoryUserRepository()
    val sessions = InMemorySessionRepository()
    val codes = InMemoryCodeRepository()
    var lastCode: String? = null
    var lastEmail: String? = null

    val service = AuthService(
        users = users,
        sessions = sessions,
        codes = codes,
        hasher = TestHasher(),
        clock = clock,
        random = TestRandom(),
    )
}

private fun ApplicationTestBuilder.jsonClient() = createClient {
    install(ContentNegotiation) { json() }
}

/** 走一遍「发码 → 注册」，返回注册结果。 */
private suspend fun ApplicationTestBuilder.register(
    h: Harness,
    email: String = "a@b.com",
    password: String = "correct horse battery",
): AuthResponse {
    val client = jsonClient()
    assertEquals(HttpStatusCode.NoContent, client.post("/api/v1/auth/code") {
        contentType(ContentType.Application.Json)
        setBody(CodeRequest(email = email))
    }.status)

    val response = client.post("/api/v1/auth/register") {
        contentType(ContentType.Application.Json)
        setBody(RegisterRequest(email, h.lastCode!!, password, "dev-1"))
    }
    assertEquals(HttpStatusCode.OK, response.status)
    return response.body()
}

class AuthRoutesTest {

    @Test
    fun healthIsOk() = testApplication {
        val h = Harness()
        application { authModule(h.service, runtime = "test") }
        val response = jsonClient().get("/api/health")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("test", response.body<HealthResponse>().runtime)
    }

    @Test
    fun pausedMailDoesNotIssueOrSendCode() = testApplication {
        val h = Harness()
        val store = GuardFixture().also { it.policy = it.policy.copy(mail = false) }
        val guard = SecurityGuard(store, { h.clock.now })
        guard.sync()
        application {
            installSecurity(guard)
            authModule(h.service) { _, _, code -> h.lastCode = code }
        }
        val response = jsonClient().post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@example.com"))
        }
        assertEquals(503, response.status.value)
        assertEquals("60", response.headers["Retry-After"])
        assertEquals(null, h.lastCode)
        assertEquals(0, store.mail)
    }

    @Test
    fun unavailableSenderDoesNotIssueCode() = testApplication {
        val h = Harness()
        application { authModule(h.service) }
        val http = jsonClient()
        repeat(2) {
            val result = http.post("/api/v1/auth/code") {
                contentType(ContentType.Application.Json)
                setBody(CodeRequest(email = "a@example.com"))
            }
            assertEquals(503, result.status.value)
            assertEquals("60", result.headers["Retry-After"])
        }
    }

    @Test
    fun codeEndpointSendsMail() = testApplication {
        val h = Harness()
        application { authModule(h.service) { email, purpose, code -> h.lastCode = code; h.lastEmail = email } }
        val response = jsonClient().post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "  A@B.Com "))
        }
        assertEquals(HttpStatusCode.NoContent, response.status)
        assertEquals("a@b.com", h.lastEmail)
        assertEquals(6, h.lastCode?.length)
    }

    @Test
    fun registerReturnsTokens() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        val result = register(h)
        assertTrue(result.userId.isNotEmpty())
        assertNotEquals(result.accessToken, result.refreshToken)
    }

    @Test
    fun wrongCodeIs400() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        val client = jsonClient()
        client.post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@b.com"))
        }
        val response = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(RegisterRequest("a@b.com", "000000", "correct horse battery", "dev-1"))
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun weakPasswordIs422() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        val client = jsonClient()
        client.post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@b.com"))
        }
        val response = client.post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(RegisterRequest("a@b.com", h.lastCode!!, "abc", "dev-1"))
        }
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
    }

    @Test
    fun duplicateEmailIs409() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        register(h)
        h.clock.advance(61_000)
        jsonClient().post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@b.com"))
        }
        val response = jsonClient().post("/api/v1/auth/register") {
            contentType(ContentType.Application.Json)
            setBody(RegisterRequest("a@b.com", h.lastCode!!, "another good password", "dev-2"))
        }
        assertEquals(HttpStatusCode.Conflict, response.status)
    }

    @Test
    fun unknownPurposeIs400() = testApplication {
        val h = Harness()
        application { authModule(h.service) }
        val response = jsonClient().post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@b.com", purpose = "whatever"))
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun loginOk() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        register(h)
        val response = jsonClient().post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("a@b.com", "correct horse battery", "dev-2"))
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.body<AuthResponse>().refreshToken.isNotEmpty())
    }

    @Test
    fun loginWrongPasswordIs401() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        register(h)
        val response = jsonClient().post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("a@b.com", "wrong password here", "dev-2"))
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun refreshRotatesAndOldTokenDies() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        val first = register(h)

        val second = jsonClient().post("/api/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            setBody(RefreshRequest(first.refreshToken))
        }
        assertEquals(HttpStatusCode.OK, second.status)
        assertNotEquals(first.refreshToken, second.body<AuthResponse>().refreshToken)

        val reuse = jsonClient().post("/api/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            setBody(RefreshRequest(first.refreshToken))
        }
        assertEquals(HttpStatusCode.Unauthorized, reuse.status)
    }

    @Test
    fun logoutInvalidatesRefresh() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        val result = register(h)

        val logout = jsonClient().post("/api/v1/auth/logout") {
            contentType(ContentType.Application.Json)
            setBody(LogoutRequest(result.refreshToken))
        }
        assertEquals(HttpStatusCode.NoContent, logout.status)

        val refresh = jsonClient().post("/api/v1/auth/refresh") {
            contentType(ContentType.Application.Json)
            setBody(RefreshRequest(result.refreshToken))
        }
        assertEquals(HttpStatusCode.Unauthorized, refresh.status)
    }

    @Test
    fun codeResendIs429() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        val client = jsonClient()
        client.post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@b.com"))
        }
        val second = client.post("/api/v1/auth/code") {
            contentType(ContentType.Application.Json)
            setBody(CodeRequest(email = "a@b.com"))
        }
        assertEquals(HttpStatusCode.TooManyRequests, second.status)
    }

    @Test
    fun loginLockoutIs429() = testApplication {
        val h = Harness()
        application { authModule(h.service) { _, _, code -> h.lastCode = code } }
        register(h)
        val client = jsonClient()
        repeat(5) {
            client.post("/api/v1/auth/login") {
                contentType(ContentType.Application.Json)
                setBody(LoginRequest("a@b.com", "wrong password here", "dev-2"))
            }
        }
        val locked = client.post("/api/v1/auth/login") {
            contentType(ContentType.Application.Json)
            setBody(LoginRequest("a@b.com", "correct horse battery", "dev-2"))
        }
        assertEquals(HttpStatusCode.TooManyRequests, locked.status)
    }
}
