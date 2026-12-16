package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.auth.StarMusicAuthResponse
import com.zxhhyj.music.protocol.auth.StarMusicCodeRequest
import com.zxhhyj.music.protocol.auth.StarMusicErrorResponse
import com.zxhhyj.music.protocol.auth.StarMusicLoginRequest
import com.zxhhyj.music.protocol.auth.StarMusicLogoutRequest
import com.zxhhyj.music.protocol.auth.StarMusicRefreshRequest
import com.zxhhyj.music.protocol.auth.StarMusicRegisterRequest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 服务端与共享协议的双向序列化契约。
 *
 * `:api` 仍独立定义了一套请求/响应类型（避免为了统一类型而做无关重构），
 * 客户端却按 `:sdk:star-music-protocol` 的 `StarMusic*` 类型收发。两边字段名一旦漂移，
 * 编译期发现不了、只有联调时才暴露，这里用同一份 `Json` 配置做等价断言。
 */
class ProtocolContractTest {

    private val json = Json

    private inline fun <reified A, reified P> assertSameWire(apiValue: A, protocolValue: P) {
        val apiJson = json.encodeToString(apiValue)
        val protocolJson = json.encodeToString(protocolValue)
        assertEquals(protocolJson, apiJson, "服务端与协议的线上 JSON 必须一致")
        // 反向：服务端响应能被协议类型解码，客户端 DTO 能被服务端类型解码。
        assertEquals(protocolValue, json.decodeFromString<P>(apiJson))
        assertEquals(apiValue, json.decodeFromString<A>(protocolJson))
    }

    @Test
    fun codeRequestMatchesProtocol() = assertSameWire(
        CodeRequest(email = "user@example.com", purpose = "register"),
        StarMusicCodeRequest(email = "user@example.com", purpose = "register"),
    )

    @Test
    fun registerRequestMatchesProtocol() = assertSameWire(
        RegisterRequest(
            email = "user@example.com",
            code = "123456",
            password = "correct horse battery",
            deviceId = "dev-1",
        ),
        StarMusicRegisterRequest(
            email = "user@example.com",
            code = "123456",
            password = "correct horse battery",
            deviceId = "dev-1",
        ),
    )

    @Test
    fun loginRequestMatchesProtocol() = assertSameWire(
        LoginRequest(email = "user@example.com", password = "pw", deviceId = "dev-1"),
        StarMusicLoginRequest(email = "user@example.com", password = "pw", deviceId = "dev-1"),
    )

    @Test
    fun refreshAndLogoutRequestsMatchProtocol() {
        assertSameWire(RefreshRequest(refreshToken = "r1"), StarMusicRefreshRequest(refreshToken = "r1"))
        assertSameWire(LogoutRequest(refreshToken = "r1"), StarMusicLogoutRequest(refreshToken = "r1"))
    }

    @Test
    fun authResponseMatchesProtocol() = assertSameWire(
        AuthResponse(
            userId = "u1",
            accessToken = "access",
            refreshToken = "refresh",
            expiresAt = 1_700_000_000_000,
        ),
        StarMusicAuthResponse(
            userId = "u1",
            accessToken = "access",
            refreshToken = "refresh",
            expiresAt = 1_700_000_000_000,
        ),
    )

    @Test
    fun errorResponseMatchesProtocol() = assertSameWire(
        ErrorResponse(error = "invalid cursor"),
        StarMusicErrorResponse(error = "invalid cursor"),
    )
}
