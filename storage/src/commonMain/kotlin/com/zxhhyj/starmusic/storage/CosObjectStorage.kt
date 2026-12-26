package com.zxhhyj.starmusic.storage

import com.zxhhyj.starmusic.maintenance.ObjectStorage
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.coroutines.cancellation.CancellationException

/**
 * 用 COS 实现 [ObjectStorage]：批量删对象。
 *
 * 删除是幂等的（不存在的 key 也返回 204），所以只有 5xx / 网络错误才进失败集合。
 */
class CosObjectStorage(
    private val config: CosConfig,
    private val client: HttpClient = defaultHttpClient(),
    private val clock: () -> Long = { currentEpochSeconds() },
) : ObjectStorage {

    override suspend fun delete(keys: List<String>): Set<String> {
        if (keys.isEmpty()) return emptySet()
        val failed = mutableSetOf<String>()
        for (key in keys) {
            val url = CosSigner.presignedUrl(
                config = config,
                method = "delete",
                objectKey = key,
                keyTimeSeconds = clock()..(clock() + 300),
            )
            val status = try {
                client.delete(url).let { it.status to it.bodyAsText() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }

            val ok = status != null &&
                    (status.first == HttpStatusCode.NoContent ||
                            status.first == HttpStatusCode.OK ||
                            status.first == HttpStatusCode.NotFound)
            if (!ok) failed += key
        }
        return failed
    }
}
