package com.zxhhyj.starmusic.auth

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.posix.close
import platform.posix.open
import platform.posix.read

/**
 * Linux（及其它 POSIX）的密码学安全随机源：`/dev/urandom`。
 *
 * 短读要循环补齐——内核在熵充足时不会短读，但不能假设。
 *
 * 计数的类型在 POSIX 上是 `ULong`、在 mingw 的 CRT 上是 `UInt`，
 * 所以用 `convert()` 让编译器按目标平台推断。Windows 走
 * `SecureRandom.windows.kt` 的 `BCryptGenRandom`，不用这个文件。
 */
@OptIn(ExperimentalForeignApi::class)
internal actual fun platformRandomBytes(size: Int): ByteArray {
    require(size > 0) { "size must be positive" }
    val out = ByteArray(size)
    val fd = open("/dev/urandom", 0)
    check(fd >= 0) { "cannot open /dev/urandom" }
    try {
        var offset = 0
        out.usePinned { pinned ->
            while (offset < size) {
                val n = read(fd, pinned.addressOf(offset), (size - offset).convert())
                check(n > 0) { "short read from /dev/urandom" }
                offset += n.toInt()
            }
        }
    } finally {
        close(fd)
    }
    return out
}
