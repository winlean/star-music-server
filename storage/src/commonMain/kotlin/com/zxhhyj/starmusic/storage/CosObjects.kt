package com.zxhhyj.starmusic.storage

import com.zxhhyj.starmusic.library.ObjectCatalog
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareHead
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 用 HEAD 拿对象大小。
 *
 * 完成上传时**不能**信客户端报的大小：以对象存储返回的 `Content-Length` 为准，
 * 否则可以谎报 1 字节占配额、实际传 1GB。
 */
class CosObjectCatalog(
    private val config: CosConfig,
    private val client: HttpClient = defaultHttpClient(),
    private val clock: () -> Long = { currentEpochSeconds() },
) : ObjectCatalog {
    override suspend fun stat(objectKey: String): Long? {
        val now = clock()
        val url = CosSigner.presignedUrl(config, "head", objectKey, now..(now + 60))
        return try {
            client.prepareHead(url) {
                header(HttpHeaders.Accept, "*/*")
            }.execute { response ->
                when (response.status) {
                    HttpStatusCode.NotFound -> null
                    HttpStatusCode.OK -> response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                        ?.takeIf { it >= 0 } ?: throw ObjectWriteFailed()
                    else -> throw ObjectWriteFailed()
                }
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw ObjectWriteFailed()
        }
    }
}
