package com.zxhhyj.taglib

/** Android 从随 AAR 打包的对应 ABI 加载官方 TagLib JNI。 / Android loads official TagLib JNI from the ABI bundled in the AAR. */
actual fun createTagLibReader(): TagLibReader = JvmTagLibReader()

/** Android 通过同一 JNI 写入官方 TagLib；SAF 等只有字节的场景由调用方负责把写回字节落盘。 / Android writes through the same JNI; bytes-only inputs (e.g. SAF) leave persisting the returned bytes to the caller. */
actual fun createTagLibWriter(): TagLibWriter = JvmTagLibWriter()
