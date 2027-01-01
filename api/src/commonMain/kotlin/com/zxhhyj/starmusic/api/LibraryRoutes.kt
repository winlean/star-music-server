package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.AuthError
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.library.DeliveryUrlFactory
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.Quota
import com.zxhhyj.starmusic.library.Subscription
import com.zxhhyj.starmusic.library.Track
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.library.UsageRow
import com.zxhhyj.music.protocol.music.PlanDto
import com.zxhhyj.music.protocol.music.PlanListResponse
import com.zxhhyj.music.protocol.music.PlaybackResponse
import com.zxhhyj.music.protocol.music.QuotaDto
import com.zxhhyj.music.protocol.music.SubscriptionDto
import com.zxhhyj.music.protocol.music.SubscriptionResponse
import com.zxhhyj.music.protocol.music.TrackDto
import com.zxhhyj.music.protocol.music.TrackListResponse
import io.ktor.server.request.path
import com.zxhhyj.music.protocol.StarMusicApiPaths
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

// SDK 的 subscription 字段可为空但不能缺失。仅此响应保留显式 null，其他接口继续使用全局配置。
private val subscriptionJson = Json { encodeDefaults = true }

/**
 * 曲库 / 配额 / 订阅路由。
 *
 * 与 [authModule] 一样只依赖 ktor-server-core，可以直接用 test-host 跑集成测试。
 * 鉴权是「Bearer 访问令牌 → userId」，令牌无状态（签名 + 过期），路由不查库。
 */
fun Application.libraryModule(
    service: LibraryService,
    auth: AuthService,
    nowMillis: () -> Long,
    today: () -> String,
    /** 封面地址签发；为 null 时不返回封面字段。 */
    coverUrls: (suspend (userId: String, trackId: String) -> String?)? = null,
    /** 直接基于已查出的 [Track] 签发封面地址，避免分页响应逐条回表 N+1 查询。 */
    trackCoverUrl: (suspend (Track) -> String?)? = null,
) {
    installApiPlugins()

    routing {
        route("/api/v1") {
            get("/tracks") {
                val userId = call.requireUser(auth)
                val (rows, next) = service.pageTracks(
                    userId = userId,
                    cursor = call.request.queryParameters["cursor"],
                    limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                )
                call.respond(
                    TrackListResponse(
                        rows.map { track ->
                            val cover = if (trackCoverUrl != null) trackCoverUrl(track) else coverUrls?.invoke(userId, track.id)
                            track.toDto(cover)
                        },
                        next,
                    ),
                )
            }

            get("/tracks/{id}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val track = service.track(userId, id)
                val cover = if (trackCoverUrl != null) trackCoverUrl(track) else coverUrls?.invoke(userId, track.id)
                call.respond(track.toDto(cover))
            }

            delete("/tracks/{id}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                service.deleteTrack(userId, id, nowMillis())
                call.respond(HttpStatusCode.NoContent)
            }

            get("/me/quota") {
                val userId = call.requireUser(auth)
                call.respond(service.quota(userId).toDto())
            }

            get("/me/usage") {
                val userId = call.requireUser(auth)
                val rows = service.usage(
                    userId = userId,
                    from = call.request.queryParameters["from"],
                    to = call.request.queryParameters["to"],
                    today = today(),
                )
                call.respond(com.zxhhyj.music.protocol.music.UsageResponse(rows.map { it.toDto() }))
            }

            get("/plans") {
                call.respond(PlanListResponse(service.plans().map { it.toDto() }))
            }

            get("/subscription") {
                val userId = call.requireUser(auth)
                val response = SubscriptionResponse(service.subscription(userId)?.toDto())
                call.respond(subscriptionJson.encodeToJsonElement(response))
            }
        }
    }
}

internal suspend fun io.ktor.server.application.ApplicationCall.requireUser(auth: AuthService): String {
    val header = request.headers[HttpHeaders.Authorization] ?: throw AuthError.InvalidSession
    val token = header.removePrefix("Bearer ").trim()
    if (token.isEmpty() || token == header) throw AuthError.InvalidSession
    return auth.authenticate(token).also { guard?.account(it, request.path() == StarMusicApiPaths.SEARCH) }
}

internal suspend fun io.ktor.server.application.ApplicationCall.requireUser(authenticate: suspend (String) -> String): String {
    val header = request.headers[HttpHeaders.Authorization] ?: throw AuthError.InvalidSession
    val token = header.removePrefix("Bearer ").trim()
    if (token.isEmpty() || token == header) throw AuthError.InvalidSession
    return authenticate(token)
}

internal fun Track.toDto(coverUrl: String? = null) = TrackDto(
    id = id,
    title = title,
    artist = artist,
    album = album,
    durationMs = durationMs,
    sizeBytes = sizeBytes,
    mime = mime,
    createdAt = createdAt,
    coverUrl = coverUrl,
)

private fun Quota.toDto() = QuotaDto(quotaBytes, usedBytes, pendingBytes, remainingBytes)

private fun UsageRow.toDto() = com.zxhhyj.music.protocol.music.UsageDto(day, bytesOut, bytesIn)

private fun com.zxhhyj.starmusic.library.Plan.toDto() = PlanDto(
    code = code,
    name = name,
    priceCents = priceCents,
    quotaBytes = quotaBytes,
    trafficBytes = trafficBytes,
    maxDevices = maxDevices,
    allowStream = allowStream,
    maxBitrate = maxBitrate,
    allowDownload = allowDownload,
    durationDays = durationDays,
    huaweiProductId = huaweiProductId,
    huaweiProductType = huaweiProductType,
)

internal fun Subscription.toDto() = SubscriptionDto(
    plan = plan,
    startedAt = startedAt,
    expiresAt = expiresAt,
    source = source,
    quotaBytes = quotaBytes,
    trafficBytes = trafficBytes,
    maxDevices = maxDevices,
    maxBitrate = maxBitrate,
)

/**
 * 上传与播放路由。
 *
 * 权限判定在 `TransferService`（进而 `Entitlements`）里做，路由只负责把领域错误翻成状态码。
 */
fun Application.transferModule(
    service: TransferService,
    auth: AuthService,
    monthStartDay: () -> String,
    directDelivery: DeliveryUrlFactory? = null,
) {
    installApiPlugins()

    routing {
        route("/api/v1") {
            get("/tracks/{id}/play") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val kbps = call.request.queryParameters["bitrate"]?.toIntOrNull() ?: 320
                val delivery = if (directDelivery != null && call.request.queryParameters["delivery"] == "direct") {
                    service.playUrlWithExpiry(userId, id, kbps, monthStartDay(), directDelivery)
                } else {
                    service.playUrlWithExpiry(userId, id, kbps, monthStartDay())
                }
                call.respond(PlaybackResponse(delivery.url, expiresAtEpochMs = delivery.expiresAtMillis))
            }

            get("/tracks/{id}/download") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                call.guard?.allow(TransferKind.DOWNLOAD)
                val url = if (directDelivery != null && call.request.queryParameters["delivery"] == "direct") {
                    service.downloadUrl(userId, id, monthStartDay(), directDelivery)
                } else {
                    service.downloadUrl(userId, id, monthStartDay())
                }
                call.respond(PlaybackResponse(url))
            }
        }
    }
}
