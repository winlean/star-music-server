@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.AdminContentRepository
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.AdminMediaNodeRow
import com.zxhhyj.starmusic.library.AdminOpsRepository
import com.zxhhyj.starmusic.library.AdminOpsRun
import com.zxhhyj.starmusic.library.AdminOpsRunner
import com.zxhhyj.starmusic.library.AdminOrphanRow
import com.zxhhyj.starmusic.library.AdminOverview
import com.zxhhyj.starmusic.library.AdminPlayEventRow
import com.zxhhyj.starmusic.library.AdminPlaylistRow
import com.zxhhyj.starmusic.library.AdminPendingUploadRow
import com.zxhhyj.starmusic.library.AdminTrackRow
import com.zxhhyj.starmusic.library.Announcement
import com.zxhhyj.starmusic.library.AnnouncementRepository
import com.zxhhyj.starmusic.library.EmailTemplate
import com.zxhhyj.starmusic.library.EmailTemplateRepository
import com.zxhhyj.starmusic.maintenance.FreeInactiveCleanupService
import com.zxhhyj.starmusic.maintenance.MaintenanceService
import com.zxhhyj.starmusic.maintenance.ObjectGcRepository
import com.zxhhyj.starmusic.maintenance.ReconcileService
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import kotlin.coroutines.cancellation.CancellationException
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL

/** 后台内容管理：跨用户查看/检索曲目、歌单、播放记录，并支持下架/恢复曲目。 */
class PgAdminContentRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : AdminContentRepository {

    override suspend fun tracks(
        query: String?,
        userId: String?,
        includeDeleted: Boolean,
        limit: Int,
        offset: Int,
    ): Pair<List<AdminTrackRow>, Int> {
        val (where, args) = trackWhere(query, userId, includeDeleted)
        val rows = postgres.fetchSql(
            """
            SELECT t.id, t.user_id,
                   COALESCE((SELECT i.value FROM t_identity i
                              WHERE i.user_id = t.user_id AND i.kind = 'email'
                              ORDER BY i.is_primary DESC, i.created_at ASC LIMIT 1), '') AS user_email,
                   t.title, t.artist, t.album, t.duration_ms, t.size_bytes, t.mime,
                   t.created_at, t.deleted_at, t.cover_key
              FROM t_track t
              $where
             ORDER BY t.created_at DESC, t.id DESC
             LIMIT ? OFFSET ?
            """.trimIndent(),
            args + limit + offset,
        ).map {
            AdminTrackRow(
                id = it.adminString("id"),
                userId = it.adminString("user_id"),
                userEmail = it.adminString("user_email"),
                title = it.adminStringOrNull("title"),
                artist = it.adminStringOrNull("artist"),
                album = it.adminStringOrNull("album"),
                durationMs = it.adminIntOrNull("duration_ms"),
                sizeBytes = it.adminLong("size_bytes"),
                mime = it.adminString("mime"),
                createdAt = it.adminLong("created_at"),
                deletedAt = it.adminLongOrNull("deleted_at"),
                coverKey = it.adminStringOrNull("cover_key"),
            )
        }
        val total = postgres.fetchSql(
            "SELECT COUNT(*) AS total FROM t_track t $where",
            args,
        ).firstOrNull()?.adminLong("total")?.toInt() ?: 0
        return rows to total
    }

    private fun trackWhere(query: String?, userId: String?, includeDeleted: Boolean): Pair<String, List<Any>> {
        val clauses = mutableListOf("1 = 1")
        val args = mutableListOf<Any>()
        if (!includeDeleted) clauses += "t.deleted_at IS NULL"
        if (!userId.isNullOrBlank()) {
            clauses += "t.user_id = ?"
            args += userId
        }
        if (!query.isNullOrBlank()) {
            val pattern = "%${query.trim()}%"
            clauses += "(COALESCE(t.title, '') ILIKE ? OR COALESCE(t.artist, '') ILIKE ? OR " +
                "COALESCE(t.album, '') ILIKE ? OR t.id ILIKE ? OR " +
                "COALESCE((SELECT i.value FROM t_identity i WHERE i.user_id = t.user_id AND i.kind = 'email' LIMIT 1), '') ILIKE ?)"
            repeat(5) { args += pattern }
        }
        return "WHERE " + clauses.joinToString(" AND ") to args
    }

    override suspend fun setTrackDeleted(id: String, deletedAt: Long?): Boolean =
        if (deletedAt == null) {
            db.execSQL(
                "UPDATE t_track SET deleted_at = NULL WHERE id = ? AND deleted_at IS NOT NULL",
                listOf(id),
            ) > 0
        } else {
            db.execSQL(
                "UPDATE t_track SET deleted_at = ? WHERE id = ? AND deleted_at IS NULL",
                listOf(deletedAt, id),
            ) > 0
        }

    override suspend fun playlists(
        query: String?,
        userId: String?,
        limit: Int,
        offset: Int,
    ): Pair<List<AdminPlaylistRow>, Int> {
        val clauses = mutableListOf("1 = 1")
        val args = mutableListOf<Any>()
        if (!userId.isNullOrBlank()) {
            clauses += "p.user_id = ?"
            args += userId
        }
        if (!query.isNullOrBlank()) {
            val pattern = "%${query.trim()}%"
            clauses += "(p.name ILIKE ? OR COALESCE((SELECT i.value FROM t_identity i WHERE i.user_id = p.user_id AND i.kind = 'email' LIMIT 1), '') ILIKE ?)"
            args += pattern
            args += pattern
        }
        val where = "WHERE " + clauses.joinToString(" AND ")
        val rows = postgres.fetchSql(
            """
            SELECT p.id, p.user_id,
                   COALESCE((SELECT i.value FROM t_identity i
                              WHERE i.user_id = p.user_id AND i.kind = 'email'
                              ORDER BY i.is_primary DESC, i.created_at ASC LIMIT 1), '') AS user_email,
                   p.name, p.created_at, p.updated_at,
                   (SELECT COUNT(*) FROM t_playlist_track pt WHERE pt.playlist_id = p.id) AS track_count
              FROM t_playlist p
              $where
             ORDER BY p.created_at DESC, p.id DESC
             LIMIT ? OFFSET ?
            """.trimIndent(),
            args + limit + offset,
        ).map {
            AdminPlaylistRow(
                id = it.adminString("id"),
                userId = it.adminString("user_id"),
                userEmail = it.adminString("user_email"),
                name = it.adminString("name"),
                createdAt = it.adminLong("created_at"),
                updatedAt = it.adminLong("updated_at"),
                trackCount = it.adminInt("track_count"),
            )
        }
        val total = postgres.fetchSql("SELECT COUNT(*) AS total FROM t_playlist p $where", args)
            .firstOrNull()?.adminLong("total")?.toInt() ?: 0
        return rows to total
    }

    override suspend fun plays(
        query: String?,
        userId: String?,
        limit: Int,
        offset: Int,
    ): Pair<List<AdminPlayEventRow>, Int> {
        val clauses = mutableListOf("1 = 1")
        val args = mutableListOf<Any>()
        if (!userId.isNullOrBlank()) {
            clauses += "e.user_id = ?"
            args += userId
        }
        if (!query.isNullOrBlank()) {
            val pattern = "%${query.trim()}%"
            clauses += "(COALESCE(tr.title, '') ILIKE ? OR COALESCE((SELECT i.value FROM t_identity i WHERE i.user_id = e.user_id AND i.kind = 'email' LIMIT 1), '') ILIKE ?)"
            args += pattern
            args += pattern
        }
        val where = "WHERE " + clauses.joinToString(" AND ")
        val rows = postgres.fetchSql(
            """
            SELECT e.id, e.user_id,
                   COALESCE((SELECT i.value FROM t_identity i
                              WHERE i.user_id = e.user_id AND i.kind = 'email'
                              ORDER BY i.is_primary DESC, i.created_at ASC LIMIT 1), '') AS user_email,
                   e.track_id, tr.title AS track_title, e.played_at, e.position_ms, e.completed
              FROM t_play_event e
              LEFT JOIN t_track tr ON tr.id = e.track_id
              $where
             ORDER BY e.played_at DESC, e.id DESC
             LIMIT ? OFFSET ?
            """.trimIndent(),
            args + limit + offset,
        ).map {
            AdminPlayEventRow(
                id = it.adminString("id"),
                userId = it.adminString("user_id"),
                userEmail = it.adminString("user_email"),
                trackId = it.adminString("track_id"),
                trackTitle = it.adminStringOrNull("track_title"),
                playedAt = it.adminLong("played_at"),
                positionMs = it.adminInt("position_ms"),
                completed = it.adminBool("completed"),
            )
        }
        val total = postgres.fetchSql(
            "SELECT COUNT(*) AS total FROM t_play_event e LEFT JOIN t_track tr ON tr.id = e.track_id $where",
            args,
        ).firstOrNull()?.adminLong("total")?.toInt() ?: 0
        return rows to total
    }
}

/** 后台运维观测：全站统计、媒体节点、待回收对象、超时上传与任务运行记录。 */
class PgAdminOpsRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : AdminOpsRepository {

    private suspend fun scalar(sql: String, args: List<Any> = emptyList()): Long =
        postgres.fetchSql(sql, args).firstOrNull()?.let { row ->
            if (row.size == 0) 0L else row.get(0).let { if (it.isNull()) 0L else it.asLong() }
        } ?: 0L

    override suspend fun overview(
        now: Long,
        today: String,
        sinceDay: String,
        expiringBefore: Long,
    ): AdminOverview {
        val dayStart = now - (now % AdminService.MILLIS_PER_DAY)
        val usersTotal = scalar("SELECT COUNT(*) FROM t_user")
        val usersActive = scalar("SELECT COUNT(*) FROM t_user WHERE status = 'active'")
        val usersDisabled = scalar("SELECT COUNT(*) FROM t_user WHERE status = 'disabled'")
        val tracksTotal = scalar("SELECT COUNT(*) FROM t_track WHERE deleted_at IS NULL")
        val tracksDeleted = scalar("SELECT COUNT(*) FROM t_track WHERE deleted_at IS NOT NULL")
        val storageUsed = scalar("SELECT COALESCE(SUM(used_bytes + pending_bytes), 0) FROM t_user")
        val todayOut = scalar("SELECT COALESCE(SUM(bytes_out), 0) FROM t_usage_daily WHERE day = CAST(? AS DATE)", listOf(today))
        val todayIn = scalar("SELECT COALESCE(SUM(bytes_in), 0) FROM t_usage_daily WHERE day = CAST(? AS DATE)", listOf(today))
        val monthOut = scalar("SELECT COALESCE(SUM(bytes_out), 0) FROM t_usage_daily WHERE day >= CAST(? AS DATE)", listOf(sinceDay))
        val monthIn = scalar("SELECT COALESCE(SUM(bytes_in), 0) FROM t_usage_daily WHERE day >= CAST(? AS DATE)", listOf(sinceDay))
        val uploadsPending = scalar("SELECT COUNT(*) FROM t_upload WHERE status = 'pending'")
        val gcPending = scalar("SELECT COUNT(*) FROM t_object_gc")
        val nodesTotal = scalar("SELECT COUNT(*) FROM t_media_node")
        val nodesOnline = scalar("SELECT COUNT(*) FROM t_media_node WHERE lease_until > ?", listOf(now))
        val subsActive = scalar("SELECT COUNT(*) FROM t_subscription WHERE expires_at > ?", listOf(now))
        val subsExpiring = scalar(
            "SELECT COUNT(*) FROM t_subscription WHERE expires_at > ? AND expires_at <= ?",
            listOf(now, expiringBefore),
        )
        val playsToday = scalar("SELECT COUNT(*) FROM t_play_event WHERE played_at >= ?", listOf(dayStart))
        val playlistsTotal = scalar("SELECT COUNT(*) FROM t_playlist")
        val ordersTotal = scalar("SELECT COUNT(*) FROM t_order")
        val paidOrders = scalar("SELECT COUNT(*) FROM t_order WHERE status = 'paid'")
        return AdminOverview(
            usersTotal = usersTotal.toInt(),
            usersActive = usersActive.toInt(),
            usersDisabled = usersDisabled.toInt(),
            tracksTotal = tracksTotal.toInt(),
            tracksDeleted = tracksDeleted.toInt(),
            storageUsedBytes = storageUsed,
            trafficTodayBytesOut = todayOut,
            trafficTodayBytesIn = todayIn,
            traffic30dBytesOut = monthOut,
            traffic30dBytesIn = monthIn,
            uploadsPending = uploadsPending.toInt(),
            gcPending = gcPending.toInt(),
            nodesTotal = nodesTotal.toInt(),
            nodesOnline = nodesOnline.toInt(),
            subscriptionsActive = subsActive.toInt(),
            subscriptionsExpiringSoon = subsExpiring.toInt(),
            playsToday = playsToday.toInt(),
            playlistsTotal = playlistsTotal.toInt(),
            ordersTotal = ordersTotal.toInt(),
            paidOrdersTotal = paidOrders.toInt(),
        )
    }

    override suspend fun nodes(): List<AdminMediaNodeRow> =
        postgres.fetchSql(
            """
            SELECT id, origin, capacity_bytes_per_second, lease_until, active_uploads, active_streams,
                   upload_bytes_per_second, download_bytes_per_second, reserved_uploads, reserved_streams
              FROM t_media_node
             ORDER BY origin ASC
            """.trimIndent(),
            emptyList(),
        ).map {
            AdminMediaNodeRow(
                id = it.adminString("id"),
                origin = it.adminString("origin"),
                capacityBytesPerSecond = it.adminLong("capacity_bytes_per_second"),
                leaseUntil = it.adminLong("lease_until"),
                activeUploads = it.adminInt("active_uploads"),
                activeStreams = it.adminInt("active_streams"),
                uploadBytesPerSecond = it.adminLong("upload_bytes_per_second"),
                downloadBytesPerSecond = it.adminLong("download_bytes_per_second"),
                reservedUploads = it.adminInt("reserved_uploads"),
                reservedStreams = it.adminInt("reserved_streams"),
            )
        }

    override suspend fun orphanObjects(limit: Int): List<AdminOrphanRow> =
        postgres.fetchSql(
            "SELECT object_key, user_id, reason, attempts, created_at FROM t_object_gc ORDER BY created_at ASC LIMIT ?",
            listOf(limit),
        ).map {
            AdminOrphanRow(
                objectKey = it.adminString("object_key"),
                userId = it.adminString("user_id"),
                reason = it.adminString("reason"),
                attempts = it.adminInt("attempts"),
                createdAt = it.adminLong("created_at"),
            )
        }

    override suspend fun pendingUploads(now: Long, limit: Int): List<AdminPendingUploadRow> =
        postgres.fetchSql(
            "SELECT id, user_id, object_key, cover_key, size_bytes, status, expires_at, created_at " +
                "FROM t_upload WHERE status IN ('pending', 'cancelled') ORDER BY expires_at ASC LIMIT ?",
            listOf(limit),
        ).map {
            AdminPendingUploadRow(
                id = it.adminString("id"),
                userId = it.adminString("user_id"),
                objectKey = it.adminString("object_key"),
                coverKey = it.adminStringOrNull("cover_key"),
                sizeBytes = it.adminLong("size_bytes"),
                status = it.adminString("status"),
                expiresAt = it.adminLong("expires_at"),
                createdAt = it.adminLong("created_at"),
            )
        }

    override suspend fun recordRun(
        kind: String,
        status: String,
        summary: String?,
        triggeredBy: String?,
        startedAt: Long,
        finishedAt: Long?,
    ): AdminOpsRun {
        val sql = """
            INSERT INTO t_ops_run (kind, status, summary, triggered_by, started_at, finished_at)
            VALUES (?, ?, NULLIF(?, ''), NULLIF(?, ''), ?, NULLIF(?, -1))
        """.trimIndent()
        val id = db.insertReturningId(
            sql,
            listOf(kind, status, summary ?: "", triggeredBy ?: "", startedAt, finishedAt ?: -1L),
            OpsRunTable,
        ) ?: error("INSERT INTO t_ops_run did not return an id")
        return AdminOpsRun(id, kind, status, summary, triggeredBy, startedAt, finishedAt)
    }

    override suspend fun runs(limit: Int): List<AdminOpsRun> =
        postgres.fetchSql(
            "SELECT id, kind, status, summary, triggered_by, started_at, finished_at " +
                "FROM t_ops_run ORDER BY id DESC LIMIT ?",
            listOf(limit),
        ).map {
            AdminOpsRun(
                id = it.adminLong("id"),
                kind = it.adminString("kind"),
                status = it.adminString("status"),
                summary = it.adminStringOrNull("summary"),
                triggeredBy = it.adminStringOrNull("triggered_by"),
                startedAt = it.adminLong("started_at"),
                finishedAt = it.adminLongOrNull("finished_at"),
            )
        }
}

class PgAnnouncementRepository(private val db: ReadWriteDatabase) : AnnouncementRepository {

    private val columns = listOf(
        AnnouncementTable.id, AnnouncementTable.title, AnnouncementTable.content,
        AnnouncementTable.active, AnnouncementTable.publishedAt, AnnouncementTable.expiresAt,
        AnnouncementTable.createdBy, AnnouncementTable.createdAt, AnnouncementTable.updatedAt,
    )

    private fun mapRow(row: com.zxhhyj.storm.dsl.QueryBuilder.ResultSet): Announcement = Announcement(
        id = row[AnnouncementTable.id],
        title = row[AnnouncementTable.title],
        content = row[AnnouncementTable.content],
        active = row[AnnouncementTable.active],
        publishedAt = row.getOrNull(AnnouncementTable.publishedAt),
        expiresAt = row.getOrNull(AnnouncementTable.expiresAt),
        createdBy = row.getOrNull(AnnouncementTable.createdBy),
        createdAt = row[AnnouncementTable.createdAt],
        updatedAt = row[AnnouncementTable.updatedAt],
    )

    override suspend fun list(): List<Announcement> =
        db.form(AnnouncementTable)
            .select(*columns.toTypedArray())
            .orderBy(AnnouncementTable.createdAt, com.zxhhyj.storm.dsl.SortOrder.DESC)
            .toList()
            .map { mapRow(it) }

    override suspend fun visible(now: Long): List<Announcement> =
        list().filter { it.visible(now) }

    override suspend fun find(id: String): Announcement? =
        db.form(AnnouncementTable)
            .select(*columns.toTypedArray())
            .where { AnnouncementTable.id eq id }
            .firstOrNull()
            ?.let { mapRow(it) }

    override suspend fun create(announcement: Announcement): Announcement {
        db.insert(AnnouncementTable) {
            this[AnnouncementTable.id] = announcement.id
            this[AnnouncementTable.title] = announcement.title
            this[AnnouncementTable.content] = announcement.content
            this[AnnouncementTable.active] = announcement.active
            announcement.publishedAt?.let { this[AnnouncementTable.publishedAt] = it }
            announcement.expiresAt?.let { this[AnnouncementTable.expiresAt] = it }
            announcement.createdBy?.let { this[AnnouncementTable.createdBy] = it }
            this[AnnouncementTable.createdAt] = announcement.createdAt
            this[AnnouncementTable.updatedAt] = announcement.updatedAt
        }
        return announcement
    }

    override suspend fun update(announcement: Announcement): Boolean =
        db.execSQL(
            """
            UPDATE t_announcement
               SET title = ?, content = ?, active = ?, published_at = NULLIF(?, -1),
                   expires_at = NULLIF(?, -1), updated_at = ?
             WHERE id = ?
            """.trimIndent(),
            listOf(
                announcement.title,
                announcement.content,
                announcement.active,
                announcement.publishedAt ?: -1L,
                announcement.expiresAt ?: -1L,
                announcement.updatedAt,
                announcement.id,
            ),
        ) > 0

    override suspend fun delete(id: String): Boolean =
        db.execSQL("DELETE FROM t_announcement WHERE id = ?", listOf(id)) > 0
}

class PgEmailTemplateRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : EmailTemplateRepository {

    override suspend fun list(): List<EmailTemplate> =
        postgres.fetchSql(
            "SELECT code, subject, text_body, html_body, updated_at FROM t_email_template ORDER BY code ASC",
            emptyList(),
        ).map { it.toTemplate() }

    override suspend fun find(code: String): EmailTemplate? =
        postgres.fetchSql(
            "SELECT code, subject, text_body, html_body, updated_at FROM t_email_template WHERE code = ?",
            listOf(code),
        ).firstOrNull()?.toTemplate()

    private fun ResultSet.Row.toTemplate() = EmailTemplate(
        code = adminString("code"),
        subject = adminString("subject"),
        textBody = adminString("text_body"),
        htmlBody = adminString("html_body"),
        updatedAt = adminLong("updated_at"),
    )

    override suspend fun upsert(template: EmailTemplate): Boolean {
        db.execSQL(
            """
            INSERT INTO t_email_template (code, subject, text_body, html_body, updated_at)
            VALUES (?, ?, ?, ?, ?)
            ON CONFLICT (code) DO UPDATE
               SET subject = EXCLUDED.subject,
                   text_body = EXCLUDED.text_body,
                   html_body = EXCLUDED.html_body,
                   updated_at = EXCLUDED.updated_at
            """.trimIndent(),
            listOf(template.code, template.subject, template.textBody, template.htmlBody, template.updatedAt),
        )
        return true
    }
}

/**
 * 把后台手动触发的维护任务接到 worker 使用的同一套服务上。
 *
 * 只有对象存储配置齐全时才会装配它（否则清理会把"对象还在"的数据库行删掉，对账会把用量刷成零）。
 */
class PgAdminOpsRunner(
    private val maintenance: MaintenanceService,
    private val reconcile: ReconcileService,
    private val repository: AdminOpsRepository,
    private val gc: ObjectGcRepository,
    private val freeInactive: FreeInactiveCleanupService? = null,
) : AdminOpsRunner {

    override suspend fun run(kind: String, adminId: String, now: Long): AdminOpsRun {
        val started = epochMillis()
        var status = "success"
        var summary = ""
        try {
            summary = when (kind) {
                "purge-uploads" -> maintenance.purgeStaleUploads(now).toString()
                "purge-tracks" -> maintenance.purgeDeletedTracks(now).toString()
                "purge-gc" -> maintenance.purgeOrphanObjects(gc).toString()
                "reconcile" -> reconcile.reconcileAll().toString()
                "free-inactive-cleanup" -> (freeInactive ?: error("free inactive cleanup requires COS and SES"))
                    .sweep(now).toString()
                else -> error("unknown ops kind: $kind")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            status = "failed"
            summary = e.message ?: e::class.simpleName ?: "error"
        }
        return repository.recordRun(
            kind = kind,
            status = status,
            summary = summary.take(2000),
            triggeredBy = adminId,
            startedAt = started,
            finishedAt = epochMillis(),
        )
    }
}
