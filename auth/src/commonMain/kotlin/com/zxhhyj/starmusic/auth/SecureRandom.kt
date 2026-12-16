package com.zxhhyj.starmusic.auth

/**
 * 密码学安全随机源。
 *
 * JVM 走 `java.security.SecureRandom`，Native 直接读 `/dev/urandom`——两者都是操作系统
 * 提供的 CSPRNG，不需要额外依赖。**不要**用 `kotlin.random.Random` 替代：那是可预测的 PRNG。
 */
public object SecureRandomSource : RandomSource {
    override fun bytes(size: Int): ByteArray {
        require(size > 0) { "size must be positive" }
        return platformRandomBytes(size)
    }
}

/** 平台随机字节；失败必须抛异常，不能退化成弱随机。 */
internal expect fun platformRandomBytes(size: Int): ByteArray
