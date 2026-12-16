package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO

actual fun defaultHttpClient(): HttpClient = HttpClient(CIO) { followRedirects = false }
