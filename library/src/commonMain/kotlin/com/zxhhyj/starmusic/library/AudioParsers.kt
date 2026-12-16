package com.zxhhyj.starmusic.library

/**
 * FLAC：`fLaC` 之后是一串 metadata block，标签在 VORBIS_COMMENT，封面在 PICTURE，
 * 时长可以直接从 STREAMINFO 的总采样数算出来（采样率也在里面）。
 */
internal object FlacParser {

    private const val BLOCK_STREAMINFO = 0
    private const val BLOCK_VORBIS_COMMENT = 4
    private const val BLOCK_PICTURE = 6

    fun parse(b: ByteArray): AudioTags? {
        if (b.size < 8) return null
        var offset = 4
        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var cover: ByteArray? = null
        var coverMime: String? = null
        var durationMs: Long? = null
        var lyrics: String? = null
        var sawBlock = false

        while (offset + 4 <= b.size) {
            val header = b[offset].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val type = header and 0x7F
            val length = ((b[offset + 1].toInt() and 0xFF) shl 16) or
                    ((b[offset + 2].toInt() and 0xFF) shl 8) or (b[offset + 3].toInt() and 0xFF)
            val start = offset + 4
            if (length < 0 || start + length > b.size) break
            sawBlock = true
            when (type) {
                BLOCK_STREAMINFO -> durationMs = streamInfoDurationMs(b, start, length)
                BLOCK_VORBIS_COMMENT -> {
                    val comments = vorbisComments(b, start, length)
                    title = title ?: comments["TITLE"]
                    artist = artist ?: comments["ARTIST"]
                    album = album ?: comments["ALBUM"]
                    lyrics = lyrics ?: comments["LYRICS"] ?: comments["UNSYNCEDLYRICS"]
                }
                BLOCK_PICTURE -> if (cover == null) {
                    val picture = picture(b, start, length)
                    if (picture != null) {
                        cover = picture.first
                        coverMime = picture.second
                    }
                }
            }
            if (isLast) break
            offset = start + length
        }
        if (!sawBlock) return null
        if (title == null && artist == null && album == null && cover == null && lyrics == null && durationMs == null) return null
        return AudioTags(title, artist, album, cover, coverMime, durationMs, lyrics)
    }

    private fun streamInfoDurationMs(b: ByteArray, start: Int, length: Int): Long? {
        if (length < 18) return null
        // STREAMINFO 前 10 字节是块/帧大小，随后 8 字节打包：采样率(20) 声道(3) 位深(5) 总采样数(36)
        val at = start + 10
        if (at + 8 > b.size) return null
        var packed = 0L
        for (i in 0 until 8) packed = (packed shl 8) or (b[at + i].toLong() and 0xFF)
        val sampleRate = (packed ushr 44) and 0xFFFFF
        val totalSamples = packed and 0xFFFFFFFFFL
        if (sampleRate <= 0 || totalSamples <= 0) return null
        return totalSamples * 1000 / sampleRate
    }

    private fun vorbisComments(b: ByteArray, start: Int, length: Int): Map<String, String> {
        val end = start + length
        var at = start
        val vendorLength = readIntLE(b, at) ?: return emptyMap()
        at += 4 + vendorLength
        if (at + 4 > end) return emptyMap()
        val count = readIntLE(b, at) ?: return emptyMap()
        at += 4
        val out = mutableMapOf<String, String>()
        var i = 0
        while (i < count && at + 4 <= end) {
            val entryLength = readIntLE(b, at) ?: break
            at += 4
            if (entryLength <= 0 || at + entryLength > end) break
            val entry = utf8(b, at, entryLength)
            at += entryLength
            val separator = entry.indexOf('=')
            if (separator > 0) {
                val key = entry.substring(0, separator).uppercase()
                val value = entry.substring(separator + 1).trim()
                if (value.isNotEmpty() && key !in out) out[key] = value
            }
            i++
        }
        return out
    }

    private fun picture(b: ByteArray, start: Int, length: Int): Pair<ByteArray, String>? {
        val end = start + length
        var at = start
        at += 4 // picture type
        val mimeLength = readIntBE(b, at) ?: return null
        at += 4
        if (mimeLength <= 0 || at + mimeLength > end) return null
        val mime = latin1(b, at, mimeLength).lowercase()
        at += mimeLength
        val descriptionLength = readIntBE(b, at) ?: return null
        at += 4 + descriptionLength
        at += 16 // width/height/depth/colors
        val dataLength = readIntBE(b, at) ?: return null
        at += 4
        if (dataLength <= 0 || at + dataLength > end) return null
        if (mime !in SUPPORTED) return null
        if (dataLength !in 64..(2 * 1024 * 1024)) return null
        return b.copyOfRange(at, at + dataLength) to mime
    }

    private fun readIntBE(b: ByteArray, at: Int): Int? {
        if (at + 4 > b.size) return null
        return ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
                ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
    }

    private fun readIntLE(b: ByteArray, at: Int): Int? {
        if (at + 4 > b.size) return null
        val v = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
        return if (v >= 0) v else null
    }

    private val SUPPORTED = setOf("image/jpeg", "image/jpg", "image/png", "image/webp")
}

/**
 * WAV：没有标准文本标签，只有可选的 `LIST/INFO` 块。
 * 时长来自 `data` 块大小除以 `fmt ` 里的字节率，精确且不依赖解码。
 */
internal object WavParser {

    fun parse(b: ByteArray): AudioTags? {
        var at = 12
        var byteRate = 0L
        var dataSize = 0L
        var foundData = false
        var title: String? = null
        var artist: String? = null
        var album: String? = null

        while (at + 8 <= b.size) {
            val id = latin1(b, at, 4)
            val size = readIntLE(b, at + 4) ?: break
            val payload = at + 8
            if (size < 0) break
            when (id) {
                "fmt " -> if (size >= 12 && payload + 12 <= b.size) byteRate = readIntLE(b, payload + 8)?.toLong() ?: 0L
                "data" -> {
                    dataSize = size.toLong()
                    foundData = true
                }
                "LIST" -> if (size >= 4 && payload + size <= b.size) {
                    val listType = latin1(b, payload, 4)
                    if (listType == "INFO") {
                        var sub = payload + 4
                        val end = payload + size
                        while (sub + 8 <= end) {
                            val subId = latin1(b, sub, 4)
                            val subSize = readIntLE(b, sub + 8 - 4) ?: break
                            if (subSize < 0 || sub + 8 + subSize > end) break
                            val value = utf8(b, sub + 8, subSize).trim().trim('\u0000')
                            when (subId) {
                                "INAM" -> if (title == null && value.isNotEmpty()) title = value
                                "IART" -> if (artist == null && value.isNotEmpty()) artist = value
                                "IPRD" -> if (album == null && value.isNotEmpty()) album = value
                            }
                            sub += 8 + subSize + (subSize and 1)
                        }
                    }
                }
            }
            at = payload + size + (size and 1)
        }
        val duration = if (foundData && byteRate > 0) dataSize * 1000 / byteRate else null
        if (title == null && artist == null && album == null && duration == null) return null
        return AudioTags(title, artist, album, durationMs = duration)
    }

    private fun readIntLE(b: ByteArray, at: Int): Int? {
        if (at + 4 > b.size) return null
        val v = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or
                ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)
        return if (v >= 0) v else null
    }
}

/**
 * M4A/MP4：元数据在 `moov/udta/meta/ilst`，时长在 `moov/mvhd`。
 *
 * 只能读到文件头缓存里的部分：如果 `moov` 位于文件尾部（未做 faststart），
 * 就只认得格式、拿不到标签——这不会影响播放。
 */
internal object Mp4Parser {

    fun parse(b: ByteArray): AudioTags? {
        val moov = findBox(b, 0, b.size, "moov") ?: return null
        val mvhd = findBox(b, moov.first, moov.second, "mvhd")
        val durationMs = mvhd?.let { readDurationMs(b, it.first, it.second) }

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var cover: ByteArray? = null
        var coverMime: String? = null
        var lyrics: String? = null

        val udta = findBox(b, moov.first, moov.second, "udta")
        val meta = udta?.let { findBox(b, it.first, it.second, "meta") }
        val ilst = meta?.let {
            // meta 是 full box：前 4 字节是 version/flags
            val start = it.first + 4
            if (start <= it.second) findBox(b, start, it.second, "ilst") else null
        }
        if (ilst != null) {
            var at = ilst.first
            while (at + 8 <= ilst.second) {
                val size = readIntBE(b, at) ?: break
                if (size < 8 || at + size > ilst.second) break
                val type = latin1(b, at + 4, 4)
                val dataStart = at + 8
                when (type) {
                    "\u00A9nam" -> title = title ?: readDataText(b, dataStart, at + size)
                    "\u00A9ART" -> artist = artist ?: readDataText(b, dataStart, at + size)
                    "\u00A9alb" -> album = album ?: readDataText(b, dataStart, at + size)
                    "\u00A9lyr" -> lyrics = lyrics ?: readDataText(b, dataStart, at + size)
                    "covr" -> if (cover == null) {
                        val image = readDataImage(b, dataStart, at + size)
                        if (image != null) {
                            cover = image.first
                            coverMime = image.second
                        }
                    }
                }
                at += size
            }
        }
        if (title == null && artist == null && album == null && cover == null && lyrics == null && durationMs == null) return null
        return AudioTags(title, artist, album, cover, coverMime, durationMs, lyrics)
    }

    private fun readDataText(b: ByteArray, start: Int, end: Int): String? {
        val data = findBox(b, start, end, "data") ?: return null
        // data 头：4 字节 type/flags + 4 字节 locale
        val textStart = data.first + 8
        if (textStart >= data.second) return null
        val text = utf8(b, textStart, data.second - textStart)
            .substringBefore('\u0000')
            .trim()
        return text.ifEmpty { null }
    }

    private fun readDataImage(b: ByteArray, start: Int, end: Int): Pair<ByteArray, String>? {
        val at = findBoxHeader(b, start, end, "data") ?: return null
        val flags = readIntBE(b, at + 8) ?: return null
        val dataStart = at + 16
        if (dataStart >= end) return null
        val mime = when (flags and 0xFFFFFF) {
            13 -> "image/jpeg"
            14 -> "image/png"
            else -> return null
        }
        val size = end - dataStart
        if (size !in 64..(2 * 1024 * 1024)) return null
        return b.copyOfRange(dataStart, end) to mime
    }

    private fun readDurationMs(b: ByteArray, start: Int, end: Int): Long? {
        if (start + 4 > end) return null
        val version = b[start].toInt() and 0xFF
        return if (version == 1) {
            val timescale = readIntBE(b, start + 20)?.toLong() ?: return null
            val duration = readLongBE(b, start + 24) ?: return null
            if (timescale <= 0L) null else duration * 1000 / timescale
        } else {
            val timescale = readIntBE(b, start + 12)?.toLong() ?: return null
            val duration = readIntBE(b, start + 16)?.toLong() ?: return null
            if (timescale <= 0L || duration <= 0L) null else duration * 1000 / timescale
        }
    }

    /** 返回子 box 的 payload 区间（不含 8 字节头）。 */
    private fun findBox(b: ByteArray, from: Int, to: Int, type: String): Pair<Int, Int>? {
        val header = findBoxHeader(b, from, to, type) ?: return null
        val size = readIntBE(b, header) ?: return null
        return (header + 8) to minOf(header + size, to)
    }

    private fun findBoxHeader(b: ByteArray, from: Int, to: Int, type: String): Int? {
        var at = from
        while (at + 8 <= to) {
            val size = readIntBE(b, at) ?: return null
            if (size < 8) return null
            val id = latin1(b, at + 4, 4)
            if (id == type) return at
            at += size
        }
        return null
    }

    private fun readIntBE(b: ByteArray, at: Int): Int? {
        if (at + 4 > b.size) return null
        return ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
                ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
    }

    private fun readLongBE(b: ByteArray, at: Int): Long? {
        if (at + 8 > b.size) return null
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (b[at + i].toLong() and 0xFF)
        return v
    }
}
