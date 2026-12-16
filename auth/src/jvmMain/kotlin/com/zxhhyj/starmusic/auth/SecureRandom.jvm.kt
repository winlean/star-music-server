package com.zxhhyj.starmusic.auth

import java.security.SecureRandom

private val random = SecureRandom()

internal actual fun platformRandomBytes(size: Int): ByteArray =
    ByteArray(size).also { random.nextBytes(it) }
