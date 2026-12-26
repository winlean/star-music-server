@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.Plan
import com.zxhhyj.starmusic.library.PlanRepository
import com.zxhhyj.starmusic.library.Quota
import com.zxhhyj.starmusic.library.QuotaRepository
import com.zxhhyj.starmusic.library.Subscription
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.TrackCursor
import com.zxhhyj.starmusic.library.TrackRepository
import com.zxhhyj.starmusic.library.UsageRow
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.crud.update
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.isNull
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.Statement
import io.github.smyrgeorge.sqlx4k.impl.extensions.asLong
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL
import kotlin.coroutines.cancellation.CancellationException

/**
 * 曲库仓储（PostgreSQL，Storm DSL）。
 *
 * 分页用 `created_at` 游标，而不是 OFFSET：并发写入时 OFFSET 会跳行/重复。
 *
 * **顺序必须是 DESC**：曲库默认"最新的在前"，游标条件 `created_at < cursor` 取的是更旧的一页。
 * 两者方向必须一致——写成 ASC 配 `lt` 的话，第一页给的是最旧的 N 条，第二页又把同样这些行取一遍，
 * 结果是翻页重复、而且新歌永远不出现。`InMemoryTrackRepository`（`library/Repositories.kt`）
 * 的实现就是这个口径，两边必须一致。
 */
class PgTrackRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : TrackRepository {

    private companion object {
        /** 一次搜索最多扫多少条曲目，防止超大库把内存打满。 */
        const val SEARCH_SCAN_LIMIT = 20_000
        const val SEARCH_PAGE_SIZE = 200
    }


    override suspend fun page(userId: String, cursor: TrackCursor?, limit: Int): List<Track> {
        // 复合游标 `(created_at, id)` 必须用参数化 SQL：Storm DSL 的 Column 只对 Number
        // 提供 `<` / `>`，字符串比较（`id < ?`）表达不出来；只用 created_at 比较时，
        // 同一毫秒写入的多条记录会在翻页边界整体重复或整体跳过。
        val sql = buildString {
            append(
                """
                SELECT id, object_key, title, artist, album, duration_ms, size_bytes, mime, created_at, cover_key
                  FROM t_track
                 WHERE user_id = ? AND deleted_at IS NULL
                """.trimIndent(),
            )
            if (cursor != null) {
                append(" AND (created_at < ? OR (created_at = ? AND id < ?))")
            }
            // 排序与游标必须使用同一字符顺序：id 是 TEXT，数据库默认 collation 比较。
            append(" ORDER BY created_at DESC, id DESC LIMIT ?")
        }
        val args = buildList<Any?> {
            add(userId)
            if (cursor != null) {
                add(cursor.createdAt)
                add(cursor.createdAt)
                add(cursor.id)
            }
            add(limit)
        }
        val statement = Statement.create(sql).also { statement ->
            args.forEachIndexed { index, value -> statement.bind(index, value) }
        }
        val rows = postgres.fetchAll(statement).getOrThrow().rows
        return rows.map { row -> row.toTrack(userId) }
    }

    private fun ResultSet.Row.toTrack(userId: String): Track = Track(
        id = get("id").asString(),
        userId = userId,
        objectKey = get("object_key").asString(),
        title = get("title").asStringOrNull(),
        artist = get("artist").asStringOrNull(),
        album = get("album").asStringOrNull(),
        durationMs = get("duration_ms").takeUnless { it.isNull() }?.asLong()?.toInt(),
        sizeBytes = get("size_bytes").asLong(),
        mime = get("mime").asString(),
        createdAt = get("created_at").asLong(),
        coverKey = get("cover_key").asStringOrNull(),
    )

    override suspend fun find(userId: String, id: String): Track? =
        db.form(TrackTable)
            .select(
                TrackTable.id,
                TrackTable.objectKey,
                TrackTable.title,
                TrackTable.artist,
                TrackTable.album,
                TrackTable.durationMs,
                TrackTable.sizeBytes,
                TrackTable.mime,
                TrackTable.createdAt,
                TrackTable.coverKey,
                TrackTable.lyrics,
            )
            .where { (TrackTable.id eq id) and (TrackTable.userId eq userId) and TrackTable.deletedAt.isNull() }
            .firstOrNull()
            ?.let { row ->
                Track(
                    id = row[TrackTable.id],
                    userId = userId,
                    objectKey = row[TrackTable.objectKey],
                    title = row.getOrNull(TrackTable.title),
                    artist = row.getOrNull(TrackTable.artist),
                    album = row.getOrNull(TrackTable.album),
                    durationMs = row.getOrNull(TrackTable.durationMs),
                    sizeBytes = row[TrackTable.sizeBytes],
                    mime = row[TrackTable.mime],
                    createdAt = row[TrackTable.createdAt],
                    coverKey = row.getOrNull(TrackTable.coverKey),
                    lyrics = row.getOrNull(TrackTable.lyrics),
                )
            }

    /**
     * 搜索：按标题/艺人/专辑做不区分大小写的包含匹配。
     *
     * PostgreSQL 的 `LIKE` 区分大小写、Storm DSL 也没有 `lower()`，所以这里分页取回用户曲目
     * 后在内存里匹配。个人曲库规模在几千以内，一次搜索几毫秒；等量级上来再换成
     * 带 pg_trgm 索引的原生 `ILIKE` 查询。
     */
    override suspend fun search(userId: String, query: String, limit: Int): List<Track> {
        val needle = query.lowercase()
        val matched = mutableListOf<Track>()
        var cursor: TrackCursor? = null
        var scanned = 0
        while (scanned < SEARCH_SCAN_LIMIT) {
            val rows = page(userId, cursor, SEARCH_PAGE_SIZE)
            if (rows.isEmpty()) break
            for (track in rows) {
                scanned++
                val hit = listOfNotNull(track.title, track.artist, track.album)
                    .any { it.lowercase().contains(needle) }
                if (hit) {
                    matched += track
                    if (matched.size >= limit) return matched
                }
            }
            if (rows.size < SEARCH_PAGE_SIZE) break
            cursor = TrackCursor(rows.last().createdAt, rows.last().id)
        }
        return matched
    }

    override suspend fun updateLyrics(userId: String, id: String, lyrics: String?): Boolean =
        db.execSQL(
            "UPDATE t_track SET lyrics = ? WHERE id = ? AND user_id = ? AND deleted_at IS NULL",
            listOf(lyrics, id, userId),
        ) > 0

    override suspend fun softDelete(userId: String, id: String, now: Long): Boolean =
        db.update(TrackTable)
            .set { this[TrackTable.deletedAt] = now }
            .where { (TrackTable.id eq id) and (TrackTable.userId eq userId) and TrackTable.deletedAt.isNull() }
            .execute() > 0

    override suspend fun insert(track: Track) {
        db.insert(TrackTable) {
            this[TrackTable.id] = track.id
            this[TrackTable.userId] = track.userId
            this[TrackTable.objectKey] = track.objectKey
            this[TrackTable.sizeBytes] = track.sizeBytes
            this[TrackTable.mime] = track.mime
            this[TrackTable.createdAt] = track.createdAt
            // 上传链路解析出的标签必须落库，否则重新连接后读回来只剩 id/大小。
            // 列都可空：没有标签时保持 NULL，而不是写空串（空串会污染搜索与展示）。
            track.title?.let { this[TrackTable.title] = it }
            track.artist?.let { this[TrackTable.artist] = it }
            track.album?.let { this[TrackTable.album] = it }
            track.durationMs?.let { this[TrackTable.durationMs] = it }
            track.coverKey?.let { this[TrackTable.coverKey] = it }
            track.lyrics?.let { this[TrackTable.lyrics] = it }
        }
    }
}

/** 套餐与订阅。 */
class PgPlanRepository(private val db: ReadWriteDatabase) : PlanRepository {

    override suspend fun plans(): List<Plan> =
        db.form(PlanTable)
            .select(
                PlanTable.code,
                PlanTable.name,
                PlanTable.priceCents,
                PlanTable.quotaBytes,
                PlanTable.trafficBytes,
                PlanTable.maxDevices,
                PlanTable.allowStream,
                PlanTable.maxBitrate,
                PlanTable.allowDownload,
                PlanTable.sortOrder,
                PlanTable.active,
                PlanTable.durationDays,
                PlanTable.huaweiProductId,
                PlanTable.huaweiProductType,
            )
            .orderBy(PlanTable.sortOrder)
            .toList()
            .map { row ->
                Plan(
                    code = row[PlanTable.code],
                    name = row[PlanTable.name],
                    priceCents = row[PlanTable.priceCents],
                    quotaBytes = row[PlanTable.quotaBytes],
                    trafficBytes = row[PlanTable.trafficBytes],
                    maxDevices = row[PlanTable.maxDevices],
                    allowStream = row[PlanTable.allowStream],
                    maxBitrate = row[PlanTable.maxBitrate],
                    allowDownload = row[PlanTable.allowDownload],
                    sortOrder = row[PlanTable.sortOrder],
                    active = row[PlanTable.active],
                    durationDays = row[PlanTable.durationDays],
                    huaweiProductId = row.getOrNull(PlanTable.huaweiProductId),
                    huaweiProductType = row[PlanTable.huaweiProductType],
                )
            }

    override suspend fun subscription(userId: String): Subscription? =
        db.form(SubscriptionTable)
            .select(
                SubscriptionTable.plan,
                SubscriptionTable.startedAt,
                SubscriptionTable.expiresAt,
                SubscriptionTable.source,
                SubscriptionTable.quotaBytes,
                SubscriptionTable.trafficBytes,
                SubscriptionTable.maxDevices,
                SubscriptionTable.allowStream,
                SubscriptionTable.maxBitrate,
                SubscriptionTable.allowDownload,
                SubscriptionTable.graceUntil,
            )
            .where { SubscriptionTable.userId eq userId }
            .firstOrNull()
            ?.let {
                Subscription(
                    userId = userId,
                    plan = it[SubscriptionTable.plan],
                    startedAt = it[SubscriptionTable.startedAt],
                    expiresAt = it[SubscriptionTable.expiresAt],
                    source = it[SubscriptionTable.source],
                    quotaBytes = it[SubscriptionTable.quotaBytes],
                    trafficBytes = it[SubscriptionTable.trafficBytes],
                    maxDevices = it[SubscriptionTable.maxDevices],
                    allowStream = it[SubscriptionTable.allowStream],
                    maxBitrate = it[SubscriptionTable.maxBitrate],
                    allowDownload = it[SubscriptionTable.allowDownload],
                    graceUntil = it[SubscriptionTable.graceUntil],
                )
            }

    /**
     * 覆盖套餐的可编辑字段。
     *
     * `code` 是主键、还被订阅表外键引用，不在可编辑范围内；排序与启停可编辑。
     */
    override suspend fun updatePlan(plan: Plan): Boolean =
        db.execSQL(
            """
            UPDATE t_plan
               SET name = ?, price_cents = ?, quota_bytes = ?, traffic_bytes = ?,
                   max_devices = ?, allow_stream = ?, max_bitrate = ?, allow_download = ?,
                   sort_order = ?, active = ?, duration_days = ?,
                   huawei_product_id = NULLIF(?, ''), huawei_product_type = ?
             WHERE code = ?
            """.trimIndent(),
            listOf(
                plan.name,
                plan.priceCents,
                plan.quotaBytes,
                plan.trafficBytes,
                plan.maxDevices,
                plan.allowStream,
                plan.maxBitrate,
                plan.allowDownload,
                plan.sortOrder,
                plan.active,
                plan.durationDays,
                plan.huaweiProductId ?: "",
                plan.huaweiProductType,
                plan.code,
            ),
        ) > 0

    override suspend fun createPlan(plan: Plan): Boolean =
        try {
            db.insert(PlanTable) {
                this[PlanTable.code] = plan.code
                this[PlanTable.name] = plan.name
                this[PlanTable.priceCents] = plan.priceCents
                this[PlanTable.quotaBytes] = plan.quotaBytes
                this[PlanTable.trafficBytes] = plan.trafficBytes
                this[PlanTable.maxDevices] = plan.maxDevices
                this[PlanTable.allowStream] = plan.allowStream
                this[PlanTable.maxBitrate] = plan.maxBitrate
                this[PlanTable.allowDownload] = plan.allowDownload
                this[PlanTable.sortOrder] = plan.sortOrder
                this[PlanTable.active] = plan.active
                this[PlanTable.durationDays] = plan.durationDays
                plan.huaweiProductId?.let { this[PlanTable.huaweiProductId] = it }
                this[PlanTable.huaweiProductType] = plan.huaweiProductType
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            println("[plan] 创建套餐失败：${e::class.simpleName}: ${e.message}")
            false
        }

    override suspend fun deletePlan(code: String): Boolean =
        db.execSQL(
            "DELETE FROM t_plan WHERE code = ? AND NOT EXISTS (SELECT 1 FROM t_subscription WHERE plan = ?)",
            listOf(code, code),
        ) > 0

}
