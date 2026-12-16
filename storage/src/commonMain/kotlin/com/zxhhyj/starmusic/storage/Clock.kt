package com.zxhhyj.starmusic.storage

/** 当前 epoch 秒（签名有效期要用墙上时间）。 */
internal expect fun currentEpochSeconds(): Long
