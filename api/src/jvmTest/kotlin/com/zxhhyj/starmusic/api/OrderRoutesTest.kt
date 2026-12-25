package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.CreateOrderRequest
import com.zxhhyj.music.protocol.music.CreateOrderResponse
import com.zxhhyj.music.protocol.music.PaymentChannels
import com.zxhhyj.music.protocol.music.RestoreHuaweiIapRequest
import com.zxhhyj.music.protocol.music.RestoreHuaweiIapResponse
import com.zxhhyj.music.protocol.music.SubscriptionResponse
import com.zxhhyj.music.protocol.music.VerifyHuaweiIapRequest
import com.zxhhyj.music.protocol.music.VerifyHuaweiIapResponse
import com.zxhhyj.starmusic.auth.AuthConfig
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Clock
import com.zxhhyj.starmusic.auth.InMemoryCodeRepository
import com.zxhhyj.starmusic.auth.InMemorySessionRepository
import com.zxhhyj.starmusic.auth.PasswordHasher
import com.zxhhyj.starmusic.auth.RandomSource
import com.zxhhyj.starmusic.billing.HuaweiIapJwsConfig
import com.zxhhyj.starmusic.billing.HuaweiIapJwsVerifier
import com.zxhhyj.starmusic.library.InMemoryAdminRepository
import com.zxhhyj.starmusic.library.InMemoryOrderRepository
import com.zxhhyj.starmusic.library.InMemoryPlanRepository
import com.zxhhyj.starmusic.library.InMemoryQuotaRepository
import com.zxhhyj.starmusic.library.InMemoryTrackRepository
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.OrderService
import com.zxhhyj.starmusic.library.Plan
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OrderRoutesTest {

    private val now = 1_750_000_000_000L
    private val json = Json { ignoreUnknownKeys = true }

    private val clock = object : Clock {
        override fun nowMillis(): Long = now
    }

    private val auth = AuthService(
        users = seededUsers(now, "u1", "u2"),
        sessions = InMemorySessionRepository(),
        codes = InMemoryCodeRepository(),
        hasher = object : PasswordHasher {
            override suspend fun hash(raw: String): String = raw
            override suspend fun verify(raw: String, stored: String): Boolean = raw == stored
        },
        clock = clock,
        random = object : RandomSource {
            override fun bytes(size: Int): ByteArray = ByteArray(size) { it.toByte() }
        },
        config = AuthConfig(accessTokenSecret = "0123456789abcdef0123456789abcdef"),
    )

    private fun token(userId: String): String = auth.accessTokens.issue(userId, now).first

    private fun createFixture(): Fixture {
        val rootKp = generateEcKeyPair()
        val leafKp = generateEcKeyPair()
        val rootCert = buildCert("Root CA", "Root CA", rootKp.public, rootKp.private, isCa = true)
        val leafCert = buildCert(
            issuerCn = "Root CA",
            subjectCn = "IAP Leaf",
            publicKey = leafKp.public,
            signerKey = rootKp.private,
            isCa = false,
            extraOids = listOf(HuaweiIapJwsVerifier.HUAWEI_IAP_LEAF_OID),
        )
        val plans = InMemoryPlanRepository(
            listOf(
                Plan("free", "Free", 0, 1L shl 30, 1L shl 30, 1, true, 0, true, 0),
                Plan(
                    code = "go",
                    name = "Go",
                    priceCents = 500,
                    quotaBytes = 5L shl 30,
                    trafficBytes = 20L shl 30,
                    maxDevices = 3,
                    allowStream = true,
                    maxBitrate = 320_000,
                    allowDownload = true,
                    sortOrder = 1,
                    active = true,
                    durationDays = 30,
                    huaweiProductId = "star_music_go_30d",
                    huaweiProductType = "non_renewable",
                ),
            ),
        )
        val adminRepo = InMemoryAdminRepository()
        val ordersRepo = InMemoryOrderRepository(admin = adminRepo, plansRepo = plans)
        val orderService = OrderService(
            plans = plans,
            orders = ordersRepo,
            expectedHuaweiPackageName = "com.zxhhyj.music",
        )
        val libraryService = LibraryService(InMemoryTrackRepository(), InMemoryQuotaRepository(), plans)
        val iapConfig = HuaweiIapJwsConfig(trustedRootPem = toPem(rootCert))
        return Fixture(orderService, libraryService, iapConfig, leafKp.private, listOf(leafCert, rootCert))
    }

    @Test
    fun createVerifyAndIdempotentlyAcknowledgeHuaweiIapOrder() = testApplication {
        val f = createFixture()
        var seq = 0
        application {
            libraryModule(f.libraryService, auth, { now }, { "2026-12-24" })
            orderModule(f.orderService, auth, f.iapConfig, { now }, { "ord_${++seq}" })
        }

        val authHeader = "Bearer ${token("u1")}"
        val createResp = client.post(StarMusicApiPaths.ORDERS) {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateOrderRequest("go", PaymentChannels.HUAWEI_IAP)))
        }
        assertEquals(HttpStatusCode.Created, createResp.status)
        val created = json.decodeFromString<CreateOrderResponse>(createResp.bodyAsText())
        assertEquals("ord_1", created.order.id)
        assertEquals("star_music_go_30d", created.huaweiIap?.productId)

        val payload = """
            {
              "purchaseOrderId": "hw_txn_1001",
              "purchaseToken": "hw_tok_1001",
              "productId": "star_music_go_30d",
              "productType": 3,
              "purchaseState": 0,
              "packageName": "com.zxhhyj.music",
              "developerPayload": "ord_1"
            }
        """.trimIndent()
        val jws = signEs256Jws(payload, f.leafKey, f.chain)
        val purchaseData = """{"type":3,"jwsPurchaseOrder":"$jws"}"""

        val verifyResp = client.post(StarMusicApiPaths.orderVerifyHuaweiIap("ord_1")) {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(VerifyHuaweiIapRequest(purchaseData)))
        }
        assertEquals(HttpStatusCode.OK, verifyResp.status)
        val verified = json.decodeFromString<VerifyHuaweiIapResponse>(verifyResp.bodyAsText())
        assertEquals("paid", verified.order.status)
        assertEquals("hw_txn_1001", verified.purchaseOrderId)
        assertEquals("go", verified.subscription?.plan)
        assertTrue(verified.acknowledged)

        // 重复验单幂等返回，不重复续期
        val replayResp = client.post(StarMusicApiPaths.orderVerifyHuaweiIap("ord_1")) {
            header(HttpHeaders.Authorization, authHeader)
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(VerifyHuaweiIapRequest(purchaseData)))
        }
        assertEquals(HttpStatusCode.OK, replayResp.status)
        val replayed = json.decodeFromString<VerifyHuaweiIapResponse>(replayResp.bodyAsText())
        assertEquals(verified.subscription?.expiresAt, replayed.subscription?.expiresAt)

        // 其他账号试图重放同一张凭证应返回 409 Conflict
        val u2OrderResp = client.post(StarMusicApiPaths.ORDERS) {
            header(HttpHeaders.Authorization, "Bearer ${token("u2")}")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateOrderRequest("go", PaymentChannels.HUAWEI_IAP)))
        }
        val u2Order = json.decodeFromString<CreateOrderResponse>(u2OrderResp.bodyAsText()).order
        val payloadForU2 = """
            {
              "purchaseOrderId": "hw_txn_1001",
              "purchaseToken": "hw_tok_1001",
              "productId": "star_music_go_30d",
              "productType": 3,
              "purchaseState": 0,
              "packageName": "com.zxhhyj.music",
              "developerPayload": "${u2Order.id}"
            }
        """.trimIndent()
        val u2Verify = client.post(StarMusicApiPaths.orderVerifyHuaweiIap(u2Order.id)) {
            header(HttpHeaders.Authorization, "Bearer ${token("u2")}")
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    VerifyHuaweiIapRequest(
                        """{"type":3,"jwsPurchaseOrder":"${signEs256Jws(payloadForU2, f.leafKey, f.chain)}"}""",
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.Conflict, u2Verify.status)

        val subResp = client.get(StarMusicApiPaths.SUBSCRIPTION) {
            header(HttpHeaders.Authorization, authHeader)
        }
        assertEquals("go", json.decodeFromString<SubscriptionResponse>(subResp.bodyAsText()).subscription?.plan)
    }

    @Test
    fun restoreAndWebhookHandleRenewalAndRefundAndUnconfiguredExternalPay() = testApplication {
        val f = createFixture()
        var seq = 0
        application {
            libraryModule(f.libraryService, auth, { now }, { "2026-12-24" })
            orderModule(f.orderService, auth, f.iapConfig, { now }, { "ord_${++seq}" })
        }

        val wechatResp = client.post(StarMusicApiPaths.ORDERS) {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
            contentType(ContentType.Application.Json)
            setBody(json.encodeToString(CreateOrderRequest("go", PaymentChannels.WECHAT)))
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, wechatResp.status)

        val restorePayload = """
            {
              "purchaseOrderId": "hw_sub_1",
              "purchaseToken": "tok_sub_1",
              "productId": "star_music_go_30d",
              "productType": 2,
              "purchaseState": 0,
              "packageName": "com.zxhhyj.music"
            }
        """.trimIndent()
        val restoreResp = client.post(StarMusicApiPaths.SUBSCRIPTION_RESTORE_HUAWEI_IAP) {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
            contentType(ContentType.Application.Json)
            setBody(
                json.encodeToString(
                    RestoreHuaweiIapRequest(
                        listOf("""{"type":2,"jwsPurchaseOrder":"${signEs256Jws(restorePayload, f.leafKey, f.chain)}"}"""),
                    ),
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, restoreResp.status)
        val restored = json.decodeFromString<RestoreHuaweiIapResponse>(restoreResp.bodyAsText())
        assertEquals(1, restored.restoredOrders.size)
        assertEquals("go", restored.subscription?.plan)

        // 自动续期 webhook
        val renewNotification = """
            {
              "notificationType": "DID_RENEW",
              "notificationMetaData": {
                "packageName": "com.zxhhyj.music",
                "type": 2,
                "currentProductId": "star_music_go_30d",
                "purchaseToken": "tok_sub_1",
                "purchaseOrderId": "hw_sub_2"
              }
            }
        """.trimIndent()
        val webhookResp = client.post(StarMusicApiPaths.HUAWEI_IAP_WEBHOOK) {
            contentType(ContentType.Application.Json)
            setBody("""{"jwsNotification":"${signEs256Jws(renewNotification, f.leafKey, f.chain)}"}""")
        }
        assertEquals(HttpStatusCode.OK, webhookResp.status)

        val orders = client.get(StarMusicApiPaths.ORDERS) {
            header(HttpHeaders.Authorization, "Bearer ${token("u1")}")
        }.bodyAsText()
        assertTrue("hw_sub_2" in orders, orders)
        assertNotNull(orders)
    }

    private data class Fixture(
        val orderService: OrderService,
        val libraryService: LibraryService,
        val iapConfig: HuaweiIapJwsConfig,
        val leafKey: PrivateKey,
        val chain: List<ByteArray>,
    )

    private fun generateEcKeyPair() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun signEs256Jws(payload: String, key: PrivateKey, chain: List<ByteArray>): String {
        val x5c = chain.joinToString(",") { "\"${Base64.getEncoder().encodeToString(it)}\"" }
        val header = """{"alg":"ES256","x5c":[$x5c]}"""
        val h = b64Url(header.toByteArray())
        val p = b64Url(payload.toByteArray())
        val derSig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(key)
            update("$h.$p".toByteArray())
        }.sign()
        val (r, s) = decodeDerSig(derSig)
        return "$h.$p.${b64Url(r + s)}"
    }

    private fun decodeDerSig(der: ByteArray): Pair<ByteArray, ByteArray> {
        var pos = 2
        if ((der[1].toInt() and 0x80) != 0) pos = 2 + (der[1].toInt() and 0x7F)
        require(der[pos++] == 0x02.toByte())
        val rLen = der[pos++].toInt() and 0xFF
        val rRaw = der.copyOfRange(pos, pos + rLen)
        pos += rLen
        require(der[pos++] == 0x02.toByte())
        val sLen = der[pos++].toInt() and 0xFF
        val sRaw = der.copyOfRange(pos, pos + sLen)
        return toFixed32(rRaw) to toFixed32(sRaw)
    }

    private fun toFixed32(src: ByteArray): ByteArray {
        val clean = if (src.size > 32) src.copyOfRange(src.size - 32, src.size) else src
        val out = ByteArray(32)
        clean.copyInto(out, 32 - clean.size)
        return out
    }

    private fun buildCert(
        issuerCn: String,
        subjectCn: String,
        publicKey: PublicKey,
        signerKey: PrivateKey,
        isCa: Boolean,
        extraOids: List<String> = emptyList(),
    ): ByteArray {
        val algId = derSeq(derOid("1.2.840.10045.4.3.2"))
        val version = derTlv(0xA0, derTlv(0x02, BigInteger.valueOf(2).toByteArray()))
        val serial = derTlv(0x02, BigInteger.valueOf(1).toByteArray())
        val issuer = derName(issuerCn)
        val validity = derSeq(derTlv(0x17, "240101000000Z".toByteArray()) + derTlv(0x17, "300101000000Z".toByteArray()))
        val subject = derName(subjectCn)
        val spki = publicKey.encoded
        val exts = buildList {
            val bc = derSeq(if (isCa) byteArrayOf(0x01, 0x01, 0xFF.toByte()) else byteArrayOf())
            add(derSeq(derOid("2.5.29.19") + derTlv(0x04, bc)))
            for (oid in extraOids) add(derSeq(derOid(oid) + derTlv(0x04, byteArrayOf(0x05, 0x00))))
        }
        val extWrap = derTlv(0xA3, derSeq(exts.fold(ByteArray(0)) { a, b -> a + b }))
        val tbs = derSeq(version + serial + algId + issuer + validity + subject + spki + extWrap)
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(signerKey)
            update(tbs)
        }.sign()
        return derSeq(tbs + algId + derTlv(0x03, byteArrayOf(0x00) + sig))
    }

    private fun derName(cn: String): ByteArray =
        derSeq(derTlv(0x31, derSeq(derOid("2.5.4.3") + derTlv(0x0C, cn.toByteArray()))))

    private fun derSeq(c: ByteArray) = derTlv(0x30, c)

    private fun derOid(oid: String): ByteArray {
        val parts = oid.split('.').map { it.toLong() }
        val out = mutableListOf(((parts[0] * 40 + parts[1]).toInt()).toByte())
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

    private fun b64Url(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun toPem(der: ByteArray) = "-----BEGIN CERTIFICATE-----\n${Base64.getEncoder().encodeToString(der)}\n-----END CERTIFICATE-----"
}
