package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 一次已经打开的对象读取。
 *
 * [channel] 是**流式**的：调用方边读边写，不在内存里攒整个文件（音频动辄几十上百 MB）。
 */
data class ObjectPayload(
    /** 200 = 全量，206 = 范围请求。 */
    val status: Int,
    val contentLength: Long?,
    val contentType: String?,
    val contentRange: String?,
    val acceptRanges: String?,
    val etag: String?,
    val channel: ByteReadChannel,
)

/**
 * 从对象存储读字节，供服务端反代使用。
 *
 * 抽象成接口是为了让路由层的集成测试可以用内存实现，不必真连 COS。
 */
interface ObjectReader {
    /** 对象不存在时返回 null。 */
    suspend fun open(objectKey: String, rangeHeader: String?): ObjectPayload?
}

/**
 * COS 实现：用预签名 GET 打开对象。
 *
 * 签名只覆盖 `host`（`q-header-list=host`），所以 `Range` 头可以自由附加——
 * 播放器的拖动进度条依赖这一点，否则每次都要从头拉。
 */
class CosObjectReader(
    private val config: CosConfig,
    private val client: HttpClient = defaultHttpClient(),
    private val clock: () -> Long = { currentEpochSeconds() },
) : ObjectReader {

    override suspend fun open(objectKey: String, rangeHeader: String?): ObjectPayload? {
        val now = clock()
        val url = CosSigner.presignedUrl(config, "get", "/" + objectKey.trimStart('/'), now..(now + 300))
        val response = try {
            client.prepareGet(url) {
                if (rangeHeader != null) header(HttpHeaders.Range, rangeHeader)
            }.body<HttpResponse>()
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            println("[cos] GET failed")
            return null
        }

        if (response.status != HttpStatusCode.OK && response.status != HttpStatusCode.PartialContent) {
            response.cancel()
            return null
        }
        return try {
            ObjectPayload(
                status = response.status.value,
                contentLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull(),
                contentType = response.headers[HttpHeaders.ContentType],
                contentRange = response.headers[HttpHeaders.ContentRange],
                acceptRanges = response.headers[HttpHeaders.AcceptRanges],
                etag = response.headers[HttpHeaders.ETag],
                channel = response.bodyAsChannel(),
            )
        } catch (_: Exception) {
            response.cancel()
            currentCoroutineContext().ensureActive()
            null
        }
    }
}

/** 内存实现：路由层测试用。字节从提供的 map 里取。 */
class InMemoryObjectReader(
    private val objects: MutableMap<String, ByteArray> = mutableMapOf(),
    private val contentType: String = "audio/mpeg",
) : ObjectReader {

    fun put(objectKey: String, bytes: ByteArray) {
        objects[objectKey] = bytes
    }

    override suspend fun open(objectKey: String, rangeHeader: String?): ObjectPayload? {
        val bytes = objects[objectKey] ?: return null
        val channel = ByteReadChannel(bytes)
        return ObjectPayload(
            status = 200,
            contentLength = bytes.size.toLong(),
            contentType = contentType,
            contentRange = null,
            acceptRanges = "bytes",
            etag = null,
            channel = channel,
        )
    }
}
