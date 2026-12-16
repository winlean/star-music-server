package com.zxhhyj.starmusic.library

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 构造各容器的最小合法文件头，验证嗅探与标签解析。 */
class AudioProbeTest {

    // ---------- 构造工具 ----------

    private fun le16(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte())

    private fun le32(v: Int): ByteArray =
        byteArrayOf((v and 0xFF).toByte(), ((v shr 8) and 0xFF).toByte(),
            ((v shr 16) and 0xFF).toByte(), ((v shr 24) and 0xFF).toByte())

    private fun be32(v: Int): ByteArray =
        byteArrayOf(((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
            ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

    private fun syncSafe(v: Int): ByteArray =
        byteArrayOf(((v shr 21) and 0x7F).toByte(), ((v shr 14) and 0x7F).toByte(),
            ((v shr 7) and 0x7F).toByte(), (v and 0x7F).toByte())

    private fun latin1Bytes(text: String): ByteArray = ByteArray(text.length) { (text[it].code and 0xFF).toByte() }

    // ---------- ID3 ----------

    /** 组装 ID3v2.3 标签：`frames` 是 帧ID -> 原始负载。 */
    private fun id3(frames: List<Pair<String, ByteArray>>): ByteArray {
        var body = ByteArray(0)
        for ((id, payload) in frames) {
            body += latin1Bytes(id) + be32(payload.size) + byteArrayOf(0, 0) + payload
        }
        return "ID3".encodeToByteArray() + byteArrayOf(3, 0, 0) + syncSafe(body.size) + body
    }

    private fun textFrame(text: String): ByteArray = byteArrayOf(3) + text.encodeToByteArray()

    private fun apicFrame(mime: String, image: ByteArray): ByteArray =
        byteArrayOf(0) + latin1Bytes(mime) + byteArrayOf(0) + byteArrayOf(3) + byteArrayOf(0) + image

    private fun usltFrame(lyrics: String): ByteArray =
        byteArrayOf(3) + latin1Bytes("chi") + byteArrayOf(0) + lyrics.encodeToByteArray()

    private fun mpegFrames(count: Int): ByteArray {
        val frame = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00) + ByteArray(413)
        var out = ByteArray(0)
        repeat(count) { out += frame }
        return out
    }

    // ---------- FLAC ----------

    private fun flacBlock(type: Int, payload: ByteArray, last: Boolean): ByteArray =
        byteArrayOf(((if (last) 0x80 else 0) or type).toByte(),
            ((payload.size shr 16) and 0xFF).toByte(), ((payload.size shr 8) and 0xFF).toByte(),
            (payload.size and 0xFF).toByte()) + payload

    private fun streamInfo(sampleRate: Int, totalSamples: Long): ByteArray {
        val packed = (sampleRate.toLong() shl 44) or (2L shl 41) or (15L shl 36) or totalSamples
        val payload = ByteArray(34)
        for (i in 0 until 8) payload[10 + i] = ((packed shr (56 - 8 * i)) and 0xFF).toByte()
        return payload
    }

    private fun vorbisComment(entries: List<Pair<String, String>>): ByteArray {
        val vendor = "test".encodeToByteArray()
        var out = le32(vendor.size) + vendor + le32(entries.size)
        for ((k, v) in entries) {
            val entry = "$k=$v".encodeToByteArray()
            out += le32(entry.size) + entry
        }
        return out
    }

    private fun flacPicture(mime: String, data: ByteArray): ByteArray =
        be32(3) + be32(mime.length) + latin1Bytes(mime) + be32(0) +
            be32(0) + be32(0) + be32(0) + be32(0) + be32(data.size) + data

    private fun flacFile(vararg blocks: ByteArray): ByteArray {
        var out = "fLaC".encodeToByteArray()
        for (block in blocks) out += block
        return out
    }

    // ---------- WAV ----------

    private fun wavFile(sampleRate: Int, channels: Int, bits: Int, dataSize: Int): ByteArray {
        val byteRate = sampleRate * channels * bits / 8
        val fmt = latin1Bytes("fmt ") + le32(16) + le16(1) + le16(channels) + le32(sampleRate) +
            le32(byteRate) + le16(channels * bits / 8) + le16(bits)
        val data = latin1Bytes("data") + le32(dataSize) + ByteArray(dataSize)
        val body = "WAVE".encodeToByteArray() + fmt + data
        return "RIFF".encodeToByteArray() + le32(body.size) + body
    }

    // ---------- MP4 ----------

    /** box type 必须是 4 字节 Latin-1（`©nam` 的 © 是单字节 0xA9）。 */
    private fun mp4Box(type: String, payload: ByteArray): ByteArray =
        be32(8 + payload.size) + latin1Bytes(type) + payload

    private fun mvhd(timescale: Int, duration: Int): ByteArray {
        val payload = ByteArray(100)
        be32(timescale).copyInto(payload, 12)
        be32(duration).copyInto(payload, 16)
        return mp4Box("mvhd", payload)
    }

    private fun textItem(name: String, value: String): ByteArray =
        mp4Box(name, mp4Box("data", ByteArray(8) + value.encodeToByteArray()))

    private fun coverItem(jpeg: ByteArray): ByteArray {
        val data = ByteArray(8).also { be32(13).copyInto(it, 0) } + jpeg
        return mp4Box("covr", mp4Box("data", data))
    }

    private fun m4aFile(ilst: ByteArray?): ByteArray {
        val ftyp = mp4Box("ftyp", "M4A ".encodeToByteArray() + be32(0) + "M4A mp42isom".encodeToByteArray())
        val meta = ilst?.let { mp4Box("meta", ByteArray(4) + it) }
        val udta = meta?.let { mp4Box("udta", it) }
        val moov = mp4Box("moov", mvhd(1000, 195_000) + (udta ?: ByteArray(0)))
        return ftyp + moov
    }

    // ---------- 用例 ----------

    @Test
    fun detectsMp3WithId3Tags() {
        val file = id3(listOf("TIT2" to textFrame("晴天"), "TPE1" to textFrame("周杰伦"))) + mpegFrames(2)
        val probed = AudioProbe.probe(file)
        assertEquals(AudioFormat.MP3, probed?.format)
        assertEquals("晴天", probed?.tags?.title)
        assertEquals("周杰伦", probed?.tags?.artist)
    }

    @Test
    fun detectsBareMpegFramesWithoutId3() {
        val probed = AudioProbe.probe(mpegFrames(2))
        assertEquals(AudioFormat.MP3, probed?.format)
        assertNull(probed?.tags)
    }

    @Test
    fun extractsEmbeddedCoverFromId3() {
        val jpeg = ByteArray(4096) { (it % 251).toByte() }
        val file = id3(listOf("TIT2" to textFrame("Song"), "APIC" to apicFrame("image/jpeg", jpeg))) + mpegFrames(1)
        val tags = AudioProbe.probe(file)?.tags
        assertEquals("Song", tags?.title)
        assertEquals("image/jpeg", tags?.coverMime)
        assertEquals(jpeg.size, tags?.coverBytes?.size)
        assertTrue(tags!!.coverBytes!!.contentEquals(jpeg))
    }

    @Test
    fun readsId3Lyrics() {
        val lyrics = "[00:01.00]第一句\n[00:05.00]第二句"
        val file = id3(listOf("TIT2" to textFrame("Song"), "USLT" to usltFrame(lyrics))) + mpegFrames(1)
        val tags = AudioProbe.probe(file)?.tags
        assertEquals("Song", tags?.title)
        assertEquals(lyrics, tags?.lyrics)
    }

    @Test
    fun readsFlacTagsDurationCoverAndLyrics() {
        val cover = ByteArray(1024) { 3 }
        val lyrics = "[00:02.00]Flac 歌词"
        val file = flacFile(
            flacBlock(0, streamInfo(44_100, 213_000L * 44_100 / 1000), last = false),
            flacBlock(4, vorbisComment(listOf(
                "TITLE" to "无损", "ARTIST" to "歌手", "ALBUM" to "专辑", "LYRICS" to lyrics,
            )), last = false),
            flacBlock(6, flacPicture("image/png", cover), last = true),
        )
        val probed = AudioProbe.probe(file)
        assertEquals(AudioFormat.FLAC, probed?.format)
        val tags = probed?.tags
        assertEquals("无损", tags?.title)
        assertEquals("歌手", tags?.artist)
        assertEquals("专辑", tags?.album)
        assertEquals("image/png", tags?.coverMime)
        assertEquals(cover.size, tags?.coverBytes?.size)
        assertEquals(213_000L, tags?.durationMs)
        assertEquals(lyrics, tags?.lyrics)
    }

    @Test
    fun readsWavDuration() {
        val file = wavFile(44_100, 2, 16, dataSize = 44_100 * 4 * 2)
        val probed = AudioProbe.probe(file)
        assertEquals(AudioFormat.WAV, probed?.format)
        assertEquals(2_000L, probed?.tags?.durationMs)
    }

    @Test
    fun readsM4aTagsDurationCoverAndLyrics() {
        val jpeg = ByteArray(2048) { 7 }
        val ilst = mp4Box("ilst",
            textItem("\u00A9nam", "M4A Song") + textItem("\u00A9ART", "M4A Artist") +
                textItem("\u00A9alb", "M4A Album") + textItem("\u00A9lyr", "M4A 歌词") + coverItem(jpeg),
        )
        val tags = AudioProbe.probe(m4aFile(ilst))?.tags
        assertEquals("M4A Song", tags?.title)
        assertEquals("M4A Artist", tags?.artist)
        assertEquals("M4A Album", tags?.album)
        assertEquals(195_000L, tags?.durationMs)
        assertEquals("M4A 歌词", tags?.lyrics)
        assertEquals("image/jpeg", tags?.coverMime)
        assertEquals(jpeg.size, tags?.coverBytes?.size)
    }

    @Test
    fun m4aWithoutIlstStillReportsFormat() {
        val probed = AudioProbe.probe(m4aFile(null))
        assertEquals(AudioFormat.M4A, probed?.format)
        assertEquals(195_000L, probed?.tags?.durationMs)
    }

    @Test
    fun unknownBytesAreRejected() {
        assertNull(AudioProbe.probe(ByteArray(64)))
        assertNull(AudioProbe.probe("not audio at all".encodeToByteArray()))
    }

    @Test
    fun rejectsAdtsAacWithoutTagSupport() {
        val adts = ByteArray(16).also {
            it[0] = 0xFF.toByte()
            it[1] = 0xF1.toByte()
            it[2] = 0x50.toByte()
            it[3] = 0x80.toByte()
        }
        assertNull(AudioProbe.probe(adts))
    }

    @Test
    fun formatMimesMatchWhatBrowsersExpect() {
        assertEquals("audio/mpeg", AudioFormat.MP3.mime)
        assertEquals("audio/flac", AudioFormat.FLAC.mime)
        assertEquals("audio/mp4", AudioFormat.M4A.mime)
        assertEquals("audio/wav", AudioFormat.WAV.mime)
        assertEquals(AudioFormat.FLAC, AudioFormat.fromMime("audio/flac"))
        assertEquals(AudioFormat.M4A, AudioFormat.fromMime("audio/mp4; codecs=mp4a"))
        assertNull(AudioFormat.fromMime("application/octet-stream"))
    }
}
