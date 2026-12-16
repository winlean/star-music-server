package com.zxhhyj.starmusic.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import platform.windows.BCryptGenRandom

/**
 * Windows 的密码学安全随机源：`BCryptGenRandom`。
 *
 * 为什么不能用 `/dev/urandom`：那是 POSIX 的字符设备，Windows 上没有，
 * 打开会直接失败——mingw 目标以前只有一份共用实现，编译能过、一跑注册就崩。
 *
 * `null` 作算法句柄 + [BCRYPT_USE_SYSTEM_PREFERRED_RNG] 是微软推荐的用法：
 * 让系统选它首选的算法（当前是 AES-CTR DRBG），不需要我们手动开/关句柄。
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun platformRandomBytes(size: Int): ByteArray {
    require(size > 0) { "size must be positive" }
    val out = ByteArray(size)
    out.usePinned { pinned ->
        val status = BCryptGenRandom(
            /* hAlgorithm = */ null,
            /* pbBuffer   = */ pinned.addressOf(0).reinterpret(),
            /* cbBuffer   = */ size.convert(),
            /* dwFlags    = */ BCRYPT_USE_SYSTEM_PREFERRED_RNG,
        )
        // NTSTATUS：0 == STATUS_SUCCESS，非 0 一律当失败——拿不到随机数就不能继续发令牌。
        check(status == 0) { "BCryptGenRandom failed: 0x${status.toString(16)}" }
    }
    return out
}

/** `BCRYPT_USE_SYSTEM_PREFERRED_RNG`，mingw 的 platform 库没导出这个常量时用字面量。 */
private const val BCRYPT_USE_SYSTEM_PREFERRED_RNG: UInt = 0x00000002u
