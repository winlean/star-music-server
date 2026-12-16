package com.zxhhyj.starmusic.library

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdminServiceTest {

    private val now = 1_800_000_000_000L
    private val day = 86_400_000L

    private fun fixture(): Triple<AdminService, InMemoryAdminRepository, InMemoryAuditRepository> {
        val admin = InMemoryAdminRepository().apply {
            putUser(user("u1", email = "a@example.com"))
            putUser(user("u2", email = "b@example.com"))
        }
        val audit = InMemoryAuditRepository()
        val service = AdminService(
            admin = admin,
            audit = audit,
            plans = InMemoryPlanRepository(),
            quotas = InMemoryQuotaRepository().apply {
                setQuota("u1", Quota(quotaBytes = 1024, usedBytes = 0, pendingBytes = 0))
                setQuota("u2", Quota(quotaBytes = 1024, usedBytes = 512, pendingBytes = 0))
            },
        )
        return Triple(service, admin, audit)
    }

    /** 一张 lite 的订阅快照，用来预置"已有订阅"的状态。 */
    private fun liteSnapshot(startedAt: Long, expiresAt: Long) = Subscription(
        userId = "u1",
        plan = "lite",
        startedAt = startedAt,
        expiresAt = expiresAt,
        source = AdminService.SOURCE_MANUAL,
        quotaBytes = 100L * 1024 * 1024 * 1024,
        trafficBytes = 30L * 1024 * 1024 * 1024,
        maxDevices = 3,
        allowStream = true,
        maxBitrate = 320_000,
        allowDownload = true,
    )

    private fun user(id: String, email: String) = AdminUserRow(        id = id,
        email = email,
        status = "active",
        quotaBytes = 2L * 1024 * 1024 * 1024,
        usedBytes = 0,
        pendingBytes = 0,
        createdAt = now,
        plan = null,
        planStartedAt = null,
        planExpiresAt = null,
        planSource = null,
    )

    @Test
    fun grantPlanStartsFromNowWhenUserHasNoSubscription() = runBlocking<Unit> {
        val (service, admin, audit) = fixture()

        val updated = service.grantPlan("adm1", "u1", "lite", days = 30, now = now)

        assertEquals("lite", updated.plan)
        assertEquals(now, updated.planStartedAt)
        assertEquals(now + 30 * day, updated.planExpiresAt)
        assertEquals(AdminService.SOURCE_MANUAL, updated.planSource)
        assertEquals(1, audit.all().size)
        assertEquals(AdminService.ACTION_GRANT, audit.all().first().action)
        assertTrue(admin.user("u1")!!.plan == "lite")
    }

    /** 续期必须叠加：点两次「一个月」是两个月，不是刷新成一个月。 */
    @Test
    fun grantingSamePlanTwiceExtendsFromExistingExpiry() = runBlocking<Unit> {
        val (service, _, _) = fixture()

        service.grantPlan("adm1", "u1", "lite", days = 30, now = now)
        val second = service.grantPlan("adm1", "u1", "lite", days = 30, now = now + day)

        assertEquals(now + 60 * day, second.planExpiresAt)
        assertEquals(now, second.planStartedAt, "续期不应重置开通时间")
    }

    /** 换套餐从现在重新起算，不继承旧套餐的剩余时间。 */
    @Test
    fun switchingPlanRestartsFromNow() = runBlocking<Unit> {
        val (service, _, _) = fixture()

        service.grantPlan("adm1", "u1", "lite", days = 30, now = now)
        val switched = service.grantPlan("adm1", "u1", "lossless", days = 30, now = now + day)

        assertEquals("lossless", switched.plan)
        assertEquals(now + day, switched.planStartedAt)
        assertEquals(now + day + 30 * day, switched.planExpiresAt)
    }

    /** 已过期的订阅再开通，从现在起算而不是从过去的到期时间叠加。 */
    @Test
    fun expiredSubscriptionRestartsFromNow() = runBlocking<Unit> {
        val (service, admin, _) = fixture()
        admin.putSubscription(liteSnapshot(now - 60 * day, now - day))

        val renewed = service.grantPlan("adm1", "u1", "lite", days = 30, now = now)

        assertEquals(now, renewed.planStartedAt)
        assertEquals(now + 30 * day, renewed.planExpiresAt)
    }

    @Test
    fun revokePlanDropsToFreeAndKeepsUser() = runBlocking<Unit> {
        val (service, admin, audit) = fixture()
        service.grantPlan("adm1", "u1", "lite", days = 30, now = now)

        val revoked = service.revokePlan("adm1", "u1", now)

        assertEquals("free", revoked.effectivePlan(now))
        assertNull(revoked.plan)
        assertEquals(AdminService.ACTION_REVOKE, audit.all().last().action)
        assertTrue(admin.user("u1") != null, "收回套餐不删用户")
    }

    @Test
    fun expiredSubscriptionIsReportedAsFree() = runBlocking<Unit> {
        val (service, admin, _) = fixture()
        admin.putSubscription(liteSnapshot(now - 60 * day, now - day))

        val row = service.user("u1")

        assertEquals("free", row.effectivePlan(now))
    }

    @Test
    fun setQuotaWritesAuditAndRejectsNegative() = runBlocking<Unit> {
        val (service, _, audit) = fixture()

        val updated = service.setQuota("adm1", "u1", 5L * 1024 * 1024 * 1024, now)
        assertEquals(5L * 1024 * 1024 * 1024, updated.quotaBytes)
        assertEquals(AdminService.ACTION_SET_QUOTA, audit.all().last().action)

        assertFailsWith<AdminError.InvalidArgument> { service.setQuota("adm1", "u1", -1, now) }
    }

    @Test
    fun unknownUserOrPlanIsRejected() = runBlocking<Unit> {
        val (service, _, _) = fixture()

        assertFailsWith<AdminError.UserNotFound> { service.grantPlan("adm1", "nobody", "lite", 30, now) }
        assertFailsWith<AdminError.UnknownPlan> { service.grantPlan("adm1", "u1", "platinum", 30, now) }
        assertFailsWith<AdminError.InvalidArgument> { service.grantPlan("adm1", "u1", "lite", 0, now) }
    }

    @Test
    fun usersPageReturnsCursorOnlyWhenFull() = runBlocking<Unit> {
        val (service, _, _) = fixture()

        val (page, next) = service.users(null, null, limit = 2)
        assertEquals(2, page.size)
        assertEquals("u2", next)

        val (tail, tailNext) = service.users(null, next, limit = 2)
        assertEquals(0, tail.size)
        assertNull(tailNext, "最后一页不应再给游标")
    }

    @Test
    fun usersCanBeFilteredByEmailFragment() = runBlocking<Unit> {
        val (service, _, _) = fixture()

        val (page, _) = service.users("a@example", null, limit = 10)

        assertEquals(1, page.size)
        assertEquals("u1", page.first().id)
    }

    @Test
    fun deviceLimitIsExposedThroughPlansButNotEnforced() = runBlocking<Unit> {
        val (service, _, _) = fixture()
        // 判定能力在套餐数据里（lite 3 台），但产品当前不启用强制；后台只做展示。
        val lite = service.plans().first { it.code == "lite" }
        assertEquals(3, lite.maxDevices)
    }

    @Test
    fun updatePlanPersistsEditableFieldsAndAudits() = runBlocking<Unit> {
        val (service, _, audit) = fixture()
        val before = service.plans().first { it.code == "lite" }

        val saved = service.updatePlan(
            adminId = "adm1",
            updated = before.copy(
                name = "轻享版 Pro",
                trafficBytes = 64L * 1024 * 1024 * 1024,
                allowStream = false,
                maxBitrate = 128_000,
            ),
            now = now,
        )

        assertEquals("轻享版 Pro", saved.name)
        assertEquals(64L * 1024 * 1024 * 1024, saved.trafficBytes)
        assertEquals(false, saved.allowStream)
        assertEquals(128_000, saved.maxBitrate)
        // 读回来的也应该已经是新值
        assertEquals("轻享版 Pro", service.plans().first { it.code == "lite" }.name)

        val entry = audit.all().first()
        assertEquals(AdminService.ACTION_UPDATE_PLAN, entry.action)
        assertEquals("lite", entry.target)
        assertTrue("traffic=" in entry.detail!!, entry.detail)
        assertTrue("bitrate=" in entry.detail!!, entry.detail)
    }

    /** code 不可编辑（主键、被订阅表外键引用）；排序与启停可编辑。 */
    @Test
    fun updatePlanKeepsCodeAndAllowsSortOrder() = runBlocking<Unit> {
        val (service, _, _) = fixture()
        val before = service.plans().first { it.code == "lite" }

        val saved = service.updatePlan("adm1", before.copy(code = "lite", sortOrder = 99), now)

        assertEquals("lite", saved.code)
        assertEquals(99, saved.sortOrder)
    }

    @Test
    fun updatePlanRejectsNegativeOrBlankFields() = runBlocking<Unit> {
        val (service, _, _) = fixture()
        val lite = service.plans().first { it.code == "lite" }

        assertFailsWith<AdminError.InvalidArgument> {
            service.updatePlan("adm1", lite.copy(quotaBytes = -1), now)
        }
        assertFailsWith<AdminError.InvalidArgument> {
            service.updatePlan("adm1", lite.copy(name = "  "), now)
        }
        assertFailsWith<AdminError.UnknownPlan> {
            service.updatePlan("adm1", lite.copy(code = "platinum"), now)
        }
    }

    @Test
    fun updatePlanWithNoChangesIsStillAuditedAsNoChange() = runBlocking<Unit> {
        val (service, _, audit) = fixture()
        val lite = service.plans().first { it.code == "lite" }

        service.updatePlan("adm1", lite, now)

        assertEquals("(no change)", audit.all().first().detail)
    }

    /** 核心语义：后台改套餐**不影响**已有订阅，用户期内拿的还是签约时的额度。 */
    @Test
    fun editingPlanDoesNotAffectExistingSubscription() = runBlocking<Unit> {
        val (service, admin, _) = fixture()
        service.grantPlan("adm1", "u1", "lite", days = 30, now = now)
        val snapshotBefore = admin.subscriptionOf("u1")!!

        // 管理员把 lite 砍到 10GB / 64GB 流量
        val lite = service.plans().first { it.code == "lite" }
        service.updatePlan("adm1", lite.copy(quotaBytes = 10L * 1024 * 1024 * 1024, trafficBytes = 64L * 1024 * 1024 * 1024), now)

        val snapshotAfter = admin.subscriptionOf("u1")!!
        assertEquals(snapshotBefore.quotaBytes, snapshotAfter.quotaBytes, "期内额度不该被改")
        assertEquals(snapshotBefore.trafficBytes, snapshotAfter.trafficBytes, "期内流量不该被改")
    }

    /** 续期时才按当时的套餐重拍快照。 */
    @Test
    fun renewalRefreshesSnapshotFromCurrentPlan() = runBlocking<Unit> {
        val (service, admin, _) = fixture()
        service.grantPlan("adm1", "u1", "lite", days = 30, now = now)

        val lite = service.plans().first { it.code == "lite" }
        service.updatePlan("adm1", lite.copy(trafficBytes = 64L * 1024 * 1024 * 1024), now)
        service.grantPlan("adm1", "u1", "lite", days = 30, now = now + day)

        val snapshot = admin.subscriptionOf("u1")!!
        assertEquals(64L * 1024 * 1024 * 1024, snapshot.trafficBytes, "续期应吃到新额度")
    }

    /** 续期落到更小套餐且已超额 → 设 7 天宽限；没超额则不设。 */
    @Test
    fun renewalIntoSmallerPlanSetsGraceOnlyWhenAlreadyOverQuota() = runBlocking<Unit> {
        val (service, admin, _) = fixture()
        service.grantPlan("adm1", "u1", "lite", days = 30, now = now)

        // 用量 50GB，续期到 10GB 的 free：超额 → 有宽限
        admin.putUser(user("u1", "a@example.com").copy(usedBytes = 50L * 1024 * 1024 * 1024, quotaBytes = 100L * 1024 * 1024 * 1024))
        service.grantPlan("adm1", "u1", "free", days = 30, now = now + day)
        assertTrue(admin.subscriptionOf("u1")!!.graceUntil > now, "超额续期应给宽限")

        // 用量为 0 的用户续到小套餐：不超额 → 不给宽限
        admin.putUser(user("u2", "b@example.com").copy(usedBytes = 0, quotaBytes = 100L * 1024 * 1024 * 1024))
        service.grantPlan("adm1", "u2", "free", days = 30, now = now + day)
        assertEquals(0L, admin.subscriptionOf("u2")!!.graceUntil)
    }

    @Test
    fun auditLogIsNewestFirst() = runBlocking<Unit> {
        val (service, _, _) = fixture()
        service.setQuota("adm1", "u1", 1024, now)
        service.grantPlan("adm2", "u2", "lite", 30, now)

        val (entries, total) = service.auditLog(limit = 10, offset = 0)

        assertEquals(2, entries.size)
        assertEquals(2, total)
        assertEquals("adm2", entries.first().adminId)
    }
}
