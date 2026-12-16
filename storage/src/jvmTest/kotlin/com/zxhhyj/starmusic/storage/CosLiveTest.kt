package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 真连 COS 的冒烟测试：预签名 URL 能不能真的 PUT / GET / DELETE。
 *
 * 没设 `COS_SECRET_ID` / `COS_SECRET_KEY` 时跳过（CI 上不会红）。
 */
class CosLiveTest {

    @Test
    fun presignedUrlsWorkAgainstRealBucket() {
        val secretId = System.getenv("COS_SECRET_ID")
        val secretKey = System.getenv("COS_SECRET_KEY")
        org.junit.Assume.assumeTrue(
            "COS_SECRET_ID / COS_SECRET_KEY not set",
            !secretId.isNullOrBlank() && !secretKey.isNullOrBlank(),
        )
        val config = CosConfig(
            bucket = System.getenv("COS_BUCKET") ?: "star-music-files-space-1301288458",
            region = System.getenv("COS_REGION") ?: "ap-guangzhou",
            secretId = secretId!!,
            secretKey = secretKey!!,
        )
        val key = "smoke/kotlin-${System.currentTimeMillis()}.txt"
        val payload = "presigned url works"
        val window = 0L.let { it }

        runBlocking {
            HttpClient().use { client ->
                val now = currentEpochSeconds()
                val putUrl = CosSigner.presignedUrl(config, "put", key, now..(now + 300))
                assertEquals(HttpStatusCode.OK, client.put(putUrl) { setBody(payload) }.status)

                val getUrl = CosSigner.presignedUrl(config, "get", key, now..(now + 300))
                val response = client.get(getUrl)
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(payload, response.readRawBytes().decodeToString())

                val storage = CosObjectStorage(config)
                assertTrue(storage.delete(listOf(key)).isEmpty(), "delete should succeed")
                val afterDelete = client.get(CosSigner.presignedUrl(config, "get", key, now..(now + 300)))
                assertEquals(HttpStatusCode.NotFound, afterDelete.status)
            }
        }
    }
}
