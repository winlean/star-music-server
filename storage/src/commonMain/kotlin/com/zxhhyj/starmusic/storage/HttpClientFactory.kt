package com.zxhhyj.starmusic.storage

import io.ktor.client.HttpClient

/**
 * 出站 HTTP 客户端。
 *
 * **必须按平台选引擎**：Ktor 的 CIO 引擎在 Kotlin/Native 上不支持 TLS
 * （运行时报 `TLS sessions are not supported on Native platform`），
 * 而 COS / SES 都是 HTTPS。Native 侧走 curl 引擎（Linux/macOS 自带 libcurl）。
 */
expect fun defaultHttpClient(): HttpClient
