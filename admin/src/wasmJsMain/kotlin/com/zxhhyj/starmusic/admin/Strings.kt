package com.zxhhyj.starmusic.admin

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.browser.localStorage
import kotlinx.browser.window

/** 后台界面语言。只影响文案，不影响接口、字段和审计记录。 / UI language only; API payloads and audit records stay as stored. */
enum class AdminLanguage(val tag: String) {
    Chinese("zh"),
    English("en"),
}

/** 另一种语言在切换按钮上的名字（按钮上写的是「切过去之后会看到什么」）。 */
val AdminLanguage.toggleLabel: String
    get() = when (this) {
        AdminLanguage.Chinese -> "English"
        AdminLanguage.English -> "中文"
    }

val AdminLanguage.opposite: AdminLanguage
    get() = when (this) {
        AdminLanguage.Chinese -> AdminLanguage.English
        AdminLanguage.English -> AdminLanguage.Chinese
    }

val AdminLanguage.strings: AdminStrings
    get() = when (this) {
        AdminLanguage.Chinese -> AdminStringsZh
        AdminLanguage.English -> AdminStringsEn
    }

/**
 * 后台文案。
 *
 * 为什么不用 `composeResources` 的 `values` / `values-en`：这一版 CMP 的
 * `LocalComposeEnvironment` 是 internal 的，资源语言只能跟随浏览器，没法在界面上切换；
 * 而后台是内部工具，运维经常要中英来回切（截图给供应商看 / 对照英文日志），
 * 所以文案放在这里由 [LocalAdminStrings] 提供。
 * 两条实例必须一一对应：漏一条就是编译错误，不会漏译到线上。
 *
 * Why not compose resources: this CMP version keeps `LocalComposeEnvironment` internal, so the
 * resource language can only follow the browser and cannot be switched at runtime.
 */
class AdminStrings(
    // ---- 外壳 / Shell ----
    val appName: String,
    val appSubtitle: String,
    val navOverview: String,
    val navUsers: String,
    val navPlans: String,
    val navContent: String,
    val navAnnouncements: String,
    val navAudit: String,
    val navAdmins: String,
    val signOut: String,
    val switchLanguageDescription: String,
    val accountAction: String,
    val accountTitle: String,

    // ---- 登录 / Sign-in ----
    val loginTitle: String,
    val loginSubtitle: String,
    val emailLabel: String,
    val passwordLabel: String,
    val apiBaseLabel: String,
    val totpLabel: String,
    val loginAction: String,
    val loginFailed: String,
    val loginWrongCredentials: String,
    val loginTotpInvalid: String,
    val loginDisabled: String,
    val loginTooManyAttempts: String,

    // ---- 通用 / Common ----
    val loading: String,
    val loadFailed: String,
    val loadMore: String,
    val searchLabel: String,
    val keywordLabel: String,
    val userIdLabel: String,
    val searchAction: String,
    val resetAction: String,
    val refreshAction: String,
    val saveAction: String,
    val createAction: String,
    val editAction: String,
    val deleteAction: String,
    val closeAction: String,
    val backAction: String,
    val readOnlyHint: String,
    val allLabel: String,
    val enabledLabel: String,
    val disabledLabel: String,
    val deletedLabel: String,
    val statusActive: String,
    val statusDisabled: String,
    val takedownAction: String,
    val restoreAction: String,
    val totalItems: (Int) -> String,
    val totalUsers: (Int) -> String,

    // ---- 字段 / Field labels ----
    val fieldId: String,
    val fieldEmail: String,
    val fieldStatus: String,
    val fieldCurrentPlan: String,
    val fieldPlanSource: String,
    val fieldExpiresAt: String,
    val fieldStorage: String,
    val fieldCreatedAt: String,
    val fieldTotp: String,
    val fieldCode: String,
    val fieldName: String,
    val fieldRole: String,
    val fieldActive: String,
    val fieldTitle: String,
    val fieldContent: String,
    val fieldPublishedAtMs: String,
    val fieldExpiresAtMs: String,
    val fieldPriceCents: String,
    val fieldQuotaGb: String,
    val fieldTrafficGb: String,
    val fieldDevices: String,
    val fieldBitrate: String,
    val fieldSortOrder: String,
    val fieldDurationDays: String,
    val fieldHuaweiProductId: String,
    val fieldHuaweiProductType: String,
    val filterPlanLabel: String,
    val gbLabel: String,
    val daysLabel: String,
    val currentPasswordLabel: String,
    val newPasswordLabel: String,
    val totpCodeLabel: String,

    // ---- 角色 / Roles ----
    val roleOwner: String,
    val roleAdmin: String,
    val roleViewer: String,

    // ---- 用户 / Users ----
    val selectUserHint: String,
    val noUsers: String,
    val usedOf: (String, String) -> String,
    val userDetail: String,
    val storageSummary: (used: String, pending: String, quota: String) -> String,
    val deviceLimit: (enforced: Boolean) -> String,
    val filterExpiring: String,
    val filterExpired: String,
    val exportUsersAction: String,
    val disableUserAction: String,
    val enableUserAction: String,
    val grantTitle: String,
    val grantAction: String,
    val grantHint: String,
    val revokeAction: String,
    val quotaTitle: String,
    val trafficTitle: String,
    val noTraffic: String,
    val trafficTotals: (down: String, up: String) -> String,
    val historyTitle: String,
    val noHistory: String,
    val sessionsTitle: String,
    val noSessions: String,
    val sessionActive: String,
    val sessionRevoked: String,
    val revokeSessionAction: String,
    val revokeAllSessionsAction: String,
    val revokedCount: (Int) -> String,
    val devicesTitle: String,
    val noDevices: String,
    val userTracksTitle: String,
    val noTracks: String,
    val resetCodeAction: String,
    val resetCodeSent: String,

    // ---- 套餐 / Plans ----
    val plansHint: (enforced: Boolean) -> String,
    val bucketLabel: String,
    val bucketSummary: (used: String, capacity: String, remaining: String) -> String,
    val pricePreview: (cents: String) -> String,
    val allowStream: String,
    val allowDownload: String,
    val planHint: String,
    val newPlanTitle: String,
    val createPlanAction: String,
    val deletePlanAction: String,

    // ---- 总览与运维 / Overview & maintenance ----
    val overviewUsers: (total: Int, active: Int, disabled: Int) -> String,
    val overviewTracks: (total: Int, deleted: Int) -> String,
    val overviewStorage: (used: String, capacity: String) -> String,
    val overviewTrafficToday: (down: String, up: String) -> String,
    val overviewTraffic30d: (down: String, up: String) -> String,
    val overviewUploadsGc: (pending: Int, gc: Int) -> String,
    val overviewNodes: (online: Int, total: Int) -> String,
    val overviewSubscriptions: (active: Int, expiring: Int) -> String,
    val overviewPlaysPlaylists: (plays: Int, playlists: Int) -> String,
    val overviewOrders: (total: Int, paid: Int) -> String,
    val opsTitle: String,
    val opsHint: String,
    val opsPurgeUploads: String,
    val opsPurgeTracks: String,
    val opsPurgeGc: String,
    val opsReconcile: String,
    val opsRunsTitle: String,
    val opsNoRuns: String,
    val opsStorageUnavailable: String,
    val nodesTitle: String,
    val nodesEmpty: String,
    val nodeOnlineLabel: String,
    val nodeOfflineLabel: String,
    val nodeDetail: (capacity: String, lease: String, uploads: Int, streams: Int) -> String,
    val nodeRates: (up: String, down: String) -> String,
    val orphansTitle: String,
    val orphansEmpty: String,
    val orphanDetail: (userId: String, reason: String, attempts: Int, createdAt: String) -> String,
    val uploadsTitle: String,
    val uploadsEmpty: String,
    val uploadDetail: (userId: String, size: String, status: String, expiresAt: String) -> String,

    // ---- 内容 / Content ----
    val tracksTitle: String,
    val playlistsTitle: String,
    val playsTitle: String,
    val includeDeletedLabel: String,
    val noPlaylists: String,
    val noPlays: String,
    val trackDetail: (userId: String, size: String, createdAt: String) -> String,
    val playlistDetail: (email: String, userId: String, tracks: Int, updatedAt: String) -> String,
    val playDetail: (email: String, playedAt: String, positionMs: Int) -> String,
    val playCompleted: (completed: Boolean) -> String,

    // ---- 公告与邮件模板 / Announcements & email templates ----
    val announcementsTitle: String,
    val emailTemplatesTitle: String,
    val noAnnouncements: String,
    val noTemplates: String,
    val newAnnouncementTitle: String,
    val editAnnouncementTitle: String,
    val announcementMeta: (published: String, expires: String) -> String,
    val templateSubject: String,
    val templateTextBody: String,
    val templateHtmlBody: String,
    val templatePlaceholderHint: String,
    val templatePlaceholderRequired: String,

    // ---- 审计 / Audit ----
    val auditEmpty: String,
    val auditAdminIdLabel: String,
    val auditActionLabel: String,
    val auditTargetLabel: String,
    val auditFromLabel: String,
    val auditToLabel: String,
    val exportAuditAction: String,
    val downloadAction: String,
    val csvPreviewTitle: String,

    // ---- 管理员 / Admins ----
    val adminsTitle: String,
    val noAdmins: String,
    val adminDetailTitle: String,
    val newAdminTitle: String,
    val createAdminAction: String,
    val resetPasswordAction: String,
    val disableAccountAction: String,
    val enableAccountAction: String,
    val deleteAdminAction: String,
    val resetPasswordDone: String,

    // ---- 账号安全 / Account security ----
    val changePasswordTitle: String,
    val changePasswordAction: String,
    val passwordChanged: String,
    val totpTitle: String,
    val totpSetupAction: String,
    val totpSecretLabel: String,
    val totpUriLabel: String,
    val totpEnableAction: String,
    val totpDisableAction: String,
    val totpDisableHint: String,
)

val AdminStringsZh: AdminStrings = AdminStrings(
    appName = "Star Music",
    appSubtitle = "管理后台",
    navOverview = "总览",
    navUsers = "用户",
    navPlans = "套餐",
    navContent = "内容",
    navAnnouncements = "公告",
    navAudit = "审计日志",
    navAdmins = "管理员",
    signOut = "退出",
    switchLanguageDescription = "切换语言",
    accountAction = "账号",
    accountTitle = "账号与安全",

    loginTitle = "管理员登录",
    loginSubtitle = "本站点与用户端账号体系完全隔离，请使用管理员邮箱。",
    emailLabel = "管理员邮箱",
    passwordLabel = "密码",
    apiBaseLabel = "API 地址（留空则同源）",
    totpLabel = "TOTP 验证码（可选）",
    loginAction = "登录",
    loginFailed = "登录失败",
    loginWrongCredentials = "邮箱或密码错误",
    loginTotpInvalid = "TOTP 验证码缺失或错误",
    loginDisabled = "管理员账号已禁用",
    loginTooManyAttempts = "尝试次数过多，请稍后再试",

    loading = "加载中…",
    loadFailed = "加载失败",
    loadMore = "加载更多",
    searchLabel = "按邮箱搜索",
    keywordLabel = "关键词",
    userIdLabel = "用户 ID",
    searchAction = "搜索",
    resetAction = "重置",
    refreshAction = "刷新",
    saveAction = "保存",
    createAction = "创建",
    editAction = "编辑",
    deleteAction = "删除",
    closeAction = "关闭",
    backAction = "返回",
    readOnlyHint = "只读角色：可查看，不能修改",
    allLabel = "全部",
    enabledLabel = "已启用",
    disabledLabel = "已停用",
    deletedLabel = "已删除",
    statusActive = "正常",
    statusDisabled = "已禁用",
    takedownAction = "下架",
    restoreAction = "恢复",
    totalItems = { count -> "共 $count 条" },
    totalUsers = { count -> "共 $count 位用户" },

    fieldId = "ID",
    fieldEmail = "邮箱",
    fieldStatus = "状态",
    fieldCurrentPlan = "当前套餐",
    fieldPlanSource = "订阅来源",
    fieldExpiresAt = "到期时间",
    fieldStorage = "存储",
    fieldCreatedAt = "创建时间",
    fieldTotp = "两步验证",
    fieldCode = "编码",
    fieldName = "名称",
    fieldRole = "角色",
    fieldActive = "启用",
    fieldTitle = "标题",
    fieldContent = "内容",
    fieldPublishedAtMs = "发布时间（毫秒，可选）",
    fieldExpiresAtMs = "过期时间（毫秒，可选）",
    fieldPriceCents = "价格(分)",
    fieldQuotaGb = "空间(GB)",
    fieldTrafficGb = "月流量(GB)",
    fieldDevices = "设备数",
    fieldBitrate = "码率(bps)",
    fieldSortOrder = "排序",
    fieldDurationDays = "时长(天)",
    fieldHuaweiProductId = "华为商品 ID",
    fieldHuaweiProductType = "华为商品类型",
    filterPlanLabel = "套餐",
    gbLabel = "GB",
    daysLabel = "天数",
    currentPasswordLabel = "当前密码",
    newPasswordLabel = "新密码",
    totpCodeLabel = "验证码",

    roleOwner = "所有者",
    roleAdmin = "管理员",
    roleViewer = "只读",

    selectUserHint = "选择左侧用户查看详情",
    noUsers = "没有匹配的用户",
    usedOf = { used, quota -> "已用 $used / $quota" },
    userDetail = "用户详情",
    storageSummary = { used, pending, quota -> "$used 已用 / $pending 预占 / $quota 上限" },
    deviceLimit = { enforced ->
        "设备数限制：" + if (enforced) "已强制" else "未启用（仅记录，不拦截登录）"
    },
    filterExpiring = "7 天内到期",
    filterExpired = "已过期",
    exportUsersAction = "导出用户 CSV",
    disableUserAction = "禁用用户",
    enableUserAction = "启用用户",
    grantTitle = "开通 / 续期套餐",
    grantAction = "开通",
    grantHint = "同套餐续期会从原到期时间往后叠加，换套餐则从现在起算。",
    revokeAction = "收回套餐（退回免费版，不删数据）",
    quotaTitle = "存储配额上限",
    trafficTitle = "流量",
    noTraffic = "还没有流量记录",
    trafficTotals = { down, up -> "合计  下行 $down   上行 $up" },
    historyTitle = "订阅历史",
    noHistory = "没有订阅记录",
    sessionsTitle = "会话",
    noSessions = "没有会话",
    sessionActive = "有效",
    sessionRevoked = "已吊销",
    revokeSessionAction = "吊销",
    revokeAllSessionsAction = "全部吊销",
    revokedCount = { count -> "已吊销 $count 个会话" },
    devicesTitle = "设备",
    noDevices = "没有设备",
    userTracksTitle = "用户曲目",
    noTracks = "没有曲目",
    resetCodeAction = "代发重置密码验证码",
    resetCodeSent = "重置密码验证码已发送",

    plansHint = { enforced -> "改完立即生效；设备数限制：" + if (enforced) "已强制" else "未启用" },
    bucketLabel = "桶容量",
    bucketSummary = { used, capacity, remaining -> "$used / $capacity（剩余 $remaining）" },
    pricePreview = { cents -> "价格 $cents 分" },
    allowStream = "允许在线播放",
    allowDownload = "允许下载",
    planHint = "码率填 0 表示不限制；月流量填 0 表示不允许播放/下载（不是无限）。" +
            "改套餐不会改动已注册用户的空间上限，那是个人的 quota_bytes。",
    newPlanTitle = "新建套餐",
    createPlanAction = "创建套餐",
    deletePlanAction = "删除套餐",

    overviewUsers = { total, active, disabled -> "用户：$total（正常 $active / 禁用 $disabled）" },
    overviewTracks = { total, deleted -> "曲目：$total（已删除 $deleted）" },
    overviewStorage = { used, capacity -> "存储：$used / $capacity" },
    overviewTrafficToday = { down, up -> "今日流量：下行 $down   上行 $up" },
    overviewTraffic30d = { down, up -> "近 30 日流量：下行 $down   上行 $up" },
    overviewUploadsGc = { pending, gc -> "待清理上传：$pending   待回收对象：$gc" },
    overviewNodes = { online, total -> "媒体节点：$online / $total 在线" },
    overviewSubscriptions = { active, expiring -> "有效订阅：$active   7 天内到期：$expiring" },
    overviewPlaysPlaylists = { plays, playlists -> "今日播放：$plays   歌单：$playlists" },
    overviewOrders = { total, paid -> "订单：$total（已支付 $paid）" },
    opsTitle = "运维",
    opsHint = "手动触发一次 worker 任务；对象存储未配置时返回 503。",
    opsPurgeUploads = "清理过期上传",
    opsPurgeTracks = "清理已删曲目",
    opsPurgeGc = "回收孤儿对象",
    opsReconcile = "存储对账",
    opsRunsTitle = "运维运行记录",
    opsNoRuns = "没有运行记录",
    opsStorageUnavailable = "对象存储未配置，运维任务不可用（503）",
    nodesTitle = "媒体节点",
    nodesEmpty = "没有媒体节点",
    nodeOnlineLabel = "在线",
    nodeOfflineLabel = "离线",
    nodeDetail = { capacity, lease, uploads, streams ->
        "带宽 $capacity/s · 租约至 $lease · 上传 $uploads / 流 $streams"
    },
    nodeRates = { up, down -> "上传 $up/s · 下载 $down/s" },
    orphansTitle = "待回收对象",
    orphansEmpty = "没有待回收对象",
    orphanDetail = { userId, reason, attempts, createdAt ->
        "$userId · $reason · 第 $attempts 次 · $createdAt"
    },
    uploadsTitle = "待清理上传",
    uploadsEmpty = "没有待清理上传",
    uploadDetail = { userId, size, status, expiresAt -> "$userId · $size · $status · 过期 $expiresAt" },

    tracksTitle = "曲目",
    playlistsTitle = "歌单",
    playsTitle = "播放记录",
    includeDeletedLabel = "包含已删除",
    noPlaylists = "没有歌单",
    noPlays = "没有播放记录",
    trackDetail = { userId, size, createdAt -> "$userId · $size · $createdAt" },
    playlistDetail = { email, userId, tracks, updatedAt ->
        "$email（$userId）· $tracks 首 · 更新于 $updatedAt"
    },
    playDetail = { email, playedAt, positionMs -> "$email · $playedAt · 位置 ${positionMs}ms" },
    playCompleted = { completed -> if (completed) "已播完" else "未播完" },

    announcementsTitle = "公告",
    emailTemplatesTitle = "邮件模板",
    noAnnouncements = "没有公告",
    noTemplates = "没有邮件模板",
    newAnnouncementTitle = "新建公告",
    editAnnouncementTitle = "编辑公告",
    announcementMeta = { published, expires -> "发布 $published · 过期 $expires" },
    templateSubject = "主题",
    templateTextBody = "纯文本正文",
    templateHtmlBody = "HTML 正文",
    templatePlaceholderHint = "纯文本正文和 HTML 正文都必须包含 {code} 占位符，发送时会替换成验证码。",
    templatePlaceholderRequired = "纯文本正文和 HTML 正文都必须包含 {code} 占位符",

    auditEmpty = "还没有审计记录",
    auditAdminIdLabel = "操作人 ID",
    auditActionLabel = "动作",
    auditTargetLabel = "目标",
    auditFromLabel = "起始时间(毫秒)",
    auditToLabel = "结束时间(毫秒)",
    exportAuditAction = "导出审计 CSV",
    downloadAction = "下载",
    csvPreviewTitle = "CSV 内容（可选中复制）",

    adminsTitle = "管理员账号",
    noAdmins = "没有管理员账号",
    adminDetailTitle = "管理员详情",
    newAdminTitle = "新建管理员",
    createAdminAction = "创建管理员",
    resetPasswordAction = "重置密码",
    disableAccountAction = "禁用账号",
    enableAccountAction = "启用账号",
    deleteAdminAction = "删除管理员",
    resetPasswordDone = "密码已重置",

    changePasswordTitle = "修改密码",
    changePasswordAction = "修改密码",
    passwordChanged = "密码已修改，其他会话已失效",
    totpTitle = "两步验证（TOTP）",
    totpSetupAction = "开始设置",
    totpSecretLabel = "密钥",
    totpUriLabel = "otpauth URI",
    totpEnableAction = "启用两步验证",
    totpDisableAction = "关闭两步验证",
    totpDisableHint = "关闭两步验证需要输入当前密码",
)

val AdminStringsEn: AdminStrings = AdminStrings(
    appName = "Star Music",
    appSubtitle = "Admin Console",
    navOverview = "Overview",
    navUsers = "Users",
    navPlans = "Plans",
    navContent = "Content",
    navAnnouncements = "Announcements",
    navAudit = "Audit log",
    navAdmins = "Admins",
    signOut = "Sign out",
    switchLanguageDescription = "Switch language",
    accountAction = "Account",
    accountTitle = "Account & security",

    loginTitle = "Admin sign-in",
    loginSubtitle = "Admin accounts are separate from user accounts. Sign in with an admin email.",
    emailLabel = "Admin email",
    passwordLabel = "Password",
    apiBaseLabel = "API base URL (blank = same origin)",
    totpLabel = "TOTP code (optional)",
    loginAction = "Sign in",
    loginFailed = "Sign-in failed",
    loginWrongCredentials = "Incorrect email or password",
    loginTotpInvalid = "TOTP code is missing or invalid",
    loginDisabled = "Admin account is disabled",
    loginTooManyAttempts = "Too many attempts, please try again later",

    loading = "Loading…",
    loadFailed = "Failed to load",
    loadMore = "Load more",
    searchLabel = "Search by email",
    keywordLabel = "Keyword",
    userIdLabel = "User ID",
    searchAction = "Search",
    resetAction = "Reset",
    refreshAction = "Refresh",
    saveAction = "Save",
    createAction = "Create",
    editAction = "Edit",
    deleteAction = "Delete",
    closeAction = "Close",
    backAction = "Back",
    readOnlyHint = "Read-only role: you can view but not change anything",
    allLabel = "All",
    enabledLabel = "Enabled",
    disabledLabel = "Disabled",
    deletedLabel = "Deleted",
    statusActive = "Active",
    statusDisabled = "Disabled",
    takedownAction = "Take down",
    restoreAction = "Restore",
    totalItems = { count -> if (count == 1) "1 item" else "$count items" },
    totalUsers = { count -> if (count == 1) "1 user" else "$count users" },

    fieldId = "ID",
    fieldEmail = "Email",
    fieldStatus = "Status",
    fieldCurrentPlan = "Current plan",
    fieldPlanSource = "Subscription source",
    fieldExpiresAt = "Expires",
    fieldStorage = "Storage",
    fieldCreatedAt = "Created",
    fieldTotp = "Two-factor auth",
    fieldCode = "Code",
    fieldName = "Name",
    fieldRole = "Role",
    fieldActive = "Active",
    fieldTitle = "Title",
    fieldContent = "Content",
    fieldPublishedAtMs = "Published at (ms, optional)",
    fieldExpiresAtMs = "Expires at (ms, optional)",
    fieldPriceCents = "Price (cents)",
    fieldQuotaGb = "Storage (GB)",
    fieldTrafficGb = "Traffic / month (GB)",
    fieldDevices = "Devices",
    fieldBitrate = "Bitrate (bps)",
    fieldSortOrder = "Sort order",
    fieldDurationDays = "Duration (days)",
    fieldHuaweiProductId = "Huawei product ID",
    fieldHuaweiProductType = "Huawei product type",
    filterPlanLabel = "Plan",
    gbLabel = "GB",
    daysLabel = "Days",
    currentPasswordLabel = "Current password",
    newPasswordLabel = "New password",
    totpCodeLabel = "Code",

    roleOwner = "Owner",
    roleAdmin = "Admin",
    roleViewer = "Viewer",

    selectUserHint = "Select a user to see details",
    noUsers = "No matching users",
    usedOf = { used, quota -> "$used of $quota used" },
    userDetail = "User details",
    storageSummary = { used, pending, quota -> "$used used / $pending pending / $quota quota" },
    deviceLimit = { enforced ->
        "Device limit: " + if (enforced) "enforced" else "off (recorded only, sign-in is not blocked)"
    },
    filterExpiring = "Expiring within 7 days",
    filterExpired = "Expired",
    exportUsersAction = "Export users CSV",
    disableUserAction = "Disable user",
    enableUserAction = "Enable user",
    grantTitle = "Grant or renew plan",
    grantAction = "Grant",
    grantHint = "Renewing the same plan stacks onto the current expiry; switching plans restarts from now.",
    revokeAction = "Revoke plan (back to free, data kept)",
    quotaTitle = "Storage quota",
    trafficTitle = "Traffic",
    noTraffic = "No traffic recorded yet",
    trafficTotals = { down, up -> "Total   $down down   $up up" },
    historyTitle = "Subscription history",
    noHistory = "No subscription history",
    sessionsTitle = "Sessions",
    noSessions = "No sessions",
    sessionActive = "Active",
    sessionRevoked = "Revoked",
    revokeSessionAction = "Revoke",
    revokeAllSessionsAction = "Revoke all",
    revokedCount = { count -> "Revoked $count sessions" },
    devicesTitle = "Devices",
    noDevices = "No devices",
    userTracksTitle = "User tracks",
    noTracks = "No tracks",
    resetCodeAction = "Send reset-password code",
    resetCodeSent = "Reset-password code sent",

    plansHint = { enforced ->
        "Changes apply immediately; device limit: " + if (enforced) "enforced" else "off"
    },
    bucketLabel = "Bucket usage",
    bucketSummary = { used, capacity, remaining -> "$used / $capacity ($remaining left)" },
    pricePreview = { cents -> "Price $cents cents" },
    allowStream = "Allow streaming",
    allowDownload = "Allow downloads",
    planHint = "Bitrate 0 means unlimited; traffic 0 disables playback and downloads (it is not unlimited). " +
            "Editing a plan does not change the storage quota of existing users, that is their own quota_bytes.",
    newPlanTitle = "New plan",
    createPlanAction = "Create plan",
    deletePlanAction = "Delete plan",

    overviewUsers = { total, active, disabled -> "Users: $total ($active active / $disabled disabled)" },
    overviewTracks = { total, deleted -> "Tracks: $total ($deleted deleted)" },
    overviewStorage = { used, capacity -> "Storage: $used / $capacity" },
    overviewTrafficToday = { down, up -> "Traffic today: $down down, $up up" },
    overviewTraffic30d = { down, up -> "Traffic, last 30 days: $down down, $up up" },
    overviewUploadsGc = { pending, gc -> "Pending uploads: $pending   Orphan objects: $gc" },
    overviewNodes = { online, total -> "Media nodes: $online / $total online" },
    overviewSubscriptions = { active, expiring -> "Active subscriptions: $active   Expiring soon: $expiring" },
    overviewPlaysPlaylists = { plays, playlists -> "Plays today: $plays   Playlists: $playlists" },
    overviewOrders = { total, paid -> "Orders: $total ($paid paid)" },
    opsTitle = "Maintenance",
    opsHint = "Run a worker job now; returns 503 when object storage is not configured.",
    opsPurgeUploads = "Purge stale uploads",
    opsPurgeTracks = "Purge deleted tracks",
    opsPurgeGc = "Purge orphan objects",
    opsReconcile = "Reconcile storage",
    opsRunsTitle = "Maintenance runs",
    opsNoRuns = "No runs yet",
    opsStorageUnavailable = "Object storage is not configured; maintenance jobs are unavailable (503)",
    nodesTitle = "Media nodes",
    nodesEmpty = "No media nodes",
    nodeOnlineLabel = "Online",
    nodeOfflineLabel = "Offline",
    nodeDetail = { capacity, lease, uploads, streams ->
        "Bandwidth $capacity/s · lease until $lease · uploads $uploads / streams $streams"
    },
    nodeRates = { up, down -> "Upload $up/s · Download $down/s" },
    orphansTitle = "Orphan objects",
    orphansEmpty = "No orphan objects",
    orphanDetail = { userId, reason, attempts, createdAt ->
        "$userId · $reason · attempt $attempts · $createdAt"
    },
    uploadsTitle = "Pending uploads",
    uploadsEmpty = "No pending uploads",
    uploadDetail = { userId, size, status, expiresAt -> "$userId · $size · $status · expires $expiresAt" },

    tracksTitle = "Tracks",
    playlistsTitle = "Playlists",
    playsTitle = "Play history",
    includeDeletedLabel = "Include deleted",
    noPlaylists = "No playlists",
    noPlays = "No play history",
    trackDetail = { userId, size, createdAt -> "$userId · $size · $createdAt" },
    playlistDetail = { email, userId, tracks, updatedAt ->
        "$email ($userId) · $tracks tracks · updated $updatedAt"
    },
    playDetail = { email, playedAt, positionMs -> "$email · $playedAt · position ${positionMs}ms" },
    playCompleted = { completed -> if (completed) "Completed" else "Not completed" },

    announcementsTitle = "Announcements",
    emailTemplatesTitle = "Email templates",
    noAnnouncements = "No announcements",
    noTemplates = "No email templates",
    newAnnouncementTitle = "New announcement",
    editAnnouncementTitle = "Edit announcement",
    announcementMeta = { published, expires -> "Published $published · Expires $expires" },
    templateSubject = "Subject",
    templateTextBody = "Text body",
    templateHtmlBody = "HTML body",
    templatePlaceholderHint = "Both the text and HTML bodies must contain the {code} placeholder; it is replaced with the code when sent.",
    templatePlaceholderRequired = "Both the text and HTML bodies must contain the {code} placeholder",

    auditEmpty = "No audit entries yet",
    auditAdminIdLabel = "Admin ID",
    auditActionLabel = "Action",
    auditTargetLabel = "Target",
    auditFromLabel = "From (ms)",
    auditToLabel = "To (ms)",
    exportAuditAction = "Export audit CSV",
    downloadAction = "Download",
    csvPreviewTitle = "CSV content (selectable)",

    adminsTitle = "Admin accounts",
    noAdmins = "No admin accounts",
    adminDetailTitle = "Admin details",
    newAdminTitle = "New admin",
    createAdminAction = "Create admin",
    resetPasswordAction = "Reset password",
    disableAccountAction = "Disable account",
    enableAccountAction = "Enable account",
    deleteAdminAction = "Delete admin",
    resetPasswordDone = "Password reset",

    changePasswordTitle = "Change password",
    changePasswordAction = "Change password",
    passwordChanged = "Password changed; other sessions were signed out",
    totpTitle = "Two-factor authentication (TOTP)",
    totpSetupAction = "Set up",
    totpSecretLabel = "Secret",
    totpUriLabel = "otpauth URI",
    totpEnableAction = "Enable two-factor",
    totpDisableAction = "Disable two-factor",
    totpDisableHint = "Enter your current password to disable two-factor authentication",
)

val LocalAdminStrings = compositionLocalOf { AdminStringsZh }

private const val LANGUAGE_STORAGE_KEY = "star-music-admin-language"

/**
 * 语言首选项：记住上一次的选择，首次进入跟随浏览器（`zh*` 用中文，其余英文）。
 *
 * 只有语言标记使用 localStorage；会话令牌放在 sessionStorage（见 [AdminSessionStore]），
 * 两者敏感度不同。
 */
@Composable
fun rememberAdminLanguage() = remember { mutableStateOf(initialLanguage()) }

fun setAdminLanguage(language: AdminLanguage) {
    runCatching { localStorage.setItem(LANGUAGE_STORAGE_KEY, language.tag) }
}

private fun initialLanguage(): AdminLanguage {
    val saved = runCatching { localStorage.getItem(LANGUAGE_STORAGE_KEY) }.getOrNull()
    val tag = saved ?: runCatching { window.navigator.language }.getOrNull()
    return if (tag?.startsWith("zh", ignoreCase = true) == true) {
        AdminLanguage.Chinese
    } else {
        AdminLanguage.English
    }
}

/** 把角色代码翻成界面文案。 */
@Composable
internal fun roleLabel(role: String): String {
    val strings = LocalAdminStrings.current
    return when (role) {
        ROLE_OWNER -> strings.roleOwner
        ROLE_ADMIN -> strings.roleAdmin
        ROLE_VIEWER -> strings.roleViewer
        else -> role
    }
}
