package com.zxhhyj.taglib

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 仅验证跨平台写入传输编解码，不在测试中另写音频解析器。 / Tests only the shared write-transport codec without adding an audio parser in tests. */
class TagLibWritePayloadTest {
    @Test
    fun encodesOnlyProvidedFieldsAndCoverBase64() {
        val json = encodeTagLibWritePayload(
            TagLibPatch(
                title = "标题 😀",
                lyrics = "",
                coverBytes = byteArrayOf(0, 0x7f, 0x80.toByte(), 0xff.toByte()),
                coverMimeType = "image/png",
            ),
        )

        assertTrue("\"title\":\"标题 😀\"" in json, json)
        assertTrue("\"lyrics\":\"\"" in json, json)
        assertTrue("\"coverBase64\":\"AH+A/w==\"" in json, json)
        assertTrue("\"coverMime\":\"image/png\"" in json, json)
        assertFalse("artist" in json, json)
        assertFalse("album" in json, json)
        assertFalse("genre" in json, json)
    }

    @Test
    fun rejectsArtworkWithoutMimeAndMimeWithoutArtwork() {
        assertFailsWith<IllegalArgumentException> {
            encodeTagLibWritePayload(TagLibPatch(coverBytes = byteArrayOf(1, 2, 3)))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeTagLibWritePayload(TagLibPatch(coverBytes = ByteArray(0), coverMimeType = "image/png"))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeTagLibWritePayload(TagLibPatch(coverMimeType = "image/png"))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeTagLibWritePayload(TagLibPatch(coverBytes = byteArrayOf(1), coverMimeType = "text/plain"))
        }
    }

    @Test
    fun trimsTextLikeTheReadPathAndTreatsBlanksAsClear() {
        val trimmed = encodeTagLibWritePayload(TagLibPatch(title = "  标题 😀  ", lyrics = "\n[00:01.00]歌词\n"))
        assertTrue("\"title\":\"标题 😀\"" in trimmed, trimmed)
        assertTrue("\"lyrics\":\"[00:01.00]歌词\"" in trimmed, trimmed)

        val blank = encodeTagLibWritePayload(TagLibPatch(title = "   ", artist = "\t\n"))
        assertTrue("\"title\":\"\"" in blank, blank)
        assertTrue("\"artist\":\"\"" in blank, blank)
    }

    @Test
    fun rejectsNulInTextFields() {
        assertFailsWith<IllegalArgumentException> {
            encodeTagLibWritePayload(TagLibPatch(title = "bad\u0000title"))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeTagLibWritePayload(TagLibPatch(lyrics = "bad\u0000lyrics"))
        }
    }

    @Test
    fun decodesSuccessMetadataAndUpdatedBytes() {
        val result = decodeTagLibWriteResult(
            """
            {"status":0,"metadata":{"title":"歌名 😀","artist":"Artist","lyrics":"[00:01.00]第一行","durationMs":1234},"bytesBase64":"AQID"}
            """.trimIndent(),
        )

        val success = assertIs<TagLibWriteResult.Success>(result)
        assertEquals("歌名 😀", success.metadata.title)
        assertEquals("Artist", success.metadata.artist)
        assertEquals("[00:01.00]第一行", success.metadata.lyrics)
        assertEquals(1234L, success.metadata.durationMs)
        assertContentEquals(byteArrayOf(1, 2, 3), success.bytes)
    }

    @Test
    fun decodesSuccessWithoutBytesForPathWrites() {
        val success = assertIs<TagLibWriteResult.Success>(
            decodeTagLibWriteResult("""{"status":0,"metadata":{"title":"x"}}"""),
        )
        assertNull(success.bytes)
    }

    @Test
    fun mapsUnsupportedAndFailureStatuses() {
        val unsupported = assertIs<TagLibWriteResult.UnsupportedFormat>(
            decodeTagLibWriteResult("""{"status":2,"message":"This format cannot store the field LYRICS"}"""),
        )
        assertEquals("This format cannot store the field LYRICS", unsupported.reason)

        val failure = assertIs<TagLibWriteResult.Failure>(
            decodeTagLibWriteResult("""{"status":3,"message":"TagLib could not save the tags"}"""),
        )
        assertEquals("TagLib could not save the tags", failure.message)

        val invalid = assertIs<TagLibWriteResult.Failure>(decodeTagLibWriteResult("""{"status":1,"message":"bad"}"""))
        assertEquals("bad", invalid.message)
    }

    @Test
    fun rejectsMalformedOrContradictoryWriteResults() {
        for (payload in listOf(
            "",
            "{",
            "null",
            "[]",
            """{"status":0}""",
            """{"status":0,"metadata":{"title":"x"},"bytesBase64":"%%%"}""",
        )) {
            val result = decodeTagLibWriteResult(payload)
            assertIs<TagLibWriteResult.Failure>(result, payload)
        }
        val unknown = assertIs<TagLibWriteResult.Failure>(decodeTagLibWriteResult("""{"status":42,"message":"future"}"""))
        assertEquals("future", unknown.message)
    }
}
