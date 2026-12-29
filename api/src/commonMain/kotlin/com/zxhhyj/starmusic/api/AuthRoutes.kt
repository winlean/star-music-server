package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.AuthError
import com.zxhhyj.starmusic.auth.AuthResult
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.CodePurpose
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

/** 发码通道。测试里替换成「记下来」，生产里推给邮件服务。 */
fun interface CodeSender {
    suspend fun send(email: String, purpose: CodePurpose, code: String)
}

/** 未配置投递渠道时，在签发验证码之前拒绝请求。 */
object DisabledCodeSender : CodeSender {
    override suspend fun send(email: String, purpose: CodePurpose, code: String): Nothing = throw Limited(60, true)
}

internal suspend fun ApplicationCall.issueCode(
    service: AuthService, sender: CodeSender, email: String, purpose: CodePurpose,
) {
    if (sender === DisabledCodeSender) throw Limited(60, true)
    val code = service.requestCode(email, purpose) { guard?.reserve(it) }
    sender.send(email.trim().lowercase(), purpose, code)
}

/** 本地开发：把验证码打到 stdout，方便直接 curl。生产禁用。 */
class ConsoleCodeSender(private val log: (String) -> Unit = ::println) : CodeSender {
    override suspend fun send(email: String, purpose: CodePurpose, code: String) {
        log("[code] $email $purpose -> $code")
    }
}

/**
 * 认证路由。只依赖 ktor-server-core，不绑引擎——所以既能编到 Native，也能用 test-host 跑集成测试。
 */
fun Application.authModule(
    service: AuthService,
    runtime: String = "kotlin",
    codeSender: CodeSender = DisabledCodeSender,
) {
    installApiPlugins()

    routing {
        get("/api/health") {
            call.respond(HealthResponse(status = "ok", runtime = runtime))
        }

        route("/api/v1/auth") {
            post("/code") {
                call.guard?.sensitive(call, "mail", 20, 3600)
                val body = call.receive<CodeRequest>()
                val purpose = parsePurpose(body.purpose)
                if (purpose == CodePurpose.REGISTER) call.guard?.registration()
                call.issueCode(service, codeSender, body.email, purpose)
                call.respond(HttpStatusCode.NoContent)
            }

            post("/register") {
                call.guard?.registration()
                call.guard?.sensitive(call, "register", 10, 3600)
                val body = call.receive<RegisterRequest>()
                val result = call.passwordWork {
                    service.register(
                        email = body.email,
                        code = body.code,
                        password = body.password,
                        deviceId = body.deviceId,
                    )
                }
                call.respond(result.toResponse())
            }

            post("/login") {
                call.guard?.sensitive(call, "login", 10, 60)
                val body = call.receive<LoginRequest>()
                val result = call.passwordWork {
                    service.login(
                        email = body.email,
                        password = body.password,
                        deviceId = body.deviceId,
                    )
                }
                call.respond(result.toResponse())
            }

            post("/refresh") {
                val body = call.receive<RefreshRequest>()
                call.respond(service.refresh(body.refreshToken).toResponse())
            }

            post("/logout") {
                val body = call.receive<LogoutRequest>()
                service.logout(body.refreshToken)
                call.respond(HttpStatusCode.NoContent)
            }

            post("/reset") {
                val body = call.receive<com.zxhhyj.music.protocol.auth.StarMusicResetPasswordRequest>()
                call.passwordWork { service.resetPassword(body.email, body.code, body.password) }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun AuthResult.toResponse() = AuthResponse(
    userId = userId,
    accessToken = accessToken,
    refreshToken = refreshToken,
    expiresAt = refreshExpiresAt,
)

private fun parsePurpose(raw: String): CodePurpose = when (raw.trim().lowercase()) {
    "register" -> CodePurpose.REGISTER
    "login" -> CodePurpose.LOGIN
    "reset" -> CodePurpose.RESET
    "bind" -> CodePurpose.BIND
    else -> throw IllegalArgumentException("unknown purpose: $raw")
}

/**
 * 错误 → 状态码。这张表是 API 契约的一部分，测试逐个锁住。
 */
internal fun statusOf(error: AuthError): HttpStatusCode = when (error) {
    AuthError.InvalidEmail,
    AuthError.CodeMissing,
    AuthError.CodeExpired,
    AuthError.CodeWrong,
    AuthError.CodeTooManyAttempts,
    -> HttpStatusCode.BadRequest

    AuthError.WeakPassword -> HttpStatusCode.UnprocessableEntity
    AuthError.EmailTaken -> HttpStatusCode.Conflict
    AuthError.WrongPassword, AuthError.InvalidSession, AuthError.UserNotFound -> HttpStatusCode.Unauthorized
    AuthError.TotpInvalid -> HttpStatusCode.Unauthorized
    AuthError.UserDisabled -> HttpStatusCode.Forbidden
    AuthError.Forbidden -> HttpStatusCode.Forbidden
    AuthError.CodeTooFrequent, AuthError.TooManyLoginAttempts -> HttpStatusCode.TooManyRequests
}
