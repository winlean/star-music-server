package com.zxhhyj.starmusic.library

import com.zxhhyj.starmusic.billing.ExternalCheckoutParams
import com.zxhhyj.starmusic.billing.ExternalPaymentGateway
import com.zxhhyj.starmusic.billing.PaymentChannels

/**
 * 会员订单领域模型与仓储/服务。
 */
data class Order(
    val id: String,
    val userId: String,
    val plan: String,
    val amountCents: Int,
    val currency: String = "CNY",
    val channel: String,
    val channelTxn: String? = null,
    val status: String = STATUS_CREATED,
    val durationDays: Int = 30,
    val productId: String? = null,
    val productType: String? = null,
    val purchaseToken: String? = null,
    val rawPayload: String? = null,
    val createdAt: Long,
    val paidAt: Long? = null,
    val updatedAt: Long = createdAt,
) {
    companion object {
        const val STATUS_CREATED = "created"
        const val STATUS_PAID = "paid"
        const val STATUS_REFUNDED = "refunded"
        const val STATUS_CLOSED = "closed"
    }
}

sealed class OrderError(message: String) : Exception(message) {
    data object UnknownPlan : OrderError("unknown plan")
    data object PlanNotPurchasable : OrderError("plan is not purchasable")
    data object UnsupportedChannel : OrderError("unsupported payment channel")
    data object ChannelNotConfigured : OrderError("payment channel is not configured")
    data object ChannelProductNotConfigured : OrderError("plan has no product configured for this channel")
    data object OrderNotFound : OrderError("order not found")
    data class InvalidPurchaseData(val detail: String) : OrderError(detail)
    data class VerificationFailed(val detail: String) : OrderError(detail)
    data object TransactionConflict : OrderError("transaction already belongs to another account")
    data object OrderAlreadyClosed : OrderError("order already closed or refunded")
}

data class HuaweiIapCheckoutParams(
    val productId: String,
    val productType: String,
    val developerPayload: String,
)

data class CreateOrderResult(
    val order: Order,
    val huaweiIap: HuaweiIapCheckoutParams? = null,
    val externalPay: ExternalCheckoutParams? = null,
)

data class VerifiedHuaweiPurchase(
    val purchaseOrderId: String,
    val purchaseToken: String,
    val productId: String,
    val productType: String,
    val purchaseState: Int,
    val packageName: String? = null,
    val applicationId: String? = null,
    val developerPayload: String? = null,
    val expiresDateMillis: Long? = null,
    val rawPayloadJson: String,
)

data class VerifiedHuaweiNotification(
    val notificationType: String,
    val notificationSubtype: String? = null,
    val purchaseOrderId: String? = null,
    val purchaseToken: String? = null,
    val productId: String? = null,
    val productType: String? = null,
    val packageName: String? = null,
    val applicationId: String? = null,
    val expiresDateMillis: Long? = null,
    val rawPayloadJson: String,
)

data class FulfillHuaweiIapResult(
    val order: Order,
    val subscription: Subscription?,
    val purchaseToken: String,
    val purchaseOrderId: String,
    val productType: String,
    val acknowledged: Boolean,
)

data class RestoreHuaweiIapResult(
    val restoredOrders: List<Order>,
    val subscription: Subscription?,
)

sealed interface PayOrderOutcome {
    data class Paid(val order: Order, val subscription: Subscription) : PayOrderOutcome
    data object Conflict : PayOrderOutcome
}

interface OrderRepository {
    suspend fun create(order: Order)
    suspend fun findById(userId: String, orderId: String): Order?
    suspend fun findByChannelTxn(channel: String, channelTxn: String): Order?
    suspend fun findByPurchaseToken(channel: String, purchaseToken: String): Order?
    suspend fun listByUser(userId: String, limit: Int = 50): List<Order>

    /**
     * 在同一事务中幂等完成「订单置为已支付 + 开通/续期订阅快照 + 更新用户配额 + 追加订阅事件」。
     * 若 `(channel, channelTxn)` 已被其他用户占用，返回 [PayOrderOutcome.Conflict]。
     */
    suspend fun markPaidAndGrantSubscription(
        order: Order,
        plan: Plan,
        channelTxn: String,
        purchaseToken: String?,
        rawPayload: String?,
        paidAt: Long,
        explicitExpiresAt: Long? = null,
    ): PayOrderOutcome

    /** 退款/撤销通知到达时将订单标记为 refunded 并收回对应订阅（仅当当前订阅源自该订单/渠道时）。 */
    suspend fun markRefundedAndRevoke(
        order: Order,
        now: Long,
        detail: String,
    )
}

class OrderService(
    private val plans: PlanRepository,
    private val orders: OrderRepository,
    private val externalGateways: Map<String, ExternalPaymentGateway> = emptyMap(),
    private val expectedHuaweiPackageName: String? = null,
    private val expectedHuaweiAppId: String? = null,
) {

    suspend fun createOrder(
        userId: String,
        planCode: String,
        channel: String,
        now: Long,
        newId: () -> String,
    ): CreateOrderResult {
        if (channel !in PaymentChannels.CHECKOUT_CHANNELS) {
            throw OrderError.UnsupportedChannel
        }
        val plan = plans.plans().firstOrNull { it.code == planCode } ?: throw OrderError.UnknownPlan
        if (!plan.active || plan.priceCents <= 0 || plan.durationDays <= 0) {
            throw OrderError.PlanNotPurchasable
        }

        return when (channel) {
            PaymentChannels.HUAWEI_IAP -> {
                val productId = plan.huaweiProductId?.trim()?.takeIf { it.isNotEmpty() }
                    ?: throw OrderError.ChannelProductNotConfigured
                val orderId = newId()
                val order = Order(
                    id = orderId,
                    userId = userId,
                    plan = plan.code,
                    amountCents = plan.priceCents,
                    currency = "CNY",
                    channel = PaymentChannels.HUAWEI_IAP,
                    status = Order.STATUS_CREATED,
                    durationDays = plan.durationDays,
                    productId = productId,
                    productType = plan.huaweiProductType,
                    createdAt = now,
                    updatedAt = now,
                )
                orders.create(order)
                CreateOrderResult(
                    order = order,
                    huaweiIap = HuaweiIapCheckoutParams(
                        productId = productId,
                        productType = plan.huaweiProductType,
                        developerPayload = orderId,
                    ),
                )
            }

            PaymentChannels.WECHAT, PaymentChannels.ALIPAY -> {
                val gateway = externalGateways[channel]?.takeIf { it.isConfigured }
                    ?: throw OrderError.ChannelNotConfigured
                val orderId = newId()
                val order = Order(
                    id = orderId,
                    userId = userId,
                    plan = plan.code,
                    amountCents = plan.priceCents,
                    currency = "CNY",
                    channel = channel,
                    status = Order.STATUS_CREATED,
                    durationDays = plan.durationDays,
                    createdAt = now,
                    updatedAt = now,
                )
                val checkout = gateway.createCheckout(
                    orderId = orderId,
                    planCode = plan.code,
                    planName = plan.name,
                    amountCents = plan.priceCents,
                    currency = "CNY",
                )
                orders.create(order)
                CreateOrderResult(order = order, externalPay = checkout)
            }

            else -> throw OrderError.UnsupportedChannel
        }
    }

    suspend fun listOrders(userId: String, limit: Int? = null): List<Order> =
        orders.listByUser(userId, (limit ?: 50).coerceIn(1, 200))

    suspend fun getOrder(userId: String, orderId: String): Order =
        orders.findById(userId, orderId) ?: throw OrderError.OrderNotFound

    suspend fun fulfillHuaweiIap(
        userId: String,
        orderId: String,
        purchase: VerifiedHuaweiPurchase,
        now: Long,
    ): FulfillHuaweiIapResult {
        validateHuaweiMetadata(purchase.packageName, purchase.applicationId)
        if (purchase.purchaseState != HUAWEI_PURCHASE_STATE_PURCHASED) {
            throw OrderError.VerificationFailed("purchaseState is ${purchase.purchaseState}, expected purchased(0)")
        }
        val order = orders.findById(userId, orderId) ?: throw OrderError.OrderNotFound
        if (order.channel != PaymentChannels.HUAWEI_IAP) throw OrderError.UnsupportedChannel
        if (order.status == Order.STATUS_REFUNDED || order.status == Order.STATUS_CLOSED) {
            throw OrderError.OrderAlreadyClosed
        }
        val expectedProductId = order.productId?.takeIf { it.isNotBlank() }
        if (expectedProductId != null && expectedProductId != purchase.productId) {
            throw OrderError.VerificationFailed("productId mismatch: expected $expectedProductId, got ${purchase.productId}")
        }
        val payloadOrderId = purchase.developerPayload?.trim()?.takeIf { it.isNotEmpty() }
        if (payloadOrderId != null && payloadOrderId != order.id) {
            throw OrderError.VerificationFailed("developerPayload does not match order")
        }

        val existingByTxn = orders.findByChannelTxn(PaymentChannels.HUAWEI_IAP, purchase.purchaseOrderId)
        if (existingByTxn != null) {
            if (existingByTxn.userId != userId) throw OrderError.TransactionConflict
            if (existingByTxn.status == Order.STATUS_PAID) {
                return FulfillHuaweiIapResult(
                    order = existingByTxn,
                    subscription = plans.subscription(userId),
                    purchaseToken = purchase.purchaseToken,
                    purchaseOrderId = purchase.purchaseOrderId,
                    productType = purchase.productType,
                    acknowledged = true,
                )
            }
        }

        val plan = plans.plans().firstOrNull { it.code == order.plan } ?: throw OrderError.UnknownPlan
        val outcome = orders.markPaidAndGrantSubscription(
            order = order,
            plan = plan,
            channelTxn = purchase.purchaseOrderId,
            purchaseToken = purchase.purchaseToken,
            rawPayload = purchase.rawPayloadJson,
            paidAt = now,
            explicitExpiresAt = purchase.expiresDateMillis?.takeIf { it > now },
        )
        return when (outcome) {
            is PayOrderOutcome.Paid -> FulfillHuaweiIapResult(
                order = outcome.order,
                subscription = outcome.subscription,
                purchaseToken = purchase.purchaseToken,
                purchaseOrderId = purchase.purchaseOrderId,
                productType = purchase.productType,
                acknowledged = true,
            )
            PayOrderOutcome.Conflict -> throw OrderError.TransactionConflict
        }
    }

    /**
     * 恢复购买 / 补发掉单：对客户端上报的华为未确认或有效订阅凭证逐个验单并幂等补发。
     */
    suspend fun restoreHuaweiIap(
        userId: String,
        purchases: List<VerifiedHuaweiPurchase>,
        now: Long,
        newId: () -> String,
    ): RestoreHuaweiIapResult {
        val restored = mutableListOf<Order>()
        val allPlans = plans.plans()
        for (purchase in purchases) {
            validateHuaweiMetadata(purchase.packageName, purchase.applicationId)
            if (purchase.purchaseState != HUAWEI_PURCHASE_STATE_PURCHASED) continue

            val existing = orders.findByChannelTxn(PaymentChannels.HUAWEI_IAP, purchase.purchaseOrderId)
            if (existing != null) {
                if (existing.userId != userId) continue
                if (existing.status == Order.STATUS_PAID) {
                    restored += existing
                    continue
                }
            }

            val payloadOrder = purchase.developerPayload?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { orders.findById(userId, it) }
            val plan = payloadOrder?.let { o -> allPlans.firstOrNull { it.code == o.plan } }
                ?: allPlans.firstOrNull { it.huaweiProductId == purchase.productId }
                ?: continue

            val targetOrder = payloadOrder ?: Order(
                id = newId(),
                userId = userId,
                plan = plan.code,
                amountCents = plan.priceCents,
                currency = "CNY",
                channel = PaymentChannels.HUAWEI_IAP,
                status = Order.STATUS_CREATED,
                durationDays = plan.durationDays,
                productId = purchase.productId,
                productType = purchase.productType,
                purchaseToken = purchase.purchaseToken,
                createdAt = now,
                updatedAt = now,
            ).also { orders.create(it) }

            val outcome = orders.markPaidAndGrantSubscription(
                order = targetOrder,
                plan = plan,
                channelTxn = purchase.purchaseOrderId,
                purchaseToken = purchase.purchaseToken,
                rawPayload = purchase.rawPayloadJson,
                paidAt = now,
                explicitExpiresAt = purchase.expiresDateMillis?.takeIf { it > now },
            )
            if (outcome is PayOrderOutcome.Paid) {
                restored += outcome.order
            }
        }
        return RestoreHuaweiIapResult(
            restoredOrders = restored,
            subscription = plans.subscription(userId),
        )
    }

    /**
     * 处理华为 IAP 服务端通知（v3 Webhook）：
     * - 自动续期（`DID_RENEW` / `DID_NEW_TRANSACTION` / `DID_RECOVER`）：按 `purchaseToken` 找归属用户并叠加/续期；
     * - 退款或撤销（`REFUND` / `REVOKE` / `CANCEL`）：仅退款/撤销时回退对应订单与权益。
     */
    suspend fun handleHuaweiIapNotification(
        notification: VerifiedHuaweiNotification,
        now: Long,
        newId: () -> String,
    ) {
        validateHuaweiMetadata(notification.packageName, notification.applicationId)
        val token = notification.purchaseToken?.takeIf { it.isNotBlank() }
        val orderTxn = notification.purchaseOrderId?.takeIf { it.isNotBlank() }
        val anchor = (orderTxn?.let { orders.findByChannelTxn(PaymentChannels.HUAWEI_IAP, it) })
            ?: (token?.let { orders.findByPurchaseToken(PaymentChannels.HUAWEI_IAP, it) })
            ?: return

        when (notification.notificationType.uppercase()) {
            "DID_RENEW", "DID_NEW_TRANSACTION", "DID_RECOVER" -> {
                val txn = orderTxn ?: return
                if (orders.findByChannelTxn(PaymentChannels.HUAWEI_IAP, txn)?.status == Order.STATUS_PAID) return
                val plan = plans.plans().firstOrNull {
                    it.huaweiProductId == notification.productId || it.code == anchor.plan
                } ?: return
                val renewalOrder = Order(
                    id = newId(),
                    userId = anchor.userId,
                    plan = plan.code,
                    amountCents = plan.priceCents,
                    currency = anchor.currency,
                    channel = PaymentChannels.HUAWEI_IAP,
                    status = Order.STATUS_CREATED,
                    durationDays = plan.durationDays,
                    productId = notification.productId ?: anchor.productId,
                    productType = notification.productType ?: anchor.productType,
                    purchaseToken = token ?: anchor.purchaseToken,
                    createdAt = now,
                    updatedAt = now,
                )
                orders.create(renewalOrder)
                orders.markPaidAndGrantSubscription(
                    order = renewalOrder,
                    plan = plan,
                    channelTxn = txn,
                    purchaseToken = token ?: anchor.purchaseToken,
                    rawPayload = notification.rawPayloadJson,
                    paidAt = now,
                    explicitExpiresAt = notification.expiresDateMillis?.takeIf { it > now },
                )
            }
            "REFUND", "REVOKE" -> {
                orders.markRefundedAndRevoke(
                    order = anchor,
                    now = now,
                    detail = "huawei_iap:${notification.notificationType}",
                )
            }
        }
    }

    private fun validateHuaweiMetadata(packageName: String?, applicationId: String?) {
        val expectedPkg = expectedHuaweiPackageName?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedPkg != null && !packageName.isNullOrBlank() && packageName != expectedPkg) {
            throw OrderError.VerificationFailed("packageName mismatch: $packageName")
        }
        val expectedApp = expectedHuaweiAppId?.trim()?.takeIf { it.isNotEmpty() }
        if (expectedApp != null && !applicationId.isNullOrBlank() && applicationId != expectedApp) {
            throw OrderError.VerificationFailed("applicationId mismatch: $applicationId")
        }
    }

    companion object {
        const val HUAWEI_PURCHASE_STATE_PURCHASED = 0
        const val MILLIS_PER_DAY = AdminService.MILLIS_PER_DAY
    }
}

/** 内存版订单仓储，用于单元测试与无数据库集成测试。 */
class InMemoryOrderRepository(
    private val admin: InMemoryAdminRepository? = null,
    private val plansRepo: InMemoryPlanRepository? = null,
) : OrderRepository {

    private val ordersById = mutableMapOf<String, Order>()

    override suspend fun create(order: Order) {
        ordersById[order.id] = order
    }

    override suspend fun findById(userId: String, orderId: String): Order? =
        ordersById[orderId]?.takeIf { it.userId == userId }

    override suspend fun findByChannelTxn(channel: String, channelTxn: String): Order? =
        ordersById.values.firstOrNull { it.channel == channel && it.channelTxn == channelTxn }

    override suspend fun findByPurchaseToken(channel: String, purchaseToken: String): Order? =
        ordersById.values
            .filter { it.channel == channel && it.purchaseToken == purchaseToken }
            .maxByOrNull { it.createdAt }

    override suspend fun listByUser(userId: String, limit: Int): List<Order> =
        ordersById.values
            .filter { it.userId == userId }
            .sortedByDescending { it.createdAt }
            .take(limit)

    override suspend fun markPaidAndGrantSubscription(
        order: Order,
        plan: Plan,
        channelTxn: String,
        purchaseToken: String?,
        rawPayload: String?,
        paidAt: Long,
        explicitExpiresAt: Long?,
    ): PayOrderOutcome {
        val conflict = ordersById.values.firstOrNull {
            it.channel == order.channel && it.channelTxn == channelTxn && it.userId != order.userId
        }
        if (conflict != null) return PayOrderOutcome.Conflict

        val current = ordersById[order.id] ?: order
        if (current.status == Order.STATUS_PAID && current.channelTxn == channelTxn) {
            val sub = plansRepo?.subscription(order.userId)
                ?: admin?.subscriptionOf(order.userId)
                ?: error("Paid order missing subscription")
            return PayOrderOutcome.Paid(current, sub)
        }

        val paidOrder = current.copy(
            channelTxn = channelTxn,
            status = Order.STATUS_PAID,
            purchaseToken = purchaseToken ?: current.purchaseToken,
            rawPayload = rawPayload ?: current.rawPayload,
            paidAt = paidAt,
            updatedAt = paidAt,
        )
        ordersById[paidOrder.id] = paidOrder

        val existingSub = plansRepo?.subscription(order.userId) ?: admin?.subscriptionOf(order.userId)
        val sameActive = existingSub != null && existingSub.plan == plan.code && existingSub.expiresAt > paidAt
        val startedAt = if (sameActive) existingSub.startedAt else paidAt
        val base = if (sameActive) existingSub.expiresAt else paidAt
        val expiresAt = explicitExpiresAt ?: (base + order.durationDays.toLong() * OrderService.MILLIS_PER_DAY)

        val subscription = Subscription(
            userId = order.userId,
            plan = plan.code,
            startedAt = startedAt,
            expiresAt = expiresAt,
            source = order.channel,
            quotaBytes = plan.quotaBytes,
            trafficBytes = plan.trafficBytes,
            maxDevices = plan.maxDevices,
            allowStream = plan.allowStream,
            maxBitrate = plan.maxBitrate,
            allowDownload = plan.allowDownload,
            graceUntil = 0L,
        )
        plansRepo?.setSubscription(subscription)
        admin?.putSubscription(subscription)
        admin?.setQuotaBytes(order.userId, plan.quotaBytes)
        admin?.appendSubscriptionEvent(
            SubscriptionEvent(
                userId = order.userId,
                action = "order.paid",
                plan = plan.code,
                days = order.durationDays,
                startedAt = startedAt,
                expiresAt = expiresAt,
                source = order.channel,
                detail = "orderId=${paidOrder.id} txn=$channelTxn",
                createdAt = paidAt,
            ),
        )
        return PayOrderOutcome.Paid(paidOrder, subscription)
    }

    override suspend fun markRefundedAndRevoke(order: Order, now: Long, detail: String) {
        val current = ordersById[order.id] ?: return
        ordersById[current.id] = current.copy(status = Order.STATUS_REFUNDED, updatedAt = now)
        val sub = plansRepo?.subscription(order.userId) ?: admin?.subscriptionOf(order.userId)
        if (sub != null && sub.source == order.channel) {
            admin?.deleteSubscription(order.userId)
            admin?.setQuotaBytes(order.userId, Subscription.FREE_QUOTA_BYTES)
            admin?.appendSubscriptionEvent(
                SubscriptionEvent(
                    userId = order.userId,
                    action = "order.refunded",
                    plan = sub.plan,
                    startedAt = sub.startedAt,
                    expiresAt = sub.expiresAt,
                    source = order.channel,
                    detail = detail,
                    createdAt = now,
                ),
            )
        }
    }
}
