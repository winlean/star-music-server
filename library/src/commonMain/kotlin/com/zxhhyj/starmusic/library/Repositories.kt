package com.zxhhyj.starmusic.library

/**
 * 仓储接口。生产走 PostgreSQL 适配器（server-native），测试用下面的内存实现。
 * 领域层不认 SQL，也不认 HTTP。
 */
interface TrackRepository {
    /** 按 `(created_at DESC, id DESC)` 游标分页；[cursor] 为 null 表示第一页。 */
    suspend fun page(userId: String, cursor: TrackCursor?, limit: Int): List<Track>
    suspend fun find(userId: String, id: String): Track?

    /** 软删除；返回是否真的删掉了一条。/ Soft delete; false when nothing matched. */
    suspend fun softDelete(userId: String, id: String, now: Long): Boolean

    suspend fun insert(track: Track)

    /** 按标题/艺人/专辑做不区分大小写的包含匹配。 */
    suspend fun search(userId: String, query: String, limit: Int): List<Track>

    /** 写入或清除歌词；返回是否命中该用户的曲目。 */
    suspend fun updateLyrics(userId: String, id: String, lyrics: String?): Boolean
}

interface QuotaRepository {
    suspend fun quota(userId: String): Quota

    /**
     * 预占配额：**单条带条件的 UPDATE**（`used + pending + bytes <= quota`），返回是否成功。
     * 先查再写会在并发下超卖。
     *
     * [allowOverQuota] 为 true 时跳过额度判断——只用于降额后的宽限期：
     * 用户已经超额，但还没到彻底只读的时候，仍允许继续上传。
     */
    suspend fun reserve(userId: String, bytes: Long, allowOverQuota: Boolean = false): Boolean

    /** 释放预占（取消上传 / 上传失败）。 */
    suspend fun releasePending(userId: String, bytes: Long)

    /** 提交：pending 转 used（上传完成）。 */
    suspend fun commitPending(userId: String, bytes: Long)

    suspend fun usage(userId: String, fromDay: String, toDay: String): List<UsageRow>

    /**
     * 全站已占用（`used + pending` 之和）。
     *
     * 存在的意义是**总容量护栏**：对象存储的桶只有固定容量（免费额度 100GB），
     * 单个用户的额度再小，也挡不住"很多人各用一点"把桶填满。
     */
    suspend fun totalCommittedBytes(): Long

    /** 某天起的下行流量合计，用于套餐的月度额度判定。 */
    suspend fun trafficSince(userId: String, fromDay: String): Long

    /**
     * 累加某天的流量：行不存在则插入，存在则相加（**单条原子语句**）。
     *
     * 播放/下载是高频路径，不能「先查再写」——并发播放会互相覆盖、丢计数。
     */
    suspend fun recordUsage(userId: String, day: String, bytesOut: Long, bytesIn: Long)
}

interface PlanRepository {
    suspend fun plans(): List<Plan>
    suspend fun subscription(userId: String): Subscription?

    /**
     * 覆盖一个套餐的可编辑字段（`code` 是主键，不可改）。
     *
     * 放在这里而不是管理侧仓储：套餐的**读**已经在这个接口里了，读写分家会让
     * "读到的还是旧值、写完又要另一处去查"这种不一致有机会发生。
     * 默认实现返回 false，只读实现（比如纯内存测试替身）不必被迫实现它。
     */
    suspend fun updatePlan(plan: Plan): Boolean = false

    /** 新增套餐；code 已存在返回 false。 */
    suspend fun createPlan(plan: Plan): Boolean = false

    /** 删除套餐；仍被任何订阅引用时返回 false。 */
    suspend fun deletePlan(code: String): Boolean = false
}

/** 内存实现：单元测试与本地开发。 */
class InMemoryTrackRepository(seed: List<Track> = emptyList()) : TrackRepository {

    private val tracks = seed.associateBy { it.id }.toMutableMap()

    override suspend fun page(userId: String, cursor: TrackCursor?, limit: Int): List<Track> =
        tracks.values
            .filter { it.userId == userId && it.deletedAt == null }
            .filter { cursor == null || it.createdAt < cursor.createdAt || (it.createdAt == cursor.createdAt && it.id < cursor.id) }
            .sortedWith(compareByDescending<Track> { it.createdAt }.thenByDescending { it.id })
            .take(limit)

    override suspend fun find(userId: String, id: String): Track? =
        tracks[id]?.takeIf { it.userId == userId && it.deletedAt == null }

    override suspend fun softDelete(userId: String, id: String, now: Long): Boolean {
        val existing = tracks[id] ?: return false
        if (existing.userId != userId || existing.deletedAt != null) return false
        tracks[id] = existing.copy(deletedAt = now)
        return true
    }

    override suspend fun insert(track: Track) {
        tracks[track.id] = track
    }

    override suspend fun search(userId: String, query: String, limit: Int): List<Track> {
        val needle = query.lowercase()
        return tracks.values
            .filter { it.userId == userId && it.deletedAt == null }
            .filter { track ->
                listOfNotNull(track.title, track.artist, track.album)
                    .any { it.lowercase().contains(needle) }
            }
            .sortedWith(compareByDescending<Track> { it.createdAt }.thenByDescending { it.id })
            .take(limit)
    }

    override suspend fun updateLyrics(userId: String, id: String, lyrics: String?): Boolean {
        val existing = tracks[id]?.takeIf { it.userId == userId && it.deletedAt == null } ?: return false
        tracks[id] = existing.copy(lyrics = lyrics)
        return true
    }
}

class InMemoryQuotaRepository(
    private val quotas: MutableMap<String, Quota> = mutableMapOf(),
    private val usage: MutableMap<String, MutableList<UsageRow>> = mutableMapOf(),
) : QuotaRepository {

    fun setQuota(userId: String, quota: Quota) {
        quotas[userId] = quota
    }

    fun setUsage(userId: String, rows: List<UsageRow>) {
        usage[userId] = rows.toMutableList()
    }

    override suspend fun quota(userId: String): Quota = quotas[userId] ?: Quota(0, 0, 0)

    override suspend fun reserve(userId: String, bytes: Long, allowOverQuota: Boolean): Boolean {
        val current = quotas[userId] ?: return false
        if (!allowOverQuota && current.usedBytes + current.pendingBytes + bytes > current.quotaBytes) {
            return false
        }
        quotas[userId] = current.copy(pendingBytes = current.pendingBytes + bytes)
        return true
    }

    override suspend fun releasePending(userId: String, bytes: Long) {
        val current = quotas[userId] ?: return
        quotas[userId] = current.copy(pendingBytes = (current.pendingBytes - bytes).coerceAtLeast(0))
    }

    override suspend fun commitPending(userId: String, bytes: Long) {
        val current = quotas[userId] ?: return
        quotas[userId] = current.copy(
            pendingBytes = (current.pendingBytes - bytes).coerceAtLeast(0),
            usedBytes = current.usedBytes + bytes,
        )
    }

    override suspend fun usage(userId: String, fromDay: String, toDay: String): List<UsageRow> =
        usage[userId].orEmpty().filter { it.day in fromDay..toDay }.sortedBy { it.day }

    override suspend fun trafficSince(userId: String, fromDay: String): Long =
        usage[userId].orEmpty().filter { it.day >= fromDay }.sumOf { it.bytesOut }

    override suspend fun totalCommittedBytes(): Long =
        quotas.values.sumOf { it.usedBytes + it.pendingBytes }

    override suspend fun recordUsage(userId: String, day: String, bytesOut: Long, bytesIn: Long) {
        val rows = usage.getOrPut(userId) { mutableListOf() }
        val index = rows.indexOfFirst { it.day == day }
        if (index >= 0) {
            val old = rows[index]
            rows[index] = old.copy(bytesOut = old.bytesOut + bytesOut, bytesIn = old.bytesIn + bytesIn)
        } else {
            rows += UsageRow(day, bytesOut, bytesIn)
        }
    }
}

class InMemoryPlanRepository(
    plans: List<Plan> = DEFAULT_PLANS,
    private val subscriptions: MutableMap<String, Subscription> = mutableMapOf(),
) : PlanRepository {

    /** 可变副本：编辑套餐要能覆盖默认清单。 */
    private val editable: MutableMap<String, Plan> = plans.associateBy { it.code }.toMutableMap()

    fun setSubscription(subscription: Subscription) {
        subscriptions[subscription.userId] = subscription
    }

    override suspend fun plans(): List<Plan> = editable.values.sortedBy { it.sortOrder }

    override suspend fun subscription(userId: String): Subscription? = subscriptions[userId]

    override suspend fun updatePlan(plan: Plan): Boolean {
        val existing = editable[plan.code] ?: return false
        // code 是主键，不可改；其余字段（含排序和启停）允许编辑。
        editable[plan.code] = plan.copy(code = existing.code)
        return true
    }

    override suspend fun createPlan(plan: Plan): Boolean {
        if (plan.code in editable) return false
        editable[plan.code] = plan
        return true
    }

    override suspend fun deletePlan(code: String): Boolean {
        if (subscriptions.values.any { it.plan == code }) return false
        return editable.remove(code) != null
    }

    companion object {
        /**
         * 测试 / 本地开发用的默认套餐。
         *
         * free 档的容量与可播标志已对齐 `schema.sql` 的种子；**生产一律读 `t_plan`**
         * （[com.zxhhyj.starmusic.library.PlanRepository]），这里的 lite / lossless
         * 与库里的 go / plus 编码只在离线测试里使用。
         */
        val DEFAULT_PLANS = listOf(
            Plan("free", "免费版", 0, 1_073_741_824, 1_073_741_824, 1, true, 0, true, 0),
            Plan("lite", "轻享版", 500, 107_374_182_400, 32_212_254_720, 3, true, 320_000, true, 1),
            Plan("lossless", "无损版", 1200, 536_870_912_000, 107_374_182_400, 5, true, 0, true, 2),
        )
    }
}
