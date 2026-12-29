package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.AccessToken
import com.zxhhyj.starmusic.auth.AdminAuthService
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.InMemoryAdminAccountRepository
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.RandomSource
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.AdminUserRow
import com.zxhhyj.starmusic.library.InMemoryAdminRepository
import com.zxhhyj.starmusic.library.InMemoryAuditRepository
import com.zxhhyj.starmusic.library.InMemoryPlanRepository
import com.zxhhyj.starmusic.library.InMemoryQuotaRepository
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val ADMIN_SECRET = "admin-token-secret-0123456789abcdef"
private const val ADMIN_EMAIL = "root@example.com"
private const val ADMIN_PASSWORD = "s3cure-admin-password"

class AdminRoutesTest {

    private val now = 1_800_000_000_000L
    private val clock = object : Clock { override fun nowMillis(): Long = now }

    private val hasher = object : PasswordHasher {
        override suspend fun hash(raw: String): String = "h:$raw"
        override suspend fun verify(raw: String, stored: String): Boolean = stored == "h:$raw"
    }

    private val accounts = InMemoryAdminAccountRepository()
    private val adminAuth = AdminAuthService(
        accounts = accounts,
        hasher = hasher,
        access = AccessToken(ADMIN_SECRET, 8 * 60 * 60 * 1000),
    )

    private val adminRepo = InMemoryAdminRepository().apply {
        putUser(row("u1", "a@example.com"))
        putUser(row("u2", "b@example.com"))
        setUsage("u1", listOf(com.zxhhyj.starmusic.library.UsageRow("2026-12-01", 1024, 0)))
    }
    private val audit = InMemoryAuditRepository()
    private val service = AdminService(adminRepo, audit, InMemoryPlanRepository(), InMemoryQuotaRepository())

    /** 用户端服务，用来验证"用户令牌进不了后台"。 */
    private val userAuth = AuthService(
        users = InMemoryUserRepository(),
        sessions = InMemorySessionRepository(),
        codes = InMemoryCodeRepository(),
        hasher = hasher,
        clock = clock,
        random = object : RandomSource { override fun bytes(size: Int) = ByteArray(size) { 1 } },
        config = AuthConfig(accessTokenSecret = ADMIN_SECRET),
    )

    private fun row(id: String, email: String) = AdminUserRow(
        id = id,
        email = email,
        status = "active",
        quotaBytes = 1024,
        usedBytes = 0,
        pendingBytes = 0,
        createdAt = now,
        plan = null,
        planStartedAt = null,
        planExpiresAt = null,
        planSource = null,
    )

    private fun bootstrap() = runBlocking { adminAuth.ensureBootstrap(ADMIN_EMAIL, ADMIN_PASSWORD, now) }

    private suspend fun adminToken(): String {
        bootstrap()
        return adminAuth.login(ADMIN_EMAIL, ADMIN_PASSWORD, now).accessToken
    }

    @Test
    fun securityChangesRequireOwnerAndCurrentRevision() = testApplication {
        val guard = SecurityGuard(GuardFixture(), { now })
        application.installSecurity(guard)
        application.adminModule(adminAuth, service, false, 1000L, { now })
        val owner = adminToken()
        accounts.insert(com.zxhhyj.starmusic.auth.AdminAccount("other", "other@example.test", "h:$ADMIN_PASSWORD", now))
        val admin = adminAuth.login("other@example.test", ADMIN_PASSWORD, now).accessToken
        val path = com.zxhhyj.starmusic.security.SECURITY_PATH
        suspend fun update(token: String, body: String) = client.put(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(401, client.get(path).status.value)
        assertEquals(403, update(admin, "{}").status.value)
        assertEquals(400, update(owner, """{"mailMinute":100}""").status.value)
        assertEquals(200, update(owner, """{"emergency":true}""").status.value)
        assertEquals(409, update(owner, "{}").status.value)
        assertTrue(guard.store.overview().policy.emergency)
    }

    private fun withApp(deviceLimitEnforced: Boolean = false, block: suspend ApplicationTestBuilder.() -> Unit) =
        testApplication {
            application.adminModule(adminAuth, service, deviceLimitEnforced, totalCapacityBytes = 100L * 1024 * 1024 * 1024, nowMillis = { now })
            block()
        }

    @Test
    fun loginReturnsTokenForBootstrappedAdmin() = withApp {
        bootstrap()
        val response = client.post("/api/admin/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$ADMIN_EMAIL","password":"$ADMIN_PASSWORD"}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("accessToken" in response.bodyAsText())
    }

    @Test
    fun wrongPasswordIsUnauthorized() = withApp {
        bootstrap()
        val response = client.post("/api/admin/login") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$ADMIN_EMAIL","password":"nope"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun bootstrapDoesNotOverwriteExistingAdmin() = runBlocking<Unit> {
        assertTrue(adminAuth.ensureBootstrap(ADMIN_EMAIL, ADMIN_PASSWORD, now))
        // 第二次（或换了密码）都不能建新账号，否则泄露环境变量就等于拿到后台。
        assertEquals(false, adminAuth.ensureBootstrap("other@example.com", "another-password-123", now))
        assertEquals(1, accounts.count())
    }

    @Test
    fun bootstrapRejectsShortPassword() = runBlocking<Unit> {
        assertEquals(false, adminAuth.ensureBootstrap(ADMIN_EMAIL, "short", now))
        assertEquals(0, accounts.count())
    }

    @Test
    fun userTokenCannotAccessAdminApi() = withApp {
        val userToken = runBlocking { userAuth.accessTokens.issue("u1", now).first }
        val response = client.get("/api/admin/users") {
            header(HttpHeaders.Authorization, "Bearer $userToken")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun missingTokenIsUnauthorized() = withApp {
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/admin/users").status)
    }

    @Test
    fun listsUsersWithNormalisedPlan() = withApp {
        val token = "Bearer ${adminToken()}"
        val response = client.get("/api/admin/users") {
            header(HttpHeaders.Authorization, token)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue("a@example.com" in body, body)
        assertTrue("\"plan\":\"free\"" in body, body)
        assertTrue("\"total\":2" in body, body)
    }

    @Test
    fun grantsPlanAndWritesAudit() = withApp {
        val token = "Bearer ${adminToken()}"
        val response = client.post("/api/admin/users/u1/subscription") {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody("""{"plan":"lite","days":30}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("\"plan\":\"lite\"" in response.bodyAsText(), response.bodyAsText())

        assertEquals(1, audit.all().size)
        assertEquals(AdminService.ACTION_GRANT, audit.all().first().action)
        assertEquals("u1", audit.all().first().target)
    }

    @Test
    fun revokesPlan() = withApp {
        val token = "Bearer ${adminToken()}"
        client.post("/api/admin/users/u1/subscription") {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody("""{"plan":"lite","days":30}""")
        }
        val response = client.delete("/api/admin/users/u1/subscription") {
            header(HttpHeaders.Authorization, token)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("\"plan\":\"free\"" in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun setsQuota() = withApp {
        val token = "Bearer ${adminToken()}"
        val response = client.post("/api/admin/users/u1/quota") {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody("""{"quotaBytes":2048}""")
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("\"quotaBytes\":2048" in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun unknownUserIsNotFound() = withApp {
        val token = "Bearer ${adminToken()}"
        assertEquals(
            HttpStatusCode.NotFound,
            client.get("/api/admin/users/nobody") { header(HttpHeaders.Authorization, token) }.status,
        )
    }

    @Test
    fun unknownPlanIsBadRequest() = withApp {
        val token = "Bearer ${adminToken()}"
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/api/admin/users/u1/subscription") {
                header(HttpHeaders.Authorization, token)
                contentType(ContentType.Application.Json)
                setBody("""{"plan":"platinum","days":30}""")
            }.status,
        )
    }

    @Test
    fun plansReportWhetherDeviceLimitIsEnforced() = withApp(deviceLimitEnforced = false) {
        val token = "Bearer ${adminToken()}"
        val response = client.get("/api/admin/plans") { header(HttpHeaders.Authorization, token) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("\"deviceLimitEnforced\":false" in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun usageReturnsTotals() = withApp {
        val token = "Bearer ${adminToken()}"
        val response = client.get("/api/admin/users/u1/usage") { header(HttpHeaders.Authorization, token) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("\"totalBytesOut\":1024" in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun auditEndpointListsEntries() = withApp {
        val token = "Bearer ${adminToken()}"
        client.post("/api/admin/users/u2/quota") {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody("""{"quotaBytes":4096}""")
        }
        val response = client.get("/api/admin/audit") { header(HttpHeaders.Authorization, token) }
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue("quota.set" in response.bodyAsText(), response.bodyAsText())
    }

    @Test
    fun updatesPlanAndKeepsCode() = withApp {
        val token = "Bearer ${adminToken()}"
        val response = client.put("/api/admin/plans/lite") {
            header(HttpHeaders.Authorization, token)
            contentType(ContentType.Application.Json)
            setBody(
                """{"name":"轻享版 Pro","priceCents":600,"quotaBytes":214748364800,
                    "trafficBytes":42949672960,"maxDevices":4,"allowStream":true,
                    "maxBitrate":256000,"allowDownload":true}""",
            )
        }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.bodyAsText()
        assertTrue("\"code\":\"lite\"" in body, body)
        assertTrue("\"maxBitrate\":256000" in body, body)
        assertTrue("\"maxDevices\":4" in body, body)
    }

    @Test
    fun updatingUnknownPlanIsBadRequest() = withApp {
        val token = "Bearer ${adminToken()}"
        assertEquals(
            HttpStatusCode.BadRequest,
            client.put("/api/admin/plans/platinum") {
                header(HttpHeaders.Authorization, token)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"x","priceCents":0,"quotaBytes":1,"trafficBytes":1,
                        "maxDevices":1,"allowStream":true,"maxBitrate":0,"allowDownload":true}""",
                )
            }.status,
        )
    }

    @Test
    fun updatingPlanRequiresAdminToken() = withApp {
        val userToken = runBlocking { userAuth.accessTokens.issue("u1", now).first }
        assertEquals(
            HttpStatusCode.Unauthorized,
            client.put("/api/admin/plans/lite") {
                header(HttpHeaders.Authorization, "Bearer $userToken")
                contentType(ContentType.Application.Json)
                setBody(
                    """{"name":"x","priceCents":0,"quotaBytes":1,"trafficBytes":1,
                        "maxDevices":1,"allowStream":true,"maxBitrate":0,"allowDownload":true}""",
                )
            }.status,
        )
    }
}
