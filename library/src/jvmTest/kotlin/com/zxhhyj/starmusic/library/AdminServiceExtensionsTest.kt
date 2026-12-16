package com.zxhhyj.starmusic.library

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdminServiceExtensionsTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private inner class Fixture {
        val admin = InMemoryAdminRepository()
        val audit = InMemoryAuditRepository()
        val plans = InMemoryPlanRepository()
        val quotas = InMemoryQuotaRepository()
        val content = InMemoryAdminContentRepository()
        val ops = InMemoryAdminOpsRepository()
        val announcements = InMemoryAnnouncementRepository()
        val templates = InMemoryEmailTemplateRepository()
        val service = AdminService(admin, audit, plans, quotas, content, ops, announcements, templates)

        init {
            for (id in listOf("u1", "u2", "u3")) {
                admin.putUser(
                    AdminUserRow(
                        id = id, email = "$id@example.com", status = "active",
                        quotaBytes = 1024, usedBytes = 0, pendingBytes = 0, createdAt = now,
                        plan = null, planStartedAt = null, planExpiresAt = null, planSource = null,
                    ),
                )
            }
        }
    }

    @Test
    fun disableUserRevokesSessionsAndCanBeReenabled() = runBlocking<Unit> {
        val f = Fixture()
        f.admin.addSession("u1", AdminSessionRow("s1", "d1", "ua", now + day, now, now, null))
        f.admin.addSession("u1", AdminSessionRow("s2", "d2", null, now + day, now, now, null))

        val disabled = f.service.setUserStatus("adm", "u1", "disabled", now)

        assertEquals("disabled", disabled.status)
        assertEquals(listOf(true, true), f.service.userSessions("u1").map { it.revokedAt != null })
        assertEquals(1, f.audit.all().count { it.action == AdminService.ACTION_SET_USER_STATUS })
        val enabled = f.service.setUserStatus("adm", "u1", "active", now + 1)
        assertEquals("active", enabled.status)
        assertFailsWith<AdminError.InvalidArgument> { f.service.setUserStatus("adm", "u1", "deleted", now) }
    }

    @Test
    fun revokeSingleSessionAndAllSessions() = runBlocking<Unit> {
        val f = Fixture()
        f.admin.addSession("u1", AdminSessionRow("s1", "d1", null, now + day, now, now, null))
        f.admin.addSession("u1", AdminSessionRow("s2", "d2", null, now + day, now, now, null))
        f.admin.addSession("u2", AdminSessionRow("s3", "d3", null, now + day, now, now, null))

        f.service.revokeUserSession("adm", "u1", "s1", now + 5)
        assertEquals(1, f.service.userSessions("u1").count { it.revokedAt != null })
        assertFailsWith<AdminError.SessionNotFound> { f.service.revokeUserSession("adm", "u1", "s1", now + 6) }
        assertEquals(1, f.service.revokeUserSessions("adm", "u1", now + 7))
        assertEquals(2, f.service.userSessions("u1").count { it.revokedAt != null })
        assertEquals(0, f.service.userSessions("u2").count { it.revokedAt != null })
    }

    @Test
    fun planLifecycleCreateUpdateDeactivateDelete() = runBlocking<Unit> {
        val f = Fixture()
        val created = f.service.createPlan(
            "adm",
            Plan("pro", "Pro", 990, 8L * 1024 * 1024 * 1024, 16L * 1024 * 1024 * 1024, 4, true, 0, true, 5, true),
            now,
        )
        assertEquals("pro", created.code)
        assertEquals(5, created.sortOrder)
        assertFailsWith<AdminError.PlanExists> {
            f.service.createPlan("adm", created.copy(name = "Again"), now)
        }
        val updated = f.service.updatePlan("adm", created.copy(active = false, sortOrder = 9), now)
        assertFalse(updated.active)
        assertEquals(9, updated.sortOrder)
        assertFailsWith<AdminError.InvalidArgument> {
            f.service.grantPlan("adm", "u1", "pro", 30, now)
        }
        f.service.updatePlan("adm", created.copy(active = true), now)
        f.service.grantPlan("adm", "u1", "pro", 30, now)
        assertFailsWith<AdminError.PlanInUse> { f.service.deletePlan("adm", "pro", now) }
        assertEquals(1, f.service.subscriptionHistory("u1").size)
        f.service.deletePlan("adm", "lossless", now)
        assertFailsWith<AdminError.UnknownPlan> { f.service.deletePlan("adm", "lossless", now) }
    }

    @Test
    fun userFiltersCoverStatusPlanExpiryAndQuery() = runBlocking<Unit> {
        val f = Fixture()
        f.service.grantPlan("adm", "u1", "lite", 30, now)
        f.service.grantPlan("adm", "u2", "lite", 30, now)
        // 让 u2 的订阅接近到期、u1 的已过期：直接改仓储里的快照
        f.admin.putSubscription(
            Subscription("u2", "lite", now - 20 * day, now + 5 * day, "manual"),
        )
        f.admin.putSubscription(
            Subscription("u1", "lite", now - 40 * day, now - day, "manual"),
        )

        assertEquals(listOf("u2"), f.service.users(null, null, 10, AdminUserFilter(expiringDays = 7), now).first.map { it.id })
        assertEquals(setOf("u1", "u3"), f.service.users(null, null, 10, AdminUserFilter(plan = "free"), now).first.map { it.id }.toSet())
        assertEquals(setOf("u1"), f.service.users(null, null, 10, AdminUserFilter(expired = true), now).first.map { it.id }.toSet())
        assertEquals(1, f.service.userCount(AdminUserFilter(expired = true), now))
        f.service.setUserStatus("adm", "u3", "disabled", now)
        assertEquals(listOf("u3"), f.service.users(null, null, 10, AdminUserFilter(status = "disabled"), now).first.map { it.id })
        // 已过期订阅按 free 处理
        assertEquals("free", f.service.user("u1").effectivePlan(now))
    }

    @Test
    fun subscriptionHistoryRecordsGrantAndRevoke() = runBlocking<Unit> {
        val f = Fixture()
        f.service.grantPlan("adm", "u1", "lite", 30, now)
        f.service.revokePlan("adm", "u1", now + 1)
        val events = f.service.subscriptionHistory("u1")
        assertEquals(listOf("revoke", "grant"), events.map { it.action })
        assertEquals("lite", events.last().plan)
        assertEquals(30, events.last().days)
        assertEquals("adm", events.first().adminId)
    }

    @Test
    fun contentManagementListsAndSoftDeleteRestore() = runBlocking<Unit> {
        val f = Fixture()
        f.content.addTrack(
            AdminTrackRow("t1", "u1", "u1@example.com", "晴天", "周杰伦", "叶惠美", 269000, 1000, "audio/mpeg", now, null, null),
        )
        f.content.addTrack(
            AdminTrackRow("t2", "u2", "u2@example.com", "Another", null, null, null, 500, "audio/flac", now - 1, null, null),
        )
        f.content.addPlaylist(AdminPlaylistRow("p1", "u1", "u1@example.com", "最爱", now, now, 3))
        f.content.addPlay(AdminPlayEventRow("e1", "u1", "u1@example.com", "t1", "晴天", now, 1000, true))

        assertEquals(1, f.service.tracks("晴天", null, false, null, null).second)
        assertEquals(2, f.service.tracks(null, null, false, null, null).second)
        assertEquals(1, f.service.playlists("最爱", null, null, null).second)
        assertEquals(1, f.service.plays("晴天", null, null, null).second)

        f.service.setTrackDeleted("adm", "t1", true, now + 1)
        assertEquals(1, f.service.tracks(null, null, false, null, null).second)
        assertEquals(2, f.service.tracks(null, null, true, null, null).second)
        f.service.setTrackDeleted("adm", "t1", false, now + 2)
        assertEquals(2, f.service.tracks(null, null, false, null, null).second)
        assertFailsWith<AdminError.TrackNotFound> { f.service.setTrackDeleted("adm", "missing", true, now) }
    }

    @Test
    fun overviewMergesOpsStatsWithQuotaStorage() = runBlocking<Unit> {
        val f = Fixture()
        f.quotas.setQuota("u1", Quota(quotaBytes = 10, usedBytes = 3, pendingBytes = 2))
        val overview = f.service.overview(
            totalCapacityBytes = 1000,
            now = now,
            today = "2027-01-15",
            sinceDay = "2026-12-17",
            expiringBefore = now + 7 * day,
        )
        assertEquals(5, overview.storageUsedBytes)
        assertEquals("2027-01-15" to "2026-12-17", f.ops.lastOverviewArgs)
        assertEquals("2027-01-15", "2027-01-15")
    }

    @Test
    fun announcementsAndTemplatesValidationAndVisibility() = runBlocking<Unit> {
        val f = Fixture()
        val created = f.service.createAnnouncement(
            "adm", "a1", "维护通知", "今晚维护", active = true, publishedAt = now, expiresAt = now + day, now = now,
        )
        assertEquals(listOf("a1"), f.service.visibleAnnouncements(now).map { it.id })
        assertTrue(f.service.visibleAnnouncements(now + day + 1).isEmpty())
        assertFailsWith<AdminError.InvalidArgument> {
            f.service.createAnnouncement("adm", "a2", "", "body", true, null, null, now)
        }
        assertFailsWith<AdminError.InvalidArgument> {
            f.service.createAnnouncement("adm", "a2", "title", "body", true, null, now - 1, now)
        }
        val updated = f.service.updateAnnouncement("adm", "a1", "新标题", "新内容", active = false, publishedAt = now, expiresAt = null, now = now + 1)
        assertFalse(updated.active)
        assertEquals(2, f.audit.all().count { it.action.startsWith("announcement.") })
        f.service.deleteAnnouncement("adm", "a1", now + 2)
        assertTrue(f.service.announcements().isEmpty())
        assertFailsWith<AdminError.AnnouncementNotFound> { f.service.deleteAnnouncement("adm", "a1", now + 3) }

        assertFailsWith<AdminError.InvalidArgument> {
            f.service.updateEmailTemplate("adm", "register", "s", "no placeholder", "no placeholder", now)
        }
        val saved = f.service.updateEmailTemplate(
            "adm", "register", "注册验证码", "你的验证码：{code}", "<p>{code}</p>", now,
        )
        assertEquals("register", saved.code)
        assertTrue(f.service.emailTemplates().size >= 4)
        assertEquals("注册验证码", f.service.emailTemplates().first { it.code == "register" }.subject)
    }

    @Test
    fun auditFiltersAndCount() = runBlocking<Unit> {
        val f = Fixture()
        f.service.setQuota("adm1", "u1", 200, now)
        f.service.setQuota("adm2", "u2", 300, now + 10)
        f.service.setQuota("adm1", "u3", 400, now + 20)
        val (entries, total) = f.service.auditLog(10, 0, AuditFilter(adminId = "adm1"))
        assertEquals(2, total)
        assertEquals(2, entries.size)
        assertEquals(1, f.service.auditLog(10, 0, AuditFilter(from = now + 5, to = now + 15)).second)
        assertEquals(1, f.service.auditLog(10, 0, AuditFilter(target = "u3")).second)
        assertFailsWith<AdminError.InvalidArgument> { f.service.auditLog(10, 0, AuditFilter(from = 10, to = 1)) }
    }
}
