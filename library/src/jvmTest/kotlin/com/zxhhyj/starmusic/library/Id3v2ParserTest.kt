package com.zxhhyj.starmusic.library

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

class Id3v2ParserTest {

    private fun syncSafe(value: Int): ByteArray =
        byteArrayOf(((value shr 21) and 0x7F).toByte(), ((value shr 14) and 0x7F).toByte(),
            ((value shr 7) and 0x7F).toByte(), (value and 0x7F).toByte())

    private fun frameV3(id: String, payload: ByteArray): ByteArray =
        id.encodeToByteArray() +
                byteArrayOf((payload.size shr 24).toByte(), (payload.size shr 16).toByte(),
                    (payload.size shr 8).toByte(), payload.size.toByte()) +
                byteArrayOf(0, 0) + payload

    private fun frameV4(id: String, payload: ByteArray): ByteArray =
        id.encodeToByteArray() + syncSafe(payload.size) + byteArrayOf(0, 0) + payload

    private fun tag(major: Int, flags: Int, body: ByteArray): ByteArray =
        "ID3".encodeToByteArray() + byteArrayOf(major.toByte(), 0, flags.toByte()) + syncSafe(body.size) + body

    private fun utf8(text: String) = byteArrayOf(3) + text.encodeToByteArray()
    private fun latin1(text: String) = byteArrayOf(0) + ByteArray(text.length) { (text[it].code and 0xFF).toByte() }

    private fun utf16LeWithBom(text: String): ByteArray {
        val out = mutableListOf<Byte>(0xFF.toByte(), 0xFE.toByte())
        for (c in text) {
            out += (c.code and 0xFF).toByte()
            out += ((c.code shr 8) and 0xFF).toByte()
        }
        return byteArrayOf(1) + out.toByteArray()
    }

    @Test
    fun readsTitleArtistAlbumFromV23() {
        val body = frameV3("TIT2", utf8("晴天")) + frameV3("TPE1", utf8("周杰伦")) + frameV3("TALB", utf8("叶惠美"))
        val tags = Id3v2Parser.parse(tag(3, 0, body))
        assertEquals("晴天", tags?.title)
        assertEquals("周杰伦", tags?.artist)
        assertEquals("叶惠美", tags?.album)
    }

    @Test
    fun readsV24SyncsafeFrames() {
        val long = "标题".repeat(80)
        val body = frameV4("TIT2", utf8(long)) + frameV4("TPE1", utf8("Artist"))
        val tags = Id3v2Parser.parse(tag(4, 0, body))
        assertEquals(long, tags?.title)
        assertEquals("Artist", tags?.artist)
        assertNull(tags?.album)
    }

    @Test
    fun decodesLatin1AndUtf16() {
        val latin = Id3v2Parser.parse(tag(3, 0, frameV3("TIT2", latin1("Café"))))
        assertEquals("Café", latin?.title)
        val utf16 = Id3v2Parser.parse(tag(3, 0, frameV3("TPE1", utf16LeWithBom("夜曲"))))
        assertEquals("夜曲", utf16?.artist)
    }

    @Test
    fun readsV22ThreeCharacterFrames() {
        val payload = utf8("Old")
        val body = "TT2".encodeToByteArray() +
                byteArrayOf((payload.size shr 16).toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) +
                payload
        assertEquals("Old", Id3v2Parser.parse(tag(2, 0, body))?.title)
    }

    @Test
    fun skipsUnknownAndPaddedFrames() {
        val body = frameV3("TXXX", utf8("ignored")) + frameV3("TIT2", utf8("Real")) + ByteArray(16)
        assertEquals("Real", Id3v2Parser.parse(tag(3, 0, body))?.title)
    }

    @Test
    fun extractsEmbeddedCover() {
        val jpeg = ByteArray(4096) { (it % 251).toByte() }
        val payload = byteArrayOf(0) + "image/jpeg".encodeToByteArray() + byteArrayOf(0) + byteArrayOf(3) + byteArrayOf(0) + jpeg
        val tags = Id3v2Parser.parse(tag(3, 0, frameV3("TIT2", utf8("Song")) + frameV3("APIC", payload)))
        assertEquals("Song", tags?.title)
        assertEquals("image/jpeg", tags?.coverMime)
        assertContentEquals(jpeg, tags?.coverBytes)
    }

    @Test
    fun ignoresUnsupportedCoverFormat() {
        val payload = byteArrayOf(0) + "image/gif".encodeToByteArray() + byteArrayOf(0) + byteArrayOf(3) + byteArrayOf(0) + ByteArray(1024)
        val tags = Id3v2Parser.parse(tag(3, 0, frameV3("TIT2", utf8("Song")) + frameV3("APIC", payload)))
        assertEquals("Song", tags?.title)
        assertNull(tags?.coverBytes)
    }

    @Test
    fun returnsNullWithoutId3Header() {
        assertNull(Id3v2Parser.parse(ByteArray(64)))
        assertNull(Id3v2Parser.parse("ID3".encodeToByteArray()))
        assertNull(Id3v2Parser.parse(tag(3, 0, frameV3("TPE2", utf8("album artist only")))))
    }

    @Test
    fun toleratesTruncatedTag() {
        val full = tag(3, 0, frameV3("TIT2", utf8("Truncated")) + frameV3("TPE1", utf8("Artist")))
        val truncated = full.copyOf(full.size - 3)
        val tags = Id3v2Parser.parse(truncated)
        assertEquals("Truncated", tags?.title)
    }
}
