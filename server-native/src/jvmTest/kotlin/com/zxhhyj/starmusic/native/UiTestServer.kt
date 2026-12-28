@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.api.adminModule
import com.zxhhyj.starmusic.auth.AccessToken
import com.zxhhyj.starmusic.auth.AdminAuthService
import com.zxhhyj.starmusic.auth.CodePurpose
import com.zxhhyj.starmusic.auth.Pbkdf2PasswordHasher
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.MEDIA_NODE_HEARTBEAT_MILLIS
import com.zxhhyj.starmusic.library.MediaNodeLoad
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/** 供本机 Playwright 和 adb reverse 使用。每个 CI job 都需要独立空库。 */
fun main(args: Array<String>) = runBlocking {
    val url = requireNotNull(System.getenv("STAR_TEST_DATABASE_URL"))
    require(Regex("""postgresql://127\.0\.0\.1:[0-9]+/starmusic_ui_test""").matches(url)) {
        "Use a disposable starmusic_ui_test database on 127.0.0.1"
    }
    val db = openDatabase(
        url, System.getenv("STAR_TEST_DATABASE_USER") ?: "starmusic",
        System.getenv("STAR_TEST_DATABASE_PASSWORD").orEmpty(), "migrate",
    )
    try {
        val origin = "http://127.0.0.1:18081"
        val fixture = CloudTestServer(origin)
        val auth = fixture.auth(db)
        val nodes = PgMediaNodeRegistry(db.postgres, origin)
        for (name in listOf("a", "b", "fault", "crash", "limited")) {
            val email = "$name@example.test"
            val code = auth.requestCode(email, CodePurpose.REGISTER)
            val account = auth.register(email, code, "MusicUiTest!2026", "setup")
            if (name == "limited") {
                check(db.storm.execSQL(
                    "UPDATE t_user SET quota_bytes = ? WHERE id = ?", listOf(1024L * 1024, account.userId),
                ) > 0)
            }
        }
        nodes.heartbeat(fixture.node, MediaNodeLoad())
        val adminAuth = if (args.single() == "Admin") {
            AdminAuthService(
                accounts = PgAdminAccountRepository(db.storm, db.postgres),
                hasher = Pbkdf2PasswordHasher(iterations = 10_000),
                access = AccessToken(UUID.randomUUID().toString()),
            ).also {
                check(it.ensureBootstrap("operator@example.test", "AdminUiTest!2026", epochMillis()))
            }
        } else null
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 18081) {
            fixture.install(this, db, nodes, auth)
            if (adminAuth != null) {
                adminModule(
                    adminAuth = adminAuth,
                    service = AdminService(
                        admin = PgAdminRepository(db.storm, db.postgres),
                        audit = PgAuditRepository(db.storm, db.postgres),
                        plans = PgPlanRepository(db.storm),
                        quotas = PgUserQuotaRepository(db.storm),
                        content = PgAdminContentRepository(db.storm, db.postgres),
                        ops = PgAdminOpsRepository(db.storm, db.postgres),
                        announcements = PgAnnouncementRepository(db.storm),
                        templates = PgEmailTemplateRepository(db.storm, db.postgres),
                    ),
                    deviceLimitEnforced = false,
                    totalCapacityBytes = 1024L * 1024 * 1024,
                    nowMillis = ::epochMillis,
                    dayOf = { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() },
                )
            }
        }.start(wait = false)
        try {
            while (true) {
                delay(MEDIA_NODE_HEARTBEAT_MILLIS)
                nodes.heartbeat(fixture.node, MediaNodeLoad())
            }
        } finally {
            server.stop(500, 2000)
        }
    } finally {
        db.storm.close()
    }
}
