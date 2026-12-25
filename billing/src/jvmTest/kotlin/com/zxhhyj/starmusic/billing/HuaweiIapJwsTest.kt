package com.zxhhyj.starmusic.billing

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 使用 OpenJDK 标准 `java.security` 实时生成 P-256 / RSA 密钥、X.509 DER 证书链与 JWS 签名，
 * 交叉验证纯 Kotlin 验签器（`EcP256`、`RsaVerify`、`X509Certificate`、`HuaweiIapJwsVerifier`）。
 */
class HuaweiIapJwsTest {

    private val now = 1_750_000_000_000L

    @Test
    fun verifiesValidEs256ChainWithHuaweiIapOid() {
        val rootKp = generateEcKeyPair()
        val interKp = generateEcKeyPair()
        val leafKp = generateEcKeyPair()

        val rootCert = buildSelfSignedDerCert(
            subjectCn = "Huawei CBG Root CA G2 Test",
            publicKey = rootKp.public,
            signerKey = rootKp.private,
            sigAlgOid = X509Certificate.OID_ECDSA_WITH_SHA256,
            isCa = true,
        )
        val interCert = buildDerCert(
            issuerCn = "Huawei CBG Root CA G2 Test",
            subjectCn = "Huawei IAP Intermediate CA",
            publicKey = interKp.public,
            signerKey = rootKp.private,
            sigAlgOid = X509Certificate.OID_ECDSA_WITH_SHA256,
            isCa = true,
        )
        val leafCert = buildDerCert(
            issuerCn = "Huawei IAP Intermediate CA",
            subjectCn = "Huawei IAP Leaf",
            publicKey = leafKp.public,
            signerKey = interKp.private,
            sigAlgOid = X509Certificate.OID_ECDSA_WITH_SHA256,
            isCa = false,
            extraExtensionOids = listOf(HuaweiIapJwsVerifier.HUAWEI_IAP_LEAF_OID),
        )

        val payload = """{"purchaseOrderId":"hw_ord_1","purchaseToken":"tok_1","productId":"go_30d","productType":3,"purchaseState":0}"""
        val jws = signEs256Jws(payload, leafKp.private, listOf(leafCert, interCert))
        val rootPem = toPem(rootCert)

        val verified = HuaweiIapJwsVerifier.verify(
            jws = jws,
            config = HuaweiIapJwsConfig(trustedRootPem = rootPem),
            nowMillis = now,
        )
        assertEquals("ES256", verified.algorithm)
        assertEquals(payload, verified.payloadJson)
        assertTrue(HuaweiIapJwsVerifier.HUAWEI_IAP_LEAF_OID in verified.leafExtensionOids)
    }

    @Test
    fun rejectsTamperedPayloadOrWrongRootOrMissingOid() {
        val rootKp = generateEcKeyPair()
        val otherRootKp = generateEcKeyPair()
        val leafKp = generateEcKeyPair()

        val rootCert = buildSelfSignedDerCert("Root", rootKp.public, rootKp.private, X509Certificate.OID_ECDSA_WITH_SHA256, isCa = true)
        val otherRootCert = buildSelfSignedDerCert("Other Root", otherRootKp.public, otherRootKp.private, X509Certificate.OID_ECDSA_WITH_SHA256, isCa = true)
        val leafCert = buildDerCert(
            issuerCn = "Root",
            subjectCn = "Leaf",
            publicKey = leafKp.public,
            signerKey = rootKp.private,
            sigAlgOid = X509Certificate.OID_ECDSA_WITH_SHA256,
            isCa = false,
            extraExtensionOids = listOf(HuaweiIapJwsVerifier.HUAWEI_IAP_LEAF_OID),
        )
        val leafNoOid = buildDerCert(
            issuerCn = "Root",
            subjectCn = "Leaf",
            publicKey = leafKp.public,
            signerKey = rootKp.private,
            sigAlgOid = X509Certificate.OID_ECDSA_WITH_SHA256,
            isCa = false,
        )

        val payload = """{"purchaseOrderId":"hw_ord_1"}"""
        val jws = signEs256Jws(payload, leafKp.private, listOf(leafCert, rootCert))
        val parts = jws.split('.')
        val tamperedPayload = Base64.getUrlEncoder().withoutPadding().encodeToString("""{"purchaseOrderId":"hw_ord_999"}""".toByteArray())
        val tamperedJws = "${parts[0]}.$tamperedPayload.${parts[2]}"

        assertFailsWith<JwsVerificationException> {
            HuaweiIapJwsVerifier.verify(tamperedJws, HuaweiIapJwsConfig(trustedRootPem = toPem(rootCert)), now)
        }
        assertFailsWith<JwsVerificationException> {
            HuaweiIapJwsVerifier.verify(jws, HuaweiIapJwsConfig(trustedRootPem = toPem(otherRootCert)), now)
        }
        val jwsNoOid = signEs256Jws(payload, leafKp.private, listOf(leafNoOid, rootCert))
        assertFailsWith<JwsVerificationException> {
            HuaweiIapJwsVerifier.verify(jwsNoOid, HuaweiIapJwsConfig(trustedRootPem = toPem(rootCert)), now)
        }
    }

    @Test
    fun verifiesRsa256CertificateAndJws() {
        val rootKp = generateRsaKeyPair()
        val leafKp = generateRsaKeyPair()
        val rootCert = buildSelfSignedDerCert("RSA Root", rootKp.public, rootKp.private, X509Certificate.OID_SHA256_WITH_RSA, isCa = true)
        val leafCert = buildDerCert(
            issuerCn = "RSA Root",
            subjectCn = "RSA Leaf",
            publicKey = leafKp.public,
            signerKey = rootKp.private,
            sigAlgOid = X509Certificate.OID_SHA256_WITH_RSA,
            isCa = false,
            extraExtensionOids = listOf(HuaweiIapJwsVerifier.HUAWEI_IAP_LEAF_OID),
        )
        val payload = """{"notificationType":"DID_RENEW"}"""
        val header = """{"alg":"RS256","x5c":["${b64(leafCert)}"]}"""
        val h = b64Url(header.toByteArray())
        val p = b64Url(payload.toByteArray())
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(leafKp.private)
            update("$h.$p".toByteArray())
        }.sign()
        val jws = "$h.$p.${b64Url(sig)}"

        val verified = HuaweiIapJwsVerifier.verify(jws, HuaweiIapJwsConfig(trustedRootPem = toPem(rootCert)), now)
        assertEquals("RS256", verified.algorithm)
        assertEquals(payload, verified.payloadJson)
    }

    // ---- Test X.509 DER & JWS builders ----

    private fun generateEcKeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun generateRsaKeyPair() = KeyPairGenerator.getInstance("RSA").apply {
        initialize(2048)
    }.generateKeyPair()

    private fun signEs256Jws(payload: String, key: PrivateKey, chain: List<ByteArray>): String {
        val x5c = chain.joinToString(",") { "\"${b64(it)}\"" }
        val header = """{"alg":"ES256","x5c":[$x5c]}"""
        val h = b64Url(header.toByteArray())
        val p = b64Url(payload.toByteArray())
        val derSig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(key)
            update("$h.$p".toByteArray())
        }.sign()
        val (r, s) = EcP256.decodeDerSignature(derSig)!!
        val p1363 = r.toFixedBytes(32) + s.toFixedBytes(32)
        return "$h.$p.${b64Url(p1363)}"
    }

    private fun buildSelfSignedDerCert(
        subjectCn: String,
        publicKey: PublicKey,
        signerKey: PrivateKey,
        sigAlgOid: String,
        isCa: Boolean,
    ): ByteArray = buildDerCert(subjectCn, subjectCn, publicKey, signerKey, sigAlgOid, isCa)

    private fun buildDerCert(
        issuerCn: String,
        subjectCn: String,
        publicKey: PublicKey,
        signerKey: PrivateKey,
        sigAlgOid: String,
        isCa: Boolean,
        extraExtensionOids: List<String> = emptyList(),
    ): ByteArray {
        val algId = derSeq(derOid(sigAlgOid) + if (sigAlgOid == X509Certificate.OID_SHA256_WITH_RSA) derNull() else byteArrayOf())
        val version = derTag(0xA0, derInt(2))
        val serial = derInt(1)
        val issuer = derName(issuerCn)
        val validity = derSeq(derUtcTime("240101000000Z") + derUtcTime("300101000000Z"))
        val subject = derName(subjectCn)
        val spki = publicKey.encoded // Java SubjectPublicKeyInfo is already valid DER

        val extensions = buildList {
            // BasicConstraints (2.5.29.19)
            val bcVal = derSeq(if (isCa) byteArrayOf(0x01, 0x01, 0xFF.toByte()) else byteArrayOf())
            add(derSeq(derOid(X509Certificate.OID_BASIC_CONSTRAINTS) + derOctet(bcVal)))
            for (oid in extraExtensionOids) {
                add(derSeq(derOid(oid) + derOctet(derNull())))
            }
        }
        val extWrap = derTag(0xA3, derSeq(extensions.fold(ByteArray(0)) { acc, b -> acc + b }))

        val tbs = derSeq(version + serial + algId + issuer + validity + subject + spki + extWrap)
        val jcaSigAlg = if (sigAlgOid == X509Certificate.OID_ECDSA_WITH_SHA256) "SHA256withECDSA" else "SHA256withRSA"
        val signature = Signature.getInstance(jcaSigAlg).apply {
            initSign(signerKey)
            update(tbs)
        }.sign()

        return derSeq(tbs + algId + derBitString(signature))
    }

    private fun derName(cn: String): ByteArray {
        val atv = derSeq(derOid("2.5.4.3") + derTlv(0x0C, cn.toByteArray()))
        return derSeq(derTlv(0x31, atv))
    }

    private fun derSeq(content: ByteArray) = derTlv(0x30, content)
    private fun derTag(tag: Int, content: ByteArray) = derTlv(tag, content)
    private fun derOctet(content: ByteArray) = derTlv(0x04, content)
    private fun derNull() = byteArrayOf(0x05, 0x00)
    private fun derUtcTime(s: String) = derTlv(0x17, s.toByteArray())
    private fun derBitString(bytes: ByteArray) = derTlv(0x03, byteArrayOf(0x00) + bytes)
    private fun derInt(v: Long) = derTlv(0x02, BigInteger.valueOf(v).toByteArray())

    private fun derOid(oid: String): ByteArray {
        val parts = oid.split('.').map { it.toLong() }
        val out = mutableListOf<Byte>(((parts[0] * 40 + parts[1]).toInt()).toByte())
        for (i in 2 until parts.size) {
            var v = parts[i]
            val enc = mutableListOf<Byte>()
            enc += (v and 0x7F).toByte()
            v = v ushr 7
            while (v > 0) {
                enc += ((v and 0x7F) or 0x80).toByte()
                v = v ushr 7
            }
            out.addAll(enc.reversed())
        }
        return derTlv(0x06, out.toByteArray())
    }

    private fun derTlv(tag: Int, content: ByteArray): ByteArray {
        val len = content.size
        val lenBytes = when {
            len < 128 -> byteArrayOf(len.toByte())
            len < 256 -> byteArrayOf(0x81.toByte(), len.toByte())
            else -> byteArrayOf(0x82.toByte(), (len ushr 8).toByte(), len.toByte())
        }
        return byteArrayOf(tag.toByte()) + lenBytes + content
    }

    private fun b64(bytes: ByteArray) = Base64.getEncoder().encodeToString(bytes)
    private fun b64Url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun toPem(der: ByteArray) = "-----BEGIN CERTIFICATE-----\n${b64(der)}\n-----END CERTIFICATE-----"
}
