@file:OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)

package com.zxhhyj.taglib

import kotlin.io.encoding.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/** 跨 JNI 与 Cinterop 的传输结构，不解析任何音频格式。 / Transport shared by JNI and Cinterop; it parses no audio format. */
@Serializable
internal data class TagLibPayload(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val genre: String? = null,
    val lyrics: String? = null,
    val encoder: String? = null,
    val durationMs: Long? = null,
    val bitrateKbps: Int? = null,
    val sampleRateHz: Int? = null,
    val channels: Int? = null,
    val bitDepth: Int? = null,
    val coverBase64: String? = null,
    val coverMime: String? = null,
)

/** 写入补丁的传输结构；null 字段缺省即不修改，空字符串表示清除。 / Write-patch transport; an omitted null field means unchanged and an empty string clears the field. */
@Serializable
private data class TagLibWritePayload(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val genre: String? = null,
    val lyrics: String? = null,
    val coverBase64: String? = null,
    val coverMime: String? = null,
)

/** 写入结果，status 语义与 C ABI 一致。 / Write result whose status matches the C ABI. */
@Serializable
private data class TagLibWriteResponse(
    val status: Int,
    val message: String? = null,
    val metadata: TagLibPayload? = null,
    val bytesBase64: String? = null,
)

private val tagLibJson = Json { ignoreUnknownKeys = true }
private val tagLibWriteJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }

/** 只解码后端元信息与封面传输字节，保持原始内嵌图片内容。 / Decode only backend metadata and transported artwork, preserving the original embedded image bytes. */
internal fun decodeTagLibPayload(json: String): TagLibMetadata? {
    val payload = try {
        tagLibJson.decodeFromString<TagLibPayload>(json)
    } catch (_: SerializationException) {
        return null
    }
    return payload.toMetadata()
}

/** 编码写入补丁；封面与字段约束在这里明确拒绝，而不是让后端静默忽略。 / Encodes the patch and rejects invalid artwork/fields here instead of letting a backend silently ignore them. */
internal fun encodeTagLibWritePayload(patch: TagLibPatch): String {
    validatePatchText("title", patch.title)
    validatePatchText("artist", patch.artist)
    validatePatchText("album", patch.album)
    validatePatchText("genre", patch.genre)
    validatePatchText("lyrics", patch.lyrics)
    val cover = patch.coverBytes
    if (cover == null) {
        require(patch.coverMimeType == null) {
            "TagLibPatch.coverMimeType must be null when coverBytes is null"
        }
    } else {
        require(cover.isNotEmpty()) {
            "TagLibPatch.coverBytes must be null (unchanged) or non-empty (replace artwork)"
        }
        val mime = patch.coverMimeType
        require(!mime.isNullOrBlank()) {
            "TagLibPatch.coverMimeType is required when coverBytes is set"
        }
        require(mime.startsWith("image/")) {
            "TagLibPatch.coverMimeType must be an image MIME type: $mime"
        }
    }
    // 读取端会 trim 文本；写入端先按同一规则规范化，避免“写入空白、回读为 null”的语义错位。
    // The read path trims text, so normalize on write with the same rule to avoid "write blanks, read null" surprises.
    val payload = TagLibWritePayload(
        title = patch.title?.trim(),
        artist = patch.artist?.trim(),
        album = patch.album?.trim(),
        genre = patch.genre?.trim(),
        lyrics = patch.lyrics?.trim(),
        coverBase64 = cover?.let { Base64.encode(it) },
        coverMime = patch.coverMimeType,
    )
    return tagLibWriteJson.encodeToString(TagLibWritePayload.serializer(), payload)
}

/** 解码原生写入结果；未知状态码按失败处理，不猜测成功。 / Decodes a native write result; unknown statuses are failures rather than guessed successes. */
internal fun decodeTagLibWriteResult(json: String): TagLibWriteResult {
    val response = try {
        tagLibJson.decodeFromString<TagLibWriteResponse>(json)
    } catch (_: SerializationException) {
        return TagLibWriteResult.Failure("TagLib returned a malformed write result")
    }
    return when (response.status) {
        0 -> {
            val metadata = response.metadata?.toMetadata()
                ?: return TagLibWriteResult.Failure("TagLib reported a successful write without metadata")
            val bytes = response.bytesBase64?.let { encoded ->
                try {
                    Base64.decode(encoded).takeIf { it.isNotEmpty() }
                } catch (_: IllegalArgumentException) {
                    null
                } ?: return TagLibWriteResult.Failure("TagLib returned invalid updated file bytes")
            }
            TagLibWriteResult.Success(metadata, bytes)
        }
        2 -> TagLibWriteResult.UnsupportedFormat(response.message)
        else -> TagLibWriteResult.Failure(
            response.message?.takeIf { it.isNotBlank() }
                ?: "TagLib write failed (status ${response.status})",
        )
    }
}

private fun validatePatchText(name: String, value: String?) {
    require(value == null || '\u0000' !in value) { "TagLibPatch.$name must not contain NUL" }
}

/** 封面 Base64 非法时整个结果视为无效，与读取路径保持一致。 / Invalid artwork base64 invalidates the whole result, matching the read path. */
private fun TagLibPayload.toMetadata(): TagLibMetadata? {
    val cover = coverBase64?.let {
        try {
            Base64.decode(it).takeIf { bytes -> bytes.isNotEmpty() }
        } catch (_: IllegalArgumentException) {
            return null
        }
    }
    return TagLibMetadata(
        title = title.nonBlankTag(),
        artist = artist.nonBlankTag(),
        album = album.nonBlankTag(),
        genre = genre.nonBlankTag(),
        lyrics = lyrics.nonBlankTag(),
        encoder = encoder.nonBlankTag(),
        durationMs = durationMs?.takeIf { it >= 0 },
        bitrateKbps = bitrateKbps?.takeIf { it > 0 },
        sampleRateHz = sampleRateHz?.takeIf { it > 0 },
        channels = channels?.takeIf { it > 0 },
        bitDepth = bitDepth?.takeIf { it > 0 },
        coverBytes = cover,
        coverMimeType = coverMime.nonBlankTag().takeIf { cover != null },
    )
}

private fun String?.nonBlankTag(): String? = this?.trim()?.trim('\u0000')?.takeIf { it.isNotBlank() }
