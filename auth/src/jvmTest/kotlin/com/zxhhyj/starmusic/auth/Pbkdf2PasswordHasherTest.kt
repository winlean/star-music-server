package com.zxhhyj.starmusic.auth

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class Pbkdf2PasswordHasherTest {

    /** RFC 7914 §11 给出的 PBKDF2-HMAC-SHA256 向量（P="password", S="salt"）。 */
    @Test
    fun deriveMatchesKnownVectors() {
        assertEquals(
            "120fb6cffcf8b32c43e7225256c4f837a86548c92ccc35480805987cb70be17b",
            Pbkdf2.deriveSha256("password".encodeToByteArray(), "salt".encodeToByteArray(), 1).toHexLower(),
        )
        assertEquals(
            "ae4d0c95af6b46d32d0adff928f06dd02a303f8ef3c251dfd6e2d85a95474c43",
            Pbkdf2.deriveSha256("password".encodeToByteArray(), "salt".encodeToByteArray(), 2).toHexLower(),
        )
        assertEquals(
            "c5e478d59288c841aa530db6845c4c8d962893a001ce4e11a4963873aa98134a",
            Pbkdf2.deriveSha256("password".encodeToByteArray(), "salt".encodeToByteArray(), 4096).toHexLower(),
        )
    }

    @Test
    fun hashAndVerifyRoundTrip() = runBlocking {
        val hasher = Pbkdf2PasswordHasher(iterations = 10_000)
        val stored = hasher.hash("correct horse battery staple")
        assertTrue(stored.startsWith("pbkdf2-sha256\$10000\$"), stored)
        assertTrue(hasher.verify("correct horse battery staple", stored))
        assertFalse(hasher.verify("wrong password", stored))
    }

    @Test
    fun samePasswordGetsDifferentSalts() = runBlocking {
        val hasher = Pbkdf2PasswordHasher(iterations = 10_000)
        assertNotEquals(hasher.hash("same"), hasher.hash("same"))
    }

    /** 参数写在哈希里，所以老哈希在调高默认迭代次数后仍然可验证。 */
    @Test
    fun verifiesHashesProducedWithOtherIterationCounts() = runBlocking {
        val old = Pbkdf2PasswordHasher(iterations = 10_000).hash("legacy")
        assertTrue(Pbkdf2PasswordHasher(iterations = 50_000).verify("legacy", old))
    }

    @Test
    fun rejectsMalformedStoredValue() = runBlocking {
        val hasher = Pbkdf2PasswordHasher(iterations = 10_000)
        assertFalse(hasher.verify("x", "not-a-hash"))
        assertFalse(hasher.verify("x", "pbkdf2-sha256\$abc\$AAAA\$AAAA"))
        assertFalse(hasher.verify("x", "argon2id\$1\$2\$3"))
    }

    @Test
    fun secureRandomProducesDistinctNonZeroBytes() {
        val a = SecureRandomSource.bytes(32)
        val b = SecureRandomSource.bytes(32)
        assertEquals(32, a.size)
        assertNotEquals(a.toHexLower(), b.toHexLower())
        assertTrue(a.any { it.toInt() != 0 })
    }

    @Test
    fun base64UrlRoundTrip() {
        for (size in 0..7) {
            val bytes = ByteArray(size) { (it * 37 + 11).toByte() }
            assertEquals(bytes.toHexLower(), Base64Url.decode(Base64Url.encode(bytes)).toHexLower())
        }
    }
}
