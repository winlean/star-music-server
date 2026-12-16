package com.zxhhyj.taglib

import com.zxhhyj.taglib.nativebridge.OhosTagLibBindings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private class OhosTagLibReader : TagLibReader {
    override val available: Boolean = OhosTagLibBindings.version() == TagLib.CORE_VERSION

    override suspend fun read(input: TagLibInput): TagLibMetadata? = withContext(Dispatchers.Default) {
        currentCoroutineContext().ensureActive()
        if (!available) {
            throw TagLibBackendUnavailableException("OHOS TagLib must match ${TagLib.CORE_VERSION}")
        }
        if ('\u0000' in input.fileName || input.path?.contains('\u0000') == true) {
            return@withContext null
        }
        val payload = if (!input.path.isNullOrBlank()) {
            OhosTagLibBindings.readPath(input.path)
        } else {
            val bytes = input.bytes ?: return@withContext null
            OhosTagLibBindings.readMemory(input.fileName, bytes)
        }
        currentCoroutineContext().ensureActive()
        payload?.let(::decodeTagLibPayload)
    }
}

private class OhosTagLibWriter : TagLibWriter {
    override val available: Boolean = OhosTagLibBindings.version() == TagLib.CORE_VERSION

    override suspend fun write(input: TagLibInput, patch: TagLibPatch): TagLibWriteResult =
        withContext(Dispatchers.Default) {
            currentCoroutineContext().ensureActive()
            if (!available) return@withContext TagLibWriteResult.Unavailable
            if ('\u0000' in input.fileName || input.path?.contains('\u0000') == true) {
                return@withContext TagLibWriteResult.Failure("TagLib input names must not contain NUL")
            }
            val payload = encodeTagLibWritePayload(patch)
            val result = if (!input.path.isNullOrBlank()) {
                OhosTagLibBindings.writePath(input.path, payload)
            } else {
                val bytes = input.bytes ?: return@withContext TagLibWriteResult.Failure(
                    "TagLib write requires a path or bytes input",
                )
                if (bytes.isEmpty()) {
                    return@withContext TagLibWriteResult.Failure(
                        "TagLib write requires a non-empty byte input",
                    )
                }
                OhosTagLibBindings.writeMemory(input.fileName, bytes, payload)
            }
            currentCoroutineContext().ensureActive()
            result?.let(::decodeTagLibWriteResult)
                ?: TagLibWriteResult.Failure("OHOS TagLib write returned no result")
        }
}

actual fun createTagLibReader(): TagLibReader = OhosTagLibReader()
actual fun createTagLibWriter(): TagLibWriter = OhosTagLibWriter()
