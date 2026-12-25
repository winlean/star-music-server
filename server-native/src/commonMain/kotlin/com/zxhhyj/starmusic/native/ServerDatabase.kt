package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.maintenance.MigrationRunner
import com.zxhhyj.starmusic.maintenance.Migrations
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dialect.postgresql.PostgreSqlDialect
import com.zxhhyj.storm.driver.sqlx4k.Sqlx4kDriver
import com.zxhhyj.storm.schema.Table
import com.zxhhyj.storm.schema.boolean
import com.zxhhyj.storm.schema.int
import com.zxhhyj.storm.schema.long
import com.zxhhyj.storm.schema.varchar
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL
import kotlinx.coroutines.runBlocking

/**
 * 数据库句柄。
 *
 * 表结构由 `docs/db/schema.sql` 维护，Storm 只负责读写，不接管建表：
 * `onDatabaseCreate` 留空，`version` 仅用于 Storm 自己的元数据表。
 */
class ServerDatabase(
    val storm: ReadWriteDatabase,
    val postgres: PostgreSQL,
)

internal const val SCHEMA_VERSION: Int = 1

/** 超过这个耗时就打一条 `[sql]` 日志。 */
private const val SLOW_QUERY_MILLIS: Long = 100

/** 账号表。列与 `docs/db/schema.sql` 对齐，只声明仓储实际用到的部分。 */
object UserTable : Table("t_user") {
    val id = varchar("id").primaryKey()
    val status = varchar("status").notNull()
    val passwordHash = varchar("pwd_hash").nullable()
    val quotaBytes = long("quota_bytes").notNull()
    val usedBytes = long("used_bytes").notNull()
    val pendingBytes = long("pending_bytes").notNull()
    val createdAt = long("created_at").notNull()
    val updatedAt = long("updated_at").notNull()
}

/** 会话表。只存 refresh token 的哈希。 */
object SessionTable : Table("t_session") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val refreshHash = varchar("refresh_hash").notNull()
    val deviceId = varchar("device_id").notNull()
    val userAgent = varchar("user_agent").nullable()
    val expiresAt = long("expires_at").notNull()
    val revokedAt = long("revoked_at").nullable()
    val lastSeenAt = long("last_seen_at").notNull()
    val createdAt = long("created_at").notNull()
}

/** 验证码表：只存哈希，一次性，带尝试次数。 */
object CodeTable : Table("t_verify_code") {
    val id = varchar("id").primaryKey()
    val kind = varchar("kind").notNull()
    val target = varchar("target").notNull()
    val purpose = varchar("purpose").notNull()
    val codeHash = varchar("code_hash").notNull()
    val expiresAt = long("expires_at").notNull()
    val attempts = int("attempts").notNull()
    val consumedAt = long("consumed_at").nullable()
    val createdAt = long("created_at").notNull()
}

/** 登录标识表（邮箱 / 手机）。 */
object IdentityTable : Table("t_identity") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val kind = varchar("kind").notNull()
    val value = varchar("value").notNull()
    val verifiedAt = long("verified_at").nullable()
    // storm 现在有原生布尔类型：SQLite 存 0/1，PostgreSQL 是真 BOOLEAN 列。
    val isPrimary = boolean("is_primary").notNull()
    val createdAt = long("created_at").notNull()
}

fun openDatabase(dbUrl: String, dbUser: String, dbPassword: String, role: String): ServerDatabase {
    val executor = PostgreSQL(
        url = dbUrl,
        username = dbUser,
        password = dbPassword,
    )
    val storm = ReadWriteDatabase {
        driver = Sqlx4kDriver(db = executor, dialect = PostgreSqlDialect)
        version = SCHEMA_VERSION
        // 只记慢语句和失败语句：逐条打印会把日志淹掉，这两类才是排查时需要的。
        logger { event ->
            if (event.failed || event.durationMillis >= SLOW_QUERY_MILLIS) {
                println(
                    "[sql] ${event.durationMillis}ms rows=${event.rowsAffected} " +
                        "failed=${event.failed} ${event.sql}"
                )
            }
        }
        onDatabaseCreate { }
        onCreate { }
        onClose { }
    }
    when (role) {
        // 一次性角色：迁移完就返回，由 main 退出
        "migrate" -> migrate(storm)
        // api / worker 只**校验**版本，绝不执行 DDL——多实例同时启动会撞车
        else -> requireSchemaUpToDate(storm)
    }
    return ServerDatabase(storm = storm, postgres = executor)
}

/**
 * 把库推到当前 schema 版本。
 *
 * 只在 `ROLE=migrate` 下执行，必须**先于**任何 api / worker 启动。
 * 早先的做法是每个实例启动都跑一遍：单机时幂等没问题，多实例时会并发 DDL，
 * 一台成功另一台可能卡在 `schema_migrations` 主键冲突上直接启动失败。
 */
private fun migrate(storm: ReadWriteDatabase) {
    val report = runBlocking { MigrationRunner(PgSchemaExecutor(storm), { epochMillis() }).run() }
    when {
        report.nothingToDo -> println("[migrate] schema 已是最新（v${Migrations.CURRENT_VERSION}）")
        report.adoptedBaseline -> println(
            "[migrate] 认领已有库为基线 v${Migrations.BASELINE_VERSION}，" +
                    "已应用增量 ${report.applied}",
        )
        else -> println("[migrate] 已应用迁移 ${report.applied} → v${Migrations.CURRENT_VERSION}")
    }
}

/**
 * 确认 schema 是最新的；落后就直接退出。
 *
 * 为什么要 fail fast 而不是警告后继续：代码按新 schema 写的，库还是旧的时候
 * 会以各种离奇方式出错（列不存在、唯一约束缺失），比启动失败难排查得多。
 */
private fun requireSchemaUpToDate(storm: ReadWriteDatabase) {
    val applied = runBlocking { PgSchemaExecutor(storm).appliedVersions() }
    val current = Migrations.CURRENT_VERSION
    if (applied.contains(current)) {
        println("[migrate] schema v$current 已就绪")
        return
    }
    val behind = Migrations.ALL.map { it.version }.filterNot { it in applied }
    // Kotlin/Native 没有 System.err，直接打 stderr 走 println 即可（进程马上退出）
    println(
        "[migrate] 数据库 schema 落后（已应用 ${applied.sorted()}，缺少 $behind）。\n" +
                "          先跑一次：ROLE=migrate /opt/star-music/bin/star-music-server",
    )
    kotlin.system.exitProcess(1)
}

/** 歌单。表早已存在于 schema，这里补上声明以便用 DSL 读写。 */
object PlaylistTable : Table("t_playlist") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val name = varchar("name").notNull()
    val createdAt = long("created_at").notNull()
    val updatedAt = long("updated_at").notNull()
}

/** 歌单条目。主键是 BIGSERIAL，插入时不指定。 */
object PlaylistTrackTable : Table("t_playlist_track") {
    val id = long("id").primaryKey()
    val playlistId = varchar("playlist_id").notNull()
    val refTrackId = varchar("ref_track_id").nullable()
    val addedAt = long("added_at").notNull()
}

/** 播放上报。 */
object PlayEventTable : Table("t_play_event") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val trackId = varchar("track_id").notNull()
    val playedAt = long("played_at").notNull()
    val positionMs = int("position_ms").notNull()
    val completed = boolean("completed").notNull()
}

/** 曲目表。只声明路由用到的列。 */
object TrackTable : Table("t_track") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val objectKey = varchar("object_key").notNull()
    val previewKey = varchar("preview_key").nullable()
    val coverKey = varchar("cover_key").nullable()
    val title = varchar("title").nullable()
    val artist = varchar("artist").nullable()
    val album = varchar("album").nullable()
    val durationMs = int("duration_ms").nullable()
    val sizeBytes = long("size_bytes").notNull()
    val mime = varchar("mime").notNull()
    val createdAt = long("created_at").notNull()
    val deletedAt = long("deleted_at").nullable()
    val lyrics = varchar("lyrics").nullable()
}

/** 每日流量表。 */
object UsageTable : Table("t_usage_daily") {
    val userId = varchar("user_id")
    val day = varchar("day")
    val bytesOut = long("bytes_out").notNull()
    val bytesIn = long("bytes_in").notNull()
}

/** 套餐表。 */
object PlanTable : Table("t_plan") {
    val code = varchar("code").primaryKey()
    val name = varchar("name").notNull()
    val priceCents = int("price_cents").notNull()
    val quotaBytes = long("quota_bytes").notNull()
    val trafficBytes = long("traffic_bytes").notNull()
    val maxDevices = int("max_devices").notNull()
    val allowStream = boolean("allow_stream").notNull()
    val maxBitrate = int("max_bitrate").notNull()
    val allowDownload = boolean("allow_download").notNull()
    val sortOrder = int("sort_order").notNull()
    /** 下架套餐不再作为新用户/免费档的取值来源。 */
    val active = boolean("active").notNull()
    val durationDays = int("duration_days").notNull()
    val huaweiProductId = varchar("huawei_product_id").nullable()
    val huaweiProductType = varchar("huawei_product_type").notNull()
}

/** 订单表。 */
object OrderTable : Table("t_order") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val plan = varchar("plan").notNull()
    val amountCents = int("amount_cents").notNull()
    val currency = varchar("currency").notNull()
    val channel = varchar("channel").notNull()
    val channelTxn = varchar("channel_txn").nullable()
    val status = varchar("status").notNull()
    val durationDays = int("duration_days").notNull()
    val productId = varchar("product_id").nullable()
    val productType = varchar("product_type").nullable()
    val purchaseToken = varchar("purchase_token").nullable()
    val rawPayload = varchar("raw_payload").nullable()
    val createdAt = long("created_at").notNull()
    val paidAt = long("paid_at").nullable()
    val updatedAt = long("updated_at").notNull()
}

/** 订阅表：一个用户一行。`quota_bytes` 等是开户/续期时拍下的**快照**，不是 join t_plan 得到的实时值。 */
object SubscriptionTable : Table("t_subscription") {
    val userId = varchar("user_id").primaryKey()
    val plan = varchar("plan").notNull()
    val startedAt = long("started_at").notNull()
    val expiresAt = long("expires_at").notNull()
    val source = varchar("source").notNull()
    // ---- 快照 ----
    val quotaBytes = long("quota_bytes").notNull()
    val trafficBytes = long("traffic_bytes").notNull()
    val maxDevices = int("max_devices").notNull()
    val allowStream = boolean("allow_stream").notNull()
    val maxBitrate = int("max_bitrate").notNull()
    val allowDownload = boolean("allow_download").notNull()
    val graceUntil = long("grace_until").notNull()
}

/** 待上传记录表。worker 用它清理超时未完成的占位。 */
object UploadTable : Table("t_upload") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val objectKey = varchar("object_key").notNull()
    val coverKey = varchar("cover_key").nullable()
    val sizeBytes = long("size_bytes").notNull()
    val status = varchar("status").notNull()
    val expiresAt = long("expires_at").notNull()
    val createdAt = long("created_at").notNull()
}

/** 孤儿对象回收队列：上传失败后已写入、但没有曲目引用的对象。 */
object ObjectGcTable : Table("t_object_gc") {
    val objectKey = varchar("object_key").primaryKey()
    val userId = varchar("user_id").notNull()
    val reason = varchar("reason").notNull()
    val attempts = int("attempts").notNull()
    val createdAt = long("created_at").notNull()
}

/** 管理员账号表。与 `t_user` 完全隔离。 */
object AdminTable : Table("t_admin") {
    val id = varchar("id").primaryKey()
    val email = varchar("email").notNull()
    val passwordHash = varchar("pwd_hash").notNull()
    val createdAt = long("created_at").notNull()
    val role = varchar("role").notNull()
    val totpSecret = varchar("totp_secret").nullable()
    val tokenVersion = int("token_version").notNull()
    val disabled = boolean("disabled").notNull()
}

/**
 * 审计日志表。
 *
 * `detail` 在 schema 里是 TEXT 而不是 JSONB：这张表只追加、只按时间倒序读，
 * 从来不做 JSON 内查询，而 TEXT 能避开 ORM 的 JSON 编解码，少一层可能的类型不匹配。
 */
object AuditTable : Table("t_audit") {
    val id = long("id").primaryKey()
    val adminId = varchar("admin_id").notNull()
    val action = varchar("action").notNull()
    val target = varchar("target").nullable()
    val detail = varchar("detail").nullable()
    val createdAt = long("created_at").notNull()
}

/**
 * 设备表。
 *
 * 当前只写入、不限制：每次登录跑一次 upsert 更新 `last_seen`。
 * 设备数上限的判定能力在 `Entitlements.canBindDevice`，由 `DEVICE_LIMIT_ENABLED` 控制是否启用。
 */
object DeviceTable : Table("t_device") {
    val id = varchar("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val name = varchar("name").nullable()
    val lastSeen = long("last_seen").notNull()
    val createdAt = long("created_at").notNull()
}

/** 订阅变更历史：开通、续期、收回都追加，不覆盖。 */
object SubscriptionEventTable : Table("t_subscription_event") {
    val id = long("id").primaryKey()
    val userId = varchar("user_id").notNull()
    val action = varchar("action").notNull()
    val plan = varchar("plan").nullable()
    val days = int("days").nullable()
    val startedAt = long("started_at").nullable()
    val expiresAt = long("expires_at").nullable()
    val source = varchar("source").nullable()
    val adminId = varchar("admin_id").nullable()
    val detail = varchar("detail").nullable()
    val createdAt = long("created_at").notNull()
}

/** 运维任务运行记录。 */
object OpsRunTable : Table("t_ops_run") {
    val id = long("id").primaryKey()
    val kind = varchar("kind").notNull()
    val status = varchar("status").notNull()
    val summary = varchar("summary").nullable()
    val triggeredBy = varchar("triggered_by").nullable()
    val startedAt = long("started_at").notNull()
    val finishedAt = long("finished_at").nullable()
}

/** 公告。 */
object AnnouncementTable : Table("t_announcement") {
    val id = varchar("id").primaryKey()
    val title = varchar("title").notNull()
    val content = varchar("content").notNull()
    val active = boolean("active").notNull()
    val publishedAt = long("published_at").nullable()
    val expiresAt = long("expires_at").nullable()
    val createdBy = varchar("created_by").nullable()
    val createdAt = long("created_at").notNull()
    val updatedAt = long("updated_at").notNull()
}

/** 可自定义的验证码邮件模板。 */
object EmailTemplateTable : Table("t_email_template") {
    val code = varchar("code").primaryKey()
    val subject = varchar("subject").notNull()
    val textBody = varchar("text_body").notNull()
    val htmlBody = varchar("html_body").notNull()
    val updatedAt = long("updated_at").notNull()
}

/** 取可空列的统一写法，避免每个仓储各写一份私有扩展。 */
internal fun <T> com.zxhhyj.storm.dsl.QueryBuilder.ResultSet.getOrNull(
    column: com.zxhhyj.storm.schema.Column<T?, *>,
): T? = this[column]
