package com.zxhhyj.starmusic.billing

/**
 * 纯 Kotlin RSA SHA-256 验签（支持 RS256 / PKCS#1 v1.5）。
 */
internal object RsaVerify {

    // DigestInfo prefix for SHA-256: SEQUENCE { AlgorithmIdentifier(sha256, NULL), OCTET STRING(32) }
    private val SHA256_DIGEST_INFO_PREFIX = byteArrayOf(
        0x30, 0x31, 0x30, 0x0d, 0x06, 0x09, 0x60, 0x86.toByte(),
        0x48, 0x01, 0x65, 0x03, 0x04, 0x02, 0x01, 0x05,
        0x00, 0x04, 0x20,
    )

    fun verifySha256Pkcs1v15(
        modulus: BigInt,
        exponent: BigInt,
        digest32: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (digest32.size != 32 || modulus.isZero || exponent.isZero) return false
        val k = (modulus.bitLength + 7) / 8
        if (k < 64 || signature.size != k) return false
        val s = BigInt.fromBytes(signature)
        if (s >= modulus) return false
        val em = runCatching { s.modPow(exponent, modulus).toFixedBytes(k) }.getOrNull() ?: return false

        val expectedSuffixLen = SHA256_DIGEST_INFO_PREFIX.size + 32
        val psLen = k - expectedSuffixLen - 3
        if (psLen < 8) return false
        if (em[0] != 0x00.toByte() || em[1] != 0x01.toByte()) return false
        for (i in 2 until (2 + psLen)) {
            if (em[i] != 0xFF.toByte()) return false
        }
        if (em[2 + psLen] != 0x00.toByte()) return false

        val digestInfoStart = 3 + psLen
        for (i in SHA256_DIGEST_INFO_PREFIX.indices) {
            if (em[digestInfoStart + i] != SHA256_DIGEST_INFO_PREFIX[i]) return false
        }
        val hashStart = digestInfoStart + SHA256_DIGEST_INFO_PREFIX.size
        for (i in 0 until 32) {
            if (em[hashStart + i] != digest32[i]) return false
        }
        return true
    }
}
