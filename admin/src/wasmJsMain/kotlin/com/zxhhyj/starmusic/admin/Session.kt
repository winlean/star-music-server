package com.zxhhyj.starmusic.admin

import kotlinx.browser.sessionStorage
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 后台会话快照。
 *
 * 存在 `window.sessionStorage`：刷新页面或新开标签页仍在，关掉标签页即失效；
 * 不使用 localStorage（语言选择才用它），避免高权限令牌长期落盘。
 */
@Serializable
internal data class StoredAdminSession(
    val baseUrl: String = "",
    val email: String,
    val token: String,
    val expiresAt: Long,
    val role: String,
    val totpEnabled: Boolean = false,
)

internal object AdminSessionStore {
    private const val KEY = "star-music-admin-session-v1"
    private val json = Json { ignoreUnknownKeys = true }

    fun save(session: StoredAdminSession) {
        runCatching { sessionStorage.setItem(KEY, json.encodeToString(session)) }
    }

    fun load(): StoredAdminSession? {
        val raw = runCatching { sessionStorage.getItem(KEY) }.getOrNull() ?: return null
        return runCatching { json.decodeFromString<StoredAdminSession>(raw) }
            .onFailure { clear() }
            .getOrNull()
    }

    fun clear() {
        runCatching { sessionStorage.removeItem(KEY) }
    }
}
