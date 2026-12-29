package com.zxhhyj.starmusic.native

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv
import platform.posix.time

@OptIn(ExperimentalForeignApi::class)
internal fun env(name: String): String? = getenv(name)?.toKString()?.takeIf { it.isNotBlank() }

/**
 * 毫秒时间戳。/ Unix epoch millis.
 *
 * 名字不能叫 `nowMillis`：`SystemClock` 覆盖的 `Clock.nowMillis()` 会优先解析到成员函数，
 * 变成无限递归（Native 上直接栈溢出段错误）。
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun epochMillis(): Long = time(null) * 1000L

/** 生产入口用配置对象建库；真正的实现在 commonMain，JVM 集成测试直接传连接串。 */
fun openDatabase(config: ServerConfig): ServerDatabase =
    openDatabase(config.dbUrl, config.dbUser, config.dbPassword, config.role)

/** epoch 毫秒 → `yyyy-MM-dd`（UTC）。统计口径按 UTC 日切，和 `t_usage_daily.day` 对齐。 */
internal fun isoDateOf(epochMillis: Long): String {
    var days = epochMillis / 86_400_000
    var remaining = epochMillis % 86_400_000
    if (remaining < 0) {
        remaining += 86_400_000
        days -= 1
    }
    val z = days + 719_468
    val era = (if (z >= 0) z else z - 146_096) / 146_097
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    val year = if (m <= 2) y + 1 else y
    fun pad(v: Long) = if (v < 10) "0$v" else v.toString()
    return "${pad(year)}-${pad(m)}-${pad(d)}"
}
