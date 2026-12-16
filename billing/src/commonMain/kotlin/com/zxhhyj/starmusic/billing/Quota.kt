package com.zxhhyj.starmusic.billing

data class QuotaSnapshot(
    val totalBytes: Long,
    val usedBytes: Long,
    val pendingBytes: Long,
) {
    val committedBytes: Long get() = usedBytes + pendingBytes
    val availableBytes: Long get() = (totalBytes - committedBytes).coerceAtLeast(0)
}

sealed interface Reservation {
    data object Ok : Reservation
    data object OverQuota : Reservation
    data object TooLarge : Reservation
    data object NoSuchUser : Reservation
}

/**
 * 配额存储。生产实现必须是**原子**的：
 *
 * ```sql
 * UPDATE t_user
 *    SET pending_bytes = pending_bytes + :n
 *  WHERE id = :id
 *    AND used_bytes + pending_bytes + :n <= quota_bytes
 * ```
 *
 * 用一条带条件的 UPDATE 判断受影响行数，而不是先查再写——否则并发上传会把配额超卖。
 */
interface QuotaStore {
    suspend fun snapshot(userId: String): QuotaSnapshot?

    /** 原子预占；返回 false 表示额度不足。 */
    suspend fun tryReserve(userId: String, bytes: Long): Boolean

    /** 取消/超时，退回预占。 */
    suspend fun release(userId: String, bytes: Long)

    /**
     * 上传完成：把预占转成实占。
     * 返回 false 表示真实大小超出了预占 + 剩余额度（客户端撒谎），调用方应删对象并回滚。
     */
    suspend fun commit(userId: String, reservedBytes: Long, actualBytes: Long): Boolean
}

/**
 * 配额用例。所有上传路径都必须先经过 [reserve]，否则并发能直接打穿配额。
 */
class QuotaService(
    private val store: QuotaStore,
    private val maxFileBytes: Long = 200L * 1024 * 1024,
) {

    suspend fun reserve(userId: String, sizeBytes: Long): Reservation {
        if (sizeBytes <= 0L || sizeBytes > maxFileBytes) return Reservation.TooLarge
        val snapshot = store.snapshot(userId) ?: return Reservation.NoSuchUser
        if (snapshot.availableBytes < sizeBytes) return Reservation.OverQuota
        return if (store.tryReserve(userId, sizeBytes)) Reservation.Ok else Reservation.OverQuota
    }

    suspend fun cancel(userId: String, reservedBytes: Long) = store.release(userId, reservedBytes)

    suspend fun complete(userId: String, reservedBytes: Long, actualBytes: Long): Boolean =
        store.commit(userId, reservedBytes, actualBytes)

    suspend fun snapshot(userId: String): QuotaSnapshot? = store.snapshot(userId)
}

/** 内存实现：单元测试与本地开发用。 */
class InMemoryQuotaStore(
    private val quotas: MutableMap<String, QuotaSnapshot> = mutableMapOf(),
) : QuotaStore {

    fun set(userId: String, totalBytes: Long, usedBytes: Long = 0, pendingBytes: Long = 0) {
        quotas[userId] = QuotaSnapshot(totalBytes, usedBytes, pendingBytes)
    }

    override suspend fun snapshot(userId: String): QuotaSnapshot? = quotas[userId]

    override suspend fun tryReserve(userId: String, bytes: Long): Boolean {
        val current = quotas[userId] ?: return false
        if (current.availableBytes < bytes) return false
        quotas[userId] = current.copy(pendingBytes = current.pendingBytes + bytes)
        return true
    }

    override suspend fun release(userId: String, bytes: Long) {
        val current = quotas[userId] ?: return
        quotas[userId] = current.copy(
            pendingBytes = (current.pendingBytes - bytes).coerceAtLeast(0)
        )
    }

    override suspend fun commit(userId: String, reservedBytes: Long, actualBytes: Long): Boolean {
        val current = quotas[userId] ?: return false
        val pendingAfter = (current.pendingBytes - reservedBytes).coerceAtLeast(0)
        val usedAfter = current.usedBytes + actualBytes
        if (usedAfter + pendingAfter > current.totalBytes) return false
        quotas[userId] = current.copy(pendingBytes = pendingAfter, usedBytes = usedAfter)
        return true
    }
}
