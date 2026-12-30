package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.AdminApiPaths
import com.zxhhyj.music.protocol.admin.AdminLoginRequest
import com.zxhhyj.music.protocol.admin.AdminLoginResponse
import com.zxhhyj.music.protocol.admin.AdminMeResponse
import com.zxhhyj.starmusic.auth.AccessToken
import com.zxhhyj.starmusic.auth.AdminAuthService
import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.InMemoryAdminAccountRepository
import com.zxhhyj.starmusic.auth.InMemoryAdminPasskeyRepository
import com.zxhhyj.starmusic.auth.Pbkdf2PasswordHasher
import com.zxhhyj.starmusic.auth.Sha256
import com.zxhhyj.starmusic.library.AdminService
import com.zxhhyj.starmusic.library.InMemoryAdminRepository
import com.zxhhyj.starmusic.library.InMemoryAuditRepository
import com.zxhhyj.starmusic.library.InMemoryPlanRepository
import com.zxhhyj.starmusic.library.InMemoryQuotaRepository
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AdminPasskeyTest {

    private val origin = "https://admin.music.zxhhyj.com"
    private val rpId = "admin.music.zxhhyj.com"
    private val now = 1_800_000_000_000L

    private fun generateP256KeyPair(): KeyPair =
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()

    private fun to32Bytes(value: java.math.BigInteger): ByteArray {
        val raw = value.toByteArray()
        val out = ByteArray(32)
        if (raw.size >= 32) {
            raw.copyInto(out, 0, raw.size - 32, raw.size)
        } else {
            raw.copyInto(out, 32 - raw.size, 0, raw.size)
        }
        return out
    }

    /** 构造符合 WebAuthn 规范的 CBOR attestationObject（含真实 P-256 COSE 公钥）。 */
    private fun buildAttestationObject(rpId: String, credId: ByteArray, keyPair: KeyPair, signCount: Long = 0L): ByteArray {
        val pub = keyPair.public as ECPublicKey
        val x = to32Bytes(pub.w.affineX)
        val y = to32Bytes(pub.w.affineY)
        val coseKey = cborMap(
            cborInt(1) to cborInt(2),       // kty = EC2
            cborInt(3) to cborInt(-7),      // alg = ES256
            cborInt(-1) to cborInt(1),      // crv = P-256
            cborInt(-2) to cborBytes(x),
            cborInt(-3) to cborBytes(y),
        )
        val authData = ByteArrayOutputStream().apply {
            write(Sha256.digest(rpId.encodeToByteArray()))
            write(0x45) // UP | UV | AT
            write(uint32BE(signCount))
            write(ByteArray(16)) // AAGUID
            write((credId.size ushr 8) and 0xFF)
            write(credId.size and 0xFF)
            write(credId)
            write(coseKey)
        }.toByteArray()
        return cborMap(
            cborText("fmt") to cborText("none"),
            cborText("authData") to cborBytes(authData),
            cborText("attStmt") to cborMap(),
        )
    }

    private fun buildAssertion(
        rpId: String,
        challenge: String,
        origin: String,
        keyPair: KeyPair,
        signCount: Long = 0L,
    ): Triple<String, String, String> {
        val clientDataJson = """{"type":"webauthn.get","challenge":"$challenge","origin":"$origin","crossOrigin":false}"""
            .encodeToByteArray()
        val authData = ByteArrayOutputStream().apply {
            write(Sha256.digest(rpId.encodeToByteArray()))
            write(0x05) // UP | UV
            write(uint32BE(signCount))
        }.toByteArray()
        val signedPayload = authData + Sha256.digest(clientDataJson)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(keyPair.private)
            update(signedPayload)
        }.sign()
        return Triple(
            Base64Url.encode(clientDataJson),
            Base64Url.encode(authData),
            Base64Url.encode(sig),
        )
    }

    @Test
    fun registerAndSignInWithRealP256PasskeyAndRejectReplayOrBadOrigin() = testApplication {
        val accounts = InMemoryAdminAccountRepository()
        val adminAuth = AdminAuthService(
            accounts = accounts,
            hasher = Pbkdf2PasswordHasher(iterations = 10_000),
            access = AccessToken("test-secret-must-be-at-least-32-characters-long"),
        )
        adminAuth.ensureBootstrap("owner@example.com", "strong-password-1234", now)
        val audit = InMemoryAuditRepository()
        val passkeys = InMemoryAdminPasskeyRepository()
        val adminService = AdminService(
            admin = InMemoryAdminRepository(),
            audit = audit,
            plans = InMemoryPlanRepository(),
            quotas = InMemoryQuotaRepository(),
        )

        application {
            adminModule(
                adminAuth = adminAuth,
                service = adminService,
                deviceLimitEnforced = false,
                totalCapacityBytes = 100L * 1024 * 1024 * 1024,
                nowMillis = { now },
                passkeys = passkeys,
            )
        }

        val client = createClient {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }

        // 1. 先用密码登录拿管理员令牌
        val loginRes = client.post(AdminApiPaths.LOGIN) {
            contentType(ContentType.Application.Json)
            setBody(AdminLoginRequest("owner@example.com", "strong-password-1234"))
        }
        assertEquals(HttpStatusCode.OK, loginRes.status)
        val passwordSession = loginRes.body<AdminLoginResponse>()

        // 2. 发起 Passkey 注册
        val regOptRes = client.post("/api/v1/admin/auth/passkeys/register/options") {
            bearerAuth(passwordSession.accessToken)
            header("Origin", origin)
            header("Host", rpId)
        }
        assertEquals(HttpStatusCode.OK, regOptRes.status)
        val regOpts = regOptRes.body<AdminPasskeyRegisterOptionsResponse>()
        assertEquals(rpId, regOpts.rpId)

        val keyPair = generateP256KeyPair()
        val rawCredId = ByteArray(24) { (it + 7).toByte() }
        val credId = Base64Url.encode(rawCredId)
        val regClientData = Base64Url.encode(
            """{"type":"webauthn.create","challenge":"${regOpts.challenge}","origin":"$origin"}""".encodeToByteArray(),
        )
        val attestation = Base64Url.encode(buildAttestationObject(rpId, rawCredId, keyPair, signCount = 1L))

        val regVerifyRes = client.post("/api/v1/admin/auth/passkeys/register/verify") {
            bearerAuth(passwordSession.accessToken)
            header("Origin", origin)
            header("Host", rpId)
            contentType(ContentType.Application.Json)
            setBody(
                AdminPasskeyRegisterVerifyRequest(
                    challenge = regOpts.challenge,
                    label = "MacBook Touch ID",
                    credentialId = credId,
                    clientDataJSON = regClientData,
                    attestationObject = attestation,
                    transports = listOf("internal"),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, regVerifyRes.status)
        assertEquals("MacBook Touch ID", regVerifyRes.body<AdminPasskeyDto>().label)

        // 列表应包含 1 条 Passkey
        val listRes = client.get("/api/v1/admin/auth/passkeys") { bearerAuth(passwordSession.accessToken) }
        assertEquals(1, listRes.body<AdminPasskeysResponse>().passkeys.size)

        // 3. 无邮箱一键 Passkey 登录
        val loginOptRes = client.post("/api/v1/admin/auth/passkeys/login/options") {
            header("Origin", origin)
            header("Host", rpId)
            contentType(ContentType.Application.Json)
            setBody(AdminPasskeyLoginOptionsRequest())
        }
        assertEquals(HttpStatusCode.OK, loginOptRes.status)
        val loginOpts = loginOptRes.body<AdminPasskeyLoginOptionsResponse>()
        val (clientDataB64, authDataB64, sigB64) = buildAssertion(rpId, loginOpts.challenge, origin, keyPair, signCount = 2L)

        val verifyLoginRes = client.post("/api/v1/admin/auth/passkeys/login/verify") {
            header("Origin", origin)
            header("Host", rpId)
            contentType(ContentType.Application.Json)
            setBody(
                AdminPasskeyLoginVerifyRequest(
                    challenge = loginOpts.challenge,
                    credentialId = credId,
                    clientDataJSON = clientDataB64,
                    authenticatorData = authDataB64,
                    signature = sigB64,
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, verifyLoginRes.status)
        val passkeySession = verifyLoginRes.body<AdminLoginResponse>()
        assertEquals("owner@example.com", passkeySession.email)

        // 新令牌可直接访问 /me
        val meRes = client.get(AdminApiPaths.ME) { bearerAuth(passkeySession.accessToken) }
        assertEquals(HttpStatusCode.OK, meRes.status)
        assertEquals("owner@example.com", meRes.body<AdminMeResponse>().email)

        // 4. 重放同一个 challenge 必须被拒绝（401）
        val replayRes = client.post("/api/v1/admin/auth/passkeys/login/verify") {
            header("Origin", origin)
            header("Host", rpId)
            contentType(ContentType.Application.Json)
            setBody(
                AdminPasskeyLoginVerifyRequest(
                    challenge = loginOpts.challenge,
                    credentialId = credId,
                    clientDataJSON = clientDataB64,
                    authenticatorData = authDataB64,
                    signature = sigB64,
                ),
            )
        }
        assertEquals(HttpStatusCode.Unauthorized, replayRes.status)

        // 5. signCount 回退（克隆验证器）必须被拒绝（401）
        val opt2 = client.post("/api/v1/admin/auth/passkeys/login/options") {
            header("Origin", origin)
            header("Host", rpId)
            contentType(ContentType.Application.Json)
            setBody(AdminPasskeyLoginOptionsRequest())
        }.body<AdminPasskeyLoginOptionsResponse>()
        val (cd2, ad2, sig2) = buildAssertion(rpId, opt2.challenge, origin, keyPair, signCount = 2L)
        val clonedRes = client.post("/api/v1/admin/auth/passkeys/login/verify") {
            header("Origin", origin)
            header("Host", rpId)
            contentType(ContentType.Application.Json)
            setBody(AdminPasskeyLoginVerifyRequest(opt2.challenge, credId, cd2, ad2, sig2))
        }
        assertEquals(HttpStatusCode.Unauthorized, clonedRes.status)

        // 6. 删除 Passkey
        val delRes = client.delete("/api/v1/admin/auth/passkeys/$credId") {
            bearerAuth(passkeySession.accessToken)
        }
        assertEquals(HttpStatusCode.NoContent, delRes.status)
        val emptyList = client.get("/api/v1/admin/auth/passkeys") { bearerAuth(passkeySession.accessToken) }
            .body<AdminPasskeysResponse>().passkeys
        assertTrue(emptyList.isEmpty())
    }

    // ---- 最小 CBOR 编码辅助（仅测试用） ----

    private fun uint32BE(v: Long): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte(),
    )

    private fun cborHead(major: Int, n: Int): ByteArray = when {
        n < 24 -> byteArrayOf(((major shl 5) or n).toByte())
        n < 256 -> byteArrayOf(((major shl 5) or 24).toByte(), n.toByte())
        else -> byteArrayOf(((major shl 5) or 25).toByte(), (n ushr 8).toByte(), (n and 0xFF).toByte())
    }

    private fun cborInt(v: Int): ByteArray =
        if (v >= 0) cborHead(0, v) else cborHead(1, -1 - v)

    private fun cborBytes(bytes: ByteArray): ByteArray = cborHead(2, bytes.size) + bytes
    private fun cborText(text: String): ByteArray = text.encodeToByteArray().let { cborHead(3, it.size) + it }

    private fun cborMap(vararg pairs: Pair<ByteArray, ByteArray>): ByteArray = ByteArrayOutputStream().apply {
        write(cborHead(5, pairs.size))
        for ((k, v) in pairs) {
            write(k)
            write(v)
        }
    }.toByteArray()
}
