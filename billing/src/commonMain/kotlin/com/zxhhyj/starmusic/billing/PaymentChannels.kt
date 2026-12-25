package com.zxhhyj.starmusic.billing

/**
 * 支付渠道常量与扩展网关抽象。
 *
 * 订单生命周期、幂等状态流转与会员时长发放留在领域层统一控制；
 * 各个第三方渠道（华为 IAP、微信支付、支付宝）只负责「创建渠道支付参数」与「验签/查单」。
 */
object PaymentChannels {
    const val HUAWEI_IAP = "huawei_iap"
    const val WECHAT = "wechat"
    const val ALIPAY = "alipay"
    const val APPLE = "apple"
    const val MANUAL = "manual"

    val CHECKOUT_CHANNELS: Set<String> = setOf(HUAWEI_IAP, WECHAT, ALIPAY)
}

/** 微信支付配置预留（APIv3）。 */
data class WeChatPayConfig(
    val appId: String? = null,
    val mchId: String? = null,
    val apiV3Key: String? = null,
    val certSerialNo: String? = null,
    val privateKeyPem: String? = null,
    val notifyUrl: String? = null,
) {
    val isConfigured: Boolean
        get() = !appId.isNullOrBlank() &&
            !mchId.isNullOrBlank() &&
            !apiV3Key.isNullOrBlank() &&
            !certSerialNo.isNullOrBlank() &&
            !privateKeyPem.isNullOrBlank()
}

/** 支付宝配置预留（App / WAP 支付）。 */
data class AlipayConfig(
    val appId: String? = null,
    val privateKeyPem: String? = null,
    val alipayPublicKeyPem: String? = null,
    val notifyUrl: String? = null,
    val gatewayUrl: String = "https://openapi.alipay.com/gateway.do",
) {
    val isConfigured: Boolean
        get() = !appId.isNullOrBlank() &&
            !privateKeyPem.isNullOrBlank() &&
            !alipayPublicKeyPem.isNullOrBlank()
}

data class ExternalCheckoutParams(
    val prepayId: String? = null,
    val orderString: String? = null,
    val codeUrl: String? = null,
    val h5Url: String? = null,
    val rawPayload: String? = null,
)

/**
 * 微信支付 / 支付宝等外部渠道的下单网关抽象。
 *
 * 商户资质与密钥接入后只需实现该接口并注入订单服务，无需改动订单状态机或会员发货逻辑。
 */
interface ExternalPaymentGateway {
    val channel: String
    val isConfigured: Boolean

    suspend fun createCheckout(
        orderId: String,
        planCode: String,
        planName: String,
        amountCents: Int,
        currency: String,
    ): ExternalCheckoutParams
}
