package com.zxhhyj.starmusic.library

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 服务端内部上传占位，客户端不持有对象存储地址。 */
data class Upload(
    val id: String,
    val userId: String,
    val objectKey: String,
    val sizeBytes: Long,
    val expiresAt: Long,
    val createdAt: Long,
)

interface UploadRepository {
    /** 全局容量判断、用户预占和插入记录必须在同一事务。 */
    suspend fun reserve(upload: Upload, allowOverQuota: Boolean, totalCapacityBytes: Long)

    /** 仅 pending 且未过期时，原子创建曲目、结算配额并标记 done。 */
    suspend fun complete(upload: Upload, track: Track, now: Long): Boolean

    /** 封面写入后立即登记 key，Worker 才能在客户端补偿失败时仍找到并回收它。 */
    suspend fun attachCover(upload: Upload, coverKey: String): Boolean

    /** 仅 pending 能转 cancelled；先抢占清理资格，之后才允许删除对象。 */
    suspend fun cancel(upload: Upload): Boolean

    /** 对象确认删除后，原子删除 cancelled 行并释放一次预占。 */
    suspend fun releaseCancelled(upload: Upload): Boolean
}

interface ObjectCatalog {
    /** 对象存在时返回字节数，不存在返回 null。 */
    suspend fun stat(objectKey: String): Long?
}

sealed class TransferError(message: String) : Exception(message) {
    data object QuotaExceeded : TransferError("quota exceeded")
    data object CapacityExhausted : TransferError("storage capacity exhausted")
    data object UploadNotFound : TransferError("upload not found")
    data object ObjectMissing : TransferError("object missing")
    data object SizeMismatch : TransferError("size mismatch")
    data object UnsupportedAudio : TransferError("audio format or metadata could not be parsed")
    data class StreamDenied(val reason: String) : TransferError("stream denied: $reason")
    data class DownloadDenied(val reason: String) : TransferError("download denied: $reason")
}

class InMemoryUploadRepository(
    private val tracks: TrackRepository,
    private val quotas: QuotaRepository,
) : UploadRepository {
    private val mutex = Mutex()
    private val uploads = mutableMapOf<String, Upload>()
    private val cancelled = mutableSetOf<String>()
    private val done = mutableSetOf<String>()
    private val covers = mutableMapOf<String, String>()

    fun coverKeyOf(id: String): String? = covers[id]

    override suspend fun attachCover(upload: Upload, coverKey: String): Boolean = mutex.withLock {
        if (uploads[upload.id] != upload) return@withLock false
        covers[upload.id] = coverKey
        true
    }

    override suspend fun reserve(upload: Upload, allowOverQuota: Boolean, totalCapacityBytes: Long) = mutex.withLock {
        check(upload.id !in uploads && upload.id !in done)
        val committed = quotas.totalCommittedBytes()
        if (committed > totalCapacityBytes || upload.sizeBytes > totalCapacityBytes - committed) {
            throw TransferError.CapacityExhausted
        }
        if (!quotas.reserve(upload.userId, upload.sizeBytes, allowOverQuota)) throw TransferError.QuotaExceeded
        uploads[upload.id] = upload
    }

    override suspend fun complete(upload: Upload, track: Track, now: Long): Boolean = mutex.withLock {
        if (uploads[upload.id] != upload || upload.id in cancelled || upload.expiresAt <= now) return@withLock false
        tracks.insert(track)
        quotas.commitPending(upload.userId, upload.sizeBytes)
        uploads.remove(upload.id)
        covers.remove(upload.id)
        done.add(upload.id)
        true
    }

    override suspend fun cancel(upload: Upload): Boolean = mutex.withLock {
        uploads[upload.id] == upload && cancelled.add(upload.id)
    }

    override suspend fun releaseCancelled(upload: Upload): Boolean = mutex.withLock {
        if (uploads[upload.id] != upload || upload.id !in cancelled) return@withLock false
        quotas.releasePending(upload.userId, upload.sizeBytes)
        cancelled.remove(upload.id)
        covers.remove(upload.id)
        uploads.remove(upload.id)
        true
    }

    fun count(): Int = uploads.size
}
