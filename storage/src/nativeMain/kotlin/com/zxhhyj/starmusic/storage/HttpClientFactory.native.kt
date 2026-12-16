package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.curl.Curl

actual fun defaultHttpClient(): HttpClient = HttpClient(Curl) { followRedirects = false }
