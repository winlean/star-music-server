package com.zxhhyj.starmusic.storage

/** 腾讯云 COS 配置。密钥只从环境注入，绝不进代码。 */
data class CosConfig(
    val bucket: String,
    val region: String,
    val secretId: String,
    val secretKey: String,
) {
    /** `star-music-files-space-1301288458.cos.ap-guangzhou.myqcloud.com` */
    val host: String get() = "$bucket.cos.$region.myqcloud.com"
}
