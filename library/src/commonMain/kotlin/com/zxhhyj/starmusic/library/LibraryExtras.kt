package com.zxhhyj.starmusic.library

/** 歌单。`trackCount` 只在列表里填充，`entries` 只在详情里填充。 */
data class Playlist(
    val id: String,
    val userId: String,
    val name: String,
    val createdAt: Long,
    val updatedAt: Long,
    val trackCount: Int = 0,
    val entries: List<PlaylistEntry> = emptyList(),
)

/** 歌单里的一条引用。曲目被删时条目仍在，但取详情时会被过滤掉。 */
data class PlaylistEntry(val trackId: String, val addedAt: Long)

interface PlaylistRepository {
    suspend fun list(userId: String): List<Playlist>
    suspend fun get(userId: String, id: String): Playlist?
    suspend fun create(userId: String, playlist: Playlist): Boolean

    /** 重命名；返回是否命中。 */
    suspend fun rename(userId: String, id: String, name: String, now: Long): Boolean
    suspend fun delete(userId: String, id: String): Boolean

    /** 追加曲目（已存在的跳过），返回实际追加条数。 */
    suspend fun addTracks(userId: String, id: String, trackIds: List<String>, now: Long): Int
    suspend fun removeTrack(userId: String, id: String, trackId: String, now: Long): Boolean
}

/** 一次播放上报。`completed` 表示是否播完，用来和「点开就切」区分。 */
data class PlayEvent(
    val trackId: String,
    val playedAt: Long,
    val positionMs: Int,
    val completed: Boolean,
)

interface PlayEventRepository {
    suspend fun record(userId: String, id: String, event: PlayEvent)
    suspend fun recent(userId: String, limit: Int): List<PlayEvent>
}

/** 内存实现：领域测试与离线场景用。 */
class InMemoryPlaylistRepository(private val tracks: TrackRepository) : PlaylistRepository {
    private val playlists = mutableMapOf<String, Playlist>()
    private val entries = mutableMapOf<String, MutableList<PlaylistEntry>>()

    override suspend fun list(userId: String): List<Playlist> =
        playlists.values.filter { it.userId == userId }
            .sortedByDescending { it.updatedAt }
            .map { it.copy(trackCount = entries[it.id]?.size ?: 0) }

    override suspend fun get(userId: String, id: String): Playlist? {
        val playlist = playlists[id]?.takeIf { it.userId == userId } ?: return null
        val items = entries[id].orEmpty()
        return playlist.copy(trackCount = items.size, entries = items.toList())
    }

    override suspend fun create(userId: String, playlist: Playlist): Boolean {
        if (playlist.id in playlists) return false
        playlists[playlist.id] = playlist
        entries[playlist.id] = mutableListOf()
        return true
    }

    override suspend fun rename(userId: String, id: String, name: String, now: Long): Boolean {
        val current = playlists[id]?.takeIf { it.userId == userId } ?: return false
        playlists[id] = current.copy(name = name, updatedAt = now)
        return true
    }

    override suspend fun delete(userId: String, id: String): Boolean {
        if (playlists[id]?.userId != userId) return false
        playlists.remove(id)
        entries.remove(id)
        return true
    }

    override suspend fun addTracks(userId: String, id: String, trackIds: List<String>, now: Long): Int {
        val playlist = playlists[id]?.takeIf { it.userId == userId } ?: return 0
        val list = entries.getOrPut(id) { mutableListOf() }
        var added = 0
        for (trackId in trackIds) {
            if (list.any { it.trackId == trackId }) continue
            if (tracks.find(userId, trackId) == null) continue
            list += PlaylistEntry(trackId, now)
            added++
        }
        if (added > 0) playlists[id] = playlist.copy(updatedAt = now)
        return added
    }

    override suspend fun removeTrack(userId: String, id: String, trackId: String, now: Long): Boolean {
        val playlist = playlists[id]?.takeIf { it.userId == userId } ?: return false
        val removed = entries[id]?.removeAll { it.trackId == trackId } ?: false
        if (removed) playlists[id] = playlist.copy(updatedAt = now)
        return removed
    }
}

class InMemoryPlayEventRepository : PlayEventRepository {
    private val events = mutableListOf<Pair<String, PlayEvent>>()

    override suspend fun record(userId: String, id: String, event: PlayEvent) {
        events += userId to event
    }

    override suspend fun recent(userId: String, limit: Int): List<PlayEvent> =
        events.filter { it.first == userId }
            .map { it.second }
            .sortedByDescending { it.playedAt }
            .take(limit)
}
