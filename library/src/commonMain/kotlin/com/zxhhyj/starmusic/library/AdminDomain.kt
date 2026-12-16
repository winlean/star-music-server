package com.zxhhyj.starmusic.library

/**
 * 用户列表筛选。所有条件同时满足；null 表示不过滤。
 *
 * `plan` 按"有效套餐"匹配：订阅过期的用户按 free 处理；
 * `expiringDays` 只看仍有效、且将在 N 天内到期的订阅。
 */
data class AdminUserFilter(
    val status: String? = null,
    val plan: String? = null,
    val expiringDays: Int? = null,
    val expired: Boolean? = null,
    /** 计算"有效套餐/是否到期"的当前时间；由服务层填入。 */
    val now: Long = 0L,
)

data class AdminSessionRow(
    val id: String,
    val deviceId: String,
    val userAgent: String?,
    val expiresAt: Long,
    val lastSeenAt: Long,
    val createdAt: Long,
    val revokedAt: Long?,
) {
    fun active(now: Long): Boolean = revokedAt == null && expiresAt > now
}

data class AdminDeviceRow(
    val id: String,
    val name: String?,
    val lastSeen: Long,
    val createdAt: Long,
)

/** 订阅变更记录（`t_subscription_event`）。每次开通/续期/收回都追加一条，不覆盖历史。 */
data class SubscriptionEvent(
    val id: Long = 0,
    val userId: String,
    val action: String,
    val plan: String? = null,
    val days: Int? = null,
    val startedAt: Long? = null,
    val expiresAt: Long? = null,
    val source: String? = null,
    val adminId: String? = null,
    val detail: String? = null,
    val createdAt: Long,
)

// ---------------------------------------------------------------- 内容管理

data class AdminTrackRow(
    val id: String,
    val userId: String,
    val userEmail: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMs: Int?,
    val sizeBytes: Long,
    val mime: String,
    val createdAt: Long,
    val deletedAt: Long?,
    val coverKey: String?,
)

data class AdminPlaylistRow(
    val id: String,
    val userId: String,
    val userEmail: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    val trackCount: Int,
)

data class AdminPlayEventRow(
    val id: String,
    val userId: String,
    val userEmail: String,
    val trackId: String,
    val trackTitle: String?,
    val playedAt: Long,
    val positionMs: Int,
    val completed: Boolean,
)

interface AdminContentRepository {
    suspend fun tracks(
        query: String?,
        userId: String?,
        includeDeleted: Boolean,
        limit: Int,
        offset: Int,
    ): Pair<List<AdminTrackRow>, Int>

    /** `deletedAt = null` 表示恢复；返回是否命中。 */
    suspend fun setTrackDeleted(id: String, deletedAt: Long?): Boolean

    suspend fun playlists(query: String?, userId: String?, limit: Int, offset: Int): Pair<List<AdminPlaylistRow>, Int>

    suspend fun plays(query: String?, userId: String?, limit: Int, offset: Int): Pair<List<AdminPlayEventRow>, Int>
}

// ---------------------------------------------------------------- 运维观测

data class AdminOverview(
    val usersTotal: Int,
    val usersActive: Int,
    val usersDisabled: Int,
    val tracksTotal: Int,
    val tracksDeleted: Int,
    val storageUsedBytes: Long,
    val trafficTodayBytesOut: Long,
    val trafficTodayBytesIn: Long,
    val traffic30dBytesOut: Long,
    val traffic30dBytesIn: Long,
    val uploadsPending: Int,
    val gcPending: Int,
    val nodesTotal: Int,
    val nodesOnline: Int,
    val subscriptionsActive: Int,
    val subscriptionsExpiringSoon: Int,
    val playsToday: Int,
    val playlistsTotal: Int,
    val ordersTotal: Int = 0,
    val paidOrdersTotal: Int = 0,
)

data class AdminOpsRun(
    val id: Long,
    val kind: String,
    val status: String,
    val summary: String?,
    val triggeredBy: String?,
    val startedAt: Long,
    val finishedAt: Long?,
)

data class AdminMediaNodeRow(
    val id: String,
    val origin: String,
    val capacityBytesPerSecond: Long,
    val leaseUntil: Long,
    val activeUploads: Int,
    val activeStreams: Int,
    val uploadBytesPerSecond: Long,
    val downloadBytesPerSecond: Long,
    val reservedUploads: Int,
    val reservedStreams: Int,
) {
    fun online(now: Long): Boolean = leaseUntil > now
}

data class AdminOrphanRow(
    val objectKey: String,
    val userId: String,
    val reason: String,
    val attempts: Int,
    val createdAt: Long,
)

data class AdminPendingUploadRow(
    val id: String,
    val userId: String,
    val objectKey: String,
    val coverKey: String?,
    val sizeBytes: Long,
    val status: String,
    val expiresAt: Long,
    val createdAt: Long,
)

interface AdminOpsRepository {
    suspend fun overview(
        now: Long,
        today: String,
        sinceDay: String,
        expiringBefore: Long,
    ): AdminOverview

    suspend fun nodes(): List<AdminMediaNodeRow>

    suspend fun orphanObjects(limit: Int): List<AdminOrphanRow>

    suspend fun pendingUploads(now: Long, limit: Int): List<AdminPendingUploadRow>

    suspend fun recordRun(
        kind: String,
        status: String,
        summary: String?,
        triggeredBy: String?,
        startedAt: Long,
        finishedAt: Long?,
    ): AdminOpsRun

    suspend fun runs(limit: Int): List<AdminOpsRun>
}

/** 由 server-native 实现：把运维任务（清理/对账）与运维记录仓储接起来。 */
interface AdminOpsRunner {
    suspend fun run(kind: String, adminId: String, now: Long): AdminOpsRun
}

// ---------------------------------------------------------------- 公告与邮件模板

data class Announcement(
    val id: String,
    val title: String,
    val content: String,
    val active: Boolean,
    val publishedAt: Long?,
    val expiresAt: Long?,
    val createdBy: String?,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun visible(now: Long): Boolean =
        active && (expiresAt == null || expiresAt > now) && (publishedAt == null || publishedAt <= now)
}

interface AnnouncementRepository {
    suspend fun list(): List<Announcement>
    suspend fun visible(now: Long): List<Announcement>
    suspend fun find(id: String): Announcement?
    suspend fun create(announcement: Announcement): Announcement
    suspend fun update(announcement: Announcement): Boolean
    suspend fun delete(id: String): Boolean
}

data class EmailTemplate(
    val code: String,
    val subject: String,
    val textBody: String,
    val htmlBody: String,
    val updatedAt: Long,
)

interface EmailTemplateRepository {
    suspend fun list(): List<EmailTemplate>
    suspend fun find(code: String): EmailTemplate?
    suspend fun upsert(template: EmailTemplate): Boolean
}

/** 内存实现：测试与本地联调用。 */
class InMemoryAdminContentRepository(
    private val tracks: MutableList<AdminTrackRow> = mutableListOf(),
    private val playlists: MutableList<AdminPlaylistRow> = mutableListOf(),
    private val plays: MutableList<AdminPlayEventRow> = mutableListOf(),
) : AdminContentRepository {

    fun addTrack(row: AdminTrackRow) { tracks += row }
    fun addPlaylist(row: AdminPlaylistRow) { playlists += row }
    fun addPlay(row: AdminPlayEventRow) { plays += row }

    override suspend fun tracks(
        query: String?,
        userId: String?,
        includeDeleted: Boolean,
        limit: Int,
        offset: Int,
    ): Pair<List<AdminTrackRow>, Int> {
        val filtered = tracks
            .filter { includeDeleted || it.deletedAt == null }
            .filter { userId == null || it.userId == userId }
            .filter {
                query.isNullOrBlank() || listOfNotNull(it.title, it.artist, it.album, it.userEmail, it.id)
                    .any { value -> value.contains(query, ignoreCase = true) }
            }
            .sortedWith(compareByDescending<AdminTrackRow> { it.createdAt }.thenByDescending { it.id })
        return filtered.drop(offset).take(limit) to filtered.size
    }

    override suspend fun setTrackDeleted(id: String, deletedAt: Long?): Boolean {
        val index = tracks.indexOfFirst { it.id == id }
        if (index < 0) return false
        tracks[index] = tracks[index].copy(deletedAt = deletedAt)
        return true
    }

    override suspend fun playlists(query: String?, userId: String?, limit: Int, offset: Int): Pair<List<AdminPlaylistRow>, Int> {
        val filtered = playlists
            .filter { userId == null || it.userId == userId }
            .filter { query.isNullOrBlank() || it.name.contains(query, ignoreCase = true) || it.userEmail.contains(query, ignoreCase = true) }
            .sortedWith(compareByDescending<AdminPlaylistRow> { it.createdAt }.thenByDescending { it.id })
        return filtered.drop(offset).take(limit) to filtered.size
    }

    override suspend fun plays(query: String?, userId: String?, limit: Int, offset: Int): Pair<List<AdminPlayEventRow>, Int> {
        val filtered = plays
            .filter { userId == null || it.userId == userId }
            .filter {
                query.isNullOrBlank() || it.userEmail.contains(query, ignoreCase = true) ||
                    (it.trackTitle?.contains(query, ignoreCase = true) == true)
            }
            .sortedWith(compareByDescending<AdminPlayEventRow> { it.playedAt }.thenByDescending { it.id })
        return filtered.drop(offset).take(limit) to filtered.size
    }
}

class InMemoryAdminOpsRepository(
    private val overviewValue: AdminOverview = AdminOverview(
        usersTotal = 0, usersActive = 0, usersDisabled = 0,
        tracksTotal = 0, tracksDeleted = 0, storageUsedBytes = 0,
        trafficTodayBytesOut = 0, trafficTodayBytesIn = 0,
        traffic30dBytesOut = 0, traffic30dBytesIn = 0,
        uploadsPending = 0, gcPending = 0, nodesTotal = 0, nodesOnline = 0,
        subscriptionsActive = 0, subscriptionsExpiringSoon = 0, playsToday = 0, playlistsTotal = 0,
    ),
    private val nodeRows: MutableList<AdminMediaNodeRow> = mutableListOf(),
    private val orphans: MutableList<AdminOrphanRow> = mutableListOf(),
    private val uploads: MutableList<AdminPendingUploadRow> = mutableListOf(),
    private val runRows: MutableList<AdminOpsRun> = mutableListOf(),
) : AdminOpsRepository {
    var lastOverviewArgs: Pair<String, String>? = null

    fun addNode(row: AdminMediaNodeRow) { nodeRows += row }
    fun addOrphan(row: AdminOrphanRow) { orphans += row }
    fun addUpload(row: AdminPendingUploadRow) { uploads += row }
    fun addRun(run: AdminOpsRun) { runRows += run }

    override suspend fun overview(now: Long, today: String, sinceDay: String, expiringBefore: Long): AdminOverview {
        lastOverviewArgs = today to sinceDay
        return overviewValue
    }

    override suspend fun nodes(): List<AdminMediaNodeRow> = nodeRows.toList()

    override suspend fun orphanObjects(limit: Int): List<AdminOrphanRow> = orphans.take(limit)

    override suspend fun pendingUploads(now: Long, limit: Int): List<AdminPendingUploadRow> = uploads.take(limit)

    override suspend fun recordRun(
        kind: String,
        status: String,
        summary: String?,
        triggeredBy: String?,
        startedAt: Long,
        finishedAt: Long?,
    ): AdminOpsRun {
        val run = AdminOpsRun(runRows.size + 1L, kind, status, summary, triggeredBy, startedAt, finishedAt)
        runRows += run
        return run
    }

    override suspend fun runs(limit: Int): List<AdminOpsRun> = runRows.sortedByDescending { it.id }.take(limit)
}

class InMemoryAnnouncementRepository : AnnouncementRepository {
    private val rows = mutableListOf<Announcement>()

    override suspend fun list(): List<Announcement> = rows.sortedByDescending { it.createdAt }

    override suspend fun visible(now: Long): List<Announcement> =
        rows.filter { it.visible(now) }.sortedByDescending { it.publishedAt ?: it.createdAt }

    override suspend fun find(id: String): Announcement? = rows.firstOrNull { it.id == id }

    override suspend fun create(announcement: Announcement): Announcement {
        rows += announcement
        return announcement
    }

    override suspend fun update(announcement: Announcement): Boolean {
        val index = rows.indexOfFirst { it.id == announcement.id }
        if (index < 0) return false
        rows[index] = announcement
        return true
    }

    override suspend fun delete(id: String): Boolean = rows.removeAll { it.id == id }
}

class InMemoryEmailTemplateRepository : EmailTemplateRepository {
    private val rows = mutableMapOf<String, EmailTemplate>()

    override suspend fun list(): List<EmailTemplate> = rows.values.sortedBy { it.code }

    override suspend fun find(code: String): EmailTemplate? = rows[code]

    override suspend fun upsert(template: EmailTemplate): Boolean {
        rows[template.code] = template
        return true
    }
}
