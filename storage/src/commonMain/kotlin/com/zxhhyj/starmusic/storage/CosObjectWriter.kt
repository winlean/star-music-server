package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.prepareDelete
import io.ktor.client.request.preparePut
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

interface ObjectWriter {
    suspend fun put(
        objectKey: String,
        sizeBytes: Long,
        channel: ByteReadChannel,
        contentType: String? = null,
        onBytesRead: (Long) -> Unit = {},
    )

    suspend fun delete(objectKey: String): Boolean
}

class ObjectWriteSizeMismatch : Exception("upload size mismatch")

class ObjectWriteFailed : Exception("object storage operation failed")

class CosObjectWriter private constructor(
    private val config: CosConfig,
    private val client: HttpClient,
    private val clock: () -> Long,
) : ObjectWriter {

    constructor(config: CosConfig, clock: () -> Long = { currentEpochSeconds() }) :
            this(config, defaultHttpClient(), clock)

    internal constructor(config: CosConfig, engine: HttpClientEngine, clock: () -> Long) :
            this(config, HttpClient(engine) { followRedirects = false }, clock)

    override suspend fun put(
        objectKey: String,
        sizeBytes: Long,
        channel: ByteReadChannel,
        contentType: String?,
        onBytesRead: (Long) -> Unit,
    ): Unit = coroutineScope {
        if (sizeBytes <= 0) throw ObjectWriteSizeMismatch()
        val url = signedUrl("put", objectKey)
        val source = channel
        val checkedSize = CompletableDeferred<Boolean>()
        val body = writer {
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            var remaining = sizeBytes
            while (remaining > 0) {
                val read = source.readAvailable(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (read < 0) {
                    checkedSize.complete(false)
                    throw ObjectWriteSizeMismatch()
                }
                if (read == 0) continue
                onBytesRead(read.toLong())
                remaining -= read
                if (remaining == 0L) {
                    // Curl stops reading at Content-Length, so verify EOF before forwarding the final chunk.
                    if (source.awaitContent()) {
                        checkedSize.complete(false)
                        throw ObjectWriteSizeMismatch()
                    }
                    checkedSize.complete(true)
                }
                this.channel.writeFully(buffer, 0, read)
                this.channel.flush()
            }
        }
        try {
            val status = client.preparePut(url) {
                setBody(object : OutgoingContent.ReadChannelContent() {
                    override val contentType: ContentType =
                        ContentType.parse(contentType ?: "application/octet-stream")
                    override val contentLength: Long = sizeBytes
                    override fun readFrom(): ByteReadChannel = body.channel
                })
            }.execute { it.status }
            if (status != HttpStatusCode.OK || !checkedSize.isCompleted || !checkedSize.await()) {
                throw ObjectWriteFailed()
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (checkedSize.isCompleted && !checkedSize.await()) throw ObjectWriteSizeMismatch()
            throw ObjectWriteFailed()
        } finally {
            body.job.cancel()
            body.channel.cancel(null)
        }
    }

    override suspend fun delete(objectKey: String): Boolean {
        return try {
            val status = client.prepareDelete(signedUrl("delete", objectKey)).execute { it.status }
            status == HttpStatusCode.OK || status == HttpStatusCode.NoContent || status == HttpStatusCode.NotFound
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
    }

    fun close() = client.close()

    private fun signedUrl(method: String, key: String): String {
        if (key.split('/').any { it == "." || it == ".." || !SAFE_KEY_SEGMENT.matches(it) }) {
            throw ObjectWriteFailed()
        }
        val now = clock()
        return CosSigner.presignedUrl(config, method, key, now..(now + 300))
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
        val SAFE_KEY_SEGMENT = Regex("[A-Za-z0-9._~-]+")
    }
}
