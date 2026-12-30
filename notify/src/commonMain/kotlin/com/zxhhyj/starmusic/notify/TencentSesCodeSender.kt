package com.zxhhyj.starmusic.notify

import com.zxhhyj.starmusic.api.CodeSender
import com.zxhhyj.starmusic.auth.CodePurpose
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Tencent SES 配置。凭据走环境变量，不进代码。 */
data class TencentSesConfig(
    val secretId: String,
    val secretKey: String,
    /** 发件地址，必须是已验证域名下的地址，例如 `no-reply@example.com`。 */
    val fromAddress: String,
    /** 显示名，可选。 */
    val fromAlias: String? = "Star Music",
    val region: String = "ap-guangzhou",
) {
    companion object {
        const val SERVICE = "ses"
        const val HOST = "ses.tencentcloudapi.com"
        const val VERSION = "2020-10-02"
        const val ACTION = "SendEmail"
    }
}

/** 后台可编辑的邮件模板（验证码使用 `{code}`，通知模板可使用各自占位符）。 */
data class CodeEmailTemplate(
    val subject: String,
    val textBody: String,
    val htmlBody: String,
)

/**
 * 通用 Tencent Cloud SES 邮件发送客户端（Simple 模式）。
 *
 * 验证码发送与后台通知邮件（例如免费存储过期提醒）共用同一套 TC3 签名与错误检查。
 */
class TencentSesEmailClient(
    private val config: TencentSesConfig,
    private val client: HttpClient = defaultHttpClient(),
    private val clock: () -> Long = { currentEpochSeconds() },
) {
    private val json = Json { encodeDefaults = false; explicitNulls = false }

    suspend fun send(to: String, subject: String, textBody: String, htmlBody: String) {
        val payload = json.encodeToString(
            SendEmailRequest.serializer(),
            SendEmailRequest(
                fromEmailAddress = buildFromAddress(),
                destination = listOf(to),
                subject = subject,
                simple = Simple(
                    html = htmlBody,
                    text = textBody,
                ),
            ),
        )

        val signed = Tc3Signer.sign(
            secretId = config.secretId,
            secretKey = config.secretKey,
            service = TencentSesConfig.SERVICE,
            host = TencentSesConfig.HOST,
            action = TencentSesConfig.ACTION,
            version = TencentSesConfig.VERSION,
            region = config.region,
            payload = payload,
            timestampSeconds = clock(),
        )

        val response = client.post("https://${TencentSesConfig.HOST}/") {
            // 必须与签名里的 content-type 完全一致，否则 TC3 校验失败
            headers.append("Content-Type", "application/json; charset=utf-8")
            headers.append("Authorization", signed.authorization)
            headers.append("X-TC-Action", signed.action)
            headers.append("X-TC-Version", signed.version)
            headers.append("X-TC-Timestamp", signed.timestamp)
            headers.append("X-TC-Region", signed.region)
            setBody(payload)
        }

        val body = response.bodyAsText()
        val error = runCatching { json.decodeFromString(SesErrorEnvelope.serializer(), body).response.error }
            .getOrNull()
        if (error != null) {
            throw IllegalStateException("SES SendEmail failed: ${error.code} ${error.message}")
        }
    }

    private fun buildFromAddress(): String =
        config.fromAlias?.let { "$it <${config.fromAddress}>" } ?: config.fromAddress
}

/**
 * 通过 Tencent Cloud SES 发送验证码。
 *
 * 直接调 `SendEmail` API（Simple 模式，不走模板），这样验证码文案可以随代码走版本控制。
 * 失败时抛异常——调用方（路由层）应该把它当成 500 处理，而不是假装发出去了。
 */
class TencentSesCodeSender(
    config: TencentSesConfig,
    client: HttpClient = defaultHttpClient(),
    clock: () -> Long = { currentEpochSeconds() },
    /** 模板提供者；返回 null 时退回代码内置文案。 */
    private val templateProvider: (suspend (CodePurpose) -> CodeEmailTemplate?)? = null,
) : CodeSender {

    private val mailClient = TencentSesEmailClient(config, client, clock)

    override suspend fun send(email: String, purpose: CodePurpose, code: String) {
        val template = templateProvider?.invoke(purpose)
        val subject = template?.subject?.takeIf { it.isNotBlank() } ?: subjectOf(purpose)
        val text = (template?.textBody ?: textBody(purpose, code)).replace("{code}", code)
        val html = (template?.htmlBody ?: htmlBody(purpose, code)).replace("{code}", code)
        mailClient.send(to = email, subject = subject, textBody = text, htmlBody = html)
    }

    private fun subjectOf(purpose: CodePurpose): String = when (purpose) {
        CodePurpose.REGISTER -> "Star Music 注册验证码"
        CodePurpose.LOGIN -> "Star Music 登录验证码"
        CodePurpose.RESET -> "Star Music 重置密码验证码"
        CodePurpose.BIND -> "Star Music 绑定邮箱验证码"
    }

    private fun textBody(purpose: CodePurpose, code: String): String = buildString {
        append("你的 Star Music ")
        append(subjectOf(purpose).removePrefix("Star Music ").removeSuffix("验证码"))
        append("验证码是：")
        append(code)
        append("\n\n10 分钟内有效。如果不是你本人操作，请忽略这封邮件。")
    }

    private fun htmlBody(purpose: CodePurpose, code: String): String = buildString {
        append("<div style=\"font-family:sans-serif;line-height:1.6\">")
        append("<p>你的 Star Music ")
        append(subjectOf(purpose).removePrefix("Star Music ").removeSuffix("验证码"))
        append("验证码是：</p>")
        append("<p style=\"font-size:28px;letter-spacing:6px;font-weight:600\">")
        append(code)
        append("</p><p>10 分钟内有效。如果不是你本人操作，请忽略这封邮件。</p></div>")
    }
}

@Serializable
private class SendEmailRequest(
    @SerialName("FromEmailAddress") val fromEmailAddress: String,
    @SerialName("Destination") val destination: List<String>,
    @SerialName("Subject") val subject: String,
    @SerialName("Simple") val simple: Simple,
)

@Serializable
private class Simple(
    @SerialName("Html") val html: String,
    @SerialName("Text") val text: String,
)

@Serializable
private class SesErrorEnvelope(@SerialName("Response") val response: SesErrorResponse)

@Serializable
private class SesErrorResponse(@SerialName("Error") val error: SesErrorInfo? = null)

@Serializable
private class SesErrorInfo(
    @SerialName("Code") val code: String,
    @SerialName("Message") val message: String,
)
