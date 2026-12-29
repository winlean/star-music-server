package com.zxhhyj.starmusic.api

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond

internal fun ApplicationCall.allowMediaOrigin(origin: String?): Boolean {
    val requestOrigin = request.headers[HttpHeaders.Origin] ?: return true
    if (origin == null || requestOrigin != origin) return false
    response.header(HttpHeaders.AccessControlAllowOrigin, origin)
    response.header(HttpHeaders.AccessControlExposeHeaders, "Retry-After")
    response.header(HttpHeaders.Vary, HttpHeaders.Origin)
    return true
}

internal suspend fun ApplicationCall.mediaPreflight(origin: String?, method: String, headers: Set<String>) {
    val requestedHeaders = request.headers[HttpHeaders.AccessControlRequestHeaders].orEmpty()
        .split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (request.headers[HttpHeaders.Origin] == null ||
        request.headers[HttpHeaders.AccessControlRequestMethod] != method ||
        requestedHeaders.any { it !in headers } || !allowMediaOrigin(origin)
    ) {
        respond(HttpStatusCode.Forbidden)
        return
    }
    response.header(HttpHeaders.AccessControlAllowMethods, method)
    response.header(HttpHeaders.AccessControlAllowHeaders, headers.joinToString(", "))
    response.header(HttpHeaders.AccessControlMaxAge, "600")
    respond(HttpStatusCode.NoContent)
}
