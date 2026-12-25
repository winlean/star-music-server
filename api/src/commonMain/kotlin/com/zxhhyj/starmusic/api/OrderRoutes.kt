package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.music.CreateOrderRequest
import com.zxhhyj.music.protocol.music.CreateOrderResponse
import com.zxhhyj.music.protocol.music.ExternalPayParamsDto
import com.zxhhyj.music.protocol.music.HuaweiIapOrderParamsDto
import com.zxhhyj.music.protocol.music.HuaweiIapProductTypes
import com.zxhhyj.music.protocol.music.OrderDto
import com.zxhhyj.music.protocol.music.OrderListResponse
import com.zxhhyj.music.protocol.music.RestoreHuaweiIapRequest
import com.zxhhyj.music.protocol.music.RestoreHuaweiIapResponse
import com.zxhhyj.music.protocol.music.VerifyHuaweiIapRequest
import com.zxhhyj.music.protocol.music.VerifyHuaweiIapResponse
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.billing.HuaweiIapJwsConfig
import com.zxhhyj.starmusic.billing.HuaweiIapJwsVerifier
import com.zxhhyj.starmusic.billing.JwsVerificationException
import com.zxhhyj.starmusic.library.Order
import com.zxhhyj.starmusic.library.OrderError
import com.zxhhyj.starmusic.library.OrderService
import com.zxhhyj.starmusic.library.VerifiedHuaweiNotification
import com.zxhhyj.starmusic.library.VerifiedHuaweiPurchase
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 会员订单、华为 IAP 验单与支付回调路由。
 *
 * 与 [libraryModule] 一样只依赖 ktor-server-core，通过 `installApiPlugins()` 统一处理 JSON 与领域错误映射。
 */
fun Application.orderModule(
    service: OrderService,
    auth: AuthService,
    huaweiIapConfig: HuaweiIapJwsConfig,
    nowMillis: () -> Long,
    newId: () -> String,
) {
    installApiPlugins()

    routing {
        route("/api/v1") {
            post("/orders") {
                val userId = call.requireUser(auth)
                val body = call.receive<CreateOrderRequest>()
                val result = service.createOrder(
                    userId = userId,
                    planCode = body.plan.trim().lowercase(),
                    channel = body.channel.trim().lowercase(),
                    now = nowMillis(),
                    newId = newId,
                )
                call.respond(
                    HttpStatusCode.Created,
                    CreateOrderResponse(
                        order = result.order.toDto(),
                        huaweiIap = result.huaweiIap?.let {
                            HuaweiIapOrderParamsDto(
                                productId = it.productId,
                                productType = it.productType,
                                developerPayload = it.developerPayload,
                            )
                        },
                        externalPay = result.externalPay?.let {
                            ExternalPayParamsDto(
                                prepayId = it.prepayId,
                                orderString = it.orderString,
                                codeUrl = it.codeUrl,
                                h5Url = it.h5Url,
                                rawPayload = it.rawPayload,
                            )
                        },
                    ),
                )
            }

            get("/orders") {
                val userId = call.requireUser(auth)
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()
                call.respond(OrderListResponse(service.listOrders(userId, limit).map { it.toDto() }))
            }

            get("/orders/{id}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                call.respond(service.getOrder(userId, id).toDto())
            }

            post("/orders/{id}/verify/huawei-iap") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val body = call.receive<VerifyHuaweiIapRequest>()
                val now = nowMillis()
                val verified = parseAndVerifyHuaweiPurchaseData(body.purchaseData, huaweiIapConfig, now)
                val result = service.fulfillHuaweiIap(userId, id, verified, now)
                call.respond(
                    VerifyHuaweiIapResponse(
                        order = result.order.toDto(),
                        subscription = result.subscription?.toDto(),
                        purchaseToken = result.purchaseToken,
                        purchaseOrderId = result.purchaseOrderId,
                        productType = result.productType,
                        acknowledged = result.acknowledged,
                    ),
                )
            }

            post("/subscription/restore/huawei-iap") {
                val userId = call.requireUser(auth)
                val body = call.receive<RestoreHuaweiIapRequest>()
                val now = nowMillis()
                val verifiedList = body.purchases.mapNotNull { raw ->
                    runCatching { parseAndVerifyHuaweiPurchaseData(raw, huaweiIapConfig, now) }.getOrNull()
                }
                val result = service.restoreHuaweiIap(userId, verifiedList, now, newId)
                call.respond(
                    RestoreHuaweiIapResponse(
                        restoredOrders = result.restoredOrders.map { it.toDto() },
                        subscription = result.subscription?.toDto(),
                    ),
                )
            }

            post("/webhooks/huawei-iap") {
                val body = call.receive<HuaweiIapWebhookEnvelope>()
                val now = nowMillis()
                val verified = parseAndVerifyHuaweiNotification(body.jwsNotification, huaweiIapConfig, now)
                service.handleHuaweiIapNotification(verified, now, newId)
                call.respond(HttpStatusCode.OK, HuaweiIapWebhookAck())
            }
        }
    }
}

@Serializable
private data class HuaweiIapWebhookEnvelope(val jwsNotification: String)

@Serializable
private data class HuaweiIapWebhookAck(
    val responseCode: String = "0",
    val responseMessage: String = "success",
)

private val huaweiJson = Json { ignoreUnknownKeys = true }

internal fun parseAndVerifyHuaweiPurchaseData(
    purchaseDataJson: String,
    config: HuaweiIapJwsConfig,
    nowMillis: Long,
): VerifiedHuaweiPurchase {
    val root = runCatching { huaweiJson.parseToJsonElement(purchaseDataJson).jsonObject }
        .getOrElse { throw OrderError.InvalidPurchaseData("invalid purchaseData json") }
    val jwsOrder = root.str("jwsPurchaseOrder")
        ?: throw OrderError.InvalidPurchaseData("missing jwsPurchaseOrder")

    val verifiedOrder = try {
        HuaweiIapJwsVerifier.verify(jwsOrder, config, nowMillis)
    } catch (e: JwsVerificationException) {
        throw OrderError.VerificationFailed(e.message ?: "jws verification failed")
    }

    val payload = runCatching { huaweiJson.parseToJsonElement(verifiedOrder.payloadJson).jsonObject }
        .getOrElse { throw OrderError.VerificationFailed("malformed PurchaseOrderPayload") }

    val purchaseOrderId = payload.str("purchaseOrderId")
        ?: throw OrderError.VerificationFailed("missing purchaseOrderId")
    val purchaseToken = payload.str("purchaseToken")
        ?: throw OrderError.VerificationFailed("missing purchaseToken")
    val productId = payload.str("productId")
        ?: throw OrderError.VerificationFailed("missing productId")
    val productType = mapHuaweiProductType(payload["productType"] ?: payload["type"])
    val purchaseState = payload.int("purchaseState") ?: 0
    val packageName = payload.str("packageName")
    val applicationId = payload.str("applicationId")
    val developerPayload = payload.str("developerPayload")
    var expiresDate = payload.long("expiresDate")

    // 自动续期订阅时可从 jwsSubscriptionStatus 提取真实到期时间（同样先验签再读取）
    val jwsSubStatus = root.str("jwsSubscriptionStatus")
    if (expiresDate == null && !jwsSubStatus.isNullOrBlank()) {
        val verifiedSub = runCatching { HuaweiIapJwsVerifier.verify(jwsSubStatus, config, nowMillis) }.getOrNull()
        if (verifiedSub != null) {
            expiresDate = extractSubscriptionExpiresDate(verifiedSub.payloadJson)
        }
    }

    return VerifiedHuaweiPurchase(
        purchaseOrderId = purchaseOrderId,
        purchaseToken = purchaseToken,
        productId = productId,
        productType = productType,
        purchaseState = purchaseState,
        packageName = packageName,
        applicationId = applicationId,
        developerPayload = developerPayload,
        expiresDateMillis = expiresDate,
        rawPayloadJson = verifiedOrder.payloadJson,
    )
}

internal fun parseAndVerifyHuaweiNotification(
    jwsNotification: String,
    config: HuaweiIapJwsConfig,
    nowMillis: Long,
): VerifiedHuaweiNotification {
    val verified = try {
        HuaweiIapJwsVerifier.verify(jwsNotification, config, nowMillis)
    } catch (e: JwsVerificationException) {
        throw OrderError.VerificationFailed(e.message ?: "notification jws verification failed")
    }
    val payload = runCatching { huaweiJson.parseToJsonElement(verified.payloadJson).jsonObject }
        .getOrElse { throw OrderError.VerificationFailed("malformed NotificationPayload") }
    val notificationType = payload.str("notificationType")
        ?: throw OrderError.VerificationFailed("missing notificationType")
    val meta = payload["notificationMetaData"] as? JsonObject ?: payload
    return VerifiedHuaweiNotification(
        notificationType = notificationType,
        notificationSubtype = payload.str("notificationSubtype"),
        purchaseOrderId = meta.str("purchaseOrderId"),
        purchaseToken = meta.str("purchaseToken"),
        productId = meta.str("currentProductId") ?: meta.str("productId"),
        productType = (meta["type"] ?: meta["productType"])?.let { mapHuaweiProductType(it) },
        packageName = meta.str("packageName"),
        applicationId = meta.str("applicationId"),
        expiresDateMillis = meta.long("expiresDate"),
        rawPayloadJson = verified.payloadJson,
    )
}

private fun extractSubscriptionExpiresDate(subPayloadJson: String): Long? = runCatching {
    val obj = huaweiJson.parseToJsonElement(subPayloadJson).jsonObject
    val list = obj["subGroupStatusList"] as? JsonArray ?: return@runCatching null
    val first = list.firstOrNull() as? JsonObject ?: return@runCatching null
    val lastSub = first["lastSubscriptionStatus"] as? JsonObject ?: return@runCatching null
    val renewal = lastSub["renewalInfo"] as? JsonObject
    renewal?.long("expiresDate") ?: lastSub.long("expiresDate")
}.getOrNull()

private fun mapHuaweiProductType(el: JsonElement?): String {
    val prim = el as? JsonPrimitive ?: return HuaweiIapProductTypes.NON_RENEWABLE
    return when (prim.intOrNull) {
        0 -> HuaweiIapProductTypes.CONSUMABLE
        1 -> HuaweiIapProductTypes.NON_RENEWABLE
        2 -> HuaweiIapProductTypes.AUTO_RENEWABLE
        3 -> HuaweiIapProductTypes.NON_RENEWABLE
        else -> when (prim.content.lowercase()) {
            HuaweiIapProductTypes.CONSUMABLE -> HuaweiIapProductTypes.CONSUMABLE
            HuaweiIapProductTypes.AUTO_RENEWABLE -> HuaweiIapProductTypes.AUTO_RENEWABLE
            else -> HuaweiIapProductTypes.NON_RENEWABLE
        }
    }
}

private fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

private fun Order.toDto() = OrderDto(
    id = id,
    plan = plan,
    amountCents = amountCents,
    currency = currency,
    channel = channel,
    channelTxn = channelTxn,
    status = status,
    durationDays = durationDays,
    createdAt = createdAt,
    paidAt = paidAt,
)
