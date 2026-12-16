package com.zxhhyj.starmusic.billing

enum class DenyReason {
    /** 套餐不含媒体访问（播放与下载同权，二者皆禁用时才会出现）。 */
    STREAM_NOT_ALLOWED,

    /** 本月流量已用尽。 */
    TRAFFIC_EXHAUSTED,
}

sealed interface StreamDecision {
    /** [bitrateKbps] 是实际下发的码率，可能已被套餐上限压过。 */
    data class Allow(val bitrateKbps: Int) : StreamDecision
    data class Deny(val reason: DenyReason) : StreamDecision
}

sealed interface AccessDecision {
    data object Allow : AccessDecision
    data class Deny(val reason: DenyReason) : AccessDecision
}

/**
 * 套餐权益判定。整个系统里「能不能播、播多高码率、能不能下」只在这里回答，
 * 路由层不许自己判断——否则规则会散到十几个地方。
 *
 * **播放与下载同权**：两者交付的是同一个原始文件，带宽成本一致，
 * 因此套餐差异只体现在当月流量额度与存储空间上，不再区分「能听不能存」。
 * 表里仍保留两个开关，任意一个为真即视为拥有媒体访问权。
 */
class Entitlements(private val plans: List<Plan> = Plan.ALL) {

    private val byCode: Map<String, Plan> = plans.associateBy { it.code }

    fun planOf(code: String): Plan = byCode[code] ?: Plan.FREE

    /** 播放与下载合并后的唯一权限：任一开关为真即可。 */
    private fun Plan.hasMediaAccess(): Boolean = allowStream || allowDownload

    fun decideStream(
        planCode: String,
        requestedKbps: Int,
        usedTrafficBytes: Long,
    ): StreamDecision {
        val plan = planOf(planCode)
        if (!plan.hasMediaAccess()) return StreamDecision.Deny(DenyReason.STREAM_NOT_ALLOWED)
        if (usedTrafficBytes >= plan.trafficBytes) {
            return StreamDecision.Deny(DenyReason.TRAFFIC_EXHAUSTED)
        }
        val capped =
            if (plan.maxBitrateKbps <= 0) requestedKbps
            else minOf(requestedKbps, plan.maxBitrateKbps)
        return StreamDecision.Allow(capped)
    }

    fun decideDownload(planCode: String, usedTrafficBytes: Long): AccessDecision {
        val plan = planOf(planCode)
        if (!plan.hasMediaAccess()) return AccessDecision.Deny(DenyReason.STREAM_NOT_ALLOWED)
        if (usedTrafficBytes >= plan.trafficBytes) {
            return AccessDecision.Deny(DenyReason.TRAFFIC_EXHAUSTED)
        }
        return AccessDecision.Allow
    }

    /** 设备数是否还能再登一台。 */
    fun canBindDevice(planCode: String, currentDevices: Int): Boolean =
        currentDevices < planOf(planCode).maxDevices
}
