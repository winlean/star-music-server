package com.zxhhyj.starmusic.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AccessTokenTest {

    private val token = AccessToken("0123456789abcdef0123456789abcdef", ttlMillis = 1_000)

    @Test
    fun issuesAndVerifies() {
        val (value, expiresAt) = token.issue("user-1", nowMillis = 1_000)
        assertEquals(2_000, expiresAt)
        assertEquals("user-1", token.verify(value, nowMillis = 1_500))
    }

    @Test
    fun rejectsExpiredToken() {
        val (value, _) = token.issue("user-1", nowMillis = 1_000)
        assertFailsWith<AuthError.InvalidSession> { token.verify(value, nowMillis = 2_000) }
    }

    @Test
    fun rejectsTamperedPayload() {
        val (value, _) = token.issue("user-1", nowMillis = 1_000)
        val signature = value.substringAfter('.')
        val forgedPayload = Base64Url.encode("user-2|9999999".encodeToByteArray())
        assertFailsWith<AuthError.InvalidSession> { token.verify("$forgedPayload.$signature", 1_500) }
    }

    @Test
    fun rejectsOtherSecretAndMalformedInput() {
        val (value, _) = token.issue("user-1", nowMillis = 1_000)
        val other = AccessToken("ffffffffffffffffffffffffffffffff", ttlMillis = 1_000)
        assertFailsWith<AuthError.InvalidSession> { other.verify(value, 1_500) }
        assertFailsWith<AuthError.InvalidSession> { token.verify("nonsense", 1_500) }
        assertFailsWith<AuthError.InvalidSession> { token.verify("a.b.c", 1_500) }
    }

    @Test
    fun requiresLongEnoughSecret() {
        assertFailsWith<IllegalArgumentException> { AccessToken("short") }
    }
}
