@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.EmailTemplateRepository
import com.zxhhyj.starmusic.maintenance.FreeCleanupReminderKind
import com.zxhhyj.starmusic.maintenance.FreeInactiveCandidate
import com.zxhhyj.starmusic.maintenance.FreeInactiveNotifier
import com.zxhhyj.starmusic.maintenance.FreeInactiveRepository
import com.zxhhyj.starmusic.maintenance.PurgedTrack
import com.zxhhyj.starmusic.notify.TencentSesEmailClient
import com.zxhhyj.storm.database.ReadWriteDatabase
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL

/**
 * 免费层长期未活跃存储清理的 PostgreSQL 实现。
 *
 * 活跃时间取自真实用户行为（注册、会话刷新、设备活跃、播放上报、上传曲目），
 * 不依赖 `t_user.updated_at`（后台对账会改写它）。
 * 任何存在订阅记录、已支付订单或开通历史的用户一律排除在候选集之外。
 */
class PgFreeInactiveRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : FreeInactiveRepository {

    override suspend fun resetReactivated(now: Long, inactiveThresholdMillis: Long): Int {
        val cutoff = now - inactiveThresholdMillis
        return db.execSQL(
            """
            DELETE FROM t_free_storage_notice n
             WHERE n.released_at IS NULL
               AND (
                   NOT EXISTS (SELECT 1 FROM t_user u WHERE u.id = n.user_id)
                   OR EXISTS (SELECT 1 FROM t_subscription s WHERE s.user_id = n.user_id)
                   OR EXISTS (SELECT 1 FROM t_order o WHERE o.user_id = n.user_id AND o.status = 'paid')
                   OR EXISTS (SELECT 1 FROM t_subscription_event se WHERE se.user_id = n.user_id AND se.action = 'grant')
                   OR NOT EXISTS (SELECT 1 FROM t_track t WHERE t.user_id = n.user_id AND t.deleted_at IS NULL)
                   OR (
                       SELECT $LAST_ACTIVE_SQL
                         FROM t_user u
                        WHERE u.id = n.user_id
                   ) > LEAST(n.activity_anchor_at, ?)
               )
            """.trimIndent(),
            listOf(cutoff),
        ).toInt()
    }

    override suspend fun candidates(inactiveBefore: Long, now: Long, limit: Int): List<FreeInactiveCandidate> =
        postgres.fetchSql(
            """
            SELECT c.user_id, c.email, c.last_active_at, c.used_bytes, c.track_count,
                   n.activity_anchor_at, n.notice_30d_sent_at, n.notice_7d_sent_at
              FROM (
                  SELECT u.id AS user_id,
                         COALESCE((
                             SELECT i.value FROM t_identity i
                              WHERE i.user_id = u.id AND i.kind = 'email'
                              ORDER BY i.is_primary DESC, i.created_at ASC
                              LIMIT 1
                         ), '') AS email,
                         $LAST_ACTIVE_SQL AS last_active_at,
                         u.used_bytes,
                         (SELECT COUNT(*) FROM t_track t WHERE t.user_id = u.id AND t.deleted_at IS NULL) AS track_count
                    FROM t_user u
                   WHERE u.pending_bytes = 0
                     AND u.used_bytes > 0
                     AND NOT EXISTS (SELECT 1 FROM t_subscription s WHERE s.user_id = u.id)
                     AND NOT EXISTS (SELECT 1 FROM t_order o WHERE o.user_id = u.id AND o.status = 'paid')
                     AND NOT EXISTS (SELECT 1 FROM t_subscription_event se WHERE se.user_id = u.id AND se.action = 'grant')
              ) c
              LEFT JOIN t_free_storage_notice n ON n.user_id = c.user_id
             WHERE c.email <> ''
               AND c.track_count > 0
               AND c.last_active_at <= ?
             ORDER BY c.last_active_at ASC, c.user_id ASC
             LIMIT ?
            """.trimIndent(),
            listOf(inactiveBefore, limit),
        ).map { row ->
            FreeInactiveCandidate(
                userId = row.adminString("user_id"),
                email = row.adminString("email"),
                lastActiveAt = row.adminLong("last_active_at"),
                usedBytes = row.adminLong("used_bytes"),
                trackCount = row.adminInt("track_count"),
                activityAnchorAt = row.adminLongOrNull("activity_anchor_at"),
                notice30dSentAt = row.adminLongOrNull("notice_30d_sent_at"),
                notice7dSentAt = row.adminLongOrNull("notice_7d_sent_at"),
            )
        }

    override suspend fun markNotice30dSent(userId: String, activityAnchorAt: Long, sentAt: Long) {
        db.execSQL(
            """
            INSERT INTO t_free_storage_notice (
                user_id, activity_anchor_at, notice_30d_sent_at, notice_7d_sent_at, released_at, updated_at
            )
            VALUES (?, ?, ?, NULL, NULL, ?)
            ON CONFLICT (user_id) DO UPDATE
               SET activity_anchor_at = EXCLUDED.activity_anchor_at,
                   notice_30d_sent_at = EXCLUDED.notice_30d_sent_at,
                   notice_7d_sent_at = NULL,
                   released_at = NULL,
                   updated_at = EXCLUDED.updated_at
            """.trimIndent(),
            listOf(userId, activityAnchorAt, sentAt, sentAt),
        )
    }

    override suspend fun markNotice7dSent(userId: String, activityAnchorAt: Long, sentAt: Long) {
        db.execSQL(
            """
            UPDATE t_free_storage_notice
               SET notice_7d_sent_at = ?, updated_at = ?
             WHERE user_id = ? AND activity_anchor_at = ?
            """.trimIndent(),
            listOf(sentAt, sentAt, userId, activityAnchorAt),
        )
    }

    override suspend fun userActiveTracks(userId: String): List<PurgedTrack> =
        postgres.fetchSql(
            """
            SELECT id, object_key, preview_key, cover_key
              FROM t_track
             WHERE user_id = ? AND deleted_at IS NULL
             ORDER BY created_at ASC, id ASC
            """.trimIndent(),
            listOf(userId),
        ).map { row ->
            PurgedTrack(
                id = row.adminString("id"),
                objectKeys = listOfNotNull(
                    row.adminStringOrNull("object_key"),
                    row.adminStringOrNull("preview_key"),
                    row.adminStringOrNull("cover_key"),
                ),
            )
        }

    override suspend fun isStillEligibleForRelease(userId: String, inactiveBefore: Long, now: Long): Boolean {
        val rows = postgres.fetchSql(
            """
            SELECT 1 AS ok
              FROM t_user u
             WHERE u.id = ?
               AND u.pending_bytes = 0
               AND u.used_bytes > 0
               AND NOT EXISTS (SELECT 1 FROM t_subscription s WHERE s.user_id = u.id)
               AND NOT EXISTS (SELECT 1 FROM t_order o WHERE o.user_id = u.id AND o.status = 'paid')
               AND NOT EXISTS (SELECT 1 FROM t_subscription_event se WHERE se.user_id = u.id AND se.action = 'grant')
               AND ($LAST_ACTIVE_SQL) <= ?
            """.trimIndent(),
            listOf(userId, inactiveBefore),
        )
        return rows.isNotEmpty()
    }

    override suspend fun releaseUserTracks(
        userId: String,
        trackIds: List<String>,
        releasedAt: Long,
        fullyReleased: Boolean,
    ): Int {
        if (trackIds.isEmpty()) return 0
        return db.transaction {
            var removed = 0
            for (trackId in trackIds) {
                removed += db.execSQL(
                    "DELETE FROM t_track WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
                    listOf(trackId, userId),
                ).toInt()
            }
            db.execSQL(
                """
                UPDATE t_user
                   SET used_bytes = COALESCE(
                           (SELECT SUM(size_bytes) FROM t_track WHERE user_id = ? AND deleted_at IS NULL),
                           0
                       ),
                       updated_at = GREATEST(updated_at + 1, ?)
                 WHERE id = ?
                """.trimIndent(),
                listOf(userId, releasedAt, userId),
            )
            if (fullyReleased) {
                db.execSQL(
                    "UPDATE t_free_storage_notice SET released_at = ?, updated_at = ? WHERE user_id = ?",
                    listOf(releasedAt, releasedAt, userId),
                )
            }
            removed
        }
    }

    private companion object {
        const val LAST_ACTIVE_SQL = """
            GREATEST(
                u.created_at,
                COALESCE((SELECT MAX(s.last_seen_at) FROM t_session s WHERE s.user_id = u.id), 0),
                COALESCE((SELECT MAX(d.last_seen) FROM t_device d WHERE d.user_id = u.id), 0),
                COALESCE((SELECT MAX(e.played_at) FROM t_play_event e WHERE e.user_id = u.id), 0),
                COALESCE((SELECT MAX(t.created_at) FROM t_track t WHERE t.user_id = u.id), 0)
            )
        """
    }
}

/**
 * 通过 Tencent SES 发送免费存储到期提醒邮件；优先读后台 `t_email_template` 自定义文案，
 * 未配置时退回 [AdminService.DEFAULT_EMAIL_TEMPLATES] 内置文案。
 */
class SesFreeInactiveNotifier(
    private val emailClient: TencentSesEmailClient,
    private val templates: EmailTemplateRepository,
) : FreeInactiveNotifier {

    override suspend fun sendReminder(
        email: String,
        kind: FreeCleanupReminderKind,
        usedBytes: Long,
        trackCount: Int,
    ) {
        val fallback = AdminService.DEFAULT_EMAIL_TEMPLATES.first { it.code == kind.templateCode }
        val template = templates.find(kind.templateCode) ?: fallback
        val sizeText = formatBytesForMail(usedBytes)
        val daysText = kind.daysRemaining.toString()
        val tracksText = trackCount.toString()

        fun render(raw: String): String = raw
            .replace("{days}", daysText)
            .replace("{tracks}", tracksText)
            .replace("{size}", sizeText)

        emailClient.send(
            to = email,
            subject = render(template.subject),
            textBody = render(template.textBody),
            htmlBody = render(template.htmlBody),
        )
    }
}

internal fun formatBytesForMail(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val gib = 1024L * 1024L * 1024L
    val mib = 1024L * 1024L
    val kib = 1024L
    return when {
        bytes >= gib -> "${formatOneDecimal(bytes, gib)} GB"
        bytes >= mib -> "${formatOneDecimal(bytes, mib)} MB"
        bytes >= kib -> "${bytes / kib} KB"
        else -> "$bytes B"
    }
}

private fun formatOneDecimal(value: Long, unit: Long): String {
    if (unit <= 0L) return "0"
    val tenths = (value * 10L + unit / 2L) / unit
    val whole = tenths / 10L
    val frac = tenths % 10L
    return if (frac == 0L) "$whole" else "$whole.$frac"
}
