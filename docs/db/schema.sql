-- Star Music · PostgreSQL 16 schema
-- 约定：
--   * 时间统一 BIGINT（epoch millis），跨语言无歧义，也不依赖时区设置。
--   * 主键统一 TEXT（base64url 随机串），不用自增：避免被枚举，也方便将来分库。
--   * 金额一律「分」，整数存储，不用浮点。
--   * 软删除用 deleted_at，物理删除交给 worker。

-- 扩展：t_track.title 的模糊搜索索引用到 gin_trgm_ops，它由 pg_trgm 提供。
-- 少了这一句，schema 在干净的 PostgreSQL 上会直接失败在
-- `operator class "gin_trgm_ops" does not exist`（踩过）。
CREATE EXTENSION IF NOT EXISTS pg_trgm;

-- ---------------------------------------------------------------- 账号

CREATE TABLE IF NOT EXISTS t_user (
    id            TEXT PRIMARY KEY,
    status        TEXT        NOT NULL DEFAULT 'active'
                              CHECK (status IN ('active', 'disabled')),
    pwd_hash      TEXT,                              -- Argon2id；将来 passkey-only 时可为空
    plan          TEXT        NOT NULL DEFAULT 'free',
    quota_bytes   BIGINT      NOT NULL DEFAULT 2147483648,
    used_bytes    BIGINT      NOT NULL DEFAULT 0,    -- 每日对账修正
    pending_bytes BIGINT      NOT NULL DEFAULT 0,    -- 上传中预占，防止并发超卖
    created_at    BIGINT      NOT NULL,
    updated_at    BIGINT      NOT NULL
);

-- 登录标识：邮箱 / 手机，可多个；将来加第三方也只是新增 kind
CREATE TABLE IF NOT EXISTS t_identity (
    id          TEXT PRIMARY KEY,
    user_id     TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    kind        TEXT   NOT NULL CHECK (kind IN ('email', 'phone')),
    value       TEXT   NOT NULL,                     -- 邮箱小写；手机 E.164
    value_hash  TEXT,                                -- 手机号 HMAC，用于唯一索引与查重
    verified_at BIGINT,
    is_primary  BOOLEAN NOT NULL DEFAULT FALSE,
    created_at  BIGINT NOT NULL,
    UNIQUE (kind, value)
);

CREATE INDEX IF NOT EXISTS idx_identity_user ON t_identity (user_id);

-- 验证码：只存哈希，一次性，带尝试次数
CREATE TABLE IF NOT EXISTS t_verify_code (
    id          TEXT PRIMARY KEY,
    kind        TEXT   NOT NULL DEFAULT 'email',
    target      TEXT   NOT NULL,
    purpose     TEXT   NOT NULL CHECK (purpose IN ('register', 'login', 'reset', 'bind')),
    code_hash   TEXT   NOT NULL,
    expires_at  BIGINT NOT NULL,
    attempts    INT    NOT NULL DEFAULT 0,
    consumed_at BIGINT,
    created_at  BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_code_lookup
    ON t_verify_code (target, purpose, created_at DESC);

-- 会话：只存 refresh token 的哈希
CREATE TABLE IF NOT EXISTS t_session (
    id           TEXT PRIMARY KEY,
    user_id      TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    refresh_hash TEXT   NOT NULL UNIQUE,
    device_id    TEXT   NOT NULL,
    user_agent   TEXT,
    expires_at   BIGINT NOT NULL,
    revoked_at   BIGINT,
    last_seen_at BIGINT NOT NULL,
    created_at   BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_session_user ON t_session (user_id) WHERE revoked_at IS NULL;

CREATE TABLE IF NOT EXISTS t_device (
    id         TEXT PRIMARY KEY,
    user_id    TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    name       TEXT,
    last_seen  BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);

-- ---------------------------------------------------------------- 曲库

CREATE TABLE IF NOT EXISTS t_track (
    id           TEXT PRIMARY KEY,
    user_id      TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    object_key   TEXT   NOT NULL,                    -- 原文件
    preview_key  TEXT,                               -- 320k AAC
    cover_key    TEXT,
    size_bytes   BIGINT NOT NULL,
    sha256       TEXT,
    title        TEXT,
    artist       TEXT,
    album        TEXT,
    album_artist TEXT,
    genre        TEXT,
    year         INT,
    track_no     INT,
    disc_no      INT,
    duration_ms  INT,
    bitrate      INT,
    sample_rate  INT,
    channels     INT,
    mime         TEXT   NOT NULL,
    created_at   BIGINT NOT NULL,
    deleted_at   BIGINT,
    lyrics          TEXT
);

-- 同一用户重复上传同一文件直接秒传
CREATE UNIQUE INDEX IF NOT EXISTS uq_track_sha
    ON t_track (user_id, sha256) WHERE sha256 IS NOT NULL AND deleted_at IS NULL;

CREATE INDEX IF NOT EXISTS idx_track_user   ON t_track (user_id, created_at DESC) WHERE deleted_at IS NULL;
CREATE INDEX IF NOT EXISTS idx_track_album  ON t_track (user_id, album, disc_no, track_no);
CREATE INDEX IF NOT EXISTS idx_track_title  ON t_track USING gin (title gin_trgm_ops);

-- 上传会话：pre sign 时预占配额，超时由 worker 清理
CREATE TABLE IF NOT EXISTS t_upload (
    id         TEXT PRIMARY KEY,
    user_id    TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    object_key TEXT   NOT NULL,
    cover_key  TEXT,
    size_bytes BIGINT NOT NULL,
    status     TEXT   NOT NULL DEFAULT 'pending'
                      CHECK (status IN ('pending', 'done', 'cancelled')),
    expires_at BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_upload_pending ON t_upload (status, expires_at);

-- 待回收对象：上传失败/提交失败时已写入但无人引用的对象（目前是封面）。
-- 删除失败不能丢信息，落一行交给 worker 重试；object_key 唯一，重复入队是 no-op。
CREATE TABLE IF NOT EXISTS t_object_gc (
    object_key TEXT PRIMARY KEY,
    user_id    TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    reason     TEXT   NOT NULL,
    attempts   INT    NOT NULL DEFAULT 0,
    created_at BIGINT NOT NULL
);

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
);

CREATE TABLE IF NOT EXISTS t_media_upload_grant (
    ticket_digest TEXT PRIMARY KEY CHECK (char_length(ticket_digest) BETWEEN 1 AND 128),
    user_id       TEXT NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    node_id       TEXT NOT NULL REFERENCES t_media_node (id) ON DELETE CASCADE,
    size_bytes    BIGINT NOT NULL CHECK (size_bytes > 0),
    expires_at    BIGINT NOT NULL,
    claimed_at    BIGINT
);

CREATE INDEX IF NOT EXISTS idx_media_grant_expiry ON t_media_upload_grant (expires_at);
CREATE INDEX IF NOT EXISTS idx_media_grant_user_pending ON t_media_upload_grant (user_id, expires_at) WHERE claimed_at IS NULL;

CREATE TABLE IF NOT EXISTS t_playlist (
    id         TEXT PRIMARY KEY,
    user_id    TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    name       TEXT   NOT NULL,
    created_at BIGINT NOT NULL,
    updated_at BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS t_playlist_track (
    id           BIGSERIAL PRIMARY KEY,
    playlist_id  TEXT   NOT NULL REFERENCES t_playlist (id) ON DELETE CASCADE,
    track_key    TEXT   NOT NULL DEFAULT '',
    ref_track_id TEXT REFERENCES t_track (id) ON DELETE SET NULL,
    title        TEXT,
    artist       TEXT,
    album        TEXT,
    source_id    TEXT,
    added_at     BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_pt_playlist ON t_playlist_track (playlist_id);

-- 播放上报：只追加，按用户+时间倒序读
CREATE TABLE IF NOT EXISTS t_play_event (
    id          TEXT PRIMARY KEY,
    user_id     TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    track_id    TEXT   NOT NULL,
    played_at   BIGINT NOT NULL,
    position_ms INT    NOT NULL DEFAULT 0,
    completed   BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE INDEX IF NOT EXISTS idx_play_event_user ON t_play_event (user_id, played_at DESC);

-- ---------------------------------------------------------------- 计费

-- 每日流量：限速与结算依据
CREATE TABLE IF NOT EXISTS t_usage_daily (
    user_id   TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    day       DATE   NOT NULL,
    bytes_out BIGINT NOT NULL DEFAULT 0,
    bytes_in  BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (user_id, day)
);

-- 套餐配置：后台可改，避免做活动就要发版
CREATE TABLE IF NOT EXISTS t_plan (
    code                TEXT PRIMARY KEY,                  -- free | go | plus
    name                TEXT    NOT NULL,
    price_cents         INT     NOT NULL DEFAULT 0,
    quota_bytes         BIGINT  NOT NULL,
    traffic_bytes       BIGINT  NOT NULL,                  -- 每月下行额度
    max_devices         INT     NOT NULL DEFAULT 1,
    allow_stream        BOOLEAN NOT NULL DEFAULT TRUE,
    max_bitrate         INT     NOT NULL DEFAULT 320000,   -- 0 表示允许无损
    allow_download      BOOLEAN NOT NULL DEFAULT TRUE,
    sort_order          INT     NOT NULL DEFAULT 0,
    active              BOOLEAN NOT NULL DEFAULT TRUE,
    duration_days       INT     NOT NULL DEFAULT 30,
    huawei_product_id   TEXT,
    huawei_product_type TEXT    NOT NULL DEFAULT 'non_renewable'
                                CHECK (huawei_product_type IN ('consumable', 'non_renewable', 'auto_renewable'))
);

-- 套餐配置：后台可改，避免做活动就要发版。
-- 额度按「总容量 100GB 的桶」来定：单用户最多 20GB，所以 plus 最多 5 个人就填满。
INSERT INTO t_plan (code, name, price_cents, quota_bytes, traffic_bytes,
                    max_devices, allow_stream, max_bitrate, allow_download, sort_order)
VALUES
    ('free', 'Free', 0,    1073741824,  1073741824,  1, TRUE,  0,      TRUE, 0),
    ('go',   'Go',   500,  5368709120,  21474836480, 3, TRUE,  320000, TRUE, 1),
    ('plus', 'Plus', 1200, 21474836480, 64424509440, 5, TRUE,  0,      TRUE, 2)
ON CONFLICT (code) DO NOTHING;

-- 订阅。**额度是开户/续期时的快照**，不是每次去 join t_plan：
-- 后台调套餐不该把存量用户"偷偷降级"，用户买的时候看到多少就是多少，续期时才按当时的 t_plan 重新快照。
CREATE TABLE IF NOT EXISTS t_subscription (
    user_id        TEXT PRIMARY KEY REFERENCES t_user (id) ON DELETE CASCADE,
    plan           TEXT   NOT NULL REFERENCES t_plan (code),
    started_at     BIGINT NOT NULL,
    expires_at     BIGINT NOT NULL,
    source         TEXT   NOT NULL DEFAULT 'kaus',    -- kaus | manual | redeem | huawei_iap | wechat | alipay

    -- ---- 以下为快照字段（grant 时从 t_plan 拷进来）----
    quota_bytes    BIGINT  NOT NULL DEFAULT 2147483648,
    traffic_bytes  BIGINT  NOT NULL DEFAULT 1073741824,
    max_devices    INT     NOT NULL DEFAULT 1,
    allow_stream   BOOLEAN NOT NULL DEFAULT FALSE,
    max_bitrate    INT     NOT NULL DEFAULT 0,
    allow_download BOOLEAN NOT NULL DEFAULT TRUE,

    -- 降额宽限：改动导致额度变小时，在这个时间点之前仍允许继续上传（只读不写要有个过渡）
    grace_until    BIGINT  NOT NULL DEFAULT 0
);

-- 订单：UNIQUE(channel, channel_txn) 是回调/验单幂等的关键
CREATE TABLE IF NOT EXISTS t_order (
    id             TEXT PRIMARY KEY,
    user_id        TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    plan           TEXT   NOT NULL REFERENCES t_plan (code),
    amount_cents   INT    NOT NULL,
    currency       TEXT   NOT NULL DEFAULT 'CNY',
    channel        TEXT   NOT NULL CHECK (channel IN ('huawei_iap', 'wechat', 'alipay', 'apple', 'manual')),
    channel_txn    TEXT,
    status         TEXT   NOT NULL DEFAULT 'created'
                          CHECK (status IN ('created', 'paid', 'refunded', 'closed')),
    duration_days  INT    NOT NULL DEFAULT 30,
    product_id     TEXT,
    product_type   TEXT,
    purchase_token TEXT,
    raw_payload    TEXT,
    created_at     BIGINT NOT NULL,
    paid_at        BIGINT,
    updated_at     BIGINT NOT NULL DEFAULT 0,
    UNIQUE (channel, channel_txn)
);

CREATE INDEX IF NOT EXISTS idx_order_user ON t_order (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_order_purchase_token ON t_order (channel, purchase_token) WHERE purchase_token IS NOT NULL;

-- ---------------------------------------------------------------- 后台与运维

CREATE TABLE IF NOT EXISTS t_admin (
    id         TEXT PRIMARY KEY,
    email      TEXT   NOT NULL UNIQUE,
    pwd_hash   TEXT   NOT NULL,
    totp_secret TEXT,                                -- 强制二次验证
    created_at BIGINT NOT NULL,
    role       TEXT   NOT NULL DEFAULT 'admin'
                       CHECK (role IN ('owner', 'admin', 'viewer')),
    token_version INT  NOT NULL DEFAULT 0,           -- 改密/登出/禁用后递增，旧令牌立即失效
    disabled   BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE TABLE IF NOT EXISTS t_audit (
    id         BIGSERIAL PRIMARY KEY,
    admin_id   TEXT   NOT NULL,
    action     TEXT   NOT NULL,
    target     TEXT,
    -- 故意用 TEXT 而不是 JSONB：这张表只追加、只按时间倒序读，从不做 JSON 内查询，
    -- TEXT 能避开 ORM 的 JSON 编解码，少一层可能的类型不匹配。
    detail     TEXT,
    created_at BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_audit_created ON t_audit (created_at DESC);

-- 存储对账要按 user_id 遍历，给个索引避免全表扫
CREATE INDEX IF NOT EXISTS idx_track_user ON t_track (user_id);

-- 任务队列：用表当队列，不引 Redis
CREATE TABLE IF NOT EXISTS t_job (
    id         BIGSERIAL PRIMARY KEY,
    type       TEXT   NOT NULL,
    payload    JSONB  NOT NULL,
    status     TEXT   NOT NULL DEFAULT 'queued'
                      CHECK (status IN ('queued', 'running', 'done', 'failed')),
    attempts   INT    NOT NULL DEFAULT 0,
    run_after  BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_job_ready ON t_job (status, run_after) WHERE status = 'queued';

-- ---------------------------------------------------------------- 后台扩展

-- 订阅变更历史：每次开通/续期/收回追加一条，不覆盖。
CREATE TABLE IF NOT EXISTS t_subscription_event (
    id         BIGSERIAL PRIMARY KEY,
    user_id    TEXT   NOT NULL REFERENCES t_user (id) ON DELETE CASCADE,
    action     TEXT   NOT NULL,
    plan       TEXT,
    days       INT,
    started_at BIGINT,
    expires_at BIGINT,
    source     TEXT,
    admin_id   TEXT,
    detail     TEXT,
    created_at BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_subscription_event_user
    ON t_subscription_event (user_id, id DESC);

-- 运维任务运行记录（Worker 定时任务与后台手动触发都记在这里）。
CREATE TABLE IF NOT EXISTS t_ops_run (
    id           BIGSERIAL PRIMARY KEY,
    kind         TEXT   NOT NULL,
    status       TEXT   NOT NULL,
    summary      TEXT,
    triggered_by TEXT,
    started_at   BIGINT NOT NULL,
    finished_at  BIGINT
);

CREATE INDEX IF NOT EXISTS idx_ops_run_started ON t_ops_run (started_at DESC);

-- 公告：后台发布，用户端读取生效中的公告。
CREATE TABLE IF NOT EXISTS t_announcement (
    id           TEXT PRIMARY KEY,
    title        TEXT   NOT NULL,
    content      TEXT   NOT NULL,
    active       BOOLEAN NOT NULL DEFAULT TRUE,
    published_at BIGINT,
    expires_at   BIGINT,
    created_by   TEXT,
    created_at   BIGINT NOT NULL,
    updated_at   BIGINT NOT NULL
);

-- 验证码邮件模板：{code} 为占位符；未配置时使用代码内置文案。
CREATE TABLE IF NOT EXISTS t_email_template (
    code       TEXT PRIMARY KEY,
    subject    TEXT   NOT NULL,
    text_body  TEXT   NOT NULL,
    html_body  TEXT   NOT NULL,
    updated_at BIGINT NOT NULL
);

-- Shared limits, media leases and daily security metrics (v14).
CREATE TABLE IF NOT EXISTS t_security_policy (id INT PRIMARY KEY CHECK (id = 1), revision BIGINT NOT NULL, policy TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS t_security_rate (subject TEXT PRIMARY KEY, hits INT NOT NULL, expires BIGINT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_security_rate_expiry ON t_security_rate (expires);
CREATE TABLE IF NOT EXISTS t_security_mail (id BIGSERIAL PRIMARY KEY, recipient TEXT NOT NULL, sent_at BIGINT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_security_mail_time ON t_security_mail (sent_at);
CREATE TABLE IF NOT EXISTS t_security_transfer (id TEXT PRIMARY KEY, account TEXT NOT NULL, kind TEXT NOT NULL, expires BIGINT NOT NULL);
CREATE INDEX IF NOT EXISTS idx_security_transfer_account ON t_security_transfer (account, kind, expires);
CREATE INDEX IF NOT EXISTS idx_security_transfer_expiry ON t_security_transfer (expires);
CREATE TABLE IF NOT EXISTS t_security_sample (instance TEXT NOT NULL, day_start BIGINT NOT NULL, requests BIGINT NOT NULL, limited BIGINT NOT NULL, pressure INT NOT NULL, is_data BOOLEAN NOT NULL, sampled BIGINT NOT NULL, PRIMARY KEY (instance, day_start));

-- 免费层长期未活跃存储提醒与释放状态（v15）：150 天首次提醒、173 天最终提醒、180 天释放 COS 音频。
CREATE TABLE IF NOT EXISTS t_free_storage_notice (
    user_id            TEXT PRIMARY KEY REFERENCES t_user (id) ON DELETE CASCADE,
    activity_anchor_at BIGINT NOT NULL,
    notice_30d_sent_at BIGINT,
    notice_7d_sent_at  BIGINT,
    released_at        BIGINT,
    updated_at         BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_free_storage_notice_updated ON t_free_storage_notice (updated_at);

-- 管理员 Passkey / WebAuthn 凭据与一次性挑战（v16）：挑战落库以支持多实例负载均衡。
CREATE TABLE IF NOT EXISTS t_admin_passkey (
    credential_id TEXT PRIMARY KEY,
    admin_id      TEXT   NOT NULL REFERENCES t_admin (id) ON DELETE CASCADE,
    label         TEXT   NOT NULL DEFAULT '',
    public_key    TEXT   NOT NULL,
    sign_count    BIGINT NOT NULL DEFAULT 0,
    transports    TEXT   NOT NULL DEFAULT '',
    created_at    BIGINT NOT NULL,
    last_used_at  BIGINT
);

CREATE INDEX IF NOT EXISTS idx_admin_passkey_admin ON t_admin_passkey (admin_id);

CREATE TABLE IF NOT EXISTS t_admin_webauthn_challenge (
    challenge  TEXT PRIMARY KEY,
    purpose    TEXT   NOT NULL CHECK (purpose IN ('register', 'login')),
    admin_id   TEXT,
    expires_at BIGINT NOT NULL,
    created_at BIGINT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_admin_webauthn_challenge_exp ON t_admin_webauthn_challenge (expires_at);
