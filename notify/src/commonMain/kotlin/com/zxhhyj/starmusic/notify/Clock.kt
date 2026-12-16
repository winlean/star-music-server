package com.zxhhyj.starmusic.notify

/**
 * 当前 epoch 秒。
 *
 * 签名需要精确到秒的墙上时间；`kotlin.time` 只有单调时钟，所以按平台读系统时间。
 */
internal expect fun currentEpochSeconds(): Long
