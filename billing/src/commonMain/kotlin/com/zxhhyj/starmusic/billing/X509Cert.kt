package com.zxhhyj.starmusic.billing

/**
 * 纯 Kotlin X.509 DER 证书解析与证书链校验。
 *
 * 支持 `ecdsa-with-SHA256`（P-256）与 `sha256WithRSAEncryption`（RSA PKCS#1 v1.5），
 * 用于校验证书有效期、CA 约束、指定扩展 OID（如华为 IAP 叶子证书 OID）及信任锚链。
 */
internal sealed interface X509PublicKey {
    data class EcP256Key(val uncompressedPoint: ByteArray) : X509PublicKey
    data class RsaKey(val modulus: BigInt, val exponent: BigInt) : X509PublicKey
}

internal class X509Certificate(
    val rawDer: ByteArray,
    val tbsRawBytes: ByteArray,
    val issuerRawBytes: ByteArray,
    val subjectRawBytes: ByteArray,
    val notBeforeMillis: Long,
    val notAfterMillis: Long,
    val publicKey: X509PublicKey,
    val signatureAlgorithmOid: String,
    val signatureBytes: ByteArray,
    val isCa: Boolean,
    val extensionOids: Set<String>,
) {
    fun isValidAt(nowMillis: Long): Boolean = nowMillis in notBeforeMillis..notAfterMillis

    fun verifySignedBy(issuer: X509Certificate): Boolean {
        if (!issuerRawBytes.contentEquals(issuer.subjectRawBytes)) return false
        val digest = BillingCrypto.sha256(tbsRawBytes)
        return when (signatureAlgorithmOid) {
            OID_ECDSA_WITH_SHA256 -> {
                val key = issuer.publicKey as? X509PublicKey.EcP256Key ?: return false
                EcP256.verifyDer(key.uncompressedPoint, digest, signatureBytes)
            }
            OID_SHA256_WITH_RSA -> {
                val key = issuer.publicKey as? X509PublicKey.RsaKey ?: return false
                RsaVerify.verifySha256Pkcs1v15(key.modulus, key.exponent, digest, signatureBytes)
            }
            else -> false
        }
    }

    companion object {
        const val OID_EC_PUBLIC_KEY = "1.2.840.10045.2.1"
        const val OID_PRIME256V1 = "1.2.840.10045.3.1.7"
        const val OID_RSA_ENCRYPTION = "1.2.840.113549.1.1.1"
        const val OID_ECDSA_WITH_SHA256 = "1.2.840.10045.4.3.2"
        const val OID_SHA256_WITH_RSA = "1.2.840.113549.1.1.11"
        const val OID_BASIC_CONSTRAINTS = "2.5.29.19"

        fun parse(der: ByteArray): X509Certificate {
            val root = Asn1Der.parseSingle(der)
            require(root.tag == Asn1Der.TAG_SEQUENCE) { "X.509 cert must be SEQUENCE" }
            val topFields = Asn1Der.parseSequence(root.content)
            require(topFields.size == 3) { "X.509 cert must have 3 top-level fields" }

            val tbsElement = topFields[0]
            require(tbsElement.tag == Asn1Der.TAG_SEQUENCE) { "tbsCertificate must be SEQUENCE" }
            val tbsRawBytes = root.content.copyOfRange(tbsElement.rawStart, tbsElement.rawEnd)

            val sigAlgElement = topFields[1]
            require(sigAlgElement.tag == Asn1Der.TAG_SEQUENCE)
            val sigAlgFields = Asn1Der.parseSequence(sigAlgElement.content)
            require(sigAlgFields.isNotEmpty())
            val sigAlgOid = Asn1Der.readOid(sigAlgFields[0])

            val signatureBytes = Asn1Der.readBitStringBytes(topFields[2])

            val tbsFields = Asn1Der.parseSequence(tbsElement.content)
            var idx = 0
            if (idx < tbsFields.size && tbsFields[idx].tag == Asn1Der.TAG_CONTEXT_EXPLICIT_0) {
                idx++ // optional version
            }
            require(idx + 5 < tbsFields.size) { "Incomplete tbsCertificate" }
            idx++ // serialNumber
            idx++ // signature algorithm inside TBS
            val issuerEl = tbsFields[idx++]
            val issuerRawBytes = tbsElement.content.copyOfRange(issuerEl.rawStart, issuerEl.rawEnd)

            val validityEl = tbsFields[idx++]
            val validityFields = Asn1Der.parseSequence(validityEl.content)
            require(validityFields.size == 2)
            val notBeforeMillis = parseAsn1TimeMillis(validityFields[0])
            val notAfterMillis = parseAsn1TimeMillis(validityFields[1])

            val subjectEl = tbsFields[idx++]
            val subjectRawBytes = tbsElement.content.copyOfRange(subjectEl.rawStart, subjectEl.rawEnd)

            val spkiEl = tbsFields[idx++]
            val publicKey = parseSubjectPublicKeyInfo(spkiEl)

            var isCa = false
            val extensionOids = linkedSetOf<String>()
            while (idx < tbsFields.size) {
                val field = tbsFields[idx++]
                if (field.tag == Asn1Der.TAG_CONTEXT_EXPLICIT_3) {
                    val extSeq = Asn1Der.parseSingle(field.content)
                    require(extSeq.tag == Asn1Der.TAG_SEQUENCE)
                    for (extEl in Asn1Der.parseSequence(extSeq.content)) {
                        require(extEl.tag == Asn1Der.TAG_SEQUENCE)
                        val parts = Asn1Der.parseSequence(extEl.content)
                        require(parts.size >= 2)
                        val oid = Asn1Der.readOid(parts[0])
                        extensionOids += oid
                        val octets = parts.last()
                        if (oid == OID_BASIC_CONSTRAINTS && octets.tag == Asn1Der.TAG_OCTET_STRING) {
                            val bcSeq = Asn1Der.parseSingle(octets.content)
                            if (bcSeq.tag == Asn1Der.TAG_SEQUENCE) {
                                val bcFields = Asn1Der.parseSequence(bcSeq.content)
                                if (bcFields.isNotEmpty() && bcFields[0].tag == Asn1Der.TAG_BOOLEAN) {
                                    isCa = bcFields[0].content.isNotEmpty() && bcFields[0].content[0] != 0.toByte()
                                }
                            }
                        }
                    }
                }
            }

            return X509Certificate(
                rawDer = der,
                tbsRawBytes = tbsRawBytes,
                issuerRawBytes = issuerRawBytes,
                subjectRawBytes = subjectRawBytes,
                notBeforeMillis = notBeforeMillis,
                notAfterMillis = notAfterMillis,
                publicKey = publicKey,
                signatureAlgorithmOid = sigAlgOid,
                signatureBytes = signatureBytes,
                isCa = isCa,
                extensionOids = extensionOids,
            )
        }

        private fun parseSubjectPublicKeyInfo(spki: Asn1Der.Element): X509PublicKey {
            require(spki.tag == Asn1Der.TAG_SEQUENCE)
            val fields = Asn1Der.parseSequence(spki.content)
            require(fields.size == 2)
            val algFields = Asn1Der.parseSequence(fields[0].content)
            require(algFields.isNotEmpty())
            val algOid = Asn1Der.readOid(algFields[0])
            val keyBits = Asn1Der.readBitStringBytes(fields[1])
            return when (algOid) {
                OID_EC_PUBLIC_KEY -> {
                    require(algFields.size >= 2) { "Missing EC curve parameter" }
                    val curveOid = Asn1Der.readOid(algFields[1])
                    require(curveOid == OID_PRIME256V1) { "Unsupported EC curve OID: $curveOid" }
                    require(EcP256.isValidPublicKey(keyBits)) { "Invalid P-256 public key" }
                    X509PublicKey.EcP256Key(keyBits)
                }
                OID_RSA_ENCRYPTION -> {
                    val rsaSeq = Asn1Der.parseSingle(keyBits)
                    require(rsaSeq.tag == Asn1Der.TAG_SEQUENCE)
                    val rsaFields = Asn1Der.parseSequence(rsaSeq.content)
                    require(rsaFields.size == 2)
                    val n = Asn1Der.readUnsignedInteger(rsaFields[0]) ?: error("Invalid RSA modulus")
                    val e = Asn1Der.readUnsignedInteger(rsaFields[1]) ?: error("Invalid RSA exponent")
                    X509PublicKey.RsaKey(n, e)
                }
                else -> error("Unsupported SubjectPublicKeyInfo OID: $algOid")
            }
        }

        /** 解析 UTCTime（`YYMMDDHHMMSSZ`）与 GeneralizedTime（`YYYYMMDDHHMMSSZ`）为 UTC epoch millis。 */
        internal fun parseAsn1TimeMillis(el: Asn1Der.Element): Long {
            val text = el.content.decodeToString()
            require(text.endsWith('Z')) { "Only UTC 'Z' X.509 time is supported: $text" }
            val digits = text.dropLast(1)
            val year: Int
            val pos: Int
            when (el.tag) {
                Asn1Der.TAG_UTC_TIME -> {
                    require(digits.length == 12) { "Invalid UTCTime: $text" }
                    val yy = digits.substring(0, 2).toInt()
                    year = if (yy >= 50) 1900 + yy else 2000 + yy
                    pos = 2
                }
                Asn1Der.TAG_GENERALIZED_TIME -> {
                    require(digits.length == 14) { "Invalid GeneralizedTime: $text" }
                    year = digits.substring(0, 4).toInt()
                    pos = 4
                }
                else -> throw IllegalArgumentException("Unsupported time tag: ${el.tag}")
            }
            val month = digits.substring(pos, pos + 2).toInt()
            val day = digits.substring(pos + 2, pos + 4).toInt()
            val hour = digits.substring(pos + 4, pos + 6).toInt()
            val minute = digits.substring(pos + 6, pos + 8).toInt()
            val second = digits.substring(pos + 8, pos + 10).toInt()
            require(month in 1..12 && day in 1..31 && hour in 0..23 && minute in 0..59 && second in 0..59) {
                "Invalid time fields: $text"
            }
            val days = daysFromCivil(year, month, day)
            return ((days * 86_400L + hour * 3600L + minute * 60L + second) * 1000L)
        }

        /** Howard Hinnant civil_from_days 的逆运算：公历年月日 → 1970-01-01 起的天数。 */
        private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
            val y = (if (month <= 2) year - 1 else year).toLong()
            val era = (if (y >= 0) y else y - 399) / 400
            val yoe = y - era * 400
            val m = month.toLong()
            val doy = (153 * (m + if (m > 2) -3 else 9) + 2) / 5 + day - 1
            val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
            return era * 146_097 + doe - 719_468
        }
    }
}
