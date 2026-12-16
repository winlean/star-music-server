package com.zxhhyj.taglib

/** 统一输入：原生端优先使用路径，内存输入使用字节及文件名。 / Unified input: native targets prefer a path; in-memory input supplies bytes and a filename. */
data class TagLibInput(
    val fileName: String,
    val bytes: ByteArray? = null,
    val path: String? = null,
)

/** 仅由官方 TagLib 返回的标准化标签与音频信息。 / Normalized tags and audio properties returned exclusively by official TagLib. */
data class TagLibMetadata(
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
    val coverBytes: ByteArray? = null,
    val coverMimeType: String? = null,
)

/**
 * 写入补丁：null 表示不修改；空字符串表示清除该字段。文本字段按读取端相同规则去掉首尾空白（读取端本来就会 trim），
 * 因此 trim 后为空也会清除字段。
 * A write patch: null means unchanged; an empty string clears the field. Text fields are trimmed with the same rule the
 * read path uses, so a whitespace-only value also clears the field.
 *
 * [coverBytes] 为 null 时不动内嵌图片；非 null 时用这一张 Front Cover 替换全部内嵌图片（与上游 applyCoverArt 语义一致），
 * 此时必须同时提供 [coverMimeType]。暂不支持只清除封面。
 * A null [coverBytes] keeps embedded artwork untouched; non-null replaces all embedded pictures with this single Front Cover
 * (matching the upstream applyCoverArt semantics), and [coverMimeType] is then required. Removing artwork alone is not supported yet.
 */
data class TagLibPatch(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val genre: String? = null,
    val lyrics: String? = null,
    val coverBytes: ByteArray? = null,
    val coverMimeType: String? = null,
)

/** 官方 TagLib 写标签的结果；后端缺失、格式不支持与保存失败必须能被调用方区分。 / Result of an official TagLib write; callers can distinguish a missing backend, an unsupported format and a save failure. */
sealed interface TagLibWriteResult {
    /**
     * 写入成功，[metadata] 是官方 TagLib 从保存后的文件回读的元信息。
     * [bytes] 仅在内存输入（[TagLibInput.bytes]）时有值，为官方 TagLib 写出的完整文件字节，调用方负责写回自己的存储。
     * Success with [metadata] re-read by official TagLib from the saved file. [bytes] is present only for memory input
     * ([TagLibInput.bytes]) and holds the complete file bytes written by official TagLib for the caller to persist.
     */
    data class Success(val metadata: TagLibMetadata, val bytes: ByteArray? = null) : TagLibWriteResult

    /** 官方 TagLib 不支持该格式、字段或封面能力；[reason] 是后端给出的说明。 / Official TagLib does not support the format, field or artwork; [reason] is the backend explanation. */
    data class UnsupportedFormat(val reason: String? = null) : TagLibWriteResult

    /** TagLib 原生后端不可用，未写入任何内容。 / The native TagLib backend is unavailable and nothing was written. */
    data object Unavailable : TagLibWriteResult

    /** 写入或校验失败；后端不会把失败报告成成功。 / The write or verification failed; the backend never reports failure as success. */
    data class Failure(val message: String) : TagLibWriteResult
}

/** 所有平台共用的 TagLib 读取契约，不提供替代标签解析器。 / Shared TagLib reader contract with no alternative metadata parser. */
interface TagLibReader {
    val available: Boolean
    suspend fun read(input: TagLibInput): TagLibMetadata?
}

/** 所有平台共用的 TagLib 写入契约，只通过官方 TagLib 保存。 / Shared TagLib writer contract that saves only through official TagLib. */
interface TagLibWriter {
    val available: Boolean
    suspend fun write(input: TagLibInput, patch: TagLibPatch): TagLibWriteResult
}

/** 固定官方 TagLib 2.3.2；后端缺失必须明确失败，不降级到自写解析器。 / Pin official TagLib 2.3.2; missing backends fail explicitly rather than falling back to a custom parser. */
object TagLib {
    const val CORE_VERSION: String = "2.3.2"
    private val reader: TagLibReader by lazy { createTagLibReader() }
    private val writer: TagLibWriter by lazy { createTagLibWriter() }
    val available: Boolean get() = reader.available
    val writeAvailable: Boolean get() = writer.available
    suspend fun read(input: TagLibInput): TagLibMetadata? = reader.read(input)
    suspend fun write(input: TagLibInput, patch: TagLibPatch): TagLibWriteResult =
        if (writer.available) writer.write(input, patch) else TagLibWriteResult.Unavailable
}

/** 平台仅适配 TagLib 的调用与生命周期。 / Platform factories adapt only TagLib invocation and lifetime management. */
expect fun createTagLibReader(): TagLibReader

/** 平台写入工厂；不支持写的平台也必须返回明确结果，而不是伪造成功。 / Platform writer factory; platforms without write support must still return an explicit result instead of faking success. */
expect fun createTagLibWriter(): TagLibWriter

/** TagLib 原生依赖缺失或无法加载。 / TagLib's native dependency is missing or cannot be loaded. */
class TagLibBackendUnavailableException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
