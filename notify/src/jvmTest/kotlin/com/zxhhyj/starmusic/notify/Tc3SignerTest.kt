package com.zxhhyj.starmusic.notify

import kotlin.test.Test
import kotlin.test.assertEquals

class Tc3SignerTest {

    /** RFC 4231 case 1 —— 保证 HMAC 本身对。 */
    @Test
    fun hmacMatchesRfc4231Case1() {
        assertEquals(
            "b0344c61d8db38535ca8afceaf0bf12b881dc200c9833da726e9376c2e32cff7",
            Hmac.sha256Hex(ByteArray(20) { 0x0b }, "Hi There".encodeToByteArray()),
        )
    }

    /** RFC 4231 case 2。 */
    @Test
    fun hmacMatchesRfc4231Case2() {
        assertEquals(
            "5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843",
            Hmac.sha256Hex("Jefe".encodeToByteArray(), "what do ya want for nothing?".encodeToByteArray()),
        )
    }

    /** 固定输入下的签名，与独立实现（Python）算出的值对齐。 */
    @Test
    fun signatureMatchesGoldenValue() {
        val headers = Tc3Signer.sign(
            secretId = "AKIDEXAMPLE",
            secretKey = "SECRETKEY",
            service = "ses",
            host = "ses.tencentcloudapi.com",
            action = "SendEmail",
            version = "2020-10-02",
            region = "ap-guangzhou",
            payload = """{"EmailIdentity": "xinxiu2.com"}""",
            timestampSeconds = 1_700_000_000,
        )
        assertEquals(
            "TC3-HMAC-SHA256 Credential=AKIDEXAMPLE/2023-11-14/ses/tc3_request, " +
                    "SignedHeaders=content-type;host, " +
                    "Signature=7587c8af3e1145396f35798b7372c1135bc1393b8ec5ab6d55ecd9d7a002de90",
            headers.authorization,
        )
    }

    @Test
    fun utcDateHandlesEpochAndLeapYear() {
        assertEquals("1970-01-01", Tc3Signer.utcDate(0))
        assertEquals("2024-02-29", Tc3Signer.utcDate(1_709_164_800))
        assertEquals("2023-11-14", Tc3Signer.utcDate(1_700_000_000))
    }
}
