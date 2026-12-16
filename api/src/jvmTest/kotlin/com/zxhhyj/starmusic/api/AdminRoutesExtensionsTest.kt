package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.AdminApiPaths
import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.admin.AdminAccountDto
import com.zxhhyj.music.protocol.admin.AdminAnnouncementDto
import com.zxhhyj.music.protocol.admin.AdminLoginResponse
import com.zxhhyj.music.protocol.admin.AdminTrackListResponse
import com.zxhhyj.music.protocol.admin.AdminUserSessionsResponse
import com.zxhhyj.music.protocol.admin.AnnouncementListResponse
import com.zxhhyj.starmusic.auth.AccessToken
import com.zxhhyj.starmusic.auth.AdminAccount
import com.zxhhyj.starmusic.auth.AdminAuthService
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.CodePurpose
import com.zxhhyj.starmusic.auth.InMemoryAdminAccountRepository
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.InMemoryUserRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.UserRecord
import com.zxhhyj.starmusic.library.AdminSessionRow
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.AdminTrackRow
import com.zxhhyj.starmusic.library.AdminUserRow
import com.zxhhyj.starmusic.library.InMemoryAdminContentRepository
import com.zxhhyj.starmusic.library.InMemoryAdminOpsRepository
import com.zxhhyj.starmusic.library.InMemoryAdminRepository
import com.zxhhyj.starmusic.library.InMemoryAnnouncementRepository
import com.zxhhyj.starmusic.library.InMemoryAuditRepository
import com.zxhhyj.starmusic.library.InMemoryEmailTemplateRepository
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
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val ADMIN_SECRET_EXT = "admin-token-secret-0123456789abcdef"
private const val OWNER_EMAIL = "root@example.com"
private const val OWNER_PASSWORD = "s3cure-admin-password"

class AdminRoutesExtensionsTest {

    private val now = 1_800_000_000_000L
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val hasher = object : PasswordHasher {
        override suspend fun hash(raw: String): String = "h:$raw"
        override suspend fun verify(raw: String, stored: String): Boolean = stored == "h:$raw"
    }
    private var counter = 0
    private val accounts = InMemoryAdminAccountRepository()
    private val adminAuth = AdminAuthService(
        accounts = accounts,
        hasher = hasher,
        access = AccessToken(ADMIN_SECRET_EXT, 8 * 60 * 60 * 1000),
        random = object : com.zxhhyj.starmusic.auth.RandomSource {
            override fun bytes(size: Int) = ByteArray(size) { (++counter).toByte() }
        },
    )

    private val adminRepo = InMemoryAdminRepository().apply {
        putUser(user("u1", "a@example.com"))
        putUser(user("u2", "b@example.com"))
        addSession("u1", AdminSessionRow("s1", "d1", "ua", now + 1000, now, now, null))
        addSession("u1", AdminSessionRow("s2", "d2", null, now + 1000, now, now, null))
    }
    private val audit = InMemoryAuditRepository()
    private val content = InMemoryAdminContentRepository().apply {
        addTrack(AdminTrackRow("t1", "u1", "a@example.com", "晴天", null, null, null, 10, "audio/mpeg", now, null, null))
    }
    private val service = AdminService(
        admin = adminRepo,
        audit = audit,
        plans = InMemoryPlanRepository(),
        quotas = InMemoryQuotaRepository(),
        content = content,
        ops = InMemoryAdminOpsRepository(),
        announcements = InMemoryAnnouncementRepository(),
        templates = InMemoryEmailTemplateRepository(),
    )
    private val userAuth = AuthService(
        users = InMemoryUserRepository().also { users ->
            runBlocking { users.insert(UserRecord("u1", "a@example.com", "h:user-password-123", UserRecord.STATUS_ACTIVE, now)) }
        },
        sessions = InMemorySessionRepository(),
        codes = InMemoryCodeRepository(),
        hasher = hasher,
        clock = object : Clock { override fun nowMillis(): Long = now },
        random = object : com.zxhhyj.starmusic.auth.RandomSource { override fun bytes(size: Int) = ByteArray(size) { 5 } },
        config = AuthConfig(accessTokenSecret = ADMIN_SECRET_EXT),
    )
    private var lastResetCode: String? = null
    private val codeSender = object : CodeSender {
        override suspend fun send(email: String, purpose: CodePurpose, code: String) {
            lastResetCode = code
        }
    }

    private fun user(id: String, email: String) = AdminUserRow(
        id = id, email = email, status = "active", quotaBytes = 1024, usedBytes = 0,
        pendingBytes = 0, createdAt = now, plan = null, planStartedAt = null,
        planExpiresAt = null, planSource = null,
    )

    private fun withApp(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application.adminModule(
            adminAuth = adminAuth,
            service = service,
            deviceLimitEnforced = false,
            totalCapacityBytes = 1000,
            nowMillis = { now },
            auth = userAuth,
            codeSender = codeSender,
            newId = { "ann-${++counter}" },
            dayOf = { "2027-01-15" },
            opsRunner = null,
        )
        application.authModule(service = userAuth, codeSender = codeSender)
        application.announcementModule(service) { now }
        block()
    }

    private suspend fun ApplicationTestBuilder.ownerSession(): AdminLoginResponse {
        adminAuth.ensureBootstrap(OWNER_EMAIL, OWNER_PASSWORD, now)
        val body = client.post(AdminApiPaths.LOGIN) {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"$OWNER_EMAIL","password":"$OWNER_PASSWORD"}""")
        }
        assertEquals(HttpStatusCode.OK, body.status)
        return json.decodeFromString(AdminLoginResponse.serializer(), body.bodyAsText())
    }

    private fun authHeader(token: String) = "Bearer $token"

    @Test
    fun ownerLoginReportsRoleAndMeAndLogoutRevokesToken() = withApp {
        val session = ownerSession()
        assertEquals(AdminAccount.ROLE_OWNER, session.role)
        val me = client.get(AdminApiPaths.ME) { header(HttpHeaders.Authorization, authHeader(session.accessToken)) }
        assertEquals(HttpStatusCode.OK, me.status)
        assertTrue("\"role\":\"owner\"" in me.bodyAsText(), me.bodyAsText())
        val logout = client.post(AdminApiPaths.LOGOUT) { header(HttpHeaders.Authorization, authHeader(session.accessToken)) }
        assertEquals(HttpStatusCode.NoContent, logout.status)
        val after = client.get(AdminApiPaths.ME) { header(HttpHeaders.Authorization, authHeader(session.accessToken)) }
        assertEquals(HttpStatusCode.Unauthorized, after.status)
    }

    @Test
    fun viewerCannotWriteAndOnlyOwnerManagesAdmins() = withApp {
        val owner = ownerSession()
        val created = client.post(AdminApiPaths.ADMINS) {
            header(HttpHeaders.Authorization, authHeader(owner.accessToken))
            contentType(ContentType.Application.Json)
            setBody("""{"email":"viewer@example.com","password":"viewer-password-123","role":"viewer"}""")
        }
        assertEquals(HttpStatusCode.OK, created.status, created.bodyAsText())
        val viewerAccount = json.decodeFromString(AdminAccountDto.serializer(), created.bodyAsText())
        assertEquals("viewer", viewerAccount.role)

        val loginBody = client.post(AdminApiPaths.LOGIN) {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"viewer@example.com","password":"viewer-password-123"}""")
        }
        val viewer = json.decodeFromString(AdminLoginResponse.serializer(), loginBody.bodyAsText())
        assertEquals("viewer", viewer.role)
        val write = client.post(AdminApiPaths.PLANS) {
            header(HttpHeaders.Authorization, authHeader(viewer.accessToken))
            contentType(ContentType.Application.Json)
            setBody("""{"code":"team","name":"Team","priceCents":100,"quotaBytes":1,"trafficBytes":1,"maxDevices":1,"allowStream":true,"maxBitrate":0,"allowDownload":true,"active":true,"sortOrder":1}""")
        }
        assertEquals(HttpStatusCode.Forbidden, write.status)
        val manage = client.get(AdminApiPaths.ADMINS) { header(HttpHeaders.Authorization, authHeader(viewer.accessToken)) }
        assertEquals(HttpStatusCode.Forbidden, manage.status)
        val read = client.get(AdminApiPaths.USERS) { header(HttpHeaders.Authorization, authHeader(viewer.accessToken)) }
        assertEquals(HttpStatusCode.OK, read.status)
    }

    @Test
    fun disablingUserRevokesSessionsAndSessionsApiWorks() = withApp {
        val owner = ownerSession()
        val auth = authHeader(owner.accessToken)
        val sessions = client.get(AdminApiPaths.userSessions("u1")) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, sessions.status)
        assertEquals(2, json.decodeFromString(AdminUserSessionsResponse.serializer(), sessions.bodyAsText()).sessions.size)
        val single = client.delete(AdminApiPaths.userSession("u1", "s1")) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, single.status)
        val disabled = client.post(AdminApiPaths.userStatus("u1")) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"status":"disabled"}""")
        }
        assertEquals(HttpStatusCode.OK, disabled.status)
        assertTrue("\"status\":\"disabled\"" in disabled.bodyAsText())
        val after = json.decodeFromString(
            AdminUserSessionsResponse.serializer(),
            client.get(AdminApiPaths.userSessions("u1")) { header(HttpHeaders.Authorization, auth) }.bodyAsText(),
        )
        assertTrue(after.sessions.all { it.revokedAt != null }, after.toString())
    }

    @Test
    fun planCreateUpdateDeleteConflictAndContentEndpoints() = withApp {
        val owner = ownerSession()
        val auth = authHeader(owner.accessToken)
        val create = client.post(AdminApiPaths.PLANS) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"code":"team","name":"Team","priceCents":100,"quotaBytes":1073741824,"trafficBytes":1073741824,"maxDevices":2,"allowStream":true,"maxBitrate":0,"allowDownload":true,"active":true,"sortOrder":3}""")
        }
        assertEquals(HttpStatusCode.OK, create.status, create.bodyAsText())
        assertTrue("\"active\":true" in create.bodyAsText())
        val update = client.put(AdminApiPaths.plan("team")) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Team","priceCents":100,"quotaBytes":1073741824,"trafficBytes":1073741824,"maxDevices":2,"allowStream":true,"maxBitrate":0,"allowDownload":true,"active":false,"sortOrder":7}""")
        }
        assertEquals(HttpStatusCode.OK, update.status)
        assertTrue("\"active\":false" in update.bodyAsText())
        val grant = client.post(AdminApiPaths.userSubscription("u1")) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"plan":"team","days":30}""")
        }
        assertEquals(HttpStatusCode.BadRequest, grant.status)
        val del = client.delete(AdminApiPaths.plan("team")) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, del.status)

        val tracks = client.get(AdminApiPaths.TRACKS) { header(HttpHeaders.Authorization, auth) }
        assertEquals(1, json.decodeFromString(AdminTrackListResponse.serializer(), tracks.bodyAsText()).total)
        val deleteTrack = client.delete(AdminApiPaths.track("t1")) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, deleteTrack.status)
        assertEquals(
            0,
            json.decodeFromString(AdminTrackListResponse.serializer(), client.get(AdminApiPaths.TRACKS) { header(HttpHeaders.Authorization, auth) }.bodyAsText()).total,
        )
        val restore = client.post(AdminApiPaths.trackRestore("t1")) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, restore.status)
    }

    @Test
    fun announcementCrudAndPublicEndpointAndResetCode() = withApp {
        val owner = ownerSession()
        val auth = authHeader(owner.accessToken)
        val create = client.post(AdminApiPaths.ANNOUNCEMENTS) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"维护","content":"今晚维护","active":true,"publishedAt":$now,"expiresAt":${now + 60000}}""")
        }
        assertEquals(HttpStatusCode.OK, create.status, create.bodyAsText())
        val created = json.decodeFromString(AdminAnnouncementDto.serializer(), create.bodyAsText())
        assertEquals("维护", created.title)
        val publicList = client.get(StarMusicApiPaths.ANNOUNCEMENTS)
        assertEquals(HttpStatusCode.OK, publicList.status)
        assertEquals(1, json.decodeFromString(AnnouncementListResponse.serializer(), publicList.bodyAsText()).announcements.size)
        val update = client.put(AdminApiPaths.announcement(created.id)) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"维护2","content":"内容","active":false}""")
        }
        assertEquals(HttpStatusCode.OK, update.status)
        assertEquals(0, json.decodeFromString(AnnouncementListResponse.serializer(), client.get(StarMusicApiPaths.ANNOUNCEMENTS).bodyAsText()).announcements.size)
        val deleted = client.delete(AdminApiPaths.announcement(created.id)) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, deleted.status)

        val reset = client.post(AdminApiPaths.userResetCode("u1")) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.NoContent, reset.status)
        assertNotNull(lastResetCode)
        assertTrue(resetCodeCanBeUsed(this, lastResetCode!!))
    }

    @Test
    fun auditFilterAndExportsAndOpsUnavailable() = withApp {
        val owner = ownerSession()
        val auth = authHeader(owner.accessToken)
        client.post(AdminApiPaths.userQuota("u1")) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"quotaBytes":2048}""")
        }
        val filtered = client.get(AdminApiPaths.AUDIT + "?action=admin.login") { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, filtered.status)
        assertTrue("\"action\":\"admin.login\"" in filtered.bodyAsText())
        val csv = client.get(AdminApiPaths.USERS_EXPORT) { header(HttpHeaders.Authorization, auth) }
        assertEquals(HttpStatusCode.OK, csv.status)
        assertTrue("id,email,status" in csv.bodyAsText())
        assertTrue("a@example.com" in csv.bodyAsText())
        val auditCsv = client.get(AdminApiPaths.AUDIT_EXPORT) { header(HttpHeaders.Authorization, auth) }
        assertTrue("id,created_at,admin_id" in auditCsv.bodyAsText())
        val ops = client.post(AdminApiPaths.OPS_RUN) {
            header(HttpHeaders.Authorization, auth)
            contentType(ContentType.Application.Json)
            setBody("""{"kind":"purge-gc"}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, ops.status)
    }

    private suspend fun resetCodeCanBeUsed(app: ApplicationTestBuilder, code: String): Boolean {
        val body = app.client.post("/api/v1/auth/reset") {
            contentType(ContentType.Application.Json)
            setBody("""{"email":"a@example.com","code":"$code","password":"new-user-password-1"}""")
        }
        return body.status == HttpStatusCode.NoContent
    }
}
