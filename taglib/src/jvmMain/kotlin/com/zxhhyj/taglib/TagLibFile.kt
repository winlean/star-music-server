package com.zxhhyj.taglib

import java.io.Closeable

/**
 * 官方 TagLib `FileRef` 的句柄包装：对象模型与上游一致。
 *
 * 用法与 C++ 侧相同——先打开文件，再按需取 tag / audio / properties；
 * 子对象生命周期由文件持有，关闭文件后全部失效，因此这里不单独释放。
 * A handle over official TagLib's `FileRef`, mirroring the upstream object model: open a file, then pull
 * tag/audio/properties on demand. Sub-objects live with the file handle, so only the file needs closing.
 */
class TagLibFile internal constructor(private val handle: Long) : Closeable {

    /** 官方 `FileRef::tag()`；文件没有标签时为 null。 */
    val tag: TagLibTag? get() = if (handle != 0L) TagLibTag(handle) else null

    /** 官方 `FileRef::audioProperties()`；无法解析音频属性时为 null。 */
    val audioProperties: TagLibAudioProperties?
        get() = if (handle != 0L && NativeTagLibBindings.audioIntNative(handle, LENGTH_MS) != 0) {
            TagLibAudioProperties(handle)
        } else {
            null
        }

    /** 官方 `PropertyMap` 里的第一条值；不存在时为 null。 */
    fun property(key: String): String? =
        if (handle == 0L) null else NativeTagLibBindings.propertiesTextNative(handle, key)

    /** 内嵌封面字节；没有封面时为 null。 */
    fun coverBytes(): ByteArray? = if (handle == 0L) null else NativeTagLibBindings.coverNative(handle)

    /** 内嵌封面的 MIME；没有封面时为 null。 */
    fun coverMimeType(): String? = if (handle == 0L) null else NativeTagLibBindings.coverMimeNative(handle)

    override fun close() {
        if (handle != 0L) NativeTagLibBindings.closeHandleNative(handle)
        closed = true
    }

    private var closed = false

    internal val isOpen: Boolean get() = handle != 0L && !closed

    init {
        require(handle != 0L) { "TagLib could not open this input" }
    }

    companion object {
        /** 与 jni.cpp 的字段下标保持一致。 */
        internal const val LENGTH_MS = 0

        fun open(path: String): TagLibFile = TagLibFile(NativeTagLibBindings.openPathHandleNative(path))

        fun open(bytes: ByteArray, fileName: String): TagLibFile =
            TagLibFile(NativeTagLibBindings.openMemoryHandleNative(fileName, bytes))
    }
}

/** 官方 `Tag`。 */
class TagLibTag internal constructor(private val handle: Long) {
    val title: String? get() = NativeTagLibBindings.tagTextNative(handle, 0)
    val artist: String? get() = NativeTagLibBindings.tagTextNative(handle, 1)
    val album: String? get() = NativeTagLibBindings.tagTextNative(handle, 2)
    val genre: String? get() = NativeTagLibBindings.tagTextNative(handle, 3)
    val comment: String? get() = NativeTagLibBindings.tagTextNative(handle, 4)
    val year: Int get() = NativeTagLibBindings.tagIntNative(handle, 0)
    val track: Int get() = NativeTagLibBindings.tagIntNative(handle, 1)
}

/** 官方 `AudioProperties`；单位与上游一致。 */
class TagLibAudioProperties internal constructor(private val handle: Long) {
    val lengthMs: Int get() = NativeTagLibBindings.audioIntNative(handle, 0)
    val bitrateKbps: Int get() = NativeTagLibBindings.audioIntNative(handle, 1)
    val sampleRateHz: Int get() = NativeTagLibBindings.audioIntNative(handle, 2)
    val channels: Int get() = NativeTagLibBindings.audioIntNative(handle, 3)
    val bitDepth: Int get() = NativeTagLibBindings.audioIntNative(handle, 4)
}
