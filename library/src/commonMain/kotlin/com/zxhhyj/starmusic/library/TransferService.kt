package com.zxhhyj.starmusic.library

import com.zxhhyj.starmusic.billing.AccessDecision
import com.zxhhyj.starmusic.billing.Entitlements
import com.zxhhyj.starmusic.billing.StreamDecision
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.cancellation.CancellationException

/**
 * 上传与播放。
 *
 * 三条不变量：
 * 1. **配额预占必须是带条件的单条 UPDATE**——并发上传不能超卖；
 * 2. 上传完成后 pending 转 used，取消或失败必须 release，否则配额会永久泄漏；
 * 3. 能不能播、播多高码率、能不能下，只由 [Entitlements] 回答，路由不许自己判断。
 */
/** 一次取流下发：地址与票据真实过期时间。 */
data class PlaybackDelivery(val url: String, val expiresAtMillis: Long)

class TransferService(
    private val tracks: TrackRepository,
    private val uploads: UploadRepository,
    private val quotas: QuotaRepository,
    private val plans: PlanRepository,
    private val catalog: ObjectCatalog,
    private val delivery: DeliveryUrlFactory,
    private val entitlements: suspend () -> Entitlements = { Entitlements() },
    private val uploadTtlSeconds: Long = 15 * 60,
    private val playTtlSeconds: Long = 20 * 60,
    /** 票据过期时间需要"现在"，领域层不读系统时钟。 */
    private val nowMillis: () -> Long = { 0L },
    /**
     * 对象存储的**总容量**（字节）。单个用户的额度再小，也挡不住很多人各用一点把桶填满。
     * 默认 `Long.MAX_VALUE` 表示不设上限（测试与离线场景）。
     */
    private val totalCapacityBytes: Long = Long.MAX_VALUE,
    /**
     * 孤儿对象登记：清理路径删除失败时把 key 交给调用方落库，worker 才能最终回收。
     * 默认不登记（测试 / 离线场景）。
     */
    private val orphanObject: suspend (key: String, userId: String, reason: String) -> Unit = { _, _, _ -> },
) {

    // 配额预占与上传落库提交需要在数据库超时边界内保持原子性，避免中断后遗留孤儿预占或已写对象未入库。
    @Suppress("level:nonCancellableCleanup")
    suspend fun relayUpload(
        userId: String,
        sizeBytes: Long,
        now: Long,
        newId: () -> String,
        writeObject: suspend (Upload) -> Unit,
        deleteObject: suspend (String) -> Boolean,
        readTags: suspend (Upload) -> ProbedAudio? = { null },
        /** 客户端带来的原始文件名；文件没有标题标签时用它兜底，避免列表里出现「未知」。 */
        fallbackTitle: String? = null,
        /** 客户端声明的容器；video/mp4 时按 MV 入库。 */
        declaredMime: String? = null,
        /** 严格模式：嗅探失败或没有可用的标题标签时拒绝入库。 */
        requireParsedMetadata: Boolean = false,
        writeCover: suspend (Upload, AudioTags) -> String? = { _, _ -> null },
    ): Track {
        require(sizeBytes > 0) { "sizeBytes must be positive" }
        val inGrace = plans.subscription(userId)?.let { it.graceUntil > now } ?: false
        val id = newId()
        val upload = Upload(id, userId, "u/$userId/$id", sizeBytes, now + uploadTtlSeconds * 1000, now)
        var reserved = false
        // 封面可能先于曲目落库；提交失败时它不能变成无人引用的孤儿对象。
        var writtenCoverKey: String? = null
        try {
            withContext(NonCancellable) {
                withTimeout(DB_TIMEOUT_MILLIS) {
                    uploads.reserve(upload, inGrace, totalCapacityBytes)
                    reserved = true
                }
            }
            currentCoroutineContext().ensureActive()
            writeObject(upload)
            val actualSize = catalog.stat(upload.objectKey) ?: throw TransferError.ObjectMissing
            if (actualSize != upload.sizeBytes) throw TransferError.SizeMismatch

            val completedAt = maxOf(now, nowMillis())
            // 格式与标签解析只在对象写好之后做，失败绝不影响已经成功的上传。
            val probed = try {
                readTags(upload)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val tags = probed?.tags
            val isMv = declaredMime?.substringBefore(';')?.trim().equals(AudioFormat.MV.mime, ignoreCase = true)
            val effectiveFormat = if (isMv) AudioFormat.MV else probed?.format
            if (requireParsedMetadata) {
                if (probed == null || effectiveFormat == null) throw TransferError.UnsupportedAudio
                if (!isMv && tags?.title.isNullOrBlank()) throw TransferError.UnsupportedAudio
            }
            // 封面单独存一个对象；存不进去也只是少张图，不能影响已经成功的上传。
            val coverKey = if (tags?.coverBytes != null) {
                try {
                    writeCover(upload, tags)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            } else null
            writtenCoverKey = coverKey
            if (coverKey != null) {
                // 先登记封面 key，后续提交/清理即使都失败，Worker 仍能从 cancelled 行兜底回收。
                if (!uploads.attachCover(upload, coverKey)) throw TransferError.UploadNotFound
            }
            val track = Track(
                id = id,
                userId = userId,
                objectKey = upload.objectKey,
                title = tags?.title ?: fallbackTitle,
                artist = tags?.artist,
                album = tags?.album,
                durationMs = tags?.durationMs?.toInt(),
                sizeBytes = actualSize,
                mime = effectiveFormat?.mime ?: AudioFormat.MP3.mime,
                createdAt = completedAt,
                coverKey = coverKey,
                lyrics = tags?.lyrics,
            )
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                withTimeout(DB_TIMEOUT_MILLIS) {
                    if (!uploads.complete(upload, track, completedAt)) throw TransferError.UploadNotFound
                }
            }
            return track
        } catch (error: Throwable) {
            if (reserved) withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(CLEANUP_TIMEOUT_MILLIS) {
                        // 若 complete 已提交或 worker 已接管，不得再删除对象。
                        val cancelled = try {
                            uploads.cancel(upload)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (cancelError: Exception) {
                            error.addSuppressed(cancelError)
                            false
                        }
                        if (cancelled) {
                            suspend fun enqueueOrphan(key: String, reason: String): Boolean {
                                var lastError: Throwable? = null
                                repeat(GC_ENQUEUE_ATTEMPTS) {
                                    try {
                                        orphanObject(key, userId, reason)
                                        return true
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (enqueueError: Exception) {
                                        lastError = enqueueError
                                    }
                                }
                                lastError?.let { error.addSuppressed(it) }
                                return false
                            }
                            suspend fun deleteQuietly(key: String): Boolean = try {
                                deleteObject(key)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (deleteError: Exception) {
                                error.addSuppressed(deleteError)
                                false
                            }

                            // 原件与封面必须分别回收：原件删不掉既不能跳过封面，也不能静默丢失原件。
                            val originalDeleted = deleteQuietly(upload.objectKey)
                            if (!originalDeleted) {
                                enqueueOrphan(upload.objectKey, "original")
                            }

                            val coverKey = writtenCoverKey
                            var coverReclaimed = true
                            if (coverKey != null) {
                                val coverDeleted = deleteQuietly(coverKey)
                                coverReclaimed = coverDeleted || enqueueOrphan(coverKey, "cover")
                            }

                            // 只有对象已真正删除，或失败对象已可靠登记进 GC 队列，才释放预占。
                            // 原件删除失败时保留 cancelled 行，让 Worker 的超时清理再兜底一次。
                            if (originalDeleted && coverReclaimed) {
                                uploads.releaseCancelled(upload)
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (cleanupError: Exception) {
                    error.addSuppressed(cleanupError)
                }
            }
            throw error
        }
    }

    /** 播放：只给取流地址，不代理字节（字节由 `/api/v1/stream` 转发并计数）。 */
    suspend fun playUrl(
        userId: String,
        trackId: String,
        requestedKbps: Int,
        monthStartDay: String,
        deliveryUrls: DeliveryUrlFactory = delivery,
    ): String = playUrlWithExpiry(userId, trackId, requestedKbps, monthStartDay, deliveryUrls).url

    /** 与 [playUrl] 相同，但同时返回票据的真实过期时间，供客户端在播放中途判断续票。 */
    suspend fun playUrlWithExpiry(
        userId: String,
        trackId: String,
        requestedKbps: Int,
        monthStartDay: String,
        deliveryUrls: DeliveryUrlFactory = delivery,
    ): PlaybackDelivery {
        val track = tracks.find(userId, trackId) ?: throw LibraryError.TrackNotFound
        val (planCode, effective) = entitlementFor(userId)
        val usedTraffic = quotas.trafficSince(userId, monthStartDay)
        return when (val decision = effective.decideStream(planCode, requestedKbps, usedTraffic)) {
            // 注意：下发的是 decision.bitrateKbps（已被套餐压过），不是 requestedKbps。
            is StreamDecision.Allow -> deliverWithExpiry(track, DeliveryKind.PLAY, decision.bitrateKbps, deliveryUrls)
            is StreamDecision.Deny -> throw TransferError.StreamDenied(decision.reason.name)
        }
    }

    /**
     * 封面地址（已有 [Track] 时直接签发，避免曲目列表 / 搜索接口每首歌回表查一次库）。
     * 没有封面返回 null；封面不属于套餐能力，任何套餐都能拿到。
     */
    suspend fun coverUrl(track: Track): String? {
        if (track.coverKey == null) return null
        // 票据按天量化：同一天内生成的封面 URL 完全一致，客户端缓存才有意义。
        // 每张票有效期 24–48 小时，过期后 URL 换新，客户端自然重新拉一次。
        val now = nowMillis()
        val expiresAt = ((now / DAY_MILLIS) + 2) * DAY_MILLIS
        return delivery.url(
            DeliveryGrant(
                userId = track.userId,
                trackId = track.id,
                kind = DeliveryKind.COVER,
                maxKbps = ORIGINAL_KBPS,
                expiresAtMillis = expiresAt,
            ),
        )
    }

    /**
     * 封面地址。没有封面返回 null；封面不属于套餐能力，任何套餐都能拿到。
     */
    suspend fun coverUrl(userId: String, trackId: String): String? {
        val track = tracks.find(userId, trackId) ?: return null
        return coverUrl(track)
    }

    /** 下载原文件。 */
    suspend fun downloadUrl(userId: String, trackId: String, monthStartDay: String, deliveryUrls: DeliveryUrlFactory = delivery): String {
        val track = tracks.find(userId, trackId) ?: throw LibraryError.TrackNotFound
        val (planCode, effective) = entitlementFor(userId)
        val usedTraffic = quotas.trafficSince(userId, monthStartDay)
        return when (val decision = effective.decideDownload(planCode, usedTraffic)) {
            AccessDecision.Allow -> deliver(track, DeliveryKind.DOWNLOAD, ORIGINAL_KBPS, deliveryUrls)
            is AccessDecision.Deny -> throw TransferError.DownloadDenied(decision.reason.name)
        }
    }

    /**
     * 取这个用户**当前生效**的权益。
     *
     * 有活跃订阅就用订阅里那张快照（后台改套餐不影响它）；
     * 没有订阅、或者订阅已过期，按免费档算——这也是"到期即降级"的实现，
     * 不需要额外的定时任务去改数据。
     */
    private suspend fun entitlementFor(userId: String): Pair<String, Entitlements> {
        val subscription = plans.subscription(userId)
        return if (subscription != null && subscription.isActive(nowMillis())) {
            subscription.plan to Entitlements(listOf(subscription.toEntitlementPlan()))
        } else {
            FREE_PLAN to entitlements()
        }
    }

    private suspend fun deliver(track: Track, kind: DeliveryKind, maxKbps: Int, deliveryUrls: DeliveryUrlFactory): String =
        deliverWithExpiry(track, kind, maxKbps, deliveryUrls).url

    private suspend fun deliverWithExpiry(
        track: Track,
        kind: DeliveryKind,
        maxKbps: Int,
        deliveryUrls: DeliveryUrlFactory,
    ): PlaybackDelivery {
        val grant = DeliveryGrant(
            userId = track.userId,
            trackId = track.id,
            kind = kind,
            maxKbps = maxKbps,
            expiresAtMillis = nowMillis() + playTtlSeconds * 1000,
        )
        return PlaybackDelivery(deliveryUrls.url(grant), grant.expiresAtMillis)
    }

    private companion object {
        const val FREE_PLAN = "free"

        /** 下载永远是原文件，码率上限取一个"不限制"的哨兵值。 */
        const val ORIGINAL_KBPS = 0

        /** 封面票据按天对齐用的毫秒数。 */
        const val DAY_MILLIS = 86_400_000L

        const val DB_TIMEOUT_MILLIS = 10_000L
        const val CLEANUP_TIMEOUT_MILLIS = 10_000L

        /** GC 登记失败时的同步重试次数；仍失败则保留预占并上抛 suppressed。 */
        const val GC_ENQUEUE_ATTEMPTS = 3
    }
}
