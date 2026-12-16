package com.zxhhyj.starmusic.library

/** 从音频文件头部解析出的基础标签。缺失的字段保持 null，由界面决定如何展示。 */
data class AudioTags(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val coverBytes: ByteArray? = null,
    val coverMime: String? = null,
    /** 精确时长（毫秒）。容器里能直接读到就算出来，读不到就是 null。 */
    val durationMs: Long? = null,
    /** 文件内嵌歌词（ID3 USLT / Vorbis LYRICS / MP4 ©lyr）。 */
    val lyrics: String? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioTags) return false
        return title == other.title && artist == other.artist && album == other.album &&
            coverMime == other.coverMime && durationMs == other.durationMs && lyrics == other.lyrics &&
            (coverBytes?.contentEquals(other.coverBytes ?: ByteArray(0)) ?: (other.coverBytes == null))
    }

    override fun hashCode(): Int {
        var result = title?.hashCode() ?: 0
        result = 31 * result + (artist?.hashCode() ?: 0)
        result = 31 * result + (album?.hashCode() ?: 0)
        result = 31 * result + (coverMime?.hashCode() ?: 0)
        result = 31 * result + (durationMs?.hashCode() ?: 0)
        result = 31 * result + (lyrics?.hashCode() ?: 0)
        result = 31 * result + (coverBytes?.contentHashCode() ?: 0)
        return result
    }
}

/**
 * 只解析 ID3v2 头部（v2.2 / v2.3 / v2.4）的标题、艺术家与专辑。
 *
 * 上传是单次流式中转，服务端不保存整个文件，但 ID3v2 一定在文件头，读一小段就够。
 * 解析器刻意宽松：不认识的帧、损坏的长度一律跳过，标签问题不该让上传失败。
 */
object Id3v2Parser {

    fun parse(bytes: ByteArray): AudioTags? {
        if (bytes.size < 10) return null
        if (bytes[0] != 'I'.code.toByte() || bytes[1] != 'D'.code.toByte() || bytes[2] != '3'.code.toByte()) return null
        val major = bytes[3].toInt() and 0xFF
        if (major !in 2..4) return null
        val flags = bytes[5].toInt() and 0xFF
        val tagSize = syncSafe(bytes, 6) ?: return null
        val end = minOf(bytes.size, 10 + tagSize)
        var offset = 10

        if (major >= 3 && (flags and 0x40) != 0) {
            offset = if (major == 4) {
                val size = syncSafe(bytes, offset) ?: return null
                offset + size
            } else {
                val size = readInt(bytes, offset) ?: return null
                offset + 4 + size
            }
        }
        // 不支持 unsynchronisation：头部字节流已不可信，直接放弃解析。
        if ((flags and 0x80) != 0) return null

        var title: String? = null
        var artist: String? = null
        var album: String? = null
        var cover: ByteArray? = null
        var coverMime: String? = null
        var lyrics: String? = null

        while (offset < end) {
            val idLength = if (major == 2) 3 else 4
            if (offset + idLength > end) break
            val id = latin1(bytes, offset, idLength)
            if (id.isEmpty() || id[0] == '\u0000') break
            offset += idLength

            val size: Int
            if (major == 2) {
                if (offset + 3 > end) break
                size = ((bytes[offset].toInt() and 0xFF) shl 16) or
                        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                        (bytes[offset + 2].toInt() and 0xFF)
                offset += 3
            } else {
                size = if (major == 4) syncSafe(bytes, offset) ?: break else readInt(bytes, offset) ?: break
                offset += 4 + 2 // 帧长度 + flags
            }
            if (size <= 0 || offset + size > end) break

            when (id) {
                "TIT2", "TT2" -> if (title == null) title = decodeTextFrame(bytes, offset, size)
                "TPE1", "TP1" -> if (artist == null) artist = decodeTextFrame(bytes, offset, size)
                "TALB", "TAL" -> if (album == null) album = decodeTextFrame(bytes, offset, size)
                "USLT" -> if (lyrics == null) lyrics = decodeLyricsFrame(bytes, offset, size)
                "APIC", "PIC" -> if (cover == null) {
                    val picture = decodePictureFrame(bytes, offset, size, legacy = id == "PIC")
                    if (picture != null) {
                        cover = picture.first
                        coverMime = picture.second
                    }
                }
            }
            offset += size
            if (title != null && artist != null && album != null && cover != null && lyrics != null) break
        }
        return if (title == null && artist == null && album == null && cover == null && lyrics == null) null
        else AudioTags(title, artist, album, cover, coverMime, lyrics = lyrics)
    }

    private fun syncSafe(bytes: ByteArray, offset: Int): Int? {
        if (offset + 4 > bytes.size) return null
        var value = 0
        for (i in 0 until 4) {
            val b = bytes[offset + i].toInt() and 0xFF
            if (b and 0x80 != 0) return null
            value = (value shl 7) or b
        }
        return value
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int? {
        if (offset + 4 > bytes.size) return null
        return ((bytes[offset].toInt() and 0xFF) shl 24) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
                (bytes[offset + 3].toInt() and 0xFF)
    }

    private fun decodeTextFrame(bytes: ByteArray, offset: Int, size: Int): String? {
        if (size < 2) return null
        val encoding = bytes[offset].toInt() and 0xFF
        val start = offset + 1
        val length = size - 1
        val decoded = when (encoding) {
            0 -> latin1(bytes, start, length)
            1 -> utf16WithBom(bytes, start, length)
            2 -> utf16(bytes, start, length, bigEndian = true)
            3 -> bytes.copyOfRange(start, start + length).decodeToString()
            else -> return null
        }
        return decoded.substringBefore('\u0000').trim().ifEmpty { null }
    }

    /**
     * 解出内嵌封面。v2.3/v2.4 的 APIC 是「编码 + MIME + 图片类型 + 描述 + 数据」，
     * v2.2 的 PIC 用 3 字符格式代替 MIME。只接受常见位图，其它一律忽略。
     */
    private fun decodePictureFrame(bytes: ByteArray, offset: Int, size: Int, legacy: Boolean): Pair<ByteArray, String>? {
        if (size < 4) return null
        val end = offset + size
        var cursor = offset + 1 // 跳过编码字节
        val mime: String
        if (legacy) {
            if (cursor + 3 > end) return null
            val format = latin1(bytes, cursor, 3).trim().uppercase()
            cursor += 3
            mime = when (format) {
                "JPG" -> "image/jpeg"
                "PNG" -> "image/png"
                else -> return null
            }
        } else {
            val mimeEnd = indexOfZero(bytes, cursor, end) ?: return null
            mime = latin1(bytes, cursor, mimeEnd - cursor).lowercase()
            cursor = mimeEnd + 1
        }
        if (mime !in SUPPORTED_COVER_MIME) return null
        if (cursor >= end) return null
        cursor += 1 // 图片类型
        val encoding = bytes[offset].toInt() and 0xFF
        val descriptionEnd = if (encoding == 1 || encoding == 2) {
            indexOfDoubleZero(bytes, cursor, end)?.plus(2)
        } else {
            indexOfZero(bytes, cursor, end)?.plus(1)
        } ?: return null
        if (descriptionEnd >= end) return null
        val data = bytes.copyOfRange(descriptionEnd, end)
        if (data.size < MIN_COVER_BYTES || data.size > MAX_COVER_BYTES) return null
        return data to mime
    }

    private fun indexOfZero(bytes: ByteArray, from: Int, end: Int): Int? {
        for (i in from until end) if (bytes[i] == 0.toByte()) return i
        return null
    }

    private fun indexOfDoubleZero(bytes: ByteArray, from: Int, end: Int): Int? {
        var i = from
        while (i + 1 < end) {
            if (bytes[i] == 0.toByte() && bytes[i + 1] == 0.toByte()) return i
            i += 2
        }
        return null
    }

    private val SUPPORTED_COVER_MIME = setOf("image/jpeg", "image/jpg", "image/png", "image/webp")
    private const val MIN_COVER_BYTES = 64
    private const val MAX_COVER_BYTES = 2 * 1024 * 1024

    /** USLT：编码字节 + 3 字节语言 + 描述串（按编码补 0）+ 歌词正文。 */
    private fun decodeLyricsFrame(bytes: ByteArray, offset: Int, size: Int): String? {
        if (size < 5) return null
        val encoding = bytes[offset].toInt() and 0xFF
        val end = offset + size
        var cursor = offset + 4
        val descriptorEnd = if (encoding == 1 || encoding == 2) {
            indexOfDoubleZero(bytes, cursor, end)?.plus(2)
        } else {
            indexOfZero(bytes, cursor, end)?.plus(1)
        } ?: return null
        if (descriptorEnd >= end) return null
        val raw = bytes.copyOfRange(descriptorEnd, end)
        val text = when (encoding) {
            0 -> latin1(raw, 0, raw.size)
            1 -> utf16WithBom(raw, 0, raw.size)
            2 -> utf16(raw, 0, raw.size, bigEndian = true)
            3 -> raw.decodeToString()
            else -> return null
        }
        return text.trim().ifEmpty { null }
    }

    private fun latin1(bytes: ByteArray, offset: Int, length: Int): String {
        val chars = CharArray(length)
        for (i in 0 until length) chars[i] = (bytes[offset + i].toInt() and 0xFF).toChar()
        return chars.concatToString()
    }

    private fun utf16WithBom(bytes: ByteArray, offset: Int, length: Int): String {
        if (length < 2) return ""
        val b0 = bytes[offset].toInt() and 0xFF
        val b1 = bytes[offset + 1].toInt() and 0xFF
        return when {
            b0 == 0xFF && b1 == 0xFE -> utf16(bytes, offset + 2, length - 2, bigEndian = false)
            b0 == 0xFE && b1 == 0xFF -> utf16(bytes, offset + 2, length - 2, bigEndian = true)
            else -> utf16(bytes, offset, length, bigEndian = false)
        }
    }

    private fun utf16(bytes: ByteArray, offset: Int, length: Int, bigEndian: Boolean): String {
        val units = length / 2
        if (units == 0) return ""
        val chars = CharArray(units)
        for (i in 0 until units) {
            val hi = bytes[offset + i * 2].toInt() and 0xFF
            val lo = bytes[offset + i * 2 + 1].toInt() and 0xFF
            chars[i] = (if (bigEndian) (hi shl 8) or lo else (lo shl 8) or hi).toChar()
        }
        return chars.concatToString()
    }
}
