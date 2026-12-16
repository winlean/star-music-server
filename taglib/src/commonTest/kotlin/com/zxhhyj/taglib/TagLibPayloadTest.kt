package com.zxhhyj.taglib

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** 仅验证跨平台后端传输解码，不在测试或生产中另写音频解析器。 / Tests only shared backend-payload decoding without introducing an audio parser in tests or production. */
class TagLibPayloadTest {
    @Test
    fun decodesUnicodeLyricsEncoderAndEveryAudioProperty() {
        val metadata = assertNotNull(
            decodeTagLibPayload(
                """
                {
                  "title": "  中文标题 😀  ",
                  "artist": "艺术家 Καλλιτέχνης",
                  "album": "专辑 Album",
                  "genre": "测试 / Test",
                  "lyrics": "[00:01.00]第一行 中文 😀\n[00:02.00]العربية",
                  "encoder": "TagLib 编码器 😀",
                  "durationMs": 60001,
                  "bitrateKbps": 320,
                  "sampleRateHz": 48000,
                  "channels": 2,
                  "bitDepth": 24,
                  "futureField": {"ignored": true}
                }
                """.trimIndent(),
            ),
        )

        assertEquals("中文标题 😀", metadata.title)
        assertEquals("艺术家 Καλλιτέχνης", metadata.artist)
        assertEquals("专辑 Album", metadata.album)
        assertEquals("测试 / Test", metadata.genre)
        assertEquals("[00:01.00]第一行 中文 😀\n[00:02.00]العربية", metadata.lyrics)
        assertEquals("TagLib 编码器 😀", metadata.encoder)
        assertEquals(60_001L, metadata.durationMs)
        assertEquals(320, metadata.bitrateKbps)
        assertEquals(48_000, metadata.sampleRateHz)
        assertEquals(2, metadata.channels)
        assertEquals(24, metadata.bitDepth)
        assertNull(metadata.coverBytes)
        assertNull(metadata.coverMimeType)
    }

    @Test
    fun preservesBinaryArtworkBytesAndMimeWithoutReencoding() {
        val metadata = assertNotNull(
            decodeTagLibPayload("""{"coverBase64":"AH+A/w==","coverMime":" image/png "}"""),
        )

        assertContentEquals(byteArrayOf(0, 0x7f, 0x80.toByte(), 0xff.toByte()), metadata.coverBytes)
        assertEquals("image/png", metadata.coverMimeType)
    }

    @Test
    fun normalizesBlankStringsAndInvalidAudioValuesToUnknown() {
        val metadata = assertNotNull(
            decodeTagLibPayload(
                """
                {
                  "title": "\u0000中文 😀\u0000",
                  "artist": "  ",
                  "album": "\u0000",
                  "genre": "\n\t",
                  "lyrics": "   ",
                  "encoder": "\u0000",
                  "durationMs": -1,
                  "bitrateKbps": 0,
                  "sampleRateHz": -44100,
                  "channels": 0,
                  "bitDepth": -16
                }
                """.trimIndent(),
            ),
        )

        assertEquals("中文 😀", metadata.title)
        assertNull(metadata.artist)
        assertNull(metadata.album)
        assertNull(metadata.genre)
        assertNull(metadata.lyrics)
        assertNull(metadata.encoder)
        assertNull(metadata.durationMs)
        assertNull(metadata.bitrateKbps)
        assertNull(metadata.sampleRateHz)
        assertNull(metadata.channels)
        assertNull(metadata.bitDepth)
    }

    @Test
    fun acceptsAnEmptyMetadataObjectAndARealZeroDuration() {
        assertEquals(TagLibMetadata(), decodeTagLibPayload("{}"))
        val metadata = assertNotNull(decodeTagLibPayload("""{"durationMs":0}"""))
        assertEquals(0L, metadata.durationMs)
    }

    @Test
    fun doesNotExposeArtworkMimeWithoutNonemptyArtwork() {
        for (payload in listOf(
            """{"coverMime":"image/png"}""",
            """{"coverBase64":null,"coverMime":"image/png"}""",
            """{"coverBase64":"","coverMime":"image/png"}""",
        )) {
            val metadata = assertNotNull(decodeTagLibPayload(payload), payload)
            assertNull(metadata.coverBytes, payload)
            assertNull(metadata.coverMimeType, payload)
        }
    }

    @Test
    fun rejectsEmptyMalformedOrWronglyTypedPayloads() {
        for (payload in listOf(
            "",
            "   ",
            "null",
            "[]",
            "\"not an object\"",
            "{",
            """{"durationMs":"not a number"}""",
            """{"channels":2147483648}""",
            """{"title":{}}""",
            """{"coverBase64":"%not-base64%","coverMime":"image/png"}""",
        )) {
            assertNull(decodeTagLibPayload(payload), "Unexpected metadata for payload: $payload")
        }
    }
}
