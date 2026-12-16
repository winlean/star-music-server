package com.zxhhyj.taglib

/**
 * 桌面 JVM 的 JNI 绑定：加载随平台分发的 taglib_bridge_jni。
 *
 * 与 Android 共用同一份 jni.cpp，因此签名完全一致；区别只在库从哪里加载。
 * Desktop JVM binding loading taglib_bridge_jni; it shares jni.cpp with Android so the signatures match exactly.
 */
object NativeTagLibBindings {

    // 必须在对象初始化时就加载：external 方法一被调用就需要库已就位，
    // 懒加载会让「第一次调用」和「加载」之间产生竞态。
    // Load eagerly: any external call needs the library already mapped, and lazy loading races that first call.
    val loadFailure: Throwable? = try {
        System.loadLibrary("taglib_bridge_jni")
        null
    } catch (error: LinkageError) {
        error
    } catch (error: Exception) {
        error
    }

    @JvmStatic
    external fun versionNative(): String

    @JvmStatic
    external fun readNative(path: String?, fileName: String, bytes: ByteArray?): ByteArray?

    @JvmStatic
    external fun writePathNative(path: String, patchJson: String): ByteArray?

    @JvmStatic
    external fun writeMemoryNative(fileName: String, bytes: ByteArray, patchJson: String): ByteArray?

    // ---- 句柄式 API：jlong 就是官方 TagLib 的 FileRef ----

    @JvmStatic
    external fun openPathHandleNative(path: String): Long

    @JvmStatic
    external fun openMemoryHandleNative(fileName: String, bytes: ByteArray): Long

    @JvmStatic
    external fun tagTextNative(handle: Long, field: Int): String?

    @JvmStatic
    external fun tagIntNative(handle: Long, field: Int): Int

    @JvmStatic
    external fun audioIntNative(handle: Long, field: Int): Int

    @JvmStatic
    external fun propertiesTextNative(handle: Long, key: String): String?

    @JvmStatic
    external fun coverNative(handle: Long): ByteArray?

    @JvmStatic
    external fun coverMimeNative(handle: Long): String?

    @JvmStatic
    external fun closeHandleNative(handle: Long)
}
