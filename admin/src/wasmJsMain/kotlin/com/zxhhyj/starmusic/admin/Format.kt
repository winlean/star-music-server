package com.zxhhyj.starmusic.admin

import kotlin.time.Instant

internal fun formatCount(count: Int): String =
    count.toString().reversed().chunked(3).joinToString(",").reversed()

/** 1 GB，用于把后端的字节数换算成输入框里的 GB。 */
internal const val GB: Long = 1024L * 1024 * 1024

internal fun formatBytes(bytes: Long): String = when {
    bytes >= GB -> "${bytes / GB} GB"
    bytes >= 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}

internal fun formatYuan(cents: Int): String {
    val fraction = cents % 100
    return if (fraction == 0) "${cents / 100}" else "${cents / 100}.${fraction.toString().padStart(2, '0')}"
}

/** 与编辑框使用同一个 UTC 时区，列表精确到分钟。 */
internal fun formatMillis(millis: Long): String =
    if (millis <= 0) "-" else editableDate(millis).take(16)

// 编辑已有公告时保留原始的秒和毫秒，避免只改标题也改变发布时间。
internal fun editableDate(millis: Long?): String {
    if (millis == null) return ""
    return Instant.fromEpochMilliseconds(millis).toString().removeSuffix("Z").replace('T', ' ')
        .let { if (millis % 60_000L == 0L) it.take(16) else it }
}

internal fun parseDateInput(text: String): Long? {
    val value = text.trim()
    if (value.isEmpty()) return null
    value.toLongOrNull()?.let { return it }
    val iso = value.replace(' ', 'T')
    val full = when (iso.length) {
        10 -> "${iso}T00:00:00"
        16 -> "$iso:00"
        else -> iso
    }
    return runCatching { Instant.parse(full.removeSuffix("Z") + "Z").toEpochMilliseconds() }.getOrNull()
}

internal fun validDateRange(start: String, end: String): Boolean {
    val from = parseDateInput(start)
    val to = parseDateInput(end)
    return (start.isBlank() || from != null) && (end.isBlank() || to != null) &&
        (from == null || to == null || from < to)
}
