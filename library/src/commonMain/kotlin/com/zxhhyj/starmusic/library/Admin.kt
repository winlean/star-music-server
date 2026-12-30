package com.zxhhyj.starmusic.library

/**
 * 管理后台看到的用户行。
 *
 * 一个用户一行，把账号、配额与订阅拼在一起——后台列表页要的就是这个形状，
 * 否则每行都要再打三个接口。
 */
data class AdminUserRow(
    val id: String,
    val email: String,
    val status: String,
    val quotaBytes: Long,
    val usedBytes: Long,
    val pendingBytes: Long,
    val createdAt: Long,
    /** 当前套餐；没有订阅记录时为 null，一律按 `free` 判定。 */
    val plan: String?,
    val planStartedAt: Long?,
    val planExpiresAt: Long?,
    val planSource: String?,
) {
    /** 订阅是否仍然有效。过期但未清理的记录按 `free` 算，与 [Entitlements] 口径一致。 */
    fun effectivePlan(now: Long): String =
        plan?.takeIf { planExpiresAt != null && planExpiresAt > now } ?: "free"
}

/** 全站存储占用。 */
data class StorageOverview(
    val usedBytes: Long,
    val totalCapacityBytes: Long,
) {
    val remainingBytes: Long get() = (totalCapacityBytes - usedBytes).coerceAtLeast(0)
    val usedRatio: Double
        get() = if (totalCapacityBytes <= 0) 0.0 else usedBytes.toDouble() / totalCapacityBytes
}

/** 一条审计记录。管理后台的每个写操作都必须留下痕迹。 */
data class AdminAuditEntry(
    val id: Long,
    val adminId: String,
    val action: String,
    val target: String?,
    val detail: String?,
    val createdAt: Long,
)

/** 审计查询条件。null 表示不限。 */
data class AuditFilter(
    val adminId: String? = null,
    val action: String? = null,
    val target: String? = null,
    val from: Long? = null,
    val to: Long? = null,
)

/**
 * 管理侧的数据访问。
 *
 * 与面向用户的仓储分开：这里的查询跨越用户表，权限模型也不同（管理员看所有人），
 * 混进 [TrackRepository] 那种"以 userId 为边界"的接口里会很难保边界。
 */
interface AdminRepository {
    /** 按 id 升序翻页；[query] 非空时按邮箱模糊匹配，[filter] 做状态/套餐/到期筛选。 */
    suspend fun usersPage(
        after: String?,
        query: String?,
        limit: Int,
        filter: AdminUserFilter = AdminUserFilter(),
    ): List<AdminUserRow>

    suspend fun user(id: String): AdminUserRow?

    /**
     * 写入或覆盖订阅。**快照语义**：调用方要把当时的套餐额度一起传进来，
     * 之后后台再怎么改 `t_plan` 都不会影响这条订阅，直到下次续期重拍快照。
     */
    suspend fun putSubscription(subscription: Subscription)

    /** 删除订阅记录，立刻退回免费版（**不删任何曲目**）。 */
    suspend fun deleteSubscription(userId: String)

    /** 改配额上限；返回是否命中用户。 */
    suspend fun setQuotaBytes(userId: String, quotaBytes: Long): Boolean

    /** 改账号状态（active / disabled）；返回是否命中用户。 */
    suspend fun setStatus(userId: String, status: String): Boolean

    suspend fun usage(userId: String, fromDay: String, toDay: String): List<UsageRow>

    /** 统计用户总数，列表页显示用。 */
    suspend fun userCount(filter: AdminUserFilter = AdminUserFilter(), query: String? = null): Int

    suspend fun sessions(userId: String): List<AdminSessionRow>

    /** 吊销单个会话；返回是否真的命中一条未吊销会话。 */
    suspend fun revokeSession(userId: String, sessionId: String, now: Long): Boolean

    /** 吊销该用户全部未吊销会话；返回受影响行数。 */
    suspend fun revokeAllSessions(userId: String, now: Long): Int

    suspend fun devices(userId: String): List<AdminDeviceRow>

    suspend fun subscriptionHistory(userId: String): List<SubscriptionEvent>

    suspend fun appendSubscriptionEvent(event: SubscriptionEvent)

    suspend fun subscriptionsByPlanCount(code: String): Int
}

interface AuditRepository {
    suspend fun append(adminId: String, action: String, target: String?, detail: String?, now: Long)
    suspend fun page(filter: AuditFilter, limit: Int, offset: Int): List<AdminAuditEntry>
    suspend fun count(filter: AuditFilter): Int

    suspend fun page(limit: Int, offset: Int): List<AdminAuditEntry> =
        page(AuditFilter(), limit, offset)
}

/** 管理后台的操作错误。 */
sealed class AdminError(message: String) : Exception(message) {
    data object UserNotFound : AdminError("user not found")
    data object UnknownPlan : AdminError("unknown plan")
    data object PlanInUse : AdminError("plan is in use")
    data object PlanExists : AdminError("plan code already exists")
    data object SessionNotFound : AdminError("session not found")
    data object AnnouncementNotFound : AdminError("announcement not found")
    data object TrackNotFound : AdminError("track not found")
    data object TemplateNotFound : AdminError("email template not found")
    data object InvalidArgument : AdminError("invalid argument")
    data object Forbidden : AdminError("forbidden")
}

/**
 * 管理后台业务。
 *
 * 产品决定：**暂不接支付通道**，套餐一律由管理员手工开通/续期/收回。
 * 因此这里不出现订单、回调、对账——那些等支付真的接进来再说。
 */
class AdminService(
    private val admin: AdminRepository,
    private val audit: AuditRepository,
    private val plans: PlanRepository,
    private val quotas: QuotaRepository,
    private val content: AdminContentRepository? = null,
    private val ops: AdminOpsRepository? = null,
    private val announcements: AnnouncementRepository? = null,
    private val templates: EmailTemplateRepository? = null,
) {

    suspend fun users(
        query: String?,
        cursor: String?,
        limit: Int?,
        filter: AdminUserFilter = AdminUserFilter(),
        now: Long = 0L,
    ): Pair<List<AdminUserRow>, String?> {
        if (filter.status != null && filter.status !in STATUSES) throw AdminError.InvalidArgument
        if (filter.expiringDays != null && filter.expiringDays <= 0) throw AdminError.InvalidArgument
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val effectiveFilter = filter.copy(now = now)
        val rows = admin.usersPage(cursor, query?.trim()?.takeIf { it.isNotEmpty() }, size, effectiveFilter)
        // 用「本页最后一条的 id」当游标：id 是主键且唯一，比 offset 稳。
        val next = rows.lastOrNull()?.id?.takeIf { rows.size == size }
        return rows to next
    }

    suspend fun user(id: String): AdminUserRow = admin.user(id) ?: throw AdminError.UserNotFound

    /** 与列表使用相同的邮箱和状态筛选条件，计数不受游标和每页条数影响。 */
    suspend fun userCount(
        filter: AdminUserFilter = AdminUserFilter(),
        now: Long = 0L,
        query: String? = null,
    ): Int = admin.userCount(filter.copy(now = now), query?.trim()?.takeIf { it.isNotEmpty() })

    /**
     * 全站存储占用与总容量。
     *
     * 对"桶只有 100GB 免费额度"这种场景，这个数比单个用户的额度更重要：
     * 套餐再小，也挡不住很多人各用一点把桶填满。
     */
    suspend fun storageOverview(totalCapacityBytes: Long): StorageOverview {
        val used = quotas.totalCommittedBytes()
        return StorageOverview(usedBytes = used, totalCapacityBytes = totalCapacityBytes)
    }

    suspend fun usage(userId: String, from: String?, to: String?): List<UsageRow> {
        admin.user(userId) ?: throw AdminError.UserNotFound
        val fromDay = from ?: "1970-01-01"
        val toDay = to ?: "9999-12-31"
        if (fromDay > toDay) throw AdminError.InvalidArgument
        return admin.usage(userId, fromDay, toDay)
    }

    suspend fun plans(): List<Plan> = plans.plans().sortedBy { it.sortOrder }

    /**
     * 编辑套餐。
     *
     * `code` 不可改：它是主键，还被 `t_subscription.plan` 外键引用，改了等于让所有订阅指向幽灵套餐。
     * 其余字段全部可改，包括价格、排序和启用状态。
     */
    suspend fun updatePlan(adminId: String, updated: Plan, now: Long): Plan {
        validatePlan(updated)
        val before = plans.plans().firstOrNull { it.code == updated.code }
            ?: throw AdminError.UnknownPlan
        // free 是注册默认容量与兜底套餐，停用会让新注册直接失败。
        if (updated.code == FREE_PLAN_CODE && !updated.active) throw AdminError.InvalidArgument
        if (!plans.updatePlan(updated.copy(code = before.code))) {
            throw AdminError.UnknownPlan
        }
        audit.append(
            adminId = adminId,
            action = ACTION_UPDATE_PLAN,
            target = updated.code,
            detail = describePlanChange(before, updated),
            now = now,
        )
        return plans.plans().firstOrNull { it.code == updated.code } ?: updated
    }

    /** 新建套餐。 */
    suspend fun createPlan(adminId: String, plan: Plan, now: Long): Plan {
        validatePlan(plan)
        if (!CODE_PATTERN.matches(plan.code)) throw AdminError.InvalidArgument
        if (!plans.createPlan(plan)) throw AdminError.PlanExists
        audit.append(
            adminId = adminId,
            action = ACTION_CREATE_PLAN,
            target = plan.code,
            detail = "name=${plan.name} price=${plan.priceCents} quota=${plan.quotaBytes} " +
                "traffic=${plan.trafficBytes} devices=${plan.maxDevices} " +
                "stream=${plan.allowStream} bitrate=${plan.maxBitrate} download=${plan.allowDownload} " +
                "active=${plan.active} sort=${plan.sortOrder}",
            now = now,
        )
        return plans.plans().firstOrNull { it.code == plan.code } ?: plan
    }

    /** 删除套餐。仍被订阅引用时拒绝，避免订阅指向不存在的套餐。 */
    suspend fun deletePlan(adminId: String, code: String, now: Long) {
        if (code == FREE_PLAN_CODE) throw AdminError.InvalidArgument
        plans.plans().firstOrNull { it.code == code } ?: throw AdminError.UnknownPlan
        if (admin.subscriptionsByPlanCount(code) > 0) throw AdminError.PlanInUse
        if (!plans.deletePlan(code)) throw AdminError.PlanInUse
        audit.append(adminId, ACTION_DELETE_PLAN, code, null, now)
    }

    private fun validatePlan(plan: Plan) {
        if (plan.quotaBytes < 0 || plan.trafficBytes < 0) throw AdminError.InvalidArgument
        if (plan.maxDevices < 0 || plan.maxBitrate < 0 || plan.priceCents < 0) {
            throw AdminError.InvalidArgument
        }
        if (plan.sortOrder < 0 || plan.durationDays <= 0) throw AdminError.InvalidArgument
        if (plan.huaweiProductType !in HUAWEI_PRODUCT_TYPES) throw AdminError.InvalidArgument
        if (plan.name.isBlank() || plan.name.length > MAX_PLAN_NAME) throw AdminError.InvalidArgument
    }

    /** 审计里只记**真正变了**的字段，不然满屏都是整行快照，没法看。 */
    private fun describePlanChange(before: Plan, after: Plan): String {
        val changes = buildList {
            if (before.name != after.name) add("name=${after.name}")
            if (before.priceCents != after.priceCents) add("price=${after.priceCents}")
            if (before.quotaBytes != after.quotaBytes) add("quota=${after.quotaBytes}")
            if (before.trafficBytes != after.trafficBytes) add("traffic=${after.trafficBytes}")
            if (before.maxDevices != after.maxDevices) add("devices=${after.maxDevices}")
            if (before.allowStream != after.allowStream) add("stream=${after.allowStream}")
            if (before.maxBitrate != after.maxBitrate) add("bitrate=${after.maxBitrate}")
            if (before.allowDownload != after.allowDownload) add("download=${after.allowDownload}")
            if (before.active != after.active) add("active=${after.active}")
            if (before.sortOrder != after.sortOrder) add("sort=${after.sortOrder}")
            if (before.durationDays != after.durationDays) add("days=${after.durationDays}")
            if (before.huaweiProductId != after.huaweiProductId) add("huaweiProductId=${after.huaweiProductId}")
            if (before.huaweiProductType != after.huaweiProductType) add("huaweiProductType=${after.huaweiProductType}")
        }
        return if (changes.isEmpty()) "(no change)" else changes.joinToString(" ")
    }

    /**
     * 开通/续期。
     *
     * **额度在这一刻定格**：把套餐当前的定义写进订阅快照，并把用户的存储上限同步过去。
     * 换套餐或续期导致"新额度小于当前用量"时，给 7 天宽限（[Subscription.GRACE_MILLIS]）。
     */
    suspend fun grantPlan(
        adminId: String,
        userId: String,
        planCode: String,
        days: Int,
        now: Long,
    ): AdminUserRow {
        if (days <= 0) throw AdminError.InvalidArgument
        val plan = plans.plans().firstOrNull { it.code == planCode } ?: throw AdminError.UnknownPlan
        if (!plan.active) throw AdminError.InvalidArgument
        val row = admin.user(userId) ?: throw AdminError.UserNotFound

        val stillActive = row.plan == plan.code && (row.planExpiresAt ?: 0L) > now
        // 续期从原到期时间叠加；换套餐或已过期则从现在起算。
        val startedAt = if (stillActive) (row.planStartedAt ?: now) else now
        val base = if (stillActive) row.planExpiresAt!! else now
        val expiresAt = base + days.toLong() * MILLIS_PER_DAY

        val shrinking = row.quotaBytes > plan.quotaBytes && row.usedBytes > plan.quotaBytes
        val graceUntil = if (shrinking) now + Subscription.GRACE_MILLIS else 0L

        admin.putSubscription(
            Subscription(
                userId = userId,
                plan = plan.code,
                startedAt = startedAt,
                expiresAt = expiresAt,
                source = SOURCE_MANUAL,
                quotaBytes = plan.quotaBytes,
                trafficBytes = plan.trafficBytes,
                maxDevices = plan.maxDevices,
                allowStream = plan.allowStream,
                maxBitrate = plan.maxBitrate,
                allowDownload = plan.allowDownload,
                graceUntil = graceUntil,
            ),
        )
        // 用户的存储上限跟着快照走；已占用的字节不动（降级不删数据）。
        admin.setQuotaBytes(userId, plan.quotaBytes)
        admin.appendSubscriptionEvent(
            SubscriptionEvent(
                userId = userId,
                action = EVENT_GRANT,
                plan = plan.code,
                days = days,
                startedAt = startedAt,
                expiresAt = expiresAt,
                source = SOURCE_MANUAL,
                adminId = adminId,
                createdAt = now,
            ),
        )

        audit.append(
            adminId = adminId,
            action = ACTION_GRANT,
            target = userId,
            detail = "plan=${plan.code} days=$days expiresAt=$expiresAt" +
                (if (graceUntil > 0) " graceUntil=$graceUntil" else ""),
            now = now,
        )
        return admin.user(userId) ?: throw AdminError.UserNotFound
    }

    /** 收回套餐：退回免费版，**不删任何数据**（底线）。 */
    suspend fun revokePlan(adminId: String, userId: String, now: Long): AdminUserRow {
        val before = admin.user(userId) ?: throw AdminError.UserNotFound
        admin.deleteSubscription(userId)
        admin.appendSubscriptionEvent(
            SubscriptionEvent(
                userId = userId,
                action = EVENT_REVOKE,
                plan = before.plan,
                startedAt = before.planStartedAt,
                expiresAt = before.planExpiresAt,
                source = before.planSource,
                adminId = adminId,
                createdAt = now,
            ),
        )
        audit.append(adminId, ACTION_REVOKE, userId, null, now)
        return admin.user(userId) ?: throw AdminError.UserNotFound
    }

    /** 改配额上限。只能调上限，不能直接改 used——后者由对账负责。 */
    suspend fun setQuota(adminId: String, userId: String, quotaBytes: Long, now: Long): AdminUserRow {
        if (quotaBytes < 0) throw AdminError.InvalidArgument
        if (!admin.setQuotaBytes(userId, quotaBytes)) throw AdminError.UserNotFound
        audit.append(adminId, ACTION_SET_QUOTA, userId, "quotaBytes=$quotaBytes", now)
        return admin.user(userId) ?: throw AdminError.UserNotFound
    }

    /** 禁用/启用用户。禁用时同时吊销全部刷新会话。 */
    suspend fun setUserStatus(adminId: String, userId: String, status: String, now: Long): AdminUserRow {
        if (status !in STATUSES) throw AdminError.InvalidArgument
        admin.user(userId) ?: throw AdminError.UserNotFound
        if (!admin.setStatus(userId, status)) throw AdminError.UserNotFound
        val revoked = if (status == UserStatus.DISABLED) admin.revokeAllSessions(userId, now) else 0
        audit.append(
            adminId,
            ACTION_SET_USER_STATUS,
            userId,
            "status=$status" + if (revoked > 0) " revokedSessions=$revoked" else "",
            now,
        )
        return admin.user(userId) ?: throw AdminError.UserNotFound
    }

    suspend fun userSessions(userId: String): List<AdminSessionRow> {
        admin.user(userId) ?: throw AdminError.UserNotFound
        return admin.sessions(userId)
    }

    suspend fun revokeUserSession(adminId: String, userId: String, sessionId: String, now: Long) {
        admin.user(userId) ?: throw AdminError.UserNotFound
        if (!admin.revokeSession(userId, sessionId, now)) throw AdminError.SessionNotFound
        audit.append(adminId, ACTION_REVOKE_SESSION, userId, "session=$sessionId", now)
    }

    suspend fun revokeUserSessions(adminId: String, userId: String, now: Long): Int {
        admin.user(userId) ?: throw AdminError.UserNotFound
        val revoked = admin.revokeAllSessions(userId, now)
        audit.append(adminId, ACTION_REVOKE_SESSIONS, userId, "revoked=$revoked", now)
        return revoked
    }

    suspend fun userDevices(userId: String): List<AdminDeviceRow> {
        admin.user(userId) ?: throw AdminError.UserNotFound
        return admin.devices(userId)
    }

    suspend fun subscriptionHistory(userId: String): List<SubscriptionEvent> {
        admin.user(userId) ?: throw AdminError.UserNotFound
        return admin.subscriptionHistory(userId)
    }

    suspend fun auditLog(
        limit: Int?,
        offset: Int?,
        filter: AuditFilter = AuditFilter(),
    ): Pair<List<AdminAuditEntry>, Int> {
        if (filter.from != null && filter.to != null && filter.from > filter.to) {
            throw AdminError.InvalidArgument
        }
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val start = (offset ?: 0).coerceAtLeast(0)
        return audit.page(filter, size, start) to audit.count(filter)
    }

    suspend fun recordAudit(adminId: String, action: String, target: String?, detail: String?, now: Long) {
        audit.append(adminId, action, target, detail, now)
    }

    // ---------------------------------------------------------------- 内容管理

    suspend fun tracks(
        query: String?,
        userId: String?,
        includeDeleted: Boolean,
        limit: Int?,
        offset: Int?,
    ): Pair<List<AdminTrackRow>, Int> {
        val repo = content ?: error("admin content repository not configured")
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return repo.tracks(
            query = query?.trim()?.takeIf { it.isNotEmpty() },
            userId = userId?.trim()?.takeIf { it.isNotEmpty() },
            includeDeleted = includeDeleted,
            limit = size,
            offset = (offset ?: 0).coerceAtLeast(0),
        )
    }

    suspend fun setTrackDeleted(adminId: String, trackId: String, deleted: Boolean, now: Long) {
        val repo = content ?: error("admin content repository not configured")
        if (!repo.setTrackDeleted(trackId, if (deleted) now else null)) {
            throw AdminError.TrackNotFound
        }
        audit.append(
            adminId,
            if (deleted) ACTION_DELETE_TRACK else ACTION_RESTORE_TRACK,
            trackId,
            null,
            now,
        )
    }

    suspend fun playlists(
        query: String?,
        userId: String?,
        limit: Int?,
        offset: Int?,
    ): Pair<List<AdminPlaylistRow>, Int> {
        val repo = content ?: error("admin content repository not configured")
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return repo.playlists(query?.trim()?.takeIf { it.isNotEmpty() }, userId, size, (offset ?: 0).coerceAtLeast(0))
    }

    suspend fun plays(
        query: String?,
        userId: String?,
        limit: Int?,
        offset: Int?,
    ): Pair<List<AdminPlayEventRow>, Int> {
        val repo = content ?: error("admin content repository not configured")
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return repo.plays(query?.trim()?.takeIf { it.isNotEmpty() }, userId, size, (offset ?: 0).coerceAtLeast(0))
    }

    // ---------------------------------------------------------------- 运维观测

    suspend fun overview(
        totalCapacityBytes: Long,
        now: Long,
        today: String,
        sinceDay: String,
        expiringBefore: Long,
    ): AdminOverview {
        val repo = ops ?: error("admin ops repository not configured")
        return repo.overview(now = now, today = today, sinceDay = sinceDay, expiringBefore = expiringBefore)
            .copy(storageUsedBytes = quotas.totalCommittedBytes())
    }

    suspend fun opsRuns(limit: Int?): List<AdminOpsRun> {
        val repo = ops ?: error("admin ops repository not configured")
        return repo.runs((limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT))
    }

    suspend fun mediaNodes(now: Long): List<AdminMediaNodeRow> {
        val repo = ops ?: error("admin ops repository not configured")
        return repo.nodes().map { it }
    }

    suspend fun orphanObjects(limit: Int?): List<AdminOrphanRow> {
        val repo = ops ?: error("admin ops repository not configured")
        return repo.orphanObjects((limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT))
    }

    suspend fun pendingUploads(now: Long, limit: Int?): List<AdminPendingUploadRow> {
        val repo = ops ?: error("admin ops repository not configured")
        return repo.pendingUploads(now, (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT))
    }

    // ---------------------------------------------------------------- 公告与邮件模板

    suspend fun announcements(): List<Announcement> =
        (announcements ?: error("announcement repository not configured")).list()

    suspend fun visibleAnnouncements(now: Long): List<Announcement> =
        (announcements ?: error("announcement repository not configured")).visible(now)

    suspend fun createAnnouncement(
        adminId: String,
        id: String,
        title: String,
        content: String,
        active: Boolean,
        publishedAt: Long?,
        expiresAt: Long?,
        now: Long,
    ): Announcement {
        val repo = announcements ?: error("announcement repository not configured")
        validateAnnouncement(title, content, expiresAt, now)
        val announcement = Announcement(
            id = id,
            title = title.trim(),
            content = content,
            active = active,
            publishedAt = publishedAt ?: now,
            expiresAt = expiresAt,
            createdBy = adminId,
            createdAt = now,
            updatedAt = now,
        )
        val created = repo.create(announcement)
        audit.append(adminId, ACTION_CREATE_ANNOUNCEMENT, id, "title=${announcement.title}", now)
        return created
    }

    suspend fun updateAnnouncement(
        adminId: String,
        id: String,
        title: String,
        content: String,
        active: Boolean,
        publishedAt: Long?,
        expiresAt: Long?,
        now: Long,
    ): Announcement {
        val repo = announcements ?: error("announcement repository not configured")
        val before = repo.find(id) ?: throw AdminError.AnnouncementNotFound
        validateAnnouncement(title, content, expiresAt, now)
        val updated = before.copy(
            title = title.trim(),
            content = content,
            active = active,
            publishedAt = publishedAt ?: before.publishedAt,
            expiresAt = expiresAt,
            updatedAt = now,
        )
        if (!repo.update(updated)) throw AdminError.AnnouncementNotFound
        audit.append(adminId, ACTION_UPDATE_ANNOUNCEMENT, id, "active=${updated.active}", now)
        return updated
    }

    suspend fun deleteAnnouncement(adminId: String, id: String, now: Long) {
        val repo = announcements ?: error("announcement repository not configured")
        repo.find(id) ?: throw AdminError.AnnouncementNotFound
        if (!repo.delete(id)) throw AdminError.AnnouncementNotFound
        audit.append(adminId, ACTION_DELETE_ANNOUNCEMENT, id, null, now)
    }

    private fun validateAnnouncement(title: String, content: String, expiresAt: Long?, now: Long) {
        if (title.trim().isEmpty() || title.trim().length > MAX_ANNOUNCEMENT_TITLE) {
            throw AdminError.InvalidArgument
        }
        if (content.isEmpty() || content.length > MAX_ANNOUNCEMENT_CONTENT) throw AdminError.InvalidArgument
        if (expiresAt != null && expiresAt <= now) throw AdminError.InvalidArgument
    }

    suspend fun emailTemplates(): List<EmailTemplate> {
        val repo = templates ?: error("email template repository not configured")
        val stored = repo.list()
        val byCode = stored.associateBy { it.code }
        val defaults = DEFAULT_EMAIL_TEMPLATES.map { byCode[it.code] ?: it }
        val extras = stored.filter { row -> DEFAULT_EMAIL_TEMPLATES.none { it.code == row.code } }
        return (defaults + extras).sortedBy { it.code }
    }

    suspend fun updateEmailTemplate(
        adminId: String,
        code: String,
        subject: String,
        textBody: String,
        htmlBody: String,
        now: Long,
    ): EmailTemplate {
        val repo = templates ?: error("email template repository not configured")
        if (!CODE_PATTERN.matches(code)) throw AdminError.InvalidArgument
        if (subject.isBlank() || subject.length > MAX_TEMPLATE_SUBJECT) throw AdminError.InvalidArgument
        if (textBody.isBlank() || textBody.length > MAX_TEMPLATE_BODY) throw AdminError.InvalidArgument
        if (htmlBody.isBlank() || htmlBody.length > MAX_TEMPLATE_BODY) throw AdminError.InvalidArgument
        if (code in CODE_TEMPLATE_CODES && (!textBody.contains("{code}") || !htmlBody.contains("{code}"))) {
            throw AdminError.InvalidArgument
        }
        val template = EmailTemplate(code, subject.trim(), textBody, htmlBody, now)
        if (!repo.upsert(template)) throw AdminError.TemplateNotFound
        audit.append(adminId, ACTION_UPDATE_EMAIL_TEMPLATE, code, null, now)
        return template
    }

    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000
        val HUAWEI_PRODUCT_TYPES = setOf("consumable", "non_renewable", "auto_renewable")
        const val SOURCE_MANUAL = "manual"
        const val FREE_PLAN_CODE = "free"
        const val ACTION_GRANT = "subscription.grant"
        const val ACTION_REVOKE = "subscription.revoke"
        const val ACTION_SET_QUOTA = "quota.set"
        const val ACTION_UPDATE_PLAN = "plan.update"
        const val ACTION_CREATE_PLAN = "plan.create"
        const val ACTION_DELETE_PLAN = "plan.delete"
        const val ACTION_SET_USER_STATUS = "user.status"
        const val ACTION_REVOKE_SESSION = "user.session.revoke"
        const val ACTION_REVOKE_SESSIONS = "user.sessions.revoke"
        const val ACTION_DELETE_TRACK = "track.delete"
        const val ACTION_RESTORE_TRACK = "track.restore"
        const val ACTION_CREATE_ANNOUNCEMENT = "announcement.create"
        const val ACTION_UPDATE_ANNOUNCEMENT = "announcement.update"
        const val ACTION_DELETE_ANNOUNCEMENT = "announcement.delete"
        const val ACTION_UPDATE_EMAIL_TEMPLATE = "email_template.update"
        const val ACTION_ADMIN_LOGIN = "admin.login"
        const val ACTION_ADMIN_LOGIN_FAILED = "admin.login_failed"
        const val ACTION_ADMIN_LOGOUT = "admin.logout"
        const val ACTION_ADMIN_CREATE = "admin.create"
        const val ACTION_ADMIN_UPDATE = "admin.update"
        const val ACTION_ADMIN_DELETE = "admin.delete"
        const val ACTION_ADMIN_PASSWORD = "admin.password"
        const val ACTION_ADMIN_TOTP_ENABLE = "admin.totp.enable"
        const val ACTION_ADMIN_TOTP_DISABLE = "admin.totp.disable"
        const val EVENT_GRANT = "grant"
        const val EVENT_REVOKE = "revoke"
        const val MAX_PLAN_NAME = 60
        const val MAX_ANNOUNCEMENT_TITLE = 200
        const val MAX_ANNOUNCEMENT_CONTENT = 20_000
        const val MAX_TEMPLATE_SUBJECT = 200
        const val MAX_TEMPLATE_BODY = 50_000
        private val CODE_PATTERN = Regex("[a-z0-9][a-z0-9_-]{0,31}")
        private val CODE_TEMPLATE_CODES = setOf("register", "login", "reset", "bind")
        private val STATUSES = setOf("active", "disabled")

        /** 未在后台配置过时展示的内置邮件模板；验证码模板用 {code}，免费存储提醒用 {days}/{tracks}/{size}。 */
        val DEFAULT_EMAIL_TEMPLATES: List<EmailTemplate> = listOf(
            EmailTemplate(
                code = "register",
                subject = "Star Music 注册验证码",
                textBody = "你的 Star Music 注册验证码是：{code}\n\n10 分钟内有效。如果不是你本人操作，请忽略这封邮件。",
                htmlBody = "<div style=\"font-family:sans-serif;line-height:1.6\"><p>你的 Star Music 注册验证码是：</p>" +
                    "<p style=\"font-size:28px;letter-spacing:6px;font-weight:600\">{code}</p>" +
                    "<p>10 分钟内有效。如果不是你本人操作，请忽略这封邮件。</p></div>",
                updatedAt = 0L,
            ),
            EmailTemplate(
                code = "login",
                subject = "Star Music 登录验证码",
                textBody = "你的 Star Music 登录验证码是：{code}\n\n10 分钟内有效。如果不是你本人操作，请忽略这封邮件。",
                htmlBody = "<div style=\"font-family:sans-serif;line-height:1.6\"><p>你的 Star Music 登录验证码是：</p>" +
                    "<p style=\"font-size:28px;letter-spacing:6px;font-weight:600\">{code}</p>" +
                    "<p>10 分钟内有效。如果不是你本人操作，请忽略这封邮件。</p></div>",
                updatedAt = 0L,
            ),
            EmailTemplate(
                code = "reset",
                subject = "Star Music 重置密码验证码",
                textBody = "你的 Star Music 重置密码验证码是：{code}\n\n10 分钟内有效。如果不是你本人操作，请忽略这封邮件。",
                htmlBody = "<div style=\"font-family:sans-serif;line-height:1.6\"><p>你的 Star Music 重置密码验证码是：</p>" +
                    "<p style=\"font-size:28px;letter-spacing:6px;font-weight:600\">{code}</p>" +
                    "<p>10 分钟内有效。如果不是你本人操作，请忽略这封邮件。</p></div>",
                updatedAt = 0L,
            ),
            EmailTemplate(
                code = "bind",
                subject = "Star Music 绑定邮箱验证码",
                textBody = "你的 Star Music 绑定邮箱验证码是：{code}\n\n10 分钟内有效。如果不是你本人操作，请忽略这封邮件。",
                htmlBody = "<div style=\"font-family:sans-serif;line-height:1.6\"><p>你的 Star Music 绑定邮箱验证码是：</p>" +
                    "<p style=\"font-size:28px;letter-spacing:6px;font-weight:600\">{code}</p>" +
                    "<p>10 分钟内有效。如果不是你本人操作，请忽略这封邮件。</p></div>",
                updatedAt = 0L,
            ),
            EmailTemplate(
                code = "free_inactive_30d",
                subject = "Star Music 免费云端存储保留提醒（剩余 {days} 天）",
                textBody = "你好，\n\n你的 Star Music 免费账号已超过 150 天未登录或播放（当前云端存有 {tracks} 首歌曲，占用 {size}）。\n\n" +
                    "按照免费版存储规则，若连续 180 天未活跃，系统将在 {days} 天后自动释放云端音频文件（你的账号和歌单记录会继续保留）。\n\n" +
                    "只需登录任意客户端或播放一首歌曲，即可立即重置计时并完整保留曲库；升级会员后有效期内不受此限制。",
                htmlBody = "<div style=\"font-family:sans-serif;line-height:1.7;color:#222\">" +
                    "<p>你好，</p>" +
                    "<p>你的 Star Music 免费账号已超过 <strong>150 天</strong>未登录或播放（当前云端存有 <strong>{tracks}</strong> 首歌曲，占用 <strong>{size}</strong>）。</p>" +
                    "<p>按照免费版存储规则，若连续 180 天未活跃，系统将在 <strong>{days} 天</strong>后自动释放云端音频文件（你的账号和歌单记录会继续保留）。</p>" +
                    "<p>只需登录任意客户端或播放一首歌曲，即可立即重置计时并完整保留曲库；升级会员后有效期内不受此限制。</p></div>",
                updatedAt = 0L,
            ),
            EmailTemplate(
                code = "free_inactive_7d",
                subject = "【最终提醒】Star Music 免费云端存储将在 {days} 天后释放",
                textBody = "你好，\n\n这是最终提醒：你的 Star Music 免费账号已接近 180 天未活跃（当前云端存有 {tracks} 首歌曲，占用 {size}）。\n\n" +
                    "如未在未来 {days} 天内登录任意客户端，系统将自动释放云端音频文件（账号本身及歌单名称/曲目名称记录会保留）。\n\n" +
                    "现在登录一次即可立即保留全部云端音频文件。",
                htmlBody = "<div style=\"font-family:sans-serif;line-height:1.7;color:#222\">" +
                    "<p>你好，</p>" +
                    "<p><strong>这是最终提醒</strong>：你的 Star Music 免费账号已接近 <strong>180 天</strong>未活跃（当前云端存有 <strong>{tracks}</strong> 首歌曲，占用 <strong>{size}</strong>）。</p>" +
                    "<p>如未在未来 <strong>{days} 天</strong>内登录任意客户端，系统将自动释放云端音频文件（账号本身及歌单记录会保留）。</p>" +
                    "<p>现在登录一次即可立即保留全部云端音频文件。</p></div>",
                updatedAt = 0L,
            ),
        )
    }
}

/** 账号状态常量。 */
object UserStatus {
    const val ACTIVE = "active"
    const val DISABLED = "disabled"
}

/** 内存实现：测试与本地联调用。 */
class InMemoryAdminRepository(
    private val users: MutableMap<String, AdminUserRow> = mutableMapOf(),
    private val usage: MutableMap<String, MutableList<UsageRow>> = mutableMapOf(),
    private val subscriptions: MutableMap<String, Subscription> = mutableMapOf(),
    private val sessionRows: MutableList<AdminSessionRow> = mutableListOf(),
) : AdminRepository {

    private val deviceMap = mutableMapOf<String, MutableList<AdminDeviceRow>>()
    private val eventRows = mutableListOf<SubscriptionEvent>()

    fun putUser(row: AdminUserRow) {
        users[row.id] = row
    }

    fun setUsage(userId: String, rows: List<UsageRow>) {
        usage[userId] = rows.toMutableList()
    }

    fun addSession(userId: String, row: AdminSessionRow) {
        sessionRows += row
        sessionOwners[row.id] = userId
    }

    fun addDevice(userId: String, row: AdminDeviceRow) {
        deviceMap.getOrPut(userId) { mutableListOf() } += row
    }

    private val sessionOwners = mutableMapOf<String, String>()

    override suspend fun usersPage(
        after: String?,
        query: String?,
        limit: Int,
        filter: AdminUserFilter,
    ): List<AdminUserRow> =
        matchingUsers(query, filter)
            .filter { after == null || it.id > after }
            .sortedBy { it.id }
            .take(limit)
            .toList()

    private fun matchingUsers(query: String?, filter: AdminUserFilter) =
        users.values.asSequence()
            .filter { query == null || it.email.contains(query, ignoreCase = true) }
            .filter { filter.status == null || it.status == filter.status }
            .filter { row ->
                filter.plan == null || row.effectivePlan(filter.now) == filter.plan
            }
            .filter { row ->
                filter.expiringDays == null ||
                    (row.planExpiresAt != null &&
                        row.planExpiresAt > filter.now &&
                        row.planExpiresAt <= filter.now + filter.expiringDays * AdminService.MILLIS_PER_DAY)
            }
            .filter { row ->
                filter.expired == null ||
                    ((row.planExpiresAt != null && row.planExpiresAt <= filter.now) == filter.expired)
            }

    override suspend fun user(id: String): AdminUserRow? = users[id]

    override suspend fun putSubscription(subscription: Subscription) {
        val row = users[subscription.userId] ?: return
        users[subscription.userId] = row.copy(
            plan = subscription.plan,
            planStartedAt = subscription.startedAt,
            planExpiresAt = subscription.expiresAt,
            planSource = subscription.source,
        )
        subscriptions[subscription.userId] = subscription
    }

    /** 测试用：直接读回订阅快照。 */
    fun subscriptionOf(userId: String): Subscription? = subscriptions[userId]

    override suspend fun deleteSubscription(userId: String) {
        val row = users[userId] ?: return
        users[userId] = row.copy(plan = null, planStartedAt = null, planExpiresAt = null, planSource = null)
        subscriptions.remove(userId)
    }

    override suspend fun setQuotaBytes(userId: String, quotaBytes: Long): Boolean {
        val row = users[userId] ?: return false
        users[userId] = row.copy(quotaBytes = quotaBytes)
        return true
    }

    override suspend fun setStatus(userId: String, status: String): Boolean {
        val row = users[userId] ?: return false
        users[userId] = row.copy(status = status)
        return true
    }

    override suspend fun usage(userId: String, fromDay: String, toDay: String): List<UsageRow> =
        usage[userId].orEmpty().filter { it.day in fromDay..toDay }.sortedBy { it.day }

    override suspend fun userCount(filter: AdminUserFilter, query: String?): Int =
        matchingUsers(query, filter).count()

    override suspend fun sessions(userId: String): List<AdminSessionRow> =
        sessionRows.filter { sessionOwners[it.id] == userId }

    override suspend fun revokeSession(userId: String, sessionId: String, now: Long): Boolean {
        val index = sessionRows.indexOfFirst { it.id == sessionId && sessionOwners[it.id] == userId && it.revokedAt == null }
        if (index < 0) return false
        sessionRows[index] = sessionRows[index].copy(revokedAt = now)
        return true
    }

    override suspend fun revokeAllSessions(userId: String, now: Long): Int {
        var count = 0
        for (index in sessionRows.indices) {
            val row = sessionRows[index]
            if (sessionOwners[row.id] == userId && row.revokedAt == null) {
                sessionRows[index] = row.copy(revokedAt = now)
                count++
            }
        }
        return count
    }

    override suspend fun devices(userId: String): List<AdminDeviceRow> = deviceMap[userId].orEmpty().toList()

    override suspend fun subscriptionHistory(userId: String): List<SubscriptionEvent> =
        eventRows.filter { it.userId == userId }.sortedByDescending { it.id }

    override suspend fun appendSubscriptionEvent(event: SubscriptionEvent) {
        eventRows += event.copy(id = eventRows.size + 1L)
    }

    override suspend fun subscriptionsByPlanCount(code: String): Int =
        subscriptions.values.count { it.plan == code }

    fun eventsOf(userId: String): List<SubscriptionEvent> = eventRows.filter { it.userId == userId }

}

class InMemoryAuditRepository(
    private val entries: MutableList<AdminAuditEntry> = mutableListOf(),
) : AuditRepository {

    override suspend fun append(
        adminId: String,
        action: String,
        target: String?,
        detail: String?,
        now: Long,
    ) {
        entries += AdminAuditEntry(
            id = entries.size.toLong() + 1,
            adminId = adminId,
            action = action,
            target = target,
            detail = detail,
            createdAt = now,
        )
    }

    override suspend fun page(filter: AuditFilter, limit: Int, offset: Int): List<AdminAuditEntry> =
        entries
            .filter { filter.adminId == null || it.adminId == filter.adminId }
            .filter { filter.action == null || it.action == filter.action }
            .filter { filter.target == null || it.target == filter.target }
            .filter { filter.from == null || it.createdAt >= filter.from }
            .filter { filter.to == null || it.createdAt <= filter.to }
            .sortedByDescending { it.id }
            .drop(offset)
            .take(limit)

    override suspend fun count(filter: AuditFilter): Int =
        entries
            .filter { filter.adminId == null || it.adminId == filter.adminId }
            .filter { filter.action == null || it.action == filter.action }
            .filter { filter.target == null || it.target == filter.target }
            .filter { filter.from == null || it.createdAt >= filter.from }
            .filter { filter.to == null || it.createdAt <= filter.to }
            .size

    fun all(): List<AdminAuditEntry> = entries.toList()
}
