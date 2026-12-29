package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.library.DeliveryKind
import com.zxhhyj.starmusic.library.LibraryError
import com.zxhhyj.starmusic.library.QuotaRepository
import com.zxhhyj.starmusic.library.TrackRepository
import com.zxhhyj.starmusic.library.TransferError
import com.zxhhyj.starmusic.storage.ObjectReader
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.routing
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully

/**
 * 取流端点：**服务端反代**。
 *
 * 为什么代理而不是给 COS 预签名直连：
 * 1. 字节经过我们，流量能按**实际写出**精确记账——预签名 URL 发出去之后，
 *    对象存储根本不会告诉服务器"这个用户到底拉了多少"；
 * 2. 服务器与 COS 同地域时走内网，流量不计费，成本只剩固定支出；
 * 3. 拖动进度条要 `Range`，代理可以原样转发。
 *
 * 记账放在 `finally`：客户端中途断开时已经发出去的字节是真的花掉了，必须记。
 */
fun Application.streamModule(
    tickets: StreamTicketCodec,
    tracks: TrackRepository,
    quotas: QuotaRepository,
    reader: ObjectReader,
    today: () -> String,
    now: () -> Long,
    nodeId: String? = null,
    loadMeter: MediaLoadMeter? = null,
    corsOrigin: String? = null,
) {
    installApiPlugins()

    routing {
        get(STREAM_PATH) {
            val raw = call.request.queryParameters["ticket"] ?: throw TransferError.StreamDenied("missing ticket")
            val grant = tickets.decode(raw, now()) ?: throw TransferError.StreamDenied("invalid ticket")
            val originAllowed = call.allowMediaOrigin(corsOrigin)
            if (grant.nodeId != null && (grant.nodeId != nodeId || !originAllowed)) {
                throw TransferError.StreamDenied("invalid media node")
            }
            val kind = when (grant.kind) {
                DeliveryKind.PLAY -> TransferKind.PLAY
                DeliveryKind.DOWNLOAD -> TransferKind.DOWNLOAD
                DeliveryKind.COVER -> TransferKind.COVER
            }
            call.protect(grant.userId, kind) {
                val track = tracks.find(grant.userId, grant.trackId) ?: throw LibraryError.TrackNotFound
                val objectKey = if (grant.kind == com.zxhhyj.starmusic.library.DeliveryKind.COVER) {
                    track.coverKey ?: throw TransferError.ObjectMissing
                } else {
                    track.objectKey
                }
                loadMeter?.streamStarted()
                try {
                    val payload = reader.open(objectKey, call.request.headers[HttpHeaders.Range])
                        ?: throw TransferError.ObjectMissing
                    val isCover = grant.kind == com.zxhhyj.starmusic.library.DeliveryKind.COVER
                    call.response.header(
                        HttpHeaders.CacheControl,
                        if (isCover) {
                            // 封面是静态图片：允许浏览器缓存到票据过期，重复渲染不再回源。
                            val remaining = ((grant.expiresAtMillis - now()) / 1000).coerceIn(0, 86_400)
                            "private, max-age=$remaining"
                        } else {
                            "private, no-store"
                        },
                    )
                    call.response.header(HttpHeaders.AcceptRanges, payload.acceptRanges ?: "bytes")
                    payload.contentRange?.let { call.response.header(HttpHeaders.ContentRange, it) }
                    payload.etag?.let { call.response.header(HttpHeaders.ETag, it) }
                    if (originAllowed && corsOrigin != null) {
                        call.response.header(HttpHeaders.AccessControlExposeHeaders, "Accept-Ranges, Content-Range, Content-Length, ETag, Retry-After")
                    }
                    call.respondStream(
                        payload = payload,
                        contentType = ContentType.parse(
                            if (isCover) {
                                payload.contentType?.takeIf { it.startsWith("image/", ignoreCase = true) } ?: "image/jpeg"
                            } else {
                                track.mime
                            }
                        ),
                        onChunk = { loadMeter?.sent(it); call.guard?.bytes(it) },
                        onWritten = { bytes ->
                            if (bytes > 0) {
                                try {
                                    if (withTimeoutOrNull(5_000L) { quotas.recordUsage(grant.userId, today(), bytes, 0); true } == null) {
                                        println("[stream] timed out recording outgoing traffic")
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    println("[stream] unable to record outgoing traffic")
                                }
                            }
                        },
                    )
                } finally {
                    loadMeter?.streamFinished()
                }
            }
        }
        options(STREAM_PATH) {
            call.mediaPreflight(corsOrigin, "GET", setOf("range"))
        }
    }
}

private const val STREAM_PATH: String = "/api/v1/stream"

/** 单次拷贝的缓冲区。64K 是常见的 TCP 窗口倍数，够大也不占内存。 */
private const val COPY_BUFFER_BYTES: Int = 64 * 1024

/**
 * 边转发边计数。
 *
 * 计数在 [OutgoingContent.WriteChannelContent.writeTo] 的 `finally` 里记账，而不是等
 * `respond()` 返回之后再记：`respond()` 返回的时机与"对端收完"没有保证，
 * 先记会让调用方（和测试）看到还没落库的中间态。
 *
 * 用 [OutgoingContent.WriteChannelContent] 而不是 `respondBytes`：音频动辄几十上百 MB，
 * 攒进内存会把进程撑爆；而且这个类型在各平台都可用，Native 上也能流。
 */
private suspend fun ApplicationCall.respondStream(
    payload: com.zxhhyj.starmusic.storage.ObjectPayload,
    contentType: ContentType,
    onChunk: (Long) -> Unit,
    onWritten: suspend (Long) -> Unit,
) {
    var written = 0L
    val content = object : OutgoingContent.WriteChannelContent() {
        override val contentType: ContentType = contentType
        override val contentLength: Long? = payload.contentLength
        override val status: HttpStatusCode =
            if (payload.status == HttpStatusCode.PartialContent.value) HttpStatusCode.PartialContent
            else HttpStatusCode.OK

        override suspend fun writeTo(channel: ByteWriteChannel) {
            val buffer = ByteArray(COPY_BUFFER_BYTES)
            try {
                while (true) {
                    val read = payload.channel.readAvailable(buffer, 0, buffer.size)
                    if (read == -1) break
                    if (read == 0) continue
                    channel.writeFully(buffer, 0, read)
                    written += read
                    onChunk(read.toLong())
                }
                channel.flush()
            } finally {
                // 客户端中途断开时 read/write 会抛，已经发出去的字节仍然要记账。
                payload.channel.cancel(null)
                withContext(NonCancellable) { onWritten(written) }
            }
        }
    }
    respond(content)
}
