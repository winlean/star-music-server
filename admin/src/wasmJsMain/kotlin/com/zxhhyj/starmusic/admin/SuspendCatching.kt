package com.zxhhyj.starmusic.admin

import kotlin.coroutines.cancellation.CancellationException

/**
 * 协程安全的 `runCatching`：始终重抛 [CancellationException]，只捕获业务与网络异常。
 */
internal inline fun <R> runSuspendCatching(block: () -> R): Result<R> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}
