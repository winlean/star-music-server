package com.zxhhyj.starmusic.api

import com.zxhhyj.starmusic.library.MediaNodeLoad
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalAtomicApi::class)
class MediaLoadMeter {
    private val uploads = AtomicInt(0)
    private val streams = AtomicInt(0)
    private val bytesIn = AtomicLong(0L)
    private val bytesOut = AtomicLong(0L)
    private var sampledAt: Long? = null
    private var inputRate = 0L
    private var outputRate = 0L

    fun uploadStarted() { uploads.fetchAndAdd(1) }
    fun uploadFinished() { uploads.fetchAndAdd(-1) }
    fun streamStarted() { streams.fetchAndAdd(1) }
    fun streamFinished() { streams.fetchAndAdd(-1) }
    fun received(bytes: Long) { bytesIn.fetchAndAdd(bytes) }
    fun sent(bytes: Long) { bytesOut.fetchAndAdd(bytes) }

    fun sample(nowMillis: Long): MediaNodeLoad {
        val elapsed = sampledAt?.let { nowMillis - it }
        if (elapsed != null && elapsed > 0) {
            val incoming = (bytesIn.exchange(0L).toDouble() * 1000 / elapsed).toLong()
            val outgoing = (bytesOut.exchange(0L).toDouble() * 1000 / elapsed).toLong()
            inputRate = (incoming + inputRate) / 2
            outputRate = (outgoing + outputRate) / 2
        }
        sampledAt = nowMillis
        return MediaNodeLoad(uploads.load(), streams.load(), inputRate, outputRate)
    }
}
