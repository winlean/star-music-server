package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

sealed interface PasswordCheck {
    data object Ok : PasswordCheck
    data object TooShort : PasswordCheck
    data object TooCommon : PasswordCheck
}

/**
 * 密码策略：只管长度和常见密码，不搞「必须含大小写符号」。
 * 依据 NIST SP 800-63B：长度比字符类型更有效，规则太复杂只会逼用户用 `Password1!`。
 */
class PasswordPolicy(
    private val minLength: Int = 12,
    private val common: Set<String> = COMMON_PASSWORDS,
) {
    fun check(raw: String): PasswordCheck {
        if (raw.length < minLength) return PasswordCheck.TooShort
        val normalized = raw.trim().lowercase()
        if (normalized in common) return PasswordCheck.TooCommon
        // 纯重复字符（aaaaaaaaaaaa）也算常见
        if (normalized.isNotEmpty() && normalized.all { it == normalized[0] }) return PasswordCheck.TooCommon
        return PasswordCheck.Ok
    }

    companion object {
        /** 先放一小份；上线前替换成 top 10 万的本地列表（不联网，避免泄露明文）。 */
        val COMMON_PASSWORDS: Set<String> = setOf(
            "123456789012", "password1234", "qwertyuiop12", "111111111111",
            "aaaaaaaaaaaa", "123456789abc", "passwordpassword", "iloveyou1234",
            "woaini1314520", "1234567890123", "admin12345678", "qwerty123456",
        )
    }
}

/** 进程内滑动窗口。容量耗尽时保留已有锁定记录，拒绝新增键。 */
class RateLimiter(
    private val clock: Clock,
    private val windowMillis: Long,
    private val maxEvents: Int,
) {
    private val mutex = Mutex()
    private val buckets = mutableMapOf<String, MutableList<Long>>()
    private var sweepAt = 0L

    private fun prune(key: String, now: Long): MutableList<Long>? {
        if (now >= sweepAt) {
            buckets.entries.removeAll { it.value.lastOrNull()?.let { time -> now - time >= windowMillis } != false }
            sweepAt = now + 30_000
        }
        if (key !in buckets && buckets.size >= 16_384) return null
        return buckets.getOrPut(key) { mutableListOf() }.also { list ->
            list.removeAll { now - it >= windowMillis }
        }
    }

    suspend fun acquire(key: String): Boolean = mutex.withLock {
        val now = clock.nowMillis()
        val list = prune(key, now) ?: return@withLock false
        if (list.size >= maxEvents) return@withLock false
        list += now
        true
    }

    suspend fun isFull(key: String): Boolean = mutex.withLock {
        (prune(key, clock.nowMillis())?.size ?: maxEvents) >= maxEvents
    }

    suspend fun record(key: String) = mutex.withLock {
        val now = clock.nowMillis()
        prune(key, now)?.let { if (it.size < maxEvents) it += now }
    }

    suspend fun reset(key: String) {
        mutex.withLock { buckets.remove(key) }
    }
}
