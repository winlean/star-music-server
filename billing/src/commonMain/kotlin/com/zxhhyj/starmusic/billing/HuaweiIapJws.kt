package com.zxhhyj.starmusic.billing

/**
 * 华为 HarmonyOS IAP Kit 的 JWS 验签与证书链校验。
 *
 * 规范依据华为 IAP 服务端验签流程：
 * 1. 拆分紧凑型 JWS（`header.payload.signature`）。
 * 2. 解析 header 中的 `alg`（如 `ES256` / `RS256`）与 `x5c` 证书链。
 * 3. 用可信根证书（如 Huawei CBG Root CA G2）逐级校验 `x5c` 签名链、有效期与 CA 约束。
 * 4. 校验叶子证书包含华为 IAP 特定扩展 OID（`1.3.6.1.4.1.2011.2.415.1.1`）。
 * 5. 用叶子证书公钥验证 JWS 签名并返回解码后的 JSON 载荷字符串。
 */
data class HuaweiIapJwsConfig(
    /** 可信根证书 PEM 列表（如 Huawei CBG Root CA G2）。 */
    val trustedRootPem: String? = null,
    /** 是否强制校验叶子证书上的华为 IAP OID（生产环境为 true）。 */
    val requireIapLeafOid: Boolean = true,
    /** 仅用于无根证书配置的开发/沙盒兜底；生产环境必须保持 false。 */
    val allowUntrustedRoot: Boolean = false,
) {
    val hasTrustedRoots: Boolean get() = !trustedRootPem.isNullOrBlank()
}

data class VerifiedJws(
    val algorithm: String,
    val payloadJson: String,
    val leafExtensionOids: Set<String>,
)

class JwsVerificationException(message: String, cause: Throwable? = null) : Exception(message, cause)

object HuaweiIapJwsVerifier {

    /** 华为 IAP 叶子证书固定 OID。 */
    const val HUAWEI_IAP_LEAF_OID = "1.3.6.1.4.1.2011.2.415.1.1"

    fun verify(
        jws: String,
        config: HuaweiIapJwsConfig,
        nowMillis: Long,
    ): VerifiedJws {
        val parts = jws.trim().split('.')
        if (parts.size != 3 || parts.any { it.isEmpty() }) {
            throw JwsVerificationException("Invalid JWS compact format")
        }
        val (headerB64, payloadB64, signatureB64) = parts

        val headerJson = runCatching { BillingCrypto.decodeBase64(headerB64).decodeToString() }
            .getOrElse { throw JwsVerificationException("Invalid JWS header encoding", it) }
        val (alg, x5cStrings) = parseJwsHeader(headerJson)
        if (alg !in SUPPORTED_ALGS) {
            throw JwsVerificationException("Unsupported JWS algorithm: $alg")
        }
        if (x5cStrings.isEmpty()) {
            throw JwsVerificationException("Missing x5c certificate chain in JWS header")
        }

        val chain = x5cStrings.mapIndexed { idx, raw ->
            val der = runCatching { BillingCrypto.decodeBase64(raw) }
                .getOrElse { throw JwsVerificationException("Invalid x5c[$idx] base64", it) }
            runCatching { X509Certificate.parse(der) }
                .getOrElse { throw JwsVerificationException("Invalid x5c[$idx] X.509 certificate", it) }
        }

        for ((idx, cert) in chain.withIndex()) {
            if (!cert.isValidAt(nowMillis)) {
                throw JwsVerificationException("Certificate x5c[$idx] is expired or not yet valid")
            }
        }

        val leaf = chain.first()
        if (config.requireIapLeafOid && HUAWEI_IAP_LEAF_OID !in leaf.extensionOids) {
            throw JwsVerificationException("Leaf certificate missing Huawei IAP OID $HUAWEI_IAP_LEAF_OID")
        }

        for (i in 0 until chain.lastIndex) {
            val child = chain[i]
            val parent = chain[i + 1]
            if (!parent.isCa) {
                throw JwsVerificationException("Intermediate certificate x5c[${i + 1}] is not a CA")
            }
            if (!child.verifySignedBy(parent)) {
                throw JwsVerificationException("Certificate x5c[$i] signature check failed against x5c[${i + 1}]")
            }
        }

        val rootCerts = parseRootCertificates(config)
        if (rootCerts.isNotEmpty()) {
            val top = chain.last()
            val anchored = rootCerts.any { root ->
                root.isValidAt(nowMillis) &&
                    (top.rawDer.contentEquals(root.rawDer) || (root.isCa && top.verifySignedBy(root)))
            }
            if (!anchored) {
                throw JwsVerificationException("x5c chain does not anchor to a trusted Huawei root CA")
            }
        } else if (!config.allowUntrustedRoot) {
            throw JwsVerificationException("Huawei IAP trusted root CA is not configured")
        }

        val signingInput = "$headerB64.$payloadB64".encodeToByteArray()
        val digest = BillingCrypto.sha256(signingInput)
        val signature = runCatching { BillingCrypto.decodeBase64(signatureB64) }
            .getOrElse { throw JwsVerificationException("Invalid JWS signature encoding", it) }

        val ok = when (alg) {
            "ES256" -> {
                val key = leaf.publicKey as? X509PublicKey.EcP256Key
                    ?: throw JwsVerificationException("ES256 requires P-256 leaf public key")
                EcP256.verifyP1363(key.uncompressedPoint, digest, signature)
            }
            "RS256" -> {
                val key = leaf.publicKey as? X509PublicKey.RsaKey
                    ?: throw JwsVerificationException("RS256 requires RSA leaf public key")
                RsaVerify.verifySha256Pkcs1v15(key.modulus, key.exponent, digest, signature)
            }
            else -> false
        }
        if (!ok) {
            throw JwsVerificationException("JWS signature verification failed")
        }

        val payloadJson = runCatching { BillingCrypto.decodeBase64(payloadB64).decodeToString() }
            .getOrElse { throw JwsVerificationException("Invalid JWS payload encoding", it) }

        return VerifiedJws(
            algorithm = alg,
            payloadJson = payloadJson,
            leafExtensionOids = leaf.extensionOids,
        )
    }

    private fun parseRootCertificates(config: HuaweiIapJwsConfig): List<X509Certificate> {
        val pem = config.trustedRootPem?.trim().orEmpty()
        if (pem.isEmpty()) return emptyList()
        val blocks = runCatching { BillingCrypto.decodePemCertificates(pem) }
            .getOrElse { throw JwsVerificationException("Invalid trusted root PEM", it) }
        if (blocks.isEmpty()) {
            throw JwsVerificationException("Trusted root PEM contains no certificates")
        }
        return blocks.map { der ->
            runCatching { X509Certificate.parse(der) }
                .getOrElse { throw JwsVerificationException("Invalid trusted root X.509 certificate", it) }
        }
    }

    private fun parseJwsHeader(json: String): Pair<String, List<String>> {
        val alg = extractJsonString(json, "alg")
            ?: throw JwsVerificationException("Missing alg in JWS header")
        val x5c = extractJsonStringArray(json, "x5c") ?: emptyList()
        return alg to x5c
    }

    private fun extractJsonString(json: String, key: String): String? {
        val pattern = Regex(""""$key"\s*:\s*"((?:[^"\\]|\\.)*)"""")
        val match = pattern.find(json) ?: return null
        return unescapeJsonString(match.groupValues[1])
    }

    private fun extractJsonStringArray(json: String, key: String): List<String>? {
        val keyPattern = Regex(""""$key"\s*:\s*\[""")
        val startMatch = keyPattern.find(json) ?: return null
        var i = startMatch.range.last + 1
        val items = mutableListOf<String>()
        while (i < json.length) {
            while (i < json.length && json[i].isWhitespace()) i++
            if (i >= json.length) break
            if (json[i] == ']') return items
            if (json[i] == ',') {
                i++
                continue
            }
            if (json[i] != '"') {
                throw JwsVerificationException("Unexpected token in x5c array")
            }
            i++
            val sb = StringBuilder()
            while (i < json.length) {
                val c = json[i++]
                if (c == '"') break
                if (c == '\\' && i < json.length) {
                    val esc = json[i++]
                    sb.append(
                        when (esc) {
                            '"', '\\', '/' -> esc
                            'n' -> '\n'
                            'r' -> '\r'
                            't' -> '\t'
                            else -> esc
                        },
                    )
                } else {
                    sb.append(c)
                }
            }
            items += sb.toString()
        }
        throw JwsVerificationException("Unterminated x5c array in JWS header")
    }

    private fun unescapeJsonString(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i++]
            if (c == '\\' && i < raw.length) {
                val esc = raw[i++]
                sb.append(
                    when (esc) {
                        '"', '\\', '/' -> esc
                        'n' -> '\n'
                        'r' -> '\r'
                        't' -> '\t'
                        else -> esc
                    },
                )
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private val SUPPORTED_ALGS = setOf("ES256", "RS256")
}
