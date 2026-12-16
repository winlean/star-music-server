package com.zxhhyj.starmusic.billing

/**
 * 套餐。价格单位是「分」，额度单位是字节。
 * 与 `t_plan` 表一一对应；后台改价、改额度只改数据，不改代码。
 */
data class Plan(
    val code: String,
    val name: String,
    val priceCents: Int,
    val quotaBytes: Long,
    val trafficBytes: Long,
    val maxDevices: Int,
    val allowStream: Boolean,
    val maxBitrateKbps: Int,
    val allowDownload: Boolean,
) {
    companion object {
        private const val GB = 1024L * 1024 * 1024

        val FREE = Plan(
            code = "free",
            name = "免费版",
            priceCents = 0,
            // 与 docs/db/schema.sql 的 free 种子一致：1 GiB 容量 + 1 GiB 月流量。
            // 免费档靠流量与容量区分，不靠「只能下不能听」。
            quotaBytes = 1 * GB,
            trafficBytes = 1 * GB,
            maxDevices = 1,
            // 方案 A：播放与下载同权，免费档靠 1GB/月流量做区分，而不是「只能下不能听」。
            allowStream = true,
            maxBitrateKbps = 0,
            allowDownload = true,
        )

        val LITE = Plan(
            code = "lite",
            name = "轻享版",
            priceCents = 500,
            quotaBytes = 100 * GB,
            trafficBytes = 30 * GB,
            maxDevices = 3,
            allowStream = true,
            maxBitrateKbps = 320,
            allowDownload = true,
        )

        val LOSSLESS = Plan(
            code = "lossless",
            name = "无损版",
            priceCents = 1200,
            quotaBytes = 500 * GB,
            trafficBytes = 100 * GB,
            maxDevices = 5,
            allowStream = true,
            maxBitrateKbps = 0, // 0 表示不限制（允许 FLAC）
            allowDownload = true,
        )

        val ALL = listOf(FREE, LITE, LOSSLESS)

        fun of(code: String): Plan = ALL.firstOrNull { it.code == code } ?: FREE
    }
}
