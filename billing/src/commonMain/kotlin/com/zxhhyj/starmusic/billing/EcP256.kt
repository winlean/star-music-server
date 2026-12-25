package com.zxhhyj.starmusic.billing

/**
 * 纯 Kotlin 实现的 NIST P-256（secp256r1 / prime256v1）ECDSA 验签。
 *
 * 用于校验华为 IAP 的 `ES256` JWS 签名及基于 P-256 的 X.509 证书链。
 */
internal object EcP256 {

    // secp256r1 域参数
    private val P = BigInt.fromHex("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff")
    private val N = BigInt.fromHex("ffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551")
    private val A = P - BigInt.THREE
    private val B = BigInt.fromHex("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b")
    private val GX = BigInt.fromHex("6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296")
    private val GY = BigInt.fromHex("4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5")
    private val G = AffinePoint(GX, GY)

    private data class AffinePoint(val x: BigInt, val y: BigInt)

    private class JacobianPoint(
        val x: BigInt,
        val y: BigInt,
        val z: BigInt,
    ) {
        val isInfinity: Boolean get() = z.isZero
    }

    private val INFINITY = JacobianPoint(BigInt.ONE, BigInt.ONE, BigInt.ZERO)

    fun isValidPublicKey(uncompressedPoint: ByteArray): Boolean = parsePublicKey(uncompressedPoint) != null

    /**
     * 使用未压缩公钥（`0x04 || x(32) || y(32)`）验证 SHA-256 摘要与 (r, s) 签名。
     */
    fun verifyDigest(
        uncompressedPublicKey: ByteArray,
        digest32: ByteArray,
        r: BigInt,
        s: BigInt,
    ): Boolean {
        if (digest32.size != 32) return false
        val q = parsePublicKey(uncompressedPublicKey) ?: return false
        if (r.isZero || r >= N || s.isZero || s >= N) return false

        val e = BigInt.fromBytes(digest32) mod N
        val w = s.modInverse(N)
        val u1 = e.modMul(w, N)
        val u2 = r.modMul(w, N)

        val point = shamirMultiply(u1, G, u2, q) ?: return false
        val v = point.x mod N
        return v == r
    }

    /** 验证 IEEE P1363 64 字节（`r(32) || s(32)`，JWS ES256 标准格式）签名。 */
    fun verifyP1363(
        uncompressedPublicKey: ByteArray,
        digest32: ByteArray,
        signature: ByteArray,
    ): Boolean {
        if (signature.size != 64) return false
        val r = BigInt.fromBytes(signature.copyOfRange(0, 32))
        val s = BigInt.fromBytes(signature.copyOfRange(32, 64))
        return verifyDigest(uncompressedPublicKey, digest32, r, s)
    }

    /** 验证 X.509 ASN.1 DER `SEQUENCE { r INTEGER, s INTEGER }` 签名。 */
    fun verifyDer(
        uncompressedPublicKey: ByteArray,
        digest32: ByteArray,
        derSignature: ByteArray,
    ): Boolean {
        val (r, s) = decodeDerSignature(derSignature) ?: return false
        return verifyDigest(uncompressedPublicKey, digest32, r, s)
    }

    internal fun decodeDerSignature(der: ByteArray): Pair<BigInt, BigInt>? = runCatching {
        val seq = Asn1Der.parseSingle(der)
        if (seq.tag != Asn1Der.TAG_SEQUENCE) return null
        val children = Asn1Der.parseSequence(seq.content)
        if (children.size != 2) return null
        if (children[0].tag != Asn1Der.TAG_INTEGER || children[1].tag != Asn1Der.TAG_INTEGER) return null
        val r = Asn1Der.readUnsignedInteger(children[0]) ?: return null
        val s = Asn1Der.readUnsignedInteger(children[1]) ?: return null
        r to s
    }.getOrNull()

    private fun parsePublicKey(bytes: ByteArray): AffinePoint? {
        if (bytes.size != 65 || bytes[0] != 0x04.toByte()) return null
        val x = BigInt.fromBytes(bytes.copyOfRange(1, 33))
        val y = BigInt.fromBytes(bytes.copyOfRange(33, 65))
        if (x >= P || y >= P) return null
        val lhs = y.modMul(y, P)
        val rhs = x.modMul(x, P).modMul(x, P)
            .modAdd(A.modMul(x, P), P)
            .modAdd(B, P)
        return if (lhs == rhs) AffinePoint(x, y) else null
    }

    private fun shamirMultiply(
        u1: BigInt,
        p1: AffinePoint,
        u2: BigInt,
        p2: AffinePoint,
    ): AffinePoint? {
        val j1 = JacobianPoint(p1.x, p1.y, BigInt.ONE)
        val j2 = JacobianPoint(p2.x, p2.y, BigInt.ONE)
        val sum12 = addJacobian(j1, j2)
        val top = maxOf(u1.bitLength, u2.bitLength)
        var acc = INFINITY
        for (bit in (top - 1) downTo 0) {
            acc = doubleJacobian(acc)
            val b1 = u1.testBit(bit)
            val b2 = u2.testBit(bit)
            acc = when {
                b1 && b2 -> addJacobian(acc, sum12)
                b1 -> addJacobian(acc, j1)
                b2 -> addJacobian(acc, j2)
                else -> acc
            }
        }
        return toAffine(acc)
    }

    private fun doubleJacobian(p: JacobianPoint): JacobianPoint {
        if (p.isInfinity || p.y.isZero) return INFINITY
        val y2 = p.y.modMul(p.y, P)
        val s = p.x.modMul(y2, P).modMul(FOUR, P)
        val z2 = p.z.modMul(p.z, P)
        val z4 = z2.modMul(z2, P)
        val x2 = p.x.modMul(p.x, P)
        // m = 3*x^2 + a*z^4；a = p - 3，等价于 3*(x^2 - z^4)
        val m = x2.modSub(z4, P).modMul(BigInt.THREE, P)
        val nx = m.modMul(m, P).modSub(s.modMul(BigInt.TWO, P), P)
        val y4 = y2.modMul(y2, P)
        val ny = m.modMul(s.modSub(nx, P), P).modSub(y4.modMul(EIGHT, P), P)
        val nz = BigInt.TWO.modMul(p.y, P).modMul(p.z, P)
        return JacobianPoint(nx, ny, nz)
    }

    private fun addJacobian(p: JacobianPoint, q: JacobianPoint): JacobianPoint {
        if (p.isInfinity) return q
        if (q.isInfinity) return p

        val z1z1 = p.z.modMul(p.z, P)
        val z2z2 = q.z.modMul(q.z, P)
        val u1 = p.x.modMul(z2z2, P)
        val u2 = q.x.modMul(z1z1, P)
        val s1 = p.y.modMul(q.z, P).modMul(z2z2, P)
        val s2 = q.y.modMul(p.z, P).modMul(z1z1, P)

        if (u1 == u2) {
            return if (s1 == s2) doubleJacobian(p) else INFINITY
        }

        val h = u2.modSub(u1, P)
        val r = s2.modSub(s1, P)
        val hh = h.modMul(h, P)
        val hhh = h.modMul(hh, P)
        val v = u1.modMul(hh, P)

        val nx = r.modMul(r, P).modSub(hhh, P).modSub(v.modMul(BigInt.TWO, P), P)
        val ny = r.modMul(v.modSub(nx, P), P).modSub(s1.modMul(hhh, P), P)
        val nz = h.modMul(p.z, P).modMul(q.z, P)
        return JacobianPoint(nx, ny, nz)
    }

    private fun toAffine(p: JacobianPoint): AffinePoint? {
        if (p.isInfinity) return null
        val zInv = p.z.modInverse(P)
        val zInv2 = zInv.modMul(zInv, P)
        val zInv3 = zInv2.modMul(zInv, P)
        return AffinePoint(p.x.modMul(zInv2, P), p.y.modMul(zInv3, P))
    }

    private val FOUR = BigInt.fromHex("4")
    private val EIGHT = BigInt.fromHex("8")
}
