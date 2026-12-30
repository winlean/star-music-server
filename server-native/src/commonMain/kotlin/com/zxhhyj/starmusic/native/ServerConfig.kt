package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.AuthConfig

/**
 * 服务端配置。Native 上没有 System.getenv，只能走 POSIX。
 */
data class ServerConfig(
    val development: Boolean,
    val trustedProxies: Set<String>,
    val maxStreams: Int,
    val legacyUploads: Boolean,
    val role: String,
    val host: String,
    val port: Int,
    val dbUrl: String,
    val dbUser: String,
    val dbPassword: String,
    val playSignSecret: String,
    /** Tencent SES 凭据；缺失时生产环境禁止发码。 */
    val sesSecretId: String?,
    val sesSecretKey: String?,
    val sesRegion: String,
    val sesFromAddress: String?,
    val sesFromAlias: String?,
    /** 对象存储；为空时 worker 只打日志不真删对象。 */
    val cosBucket: String?,
    val cosRegion: String,
    val cosSecretId: String?,
    val cosSecretKey: String?,
    /** PBKDF2 迭代次数；默认取 OWASP 对 PBKDF2-HMAC-SHA256 的建议值。 */
    val passwordHashIterations: Int,
    /**
     * 对外可访问的根地址（`https://api.example.com`）。
     *
     * 取流地址由本站域名签发；未配置时禁止媒体传输，不退回 COS 直连。
     */
    val appBaseUrl: String?,
    /**
     * 是否强制设备数上限。产品当前**不启用**：`t_device` 只记录设备用于展示，
     * 不拦截登录。留着这个开关是为了将来要收口时不用改代码。
     */
    val deviceLimitEnabled: Boolean,
    /** 首次启动时创建管理员用；已有管理员时忽略。 */
    val adminBootstrapEmail: String?,
    val adminBootstrapPassword: String?,
    /** 访问令牌密钥的候选值；仅显式开发模式允许开发默认值（见 [accessTokenSecret]）。 */
    val accessTokenSecretCandidate: String?,
    /**
     * 对象存储总容量（字节）。默认 100 GiB，按实际资源包调整。
     *
     * 这是**全站共享**的硬上限：单用户额度再小，也挡不住很多人各用一点把桶填满。
     * 设为 0 或负数表示不限制。
     */
    val totalCapacityBytes: Long,
    val mediaNodeId: String? = null,
    val mediaNodeOrigin: String? = null,
    val mediaNodeCapacityBps: Long = 200_000_000L,
    /** 华为 IAP 验签配置。 */
    val huaweiIapPackageName: String? = null,
    val huaweiIapAppId: String? = null,
    val huaweiIapRootCaPem: String? = null,
    val huaweiIapRequireOid: Boolean = true,
    val huaweiIapAllowUntrustedRoot: Boolean = false,
    /** 微信支付 / 支付宝预留配置。 */
    val wechatPayAppId: String? = null,
    val wechatPayMchId: String? = null,
    val wechatPayApiV3Key: String? = null,
    val wechatPayCertSerialNo: String? = null,
    val wechatPayPrivateKeyPem: String? = null,
    val wechatPayNotifyUrl: String? = null,
    val alipayAppId: String? = null,
    val alipayPrivateKeyPem: String? = null,
    val alipayPublicKeyPem: String? = null,
    val alipayNotifyUrl: String? = null,
    /** 是否启用免费层 150/173/180 天未活跃存储提醒与释放（需同时配置 COS 与 SES）。 */
    val freeInactiveCleanupEnabled: Boolean = true,
) {
    val accessTokenSecret: String
        get() = accessTokenSecretCandidate?.takeIf { it.isProductionSecret() }
            ?: if (development) AuthConfig.DEFAULT_ACCESS_TOKEN_SECRET else error("Missing production secret")

    companion object {
        /** 100 GiB。应用默认存储上限。 */
        const val DEFAULT_TOTAL_CAPACITY: Long = 100L * 1024 * 1024 * 1024

        /**
         * 可用的进程角色。
         *
         * `migrate` 是**一次性**角色：只跑 schema 迁移然后退出。
         * 多实例部署时绝对不能靠 api 启动时自动迁移——两台同时启动会在 DDL 上撞车，
         * 轻则一台起不来，重则迁移只做了一半。所以迁移必须是显式的、串行的一步。
         *
         * `api` / `data` / `worker` 是常驻角色，分别对应控制面、数据面、后台任务。
         */
        val ROLES: Set<String> = setOf("api", "data", "worker", "migrate")

        fun fromEnv(env: (String) -> String?): ServerConfig = ServerConfig(
            development = env("STAR_DEVELOPMENT") == "true",
            trustedProxies = (env("STAR_TRUSTED_PROXIES") ?: "127.0.0.1,::1")
                .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            maxStreams = env("MEDIA_MAX_STREAMS")?.toInt() ?: 160,
            legacyUploads = env("STAR_LEGACY_UPLOADS") == "true",
            role = (env("ROLE") ?: "api").lowercase(),
            host = env("STAR_HOST") ?: "0.0.0.0",
            port = env("STAR_PORT")?.toIntOrNull() ?: 8081,
            dbUrl = env("DATABASE_URL") ?: error("DATABASE_URL is required"),
            dbUser = env("DATABASE_USER") ?: "postgres",
            dbPassword = env("DATABASE_PASSWORD") ?: "",
            playSignSecret = env("PLAY_SIGN_SECRET") ?: "",
            sesSecretId = env("TENCENT_SECRET_ID"),
            sesSecretKey = env("TENCENT_SECRET_KEY"),
            sesRegion = env("TENCENT_SES_REGION") ?: "ap-guangzhou",
            sesFromAddress = env("TENCENT_SES_FROM"),
            sesFromAlias = env("TENCENT_SES_FROM_ALIAS"),
            cosBucket = env("COS_BUCKET"),
            cosRegion = env("COS_REGION") ?: "ap-guangzhou",
            cosSecretId = env("COS_SECRET_ID"),
            cosSecretKey = env("COS_SECRET_KEY"),
            passwordHashIterations = env("PASSWORD_HASH_ITERATIONS")?.toIntOrNull() ?: 600_000,
            appBaseUrl = env("APP_BASE_URL")?.trimEnd('/'),
            deviceLimitEnabled = env("DEVICE_LIMIT_ENABLED")?.toBooleanStrictOrNull() ?: false,
            adminBootstrapEmail = env("ADMIN_BOOTSTRAP_EMAIL"),
            adminBootstrapPassword = env("ADMIN_BOOTSTRAP_PASSWORD"),
            accessTokenSecretCandidate = env("ACCESS_TOKEN_SECRET") ?: env("PLAY_SIGN_SECRET"),
            // 默认 100GB。设为 0 表示不设上限。
            totalCapacityBytes = env("TOTAL_CAPACITY_BYTES")?.toLongOrNull() ?: DEFAULT_TOTAL_CAPACITY,
            mediaNodeId = env("MEDIA_NODE_ID"),
            mediaNodeOrigin = env("MEDIA_NODE_ORIGIN"),
            mediaNodeCapacityBps = env("MEDIA_NODE_CAPACITY_BPS")?.toLong()
                ?: 200_000_000L,
            huaweiIapPackageName = env("HUAWEI_IAP_PACKAGE_NAME") ?: "com.zxhhyj.music",
            huaweiIapAppId = env("HUAWEI_IAP_APP_ID"),
            huaweiIapRootCaPem = env("HUAWEI_IAP_ROOT_CA_PEM")?.replace("\\n", "\n"),
            huaweiIapRequireOid = env("HUAWEI_IAP_REQUIRE_OID")?.toBooleanStrictOrNull() ?: true,
            huaweiIapAllowUntrustedRoot = env("HUAWEI_IAP_ALLOW_UNTRUSTED_ROOT")?.toBooleanStrictOrNull() ?: false,
            wechatPayAppId = env("WECHAT_PAY_APP_ID"),
            wechatPayMchId = env("WECHAT_PAY_MCH_ID"),
            wechatPayApiV3Key = env("WECHAT_PAY_API_V3_KEY"),
            wechatPayCertSerialNo = env("WECHAT_PAY_CERT_SERIAL_NO"),
            wechatPayPrivateKeyPem = env("WECHAT_PAY_PRIVATE_KEY_PEM")?.replace("\\n", "\n"),
            wechatPayNotifyUrl = env("WECHAT_PAY_NOTIFY_URL"),
            alipayAppId = env("ALIPAY_APP_ID"),
            alipayPrivateKeyPem = env("ALIPAY_PRIVATE_KEY_PEM")?.replace("\\n", "\n"),
            alipayPublicKeyPem = env("ALIPAY_PUBLIC_KEY_PEM")?.replace("\\n", "\n"),
            alipayNotifyUrl = env("ALIPAY_NOTIFY_URL"),
            freeInactiveCleanupEnabled = env("FREE_INACTIVE_CLEANUP_ENABLED")?.toBooleanStrictOrNull() ?: true,
        ).also {
            require(it.maxStreams in 1..100_000 && it.mediaNodeCapacityBps >= 8)
            if (!it.development && it.role in setOf("api", "data")) {
                require(it.accessTokenSecretCandidate.isProductionSecret()) { "A production access token secret is required" }
                require(it.playSignSecret.isProductionSecret()) { "A production PLAY_SIGN_SECRET is required" }
                require(!it.huaweiIapAllowUntrustedRoot) { "Untrusted IAP roots are forbidden in production" }
            }
            require(it.role in ROLES) { "ROLE must be one of $ROLES, got ${it.role}" }
        }
    }
}

private fun String?.isProductionSecret(): Boolean =
    this != null && trim().length >= 32 && trim() != AuthConfig.DEFAULT_ACCESS_TOKEN_SECRET
