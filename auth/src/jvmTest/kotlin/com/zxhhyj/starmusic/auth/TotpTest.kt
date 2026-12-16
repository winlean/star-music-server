package com.zxhhyj.starmusic.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TotpTest {

    private val rfcSecret = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ" // "12345678901234567890"

    @Test
    fun sha1MatchesKnownVector() {
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            Sha1.digest("abc".encodeToByteArray()).toHexLower(),
        )
    }

    @Test
    fun hmacSha1Rfc2202Vector() {
        val key = ByteArray(20) { 0x0b }
        val data = "Hi There".encodeToByteArray()
        assertEquals(
            "b617318655057264e28bc0b6fb378c8ef146be00",
            HmacSha1.compute(key, data).toHexLower(),
        )
    }

    @Test
    fun base32RoundTrip() {
        val bytes = "12345678901234567890".encodeToByteArray()
        val encoded = Base32.encode(bytes)
        assertEquals(rfcSecret, encoded)
        assertEquals(bytes.toList(), Base32.decode(encoded)?.toList())
        assertNull(Base32.decode("NOT-BASE32!"))
    }

    @Test
    fun totpMatchesRfc6238Sha1Vectors() {
        val vectors = listOf(
            59_000L to "287082",
            1_111_111_109_000L to "081804",
            1_111_111_111_000L to "050471",
            1_234_567_890_000L to "005924",
            2_000_000_000_000L to "279037",
            20_000_000_000_000L to "353130",
        )
        vectors.forEach { (time, expected) ->
            assertEquals(expected, Totp.code(rfcSecret, time), "time=$time")
            assertTrue(Totp.verify(rfcSecret, expected, time))
        }
    }

    @Test
    fun totpAcceptsAdjacentStepAndRejectsGarbage() {
        val now = 1_800_000_000_000L
        val current = Totp.code(rfcSecret, now)
        val previous = Totp.code(rfcSecret, now, stepOffset = -1)
        assertTrue(Totp.verify(rfcSecret, current, now))
        assertTrue(Totp.verify(rfcSecret, previous, now))
        assertFalse(Totp.verify(rfcSecret, current, now + 180_000L))
        assertFalse(Totp.verify(rfcSecret, "abcdef", now))
        assertFalse(Totp.verify(rfcSecret, "", now))
    }

    @Test
    fun otpauthUriCarriesIssuerAndSecret() {
        val uri = Totp.otpauthUri("admin@example.com", rfcSecret)
        assertTrue(uri.startsWith("otpauth://totp/Star%20Music:admin%40example.com?secret=$rfcSecret"))
        assertTrue("issuer=Star%20Music" in uri)
    }
}
