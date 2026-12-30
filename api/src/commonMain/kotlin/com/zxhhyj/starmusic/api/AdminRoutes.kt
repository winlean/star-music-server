package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.AdminApiPaths
import kotlin.coroutines.cancellation.CancellationException
import com.zxhhyj.music.protocol.AdminOpsKinds
import com.zxhhyj.music.protocol.admin.AdminAccountDto
import com.zxhhyj.music.protocol.admin.AdminAccountListResponse
import com.zxhhyj.music.protocol.admin.AdminAnnouncementDto
import com.zxhhyj.music.protocol.admin.AdminAnnouncementListResponse
import com.zxhhyj.music.protocol.admin.AdminAuditDto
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
import com.zxhhyj.music.protocol.admin.AdminMediaNodeDto
import com.zxhhyj.music.protocol.admin.AdminMediaNodesResponse
import com.zxhhyj.music.protocol.admin.AdminOpsRunDto
import com.zxhhyj.music.protocol.admin.AdminOpsRunRequest
import com.zxhhyj.music.protocol.admin.AdminOpsRunsResponse
import com.zxhhyj.music.protocol.admin.AdminOrphanObjectDto
import com.zxhhyj.music.protocol.admin.AdminOrphanObjectsResponse
import com.zxhhyj.music.protocol.admin.AdminOverviewDto
import com.zxhhyj.music.protocol.admin.AdminPendingUploadDto
import com.zxhhyj.music.protocol.admin.AdminPendingUploadsResponse
import com.zxhhyj.music.protocol.admin.AdminPlanDto
import com.zxhhyj.music.protocol.admin.AdminPlanListResponse
import com.zxhhyj.music.protocol.admin.AdminPlayEventDto
import com.zxhhyj.music.protocol.admin.AdminPlayEventListResponse
import com.zxhhyj.music.protocol.admin.AdminPlaylistDto
import com.zxhhyj.music.protocol.admin.AdminPlaylistListResponse
import com.zxhhyj.music.protocol.admin.AdminResetPasswordRequest
import com.zxhhyj.music.protocol.admin.AdminRevokeSessionsResponse
import com.zxhhyj.music.protocol.admin.AdminSaveAnnouncementRequest
import com.zxhhyj.music.protocol.admin.AdminSetQuotaRequest
import com.zxhhyj.music.protocol.admin.AdminSubscriptionEventDto
import com.zxhhyj.music.protocol.admin.AdminSubscriptionHistoryResponse
import com.zxhhyj.music.protocol.admin.AdminTotpDisableRequest
import com.zxhhyj.music.protocol.admin.AdminTotpEnableRequest
import com.zxhhyj.music.protocol.admin.AdminTotpSetupResponse
import com.zxhhyj.music.protocol.admin.AdminTrackDto
import com.zxhhyj.music.protocol.admin.AdminTrackListResponse
import com.zxhhyj.music.protocol.admin.AdminUpdateAccountRequest
import com.zxhhyj.music.protocol.admin.AdminUpdateEmailTemplateRequest
import com.zxhhyj.music.protocol.admin.AdminUpdatePlanRequest
import com.zxhhyj.music.protocol.admin.AdminUsageDayDto
import com.zxhhyj.music.protocol.admin.AdminUsageResponse
import com.zxhhyj.music.protocol.admin.AdminUserDeviceDto
import com.zxhhyj.music.protocol.admin.AdminUserDevicesResponse
import com.zxhhyj.music.protocol.admin.AdminUserDto
import com.zxhhyj.music.protocol.admin.AdminUserListResponse
import com.zxhhyj.music.protocol.admin.AdminUserSessionDto
import com.zxhhyj.music.protocol.admin.AdminUserSessionsResponse
import com.zxhhyj.music.protocol.admin.AdminUserStatusRequest
import com.zxhhyj.music.protocol.admin.AnnouncementDto
import com.zxhhyj.music.protocol.admin.AnnouncementListResponse
import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.starmusic.auth.AdminAuthService
import com.zxhhyj.starmusic.auth.AdminPasskeyRecord
import com.zxhhyj.starmusic.auth.AdminPasskeyRepository
import com.zxhhyj.starmusic.auth.AdminPrincipal
import com.zxhhyj.starmusic.auth.AdminWebAuthnChallenge
import com.zxhhyj.starmusic.auth.AuthError
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.SecureRandomSource
import com.zxhhyj.starmusic.security.SECURITY_PATH
import com.zxhhyj.starmusic.security.SecurityPolicy
import com.zxhhyj.starmusic.auth.CodePurpose
import com.zxhhyj.starmusic.library.AdminError
import com.zxhhyj.starmusic.library.AdminAuditEntry
import com.zxhhyj.starmusic.library.AdminOpsRunner
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.AdminUserFilter
import com.zxhhyj.starmusic.library.AdminUserRow
import com.zxhhyj.starmusic.library.AuditFilter
import com.zxhhyj.starmusic.library.Plan
import com.zxhhyj.starmusic.library.UsageRow
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import kotlin.random.Random

/**
 * 管理后台 API。
 *
 * 与用户端 `/api/v1` 那棵树完全分开：
 * - 鉴权用 [AdminAuthService]；令牌 subject 带 `admin:` 前缀并携带 tokenVersion，
 *   每次请求校验账号状态，禁用/登出/改密后旧令牌立即失效；
 * - 只读角色（viewer）不能调用任何写接口；管理员账号管理只有 owner 可以；
 * - 每个写操作都会落一条审计（`t_audit`）。
 */
fun Application.adminModule(
    adminAuth: AdminAuthService,
    service: AdminService,
    deviceLimitEnforced: Boolean,
    /** 对象存储总容量；0 或负数表示不设上限。 */
    totalCapacityBytes: Long,
    nowMillis: () -> Long,
    /** 用户端认证服务：后台代发"重置密码"验证码时使用。 */
    auth: AuthService? = null,
    codeSender: CodeSender = DisabledCodeSender,
    /** 公告等实体的 id 生成器；生产由 server-native 注入密码学随机。 */
    newId: () -> String = { "ann_" + Random.nextLong().toString(16).removePrefix("-") },
    /** epoch 毫秒 → ISO 日期（yyyy-MM-dd），用于全站流量统计的日界。 */
    dayOf: (Long) -> String = { "1970-01-01" },
    /** 只有对象存储配置齐全时才注入；为 null 时手动运维接口返回 503。 */
    opsRunner: AdminOpsRunner? = null,
    /** 管理员 Passkey / WebAuthn 仓储；为 null 时相关接口返回 503。 */
    passkeys: AdminPasskeyRepository? = null,
) {
    installApiPlugins()

    routing {
        get(SECURITY_PATH) {
            call.requireAdmin(adminAuth, nowMillis())
            val guard = call.guard ?: throw Limited(30, true)
            call.respond(guard.store.overview())
        }
        put(SECURITY_PATH) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            requireOwner(principal)
            val policy = call.receive<SecurityPolicy>()
            if (!policy.valid()) throw AdminError.InvalidArgument
            val guard = call.guard ?: throw Limited(30, true)
            if (!guard.store.save(policy, principal.id)) {
                call.respond(HttpStatusCode.Conflict, ErrorResponse("stale_policy"))
                return@put
            }
            guard.sync()
            call.respond(guard.store.overview())
        }
        post(AdminApiPaths.LOGIN) {
            call.guard?.sensitive(call, "admin-login", 10, 60)
            val body = call.receive<AdminLoginRequest>()
            val now = nowMillis()
            try {
                val session = call.passwordWork(admin = true) {
                    adminAuth.login(body.email, body.password, now, body.totpCode)
                }
                try {
                    service.recordAudit(
                        session.adminId,
                        AdminService.ACTION_ADMIN_LOGIN,
                        session.email,
                        "role=${session.role} totp=${session.totpEnabled}",
                        now,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Best-effort audit logging.
                }
                call.respond(
                    AdminLoginResponse(
                        adminId = session.adminId,
                        email = session.email,
                        accessToken = session.accessToken,
                        expiresAt = session.expiresAt,
                        role = session.role,
                        totpEnabled = session.totpEnabled,
                    ),
                )
            } catch (e: AuthError) {
                try {
                    service.recordAudit(
                        adminId = "login:${body.email.trim().lowercase().take(120)}",
                        action = AdminService.ACTION_ADMIN_LOGIN_FAILED,
                        target = body.email.trim().lowercase().take(254),
                        detail = e::class.simpleName,
                        now = now,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    // Best-effort audit logging.
                }
                throw e
            }
        }

        post(AdminApiPaths.LOGOUT) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            adminAuth.logout(principal.id)
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_LOGOUT, principal.email, null, nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        // ---- Passkey / WebAuthn 登录与绑定 ----
        post("/api/v1/admin/auth/passkeys/login/options") {
            call.guard?.sensitive(call, "admin-passkey-opt", 20, 60)
            val repo = passkeys ?: run {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("passkey_unavailable"))
                return@post
            }
            val (rpId, _) = AdminWebAuthnVerifier.resolveRpAndOrigin(
                call.request.headers["Origin"],
                call.request.headers["X-Forwarded-Host"] ?: call.request.headers["Host"],
            ) ?: throw AdminError.InvalidArgument
            val body = try {
                call.receive<AdminPasskeyLoginOptionsRequest>()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
                AdminPasskeyLoginOptionsRequest()
            }
            val now = nowMillis()
            repo.purgeExpiredChallenges(now)
            val allowIds = body.email?.trim()?.takeIf { it.isNotEmpty() }?.let { email ->
                adminAuth.findActiveAdminIdByEmail(email)?.let { uid ->
                    repo.listByAdmin(uid).map { it.credentialId }
                }
            }.orEmpty()
            val challenge = Base64Url.encode(SecureRandomSource.bytes(32))
            repo.saveChallenge(
                AdminWebAuthnChallenge(
                    challenge = challenge,
                    purpose = AdminWebAuthnChallenge.PURPOSE_LOGIN,
                    adminId = null,
                    expiresAt = now + PASSKEY_CHALLENGE_TTL_MILLIS,
                    createdAt = now,
                ),
            )
            call.respond(
                AdminPasskeyLoginOptionsResponse(
                    challenge = challenge,
                    rpId = rpId,
                    allowCredentialIds = allowIds,
                ),
            )
        }

        post("/api/v1/admin/auth/passkeys/login/verify") {
            call.guard?.sensitive(call, "admin-login", 10, 60)
            val repo = passkeys ?: run {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("passkey_unavailable"))
                return@post
            }
            val (rpId, origin) = AdminWebAuthnVerifier.resolveRpAndOrigin(
                call.request.headers["Origin"],
                call.request.headers["X-Forwarded-Host"] ?: call.request.headers["Host"],
            ) ?: throw AdminError.InvalidArgument
            val body = call.receive<AdminPasskeyLoginVerifyRequest>()
            val now = nowMillis()
            val consumed = repo.consumeChallenge(body.challenge, AdminWebAuthnChallenge.PURPOSE_LOGIN, now)
                ?: throw AuthError.InvalidSession
            val stored = repo.findByCredentialId(body.credentialId) ?: throw AuthError.WrongPassword
            val verified = try {
                AdminWebAuthnVerifier.verifyAssertion(
                    expectedChallenge = consumed.challenge,
                    expectedOrigin = origin,
                    expectedRpId = rpId,
                    storedPublicKeyB64 = stored.publicKey,
                    storedSignCount = stored.signCount,
                    clientDataJsonB64 = body.clientDataJSON,
                    authenticatorDataB64 = body.authenticatorData,
                    signatureB64 = body.signature,
                )
            } catch (_: IllegalArgumentException) {
                try {
                    service.recordAudit(
                        adminId = "passkey:${stored.adminId}",
                        action = AdminService.ACTION_ADMIN_LOGIN_FAILED,
                        target = stored.adminId,
                        detail = "passkey_verify_failed",
                        now = now,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                }
                throw AuthError.WrongPassword
            }
            val session = adminAuth.loginVerifiedAdmin(stored.adminId, now)
            repo.updateUsage(stored.credentialId, verified.newSignCount, now)
            try {
                service.recordAudit(
                    session.adminId,
                    AdminService.ACTION_ADMIN_LOGIN,
                    session.email,
                    "role=${session.role} method=passkey label=${stored.label}",
                    now,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Exception) {
            }
            call.respond(
                AdminLoginResponse(
                    adminId = session.adminId,
                    email = session.email,
                    accessToken = session.accessToken,
                    expiresAt = session.expiresAt,
                    role = session.role,
                    totpEnabled = session.totpEnabled,
                ),
            )
        }

        get("/api/v1/admin/auth/passkeys") {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val repo = passkeys ?: run {
                call.respond(AdminPasskeysResponse(emptyList()))
                return@get
            }
            val rows = repo.listByAdmin(principal.id).map {
                AdminPasskeyDto(
                    credentialId = it.credentialId,
                    label = it.label,
                    createdAt = it.createdAt,
                    lastUsedAt = it.lastUsedAt,
                )
            }
            call.respond(AdminPasskeysResponse(rows))
        }

        post("/api/v1/admin/auth/passkeys/register/options") {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val repo = passkeys ?: run {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("passkey_unavailable"))
                return@post
            }
            val (rpId, _) = AdminWebAuthnVerifier.resolveRpAndOrigin(
                call.request.headers["Origin"],
                call.request.headers["X-Forwarded-Host"] ?: call.request.headers["Host"],
            ) ?: throw AdminError.InvalidArgument
            val now = nowMillis()
            repo.purgeExpiredChallenges(now)
            val challenge = Base64Url.encode(SecureRandomSource.bytes(32))
            repo.saveChallenge(
                AdminWebAuthnChallenge(
                    challenge = challenge,
                    purpose = AdminWebAuthnChallenge.PURPOSE_REGISTER,
                    adminId = principal.id,
                    expiresAt = now + PASSKEY_CHALLENGE_TTL_MILLIS,
                    createdAt = now,
                ),
            )
            call.respond(
                AdminPasskeyRegisterOptionsResponse(
                    challenge = challenge,
                    rpId = rpId,
                    rpName = "Star Music Admin",
                    userId = Base64Url.encode(principal.id.encodeToByteArray()),
                    userEmail = principal.email,
                    excludeCredentialIds = repo.listByAdmin(principal.id).map { it.credentialId },
                ),
            )
        }

        post("/api/v1/admin/auth/passkeys/register/verify") {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val repo = passkeys ?: run {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("passkey_unavailable"))
                return@post
            }
            val (rpId, origin) = AdminWebAuthnVerifier.resolveRpAndOrigin(
                call.request.headers["Origin"],
                call.request.headers["X-Forwarded-Host"] ?: call.request.headers["Host"],
            ) ?: throw AdminError.InvalidArgument
            val body = call.receive<AdminPasskeyRegisterVerifyRequest>()
            val now = nowMillis()
            val consumed = repo.consumeChallenge(body.challenge, AdminWebAuthnChallenge.PURPOSE_REGISTER, now)
            if (consumed == null || consumed.adminId != principal.id) throw AdminError.InvalidArgument
            val verified = try {
                AdminWebAuthnVerifier.verifyRegistration(
                    expectedChallenge = consumed.challenge,
                    expectedOrigin = origin,
                    expectedRpId = rpId,
                    credentialId = body.credentialId,
                    clientDataJsonB64 = body.clientDataJSON,
                    attestationObjectB64 = body.attestationObject,
                )
            } catch (_: IllegalArgumentException) {
                throw AdminError.InvalidArgument
            }
            val label = body.label?.trim()?.take(60).orEmpty().ifBlank { "Passkey" }
            val record = AdminPasskeyRecord(
                credentialId = verified.credentialId,
                adminId = principal.id,
                label = label,
                publicKey = verified.publicKeyBase64Url,
                signCount = verified.signCount,
                transports = body.transports.take(8).joinToString(","),
                createdAt = now,
            )
            if (!repo.insert(record)) throw AdminError.InvalidArgument
            service.recordAudit(principal.id, "admin.passkey.add", principal.email, "label=$label", now)
            call.respond(
                AdminPasskeyDto(
                    credentialId = record.credentialId,
                    label = record.label,
                    createdAt = record.createdAt,
                    lastUsedAt = null,
                ),
            )
        }

        delete("/api/v1/admin/auth/passkeys/{credentialId}") {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val repo = passkeys ?: run {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("passkey_unavailable"))
                return@delete
            }
            val credId = call.parameters["credentialId"] ?: throw AdminError.InvalidArgument
            if (!repo.delete(principal.id, credId)) throw AdminError.InvalidArgument
            service.recordAudit(principal.id, "admin.passkey.delete", principal.email, credId.take(24), nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        get(AdminApiPaths.ME) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            call.respond(
                AdminMeResponse(
                    adminId = principal.id,
                    email = principal.email,
                    role = principal.role,
                    totpEnabled = principal.totpEnabled,
                ),
            )
        }

        post(AdminApiPaths.ME_PASSWORD) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val body = call.receive<AdminChangePasswordRequest>()
            val now = nowMillis()
            val session = adminAuth.changePassword(principal.id, body.currentPassword, body.newPassword, now)
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_PASSWORD, principal.email, null, now)
            call.respond(session.toResponse())
        }

        post(AdminApiPaths.ME_TOTP_SETUP) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val (secret, uri) = adminAuth.beginTotpSetup(principal.id)
            call.respond(AdminTotpSetupResponse(secret = secret, otpauthUri = uri))
        }

        post(AdminApiPaths.ME_TOTP_ENABLE) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val body = call.receive<AdminTotpEnableRequest>()
            val now = nowMillis()
            adminAuth.enableTotp(principal.id, body.secret, body.code, now)
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_TOTP_ENABLE, principal.email, null, now)
            call.respond(HttpStatusCode.NoContent)
        }

        post(AdminApiPaths.ME_TOTP_DISABLE) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            val body = call.receive<AdminTotpDisableRequest>()
            val now = nowMillis()
            adminAuth.disableTotp(principal.id, body.password)
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_TOTP_DISABLE, principal.email, null, now)
            call.respond(HttpStatusCode.NoContent)
        }

        // ---------------------------------------------------------------- 管理员账号

        get(AdminApiPaths.ADMINS) {
            val principal = call.requireAdmin(adminAuth, nowMillis())
            requireOwner(principal)
            call.respond(AdminAccountListResponse(adminAuth.adminAccounts().map { it.toDto() }))
        }

        post(AdminApiPaths.ADMINS) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            requireOwner(principal)
            val body = call.receive<AdminCreateAccountRequest>()
            val now = nowMillis()
            val created = adminAuth.createAdmin(principal, body.email, body.password, body.role, now)
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_CREATE, created.email, "role=${created.role}", now)
            call.respond(created.toDto())
        }

        put(AdminApiPaths.ADMIN_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            requireOwner(principal)
            val id = call.pathParam("id")
            val body = call.receive<AdminUpdateAccountRequest>()
            val now = nowMillis()
            val updated = adminAuth.updateAdmin(principal, id, body.role, body.disabled)
            service.recordAudit(
                principal.id,
                AdminService.ACTION_ADMIN_UPDATE,
                updated.email,
                "role=${updated.role} disabled=${updated.disabled}",
                now,
            )
            call.respond(updated.toDto())
        }

        post(AdminApiPaths.ADMIN_PASSWORD_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            requireOwner(principal)
            val id = call.pathParam("id")
            val body = call.receive<AdminResetPasswordRequest>()
            val now = nowMillis()
            if (!adminAuth.resetAdminPassword(principal, id, body.password)) throw AdminError.UserNotFound
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_PASSWORD, id, "reset", now)
            call.respond(HttpStatusCode.NoContent)
        }

        delete(AdminApiPaths.ADMIN_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            requireOwner(principal)
            val id = call.pathParam("id")
            val now = nowMillis()
            if (!adminAuth.deleteAdmin(principal, id)) throw AdminError.UserNotFound
            service.recordAudit(principal.id, AdminService.ACTION_ADMIN_DELETE, id, null, now)
            call.respond(HttpStatusCode.NoContent)
        }

        // ---------------------------------------------------------------- 用户

        get(AdminApiPaths.USERS_EXPORT) {
            call.requireAdmin(adminAuth, nowMillis())
            val now = nowMillis()
            val filter = call.userFilter(now)
            val query = call.request.queryParameters["query"]
            val all = mutableListOf<AdminUserDto>()
            var cursor: String? = null
            var pages = 0
            while (pages < 20) {
                val (rows, next) = service.users(query, cursor, 200, filter, now)
                all += rows.map { it.toDto(now) }
                pages++
                if (next == null) break
                cursor = next
            }
            val content = buildString {
                append("id,email,status,plan,quota_bytes,used_bytes,pending_bytes,plan_expires_at,created_at\n")
                all.forEach {
                    append(csvRow(listOf<Any?>(
                        it.id, it.email, it.status, it.plan, it.quotaBytes, it.usedBytes,
                        it.pendingBytes, it.planExpiresAt ?: "", it.createdAt,
                    )))
                    append('\n')
                }
            }
            call.respondCsv("users.csv", content)
        }

        get(AdminApiPaths.USERS) {
            call.requireAdmin(adminAuth, nowMillis())
            val now = nowMillis()
            val filter = call.userFilter(now)
            val query = call.request.queryParameters["query"]
            val (rows, next) = service.users(
                query = query,
                cursor = call.request.queryParameters["cursor"],
                limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                filter = filter,
                now = now,
            )
            call.respond(
                AdminUserListResponse(
                    users = rows.map { it.toDto(now) },
                    nextCursor = next,
                    total = service.userCount(filter, now, query),
                ),
            )
        }

        get(AdminApiPaths.USER_PATTERN) {
            call.requireAdmin(adminAuth, nowMillis())
            call.respond(service.user(call.pathParam("id")).toDto(nowMillis()))
        }

        get(AdminApiPaths.USER_USAGE_PATTERN) {
            call.requireAdmin(adminAuth, nowMillis())
            val days = service.usage(
                userId = call.pathParam("id"),
                from = call.request.queryParameters["from"],
                to = call.request.queryParameters["to"],
            )
            call.respond(days.toResponse())
        }

        post(AdminApiPaths.USER_SUBSCRIPTION_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminGrantPlanRequest>()
            val row = service.grantPlan(principal.id, call.pathParam("id"), body.plan, body.days, nowMillis())
            call.respond(row.toDto(nowMillis()))
        }

        delete(AdminApiPaths.USER_SUBSCRIPTION_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            call.respond(service.revokePlan(principal.id, call.pathParam("id"), nowMillis()).toDto(nowMillis()))
        }

        get(AdminApiPaths.USER_SUBSCRIPTION_HISTORY_PATTERN) {
            call.requireAdmin(adminAuth, nowMillis())
            val events = service.subscriptionHistory(call.pathParam("id"))
            call.respond(AdminSubscriptionHistoryResponse(events.map { it.toDto() }))
        }

        post(AdminApiPaths.USER_QUOTA_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminSetQuotaRequest>()
            call.respond(
                service.setQuota(principal.id, call.pathParam("id"), body.quotaBytes, nowMillis()).toDto(nowMillis()),
            )
        }

        post(AdminApiPaths.USER_STATUS_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminUserStatusRequest>()
            call.respond(
                service.setUserStatus(principal.id, call.pathParam("id"), body.status, nowMillis())
                    .toDto(nowMillis()),
            )
        }

        get(AdminApiPaths.USER_SESSIONS_PATTERN) {
            call.requireAdmin(adminAuth, nowMillis())
            val now = nowMillis()
            val sessions = service.userSessions(call.pathParam("id"))
            call.respond(
                AdminUserSessionsResponse(
                    sessions.map {
                        AdminUserSessionDto(
                            id = it.id,
                            deviceId = it.deviceId,
                            userAgent = it.userAgent,
                            expiresAt = it.expiresAt,
                            lastSeenAt = it.lastSeenAt,
                            createdAt = it.createdAt,
                            revokedAt = it.revokedAt,
                            active = it.active(now),
                        )
                    },
                ),
            )
        }

        delete(AdminApiPaths.USER_SESSION_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            service.revokeUserSession(
                principal.id,
                call.pathParam("id"),
                call.pathParam("sessionId"),
                nowMillis(),
            )
            call.respond(HttpStatusCode.NoContent)
        }

        post(AdminApiPaths.USER_SESSIONS_REVOKE_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val revoked = service.revokeUserSessions(principal.id, call.pathParam("id"), nowMillis())
            call.respond(AdminRevokeSessionsResponse(revoked))
        }

        get(AdminApiPaths.USER_DEVICES_PATTERN) {
            call.requireAdmin(adminAuth, nowMillis())
            val devices = service.userDevices(call.pathParam("id"))
            call.respond(
                AdminUserDevicesResponse(
                    devices.map { AdminUserDeviceDto(it.id, it.name, it.lastSeen, it.createdAt) },
                ),
            )
        }

        post(AdminApiPaths.USER_RESET_CODE_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val user = service.user(call.pathParam("id"))
            if (user.email.isBlank()) throw AdminError.InvalidArgument
            val authService = auth ?: error("auth service not configured")
            call.issueCode(authService, codeSender, user.email, CodePurpose.RESET)
            service.recordAudit(principal.id, "user.reset_code", user.id, "email=${user.email}", nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        get(AdminApiPaths.USER_TRACKS_PATTERN) {
            call.requireAdmin(adminAuth, nowMillis())
            val (tracks, total) = service.tracks(
                query = call.request.queryParameters["query"],
                userId = call.pathParam("id"),
                includeDeleted = call.request.queryParameters["includeDeleted"] == "true",
                limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                offset = call.request.queryParameters["offset"]?.toIntOrNull(),
            )
            call.respond(AdminTrackListResponse(tracks.map { it.toDto() }, total))
        }

        // ---------------------------------------------------------------- 套餐

        get(AdminApiPaths.PLANS) {
            call.requireAdmin(adminAuth, nowMillis())
            val overview = service.storageOverview(totalCapacityBytes)
            call.respond(
                AdminPlanListResponse(
                    plans = service.plans().map { it.toDto() },
                    deviceLimitEnforced = deviceLimitEnforced,
                    storageUsedBytes = overview.usedBytes,
                    storageCapacityBytes = overview.totalCapacityBytes,
                ),
            )
        }

        post(AdminApiPaths.PLANS) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminCreatePlanRequest>()
            val created = service.createPlan(
                principal.id,
                Plan(
                    code = body.code.trim().lowercase(),
                    name = body.name,
                    priceCents = body.priceCents,
                    quotaBytes = body.quotaBytes,
                    trafficBytes = body.trafficBytes,
                    maxDevices = body.maxDevices,
                    allowStream = body.allowStream,
                    maxBitrate = body.maxBitrate,
                    allowDownload = body.allowDownload,
                    sortOrder = body.sortOrder,
                    active = body.active,
                    durationDays = body.durationDays,
                    huaweiProductId = body.huaweiProductId?.trim()?.takeIf { it.isNotEmpty() },
                    huaweiProductType = body.huaweiProductType.trim().ifEmpty { "non_renewable" },
                ),
                nowMillis(),
            )
            call.respond(created.toDto())
        }

        put(AdminApiPaths.PLAN_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val code = call.pathParam("code")
            val body = call.receive<AdminUpdatePlanRequest>()
            val updated = Plan(
                code = code,
                name = body.name,
                priceCents = body.priceCents,
                quotaBytes = body.quotaBytes,
                trafficBytes = body.trafficBytes,
                maxDevices = body.maxDevices,
                allowStream = body.allowStream,
                maxBitrate = body.maxBitrate,
                allowDownload = body.allowDownload,
                sortOrder = body.sortOrder,
                active = body.active,
                durationDays = body.durationDays,
                huaweiProductId = body.huaweiProductId?.trim()?.takeIf { it.isNotEmpty() },
                huaweiProductType = body.huaweiProductType.trim().ifEmpty { "non_renewable" },
            )
            call.respond(service.updatePlan(principal.id, updated, nowMillis()).toDto())
        }

        delete(AdminApiPaths.PLAN_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            service.deletePlan(principal.id, call.pathParam("code"), nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        // ---------------------------------------------------------------- 审计

        get(AdminApiPaths.AUDIT_EXPORT) {
            call.requireAdmin(adminAuth, nowMillis())
            val filter = call.auditFilter()
            val all = mutableListOf<AdminAuditDto>()
            var offset = 0
            var pages = 0
            while (pages < 25) {
                val (entries, total) = service.auditLog(200, offset, filter)
                all += entries.map { it.toDto() }
                offset += entries.size
                pages++
                if (entries.size < 200 || offset >= total) break
            }
            val content = buildString {
                append("id,created_at,admin_id,action,target,detail\n")
                all.forEach { entry ->
                    append(csvRow(listOf<Any?>(
                        entry.id, entry.createdAt, entry.adminId, entry.action,
                        entry.target ?: "", entry.detail ?: "",
                    )))
                    append('\n')
                }
            }
            call.respondCsv("audit.csv", content)
        }

        get(AdminApiPaths.AUDIT) {
            call.requireAdmin(adminAuth, nowMillis())
            val (entries, total) = service.auditLog(
                limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                offset = call.request.queryParameters["offset"]?.toIntOrNull(),
                filter = call.auditFilter(),
            )
            call.respond(AdminAuditListResponse(entries.map { it.toDto() }, total))
        }

        // ---------------------------------------------------------------- 全站观测与运维

        get(AdminApiPaths.OVERVIEW) {
            call.requireAdmin(adminAuth, nowMillis())
            val now = nowMillis()
            val overview = service.overview(
                totalCapacityBytes = totalCapacityBytes,
                now = now,
                today = dayOf(now),
                sinceDay = dayOf(now - 29L * AdminService.MILLIS_PER_DAY),
                expiringBefore = now + 7L * AdminService.MILLIS_PER_DAY,
            )
            call.respond(
                AdminOverviewDto(
                    usersTotal = overview.usersTotal,
                    usersActive = overview.usersActive,
                    usersDisabled = overview.usersDisabled,
                    tracksTotal = overview.tracksTotal,
                    tracksDeleted = overview.tracksDeleted,
                    storageUsedBytes = overview.storageUsedBytes,
                    storageCapacityBytes = totalCapacityBytes,
                    trafficTodayBytesOut = overview.trafficTodayBytesOut,
                    trafficTodayBytesIn = overview.trafficTodayBytesIn,
                    traffic30dBytesOut = overview.traffic30dBytesOut,
                    traffic30dBytesIn = overview.traffic30dBytesIn,
                    uploadsPending = overview.uploadsPending,
                    gcPending = overview.gcPending,
                    nodesTotal = overview.nodesTotal,
                    nodesOnline = overview.nodesOnline,
                    subscriptionsActive = overview.subscriptionsActive,
                    subscriptionsExpiringSoon = overview.subscriptionsExpiringSoon,
                    playsToday = overview.playsToday,
                    playlistsTotal = overview.playlistsTotal,
                    ordersTotal = overview.ordersTotal,
                    paidOrdersTotal = overview.paidOrdersTotal,
                ),
            )
        }

        get(AdminApiPaths.OPS_RUNS) {
            call.requireAdmin(adminAuth, nowMillis())
            val runs = service.opsRuns(call.request.queryParameters["limit"]?.toIntOrNull())
            call.respond(AdminOpsRunsResponse(runs.map { it.toDto() }))
        }

        post(AdminApiPaths.OPS_RUN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminOpsRunRequest>()
            if (body.kind !in AdminOpsKinds.ALL && body.kind != "free-inactive-cleanup") {
                throw AdminError.InvalidArgument
            }
            val runner = opsRunner ?: run {
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("object storage is not configured"))
                return@post
            }
            val run = runner.run(body.kind, principal.id, nowMillis())
            call.respond(run.toDto())
        }

        get(AdminApiPaths.OPS_ORPHANS) {
            call.requireAdmin(adminAuth, nowMillis())
            val rows = service.orphanObjects(call.request.queryParameters["limit"]?.toIntOrNull())
            call.respond(AdminOrphanObjectsResponse(rows.map { AdminOrphanObjectDto(it.objectKey, it.userId, it.reason, it.attempts, it.createdAt) }))
        }

        get(AdminApiPaths.OPS_UPLOADS) {
            call.requireAdmin(adminAuth, nowMillis())
            val rows = service.pendingUploads(nowMillis(), call.request.queryParameters["limit"]?.toIntOrNull())
            call.respond(AdminPendingUploadsResponse(rows.map {
                AdminPendingUploadDto(it.id, it.userId, it.objectKey, it.coverKey, it.sizeBytes, it.status, it.expiresAt, it.createdAt)
            }))
        }

        get(AdminApiPaths.NODES) {
            call.requireAdmin(adminAuth, nowMillis())
            val now = nowMillis()
            val nodes = service.mediaNodes(now)
            call.respond(
                AdminMediaNodesResponse(
                    nodes.map {
                        AdminMediaNodeDto(
                            id = it.id,
                            origin = it.origin,
                            capacityBytesPerSecond = it.capacityBytesPerSecond,
                            leaseUntil = it.leaseUntil,
                            activeUploads = it.activeUploads,
                            activeStreams = it.activeStreams,
                            uploadBytesPerSecond = it.uploadBytesPerSecond,
                            downloadBytesPerSecond = it.downloadBytesPerSecond,
                            reservedUploads = it.reservedUploads,
                            reservedStreams = it.reservedStreams,
                            online = it.online(now),
                        )
                    },
                ),
            )
        }

        // ---------------------------------------------------------------- 内容

        get(AdminApiPaths.TRACKS) {
            call.requireAdmin(adminAuth, nowMillis())
            val (tracks, total) = service.tracks(
                query = call.request.queryParameters["query"],
                userId = call.request.queryParameters["userId"],
                includeDeleted = call.request.queryParameters["includeDeleted"] == "true",
                limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                offset = call.request.queryParameters["offset"]?.toIntOrNull(),
            )
            call.respond(AdminTrackListResponse(tracks.map { it.toDto() }, total))
        }

        delete(AdminApiPaths.TRACK_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            service.setTrackDeleted(principal.id, call.pathParam("id"), deleted = true, now = nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        post(AdminApiPaths.TRACK_RESTORE_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            service.setTrackDeleted(principal.id, call.pathParam("id"), deleted = false, now = nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        get(AdminApiPaths.PLAYLISTS) {
            call.requireAdmin(adminAuth, nowMillis())
            val (rows, total) = service.playlists(
                query = call.request.queryParameters["query"],
                userId = call.request.queryParameters["userId"],
                limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                offset = call.request.queryParameters["offset"]?.toIntOrNull(),
            )
            call.respond(AdminPlaylistListResponse(rows.map {
                AdminPlaylistDto(it.id, it.userId, it.userEmail, it.name, it.createdAt, it.updatedAt, it.trackCount)
            }, total))
        }

        get(AdminApiPaths.PLAYS) {
            call.requireAdmin(adminAuth, nowMillis())
            val (rows, total) = service.plays(
                query = call.request.queryParameters["query"],
                userId = call.request.queryParameters["userId"],
                limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                offset = call.request.queryParameters["offset"]?.toIntOrNull(),
            )
            call.respond(AdminPlayEventListResponse(rows.map {
                AdminPlayEventDto(it.id, it.userId, it.userEmail, it.trackId, it.trackTitle, it.playedAt, it.positionMs, it.completed)
            }, total))
        }

        // ---------------------------------------------------------------- 公告 / 邮件模板

        get(AdminApiPaths.ANNOUNCEMENTS) {
            call.requireAdmin(adminAuth, nowMillis())
            call.respond(AdminAnnouncementListResponse(service.announcements().map { it.toDto() }))
        }

        post(AdminApiPaths.ANNOUNCEMENTS) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminSaveAnnouncementRequest>()
            val now = nowMillis()
            val created = service.createAnnouncement(
                adminId = principal.id,
                id = newId(),
                title = body.title,
                content = body.content,
                active = body.active,
                publishedAt = body.publishedAt,
                expiresAt = body.expiresAt,
                now = now,
            )
            call.respond(created.toDto())
        }

        put(AdminApiPaths.ANNOUNCEMENT_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val body = call.receive<AdminSaveAnnouncementRequest>()
            val updated = service.updateAnnouncement(
                adminId = principal.id,
                id = call.pathParam("id"),
                title = body.title,
                content = body.content,
                active = body.active,
                publishedAt = body.publishedAt,
                expiresAt = body.expiresAt,
                now = nowMillis(),
            )
            call.respond(updated.toDto())
        }

        delete(AdminApiPaths.ANNOUNCEMENT_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            service.deleteAnnouncement(principal.id, call.pathParam("id"), nowMillis())
            call.respond(HttpStatusCode.NoContent)
        }

        get(AdminApiPaths.EMAIL_TEMPLATES) {
            call.requireAdmin(adminAuth, nowMillis())
            call.respond(
                AdminEmailTemplateListResponse(service.emailTemplates().map {
                    AdminEmailTemplateDto(it.code, it.subject, it.textBody, it.htmlBody, it.updatedAt)
                }),
            )
        }

        put(AdminApiPaths.EMAIL_TEMPLATE_PATTERN) {
            val principal = call.requireAdmin(adminAuth, nowMillis(), write = true)
            val code = call.pathParam("code")
            val body = call.receive<AdminUpdateEmailTemplateRequest>()
            val updated = service.updateEmailTemplate(
                adminId = principal.id,
                code = code,
                subject = body.subject,
                textBody = body.textBody,
                htmlBody = body.htmlBody,
                now = nowMillis(),
            )
            call.respond(AdminEmailTemplateDto(updated.code, updated.subject, updated.textBody, updated.htmlBody, updated.updatedAt))
        }
    }
}

/** 公开的公告列表：只返回当前生效的公告，供用户端展示。 */
fun Application.announcementModule(
    service: AdminService,
    nowMillis: () -> Long,
) {
    installApiPlugins()
    routing {
        get(StarMusicApiPaths.ANNOUNCEMENTS) {
            val now = nowMillis()
            call.respond(
                AnnouncementListResponse(
                    service.visibleAnnouncements(now).map {
                        AnnouncementDto(it.id, it.title, it.content, it.publishedAt, it.expiresAt)
                    },
                ),
            )
        }
    }
}

private suspend fun ApplicationCall.requireAdmin(
    adminAuth: AdminAuthService,
    now: Long,
    write: Boolean = false,
): AdminPrincipal {
    val header = request.headers[HttpHeaders.Authorization] ?: throw AuthError.InvalidSession
    val token = header.removePrefix("Bearer ").trim()
    if (token.isEmpty() || token == header) throw AuthError.InvalidSession
    val principal = adminAuth.authenticate(token, now)
    if (write && !principal.canWrite) throw AuthError.Forbidden
    return principal
}

private fun requireOwner(principal: AdminPrincipal) {
    if (!principal.canManageAdmins) throw AuthError.Forbidden
}

private fun ApplicationCall.pathParam(name: String): String =
    requireNotNull(parameters[name]) { "missing $name" }

private fun ApplicationCall.userFilter(now: Long): AdminUserFilter {
    val params = request.queryParameters
    val status = params["status"]?.trim()?.takeIf { it.isNotEmpty() }
    val plan = params["plan"]?.trim()?.takeIf { it.isNotEmpty() }
    val expiringDays = params["expiringDays"]?.takeIf { it.isNotBlank() }?.toIntOrNull()
    val expired = when (params["expired"]?.lowercase()) {
        "true", "1" -> true
        "false", "0" -> false
        else -> null
    }
    return AdminUserFilter(status = status, plan = plan, expiringDays = expiringDays, expired = expired, now = now)
}

private fun ApplicationCall.auditFilter(): AuditFilter {
    val params = request.queryParameters
    return AuditFilter(
        adminId = params["adminId"]?.trim()?.takeIf { it.isNotEmpty() },
        action = params["action"]?.trim()?.takeIf { it.isNotEmpty() },
        target = params["target"]?.trim()?.takeIf { it.isNotEmpty() },
        from = params["from"]?.takeIf { it.isNotBlank() }?.toLongOrNull(),
        to = params["to"]?.takeIf { it.isNotBlank() }?.toLongOrNull(),
    )
}

private fun List<UsageRow>.toResponse() = AdminUsageResponse(
    days = map { AdminUsageDayDto(it.day, it.bytesOut, it.bytesIn) },
    totalBytesOut = sumOf { it.bytesOut },
    totalBytesIn = sumOf { it.bytesIn },
)

private fun AdminUserRow.toDto(now: Long) = AdminUserDto(
    id = id,
    email = email,
    status = status,
    quotaBytes = quotaBytes,
    usedBytes = usedBytes,
    pendingBytes = pendingBytes,
    createdAt = createdAt,
    plan = effectivePlan(now),
    planStartedAt = planStartedAt,
    planExpiresAt = planExpiresAt,
    planSource = planSource,
)

private fun Plan.toDto() = AdminPlanDto(
    code = code,
    name = name,
    priceCents = priceCents,
    quotaBytes = quotaBytes,
    trafficBytes = trafficBytes,
    maxDevices = maxDevices,
    allowStream = allowStream,
    maxBitrate = maxBitrate,
    allowDownload = allowDownload,
    active = active,
    sortOrder = sortOrder,
    durationDays = durationDays,
    huaweiProductId = huaweiProductId,
    huaweiProductType = huaweiProductType,
)

private fun AdminAuditEntry.toDto() = AdminAuditDto(
    id = id,
    adminId = adminId,
    action = action,
    target = target,
    detail = detail,
    createdAt = createdAt,
)

private fun com.zxhhyj.starmusic.library.AdminOpsRun.toDto() = AdminOpsRunDto(
    id = id,
    kind = kind,
    status = status,
    summary = summary,
    triggeredBy = triggeredBy,
    startedAt = startedAt,
    finishedAt = finishedAt,
)

private fun com.zxhhyj.starmusic.library.AdminTrackRow.toDto() = AdminTrackDto(
    id = id,
    userId = userId,
    userEmail = userEmail,
    title = title,
    artist = artist,
    album = album,
    durationMs = durationMs,
    sizeBytes = sizeBytes,
    mime = mime,
    createdAt = createdAt,
    deletedAt = deletedAt,
    coverKey = coverKey,
)

private fun com.zxhhyj.starmusic.library.SubscriptionEvent.toDto() = AdminSubscriptionEventDto(
    id = id,
    userId = userId,
    action = action,
    plan = plan,
    days = days,
    startedAt = startedAt,
    expiresAt = expiresAt,
    source = source,
    adminId = adminId,
    detail = detail,
    createdAt = createdAt,
)

private fun com.zxhhyj.starmusic.library.Announcement.toDto() = AdminAnnouncementDto(
    id = id,
    title = title,
    content = content,
    active = active,
    publishedAt = publishedAt,
    expiresAt = expiresAt,
    createdBy = createdBy,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private fun com.zxhhyj.starmusic.auth.AdminAccount.toDto() = AdminAccountDto(
    id = id,
    email = email,
    role = role,
    disabled = disabled,
    totpEnabled = totpSecret != null,
    createdAt = createdAt,
)

private fun com.zxhhyj.starmusic.auth.AdminSession.toResponse() = AdminLoginResponse(
    adminId = adminId,
    email = email,
    accessToken = accessToken,
    expiresAt = expiresAt,
    role = role,
    totpEnabled = totpEnabled,
)

private fun csvRow(row: List<Any?>): String = row.joinToString(",") { value ->
    val text = value?.toString() ?: ""
    if (text.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) {
        "\"" + text.replace("\"", "\"\"") + "\""
    } else {
        text
    }
}

private suspend fun ApplicationCall.respondCsv(filename: String, csv: String) {
    response.headers.append(
        HttpHeaders.ContentDisposition,
        "attachment; filename=\"$filename\"",
    )
    respondText(csv, ContentType.parse("text/csv; charset=utf-8"), HttpStatusCode.OK)
}
