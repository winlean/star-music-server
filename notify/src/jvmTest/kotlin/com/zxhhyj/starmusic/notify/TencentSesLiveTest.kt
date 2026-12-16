package com.zxhhyj.starmusic.notify

import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 真连 Tencent SES 的冒烟测试：只用只读接口（`GetEmailIdentity`），不发信。
 *
 * 没有设置 `TENCENT_SECRET_ID` / `TENCENT_SECRET_KEY` 时自动跳过——CI 上不会因此失败。
 */
class TencentSesLiveTest {

    @Test
    fun signedRequestIsAcceptedByTencentCloud() {
        val secretId = System.getenv("TENCENT_SECRET_ID")
        val secretKey = System.getenv("TENCENT_SECRET_KEY")
        val identity = System.getenv("TENCENT_SES_IDENTITY") ?: "example.com"
        org.junit.Assume.assumeTrue(
            "TENCENT_SECRET_ID / TENCENT_SECRET_KEY not set",
            !secretId.isNullOrBlank() && !secretKey.isNullOrBlank(),
        )

        val payload = """{"EmailIdentity":"$identity"}"""
        val signed = Tc3Signer.sign(
            secretId = secretId,
            secretKey = secretKey,
            service = TencentSesConfig.SERVICE,
            host = TencentSesConfig.HOST,
            action = "GetEmailIdentity",
            version = TencentSesConfig.VERSION,
            region = "ap-guangzhou",
            payload = payload,
            timestampSeconds = currentEpochSeconds(),
        )

        runBlocking {
            val body = HttpClient().use { client ->
                client.post("https://${TencentSesConfig.HOST}/") {
                    // 必须与签名里的 content-type 完全一致，否则 TC3 校验失败
            headers.append("Content-Type", "application/json; charset=utf-8")
                    headers.append("Authorization", signed.authorization)
                    headers.append("X-TC-Action", signed.action)
                    headers.append("X-TC-Version", signed.version)
                    headers.append("X-TC-Timestamp", signed.timestamp)
                    headers.append("X-TC-Region", signed.region)
                    setBody(payload)
                }.bodyAsText()
            }
            assertTrue(
                "\"IdentityType\"" in body && "\"Error\"" !in body,
                "unexpected SES response: $body",
            )
        }
    }
}
