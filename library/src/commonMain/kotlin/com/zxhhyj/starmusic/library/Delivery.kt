package com.zxhhyj.starmusic.library

/**
 * 取流方式。
 *
 * - [PLAY]：在线播放。码率可能被套餐上限压过，[DeliveryGrant.maxKbps] 记的是**实际下发**的码率。
 * - [DOWNLOAD]：下载原文件，永远给原码率。
 */
enum class DeliveryKind {
    PLAY,
    DOWNLOAD,
    /** 内嵌封面。很小的图片，不参与套餐的播放/下载判定。 */
    COVER,
    ;

    val wireName: String get() = name.lowercase()

    companion object {
        fun fromWire(raw: String): DeliveryKind? =
            entries.firstOrNull { it.wireName == raw.lowercase() }
    }
}

/**
 * 一张取流票据的内容。
 *
 * 票据是**自证**的：签名里带上用户、曲目、方式、码率与过期时间，取流端点不需要再问一次数据库
 * 「这个用户能不能取这个文件」——签发时已经由 [Entitlements] 判过。
 * 这样播放器可以直接拿 URL 拉流，不必附带 Authorization 头（很多播放内核加不了自定义头）。
 */
data class DeliveryGrant(
    val userId: String,
    val trackId: String,
    val kind: DeliveryKind,
    val maxKbps: Int,
    val expiresAtMillis: Long,
    val nodeId: String? = null,
)

/**
 * 把票据变成客户端可用的 URL。
 *
 * 生产实现是「本服务反代」的地址（`/api/v1/stream?ticket=…`），这样字节**必须**经过我们，
 * 流量才能按实际写出字节精确记账——这也是服务端反代的既有做法。
 * 未配置反代时拒绝媒体传输，不下发对象存储地址。
 */
fun interface DeliveryUrlFactory {
    suspend fun url(grant: DeliveryGrant): String
}

/**
 * 下行字节的记账回调。
 *
 * 由取流端点在真正写完之后调用，写入 `t_usage_daily.bytes_out`。
 * 单独抽象成接口而不是直接塞进 `QuotaRepository`，是为了让「读」与「写」两条路径
 * 可以各自替换（例如压测时用空实现）。
 */
fun interface DeliveryMeter {
    suspend fun record(userId: String, day: String, bytesOut: Long)
}
