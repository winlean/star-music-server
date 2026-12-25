package com.zxhhyj.starmusic.library

/** 曲目。字段与 `docs/db/schema.sql` 的 t_track 对齐，只保留对外暴露的部分。 */
data class Track(
    val id: String,
    val userId: String,
    /** 对象存储里的原文件 key。 */
    val objectKey: String,
    val title: String?,
    val artist: String?,
    val album: String?,
    val durationMs: Int?,
    val sizeBytes: Long,
    val mime: String,
    val createdAt: Long,
    /** 单独存放的封面对象 key；没有内嵌封面时为 null。 */
    val coverKey: String? = null,
    /** 歌词原文（LRC 或纯文本）。只有详情接口会带出来，列表里永远是 null。 */
    val lyrics: String? = null,
    val deletedAt: Long? = null,
)

/** 配额与用量。 */
data class Quota(
    val quotaBytes: Long,
    val usedBytes: Long,
    val pendingBytes: Long,
) {
    val remainingBytes: Long get() = (quotaBytes - usedBytes - pendingBytes).coerceAtLeast(0)
}

/** 每日流量。 */
data class UsageRow(val day: String, val bytesOut: Long, val bytesIn: Long)

/** 套餐。 */
data class Plan(
    val code: String,
    val name: String,
    val priceCents: Int,
    val quotaBytes: Long,
    val trafficBytes: Long,
    val maxDevices: Int,
    val allowStream: Boolean,
    val maxBitrate: Int,
    val allowDownload: Boolean,
    val sortOrder: Int,
    /** 是否在售。下架套餐不再出现在用户端套餐列表，也不能再被开通。 */
    val active: Boolean = true,
    /** 单次购买增加的有效天数（通常 30 天）。 */
    val durationDays: Int = 30,
    /** 华为 AppGallery Connect 配置的商品 ID；未配置时华为内购不可用。 */
    val huaweiProductId: String? = null,
    /** 华为商品类型：consumable | non_renewable | auto_renewable。 */
    val huaweiProductType: String = "non_renewable",
)

/**
 * 转成权益判定用的模型（`billing.Plan`）。
 *
 * 两个模型故意没合并：`billing` 是最底层的规则层，不应该知道 `sort_order` 这种展示字段；
 * 而库里那张表要排序。差别只有「码率字段名」和「有没有 sortOrder」，映射一次就够。
 */
fun Plan.toEntitlementPlan(): com.zxhhyj.starmusic.billing.Plan =
    com.zxhhyj.starmusic.billing.Plan(
        code = code,
        name = name,
        priceCents = priceCents,
        quotaBytes = quotaBytes,
        trafficBytes = trafficBytes,
        maxDevices = maxDevices,
        allowStream = allowStream,
        // t_plan.max_bitrate 是 bps（320000），billing.Plan 用 kbps（320）；0 表示不限制。
        maxBitrateKbps = if (maxBitrate <= 0) 0 else maxBitrate / 1000,
        allowDownload = allowDownload,
    )

/**
 * 订阅（用户当前套餐）。
 *
 * **额度是开户/续期那一刻的快照**，不是每次去 join `t_plan`：
 * 套餐是价目表（改了只影响之后的成交），订阅是合同（期内按签约时的条款执行）。
 * 后台调价不该把存量用户悄悄降级——用户买的时候看到多少，就是多少。
 */
data class Subscription(
    val userId: String,
    val plan: String,
    val startedAt: Long,
    val expiresAt: Long,
    val source: String,
    // ---- 快照字段（grant 时从 t_plan 拷入）----
    val quotaBytes: Long = FREE_QUOTA_BYTES,
    val trafficBytes: Long = FREE_TRAFFIC_BYTES,
    val maxDevices: Int = 1,
    val allowStream: Boolean = false,
    val maxBitrate: Int = 0,
    val allowDownload: Boolean = true,
    /**
     * 宽限截止时间。
     *
     * 只有一种情况会设它：续期落到一个**更小的**套餐、而用户当前用量已经超过新额度。
     * 那时给 7 天缓冲（仍可上传），之后转只读——既不删数据，也不让用户续费当天就被掐。
     */
    val graceUntil: Long = 0,
) {
    fun isActive(now: Long): Boolean = expiresAt > now

    /** 快照转成权益判定模型（`billing` 层不认识这些库字段）。 */
    fun toEntitlementPlan(): com.zxhhyj.starmusic.billing.Plan =
        com.zxhhyj.starmusic.billing.Plan(
            code = plan,
            name = plan,
            priceCents = 0,
            quotaBytes = quotaBytes,
            trafficBytes = trafficBytes,
            maxDevices = maxDevices,
            allowStream = allowStream,
            // t_subscription.max_bitrate 存的是 **bps**（320000），
            // billing.Plan 用的是 **kbps**（320）。0 表示不限制，要保持是 0。
            maxBitrateKbps = if (maxBitrate <= 0) 0 else maxBitrate / 1000,
            allowDownload = allowDownload,
        )

    companion object {
        /** 与 `t_plan` 里 free 档一致的默认值，供没有订阅记录的用户使用。 */
        /** 与 `t_plan.free.quota_bytes` 一致（1 GiB）。 */
        const val FREE_QUOTA_BYTES: Long = 1_073_741_824
        const val FREE_TRAFFIC_BYTES: Long = 1_073_741_824

        /** 降额宽限期。 */
        const val GRACE_MILLIS: Long = 7L * 24 * 60 * 60 * 1000
    }
}

/** 分页游标：`(createdAt, id)`，避免 offset 翻页在并发写入下抖动。 */
data class TrackCursor(val createdAt: Long, val id: String) {
    fun encode(): String = "$createdAt:$id"

    companion object {
        fun decode(raw: String): TrackCursor? {
            val separator = raw.lastIndexOf(':')
            if (separator <= 0) return null
            val createdAt = raw.substring(0, separator).toLongOrNull() ?: return null
            val id = raw.substring(separator + 1)
            if (id.isEmpty()) return null
            return TrackCursor(createdAt, id)
        }
    }
}
