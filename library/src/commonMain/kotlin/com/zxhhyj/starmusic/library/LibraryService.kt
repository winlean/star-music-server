package com.zxhhyj.starmusic.library

/** 曲库相关的领域错误。API 层映射成状态码。 */
sealed class LibraryError(message: String) : Exception(message) {
    data object TrackNotFound : LibraryError("track not found")
    data object PlaylistNotFound : LibraryError("playlist not found")
    data object InvalidCursor : LibraryError("invalid cursor")
    data object InvalidRange : LibraryError("invalid date range")
    data class InvalidArgument(val detail: String) : LibraryError(detail)
}

/**
 * 曲库服务：把仓储拼成路由要的形状，并在这里做参数校验。
 *
 * 只读为主——写操作（上传、删除）走各自的用例，避免把事务边界散落在路由里。
 */
class LibraryService(
    private val tracks: TrackRepository,
    private val quotas: QuotaRepository,
    private val plans: PlanRepository,
    private val playlistRepo: PlaylistRepository = InMemoryPlaylistRepository(tracks),
    private val playEventRepo: PlayEventRepository = InMemoryPlayEventRepository(),
) {

    suspend fun pageTracks(userId: String, cursor: String?, limit: Int?): Pair<List<Track>, String?> {
        val size = (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        val decoded = cursor?.let { TrackCursor.decode(it) ?: throw LibraryError.InvalidCursor }
        val rows = tracks.page(userId, decoded, size)
        val next = rows.lastOrNull()?.let { TrackCursor(it.createdAt, it.id).encode() }
            ?.takeIf { rows.size == size }
        return rows to next
    }

    suspend fun track(userId: String, id: String): Track =
        tracks.find(userId, id) ?: throw LibraryError.TrackNotFound

    /** 软删除：立刻从曲库消失，物理删除交给 worker。 */
    suspend fun deleteTrack(userId: String, id: String, now: Long): Unit {
        if (!tracks.softDelete(userId, id, now)) throw LibraryError.TrackNotFound
    }

    suspend fun quota(userId: String): Quota = quotas.quota(userId)

    suspend fun usage(userId: String, from: String?, to: String?, today: String): List<UsageRow> {
        val fromDay = from ?: today
        val toDay = to ?: today
        if (!isIsoDate(fromDay) || !isIsoDate(toDay)) throw LibraryError.InvalidRange
        if (fromDay > toDay) throw LibraryError.InvalidRange
        return quotas.usage(userId, fromDay, toDay)
    }

    // ---- 搜索 ----

    /** 按标题/艺人/专辑搜索。空查询返回空列表，不把整库当结果。 */
    suspend fun search(userId: String, query: String?, limit: Int?): List<Track> {
        val needle = query?.trim().orEmpty()
        if (needle.isEmpty()) return emptyList()
        return tracks.search(userId, needle, (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT))
    }

    // ---- 歌词 ----

    suspend fun lyrics(userId: String, trackId: String): String? =
        (tracks.find(userId, trackId) ?: throw LibraryError.TrackNotFound).lyrics

    /** 写入歌词；传空字符串表示清除。 */
    suspend fun setLyrics(userId: String, trackId: String, text: String?) {
        val cleaned = text?.trim()?.ifEmpty { null }
        if (cleaned != null && cleaned.length > MAX_LYRICS_LENGTH) {
            throw LibraryError.InvalidArgument("lyrics too long")
        }
        if (!tracks.updateLyrics(userId, trackId, cleaned)) throw LibraryError.TrackNotFound
    }

    // ---- 歌单 ----

    suspend fun playlists(userId: String): List<Playlist> = playlistRepo.list(userId)

    suspend fun playlist(userId: String, id: String): Playlist =
        playlistRepo.get(userId, id) ?: throw LibraryError.PlaylistNotFound

    suspend fun createPlaylist(
        userId: String,
        name: String?,
        trackIds: List<String>,
        now: Long,
        newId: () -> String,
    ): Playlist {
        val cleaned = validatePlaylistName(name)
        val id = newId()
        val created = playlistRepo.create(userId, Playlist(id, userId, cleaned, now, now))
        if (!created) throw LibraryError.InvalidArgument("playlist id already exists")
        if (trackIds.isNotEmpty()) playlistRepo.addTracks(userId, id, normalizeTrackIds(trackIds), now)
        return playlist(userId, id)
    }

    suspend fun renamePlaylist(userId: String, id: String, name: String?, now: Long) {
        val cleaned = validatePlaylistName(name)
        if (!playlistRepo.rename(userId, id, cleaned, now)) throw LibraryError.PlaylistNotFound
    }

    suspend fun deletePlaylist(userId: String, id: String) {
        if (!playlistRepo.delete(userId, id)) throw LibraryError.PlaylistNotFound
    }

    suspend fun addPlaylistTracks(userId: String, id: String, trackIds: List<String>, now: Long): Int {
        playlist(userId, id)
        if (trackIds.isEmpty()) return 0
        return playlistRepo.addTracks(userId, id, normalizeTrackIds(trackIds), now)
    }

    suspend fun removePlaylistTrack(userId: String, id: String, trackId: String, now: Long) {
        playlist(userId, id)
        if (!playlistRepo.removeTrack(userId, id, trackId, now)) throw LibraryError.TrackNotFound
    }

    // ---- 播放上报 ----

    suspend fun recordPlay(
        userId: String,
        trackId: String,
        positionMs: Int,
        completed: Boolean,
        now: Long,
        newId: () -> String,
    ) {
        tracks.find(userId, trackId) ?: throw LibraryError.TrackNotFound
        val position = positionMs.coerceIn(0, MAX_POSITION_MS)
        playEventRepo.record(userId, newId(), PlayEvent(trackId, now, position, completed))
    }

    suspend fun recentPlays(userId: String, limit: Int?): List<PlayEvent> =
        playEventRepo.recent(userId, (limit ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT))

    private fun validatePlaylistName(name: String?): String {
        val cleaned = name?.trim().orEmpty()
        if (cleaned.isEmpty()) throw LibraryError.InvalidArgument("playlist name required")
        if (cleaned.length > MAX_PLAYLIST_NAME) throw LibraryError.InvalidArgument("playlist name too long")
        return cleaned
    }

    private fun normalizeTrackIds(trackIds: List<String>): List<String> =
        trackIds.filter { it.isNotBlank() }.distinct().take(MAX_PLAYLIST_TRACKS)

    /** 用户端套餐列表只展示在售套餐；下架套餐仍可被管理员查看，但不再对外提供。 */
    suspend fun plans(): List<Plan> = plans.plans().filter { it.active }

    suspend fun subscription(userId: String): Subscription? = plans.subscription(userId)

    private fun isIsoDate(value: String): Boolean =
        value.length == 10 && value[4] == '-' && value[7] == '-' &&
                value.filterIndexed { i, _ -> i != 4 && i != 7 }.all { it.isDigit() }

    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        private const val MAX_PLAYLIST_NAME = 100
        private const val MAX_PLAYLIST_TRACKS = 500
        private const val MAX_LYRICS_LENGTH = 200_000
        private const val MAX_POSITION_MS = 24 * 60 * 60 * 1000
    }
}
