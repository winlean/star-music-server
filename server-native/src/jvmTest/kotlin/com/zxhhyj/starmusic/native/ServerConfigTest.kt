package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.auth.AuthConfig
import kotlin.test.*

class ServerConfigTest {
    @Test
    fun productionIsDefaultAndRequiresRealKeysOnlyOnHttpRoles() {
        val vars = mutableMapOf("DATABASE_URL" to "test")
        fun read() = ServerConfig.fromEnv(vars::get)
        assertFailsWith<IllegalArgumentException> { read() }
        vars["ROLE"] = "migrate"
        assertEquals("migrate", read().role)
        vars["ROLE"] = "data"
        vars["PLAY_SIGN_SECRET"] = "p".repeat(40)
        assertEquals(vars["PLAY_SIGN_SECRET"], read().accessTokenSecret)
        vars["ACCESS_TOKEN_SECRET"] = AuthConfig.DEFAULT_ACCESS_TOKEN_SECRET
        assertFailsWith<IllegalArgumentException> { read() }
        vars["STAR_DEVELOPMENT"] = "true"
        assertEquals(AuthConfig.DEFAULT_ACCESS_TOKEN_SECRET, read().accessTokenSecret)
    }
}
