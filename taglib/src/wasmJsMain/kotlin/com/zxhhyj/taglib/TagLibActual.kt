package com.zxhhyj.taglib

/**
 * 浏览器端没有 TagLib 原生后端（TagLib 是 C++，无法在 wasm 里链接）。
 *
 * 按模块既有约定，缺失后端必须**明确失败**而不是降级到自写解析器：
 * [TagLib.available] 为 false，读取抛 [TagLibBackendUnavailableException]，
 * 写入由 [TagLib.write] 直接返回 [TagLibWriteResult.Unavailable]。
 */
private object UnavailableReader : TagLibReader {
    override val available: Boolean = false
    override suspend fun read(input: TagLibInput): TagLibMetadata? =
        throw TagLibBackendUnavailableException("wasm 端没有 TagLib 后端")
}

private object UnavailableWriter : TagLibWriter {
    override val available: Boolean = false
    override suspend fun write(input: TagLibInput, patch: TagLibPatch): TagLibWriteResult =
        TagLibWriteResult.Unavailable
}

actual fun createTagLibReader(): TagLibReader = UnavailableReader

actual fun createTagLibWriter(): TagLibWriter = UnavailableWriter
