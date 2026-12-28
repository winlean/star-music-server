@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import kotlin.coroutines.cancellation.CancellationException

import com.zxhhyj.starmusic.auth.AdminAccount
import com.zxhhyj.starmusic.auth.UserRecord
import com.zxhhyj.starmusic.library.AdminUserFilter
import com.zxhhyj.starmusic.library.Announcement
import com.zxhhyj.starmusic.library.AuditFilter
import com.zxhhyj.starmusic.library.EmailTemplate
import com.zxhhyj.starmusic.library.Subscription
import com.zxhhyj.starmusic.library.SubscriptionEvent
import com.zxhhyj.starmusic.library.Track
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/** 管理后台 PostgreSQL 仓储集成测试：真实库上的用户处置、订阅历史、审计、内容、公告、运维与管理员账号。 */
class PostgresAdminIntegrationTest {

    private val url: String? = System.getenv("STAR_TEST_DATABASE_URL")
    private val dbUser: String = System.getenv("STAR_TEST_DATABASE_USER") ?: "starmusic"
    private val dbPassword: String = System.getenv("STAR_TEST_DATABASE_PASSWORD") ?: ""
    private val now = 1_800_000_000_000L

    private fun connect(): ServerDatabase = openDatabase(url!!, dbUser, dbPassword, "migrate")
    private fun suffix() = Random.nextLong().toULong().toString(16)

    @Test
    fun `admin repositories work against real postgres`() = runBlocking {
        assumeTrue("设置 STAR_TEST_DATABASE_URL 后运行 PostgreSQL 集成测试", url != null)
        val db = connect()
        assertTrue(PgSchemaExecutor(db.storm).appliedVersions().contains(12), "schema 应已到 v12")
        val tag = suffix()
        val u1 = "u_admin_${tag}_1"
        val u2 = "u_admin_${tag}_2"
        val adminId = "adm_test_${tag}"
        val announcementId = "ann_${tag}"
        val templateCode = "tpl_${tag}"
        val users = PgUserRepository(db.storm)
        try {
            assertTrue(users.insert(UserRecord(u1, "$u1@test.local", "h", createdAt = now)))
            assertTrue(users.insert(UserRecord(u2, "$u2@test.local", "h", createdAt = now)))

            val adminRepo = PgAdminRepository(db.storm, db.postgres)
            val usersPage = adminRepo.usersPage(null, query = u1, limit = 10, filter = AdminUserFilter(now = now))
            assertTrue(usersPage.any { it.id == u1 }, "邮箱搜索应命中 $u1")

            assertEquals(1, adminRepo.userCount(query = u1.uppercase()))
            assertEquals(2, adminRepo.userCount(query = tag))

            // 状态切换 + 会话吊销
            assertTrue(adminRepo.setStatus(u1, "disabled"))
            assertEquals("disabled", adminRepo.user(u1)?.status)
            assertEquals(0, adminRepo.userCount(AdminUserFilter(status = "active"), query = u1))
            db.storm.execSQL(
                "INSERT INTO t_session (id, user_id, refresh_hash, device_id, user_agent, expires_at, revoked_at, last_seen_at, created_at) " +
                    "VALUES (?, ?, ?, ?, NULL, ?, NULL, ?, ?)",
                listOf("sess_$tag", u1, "hash_$tag", "d1", now + 100000, now, now),
            )
            assertEquals(1, adminRepo.sessions(u1).size)
            assertEquals(1, adminRepo.revokeAllSessions(u1, now + 1))
            assertNotNull(adminRepo.sessions(u1).first().revokedAt)
            assertEquals(0, adminRepo.revokeAllSessions(u1, now + 2))

            // 订阅快照 + 历史 + 计划引用计数
            assertTrue(adminRepo.subscriptionsByPlanCount("go") >= 0)
            adminRepo.putSubscription(
                Subscription(u1, "go", now, now + 30L * 86_400_000L, "manual"),
            )
            adminRepo.appendSubscriptionEvent(
                SubscriptionEvent(
                    userId = u1, action = "grant", plan = "go", days = 30,
                    startedAt = now, expiresAt = now + 30L * 86_400_000L,
                    source = "manual", adminId = adminId, createdAt = now,
                ),
            )
            assertEquals(1, adminRepo.subscriptionHistory(u1).size)
            assertEquals("go", adminRepo.subscriptionHistory(u1).first().plan)
            assertTrue(adminRepo.subscriptionsByPlanCount("go") >= 1)
            val filtered = adminRepo.usersPage(null, null, 5000, AdminUserFilter(status = "disabled", plan = "go", now = now))
            assertTrue(filtered.any { it.id == u1 })
            val expiring = adminRepo.usersPage(null, null, 5000, AdminUserFilter(expiringDays = 31, now = now))
            assertTrue(expiring.any { it.id == u1 })
            val count = adminRepo.userCount(AdminUserFilter(status = "disabled", now = now))
            assertTrue(count >= 1)
            adminRepo.deleteSubscription(u1)
            assertNull(adminRepo.user(u1)?.plan)

            // 审计筛选
            val auditRepo = PgAuditRepository(db.storm, db.postgres)
            auditRepo.append(adminId, "test.action", u1, "detail", now + 5)
            val auditEntries = auditRepo.page(AuditFilter(adminId = adminId, action = "test.action"), 10, 0)
            assertEquals(1, auditEntries.size)
            assertEquals(1, auditRepo.count(AuditFilter(adminId = adminId)))

            // 内容管理
            val tracks = PgTrackRepository(db.storm, db.postgres)
            tracks.insert(Track("trk_$tag", u1, "u/$u1/trk.mp3", "测试歌", null, null, null, 123, "audio/mpeg", now))
            val content = PgAdminContentRepository(db.storm, db.postgres)
            assertEquals(1, content.tracks("测试歌", u1, false, 10, 0).second)
            assertTrue(content.setTrackDeleted("trk_$tag", now + 10))
            assertEquals(0, content.tracks(null, u1, false, 10, 0).second)
            assertEquals(1, content.tracks(null, u1, true, 10, 0).second)
            assertTrue(content.setTrackDeleted("trk_$tag", null))
            assertEquals(1, content.tracks(null, u1, false, 10, 0).second)
            assertEquals(0, content.playlists(null, u1, 10, 0).second)
            assertEquals(0, content.plays(null, u1, 10, 0).second)

            // 公告与邮件模板
            val announcementRepo = PgAnnouncementRepository(db.storm)
            val announcement = Announcement(
                id = announcementId, title = "测试公告", content = "内容", active = true,
                publishedAt = now, expiresAt = now + 100000, createdBy = adminId,
                createdAt = now, updatedAt = now,
            )
            announcementRepo.create(announcement)
            assertEquals(1, announcementRepo.visible(now).count { it.id == announcementId })
            assertEquals(0, announcementRepo.visible(now + 200000).count { it.id == announcementId })
            assertTrue(announcementRepo.update(announcement.copy(title = "新标题", active = false, updatedAt = now + 1)))
            assertFalse(announcementRepo.find(announcementId)?.active ?: true)
            assertTrue(announcementRepo.delete(announcementId))

            val templateRepo = PgEmailTemplateRepository(db.storm, db.postgres)
            assertTrue(templateRepo.upsert(EmailTemplate(templateCode, "主题", "验证码 {code}", "<p>{code}</p>", now)))
            assertEquals("主题", templateRepo.find(templateCode)?.subject)
            assertEquals(1, templateRepo.list().count { it.code == templateCode })

            // 运维观测与任务记录
            val opsRepo = PgAdminOpsRepository(db.storm, db.postgres)
            val overview = opsRepo.overview(now, "2027-01-15", "2026-12-17", now + 7L * 86_400_000L)
            assertTrue(overview.usersTotal >= 2)
            assertTrue(overview.nodesTotal >= 0)
            val run = opsRepo.recordRun("purge-gc", "success", "ok", adminId, now, now + 1)
            assertTrue(run.id > 0)
            assertTrue(opsRepo.runs(5).any { it.id == run.id && it.triggeredBy == adminId })
            assertNotNull(opsRepo.pendingUploads(now, 10))
            assertNotNull(opsRepo.orphanObjects(10))
            assertNotNull(opsRepo.nodes())

            // 管理员账号 CRUD
            val adminAccounts = PgAdminAccountRepository(db.storm, db.postgres)
            assertTrue(adminAccounts.insert(AdminAccount(adminId, "$adminId@test.local", "h", now, role = "owner")))
            assertEquals("owner", adminAccounts.findById(adminId)?.role)
            assertTrue(adminAccounts.update(AdminAccount(adminId, "$adminId@test.local", "h2", now, role = "admin", totpSecret = "SECRET", tokenVersion = 2, disabled = true)))
            val updated = adminAccounts.findById(adminId)
            assertEquals("admin", updated?.role)
            assertEquals("SECRET", updated?.totpSecret)
            assertEquals(2, updated?.tokenVersion)
            assertTrue(updated?.disabled ?: false)
            assertTrue(adminAccounts.list().any { it.id == adminId })
            assertTrue(adminAccounts.delete(adminId))
            assertNull(adminAccounts.findById(adminId))
        } finally {
            cleanupQuietly { db.storm.execSQL("DELETE FROM t_audit WHERE admin_id = ?", listOf(adminId)) }
            cleanupQuietly { db.storm.execSQL("DELETE FROM t_announcement WHERE id = ?", listOf(announcementId)) }
            cleanupQuietly { db.storm.execSQL("DELETE FROM t_email_template WHERE code = ?", listOf(templateCode)) }
            cleanupQuietly { db.storm.execSQL("DELETE FROM t_admin WHERE id = ?", listOf(adminId)) }
            cleanupQuietly { db.storm.execSQL("DELETE FROM t_track WHERE id = ?", listOf("trk_$tag")) }
            for (u in listOf(u1, u2)) {
                cleanupQuietly { db.storm.execSQL("DELETE FROM t_user WHERE id = ?", listOf(u)) }
            }
        }
    }

    private suspend fun cleanupQuietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort test fixture cleanup.
        }
    }
}
