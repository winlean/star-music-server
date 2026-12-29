package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.starmusic.auth.AuthError
import com.zxhhyj.starmusic.library.MediaNode
import com.zxhhyj.starmusic.library.MediaNodeRegistry
import com.zxhhyj.starmusic.library.MEDIA_MAX_ACTIVE_UPLOADS
import com.zxhhyj.starmusic.library.QuotaRepository
import com.zxhhyj.starmusic.library.TransferService
import com.zxhhyj.starmusic.storage.ObjectWriteFailed
import com.zxhhyj.starmusic.storage.ObjectWriteSizeMismatch
import com.zxhhyj.starmusic.storage.ObjectWriter
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.options
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

const val MAX_UPLOAD_BYTES: Long = 512L * 1024L * 1024L

/**
 * 从 `X-Star-Filename` 还原可读文件名：客户端用 percent-encoding 传，这里解码并去掉路径与扩展名。
 * 只作为标题兜底，不参与存储路径，因此不保留任何目录分隔符。
 */
internal fun decodeFileName(raw: String): String? {
    val decoded = decodePercent(raw) ?: return null
    val base = decoded.substringAfterLast('/').substringAfterLast('\\')
    val withoutExtension = base.substringBeforeLast('.', base)
    val cleaned = buildString {
        for (ch in withoutExtension) {
            append(if (ch.code < 0x20 || ch.code == 0x7F) ' ' else ch)
        }
    }.trim()
    return cleaned.take(200).ifEmpty { null }
}

/** percent-decoding（UTF-8）：只处理 `%XX` 与 `+`，非法序列返回 null。 */
private fun decodePercent(value: String): String? {
    if ('%' !in value) return value.replace('+', ' ')
    val bytes = ArrayList<Byte>(value.length)
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        if (ch == '%') {
            if (i + 2 >= value.length) return null
            val hex = value.substring(i + 1, i + 3).toIntOrNull(16) ?: return null
            bytes += hex.toByte()
            i += 3
        } else {
            val code = if (ch == '+') ' ' else ch
            for (byte in code.toString().encodeToByteArray()) bytes += byte
            i++
        }
    }
    return bytes.toByteArray().decodeToString()
}

/** 允许的容器类型（含浏览器常见的通用/别名写法）；真正落库的 MIME 由服务端嗅探决定。 */
private val ACCEPTED_UPLOAD_TYPES: Set<ContentType> = setOf(
    ContentType.Application.OctetStream,
    ContentType.parse("audio/mpeg"),
    ContentType.parse("audio/mp3"),
    ContentType.parse("audio/flac"),
    ContentType.parse("audio/x-flac"),
    ContentType.parse("audio/mp4"),
    ContentType.parse("audio/x-m4a"),
    ContentType.parse("audio/m4a"),
    ContentType.parse("audio/wav"),
    ContentType.parse("audio/x-wav"),
    ContentType.parse("audio/wave"),
    ContentType.parse("video/mp4"),
)
const val UPLOAD_TIMEOUT_MILLIS: Long = 10L * 60L * 1000L
const val MEDIA_HEALTH_PATH = "/api/v1/media/health"

fun Application.uploadModule(
    service: TransferService,
    authenticate: suspend (String) -> String,
    writer: ObjectWriter,
    quotas: QuotaRepository,
    nowMillis: () -> Long,
    today: () -> String,
    newId: () -> String,
    maxUploadBytes: Long = MAX_UPLOAD_BYTES,
    uploadTimeoutMillis: Long = UPLOAD_TIMEOUT_MILLIS,
    mediaNode: MediaNode? = null,
    nodes: MediaNodeRegistry? = null,
    loadMeter: MediaLoadMeter? = null,
    corsOrigin: String? = null,
    requireParsedMetadata: Boolean = true,
    readTags: (suspend (String) -> com.zxhhyj.starmusic.library.ProbedAudio?)? = null,
) {
    installApiPlugins()
    val activeUploads = Semaphore(MEDIA_MAX_ACTIVE_UPLOADS)
    val uploadTicketPattern = Regex("[A-Za-z0-9_-]{43}")
    suspend fun handleUpload(call: ApplicationCall, direct: Boolean) {
        val legacyUser = if (!direct) call.requireUser(authenticate) else null
        val ticket = if (direct) {
            if (!call.allowMediaOrigin(corsOrigin)) {
                call.respond(HttpStatusCode.Forbidden, ErrorResponse("origin not allowed"))
                return
            }
            val authorization = call.request.headers[HttpHeaders.Authorization].orEmpty()
            val raw = authorization.removePrefix("Bearer ")
            if (mediaNode == null || nodes == null || authorization == raw || !uploadTicketPattern.matches(raw)) {
                throw AuthError.InvalidSession
            }
            raw
        } else null
        val length = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (length == null) {
            call.respond(HttpStatusCode.LengthRequired, ErrorResponse("Content-Length required"))
            return
        }
        if (length <= 0L) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("upload must not be empty"))
            return
        }
        if (length > maxUploadBytes) {
            call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("upload exceeds maximum file size"))
            return
        }
        // 客户端声明的类型只做粗筛；真实格式由服务端按字节判定，落库用判定结果。
        // 客户端带来的原始文件名：文件没有标题标签时用它兜底。
        val fallbackTitle = call.request.headers["X-Star-Filename"]?.let(::decodeFileName)
        val declared = call.request.contentType().withoutParameters()
        if (declared !in ACCEPTED_UPLOAD_TYPES) {
            call.respond(
                HttpStatusCode.UnsupportedMediaType,
                ErrorResponse("supported media with metadata: mp3, flac, m4a, wav, mp4 (MV)"),
            )
            return
        }
        if (!activeUploads.tryAcquire()) {
            if (call.guard != null) throw Limited(10, true)
            call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("upload service busy"))
            return
        }
        var receivedBytes = 0L
        var uploadUser: String? = null
        try {
            val userId = legacyUser ?: nodes!!.claimUploadGrant(mediaNode!!.id, length, uploadTicketDigest(ticket!!))
                ?: throw AuthError.InvalidSession
            call.protect(userId, TransferKind.UPLOAD) {
                uploadUser = userId
                loadMeter?.uploadStarted()
                val track = withTimeout(uploadTimeoutMillis) {
                    service.relayUpload(
                        userId = userId,
                        sizeBytes = length,
                        now = nowMillis(),
                        newId = newId,
                        writeObject = { upload ->
                            writer.put(upload.objectKey, upload.sizeBytes, call.receiveChannel()) { count ->
                                receivedBytes += count
                                loadMeter?.received(count)
                            }
                        },
                        deleteObject = writer::delete,
                        readTags = { upload -> readTags?.invoke(upload.objectKey) },
                        fallbackTitle = fallbackTitle,
                        declaredMime = declared.toString(),
                        requireParsedMetadata = requireParsedMetadata,
                        writeCover = { upload, tags ->
                            val cover = tags.coverBytes ?: return@relayUpload null
                            val key = upload.objectKey + ".cover"
                            writer.put(
                                key,
                                cover.size.toLong(),
                                io.ktor.utils.io.ByteReadChannel(cover),
                                contentType = tags.coverMime ?: "image/jpeg",
                            )
                            key
                        },
                    )
                }
                call.respond(HttpStatusCode.Created, track.toDto())
            }
        } catch (_: TimeoutCancellationException) {
            call.respond(HttpStatusCode.RequestTimeout, ErrorResponse("upload timed out"))
        } catch (_: ObjectWriteSizeMismatch) {
            call.respond(HttpStatusCode.BadRequest, ErrorResponse("upload size mismatch"))
        } catch (_: ObjectWriteFailed) {
            call.respond(HttpStatusCode.BadGateway, ErrorResponse("unable to store upload"))
        } finally {
            activeUploads.release()
            if (uploadUser != null) loadMeter?.uploadFinished()
            uploadUser?.let { userId ->
                if (receivedBytes > 0L) withContext(NonCancellable) {
                    try {
                        if (withTimeoutOrNull(5_000L) { quotas.recordUsage(userId, today(), 0L, receivedBytes); true } == null) {
                            println("[upload] timed out recording incoming traffic")
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        println("[upload] unable to record incoming traffic")
                    }
                }
            }
        }
    }
    routing {
        post(StarMusicApiPaths.UPLOADS) { handleUpload(call, false) }
        post(StarMusicApiPaths.MEDIA_UPLOAD) { handleUpload(call, true) }
        options(StarMusicApiPaths.MEDIA_UPLOAD) {
            // Web 上传带 `X-Star-Filename`（浏览器 percent-encoding 后的原文件名），
            // 预检必须放行，否则同域/跨域上传都会在 OPTIONS 阶段被 403 挡掉。
            call.mediaPreflight(corsOrigin, "POST", setOf("authorization", "content-type", "x-star-filename"))
        }
        get(MEDIA_HEALTH_PATH) {
            if (mediaNode == null) call.respond(HttpStatusCode.ServiceUnavailable)
            else call.respondText(mediaNode.id)
        }
    }
}
