package com.zxhhyj.starmusic.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CosSignerTest {

    private val config = CosConfig(
        bucket = "star-music-files-space-1301288458",
        region = "ap-guangzhou",
        secretId = "AKIDEXAMPLE",
        secretKey = "SECRETKEY",
    )

    /** SHA-1 对 FIPS 180-1 的经典向量。 */
    @Test
    fun sha1MatchesKnownVector() {
        assertEquals(
            "a9993e364706816aba3e25717850c26c9cd0d89d",
            hexSha1(Sha1.digest("abc".encodeToByteArray())),
        )
    }

    /** 与独立实现（Python 的 hmac/hashlib）算出的黄金签名一致。 */
    @Test
    fun signatureMatchesGoldenValues() {
        val window = 1_800_000_000L..1_800_003_600L
        val common = "q-sign-algorithm=sha1&q-ak=AKIDEXAMPLE" +
                "&q-sign-time=1800000000;1800003600&q-key-time=1800000000;1800003600" +
                "&q-header-list=host&q-url-param-list="
        assertEquals(
            "$common&q-signature=11456002387f380ab819dc9fed4264a1c56fb0f7",
            CosSigner.signature(config, "put", "/u/abc/x.flac", window),
        )
        assertEquals(
            "$common&q-signature=65ba20eb9d6da05120a6d6fda737c22a01c46314",
            CosSigner.signature(config, "get", "/u/abc/x.flac", window),
        )
    }

    @Test
    fun presignedUrlCarriesKeyAndSignature() {
        val url = CosSigner.presignedUrl(config, "get", "u/abc/x.flac", 1_800_000_000L..1_800_003_600L)
        assertTrue(url.startsWith("https://star-music-files-space-1301288458.cos.ap-guangzhou.myqcloud.com/u/abc/x.flac?"), url)
        assertTrue("q-signature=" in url, url)
    }
}
