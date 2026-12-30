package com.zxhhyj.starmusic.admin

import com.zxhhyj.music.protocol.AdminApiPaths
import com.zxhhyj.starmusic.security.*
import com.zxhhyj.music.protocol.admin.AdminAccountDto
import com.zxhhyj.music.protocol.admin.AdminAccountListResponse
import com.zxhhyj.music.protocol.admin.AdminAnnouncementDto
import com.zxhhyj.music.protocol.admin.AdminAnnouncementListResponse
import com.zxhhyj.music.protocol.admin.AdminAuditListResponse
import com.zxhhyj.music.protocol.admin.AdminChangePasswordRequest
import com.zxhhyj.music.protocol.admin.AdminCreateAccountRequest
import com.zxhhyj.music.protocol.admin.AdminCreatePlanRequest
import com.zxhhyj.music.protocol.admin.AdminEmailTemplateDto
import com.zxhhyj.music.protocol.admin.AdminEmailTemplateListResponse
import com.zxhhyj.music.protocol.admin.AdminGrantPlanRequest
import com.zxhhyj.music.protocol.admin.AdminLoginRequest
import com.zxhhyj.music.protocol.admin.AdminLoginResponse
import com.zxhhyj.music.protocol.admin.AdminMeResponse
import com.zxhhyj.music.protocol.admin.AdminMediaNodesResponse
import com.zxhhyj.music.protocol.admin.AdminOpsRunDto
import com.zxhhyj.music.protocol.admin.AdminOpsRunRequest
import com.zxhhyj.music.protocol.admin.AdminOpsRunsResponse
import com.zxhhyj.music.protocol.admin.AdminOrphanObjectsResponse
import com.zxhhyj.music.protocol.admin.AdminOverviewDto
import com.zxhhyj.music.protocol.admin.AdminPendingUploadsResponse
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.music.protocol.admin.AdminPlanListResponse
import com.zxhhyj.music.protocol.admin.AdminPlayEventListResponse
import com.zxhhyj.music.protocol.admin.AdminPlaylistListResponse
import com.zxhhyj.music.protocol.admin.AdminResetPasswordRequest
import com.zxhhyj.music.protocol.admin.AdminRevokeSessionsResponse
import com.zxhhyj.music.protocol.admin.AdminSaveAnnouncementRequest
import com.zxhhyj.music.protocol.admin.AdminSetQuotaRequest
import com.zxhhyj.music.protocol.admin.AdminSubscriptionHistoryResponse
import com.zxhhyj.music.protocol.admin.AdminTotpDisableRequest
import com.zxhhyj.music.protocol.admin.AdminTotpEnableRequest
import com.zxhhyj.music.protocol.admin.AdminTotpSetupResponse
import com.zxhhyj.music.protocol.admin.AdminTrackListResponse
import com.zxhhyj.music.protocol.admin.AdminUpdateAccountRequest
import com.zxhhyj.music.protocol.admin.AdminUpdateEmailTemplateRequest
import com.zxhhyj.music.protocol.admin.AdminUpdatePlanRequest
import com.zxhhyj.music.protocol.admin.AdminUsageResponse
import com.zxhhyj.music.protocol.admin.AdminUserDevicesResponse
import com.zxhhyj.music.protocol.admin.AdminUserDto
import com.zxhhyj.music.protocol.admin.AdminUserListResponse
import com.zxhhyj.music.protocol.admin.AdminUserSessionsResponse
import com.zxhhyj.music.protocol.admin.AdminUserStatusRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.js.Js
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 管理员角色。与协议/鉴权模块的 `AdminAccount.ROLE_*` 保持一致。 */
internal const val ROLE_OWNER: String = "owner"
internal const val ROLE_ADMIN: String = "admin"
internal const val ROLE_VIEWER: String = "viewer"

/** 后台接口的错误。带状态码，UI 可以区分"没登录"和"参数不对"。 */
class AdminApiException(val status: Int, override val message: String) : Exception(message)

/**
 * 管理后台的 HTTP 客户端。
 *
 * [baseUrl] 留空表示与页面同源——生产就是这种形态（Caddy 同域反代，见 deploy/Caddyfile），
 * 本地联调时可以填 `http://127.0.0.1:8081`。
 *
 * 会话保存在 `sessionStorage`，刷新页面可通过 [AdminSessionStore] 恢复并调用 [me] 校验；
 * 令牌过期或任一接口返回 401 时，会清空本地会话并回调 [onUnauthorized]。
 */
class AdminApi(baseUrl: String, initialToken: String? = null, initialExpiresAt: Long = 0) {

    /** 规范化后的服务根地址；写入会话以便刷新后仍指向同一服务器。 */
    val baseUrl: String = baseUrl.trimEnd('/')

    private val root: String = baseUrl.trimEnd('/')

    private val client = HttpClient(Js) {
        expectSuccess = false
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true })
        }
    }

    private val json = Json { ignoreUnknownKeys = true }

    var token: String? = initialToken
        private set

    var email: String = ""
        private set

    var role: String = ROLE_VIEWER
        private set

    var totpEnabled: Boolean = false
        private set

    var expiresAt: Long = initialExpiresAt
        private set

    /** viewer 只读（不能调用任何写接口）。 */
    val canWrite: Boolean get() = role != ROLE_VIEWER

    /** 只有 owner 能管理管理员账号。 */
    val canManageAdmins: Boolean get() = role == ROLE_OWNER

    /** 401 时由 [decode] 回调，通常用来清理界面并回到登录页。 */
    var onUnauthorized: (() -> Unit)? = null

    suspend fun login(email: String, password: String, totpCode: String? = null): AdminLoginResponse {
        val response = client.post("$root${AdminApiPaths.LOGIN}") {
            contentType(ContentType.Application.Json)
            setBody(
                AdminLoginRequest(
                    email = email,
                    password = password,
                    totpCode = totpCode?.trim()?.takeIf { it.isNotEmpty() },
                ),
            )
        }
        val body = response.decode<AdminLoginResponse>(handleUnauthorized = false)
        token = body.accessToken
        this.email = body.email
        role = body.role
        totpEnabled = body.totpEnabled
        expiresAt = body.expiresAt
        persist()
        return body
    }

    suspend fun passkeyLogin(emailHint: String? = null): AdminLoginResponse {
        val optRes = client.post("$root/api/v1/admin/auth/passkeys/login/options") {
            contentType(ContentType.Application.Json)
            setBody(AdminPasskeyLoginOptionsRequest(email = emailHint?.trim()?.takeIf { it.isNotEmpty() }))
        }
        val options = optRes.decode<AdminPasskeyLoginOptionsResponse>(handleUnauthorized = false)
        val assertion = WebAuthnBrowser.get(options)
        val verifyRes = client.post("$root/api/v1/admin/auth/passkeys/login/verify") {
            contentType(ContentType.Application.Json)
            setBody(
                AdminPasskeyLoginVerifyRequest(
                    challenge = options.challenge,
                    credentialId = assertion.credentialId,
                    clientDataJSON = assertion.clientDataJSON,
                    authenticatorData = assertion.authenticatorData,
                    signature = assertion.signature,
                ),
            )
        }
        val body = verifyRes.decode<AdminLoginResponse>(handleUnauthorized = false)
        token = body.accessToken
        this.email = body.email
        role = body.role
        totpEnabled = body.totpEnabled
        expiresAt = body.expiresAt
        persist()
        return body
    }

    suspend fun passkeys(): AdminPasskeysResponse = getJson("/api/v1/admin/auth/passkeys")

    suspend fun registerPasskey(label: String): AdminPasskeyDto {
        val options = postEmpty<AdminPasskeyRegisterOptionsResponse>(
            "/api/v1/admin/auth/passkeys/register/options",
        )
        val attestation = WebAuthnBrowser.create(options)
        return postJson(
            "/api/v1/admin/auth/passkeys/register/verify",
            AdminPasskeyRegisterVerifyRequest(
                challenge = options.challenge,
                label = label.trim().takeIf { it.isNotEmpty() },
                credentialId = attestation.credentialId,
                clientDataJSON = attestation.clientDataJSON,
                attestationObject = attestation.attestationObject,
                transports = attestation.transports,
            ),
        )
    }

    suspend fun deletePasskey(credentialId: String) {
        deleteUnit("/api/v1/admin/auth/passkeys/$credentialId")
    }

    suspend fun me(): AdminMeResponse {
        val body = getJson<AdminMeResponse>(AdminApiPaths.ME)
        email = body.email
        role = body.role
        totpEnabled = body.totpEnabled
        persist()
        return body
    }

    suspend fun logout() {
        runSuspendCatching {
            if (token != null) {
                postUnit(AdminApiPaths.LOGOUT, handleUnauthorized = false)
            }
        }
        clearLocalSession()
    }

    /** 清空本地令牌与会话快照（不回服务端）。 */
    fun clearLocalSession() {
        token = null
        email = ""
        expiresAt = 0
        AdminSessionStore.clear()
    }

    suspend fun changePassword(currentPassword: String, newPassword: String): AdminLoginResponse {
        val body = postJson<AdminChangePasswordRequest, AdminLoginResponse>(
            AdminApiPaths.ME_PASSWORD,
            AdminChangePasswordRequest(currentPassword, newPassword),
        )
        token = body.accessToken
        expiresAt = body.expiresAt
        email = body.email
        role = body.role
        totpEnabled = body.totpEnabled
        persist()
        return body
    }

    suspend fun totpSetup(): AdminTotpSetupResponse =
        postEmpty<AdminTotpSetupResponse>(AdminApiPaths.ME_TOTP_SETUP)

    suspend fun totpEnable(secret: String, code: String) {
        postJsonUnit(AdminApiPaths.ME_TOTP_ENABLE, AdminTotpEnableRequest(secret, code))
        totpEnabled = true
        persist()
    }

    suspend fun totpDisable(password: String) {
        postJsonUnit(AdminApiPaths.ME_TOTP_DISABLE, AdminTotpDisableRequest(password))
        totpEnabled = false
        persist()
    }

    // ---------------------------------------------------------------- 管理员账号

    suspend fun admins(): AdminAccountListResponse = getJson(AdminApiPaths.ADMINS)

    suspend fun createAdmin(email: String, password: String, role: String): AdminAccountDto =
        postJson<AdminCreateAccountRequest, AdminAccountDto>(
            AdminApiPaths.ADMINS,
            AdminCreateAccountRequest(email.trim(), password, role),
        )

    suspend fun updateAdmin(id: String, role: String?, disabled: Boolean?): AdminAccountDto =
        putJson<AdminUpdateAccountRequest, AdminAccountDto>(
            AdminApiPaths.adminAccount(id),
            AdminUpdateAccountRequest(role = role, disabled = disabled),
        )

    suspend fun resetAdminPassword(id: String, password: String) {
        postJsonUnit(AdminApiPaths.adminAccountPassword(id), AdminResetPasswordRequest(password))
    }

    suspend fun deleteAdmin(id: String) {
        deleteUnit(AdminApiPaths.adminAccount(id))
    }

    // ---------------------------------------------------------------- 用户

    suspend fun users(
        query: String? = null,
        cursor: String? = null,
        limit: Int = 50,
        status: String? = null,
        plan: String? = null,
        expiringDays: Int? = null,
        expired: Boolean? = null,
    ): AdminUserListResponse =
        client.get("$root${AdminApiPaths.USERS}") {
            bearer()
            addUserFilters(query, status, plan, expiringDays, expired)
            cursor?.let { parameter("cursor", it) }
            parameter("limit", limit)
        }.decode()

    /** 导出用户 CSV（text/csv）。 */
    suspend fun exportUsers(
        query: String? = null,
        status: String? = null,
        plan: String? = null,
        expiringDays: Int? = null,
        expired: Boolean? = null,
    ): String =
        client.get("$root${AdminApiPaths.USERS_EXPORT}") {
            bearer()
            addUserFilters(query, status, plan, expiringDays, expired)
        }.decodeText()

    suspend fun user(id: String): AdminUserDto = getJson(AdminApiPaths.user(id))

    suspend fun usage(id: String): AdminUsageResponse = getJson(AdminApiPaths.userUsage(id))

    suspend fun setUserStatus(id: String, status: String): AdminUserDto =
        postJson<AdminUserStatusRequest, AdminUserDto>(AdminApiPaths.userStatus(id), AdminUserStatusRequest(status))

    suspend fun subscriptionHistory(id: String): AdminSubscriptionHistoryResponse =
        getJson(AdminApiPaths.userSubscriptionHistory(id))

    suspend fun userSessions(id: String): AdminUserSessionsResponse = getJson(AdminApiPaths.userSessions(id))

    suspend fun revokeUserSession(id: String, sessionId: String) {
        deleteUnit(AdminApiPaths.userSession(id, sessionId))
    }

    suspend fun revokeUserSessions(id: String): AdminRevokeSessionsResponse =
        postEmpty<AdminRevokeSessionsResponse>(AdminApiPaths.userSessionsRevoke(id))

    suspend fun userDevices(id: String): AdminUserDevicesResponse = getJson(AdminApiPaths.userDevices(id))

    suspend fun userTracks(
        id: String,
        query: String? = null,
        includeDeleted: Boolean = false,
        limit: Int = 50,
        offset: Int = 0,
    ): AdminTrackListResponse =
        client.get("$root${AdminApiPaths.userTracks(id)}") {
            bearer()
            addTrackFilters(query, userId = null, includeDeleted = includeDeleted, limit = limit, offset = offset)
        }.decode()

    suspend fun sendResetCode(id: String) {
        postUnit(AdminApiPaths.userResetCode(id))
    }

    suspend fun grantPlan(id: String, plan: String, days: Int): AdminUserDto =
        postJson<AdminGrantPlanRequest, AdminUserDto>(
            AdminApiPaths.userSubscription(id),
            AdminGrantPlanRequest(plan, days),
        )

    suspend fun revokePlan(id: String): AdminUserDto = deleteJson(AdminApiPaths.userSubscription(id))

    suspend fun setQuota(id: String, quotaBytes: Long): AdminUserDto =
        postJson<AdminSetQuotaRequest, AdminUserDto>(AdminApiPaths.userQuota(id), AdminSetQuotaRequest(quotaBytes))

    // ---------------------------------------------------------------- 套餐

    suspend fun plans(): AdminPlanListResponse = getJson(AdminApiPaths.PLANS)

    suspend fun createPlan(request: AdminCreatePlanRequest): AdminPlanDto =
        postJson<AdminCreatePlanRequest, AdminPlanDto>(AdminApiPaths.PLANS, request)

    suspend fun updatePlan(plan: AdminPlanDto): AdminPlanDto =
        putJson<AdminUpdatePlanRequest, AdminPlanDto>(
            AdminApiPaths.plan(plan.code),
            AdminUpdatePlanRequest(
                name = plan.name,
                priceCents = plan.priceCents,
                quotaBytes = plan.quotaBytes,
                trafficBytes = plan.trafficBytes,
                maxDevices = plan.maxDevices,
                allowStream = plan.allowStream,
                maxBitrate = plan.maxBitrate,
                allowDownload = plan.allowDownload,
                active = plan.active,
                sortOrder = plan.sortOrder,
                durationDays = plan.durationDays,
                huaweiProductId = plan.huaweiProductId,
                huaweiProductType = plan.huaweiProductType,
            ),
        )

    suspend fun deletePlan(code: String) {
        deleteUnit(AdminApiPaths.plan(code))
    }

    // ---------------------------------------------------------------- 审计

    suspend fun audit(
        adminId: String? = null,
        action: String? = null,
        target: String? = null,
        from: Long? = null,
        to: Long? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): AdminAuditListResponse =
        client.get("$root${AdminApiPaths.AUDIT}") {
            bearer()
            addAuditFilters(adminId, action, target, from, to)
            parameter("limit", limit)
            parameter("offset", offset)
        }.decode()

    /** 导出审计 CSV（text/csv）。 */
    suspend fun exportAudit(
        adminId: String? = null,
        action: String? = null,
        target: String? = null,
        from: Long? = null,
        to: Long? = null,
    ): String =
        client.get("$root${AdminApiPaths.AUDIT_EXPORT}") {
            bearer()
            addAuditFilters(adminId, action, target, from, to)
        }.decodeText()

    // ---------------------------------------------------------------- 全站观测与运维

    suspend fun security(): SecurityOverview = getJson(SECURITY_PATH)
    suspend fun saveSecurity(policy: SecurityPolicy): SecurityOverview = putJson(SECURITY_PATH, policy)

    suspend fun overview(): AdminOverviewDto = getJson(AdminApiPaths.OVERVIEW)

    suspend fun opsRuns(limit: Int = 20): AdminOpsRunsResponse =
        getJson(AdminApiPaths.OPS_RUNS) { parameter("limit", limit) }

    suspend fun runOps(kind: String): AdminOpsRunDto =
        postJson<AdminOpsRunRequest, AdminOpsRunDto>(AdminApiPaths.OPS_RUN, AdminOpsRunRequest(kind))

    suspend fun orphans(limit: Int = 50): AdminOrphanObjectsResponse =
        getJson(AdminApiPaths.OPS_ORPHANS) { parameter("limit", limit) }

    suspend fun pendingUploads(limit: Int = 50): AdminPendingUploadsResponse =
        getJson(AdminApiPaths.OPS_UPLOADS) { parameter("limit", limit) }

    suspend fun nodes(): AdminMediaNodesResponse = getJson(AdminApiPaths.NODES)

    // ---------------------------------------------------------------- 内容

    suspend fun tracks(
        query: String? = null,
        userId: String? = null,
        includeDeleted: Boolean = false,
        limit: Int = 50,
        offset: Int = 0,
    ): AdminTrackListResponse =
        client.get("$root${AdminApiPaths.TRACKS}") {
            bearer()
            addTrackFilters(query, userId, includeDeleted, limit, offset)
        }.decode()

    suspend fun deleteTrack(id: String) {
        deleteUnit(AdminApiPaths.track(id))
    }

    suspend fun restoreTrack(id: String) {
        postUnit(AdminApiPaths.trackRestore(id))
    }

    suspend fun playlists(
        query: String? = null,
        userId: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): AdminPlaylistListResponse =
        client.get("$root${AdminApiPaths.PLAYLISTS}") {
            bearer()
            query?.takeIf { it.isNotBlank() }?.let { parameter("query", it) }
            userId?.takeIf { it.isNotBlank() }?.let { parameter("userId", it) }
            parameter("limit", limit)
            parameter("offset", offset)
        }.decode()

    suspend fun plays(
        query: String? = null,
        userId: String? = null,
        limit: Int = 50,
        offset: Int = 0,
    ): AdminPlayEventListResponse =
        client.get("$root${AdminApiPaths.PLAYS}") {
            bearer()
            query?.takeIf { it.isNotBlank() }?.let { parameter("query", it) }
            userId?.takeIf { it.isNotBlank() }?.let { parameter("userId", it) }
            parameter("limit", limit)
            parameter("offset", offset)
        }.decode()

    // ---------------------------------------------------------------- 公告 / 邮件模板

    suspend fun announcements(): AdminAnnouncementListResponse = getJson(AdminApiPaths.ANNOUNCEMENTS)

    suspend fun createAnnouncement(request: AdminSaveAnnouncementRequest): AdminAnnouncementDto =
        postJson<AdminSaveAnnouncementRequest, AdminAnnouncementDto>(AdminApiPaths.ANNOUNCEMENTS, request)

    suspend fun updateAnnouncement(id: String, request: AdminSaveAnnouncementRequest): AdminAnnouncementDto =
        putJson<AdminSaveAnnouncementRequest, AdminAnnouncementDto>(AdminApiPaths.announcement(id), request)

    suspend fun deleteAnnouncement(id: String) {
        deleteUnit(AdminApiPaths.announcement(id))
    }

    suspend fun emailTemplates(): AdminEmailTemplateListResponse = getJson(AdminApiPaths.EMAIL_TEMPLATES)

    suspend fun updateEmailTemplate(code: String, request: AdminUpdateEmailTemplateRequest): AdminEmailTemplateDto =
        putJson<AdminUpdateEmailTemplateRequest, AdminEmailTemplateDto>(
            AdminApiPaths.emailTemplate(code),
            request,
        )

    // ---------------------------------------------------------------- 内部

    private fun HttpRequestBuilder.addUserFilters(
        query: String?,
        status: String?,
        plan: String?,
        expiringDays: Int?,
        expired: Boolean?,
    ) {
        query?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("query", it) }
        status?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("status", it) }
        plan?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("plan", it) }
        expiringDays?.let { parameter("expiringDays", it) }
        expired?.let { parameter("expired", it) }
    }

    private fun HttpRequestBuilder.addTrackFilters(
        query: String?,
        userId: String?,
        includeDeleted: Boolean,
        limit: Int,
        offset: Int,
    ) {
        query?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("query", it) }
        userId?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("userId", it) }
        if (includeDeleted) parameter("includeDeleted", "true")
        parameter("limit", limit)
        parameter("offset", offset)
    }

    private fun HttpRequestBuilder.addAuditFilters(
        adminId: String?,
        action: String?,
        target: String?,
        from: Long?,
        to: Long?,
    ) {
        adminId?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("adminId", it) }
        action?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("action", it) }
        target?.trim()?.takeIf { it.isNotEmpty() }?.let { parameter("target", it) }
        from?.let { parameter("from", it) }
        to?.let { parameter("to", it) }
    }

    private fun persist() {
        val current = token ?: return
        AdminSessionStore.save(
            StoredAdminSession(
                baseUrl = baseUrl,
                email = email,
                token = current,
                expiresAt = expiresAt,
                role = role,
                totpEnabled = totpEnabled,
            ),
        )
    }

    private fun io.ktor.client.request.HttpRequestBuilder.bearer() {
        token?.let { bearerAuth(it) }
    }

    /** 把响应翻成类型；非 2xx 抛 [AdminApiException]，附带服务端给的错误文案。 */
    private suspend inline fun <reified T> HttpResponse.decode(handleUnauthorized: Boolean = true): T {
        if (status.value in 200..299) return body()
        fail(handleUnauthorized)
    }

    /** 204 或任意成功响应：不解码响应体。 */
    private suspend fun HttpResponse.decodeUnit(handleUnauthorized: Boolean = true) {
        if (status.value in 200..299) return
        fail(handleUnauthorized)
    }

    /** text/csv 响应。 */
    private suspend fun HttpResponse.decodeText(handleUnauthorized: Boolean = true): String {
        if (status.value in 200..299) return bodyAsText()
        fail(handleUnauthorized)
    }

    private suspend fun HttpResponse.fail(handleUnauthorized: Boolean): Nothing {
        val text = runSuspendCatching { bodyAsText() }.getOrDefault("")
        val statusCode = status.value
        if (statusCode == 401 && handleUnauthorized) {
            token = null
            email = ""
            AdminSessionStore.clear()
            onUnauthorized?.invoke()
        }
        throw AdminApiException(statusCode, parseError(status, text))
    }

    private fun parseError(status: HttpStatusCode, text: String): String {
        val message = runCatching {
            json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        // 网关的 HTML 错误页或意外的 JSON 不应整段出现在表单上。
        val detail = message ?: text.trim().takeUnless { it.startsWith("<") || it.startsWith("{") || it.startsWith("[") }
        return detail?.takeIf { it.isNotBlank() }?.take(240) ?: "HTTP ${status.value} · ${status.description}"
    }

    private suspend inline fun <reified T> getJson(
        path: String,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T = client.get("$root$path") {
        bearer()
        configure()
    }.decode()

    private suspend inline fun <reified T> postEmpty(
        path: String,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T = client.post("$root$path") {
        bearer()
        configure()
    }.decode()

    private suspend inline fun postUnit(
        path: String,
        handleUnauthorized: Boolean = true,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ) {
        client.post("$root$path") {
            bearer()
            configure()
        }.decodeUnit(handleUnauthorized)
    }

    private suspend inline fun <reified B, reified T> postJson(
        path: String,
        body: B,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T = client.post("$root$path") {
        bearer()
        contentType(ContentType.Application.Json)
        setBody(body)
        configure()
    }.decode()

    private suspend inline fun <reified B> postJsonUnit(
        path: String,
        body: B,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ) {
        client.post("$root$path") {
            bearer()
            contentType(ContentType.Application.Json)
            setBody(body)
            configure()
        }.decodeUnit()
    }

    private suspend inline fun <reified B, reified T> putJson(
        path: String,
        body: B,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T = client.put("$root$path") {
        bearer()
        contentType(ContentType.Application.Json)
        setBody(body)
        configure()
    }.decode()

    private suspend inline fun <reified T> deleteJson(
        path: String,
        crossinline configure: HttpRequestBuilder.() -> Unit = {},
    ): T = client.delete("$root$path") {
        bearer()
        configure()
    }.decode()

    private suspend fun deleteUnit(
        path: String,
        configure: HttpRequestBuilder.() -> Unit = {},
    ) {
        client.delete("$root$path") {
            bearer()
            configure()
        }.decodeUnit()
    }

    companion object {
        /** 本地联调默认端口，与 deployment 里的 STAR_PORT 一致。 */
        const val LOCAL_BASE_URL: String = "http://127.0.0.1:8081"
    }
}
