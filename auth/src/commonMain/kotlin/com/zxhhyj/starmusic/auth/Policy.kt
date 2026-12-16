package com.zxhhyj.starmusic.auth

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

/**
 * 固定窗口限流。单线程模型下够用；将来 API 多实例时改 Redis 或数据库计数。
 */
class RateLimiter(
    private val clock: Clock,
    private val windowMillis: Long,
    private val maxEvents: Int,
) {
    private val buckets = mutableMapOf<String, MutableList<Long>>()

    private fun prune(key: String, now: Long): MutableList<Long> {
        val list = buckets.getOrPut(key) { mutableListOf() }
        list.removeAll { now - it >= windowMillis }
        return list
    }

    /** 记录一次并返回是否放行。/ Record one event; true when allowed. */
    fun acquire(key: String): Boolean {
        val now = clock.nowMillis()
        val list = prune(key, now)
        if (list.size >= maxEvents) return false
        list += now
        return true
    }

    fun isFull(key: String): Boolean = prune(key, clock.nowMillis()).size >= maxEvents

    fun record(key: String) {
        prune(key, clock.nowMillis()) += clock.nowMillis()
    }

    fun reset(key: String) {
        buckets.remove(key)
    }
}
