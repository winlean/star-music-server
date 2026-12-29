package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.UploadGrantRequest
import com.zxhhyj.music.protocol.music.UploadGrantResponse
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.auth.Base64Url
import com.zxhhyj.starmusic.auth.SecureRandomSource
import com.zxhhyj.starmusic.auth.Sha256
import com.zxhhyj.starmusic.library.MediaNodeRegistry
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException

internal fun uploadTicketDigest(ticket: String): String = Sha256.hex(ticket.encodeToByteArray())

fun Application.mediaGrantModule(
    auth: AuthService,
    nodes: MediaNodeRegistry,
    newTicket: () -> String = { Base64Url.encode(SecureRandomSource.bytes(32)) },
    maxUploadBytes: Long = MAX_UPLOAD_BYTES,
) {
    installApiPlugins()
    routing {
        post(StarMusicApiPaths.MEDIA_UPLOAD_GRANTS) {
            val userId = call.requireUser(auth)
            call.guard?.allow(TransferKind.UPLOAD)
            val size = call.receive<UploadGrantRequest>().sizeBytes
            if (size <= 0) {
                call.respond(HttpStatusCode.BadRequest, ErrorResponse("upload must not be empty"))
                return@post
            }
            if (size > maxUploadBytes) {
                call.respond(HttpStatusCode.PayloadTooLarge, ErrorResponse("upload exceeds maximum file size"))
                return@post
            }
            val ticket = newTicket()
            val grant = try {
                nodes.reserveUploadGrant(userId, size, uploadTicketDigest(ticket))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (grant == null) {
                call.response.header("Retry-After", "15")
                call.guard?.recordLimit()
                call.respond(HttpStatusCode.ServiceUnavailable, ErrorResponse("no media upload node available"))
                return@post
            }
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respond(UploadGrantResponse(grant.node.origin + StarMusicApiPaths.MEDIA_UPLOAD, ticket, grant.expiresAt))
        }
    }
}
