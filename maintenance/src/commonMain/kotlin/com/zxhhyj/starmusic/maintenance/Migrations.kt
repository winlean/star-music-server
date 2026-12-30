package com.zxhhyj.starmusic.maintenance

/**
 * 一条 schema 迁移。
 *
 * 为什么不引 Flyway/Liquibase：服务端是 Kotlin/Native 二进制，跑在精简镜像里，
 * 多一个 JVM 迁移工具就多一层部署负担；这套需求（少量 DDL、单实例、启动时执行）
 * 用一个表 + 一个循环就够了。
 */
data class SchemaMigration(
    val version: Int,
    val name: String,
    /** 按顺序执行的语句；空表示"基线"，只登记不执行。 */
    val statements: List<String>,
    /**
     * 是否允许出现"没有 IF EXISTS 关键字、但本身可重放"的语句。
     *
     * 默认 false：绝大多数迁移应该靠 `IF EXISTS` / `IF NOT EXISTS` 保证幂等。
     * 只有**带条件的回填**（`UPDATE … WHERE 某个哨兵值`）才需要打开——它第二次执行匹配不到行，
     * 天然是 no-op，但关键字检查看不出来。打开时必须在这里写清楚为什么。
     */
    val allowsGuardedBackfill: Boolean = false,
)

/**
 * schema 迁移清单。
 *
 * **基线约定**：`docs/db/schema.sql` 负责把空库一次建成"当前形状"（docker 的 initdb 会跑它）。
 * 所以 0001 是空语句的基线，只为在 `schema_migrations` 里留个锚点；
 * 之后每次改 schema，既要更新 `schema.sql`（新库直接就是最终形状），
 * 也要在这里追加一条增量（老库靠它追上来）。
 *
 * 每条迁移都必须是**幂等**的：老库可能已经手工改过，重复执行不能炸。
 * 因此只允许 `IF EXISTS` / `IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS` 这类写法。
 */
object Migrations {

    const val BASELINE_VERSION: Int = 1

    val ALL: List<SchemaMigration> = listOf(
        SchemaMigration(
            version = 1,
            name = "baseline",
            statements = emptyList(),
        ),
        SchemaMigration(
            version = 2,
            name = "audit detail as text + reconcile indexes",
            statements = listOf(
                // t_audit.detail 由 JSONB 改 TEXT：这张表只追加、只按时间倒序读，从不做 JSON 内查询，
                // TEXT 能避开 ORM 的 JSON 编解码。`IF EXISTS` 让缺表的库也能安全跑过。
                "ALTER TABLE IF EXISTS t_audit ALTER COLUMN detail TYPE TEXT USING detail::text",
                "CREATE INDEX IF NOT EXISTS idx_audit_created ON t_audit (created_at DESC)",
                // 存储对账要按 user_id 逐页遍历，没有索引会退化成全表扫
                "CREATE INDEX IF NOT EXISTS idx_track_user ON t_track (user_id)",
            ),
        ),
        SchemaMigration(
            version = 3,
            name = "ensure pg_trgm for title search index",
            statements = listOf(
                // t_track.title 的 GIN 索引用 gin_trgm_ops，它由 pg_trgm 提供。
                // 老 schema 没有建这个扩展，在纯净的 PostgreSQL 上会失败在
                // `operator class "gin_trgm_ops" does not exist`。
                "CREATE EXTENSION IF NOT EXISTS pg_trgm",
            ),
        ),
        SchemaMigration(
            version = 4,
            name = "subscription holds an entitlement snapshot",
            statements = listOf(
                // 额度语义：套餐是价目表，订阅是合同。
                // 后台改 t_plan 只影响之后的开户/续期；期内用户用的是开户那一刻的快照，
                // 不会被"悄悄降级"。下面这些列就是那张快照。
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS quota_bytes BIGINT NOT NULL DEFAULT 2147483648",
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS traffic_bytes BIGINT NOT NULL DEFAULT 1073741824",
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS max_devices INT NOT NULL DEFAULT 1",
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS allow_stream BOOLEAN NOT NULL DEFAULT FALSE",
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS max_bitrate INT NOT NULL DEFAULT 0",
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS allow_download BOOLEAN NOT NULL DEFAULT TRUE",
                // 宽限期：只有当"续期落到更小的套餐、且用户已经超额"时才设，
                // 给 7 天让用户删文件或升级，而不是续费当天就不能上传。
                "ALTER TABLE IF EXISTS t_subscription ADD COLUMN IF NOT EXISTS grace_until BIGINT NOT NULL DEFAULT 0",
                // 回填：已有订阅按当前 t_plan 拍一张快照。
                // 只补那些还停在默认值上的行（quota_bytes 等于 free 的 2GB），避免覆盖真实快照。
                "UPDATE t_subscription s SET " +
                        "quota_bytes = p.quota_bytes, traffic_bytes = p.traffic_bytes, " +
                        "max_devices = p.max_devices, allow_stream = p.allow_stream, " +
                        "max_bitrate = p.max_bitrate, allow_download = p.allow_download " +
                        "FROM t_plan p WHERE p.code = s.plan AND s.quota_bytes = 2147483648",
            ),
            // 回填带哨兵条件：只处理还停在默认值上的行，第二次执行匹配不到任何行。
            allowsGuardedBackfill = true,
        ),
        SchemaMigration(
            version = 5,
            name = "sync user storage quota from subscription snapshot",
            statements = listOf(
                // t_user.quota_bytes 之前从来没跟着套餐走过（注册时直接用 DB 默认的 2GB），
                // 这里把有订阅的用户对齐到他们订阅快照上的额度。
                // 只处理"当前用量还没超过快照额度"的行：迁移不该凭空造出一批超额用户。
                "UPDATE t_user u SET quota_bytes = s.quota_bytes " +
                        "FROM t_subscription s " +
                        "WHERE s.user_id = u.id " +
                        "AND u.quota_bytes <> s.quota_bytes " +
                        "AND u.used_bytes <= s.quota_bytes",
            ),
            allowsGuardedBackfill = true,
        ),
        SchemaMigration(
            version = 6,
            name = "rename plans to free/go/plus and shrink quotas",
            statements = listOf(
                // 新套餐先落库：lite→go、lossless→plus，额度收到 1/5/20 GB。
                // 总量按 100GB 的桶算，单用户最多 20GB。
                "INSERT INTO t_plan (code, name, price_cents, quota_bytes, traffic_bytes, " +
                        "max_devices, allow_stream, max_bitrate, allow_download, sort_order) VALUES " +
                        "('go', 'Go', 500, 5368709120, 21474836480, 3, TRUE, 320000, TRUE, 1), " +
                        "('plus', 'Plus', 1200, 21474836480, 64424509440, 5, TRUE, 0, TRUE, 2) " +
                        "ON CONFLICT (code) DO NOTHING",
                // free 档也一起收：1GB 空间、1GB 流量（它不能在线播放，这 1GB 只用于下载）
                "UPDATE t_plan SET name = 'Free', quota_bytes = 1073741824, " +
                        "traffic_bytes = 1073741824 WHERE code = 'free'",
                // 存量订阅改指到新 code（外键只允许指向已存在的套餐，所以上一步必须先跑）
                "UPDATE t_subscription SET plan = 'go' WHERE plan = 'lite'",
                "UPDATE t_subscription SET plan = 'plus' WHERE plan = 'lossless'",
                // 老套餐确认没人引用后再删
                "DELETE FROM t_plan WHERE code IN ('lite', 'lossless') " +
                        "AND NOT EXISTS (SELECT 1 FROM t_subscription s WHERE s.plan = t_plan.code)",
            ),
            allowsGuardedBackfill = true,
        ),
        SchemaMigration(
            version = 7,
            name = "media node leases and one-shot upload grants",
            statements = listOf(
                """
                CREATE TABLE IF NOT EXISTS t_media_node (
                    id                        TEXT PRIMARY KEY,
                    origin                    TEXT NOT NULL UNIQUE,
                    capacity_bytes_per_second BIGINT NOT NULL CHECK (capacity_bytes_per_second > 0),
                    lease_until               BIGINT NOT NULL CHECK (lease_until >= 0),
                    active_uploads            INT NOT NULL DEFAULT 0 CHECK (active_uploads >= 0),
                    active_streams            INT NOT NULL DEFAULT 0 CHECK (active_streams >= 0),
                    upload_bytes_per_second   BIGINT NOT NULL DEFAULT 0 CHECK (upload_bytes_per_second >= 0),
                    download_bytes_per_second BIGINT NOT NULL DEFAULT 0 CHECK (download_bytes_per_second >= 0),
                    reserved_uploads          INT NOT NULL DEFAULT 0 CHECK (reserved_uploads >= 0),
                    reserved_streams          INT NOT NULL DEFAULT 0 CHECK (reserved_streams >= 0),
                    upload_reserved_until     BIGINT NOT NULL DEFAULT 0 CHECK (upload_reserved_until >= 0),
                    stream_reserved_until     BIGINT NOT NULL DEFAULT 0 CHECK (stream_reserved_until >= 0)
                )
                """.trimIndent(),
                """
                CREATE TABLE IF NOT EXISTS t_media_upload_grant (
                    ticket_digest TEXT PRIMARY KEY CHECK (char_length(ticket_digest) BETWEEN 1 AND 128),
                    user_id       TEXT NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
                    node_id       TEXT NOT NULL REFERENCES t_media_node (id) ON DELETE CASCADE,
                    size_bytes    BIGINT NOT NULL CHECK (size_bytes > 0),
                    expires_at    BIGINT NOT NULL,
                    claimed_at    BIGINT
                )
                """.trimIndent(),
                "CREATE INDEX IF NOT EXISTS idx_media_grant_expiry ON t_media_upload_grant (expires_at)",
                "CREATE INDEX IF NOT EXISTS idx_media_grant_user_pending ON t_media_upload_grant (user_id, expires_at) WHERE claimed_at IS NULL",
            ),
        ),
        SchemaMigration(
            version = 8,
            name = "unify media access: stream and download are one permission",
            statements = listOf(
                // 方案 A：播放与下载交付同一个原始文件，带宽成本一致，因此不再区分「能听不能存」。
                // 只要两个开关有一个为真就统一成同时为真，存量套餐与订阅快照一并收敛。
                "UPDATE t_plan SET allow_stream = TRUE, allow_download = TRUE " +
                        "WHERE allow_stream <> allow_download",
                "UPDATE t_subscription SET allow_stream = TRUE, allow_download = TRUE " +
                        "WHERE allow_stream <> allow_download",
            ),
            allowsGuardedBackfill = true,
        ),
        SchemaMigration(
            version = 9,
            name = "play events, track lyrics",
            statements = listOf(
                // 播放上报：只追加、只按用户+时间倒序读，不参与任何联表。
                "CREATE TABLE IF NOT EXISTS t_play_event (" +
                        "id TEXT PRIMARY KEY, " +
                        "user_id TEXT NOT NULL REFERENCES t_user (id) ON DELETE CASCADE, " +
                        "track_id TEXT NOT NULL, " +
                        "played_at BIGINT NOT NULL, " +
                        "position_ms INT NOT NULL DEFAULT 0, " +
                        "completed BOOLEAN NOT NULL DEFAULT FALSE)",
                "CREATE INDEX IF NOT EXISTS idx_play_event_user ON t_play_event (user_id, played_at DESC)",
                // 歌词直接存在曲目行上：一歌一词，没有多版本需求，单独建表只会多一次 join。
                "ALTER TABLE IF EXISTS t_track ADD COLUMN IF NOT EXISTS lyrics TEXT",
            ),
        ),
        SchemaMigration(
            version = 10,
            name = "orphan object gc queue",
            statements = listOf(
                // 提交失败时封面可能已经写入；删除失败要有可重试的记录，worker 才能最终回收。
                "CREATE TABLE IF NOT EXISTS t_object_gc (" +
                        "object_key TEXT PRIMARY KEY, " +
                        "user_id TEXT NOT NULL REFERENCES t_user (id) ON DELETE CASCADE, " +
                        "reason TEXT NOT NULL, " +
                        "attempts INT NOT NULL DEFAULT 0, " +
                        "created_at BIGINT NOT NULL)",
                "CREATE INDEX IF NOT EXISTS idx_object_gc_created ON t_object_gc (created_at)",
            ),
        ),
        SchemaMigration(
            version = 11,
            name = "upload cover key",
            statements = listOf(
                // Worker 清理超时上传时也需要知道已写入的封面对象。
                "ALTER TABLE t_upload ADD COLUMN IF NOT EXISTS cover_key TEXT",
            ),
        ),
        SchemaMigration(
            version = 12,
            name = "admin console extensions",
            statements = listOf(
                // 管理员角色、令牌版本、禁用开关；totp_secret 已在基线 schema 中。
                "ALTER TABLE IF EXISTS t_admin ADD COLUMN IF NOT EXISTS role TEXT NOT NULL DEFAULT 'admin'",
                "ALTER TABLE IF EXISTS t_admin ADD COLUMN IF NOT EXISTS token_version INT NOT NULL DEFAULT 0",
                "ALTER TABLE IF EXISTS t_admin ADD COLUMN IF NOT EXISTS disabled BOOLEAN NOT NULL DEFAULT FALSE",
                // 老库没有角色时，把最早创建的管理员提升为 owner，保证后台仍可管理管理员账号。
                "UPDATE t_admin SET role = 'owner' WHERE id = " +
                    "(SELECT id FROM t_admin ORDER BY created_at ASC LIMIT 1) " +
                    "AND NOT EXISTS (SELECT 1 FROM t_admin WHERE role = 'owner')",
                // 订阅变更历史。
                "CREATE TABLE IF NOT EXISTS t_subscription_event (" +
                    "id BIGSERIAL PRIMARY KEY, " +
                    "user_id TEXT NOT NULL REFERENCES t_user (id) ON DELETE CASCADE, " +
                    "action TEXT NOT NULL, plan TEXT, days INT, " +
                    "started_at BIGINT, expires_at BIGINT, source TEXT, " +
                    "admin_id TEXT, detail TEXT, created_at BIGINT NOT NULL)",
                "CREATE INDEX IF NOT EXISTS idx_subscription_event_user " +
                    "ON t_subscription_event (user_id, id DESC)",
                // 运维任务运行记录。
                "CREATE TABLE IF NOT EXISTS t_ops_run (" +
                    "id BIGSERIAL PRIMARY KEY, kind TEXT NOT NULL, status TEXT NOT NULL, " +
                    "summary TEXT, triggered_by TEXT, started_at BIGINT NOT NULL, finished_at BIGINT)",
                "CREATE INDEX IF NOT EXISTS idx_ops_run_started ON t_ops_run (started_at DESC)",
                // 公告与邮件模板。
                "CREATE TABLE IF NOT EXISTS t_announcement (" +
                    "id TEXT PRIMARY KEY, title TEXT NOT NULL, content TEXT NOT NULL, " +
                    "active BOOLEAN NOT NULL DEFAULT TRUE, published_at BIGINT, expires_at BIGINT, " +
                    "created_by TEXT, created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL)",
                "CREATE TABLE IF NOT EXISTS t_email_template (" +
                    "code TEXT PRIMARY KEY, subject TEXT NOT NULL, text_body TEXT NOT NULL, " +
                    "html_body TEXT NOT NULL, updated_at BIGINT NOT NULL)",
            ),
            allowsGuardedBackfill = true,
        ),
        SchemaMigration(
            version = 13,
            name = "in-app purchase plans and orders",
            statements = listOf(
                "ALTER TABLE IF EXISTS t_plan ADD COLUMN IF NOT EXISTS duration_days INT NOT NULL DEFAULT 30",
                "ALTER TABLE IF EXISTS t_plan ADD COLUMN IF NOT EXISTS huawei_product_id TEXT",
                "ALTER TABLE IF EXISTS t_plan ADD COLUMN IF NOT EXISTS huawei_product_type TEXT NOT NULL DEFAULT 'non_renewable'",
                "ALTER TABLE IF EXISTS t_order DROP CONSTRAINT IF EXISTS t_order_channel_check",
                "ALTER TABLE IF EXISTS t_order ADD CONSTRAINT t_order_channel_check " +
                    "CHECK (channel IN ('huawei_iap', 'wechat', 'alipay', 'apple', 'manual'))",
                "ALTER TABLE IF EXISTS t_order ADD COLUMN IF NOT EXISTS duration_days INT NOT NULL DEFAULT 30",
                "ALTER TABLE IF EXISTS t_order ADD COLUMN IF NOT EXISTS product_id TEXT",
                "ALTER TABLE IF EXISTS t_order ADD COLUMN IF NOT EXISTS product_type TEXT",
                "ALTER TABLE IF EXISTS t_order ADD COLUMN IF NOT EXISTS purchase_token TEXT",
                "ALTER TABLE IF EXISTS t_order ADD COLUMN IF NOT EXISTS raw_payload TEXT",
                "ALTER TABLE IF EXISTS t_order ADD COLUMN IF NOT EXISTS updated_at BIGINT NOT NULL DEFAULT 0",
                "CREATE INDEX IF NOT EXISTS idx_order_purchase_token " +
                    "ON t_order (channel, purchase_token) WHERE purchase_token IS NOT NULL",
            ),
        ),
        SchemaMigration(
            version = 14,
            name = "security policy, budgets and media leases",
            statements = listOf(
                "CREATE TABLE IF NOT EXISTS t_security_policy (id INT PRIMARY KEY CHECK (id = 1), revision BIGINT NOT NULL, policy TEXT NOT NULL)",
                "CREATE TABLE IF NOT EXISTS t_security_rate (subject TEXT PRIMARY KEY, hits INT NOT NULL, expires BIGINT NOT NULL)",
                "CREATE INDEX IF NOT EXISTS idx_security_rate_expiry ON t_security_rate (expires)",
                "CREATE TABLE IF NOT EXISTS t_security_mail (id BIGSERIAL PRIMARY KEY, recipient TEXT NOT NULL, sent_at BIGINT NOT NULL)",
                "CREATE INDEX IF NOT EXISTS idx_security_mail_time ON t_security_mail (sent_at)",
                "CREATE TABLE IF NOT EXISTS t_security_transfer (id TEXT PRIMARY KEY, account TEXT NOT NULL, kind TEXT NOT NULL, expires BIGINT NOT NULL)",
                "CREATE INDEX IF NOT EXISTS idx_security_transfer_account ON t_security_transfer (account, kind, expires)",
                "CREATE INDEX IF NOT EXISTS idx_security_transfer_expiry ON t_security_transfer (expires)",
                "CREATE TABLE IF NOT EXISTS t_security_sample (instance TEXT NOT NULL, day_start BIGINT NOT NULL, requests BIGINT NOT NULL, limited BIGINT NOT NULL, pressure INT NOT NULL, is_data BOOLEAN NOT NULL, sampled BIGINT NOT NULL, PRIMARY KEY (instance, day_start))",
            ),
        ),
        SchemaMigration(
            version = 15,
            name = "free tier inactive storage notice and cleanup state",
            statements = listOf(
                """
                CREATE TABLE IF NOT EXISTS t_free_storage_notice (
                    user_id            TEXT PRIMARY KEY REFERENCES t_user (id) ON DELETE CASCADE,
                    activity_anchor_at BIGINT NOT NULL,
                    notice_30d_sent_at BIGINT,
                    notice_7d_sent_at  BIGINT,
                    released_at        BIGINT,
                    updated_at         BIGINT NOT NULL
                )
                """.trimIndent(),
                "CREATE INDEX IF NOT EXISTS idx_free_storage_notice_updated ON t_free_storage_notice (updated_at)",
            ),
        ),
        SchemaMigration(
            version = 16,
            name = "admin webauthn passkeys and challenges",
            statements = listOf(
                """
                CREATE TABLE IF NOT EXISTS t_admin_passkey (
                    credential_id TEXT PRIMARY KEY,
                    admin_id      TEXT   NOT NULL REFERENCES t_admin (id) ON DELETE CASCADE,
                    label         TEXT   NOT NULL DEFAULT '',
                    public_key    TEXT   NOT NULL,
                    sign_count    BIGINT NOT NULL DEFAULT 0,
                    transports    TEXT   NOT NULL DEFAULT '',
                    created_at    BIGINT NOT NULL,
                    last_used_at  BIGINT
                )
                """.trimIndent(),
                "CREATE INDEX IF NOT EXISTS idx_admin_passkey_admin ON t_admin_passkey (admin_id)",
                """
                CREATE TABLE IF NOT EXISTS t_admin_webauthn_challenge (
                    challenge  TEXT PRIMARY KEY,
                    purpose    TEXT   NOT NULL CHECK (purpose IN ('register', 'login')),
                    admin_id   TEXT,
                    expires_at BIGINT NOT NULL,
                    created_at BIGINT NOT NULL
                )
                """.trimIndent(),
                "CREATE INDEX IF NOT EXISTS idx_admin_webauthn_challenge_exp ON t_admin_webauthn_challenge (expires_at)",
            ),
        ),
    )

    /** 当前代码期望的 schema 版本。 */
    val CURRENT_VERSION: Int = ALL.maxOf { it.version }

    /** 纯函数：算出还要执行的迁移，按版本升序。 */
    fun pending(applied: Set<Int>): List<SchemaMigration> =
        ALL.filter { it.version !in applied }.sortedBy { it.version }

    fun of(version: Int): SchemaMigration? = ALL.firstOrNull { it.version == version }
}

/** 迁移执行器的存储抽象。放在领域层，`server-native` 用 PostgreSQL 实现，测试用内存实现。 */
interface SchemaExecutor {
    /** 确保 `schema_migrations` 表存在（本身必须幂等）。 */
    suspend fun ensureMigrationTable()

    /** 已登记的版本号。 */
    suspend fun appliedVersions(): Set<Int>

    /** 业务表是否已经建好（用来区分"空库"和"老库"）。 */
    suspend fun hasBaselineTables(): Boolean

    /** 执行一条 DDL。 */
    suspend fun execute(statement: String)

    /** 登记一条已执行的迁移。 */
    suspend fun record(version: Int, name: String, now: Long)
}

/** 迁移结果，供启动日志打印。 */
data class MigrationReport(
    val adoptedBaseline: Boolean,
    val applied: List<Int>,
) {
    val nothingToDo: Boolean get() = applied.isEmpty() && !adoptedBaseline
}

/**
 * 启动时把库推到 [Migrations.CURRENT_VERSION]。
 *
 * 三种情形：
 * 1. **空库**：没有业务表 → 报错。建表是 `schema.sql` 的职责，不在运行时重复一份 DDL
 *    （两份定义必然漂移，而建表出错是最难排查的一类问题）。
 * 2. **老库**（有业务表但没有迁移记录）：认领基线，然后只跑基线之后的增量。
 * 3. **已纳管**：跑剩下的增量。
 */
class MigrationRunner(
    private val executor: SchemaExecutor,
    private val nowMillis: () -> Long,
) {

    suspend fun run(): MigrationReport {
        executor.ensureMigrationTable()
        var applied = executor.appliedVersions()

        var adoptedBaseline = false
        if (applied.isEmpty()) {
            if (!executor.hasBaselineTables()) {
                error(
                    "database has no schema: run docs/db/schema.sql first " +
                            "(docker compose mounts it as initdb)",
                )
            }
            // 老库：它本来就是按基线建的，直接认领，不再执行基线语句。
            executor.record(Migrations.BASELINE_VERSION, "baseline (adopted)", nowMillis())
            applied = applied + Migrations.BASELINE_VERSION
            adoptedBaseline = true
        }

        val executed = mutableListOf<Int>()
        for (migration in Migrations.pending(applied)) {
            for (statement in migration.statements) {
                executor.execute(statement)
            }
            executor.record(migration.version, migration.name, nowMillis())
            executed += migration.version
        }
        return MigrationReport(adoptedBaseline, executed)
    }
}
