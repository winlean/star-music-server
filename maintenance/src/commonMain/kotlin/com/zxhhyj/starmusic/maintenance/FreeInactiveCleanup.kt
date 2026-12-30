package com.zxhhyj.starmusic.maintenance

import kotlin.coroutines.cancellation.CancellationException

/**
 * 免费层长期未活跃存储清理策略。
 *
 * 默认周期：
 * - 连续 150 天未活跃：发送第 1 封提醒邮件（提前 30 天）
 * - 连续 173 天未活跃（且距首次提醒 ≥ 7 天）：发送第 2 封最终提醒（提前 7 天）
 * - 连续 180 天未活跃（且距最终提醒 ≥ 7 天）：释放 COS 音频对象与曲目行，保留账号与歌单记录
 *
 * 任何曾经付过费的用户（包括订阅已过期降回免费版）都不会进入候选列表。
 */
data class FreeInactivePolicy(
    val warn30dMillis: Long = 150L * MILLIS_PER_DAY,
    val warn7dMillis: Long = 173L * MILLIS_PER_DAY,
    val releaseMillis: Long = 180L * MILLIS_PER_DAY,
    /** 两次提醒之间至少间隔 7 天，防止历史久远账号同一天连发两封邮件。 */
    val minGapAfter30dMillis: Long = 7L * MILLIS_PER_DAY,
    /** 最终提醒后至少等待 7 天才允许真正释放存储，确保用户永远有最后 7 天救回窗口。 */
    val minGapAfter7dMillis: Long = 7L * MILLIS_PER_DAY,
    val batchSize: Int = 100,
) {
    init {
        require(warn30dMillis > 0 && warn7dMillis > warn30dMillis && releaseMillis > warn7dMillis) {
            "thresholds must be strictly increasing: warn30d < warn7d < release"
        }
        require(minGapAfter30dMillis >= 0 && minGapAfter7dMillis >= 0 && batchSize > 0) {
            "gaps must be non-negative and batchSize must be positive"
        }
    }

    companion object {
        const val MILLIS_PER_DAY: Long = 24L * 60 * 60 * 1000
    }
}

enum class FreeCleanupReminderKind(val templateCode: String, val daysRemaining: Int) {
    DAYS_30("free_inactive_30d", 30),
    DAYS_7("free_inactive_7d", 7),
}

/** 一个满足“从未付费 + 当前有占用 + 达到首次提醒阈值”的免费账号候选。 */
data class FreeInactiveCandidate(
    val userId: String,
    val email: String,
    val lastActiveAt: Long,
    val usedBytes: Long,
    val trackCount: Int,
    val activityAnchorAt: Long? = null,
    val notice30dSentAt: Long? = null,
    val notice7dSentAt: Long? = null,
)

data class FreeInactiveReport(
    val resetReactivated: Int = 0,
    val examined: Int = 0,
    val reminders30dSent: Int = 0,
    val reminders7dSent: Int = 0,
    val reminderFailures: Int = 0,
    val usersReleased: Int = 0,
    val tracksReleased: Int = 0,
    val objectsDeleted: Int = 0,
    val objectsFailed: Int = 0,
) {
    val nothingToDo: Boolean
        get() = resetReactivated == 0 &&
            reminders30dSent == 0 &&
            reminders7dSent == 0 &&
            reminderFailures == 0 &&
            usersReleased == 0 &&
            tracksReleased == 0 &&
            objectsFailed == 0
}

/** 发送免费存储到期提醒邮件；抛出异常时视为发送失败，绝不推进状态机。 */
interface FreeInactiveNotifier {
    suspend fun sendReminder(
        email: String,
        kind: FreeCleanupReminderKind,
        usedBytes: Long,
        trackCount: Int,
    )
}

interface FreeInactiveRepository {
    /**
     * 清理已重新活跃、已付费、或已无存储占用的通知状态行，
     * 这样用户重新活跃后如果未来再次沉睡 150 天，仍会完整走一遍 30 天 / 7 天提醒。
     */
    suspend fun resetReactivated(now: Long, inactiveThresholdMillis: Long): Int

    /**
     * 查询从未付费、当前无在途上传（pending_bytes = 0）、有未删除曲目且有主邮箱、
     * 且最近活跃时间 <= [inactiveBefore] 的免费账号候选。
     */
    suspend fun candidates(inactiveBefore: Long, now: Long, limit: Int): List<FreeInactiveCandidate>

    suspend fun markNotice30dSent(userId: String, activityAnchorAt: Long, sentAt: Long)

    suspend fun markNotice7dSent(userId: String, activityAnchorAt: Long, sentAt: Long)

    /** 释放前再次读取该用户当前所有未删除曲目及其全部对象 key。 */
    suspend fun userActiveTracks(userId: String): List<PurgedTrack>

    /**
     * 释放前二次核验用户仍满足“免费且未重新活跃且无在途上传”，避免窗口期误删。
     */
    suspend fun isStillEligibleForRelease(userId: String, inactiveBefore: Long, now: Long): Boolean

    /**
     * 仅在对应 COS 对象确认删除后调用：删除已确认释放的曲目行并重算 used_bytes；
     * 若 [fullyReleased] 为 true，记录 released_at（账号、歌单及歌单快照保持不变）。
     */
    suspend fun releaseUserTracks(
        userId: String,
        trackIds: List<String>,
        releasedAt: Long,
        fullyReleased: Boolean,
    ): Int
}

/**
 * 免费层长期未活跃存储清理服务：150 天提醒 → 173 天最终提醒 → 180 天释放 COS 对象。
 *
 * 两条铁律：
 * 1. 未成功发完 30 天和 7 天两封提醒邮件、且最终提醒未满 7 天，绝不删除任何文件。
 * 2. 先确认 COS 对象删除成功，再删除数据库曲目行并更新 used_bytes；失败则保留行待下轮重试。
 */
class FreeInactiveCleanupService(
    private val repository: FreeInactiveRepository,
    private val storage: ObjectStorage,
    private val notifier: FreeInactiveNotifier,
    private val policy: FreeInactivePolicy = FreeInactivePolicy(),
    private val log: (String) -> Unit = ::println,
) {

    suspend fun sweep(now: Long): FreeInactiveReport {
        val reset = repository.resetReactivated(now, policy.warn30dMillis)
        val inactiveBefore = now - policy.warn30dMillis
        val candidates = repository.candidates(inactiveBefore, now, policy.batchSize)
        if (candidates.isEmpty()) return FreeInactiveReport(resetReactivated = reset)

        var reminders30d = 0
        var reminders7d = 0
        var reminderFailures = 0
        var usersReleased = 0
        var tracksReleased = 0
        var objectsDeleted = 0
        var objectsFailed = 0

        for (candidate in candidates) {
            val inactiveDuration = now - candidate.lastActiveAt
            if (inactiveDuration < policy.warn30dMillis) continue

            // 若用户曾在通知后短暂活跃但又重新超过阈值，旧通知锚点已失效，重新从第 1 封提醒开始。
            val anchorValid = candidate.activityAnchorAt == candidate.lastActiveAt
            val sent30d = if (anchorValid) candidate.notice30dSentAt else null
            val sent7d = if (anchorValid) candidate.notice7dSentAt else null

            when {
                sent30d == null -> {
                    val sent = try {
                        notifier.sendReminder(
                            email = candidate.email,
                            kind = FreeCleanupReminderKind.DAYS_30,
                            usedBytes = candidate.usedBytes,
                            trackCount = candidate.trackCount,
                        )
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("[worker] 免费存储 30 天提醒发送失败 user=${candidate.userId}: ${e.message}")
                        false
                    }
                    if (sent) {
                        repository.markNotice30dSent(candidate.userId, candidate.lastActiveAt, now)
                        reminders30d++
                    } else {
                        reminderFailures++
                    }
                }

                sent7d == null -> {
                    val readyFor7d = inactiveDuration >= policy.warn7dMillis &&
                        now - sent30d >= policy.minGapAfter30dMillis
                    if (!readyFor7d) continue
                    val sent = try {
                        notifier.sendReminder(
                            email = candidate.email,
                            kind = FreeCleanupReminderKind.DAYS_7,
                            usedBytes = candidate.usedBytes,
                            trackCount = candidate.trackCount,
                        )
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log("[worker] 免费存储 7 天提醒发送失败 user=${candidate.userId}: ${e.message}")
                        false
                    }
                    if (sent) {
                        repository.markNotice7dSent(candidate.userId, candidate.lastActiveAt, now)
                        reminders7d++
                    } else {
                        reminderFailures++
                    }
                }

                else -> {
                    val readyForRelease = inactiveDuration >= policy.releaseMillis &&
                        now - sent7d >= policy.minGapAfter7dMillis
                    if (!readyForRelease) continue

                    val releaseCutoff = now - policy.releaseMillis
                    if (!repository.isStillEligibleForRelease(candidate.userId, releaseCutoff, now)) continue

                    val tracks = repository.userActiveTracks(candidate.userId)
                    if (tracks.isEmpty()) continue

                    val allKeys = tracks.flatMap { it.objectKeys }.distinct()
                    val failedKeys = storage.delete(allKeys)
                    val deletable = tracks.filter { track -> track.objectKeys.none { it in failedKeys } }
                    val fullyReleased = deletable.size == tracks.size && failedKeys.isEmpty()

                    objectsDeleted += allKeys.size - failedKeys.size
                    objectsFailed += failedKeys.size

                    if (deletable.isNotEmpty()) {
                        val releasedRows = repository.releaseUserTracks(
                            userId = candidate.userId,
                            trackIds = deletable.map { it.id },
                            releasedAt = now,
                            fullyReleased = fullyReleased,
                        )
                        tracksReleased += releasedRows
                        if (fullyReleased) usersReleased++
                    }
                }
            }
        }

        return FreeInactiveReport(
            resetReactivated = reset,
            examined = candidates.size,
            reminders30dSent = reminders30d,
            reminders7dSent = reminders7d,
            reminderFailures = reminderFailures,
            usersReleased = usersReleased,
            tracksReleased = tracksReleased,
            objectsDeleted = objectsDeleted,
            objectsFailed = objectsFailed,
        )
    }
}

/** 内存实现：供单元测试验证 150d / 173d / 180d 全状态机与保护红线。 */
class InMemoryFreeInactiveRepository : FreeInactiveRepository {
    data class UserState(
        val userId: String,
        val email: String?,
        var lastActiveAt: Long,
        var usedBytes: Long,
        var pendingBytes: Long = 0L,
        var everPaid: Boolean = false,
        var activePaid: Boolean = false,
        val tracks: MutableList<PurgedTrack> = mutableListOf(),
    )

    data class NoticeRow(
        val activityAnchorAt: Long,
        val notice30dSentAt: Long? = null,
        val notice7dSentAt: Long? = null,
        val releasedAt: Long? = null,
    )

    private val users = mutableMapOf<String, UserState>()
    private val notices = mutableMapOf<String, NoticeRow>()

    fun putUser(state: UserState) {
        users[state.userId] = state
    }

    fun userOf(userId: String): UserState = requireNotNull(users[userId])
    fun noticeOf(userId: String): NoticeRow? = notices[userId]

    private fun eligible(user: UserState, inactiveBefore: Long): Boolean =
        !user.everPaid &&
            !user.activePaid &&
            user.pendingBytes == 0L &&
            user.usedBytes > 0L &&
            user.tracks.isNotEmpty() &&
            !user.email.isNullOrBlank() &&
            user.lastActiveAt <= inactiveBefore

    override suspend fun resetReactivated(now: Long, inactiveThresholdMillis: Long): Int {
        val cutoff = now - inactiveThresholdMillis
        var removed = 0
        val iterator = notices.entries.iterator()
        while (iterator.hasNext()) {
            val (uid, notice) = iterator.next()
            val user = users[uid]
            if (notice.releasedAt != null) continue
            val shouldReset = user == null ||
                user.everPaid ||
                user.activePaid ||
                user.lastActiveAt > cutoff ||
                user.lastActiveAt > notice.activityAnchorAt ||
                user.tracks.isEmpty()
            if (shouldReset) {
                iterator.remove()
                removed++
            }
        }
        return removed
    }

    override suspend fun candidates(inactiveBefore: Long, now: Long, limit: Int): List<FreeInactiveCandidate> =
        users.values
            .filter { eligible(it, inactiveBefore) }
            .sortedBy { it.lastActiveAt }
            .take(limit)
            .map { user ->
                val notice = notices[user.userId]
                FreeInactiveCandidate(
                    userId = user.userId,
                    email = requireNotNull(user.email),
                    lastActiveAt = user.lastActiveAt,
                    usedBytes = user.usedBytes,
                    trackCount = user.tracks.size,
                    activityAnchorAt = notice?.activityAnchorAt,
                    notice30dSentAt = notice?.notice30dSentAt,
                    notice7dSentAt = notice?.notice7dSentAt,
                )
            }

    override suspend fun markNotice30dSent(userId: String, activityAnchorAt: Long, sentAt: Long) {
        notices[userId] = NoticeRow(activityAnchorAt = activityAnchorAt, notice30dSentAt = sentAt)
    }

    override suspend fun markNotice7dSent(userId: String, activityAnchorAt: Long, sentAt: Long) {
        val existing = notices[userId]
        notices[userId] = NoticeRow(
            activityAnchorAt = activityAnchorAt,
            notice30dSentAt = existing?.notice30dSentAt ?: sentAt,
            notice7dSentAt = sentAt,
        )
    }

    override suspend fun userActiveTracks(userId: String): List<PurgedTrack> =
        users[userId]?.tracks?.toList().orEmpty()

    override suspend fun isStillEligibleForRelease(userId: String, inactiveBefore: Long, now: Long): Boolean =
        users[userId]?.let { eligible(it, inactiveBefore) } == true

    override suspend fun releaseUserTracks(
        userId: String,
        trackIds: List<String>,
        releasedAt: Long,
        fullyReleased: Boolean,
    ): Int {
        val user = users[userId] ?: return 0
        val idSet = trackIds.toSet()
        val before = user.tracks.size
        user.tracks.removeAll { it.id in idSet }
        val removed = before - user.tracks.size
        if (user.tracks.isEmpty()) user.usedBytes = 0L
        if (fullyReleased) {
            val prev = notices[userId]
            notices[userId] = NoticeRow(
                activityAnchorAt = prev?.activityAnchorAt ?: user.lastActiveAt,
                notice30dSentAt = prev?.notice30dSentAt,
                notice7dSentAt = prev?.notice7dSentAt,
                releasedAt = releasedAt,
            )
        }
        return removed
    }
}
