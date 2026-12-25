@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.Order
import com.zxhhyj.starmusic.library.OrderRepository
import com.zxhhyj.starmusic.library.OrderService
import com.zxhhyj.starmusic.library.PayOrderOutcome
import com.zxhhyj.starmusic.library.Plan
import com.zxhhyj.starmusic.library.Subscription
import com.zxhhyj.storm.crud.insert
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.error.UniqueConstraintViolation
import io.github.smyrgeorge.sqlx4k.ResultSet
import io.github.smyrgeorge.sqlx4k.postgres.PostgreSQL

/**
 * 订单仓储（PostgreSQL）。
 *
 * 订单支付与会员发放放到同一个数据库事务中执行：
 * 1. 先检查 `(channel, channel_txn)` 是否已归属其他账号；
 * 2. 将订单置为 `paid`（幂等）；
 * 3. 写入/续期 `t_subscription` 快照、同步 `t_user.quota_bytes` 与 `t_user.plan`、追加 `t_subscription_event`。
 */
class PgOrderRepository(
    private val db: ReadWriteDatabase,
    private val postgres: PostgreSQL,
) : OrderRepository {

    override suspend fun create(order: Order) {
        db.insert(OrderTable) {
            this[OrderTable.id] = order.id
            this[OrderTable.userId] = order.userId
            this[OrderTable.plan] = order.plan
            this[OrderTable.amountCents] = order.amountCents
            this[OrderTable.currency] = order.currency
            this[OrderTable.channel] = order.channel
            order.channelTxn?.let { this[OrderTable.channelTxn] = it }
            this[OrderTable.status] = order.status
            this[OrderTable.durationDays] = order.durationDays
            order.productId?.let { this[OrderTable.productId] = it }
            order.productType?.let { this[OrderTable.productType] = it }
            order.purchaseToken?.let { this[OrderTable.purchaseToken] = it }
            order.rawPayload?.let { this[OrderTable.rawPayload] = it }
            this[OrderTable.createdAt] = order.createdAt
            order.paidAt?.let { this[OrderTable.paidAt] = it }
            this[OrderTable.updatedAt] = order.updatedAt
        }
    }

    override suspend fun findById(userId: String, orderId: String): Order? =
        postgres.fetchSql(
            "$ORDER_SELECT WHERE id = ? AND user_id = ? LIMIT 1",
            listOf(orderId, userId),
        ).firstOrNull()?.toOrder()

    override suspend fun findByChannelTxn(channel: String, channelTxn: String): Order? =
        postgres.fetchSql(
            "$ORDER_SELECT WHERE channel = ? AND channel_txn = ? LIMIT 1",
            listOf(channel, channelTxn),
        ).firstOrNull()?.toOrder()

    override suspend fun findByPurchaseToken(channel: String, purchaseToken: String): Order? =
        postgres.fetchSql(
            "$ORDER_SELECT WHERE channel = ? AND purchase_token = ? ORDER BY created_at DESC LIMIT 1",
            listOf(channel, purchaseToken),
        ).firstOrNull()?.toOrder()

    override suspend fun listByUser(userId: String, limit: Int): List<Order> =
        postgres.fetchSql(
            "$ORDER_SELECT WHERE user_id = ? ORDER BY created_at DESC LIMIT ?",
            listOf(userId, limit),
        ).map { it.toOrder() }

    override suspend fun markPaidAndGrantSubscription(
        order: Order,
        plan: Plan,
        channelTxn: String,
        purchaseToken: String?,
        rawPayload: String?,
        paidAt: Long,
        explicitExpiresAt: Long?,
    ): PayOrderOutcome {
        return try {
            db.transaction {
                val conflict = findByChannelTxn(order.channel, channelTxn)
                if (conflict != null && conflict.userId != order.userId) {
                    return@transaction PayOrderOutcome.Conflict
                }

                val existingOrder = findById(order.userId, order.id) ?: order
                if (existingOrder.status == Order.STATUS_PAID && existingOrder.channelTxn == channelTxn) {
                    val currentSub = PgPlanRepository(db).subscription(order.userId)
                    if (currentSub != null) {
                        return@transaction PayOrderOutcome.Paid(existingOrder, currentSub)
                    }
                }

                val updatedOrder = existingOrder.copy(
                    channelTxn = channelTxn,
                    status = Order.STATUS_PAID,
                    purchaseToken = purchaseToken ?: existingOrder.purchaseToken,
                    rawPayload = rawPayload ?: existingOrder.rawPayload,
                    paidAt = existingOrder.paidAt ?: paidAt,
                    updatedAt = paidAt,
                )

                db.execSQL(
                    """
                    UPDATE t_order
                       SET channel_txn = ?,
                           status = ?,
                           purchase_token = COALESCE(NULLIF(?, ''), purchase_token),
                           raw_payload = COALESCE(NULLIF(?, ''), raw_payload),
                           paid_at = COALESCE(paid_at, ?),
                           updated_at = ?
                     WHERE id = ? AND user_id = ?
                    """.trimIndent(),
                    listOf(
                        channelTxn,
                        Order.STATUS_PAID,
                        purchaseToken ?: "",
                        rawPayload ?: "",
                        paidAt,
                        paidAt,
                        order.id,
                        order.userId,
                    ),
                )

                val existingSub = PgPlanRepository(db).subscription(order.userId)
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

                db.execSQL(
                    """
                    INSERT INTO t_subscription (
                        user_id, plan, started_at, expires_at, source,
                        quota_bytes, traffic_bytes, max_devices,
                        allow_stream, max_bitrate, allow_download, grace_until
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (user_id) DO UPDATE
                       SET plan = EXCLUDED.plan,
                           started_at = EXCLUDED.started_at,
                           expires_at = EXCLUDED.expires_at,
                           source = EXCLUDED.source,
                           quota_bytes = EXCLUDED.quota_bytes,
                           traffic_bytes = EXCLUDED.traffic_bytes,
                           max_devices = EXCLUDED.max_devices,
                           allow_stream = EXCLUDED.allow_stream,
                           max_bitrate = EXCLUDED.max_bitrate,
                           allow_download = EXCLUDED.allow_download,
                           grace_until = EXCLUDED.grace_until
                    """.trimIndent(),
                    listOf(
                        subscription.userId,
                        subscription.plan,
                        subscription.startedAt,
                        subscription.expiresAt,
                        subscription.source,
                        subscription.quotaBytes,
                        subscription.trafficBytes,
                        subscription.maxDevices,
                        subscription.allowStream,
                        subscription.maxBitrate,
                        subscription.allowDownload,
                        subscription.graceUntil,
                    ),
                )

                db.execSQL(
                    "UPDATE t_user SET plan = ?, quota_bytes = ?, updated_at = ? WHERE id = ?",
                    listOf(plan.code, plan.quotaBytes, paidAt, order.userId),
                )

                db.execSQL(
                    """
                    INSERT INTO t_subscription_event (
                        user_id, action, plan, days, started_at, expires_at, source, admin_id, detail, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?)
                    """.trimIndent(),
                    listOf(
                        order.userId,
                        "order.paid",
                        plan.code,
                        order.durationDays,
                        startedAt,
                        expiresAt,
                        order.channel,
                        "orderId=${order.id} txn=$channelTxn",
                        paidAt,
                    ),
                )

                PayOrderOutcome.Paid(updatedOrder, subscription)
            }
        } catch (_: UniqueConstraintViolation) {
            PayOrderOutcome.Conflict
        }
    }

    override suspend fun markRefundedAndRevoke(order: Order, now: Long, detail: String) {
        db.transaction {
            db.execSQL(
                "UPDATE t_order SET status = ?, updated_at = ? WHERE id = ? AND user_id = ?",
                listOf(Order.STATUS_REFUNDED, now, order.id, order.userId),
            )
            val sub = PgPlanRepository(db).subscription(order.userId)
            if (sub != null && sub.source == order.channel) {
                db.execSQL("DELETE FROM t_subscription WHERE user_id = ?", listOf(order.userId))
                db.execSQL(
                    "UPDATE t_user SET plan = 'free', quota_bytes = ?, updated_at = ? WHERE id = ?",
                    listOf(Subscription.FREE_QUOTA_BYTES, now, order.userId),
                )
                db.execSQL(
                    """
                    INSERT INTO t_subscription_event (
                        user_id, action, plan, days, started_at, expires_at, source, admin_id, detail, created_at
                    ) VALUES (?, ?, ?, NULL, ?, ?, ?, NULL, ?, ?)
                    """.trimIndent(),
                    listOf(
                        order.userId,
                        "order.refunded",
                        sub.plan,
                        sub.startedAt,
                        sub.expiresAt,
                        order.channel,
                        detail,
                        now,
                    ),
                )
            }
        }
    }

    private fun ResultSet.Row.toOrder(): Order = Order(
        id = adminString("id"),
        userId = adminString("user_id"),
        plan = adminString("plan"),
        amountCents = adminInt("amount_cents"),
        currency = adminString("currency"),
        channel = adminString("channel"),
        channelTxn = adminStringOrNull("channel_txn"),
        status = adminString("status"),
        durationDays = adminInt("duration_days"),
        productId = adminStringOrNull("product_id"),
        productType = adminStringOrNull("product_type"),
        purchaseToken = adminStringOrNull("purchase_token"),
        rawPayload = adminStringOrNull("raw_payload"),
        createdAt = adminLong("created_at"),
        paidAt = adminLongOrNull("paid_at"),
        updatedAt = adminLong("updated_at"),
    )

    private companion object {
        const val ORDER_SELECT =
            "SELECT id, user_id, plan, amount_cents, currency, channel, channel_txn, status, " +
                "duration_days, product_id, product_type, purchase_token, raw_payload, " +
                "created_at, paid_at, updated_at FROM t_order"
    }
}
