@file:OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.AudioProbe
import com.zxhhyj.starmusic.library.AudioTags
import com.zxhhyj.starmusic.library.ProbedAudio
import com.zxhhyj.starmusic.storage.ObjectReader
import com.zxhhyj.taglib.cinterop.taglib_bridge_free
import com.zxhhyj.taglib.cinterop.taglib_bridge_read_path
import io.ktor.utils.io.readAvailable
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.toKString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.random.Random
import platform.posix.O_CREAT
import platform.posix.O_EXCL
import platform.posix.O_RDONLY
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.open
import platform.posix.read
import platform.posix.unlink
import platform.posix.write

/**
 * 用官方 TagLib 读取完整文件的标签。
 *
 * 上传对象先落到临时文件，TagLib 需要可 seek 的完整文件才能处理 MP4 尾部 moov、ID3v1 等；
 * 不能像旧的 AudioProbe 一样只读文件头 1MiB。
 * Read full-file tags through official TagLib. The upload is spooled to a temp file because TagLib
 * needs a complete, seekable file for MP4 moov at the end and ID3v1.
 */
internal object TagLibProbe {

    suspend fun probe(reader: ObjectReader, objectKey: String): ProbedAudio? {
        val path = downloadToTemp(reader, objectKey) ?: return null
        return try {
            val prefix = readPrefix(path, 64 * 1024) ?: return null
            val format = AudioProbe.probe(prefix)?.format ?: return null
            val tags = readTags(path)
            ProbedAudio(format = format, tags = tags)
        } finally {
            unlink(path)
        }
    }

    private fun readTags(path: String): AudioTags? {
        val raw = taglib_bridge_read_path(path) ?: return null
        val json = try {
            Json.parseToJsonElement(raw.toKString()).jsonObject
        } catch (_: Exception) {
            return null
        } finally {
            taglib_bridge_free(raw)
        }
        return json.toAudioTags()
    }

    private suspend fun downloadToTemp(reader: ObjectReader, objectKey: String): String? {
        val payload = reader.open(objectKey, null) ?: return null
        val path = "/tmp/star-music-tag-${Random.nextLong().toString(16)}.bin"
        val fd = open(path, O_WRONLY or O_CREAT or O_EXCL, 0x1A4)
        if (fd < 0) {
            payload.channel.cancel(null)
            return null
        }
        try {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = payload.channel.readAvailable(buffer, 0, buffer.size)
                if (count < 0) break
                if (count == 0) continue
                var offset = 0
                while (offset < count) {
                    val written = buffer.usePinned { pinned ->
                        write(fd, pinned.addressOf(offset), (count - offset).convert())
                    }
                    if (written <= 0) error("unable to write temp audio")
                    offset += written.toInt()
                }
            }
            close(fd)
            return path
        } catch (_: Exception) {
            close(fd)
            unlink(path)
            return null
        }
    }

    private fun readPrefix(path: String, limit: Int): ByteArray? {
        val fd = open(path, O_RDONLY)
        if (fd < 0) return null
        return try {
            val buffer = ByteArray(limit)
            val count = buffer.usePinned { pinned ->
                read(fd, pinned.addressOf(0), limit.convert())
            }
            if (count <= 0) null else buffer.copyOf(count.toInt())
        } finally {
            close(fd)
        }
    }
}

private fun JsonObject.toAudioTags(): AudioTags? {
    val title = textOrNull("title")
    val artist = textOrNull("artist")
    val album = textOrNull("album")
    val lyrics = textOrNull("lyrics")
    val coverBase64 = textOrNull("coverBase64")
    val coverBytes = coverBase64?.let { runCatching { Base64.decode(it) }.getOrNull() }
    val coverMime = textOrNull("coverMime")
    val durationMs = this["durationMs"]?.jsonPrimitive?.content?.toLongOrNull()?.takeIf { it > 0 }
    if (title == null && artist == null && album == null && lyrics == null && coverBytes == null && durationMs == null) {
        return null
    }
    return AudioTags(
        title = title,
        artist = artist,
        album = album,
        coverBytes = coverBytes,
        coverMime = coverMime,
        durationMs = durationMs,
        lyrics = lyrics,
    )
}

private fun JsonObject.textOrNull(key: String): String? =
    this[key]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
