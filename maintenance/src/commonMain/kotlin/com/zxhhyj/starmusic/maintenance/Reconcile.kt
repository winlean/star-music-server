package com.zxhhyj.starmusic.maintenance

/** 对象存储里实际存在的一个对象。 */
data class StoredObject(val key: String, val sizeBytes: Long)

/**
 * 对象列举。只为**存储对账**存在：拿对象存储的真相去修正 `t_user.used_bytes`。
 *
 * 与 [ObjectStorage] 分开是有意的——删除是必须的能力，列举只是对账能力，
 * 开发环境可以只实现前者（[LoggingObjectLister] 会直接报"没有对象"）。
 */
interface ObjectLister {
    /** 列出 [prefix] 下的全部对象，自动翻页。 */
    suspend fun list(prefix: String): List<StoredObject>
}

/**
 * 未配置对象存储时的兜底：**直接失败**，绝不返回空列表。
 *
 * 空列表会被对账当成"对象都不存在"，把用户 `used_bytes` 归零；这是真实发生过的数据事故。
 */
class LoggingObjectLister(private val log: (String) -> Unit = ::println) : ObjectLister {
    override suspend fun list(prefix: String): List<StoredObject> {
        log("[storage] 对象存储未配置：拒绝列举（prefix=$prefix）")
        throw IllegalStateException("object storage is not configured; reconcile must not run")
    }
}

/** 一次对账的结果。 */
data class ReconcileReport(
    val usersExamined: Int,
    val usersCorrected: Int,
    val bytesBefore: Long,
    val bytesAfter: Long,
) {
    val nothingToDo: Boolean get() = usersExamined == 0
    val deltaBytes: Long get() = bytesAfter - bytesBefore
}

/**
 * 存储对账。
 *
 * 为什么必须做：`used_bytes` 是 upsert/delete 路径一点点加出来的，客户端崩溃、
 * 断点续传失败、重复 complete、worker 删对象失败都会让它漂移；而配额是收费依据。
 * 对账把每条记录拽回"对象存储里实际有多少字节"这个唯一事实。
 *
 * **只修正存储字节，不碰流量**：播放/下载走本服务反代，字节是边转发边数的，本身就是准的。
 */
class ReconcileService(
    private val repository: MaintenanceRepository,
    private val lister: ObjectLister,
    private val pageSize: Int = 200,
) {

    /** 逐页遍历所有用户。单实例 worker 每小时/每天跑一次即可。 */
    suspend fun reconcileAll(): ReconcileReport {
        var examined = 0
        var corrected = 0
        var before = 0L
        var after = 0L
        var cursor: String? = null
        while (true) {
            val page = repository.userIdsPage(cursor, pageSize)
            if (page.isEmpty()) break
            for (userId in page) {
                val result = reconcileUser(userId) ?: continue
                examined++
                before += result.first
                after += result.second
                if (result.first != result.second) corrected++
            }
            if (page.size < pageSize) break
            cursor = page.last()
        }
        return ReconcileReport(examined, corrected, before, after)
    }

    /**
     * 对单个用户对账。返回 `(修正前, 修正后)`；用户不存在时返回 null。
     */
    suspend fun reconcileUser(userId: String): Pair<Long, Long>? {
        val snapshot = repository.usageSnapshot(userId) ?: return null
        // 封面是服务端生成的附属对象，上传时没有计入 used_bytes；对账也必须排除，
        // 否则每次对账都会凭空空出一截用量。
        val actual = lister.list(prefixOf(userId))
            .filterNot { it.key.endsWith(COVER_SUFFIX) }
            .sumOf { it.sizeBytes }
        if (!repository.setUsedBytes(userId, snapshot, actual)) return null
        return snapshot.usedBytes to actual
    }

    companion object {
        /** 封面对象的后缀，与上传时 `objectKey + ".cover"` 一致。 */
        const val COVER_SUFFIX: String = ".cover"

        /** 对象 key 的前缀约定，与 `TransferService.presignUpload` 里的 `u/{userId}/{id}` 一致。 */
        fun prefixOf(userId: String): String = "u/$userId/"
    }
}
