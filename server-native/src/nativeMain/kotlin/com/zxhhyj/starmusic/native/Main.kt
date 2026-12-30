package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.api.SecurityGuard
import com.zxhhyj.starmusic.api.installSecurity
import com.zxhhyj.starmusic.api.DisabledCodeSender
import com.zxhhyj.starmusic.api.BalancedDeliveryUrls
import com.zxhhyj.starmusic.api.MediaLoadMeter
import com.zxhhyj.starmusic.api.mediaGrantModule
import com.zxhhyj.starmusic.api.CodeSender
import com.zxhhyj.starmusic.api.ConsoleCodeSender
import com.zxhhyj.starmusic.api.SignedDeliveryUrls
import com.zxhhyj.starmusic.api.StreamTicketCodec
import com.zxhhyj.starmusic.api.adminModule
import com.zxhhyj.starmusic.api.announcementModule
import com.zxhhyj.starmusic.api.authModule
import com.zxhhyj.starmusic.api.libraryExtrasModule
import com.zxhhyj.starmusic.api.libraryModule
import com.zxhhyj.starmusic.api.orderModule
import com.zxhhyj.starmusic.api.streamModule
import com.zxhhyj.starmusic.api.transferModule
import com.zxhhyj.starmusic.api.uploadModule
import com.zxhhyj.starmusic.auth.AccessToken
import com.zxhhyj.starmusic.auth.AuthError
import com.zxhhyj.starmusic.auth.UserRecord
import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.AdminAuthService
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Pbkdf2PasswordHasher
import kotlin.coroutines.cancellation.CancellationException
import com.zxhhyj.starmusic.auth.SecureRandomSource
import com.zxhhyj.starmusic.billing.HuaweiIapJwsConfig
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.OrderService
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.library.mediaNode
import com.zxhhyj.starmusic.library.toEntitlementPlan
import com.zxhhyj.starmusic.maintenance.FreeInactiveCleanupService
import com.zxhhyj.starmusic.maintenance.LoggingObjectLister
import com.zxhhyj.starmusic.maintenance.LoggingObjectStorage
import com.zxhhyj.starmusic.maintenance.MaintenanceService
import com.zxhhyj.starmusic.maintenance.ObjectLister
import com.zxhhyj.starmusic.maintenance.ObjectStorage
import com.zxhhyj.starmusic.maintenance.ReconcileService
import com.zxhhyj.starmusic.notify.TencentSesCodeSender
import com.zxhhyj.starmusic.notify.TencentSesConfig
import com.zxhhyj.starmusic.notify.TencentSesEmailClient
import com.zxhhyj.starmusic.notify.CodeEmailTemplate
import com.zxhhyj.starmusic.storage.CosConfig
import com.zxhhyj.starmusic.storage.CosObjectLister
import com.zxhhyj.starmusic.storage.CosObjectReader
import com.zxhhyj.starmusic.storage.CosObjectStorage
import com.zxhhyj.starmusic.storage.CosObjectCatalog
import com.zxhhyj.starmusic.storage.CosObjectWriter
import com.zxhhyj.starmusic.storage.ObjectReader
import com.zxhhyj.starmusic.maintenance.StoredObject
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * 进程入口。同一个二进制，靠 ROLE 区分职责：
 *   ROLE=api     对外 JSON API + 取流反代
 *   ROLE=worker  后台任务（清理 / 存储对账），不监听端口
 */
/**
 * 进程入口。同一个二进制，靠 ROLE 区分职责（**真正的服务拆分靠这个**）：
 *   ROLE=migrate  一次性 schema 迁移，跑完退出（必须先于其它角色）
 *   ROLE=api      控制面：认证 / 曲库 / 配额 / 订阅 / 管理后台
 *   ROLE=data     数据面：只做取流反代与流量记账
 *   ROLE=worker   后台任务：清理 + 存储对账
 *
 * 为什么把 data 单独拆出来：取流是**带宽型**（200Mbps ≈ 640 路 320kbps），
 * 控制面是**CPU 型**。混在一个进程里时，一首歌跑满带宽就会把管理接口拖慢，
 * 而且两者扩容节奏完全不同（带宽不够加 data，接口慢加 api）。
 */
fun main() {
    val config = ServerConfig.fromEnv(::env)
    val db = openDatabase(config)

    when (config.role) {
        // 迁移已在 openDatabase 里跑完，这里直接退出即可
        "migrate" -> return
        "data" -> runData(config, db)
        "worker" -> runWorker(config, db)
        else -> runApi(config, db)
    }
}

private fun security(config: ServerConfig, db: ServerDatabase): SecurityGuard {
    val guard = SecurityGuard(
        PgGuardStore(db.postgres), ::epochMillis, config.trustedProxies,
        config.mediaNodeCapacityBps.takeIf { config.role == "data" }, config.maxStreams,
    )
    runBlocking { guard.sync() }
    return guard
}

/** 数据面：验证访问令牌或取流票据，转发媒体字节并记账。 */
private fun runData(config: ServerConfig, db: ServerDatabase) {
    val guard = security(config, db)
    val delivery = deliveryOf(config)
        ?: error("ROLE=data 需要 APP_BASE_URL 且 PLAY_SIGN_SECRET ≥ $MIN_SIGN_SECRET 字符")
    val cos = cosConfigOf(config)
        ?: error("ROLE=data 需要 COS_BUCKET / COS_SECRET_ID / COS_SECRET_KEY")

    val access = AccessToken(config.accessTokenSecret)
    val dataUsers = PgUserRepository(db.storm)
    val tracks = PgTrackRepository(db.storm, db.postgres)
    val quotas = PgUserQuotaRepository(db.storm)
    val transfer = transferService(config, db, cos, delivery, tracks, quotas)
    val baseUrl = requireNotNull(config.appBaseUrl)
    val registry = PgMediaNodeRegistry(db.postgres, baseUrl)
    val node = config.mediaNodeId?.let { id ->
        require(config.mediaNodeCapacityBps >= 8) { "MEDIA_NODE_CAPACITY_BPS must be positive" }
        mediaNode(id, requireNotNull(config.mediaNodeOrigin) { "MEDIA_NODE_ORIGIN required" }, config.mediaNodeCapacityBps / 8, baseUrl)
    }
    val load = MediaLoadMeter()
    println("[info] data listening on ${config.host}:${config.port}")
    val server = embeddedServer(CIO, configure = {
        // 允许在旧连接仍处于 TIME_WAIT 时重启服务，避免 systemd restart 遇到 EADDRINUSE。
        reuseAddress = true
        connectors.add(EngineConnectorBuilder().apply {
            host = config.host
            port = config.port
        })
    }) {
        installSecurity(guard)
        streamModule(
            tickets = delivery.codec,
            tracks = tracks,
            quotas = quotas,
            reader = CosObjectReader(cos),
            today = { isoDateOf(epochMillis()) },
            now = { epochMillis() },
            nodeId = node?.id,
            loadMeter = load,
            corsOrigin = baseUrl,
        )
        uploadModule(
            service = transfer,
            authenticate = { token ->
                val userId = access.verify(token, epochMillis())
                val user = dataUsers.findById(userId)
                if (user == null || user.status != UserRecord.STATUS_ACTIVE) throw AuthError.UserDisabled
                userId
            },
            writer = CosObjectWriter(cos),
            quotas = quotas,
            nowMillis = { epochMillis() },
            today = { isoDateOf(epochMillis()) },
            newId = { "trk_" + Base64Url.encode(SecureRandomSource.bytes(16)) },
            mediaNode = node,
            nodes = registry,
            loadMeter = load,
            corsOrigin = baseUrl,
            readTags = tagReaderOf(cos),
        )
    }
    if (node == null) {
        server.start(wait = true)
    } else {
        server.start(wait = false)
        runBlocking { maintainMediaRegistration(node, registry, load) }
    }
}

private fun runApi(config: ServerConfig, db: ServerDatabase) {
    val guard = security(config, db)
    val hasher = Pbkdf2PasswordHasher(iterations = config.passwordHashIterations)
    val users = PgUserRepository(db.storm)
    val sessions = PgSessionRepository(db.storm)
    val codes = PgCodeRepository(db.storm)

    val service = AuthService(
        users = users,
        sessions = sessions,
        codes = codes,
        hasher = hasher,
        clock = SystemClock,
        random = SecureRandomSource,
        config = com.zxhhyj.starmusic.auth.AuthConfig(
            accessTokenSecret = config.accessTokenSecret,
        ),
        devices = PgDeviceRepository(db.storm),
    )
    if (config.accessTokenSecretCandidate?.length?.let { it < MIN_SIGN_SECRET } == true) {
        println("[warn] ACCESS_TOKEN_SECRET / PLAY_SIGN_SECRET 短于 $MIN_SIGN_SECRET 字符，已回退到开发默认密钥")
    }

    val adminAuth = AdminAuthService(
        accounts = PgAdminAccountRepository(db.storm, db.postgres),
        hasher = hasher,
        access = AccessToken(config.accessTokenSecret, ADMIN_TOKEN_TTL_MILLIS),
    )
    val adminOpsRepository = PgAdminOpsRepository(db.storm, db.postgres)
    val emailTemplateRepository = PgEmailTemplateRepository(db.storm, db.postgres)
    val adminService = AdminService(
        admin = PgAdminRepository(db.storm, db.postgres),
        audit = PgAuditRepository(db.storm, db.postgres),
        plans = PgPlanRepository(db.storm),
        quotas = PgUserQuotaRepository(db.storm),
        content = PgAdminContentRepository(db.storm, db.postgres),
        ops = adminOpsRepository,
        announcements = PgAnnouncementRepository(db.storm),
        templates = emailTemplateRepository,
    )
    val capacityBytes = if (config.totalCapacityBytes > 0) config.totalCapacityBytes else Long.MAX_VALUE
    println("[info] 对象存储总容量：${isoBytes(config.totalCapacityBytes)}")

    // 首次启动建管理员：已有管理员时 ensureBootstrap 直接返回 false，绝不覆盖密码。
    runBlocking {
        val created = adminAuth.ensureBootstrap(
            email = config.adminBootstrapEmail,
            password = config.adminBootstrapPassword,
            now = epochMillis(),
        )
        if (created) println("[admin] 已创建初始管理员：${config.adminBootstrapEmail}")
        else if (config.adminBootstrapEmail != null) {
            println("[admin] 已有管理员，忽略 ADMIN_BOOTSTRAP_*")
        }
    }

    val cosConfig = cosConfigOf(config)
    val delivery = deliveryOf(config)
    val codeSender = codeSenderOf(config) { purpose ->
        emailTemplateRepository.find(purpose.name.lowercase())?.let {
            CodeEmailTemplate(subject = it.subject, textBody = it.textBody, htmlBody = it.htmlBody)
        }
    }
    val adminOpsRunner = if (cosConfig != null) {
        val maintenance = MaintenanceService(
            repository = PgMaintenanceRepository(db.storm),
            storage = CosObjectStorage(cosConfig),
        )
        val reconcile = ReconcileService(
            repository = PgMaintenanceRepository(db.storm),
            lister = objectListerOf(config),
        )
        val freeInactive = freeInactiveCleanupOf(config, db, CosObjectStorage(cosConfig), emailTemplateRepository)
        PgAdminOpsRunner(
            maintenance = maintenance,
            reconcile = reconcile,
            repository = adminOpsRepository,
            gc = PgObjectGcRepository(db.storm),
            freeInactive = freeInactive,
        )
    } else null

    println("[info] api listening on ${config.host}:${config.port}")
    embeddedServer(CIO, configure = {
        // 允许在旧连接仍处于 TIME_WAIT 时重启服务，避免 systemd restart 遇到 EADDRINUSE。
        reuseAddress = true
        connectors.add(EngineConnectorBuilder().apply {
            host = config.host
            port = config.port
        })
    }) {
        installSecurity(guard)
        authModule(
            service = service,
            runtime = "kotlin-native",
            codeSender = codeSender,
        )
        if (cosConfig != null && delivery != null) {
            val registry = PgMediaNodeRegistry(db.postgres, requireNotNull(config.appBaseUrl))
            transferModule(
                service = transferService(config, db, cosConfig, delivery, PgTrackRepository(db.storm, db.postgres), PgUserQuotaRepository(db.storm)),
                auth = service,
                monthStartDay = { isoDateOf(epochMillis()).take(8) + "01" },
                directDelivery = BalancedDeliveryUrls(registry, delivery.codec, delivery.factory),
            )
            if (!config.legacyUploads) mediaGrantModule(service, registry)
        } else {
            println("[warn] 媒体中转未配置，播放/下载路由未启用")
        }

        val coverTransfer = if (cosConfig != null && delivery != null) {
            transferService(config, db, cosConfig, delivery, PgTrackRepository(db.storm, db.postgres), PgUserQuotaRepository(db.storm))
        } else null
        val libraryTracks = PgTrackRepository(db.storm, db.postgres)
        val libraryPlans = PgPlanRepository(db.storm)
        val libraryService = LibraryService(
            tracks = libraryTracks,
            quotas = PgUserQuotaRepository(db.storm),
            plans = libraryPlans,
            playlistRepo = PgPlaylistRepository(db.storm),
            playEventRepo = PgPlayEventRepository(db.storm),
        )
        libraryModule(
            service = libraryService,
            auth = service,
            nowMillis = { epochMillis() },
            today = { isoDateOf(epochMillis()) },
            coverUrls = { userId, trackId -> coverTransfer?.coverUrl(userId, trackId) },
        )
        val orderService = OrderService(
            plans = libraryPlans,
            orders = PgOrderRepository(db.storm, db.postgres),
            expectedHuaweiPackageName = config.huaweiIapPackageName,
            expectedHuaweiAppId = config.huaweiIapAppId,
        )
        val huaweiIapConfig = HuaweiIapJwsConfig(
            trustedRootPem = config.huaweiIapRootCaPem,
            requireIapLeafOid = config.huaweiIapRequireOid,
            allowUntrustedRoot = config.huaweiIapAllowUntrustedRoot,
        )
        if (!huaweiIapConfig.hasTrustedRoots && !huaweiIapConfig.allowUntrustedRoot) {
            println("[warn] HUAWEI_IAP_ROOT_CA_PEM 未配置，华为 IAP 验单接口将拒绝所有凭证")
        }
        orderModule(
            service = orderService,
            auth = service,
            huaweiIapConfig = huaweiIapConfig,
            nowMillis = { epochMillis() },
            newId = { "ord_" + Base64Url.encode(SecureRandomSource.bytes(16)) },
        )
        libraryExtrasModule(
            service = libraryService,
            auth = service,
            nowMillis = { epochMillis() },
            newId = { Base64Url.encode(SecureRandomSource.bytes(16)) },
            coverUrls = { userId, trackId -> coverTransfer?.coverUrl(userId, trackId) },
        )

        // 媒体字节统一由 data 角色处理；控制面仅签发本站取流地址。

        adminModule(
            adminAuth = adminAuth,
            service = adminService,
            deviceLimitEnforced = config.deviceLimitEnabled,
            totalCapacityBytes = capacityBytes,
            nowMillis = { epochMillis() },
            auth = service,
            codeSender = codeSender,
            newId = { "ann_" + Base64Url.encode(SecureRandomSource.bytes(12)) },
            dayOf = { millis -> isoDateOf(millis) },
            opsRunner = adminOpsRunner,
            passkeys = PgAdminPasskeyRepository(db.storm, db.postgres),
        )
        announcementModule(
            service = adminService,
            nowMillis = { epochMillis() },
        )
    }.start(wait = true)
}

private fun transferService(
    config: ServerConfig,
    db: ServerDatabase,
    cos: CosConfig,
    delivery: SignedDelivery,
    tracks: PgTrackRepository,
    quotas: PgUserQuotaRepository,
): TransferService = TransferService(
    tracks = tracks,
    uploads = PgUploadRepository(db.storm, db.postgres),
    quotas = quotas,
    plans = PgPlanRepository(db.storm),
    catalog = CosObjectCatalog(cos),
    delivery = delivery.factory,
    nowMillis = { epochMillis() },
    entitlements = {
        com.zxhhyj.starmusic.billing.Entitlements(
            PgPlanRepository(db.storm).plans().map { it.toEntitlementPlan() },
        )
    },
    orphanObject = { key, owner, reason -> PgObjectGcRepository(db.storm).enqueue(key, owner, reason, epochMillis()) },
    totalCapacityBytes = if (config.totalCapacityBytes > 0) config.totalCapacityBytes else Long.MAX_VALUE,
)

/** 对象存储总容量设为 0 或负数表示不限制。 */
private fun tagReaderOf(cos: CosConfig): suspend (String) -> com.zxhhyj.starmusic.library.ProbedAudio? {
    val reader = CosObjectReader(cos)
    return { objectKey ->
        // 上传完成后对象在 COS；TagLibProbe 会下载完整对象到临时文件，用官方 TagLib 读标签。
        // The upload is in COS; TagLibProbe downloads it to a temp file and reads tags through official TagLib.
        TagLibProbe.probe(reader, objectKey)
    }
}

/** 未配置本站取流签发器时，禁止下发任何媒体直连地址。 */
private fun deliveryOf(config: ServerConfig): SignedDelivery? {
    val baseUrl = config.appBaseUrl ?: run {
        println("[warn] APP_BASE_URL 未设置，取流反代不可用")
        return null
    }
    val secret = config.playSignSecret
    if (secret.length < MIN_SIGN_SECRET) {
        println("[warn] PLAY_SIGN_SECRET 未设置或短于 $MIN_SIGN_SECRET 字符，取流反代不可用")
        return null
    }
    val codec = StreamTicketCodec(secret)
    return SignedDelivery(codec, SignedDeliveryUrls(baseUrl, codec))
}

/** 把 codec 和工厂一起带出来，装配处要两者都用。 */
private class SignedDelivery(
    val codec: StreamTicketCodec,
    val factory: SignedDeliveryUrls,
)

/**
 * 对象存储：COS 配置齐全就用真实现，否则退回只打日志的开发实现。
 */
private fun cosConfigOf(config: ServerConfig): CosConfig? {
    val bucket = config.cosBucket ?: return null
    val id = config.cosSecretId ?: return null
    val key = config.cosSecretKey ?: return null
    return CosConfig(bucket, config.cosRegion, id, key)
}

private fun objectStorageOf(config: ServerConfig): ObjectStorage {
    val cos = cosConfigOf(config)
    if (cos == null) {
        println("[warn] COS 未配置，worker 只打日志不会真删对象")
        return LoggingObjectStorage()
    }
    println("[info] 对象存储：COS bucket=${cos.bucket} region=${cos.region}")
    return CosObjectStorage(cos)
}

private fun objectListerOf(config: ServerConfig): ObjectLister {
    val cos = cosConfigOf(config)
    if (cos == null) {
        println("[warn] COS 未配置，存储对账不会修正任何数据")
        return LoggingObjectLister()
    }
    val lister = CosObjectLister(cos)
    return object : ObjectLister {
        override suspend fun list(prefix: String): List<StoredObject> =
            lister.list(prefix).map { StoredObject(it.key, it.sizeBytes) }
    }
}

private fun sesConfigOf(config: ServerConfig): TencentSesConfig? {
    val id = config.sesSecretId
    val key = config.sesSecretKey
    val from = config.sesFromAddress
    if (id.isNullOrBlank() || key.isNullOrBlank() || from.isNullOrBlank()) return null
    return TencentSesConfig(
        secretId = id,
        secretKey = key,
        fromAddress = from,
        fromAlias = config.sesFromAlias,
        region = config.sesRegion,
    )
}

private fun freeInactiveCleanupOf(
    config: ServerConfig,
    db: ServerDatabase,
    storage: ObjectStorage,
    templates: PgEmailTemplateRepository,
): FreeInactiveCleanupService? {
    if (!config.freeInactiveCleanupEnabled) return null
    val ses = sesConfigOf(config) ?: return null
    return FreeInactiveCleanupService(
        repository = PgFreeInactiveRepository(db.storm, db.postgres),
        storage = storage,
        notifier = SesFreeInactiveNotifier(TencentSesEmailClient(ses), templates),
    )
}

/**
 * 生产用 SES 发码，仅显式开发环境可回退控制台。
 *
 * 退回是有意为之且会打印警告：本地开发不配凭据也能注册，但部署时忘了配会立刻在日志里看到。
 */
private fun codeSenderOf(
    config: ServerConfig,
    templates: (suspend (com.zxhhyj.starmusic.auth.CodePurpose) -> CodeEmailTemplate?)? = null,
): CodeSender {
    val ses = sesConfigOf(config)
    if (ses == null) {
        if (!config.development) {
            println("[warn] SES is not configured, verification email disabled")
            return DisabledCodeSender
        }
        println("[warn] TENCENT_SECRET_ID / TENCENT_SECRET_KEY / TENCENT_SES_FROM 未配置，验证码只打控制台")
        return ConsoleCodeSender()
    }
    println("[info] 验证码经 Tencent SES 发送（from=${ses.fromAddress}, region=${ses.region}）")
    return TencentSesCodeSender(ses, templateProvider = templates)
}

/**
 * 后台任务。
 *
 * 每小时一轮清理；存储对账与免费存储过期提醒/清理每天跑一次（首次启动立即跑一轮）。
 * 单实例运行（compose 里 worker 只起一个）。
 */
private fun runWorker(config: ServerConfig, db: ServerDatabase) {
    val storageConfigured = cosConfigOf(config) != null
    if (!storageConfigured) {
        // 没有对象存储时：清理会删掉「对象还在」的数据库行，对账会把 used_bytes 归零。
        // worker 进程保持存活（便于容器健康检查与日志），但不执行任何存储相关任务。
        println("[error] COS 未配置：worker 已禁用清理与容量对账，仅保持进程存活")
    }
    val storage = objectStorageOf(config)
    val maintenance = MaintenanceService(
        repository = PgMaintenanceRepository(db.storm),
        storage = storage,
    )
    val reconcile = ReconcileService(
        repository = PgMaintenanceRepository(db.storm),
        lister = objectListerOf(config),
    )
    val templates = PgEmailTemplateRepository(db.storm, db.postgres)
    val freeInactive = if (storageConfigured) freeInactiveCleanupOf(config, db, storage, templates) else null
    if (storageConfigured && freeInactive == null) {
        println("[warn] 免费层未活跃存储清理未启用（需启用 FREE_INACTIVE_CLEANUP_ENABLED 且配置 SES）")
    }
    val ops = PgAdminOpsRepository(db.storm, db.postgres)
    println("[info] worker started（每小时清理一轮，每 24h 对账与免费存储巡检一次）")
    runBlocking {
        if (!storageConfigured) {
            while (true) {
                delay(60 * 60 * 1000)
            }
        }
        var lastReconcile = 0L
        var lastFreeInactiveSweep = 0L
        while (true) {
            val now = epochMillis()
            var started = epochMillis()
            runSuspendCatching { maintenance.purgeStaleUploads(now) }
                .onSuccess { if (!it.nothingToDo) println("[worker] 清理 stale uploads: $it") }
                .onFailure { println("[worker] stale uploads 失败：${it.message}") }
                .let { recordWorkerRun(ops, "purge-uploads", started, it) }
            started = epochMillis()
            runSuspendCatching { maintenance.purgeDeletedTracks(now) }
                .onSuccess { if (!it.nothingToDo) println("[worker] 清理软删曲目: $it") }
                .onFailure { println("[worker] 软删曲目失败：${it.message}") }
                .let { recordWorkerRun(ops, "purge-tracks", started, it) }
            started = epochMillis()
            runSuspendCatching { maintenance.purgeOrphanObjects(PgObjectGcRepository(db.storm)) }
                .onSuccess { if (!it.nothingToDo) println("[worker] 回收孤儿对象: $it") }
                .onFailure { println("[worker] 孤儿对象回收失败：${it.message}") }
                .let { recordWorkerRun(ops, "purge-gc", started, it) }

            if (now - lastReconcile >= RECONCILE_INTERVAL_MILLIS) {
                started = epochMillis()
                runSuspendCatching { reconcile.reconcileAll() }
                    .onSuccess {
                        lastReconcile = now
                        println("[worker] 存储对账：检查 ${it.usersExamined} 人，修正 ${it.usersCorrected} 人，" +
                                "差值 ${it.deltaBytes} 字节")
                    }
                    .onFailure { println("[worker] 存储对账失败：${it.message}") }
                    .let { recordWorkerRun(ops, "reconcile", started, it) }
            }

            if (freeInactive != null && now - lastFreeInactiveSweep >= RECONCILE_INTERVAL_MILLIS) {
                started = epochMillis()
                runSuspendCatching { freeInactive.sweep(now) }
                    .onSuccess {
                        lastFreeInactiveSweep = now
                        if (!it.nothingToDo) println("[worker] 免费存储巡检: $it")
                    }
                    .onFailure { println("[worker] 免费存储巡检失败：${it.message}") }
                    .let { recordWorkerRun(ops, "free-inactive-cleanup", started, it) }
            }

            delay(60 * 60 * 1000)
        }
    }
}

private inline fun <R> runSuspendCatching(block: () -> R): Result<R> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

/** 把 Worker 每轮任务的结果写入 t_ops_run，后台运维面板即可看到真实运行历史。 */
private suspend fun recordWorkerRun(
    ops: PgAdminOpsRepository,
    kind: String,
    startedAt: Long,
    outcome: Result<*>,
) {
    runSuspendCatching {
        if (outcome.isSuccess) {
            ops.recordRun(kind, "success", outcome.getOrNull().toString().take(2000), "worker", startedAt, epochMillis())
        } else {
            val error = outcome.exceptionOrNull()
            ops.recordRun(kind, "failed", (error?.message ?: "error").take(2000), "worker", startedAt, epochMillis())
        }
    }.onFailure { println("[worker] 记录任务结果失败：${it.message}") }
}

/** COS 未配置时也要能编译；[CosObjectCatalog] 在 storage 包里。 */
object SystemClock : com.zxhhyj.starmusic.auth.Clock {
    override fun nowMillis(): Long = epochMillis()
}

/** 取流票据密钥的最小长度，与 [StreamTicketCodec] 的校验保持一致。 */
private const val MIN_SIGN_SECRET: Int = 32

/** 字节数转成人能读的形态，只用于启动日志。 */
private fun isoBytes(bytes: Long): String = when {
    bytes <= 0 -> "不限制"
    bytes >= 1024L * 1024 * 1024 -> "${bytes / (1024L * 1024 * 1024)} GB"
    bytes >= 1024 * 1024 -> "${bytes / (1024 * 1024)} MB"
    else -> "$bytes B"
}

/** 管理令牌有效期比用户令牌长：后台操作是低频人工行为，频繁掉线只会让人关掉二次验证。 */
private const val ADMIN_TOKEN_TTL_MILLIS: Long = 8L * 60 * 60 * 1000

/** 对账周期。 */
private const val RECONCILE_INTERVAL_MILLIS: Long = 24L * 60 * 60 * 1000
