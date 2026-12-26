package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.coroutines.cancellation.CancellationException

/** 列举出来的一个对象。 */
data class CosObjectInfo(val key: String, val sizeBytes: Long)

/**
 * COS 的对象列举（`ListObjectsV2`）。
 *
 * 用途只有一个：**存储对账**。客户端崩溃、断点续传失败、重复 complete 都会让
 * `used_bytes` 漂移，而配额是收费依据，所以每天要拿对象存储的真相把它拽回来。
 * 流量不必这样对账——播放走反代，字节数是自己数的。
 */
class CosObjectLister(
    private val config: CosConfig,
    private val client: HttpClient = defaultHttpClient(),
    private val clock: () -> Long = { currentEpochSeconds() },
) {

    /** 列出 [prefix] 下全部对象，自动翻页。 */
    suspend fun list(prefix: String): List<CosObjectInfo> {
        val out = mutableListOf<CosObjectInfo>()
        var token: String? = null
        // 防御性上限：正常情况下 prefix 下的对象数是可预期的，翻到 1000 页还没完就是配置错了。
        repeat(MAX_PAGES) {
            val page = listPage(prefix, token) ?: return out
            out += page.objects
            token = page.nextToken
            if (!page.truncated || token == null) return out
        }
        return out
    }

    private suspend fun listPage(prefix: String, token: String?): Page? {
        val query = buildList {
            add("list-type" to "2")
            add("prefix" to prefix)
            add("max-keys" to MAX_KEYS.toString())
            if (token != null) add("continuation-token" to token)
        }
        val now = clock()
        val url = CosSigner.presignedUrl(config, "get", "/", query, now..(now + 300))
        val response = try {
            client.get(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            println("[cos] ListObjectsV2 失败：${e::class.simpleName}: ${e.message}")
            return null
        }

        if (response.status != HttpStatusCode.OK) {
            println("[cos] ListObjectsV2 $prefix -> ${response.status}")
            return null
        }
        return parsePage(response.bodyAsText())
    }

    /** 解析 `ListBucketResult`。字段格式固定，用正则比拉一个 XML 库划算。 */
    internal fun parsePage(xml: String): Page {
        val objects = CONTENTS.findAll(xml).map { match ->
            CosObjectInfo(
                key = unescape(match.groupValues[1]),
                sizeBytes = match.groupValues[2].trim().toLongOrNull() ?: 0L,
            )
        }.toList()
        val truncated = TRUNCATED.find(xml)?.groupValues?.get(1)?.trim().equals("true", ignoreCase = true)
        val nextToken = NEXT_TOKEN.find(xml)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        return Page(objects, truncated, nextToken)
    }

    internal data class Page(
        val objects: List<CosObjectInfo>,
        val truncated: Boolean,
        val nextToken: String?,
    )

    private companion object {
        const val MAX_KEYS = 1000
        const val MAX_PAGES = 1000

        val CONTENTS = Regex(
            "<Contents>\\s*<Key>(.*?)</Key>.*?<Size>(\\d+)</Size>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val TRUNCATED = Regex("<IsTruncated>(.*?)</IsTruncated>", RegexOption.IGNORE_CASE)
        val NEXT_TOKEN = Regex("<NextContinuationToken>(.*?)</NextContinuationToken>", RegexOption.IGNORE_CASE)

        fun unescape(value: String): String = value
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }
}
