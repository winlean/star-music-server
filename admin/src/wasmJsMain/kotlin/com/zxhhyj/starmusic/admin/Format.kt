package com.zxhhyj.starmusic.admin

/** 1 GB，用于把后端的字节数换算成输入框里的 GB。 */
internal const val GB: Long = 1024L * 1024 * 1024

internal fun formatBytes(bytes: Long): String = when {
    bytes >= GB -> "${bytes / GB} GB"
    bytes >= 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

/** 毫秒时间戳 → `yyyy-MM-dd HH:mm`（UTC 近似，后台看相对顺序够用）。 */
internal fun formatMillis(millis: Long): String {
    if (millis <= 0) return "-"
    val totalMinutes = millis / 60_000
    val days = totalMinutes / 1440
    val minutesOfDay = totalMinutes % 1440
    val (year, month, day) = civilFromDays(days)
    fun pad(v: Long) = if (v < 10) "0$v" else v.toString()
    return "${pad(year)}-${pad(month)}-${pad(day)} " +
            "${pad(minutesOfDay / 60)}:${pad(minutesOfDay % 60)}"
}

/** 与 :server-native 的 isoDateOf 同一算法（Howard Hinnant 的 civil_from_days）。 */
private fun civilFromDays(epochDays: Long): Triple<Long, Long, Long> {
    val z = epochDays + 719_468
    val era = (if (z >= 0) z else z - 146_096) / 146_097
    val doe = z - era * 146_097
    val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
    val y = yoe + era * 400
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if (mp < 10) mp + 3 else mp - 9
    return Triple(if (m <= 2) y + 1 else y, m, d)
}
