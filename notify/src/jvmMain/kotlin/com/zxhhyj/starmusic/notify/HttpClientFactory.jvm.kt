package com.zxhhyj.starmusic.notify

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

actual fun defaultHttpClient(): HttpClient = HttpClient(CIO)
