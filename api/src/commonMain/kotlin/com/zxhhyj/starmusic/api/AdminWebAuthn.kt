package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.Sha256
import com.zxhhyj.starmusic.billing.EcdsaP256
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val PASSKEY_CHALLENGE_TTL_MILLIS: Long = 5L * 60 * 1000

// ---------------------------------------------------------------- Passkey HTTP DTOs

@Serializable
data class AdminPasskeyDto(
    val credentialId: String,
    val label: String,
    val createdAt: Long,
    val lastUsedAt: Long? = null,
)

@Serializable
data class AdminPasskeysResponse(
    val passkeys: List<AdminPasskeyDto>,
)

@Serializable
data class AdminPasskeyRegisterOptionsRequest(
    val label: String? = null,
)

@Serializable
data class AdminPasskeyRegisterOptionsResponse(
    val challenge: String,
    val rpId: String,
    val rpName: String,
    val userId: String,
    val userEmail: String,
    val excludeCredentialIds: List<String>,
)

@Serializable
data class AdminPasskeyRegisterVerifyRequest(
    val challenge: String,
    val label: String? = null,
    val credentialId: String,
    val clientDataJSON: String,
    val attestationObject: String,
    val transports: List<String> = emptyList(),
)

@Serializable
data class AdminPasskeyLoginOptionsRequest(
    val email: String? = null,
)

@Serializable
data class AdminPasskeyLoginOptionsResponse(
    val challenge: String,
    val rpId: String,
    val allowCredentialIds: List<String>,
)

@Serializable
data class AdminPasskeyLoginVerifyRequest(
    val challenge: String,
    val credentialId: String,
    val clientDataJSON: String,
    val authenticatorData: String,
    val signature: String,
)

// ---------------------------------------------------------------- WebAuthn 领域验签（纯 Kotlin，ES256 / P-256）

internal data class VerifiedRegistration(
    val credentialId: String,
    val publicKeyBase64Url: String,
    val signCount: Long,
)

internal data class VerifiedAssertion(
    val newSignCount: Long,
)

@Serializable
private data class WebAuthnClientData(
    val type: String,
    val challenge: String,
    val origin: String,
    val crossOrigin: Boolean? = null,
)

internal object AdminWebAuthnVerifier {

    private val json = Json { ignoreUnknownKeys = true }

    private const val FLAG_UP = 0x01
    private const val FLAG_AT = 0x40
    private const val MIN_AUTH_DATA_LEN = 37
    private const val MIN_ATTESTED_AUTH_DATA_LEN = 55

    /**
     * 从浏览器请求的 `Origin` 与 `Host` 严格推导 RP ID 与期望 Origin。
     *
     * 生产必须为 `https://<host>` 且与请求 Host 一致；仅 `localhost` / `127.0.0.1` 允许 `http://`。
     */
    fun resolveRpAndOrigin(originHeader: String?, requestHostHeader: String?): Pair<String, String>? {
        val origin = originHeader?.trim()?.trimEnd('/') ?: return null
        val schemeSep = origin.indexOf("://")
        if (schemeSep <= 0) return null
        val scheme = origin.substring(0, schemeSep).lowercase()
        val authority = origin.substring(schemeSep + 3)
        if (authority.isEmpty() || '/' in authority || '@' in authority) return null
        val rpId = extractHostname(authority)?.lowercase() ?: return null
        val isLocal = rpId == "localhost" || rpId == "127.0.0.1"
        if (scheme != "https" && !(scheme == "http" && isLocal)) return null
        val reqHost = requestHostHeader?.let { extractHostname(it.trim())?.lowercase() }
        if (!reqHost.isNullOrBlank() && reqHost != rpId) return null
        return rpId to origin
    }

    private fun extractHostname(authority: String): String? {
        if (authority.startsWith("[")) {
            val end = authority.indexOf(']')
            return if (end > 1) authority.substring(1, end) else null
        }
        val colon = authority.indexOf(':')
        val host = if (colon >= 0) authority.substring(0, colon) else authority
        return host.takeIf { it.isNotBlank() && it.all { c -> c.isLetterOrDigit() || c == '.' || c == '-' } }
    }

    fun verifyRegistration(
        expectedChallenge: String,
        expectedOrigin: String,
        expectedRpId: String,
        credentialId: String,
        clientDataJsonB64: String,
        attestationObjectB64: String,
    ): VerifiedRegistration {
        val clientDataBytes = Base64Url.decode(clientDataJsonB64)
        verifyClientData(clientDataBytes, "webauthn.create", expectedChallenge, expectedOrigin)

        val attestationBytes = Base64Url.decode(attestationObjectB64)
        val root = CborDecoder.decode(attestationBytes) as? CborValue.MapValue
            ?: throw IllegalArgumentException("attestationObject must be a CBOR map")
        val authData = (root.findText("authData") as? CborValue.BytesValue)?.bytes
            ?: throw IllegalArgumentException("missing authData in attestationObject")

        if (authData.size < MIN_ATTESTED_AUTH_DATA_LEN) {
            throw IllegalArgumentException("authData too short for attestation")
        }
        verifyRpIdHash(authData, expectedRpId)

        val flags = authData[32].toInt() and 0xFF
        if ((flags and FLAG_UP) == 0 || (flags and FLAG_AT) == 0) {
            throw IllegalArgumentException("authenticator flags missing UP or AT")
        }
        val signCount = readUInt32BE(authData, 33)
        val credIdLen = ((authData[53].toInt() and 0xFF) shl 8) or (authData[54].toInt() and 0xFF)
        if (credIdLen <= 0 || 55 + credIdLen >= authData.size) {
            throw IllegalArgumentException("invalid credentialId length")
        }
        val rawCredId = authData.copyOfRange(55, 55 + credIdLen)
        val encodedCredId = Base64Url.encode(rawCredId)
        if (credentialId.isNotBlank() && encodedCredId != credentialId) {
            throw IllegalArgumentException("credentialId mismatch")
        }

        val coseBytes = authData.copyOfRange(55 + credIdLen, authData.size)
        val coseMap = CborDecoder.decodeFirst(coseBytes) as? CborValue.MapValue
            ?: throw IllegalArgumentException("invalid COSE public key")
        val kty = (coseMap.findInt(1L) as? CborValue.IntValue)?.value
        val alg = (coseMap.findInt(3L) as? CborValue.IntValue)?.value
        val crv = (coseMap.findInt(-1L) as? CborValue.IntValue)?.value
        val x = (coseMap.findInt(-2L) as? CborValue.BytesValue)?.bytes
        val y = (coseMap.findInt(-3L) as? CborValue.BytesValue)?.bytes
        if (kty != 2L || alg != -7L || crv != 1L || x == null || y == null || x.size != 32 || y.size != 32) {
            throw IllegalArgumentException("unsupported COSE key (only ES256 P-256 is supported)")
        }
        val uncompressed = ByteArray(65)
        uncompressed[0] = 0x04
        x.copyInto(uncompressed, 1)
        y.copyInto(uncompressed, 33)
        if (!EcdsaP256.isValidPublicKey(uncompressed)) {
            throw IllegalArgumentException("invalid P-256 public key point")
        }
        return VerifiedRegistration(
            credentialId = encodedCredId,
            publicKeyBase64Url = Base64Url.encode(uncompressed),
            signCount = signCount,
        )
    }

    fun verifyAssertion(
        expectedChallenge: String,
        expectedOrigin: String,
        expectedRpId: String,
        storedPublicKeyB64: String,
        storedSignCount: Long,
        clientDataJsonB64: String,
        authenticatorDataB64: String,
        signatureB64: String,
    ): VerifiedAssertion {
        val clientDataBytes = Base64Url.decode(clientDataJsonB64)
        verifyClientData(clientDataBytes, "webauthn.get", expectedChallenge, expectedOrigin)

        val authData = Base64Url.decode(authenticatorDataB64)
        if (authData.size < MIN_AUTH_DATA_LEN) {
            throw IllegalArgumentException("authenticatorData too short")
        }
        verifyRpIdHash(authData, expectedRpId)

        val flags = authData[32].toInt() and 0xFF
        if ((flags and FLAG_UP) == 0) {
            throw IllegalArgumentException("user presence flag not set")
        }
        val signCount = readUInt32BE(authData, 33)
        if ((storedSignCount > 0L || signCount > 0L) && signCount <= storedSignCount) {
            throw IllegalArgumentException("authenticator signCount did not advance")
        }

        val publicKey = Base64Url.decode(storedPublicKeyB64)
        val signature = Base64Url.decode(signatureB64)

        val clientDataHash = Sha256.digest(clientDataBytes)
        val signedPayload = ByteArray(authData.size + clientDataHash.size)
        authData.copyInto(signedPayload, 0)
        clientDataHash.copyInto(signedPayload, authData.size)
        val digest = Sha256.digest(signedPayload)

        if (!EcdsaP256.verifyDer(publicKey, digest, signature)) {
            throw IllegalArgumentException("passkey signature verification failed")
        }
        return VerifiedAssertion(newSignCount = signCount)
    }

    private fun verifyClientData(
        clientDataBytes: ByteArray,
        expectedType: String,
        expectedChallenge: String,
        expectedOrigin: String,
    ) {
        val parsed = try {
            json.decodeFromString(WebAuthnClientData.serializer(), clientDataBytes.decodeToString())
        } catch (_: Exception) {
            throw IllegalArgumentException("malformed clientDataJSON")
        }
        if (parsed.type != expectedType) throw IllegalArgumentException("unexpected clientData type")
        if (parsed.challenge != expectedChallenge) throw IllegalArgumentException("challenge mismatch")
        if (parsed.origin.trimEnd('/') != expectedOrigin) throw IllegalArgumentException("origin mismatch")
        if (parsed.crossOrigin == true) throw IllegalArgumentException("cross-origin webauthn is forbidden")
    }

    private fun verifyRpIdHash(authData: ByteArray, rpId: String) {
        val expected = Sha256.digest(rpId.encodeToByteArray())
        var diff = 0
        for (i in 0 until 32) {
            diff = diff or ((authData[i].toInt() xor expected[i].toInt()) and 0xFF)
        }
        if (diff != 0) throw IllegalArgumentException("rpIdHash mismatch")
    }

    private fun readUInt32BE(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFFL) shl 24) or
            ((data[offset + 1].toLong() and 0xFFL) shl 16) or
            ((data[offset + 2].toLong() and 0xFFL) shl 8) or
            (data[offset + 3].toLong() and 0xFFL)
}

// ---------------------------------------------------------------- 精简 CBOR 解码器（RFC 8949，供 WebAuthn attestationObject 与 COSE 公钥使用）

internal sealed class CborValue {
    data class IntValue(val value: Long) : CborValue()
    data class BytesValue(val bytes: ByteArray) : CborValue()
    data class TextValue(val text: String) : CborValue()
    data class ArrayValue(val items: List<CborValue>) : CborValue()
    data class MapValue(val entries: List<Pair<CborValue, CborValue>>) : CborValue() {
        fun findText(key: String): CborValue? =
            entries.firstOrNull { (k, _) -> k is TextValue && k.text == key }?.second

        fun findInt(key: Long): CborValue? =
            entries.firstOrNull { (k, _) -> k is IntValue && k.value == key }?.second
    }
    data class SimpleValue(val raw: Int) : CborValue()
}

internal object CborDecoder {

    private const val MAX_DEPTH = 16

    fun decode(bytes: ByteArray): CborValue {
        val reader = Reader(bytes)
        return reader.readValue(0)
    }

    fun decodeFirst(bytes: ByteArray): CborValue {
        val reader = Reader(bytes)
        return reader.readValue(0)
    }

    private class Reader(private val data: ByteArray) {
        private var pos = 0

        fun readValue(depth: Int): CborValue {
            if (depth > MAX_DEPTH) throw IllegalArgumentException("CBOR nesting too deep")
            if (pos >= data.size) throw IllegalArgumentException("unexpected end of CBOR")
            val initial = data[pos++].toInt() and 0xFF
            val major = initial ushr 5
            val info = initial and 0x1F
            return when (major) {
                0 -> CborValue.IntValue(readLength(info))
                1 -> CborValue.IntValue(-1L - readLength(info))
                2 -> {
                    val len = readSafeIntLength(info)
                    val slice = readBytes(len)
                    CborValue.BytesValue(slice)
                }
                3 -> {
                    val len = readSafeIntLength(info)
                    val slice = readBytes(len)
                    CborValue.TextValue(slice.decodeToString())
                }
                4 -> {
                    val count = readSafeIntLength(info)
                    val list = ArrayList<CborValue>(count.coerceAtMost(256))
                    repeat(count) { list += readValue(depth + 1) }
                    CborValue.ArrayValue(list)
                }
                5 -> {
                    val count = readSafeIntLength(info)
                    val pairs = ArrayList<Pair<CborValue, CborValue>>(count.coerceAtMost(256))
                    repeat(count) {
                        val k = readValue(depth + 1)
                        val v = readValue(depth + 1)
                        pairs += k to v
                    }
                    CborValue.MapValue(pairs)
                }
                6 -> {
                    readLength(info)
                    readValue(depth + 1)
                }
                7 -> CborValue.SimpleValue(info)
                else -> throw IllegalArgumentException("unsupported CBOR major type: $major")
            }
        }

        private fun readSafeIntLength(info: Int): Int {
            val len = readLength(info)
            if (len < 0L || len > (data.size - pos).toLong()) {
                throw IllegalArgumentException("invalid CBOR length")
            }
            return len.toInt()
        }

        private fun readLength(info: Int): Long = when {
            info < 24 -> info.toLong()
            info == 24 -> readUInt(1)
            info == 25 -> readUInt(2)
            info == 26 -> readUInt(4)
            info == 27 -> readUInt(8)
            else -> throw IllegalArgumentException("indefinite CBOR length not supported")
        }

        private fun readUInt(byteCount: Int): Long {
            if (pos + byteCount > data.size) throw IllegalArgumentException("truncated CBOR integer")
            var result = 0L
            for (i in 0 until byteCount) {
                result = (result shl 8) or (data[pos++].toLong() and 0xFFL)
            }
            return result
        }

        private fun readBytes(len: Int): ByteArray {
            if (len < 0 || pos + len > data.size) throw IllegalArgumentException("truncated CBOR bytes")
            val out = data.copyOfRange(pos, pos + len)
            pos += len
            return out
        }
    }
}
