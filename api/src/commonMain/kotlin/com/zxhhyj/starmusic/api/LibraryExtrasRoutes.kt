package com.zxhhyj.starmusic.api

import com.zxhhyj.music.protocol.StarMusicApiPaths
import com.zxhhyj.music.protocol.music.LyricsDto
import com.zxhhyj.music.protocol.music.LyricsUpdateRequest
import com.zxhhyj.music.protocol.music.PlayEventDto
import com.zxhhyj.music.protocol.music.PlayHistoryResponse
import com.zxhhyj.music.protocol.music.PlayReportRequest
import com.zxhhyj.music.protocol.music.PlaylistCreateRequest
import com.zxhhyj.music.protocol.music.PlaylistDto
import com.zxhhyj.music.protocol.music.PlaylistsResponse
import com.zxhhyj.music.protocol.music.PlaylistRenameRequest
import com.zxhhyj.music.protocol.music.PlaylistTracksRequest
import com.zxhhyj.music.protocol.music.SearchResponse
import com.zxhhyj.starmusic.auth.AuthService
import com.zxhhyj.starmusic.library.LibraryService
import com.zxhhyj.starmusic.library.PlayEvent
import com.zxhhyj.starmusic.library.Playlist
import com.zxhhyj.starmusic.library.Track
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable
import kotlin.coroutines.cancellation.CancellationException

/**
 * 曲库的延伸能力：搜索、歌词、歌单、播放上报。
 *
 * 与 [libraryModule] 一样只依赖 ktor-server-core，鉴权同为 Bearer 访问令牌。
 */
fun Application.libraryExtrasModule(
    service: LibraryService,
    auth: AuthService,
    nowMillis: () -> Long,
    newId: () -> String,
    coverUrls: (suspend (userId: String, trackId: String) -> String?)? = null,
    trackCoverUrl: (suspend (Track) -> String?)? = null,
) {
    installApiPlugins()

    routing {
        route("/api/v1") {
            // ---- 搜索 ----
            get("/search") {
                val userId = call.requireUser(auth)
                val rows = service.search(
                    userId = userId,
                    query = call.request.queryParameters["q"],
                    limit = call.request.queryParameters["limit"]?.toIntOrNull(),
                )
                val tracks = rows.map { track ->
                    val cover = if (trackCoverUrl != null) trackCoverUrl(track) else coverUrls?.invoke(userId, track.id)
                    track.toDto(cover)
                }
                call.respond(SearchResponse(tracks))
            }

            // ---- 歌词 ----
            get("/tracks/{id}/lyrics") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val text = service.lyrics(userId, id)
                call.respond(LyricsDto(trackId = id, text = text, format = lyricsFormat(text)))
            }

            put("/tracks/{id}/lyrics") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val body = call.receive<LyricsUpdateRequest>()
                service.setLyrics(userId, id, body.text)
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- 歌单 ----
            get("/playlists") {
                val userId = call.requireUser(auth)
                call.respond(PlaylistsResponse(service.playlists(userId).map { it.toDto() }))
            }

            post("/playlists") {
                val userId = call.requireUser(auth)
                val body = call.receive<PlaylistCreateRequest>()
                val playlist = service.createPlaylist(userId, body.name, body.trackIds, nowMillis(), newId)
                call.respond(HttpStatusCode.Created, playlist.toDto(service))
            }

            get("/playlists/{id}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                call.respond(service.playlist(userId, id).toDto(service))
            }

            patch("/playlists/{id}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                service.renamePlaylist(userId, id, call.receive<PlaylistRenameRequest>().name, nowMillis())
                call.respond(HttpStatusCode.NoContent)
            }

            delete("/playlists/{id}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                service.deletePlaylist(userId, id)
                call.respond(HttpStatusCode.NoContent)
            }

            post("/playlists/{id}/tracks") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val added = service.addPlaylistTracks(userId, id, call.receive<PlaylistTracksRequest>().trackIds, nowMillis())
                call.respond(PlaylistTracksAddedResponse(added))
            }

            delete("/playlists/{id}/tracks/{trackId}") {
                val userId = call.requireUser(auth)
                val id = requireNotNull(call.parameters["id"]) { "missing id" }
                val trackId = requireNotNull(call.parameters["trackId"]) { "missing trackId" }
                service.removePlaylistTrack(userId, id, trackId, nowMillis())
                call.respond(HttpStatusCode.NoContent)
            }

            // ---- 播放上报 ----
            post("/plays") {
                val userId = call.requireUser(auth)
                val body = call.receive<PlayReportRequest>()
                service.recordPlay(
                    userId = userId,
                    trackId = body.trackId,
                    positionMs = body.positionMs,
                    completed = body.completed,
                    now = nowMillis(),
                ) { newId() }
                call.respond(HttpStatusCode.NoContent)
            }

            get("/plays") {
                val userId = call.requireUser(auth)
                val limit = call.request.queryParameters["limit"]?.toIntOrNull()
                call.respond(PlayHistoryResponse(service.recentPlays(userId, limit).map { it.toDto() }))
            }
        }
    }
}

/** 带时间轴的就是 LRC，否则当纯文本，客户端据此决定要不要解析。 */
private fun lyricsFormat(text: String?): String? = when {
    text == null -> null
    text.lineSequence().any { LRC_LINE.containsMatchIn(it) } -> "lrc"
    else -> "plain"
}

private val LRC_LINE = Regex("""^\[\d{1,2}:\d{2}(?:[.:]\d{1,3})?]""")

@Serializable
data class PlaylistTracksAddedResponse(val added: Int)

private fun Playlist.toDto(): PlaylistDto = PlaylistDto(
    id = id,
    name = name,
    trackCount = trackCount,
    createdAt = createdAt,
    updatedAt = updatedAt,
)

private suspend fun Playlist.toDto(service: LibraryService): PlaylistDto {
    val tracks = entries.mapNotNull { entry ->
        try {
            service.track(userId, entry.trackId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }?.toDto()
    }
    return PlaylistDto(
        id = id,
        name = name,
        trackCount = entries.size,
        createdAt = createdAt,
        updatedAt = updatedAt,
        tracks = tracks,
    )
}

private fun PlayEvent.toDto(): PlayEventDto = PlayEventDto(
    trackId = trackId,
    playedAt = playedAt,
    positionMs = positionMs,
    completed = completed,
)
