package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.AuthError
import com.zxhhyj.starmusic.library.AdminError
import com.zxhhyj.starmusic.library.LibraryError
import com.zxhhyj.starmusic.library.OrderError
import com.zxhhyj.starmusic.library.TransferError
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.application.pluginOrNull
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.header
import io.ktor.server.response.respond
import kotlinx.serialization.json.Json

/**
 * 所有模块共用的 Ktor 插件：内容协商 + 错误契约。
 *
 * 为什么集中在一处：`authModule` 与 `libraryModule` 会被装进同一个 `Application`，
 * 各自 `install(StatusPages)` 会在第二次抛 `DuplicatePluginException`；而错误处理是**整份 API 的契约**，
 * 拆成两半反而更容易漏（例如 library 的错误落到 500）。这里幂等安装一次，两边都复用它。
 */
internal fun Application.installApiPlugins() {
    if (pluginOrNull(ContentNegotiation) == null) {
        install(ContentNegotiation) {
            json(
                Json {
                    ignoreUnknownKeys = true
                    encodeDefaults = true
                    explicitNulls = false
                },
            )
        }
    }
    if (pluginOrNull(StatusPages) == null) {
        install(StatusPages) {
            exception<Limited> { call, cause ->
                call.guard?.recordLimit()
                call.response.header("Retry-After", cause.seconds.toString())
                call.response.header("Cache-Control", "no-store")
                val status = if (cause.busy) HttpStatusCode.ServiceUnavailable else HttpStatusCode.TooManyRequests
                call.respond(status, ErrorResponse(if (cause.busy) "service_busy" else "rate_limited"))
            }
            exception<AuthError> { call, cause ->
                if (cause is AuthError.InvalidSession) {
                    call.respond(HttpStatusCode.Unauthorized, ErrorResponse("invalid or expired token"))
                } else {
                    if (statusOf(cause) == HttpStatusCode.TooManyRequests) {
                        call.guard?.recordLimit()
                        call.response.header("Retry-After", if (cause is AuthError.TooManyLoginAttempts) "900" else "60")
                    }
                    call.respond(statusOf(cause), ErrorResponse(cause.message ?: "error"))
                }
            }
            exception<LibraryError> { call, cause ->
                val status = when (cause) {
                    LibraryError.TrackNotFound -> HttpStatusCode.NotFound
                    LibraryError.PlaylistNotFound -> HttpStatusCode.NotFound
                    LibraryError.InvalidCursor, LibraryError.InvalidRange,
                    is LibraryError.InvalidArgument -> HttpStatusCode.BadRequest
                }
                call.respond(status, ErrorResponse(cause.message ?: "error"))
            }
            exception<TransferError> { call, cause ->
                val status = when (cause) {
                    TransferError.QuotaExceeded -> HttpStatusCode.PaymentRequired
                    // 507：桶满了，是服务端容量问题，不该让用户以为是自己额度不够
                    TransferError.CapacityExhausted -> HttpStatusCode.InsufficientStorage
                    TransferError.UploadNotFound, TransferError.ObjectMissing -> HttpStatusCode.NotFound
                    TransferError.UnsupportedAudio -> HttpStatusCode.UnsupportedMediaType
                    TransferError.SizeMismatch, is TransferError.StreamDenied, is TransferError.DownloadDenied ->
                        HttpStatusCode.Forbidden
                }
                call.respond(status, ErrorResponse(cause.message ?: "error"))
            }
            exception<AdminError> { call, cause ->
                val status = when (cause) {
                    AdminError.UserNotFound, AdminError.SessionNotFound,
                    AdminError.TrackNotFound, AdminError.AnnouncementNotFound,
                    AdminError.TemplateNotFound -> HttpStatusCode.NotFound
                    AdminError.UnknownPlan, AdminError.InvalidArgument -> HttpStatusCode.BadRequest
                    AdminError.PlanInUse, AdminError.PlanExists -> HttpStatusCode.Conflict
                    AdminError.Forbidden -> HttpStatusCode.Forbidden
                }
                call.respond(status, ErrorResponse(cause.message ?: "error"))
            }
            exception<OrderError> { call, cause ->
                val status = when (cause) {
                    OrderError.OrderNotFound -> HttpStatusCode.NotFound
                    OrderError.TransactionConflict -> HttpStatusCode.Conflict
                    OrderError.ChannelNotConfigured, OrderError.ChannelProductNotConfigured ->
                        HttpStatusCode.ServiceUnavailable
                    OrderError.UnknownPlan, OrderError.PlanNotPurchasable,
                    OrderError.UnsupportedChannel, is OrderError.InvalidPurchaseData,
                    is OrderError.VerificationFailed, OrderError.OrderAlreadyClosed -> HttpStatusCode.BadRequest
                }
                call.respond(status, ErrorResponse(cause.message ?: "error"))
            }
            exception<IllegalArgumentException> { call, cause ->
                call.respond(HttpStatusCode.BadRequest, ErrorResponse(cause.message ?: "bad request"))
            }
        }
    }
}
