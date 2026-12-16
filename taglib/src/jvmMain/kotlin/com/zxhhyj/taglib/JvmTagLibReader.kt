package com.zxhhyj.taglib

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/** Android 通过 JNI 适配器调用官方 TagLib。 / Android calls official TagLib through the JNI adapter. */
internal class JvmTagLibReader : TagLibReader {
    override val available: Boolean get() = nativeLoadFailure == null

    override suspend fun read(input: TagLibInput): TagLibMetadata? = withContext(Dispatchers.IO) {
        coroutineContext.ensureActive()
        nativeLoadFailure?.let { throw TagLibBackendUnavailableException("Official TagLib ${TagLib.CORE_VERSION} native backend could not be loaded", it) }
        require('\u0000' !in input.fileName && input.path?.contains('\u0000') != true) {
            "TagLib input names must not contain NUL"
        }
        val payload = NativeTagLibBindings.readNative(input.path, input.fileName, input.bytes)
        coroutineContext.ensureActive()
        payload?.decodeToString()?.let(::decodeTagLibPayload)
    }
}

/** Android 通过 JNI 适配器写入官方 TagLib；路径写入原地保存，内存写入返回 TagLib 输出的完整字节。 / Android writes through the JNI adapter; path input saves in place while memory input returns the complete TagLib output bytes. */
internal class JvmTagLibWriter : TagLibWriter {
    override val available: Boolean get() = nativeLoadFailure == null

    override suspend fun write(input: TagLibInput, patch: TagLibPatch): TagLibWriteResult =
        withContext(Dispatchers.IO) {
            if (!available) return@withContext TagLibWriteResult.Unavailable
            coroutineContext.ensureActive()
            require('\u0000' !in input.fileName && input.path?.contains('\u0000') != true) {
                "TagLib input names must not contain NUL"
            }
            val payload = encodeTagLibWritePayload(patch)
            val memoryInput = input.path.isNullOrBlank()
            val result = if (memoryInput) {
                val bytes = input.bytes ?: return@withContext TagLibWriteResult.Failure(
                    "TagLib write requires a path or bytes input",
                )
                NativeTagLibBindings.writeMemoryNative(input.fileName, bytes, payload)
            } else {
                NativeTagLibBindings.writePathNative(input.path, payload)
            }
            coroutineContext.ensureActive()
            val json = result?.decodeToString()
                ?: return@withContext TagLibWriteResult.Failure("TagLib native write returned no result")
            val decoded = decodeTagLibWriteResult(json)
            if (memoryInput && decoded is TagLibWriteResult.Success && decoded.bytes == null) {
                TagLibWriteResult.Failure("TagLib memory write did not return the updated file bytes")
            } else {
                decoded
            }
        }
}

private val nativeLoadFailure: Throwable? by lazy {
    NativeTagLibBindings.loadFailure ?: try {
        check(NativeTagLibBindings.versionNative() == TagLib.CORE_VERSION) { "Unexpected native TagLib core version" }
        null
    } catch (error: LinkageError) {
        error
    } catch (error: Exception) {
        error
    }
}
