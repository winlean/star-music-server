package com.zxhhyj.starmusic.billing

/**
 * 对外暴露纯 Kotlin NIST P-256（ES256）验签原语，供 WebAuthn / Passkey 等跨模块复用。
 */
public object EcdsaP256 {
    public fun isValidPublicKey(uncompressedPoint65: ByteArray): Boolean =
        EcP256.isValidPublicKey(uncompressedPoint65)

    public fun verifyDer(
        uncompressedPublicKey65: ByteArray,
        digest32: ByteArray,
        derSignature: ByteArray,
    ): Boolean = EcP256.verifyDer(uncompressedPublicKey65, digest32, derSignature)
}
