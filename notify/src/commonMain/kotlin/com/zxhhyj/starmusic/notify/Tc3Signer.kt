package com.zxhhyj.starmusic.notify

import com.zxhhyj.starmusic.auth.Sha256

/**
 * Tencent Cloud API 3.0 签名（TC3-HMAC-SHA256）。
 *
 * 只覆盖我们用到的最小场景：`POST /`、`content-type` + `host` 两个签名头、JSON 请求体。
 * 实现照着官方文档写，正确性用固定输入的黄金签名测试钉住。
 *
 * @see <a href="https://cloud.tencent.com/document/api/213/30654">签名方法 v3</a>
 */
internal object Tc3Signer {

    private const val CONTENT_TYPE = "application/json; charset=utf-8"
    private const val ALGORITHM = "TC3-HMAC-SHA256"

    /** 一次请求要带的头（不含 Host，HTTP 客户端自己加）。 */
    class Headers(
        val authorization: String,
        val contentType: String,
        val timestamp: String,
        val action: String,
        val version: String,
        val region: String,
    )

    fun sign(
        secretId: String,
        secretKey: String,
        service: String,
        host: String,
        action: String,
        version: String,
        region: String,
        payload: String,
        timestampSeconds: Long,
    ): Headers {
        val date = utcDate(timestampSeconds)
        val canonicalRequest = buildString {
            append("POST\n")
            append("/\n")
            append('\n')
            append("content-type:").append(CONTENT_TYPE).append('\n')
            append("host:").append(host).append('\n')
            append('\n')
            append("content-type;host\n")
            append(hex(Sha256.digest(payload.encodeToByteArray())))
        }

        val scope = "$date/$service/tc3_request"
        val stringToSign = buildString {
            append(ALGORITHM).append('\n')
            append(timestampSeconds).append('\n')
            append(scope).append('\n')
            append(hex(Sha256.digest(canonicalRequest.encodeToByteArray())))
        }

        val secretDate = Hmac.sha256(("TC3$secretKey").encodeToByteArray(), date.encodeToByteArray())
        val secretService = Hmac.sha256(secretDate, service.encodeToByteArray())
        val secretSigning = Hmac.sha256(secretService, "tc3_request".encodeToByteArray())
        val signature = Hmac.sha256Hex(secretSigning, stringToSign.encodeToByteArray())

        val authorization = "$ALGORITHM Credential=$secretId/$scope, " +
                "SignedHeaders=content-type;host, Signature=$signature"

        return Headers(
            authorization = authorization,
            contentType = CONTENT_TYPE,
            timestamp = timestampSeconds.toString(),
            action = action,
            version = version,
            region = region,
        )
    }

    /** epoch 秒 → `yyyy-MM-dd`（UTC）。Native 上没有 java.time，只能自己算。 */
    internal fun utcDate(epochSeconds: Long): String {
        var days = epochSeconds / 86_400
        var remaining = epochSeconds % 86_400
        if (remaining < 0) {
            remaining += 86_400
            days -= 1
        }
        // 1970-01-01 起的天数 → 公历年月日（Howard Hinnant 的 civil_from_days）
        val z = days + 719_468
        val era = (if (z >= 0) z else z - 146_096) / 146_097
        val doe = z - era * 146_097
        val yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val year = if (m <= 2) y + 1 else y
        return format(year) + "-" + format(m) + "-" + format(d)
    }

    private fun format(value: Long): String = if (value < 10) "0$value" else value.toString()
}
