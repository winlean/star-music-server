package com.zxhhyj.starmusic.library

/** 支持上传的音频容器。mime 是**实际下发**给播放器的类型，必须与文件真实格式一致。 */
enum class AudioFormat(val mime: String) {
    MP3("audio/mpeg"),
    FLAC("audio/flac"),
    M4A("audio/mp4"),
    WAV("audio/wav"),
    /** MP4 视频（MV）；标签仍由 TagLib 读取，播放能力暂不在此层处理。 */
    MV("video/mp4"),
    ;

    companion object {
        val allowedMimes: Set<String> = entries.map { it.mime }.toSet()

        fun fromMime(mime: String?): AudioFormat? =
            entries.firstOrNull { it.mime.equals(mime?.substringBefore(';')?.trim(), ignoreCase = true) }
    }
}

/** 一次探测的结果：格式、标签与时长。标签缺失不影响格式判定。 */
data class ProbedAudio(
    val format: AudioFormat,
    val tags: AudioTags?,
)

/**
 * 按文件头判断真实格式并解析标签。
 *
 * 不使用客户端声明的 Content-Type：浏览器给的 MIME 经常是 application/octet-stream
 * 或干脆错误，而播放器必须拿到准确类型，否则会拒绝解码。这里只认字节。
 */
object AudioProbe {

    fun probe(head: ByteArray): ProbedAudio? {
        if (head.size < 12) return null
        return when {
            isFlac(head) -> ProbedAudio(AudioFormat.FLAC, FlacParser.parse(head))
            isWave(head) -> ProbedAudio(AudioFormat.WAV, WavParser.parse(head))
            isMp4(head) -> ProbedAudio(AudioFormat.M4A, Mp4Parser.parse(head))
            isId3(head) -> ProbedAudio(AudioFormat.MP3, Id3v2Parser.parse(head)?.withFallbackDuration(head))
            // ADTS/AAC 没有可解析的标题标签，按当前「必须解析成功」策略直接拒绝。
            // ADTS/AAC has no title-tag parser; reject under the strict parse policy.
            isAdts(head) -> null
            isMpegSync(head) -> ProbedAudio(AudioFormat.MP3, null)
            else -> null
        }
    }

    private fun isFlac(b: ByteArray) = b[0] == 'f'.code.toByte() && b[1] == 'L'.code.toByte() &&
            b[2] == 'a'.code.toByte() && b[3] == 'C'.code.toByte()

    private fun isWave(b: ByteArray) = b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'A'.code.toByte() &&
            b[10] == 'V'.code.toByte() && b[11] == 'E'.code.toByte()

    private fun isMp4(b: ByteArray) = b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()

    private fun isId3(b: ByteArray) = b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() &&
            b[2] == '3'.code.toByte()

    private fun isAdts(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xF6) == 0xF0
    }

    private fun isMpegSync(b: ByteArray): Boolean {
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        return b0 == 0xFF && (b1 and 0xE0) == 0xE0
    }

    private fun AudioTags.withFallbackDuration(head: ByteArray): AudioTags =
        if (durationMs != null) this else copy(durationMs = MpegAudio.durationMs(head))
}

internal object MpegAudio {
    /** 从 Xing/Info 或 VBRI 头拿帧数算时长；没有则返回 null，不猜。 */
    fun durationMs(b: ByteArray): Long? {
        if (b.size < 4) return null
        val b0 = b[0].toInt() and 0xFF
        val b1 = b[1].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xE0) != 0xE0) return null
        val versionBits = (b1 shr 3) and 0x03
        val sampleRate = sampleRateOf(b1, (b[2].toInt() and 0xFF)) ?: return null
        val samplesPerFrame = if ((b1 shr 1) and 0x01 == 0x01) 1152 else 576
        val sideInfo = when (versionBits) {
            3 -> 32 // MPEG1
            2 -> 17 // MPEG2
            0 -> 9  // MPEG2.5
            else -> return null
        }
        var offset = 4 + sideInfo
        if (versionBits == 3) offset += 2
        if (offset + 12 > b.size) return null
        val tag = latin1(b, offset, 4)
        if (tag == "Xing" || tag == "Info") {
            val frames = readIntBE(b, offset + 8) ?: return null
            if (frames <= 0) return null
            return frames.toLong() * samplesPerFrame * 1000 / sampleRate
        }
        return null
    }

    private fun sampleRateOf(b1: Int, b2: Int): Long? {
        val version = (b1 shr 3) and 0x03
        val index = (b2 shr 2) and 0x03
        val mpeg1 = longArrayOf(44100, 48000, 32000)
        val mpeg2 = longArrayOf(22050, 24000, 16000)
        val mpeg25 = longArrayOf(11025, 12000, 8000)
        return when (version) {
            3 -> mpeg1.getOrNull(index)
            2 -> mpeg2.getOrNull(index)
            0 -> mpeg25.getOrNull(index)
            else -> null
        }
    }

    private fun readIntBE(b: ByteArray, at: Int): Int? {
        if (at + 4 > b.size) return null
        return ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
                ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)
    }
}

/** 公共 Latin-1 解码：Kotlin/Native 的 common 代码里没有 Charsets。 */
internal fun latin1(bytes: ByteArray, offset: Int, length: Int): String {
    val chars = CharArray(length)
    for (i in 0 until length) chars[i] = (bytes[offset + i].toInt() and 0xFF).toChar()
    return chars.concatToString()
}

/** UTF-8 解码副本。 */
internal fun utf8(bytes: ByteArray, offset: Int, length: Int): String =
    bytes.copyOfRange(offset, offset + length).decodeToString()
