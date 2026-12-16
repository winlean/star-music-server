package com.zxhhyj.starmusic.storage

/**
 * COS 请求签名（`q-sign-algorithm=sha1`）。
 *
 * 预签名 URL 仅供服务端的内部 COS HTTP 请求使用。
 * 签名覆盖路径、查询串和 host，不限制服务端另行设置 Range 和 Content-Type。
 */
object CosSigner {

    /**
     * 计算签名串（不含 `Authorization:` 前缀，直接拼进 URL 查询串）。
     *
     * [query] 参与签名的查询参数；传空表示不带查询参数（预签名 PUT/GET 就是这种）。
     */
    fun signature(
        config: CosConfig,
        method: String,
        path: String,
        keyTimeSeconds: LongRange,
        query: List<Pair<String, String>> = emptyList(),
    ): String {
        val keyTime = "${keyTimeSeconds.first};${keyTimeSeconds.last}"
        val signKey = hmacSha1Hex(config.secretKey.encodeToByteArray(), keyTime.encodeToByteArray())

        // COS 要求按 key 的字典序（小写）排列，key/value 都要 URL 编码。
        val canonicalQuery = query
            .map { it.first.lowercase() to it.second }
            .sortedBy { it.first }
            .joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
        val urlParamList = query.map { it.first.lowercase() }.distinct().sorted().joinToString(";")

        val httpString = buildString {
            append(method.lowercase()).append('\n')
            append(path).append('\n')
            append(canonicalQuery).append('\n')
            append("host=").append(urlEncode(config.host)).append('\n')
        }
        val stringToSign = "sha1\n$keyTime\n${hexSha1(Sha1.digest(httpString.encodeToByteArray()))}\n"
        val signature = hmacSha1Hex(signKey.encodeToByteArray(), stringToSign.encodeToByteArray())
        return "q-sign-algorithm=sha1&q-ak=${config.secretId}" +
                "&q-sign-time=$keyTime&q-key-time=$keyTime" +
                "&q-header-list=host&q-url-param-list=$urlParamList&q-signature=$signature"
    }

    /** 生成可直接使用的 URL（GET 下载 / PUT 上传）。 */
    fun presignedUrl(
        config: CosConfig,
        method: String,
        objectKey: String,
        keyTimeSeconds: LongRange,
    ): String = presignedUrl(config, method, "/" + objectKey.trimStart('/'), emptyList(), keyTimeSeconds)

    /** 带查询参数的预签名 URL（`ListObjectsV2` 这类管理接口用）。 */
    fun presignedUrl(
        config: CosConfig,
        method: String,
        path: String,
        query: List<Pair<String, String>>,
        keyTimeSeconds: LongRange,
    ): String {
        val signature = signature(config, method, path, keyTimeSeconds, query)
        val canonicalQuery = query
            .map { it.first.lowercase() to it.second }
            .sortedBy { it.first }
            .joinToString("&") { (k, v) -> "${urlEncode(k)}=${urlEncode(v)}" }
        val separator = if (canonicalQuery.isEmpty()) "?" else "?$canonicalQuery&"
        return "https://${config.host}$path$separator$signature"
    }

    /** URL 编码只对 host 里的 `.` `-` 保持原样；其余按 RFC 3986 转义。 */
    internal fun urlEncode(value: String): String = buildString {
        for (c in value) {
            if (c.isLetterOrDigit() || c == '-' || c == '.' || c == '_' || c == '~') {
                append(c)
            } else {
                append('%').append(hexByte(c.code))
            }
        }
    }

    private fun hexByte(value: Int): String {
        val digits = "0123456789ABCDEF"
        return "${digits[(value shr 4) and 0x0F]}${digits[value and 0x0F]}"
    }
}
