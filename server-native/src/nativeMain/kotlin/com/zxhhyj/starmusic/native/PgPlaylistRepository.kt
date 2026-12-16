@file:OptIn(com.zxhhyj.storm.ExperimentalStormApi::class)

package com.zxhhyj.starmusic.native

import com.zxhhyj.starmusic.library.PlayEvent
import com.zxhhyj.starmusic.library.PlayEventRepository
import com.zxhhyj.starmusic.library.Playlist
import com.zxhhyj.starmusic.library.PlaylistEntry
import com.zxhhyj.starmusic.library.PlaylistRepository
import com.zxhhyj.storm.crud.form
import com.zxhhyj.storm.database.ReadWriteDatabase
import com.zxhhyj.storm.dsl.ConditionalExpression.Companion.eq
import com.zxhhyj.storm.dsl.SortOrder

/**
 * 歌单仓储（PostgreSQL）。
 *
 * 写入用原生 SQL：`t_playlist_track.id` 是 BIGSERIAL，交给数据库生成比在 DSL 里模拟自增更省事；
 * 读取仍是 DSL，条件与排序都在数据库侧完成。
 */
class PgPlaylistRepository(private val db: ReadWriteDatabase) : PlaylistRepository {

    override suspend fun list(userId: String): List<Playlist> =
        db.form(PlaylistTable)
            .select(PlaylistTable.id, PlaylistTable.name, PlaylistTable.createdAt, PlaylistTable.updatedAt)
            .where { PlaylistTable.userId eq userId }
            .orderBy(PlaylistTable.updatedAt, SortOrder.DESC)
            .toList()
            .map { row ->
                val id = row[PlaylistTable.id]
                Playlist(
                    id = id,
                    userId = userId,
                    name = row[PlaylistTable.name],
                    createdAt = row[PlaylistTable.createdAt],
                    updatedAt = row[PlaylistTable.updatedAt],
                    trackCount = entriesOf(id).size,
                )
            }

    override suspend fun get(userId: String, id: String): Playlist? {
        val row = db.form(PlaylistTable)
            .select(PlaylistTable.id, PlaylistTable.name, PlaylistTable.createdAt, PlaylistTable.updatedAt)
            .where { (PlaylistTable.id eq id) and (PlaylistTable.userId eq userId) }
            .firstOrNull() ?: return null
        val entries = entriesOf(id)
        return Playlist(
            id = row[PlaylistTable.id],
            userId = userId,
            name = row[PlaylistTable.name],
            createdAt = row[PlaylistTable.createdAt],
            updatedAt = row[PlaylistTable.updatedAt],
            trackCount = entries.size,
            entries = entries,
        )
    }

    override suspend fun create(userId: String, playlist: Playlist): Boolean =
        db.execSQL(
            "INSERT INTO t_playlist (id, user_id, name, created_at, updated_at) VALUES (?, ?, ?, ?, ?) " +
                "ON CONFLICT (id) DO NOTHING",
            listOf(playlist.id, userId, playlist.name, playlist.createdAt, playlist.updatedAt),
        ) > 0

    override suspend fun rename(userId: String, id: String, name: String, now: Long): Boolean =
        db.execSQL(
            "UPDATE t_playlist SET name = ?, updated_at = ? WHERE id = ? AND user_id = ?",
            listOf(name, now, id, userId),
        ) > 0

    override suspend fun delete(userId: String, id: String): Boolean =
        db.execSQL("DELETE FROM t_playlist WHERE id = ? AND user_id = ?", listOf(id, userId)) > 0

    override suspend fun addTracks(userId: String, id: String, trackIds: List<String>, now: Long): Int {
        val owned = ownerOf(userId, id) ?: return 0
        if (!owned) return 0
        val existing = entriesOf(id).mapTo(mutableSetOf()) { it.trackId }
        var added = 0
        for (trackId in trackIds) {
            if (trackId in existing) continue
            val inserted = db.execSQL(
                "INSERT INTO t_playlist_track (playlist_id, track_key, ref_track_id, added_at) " +
                    "SELECT ?, ?, t.id, ? FROM t_track t " +
                    "WHERE t.id = ? AND t.user_id = ? AND t.deleted_at IS NULL",
                listOf(id, trackId, now, trackId, userId),
            ) > 0
            if (inserted) {
                existing += trackId
                added++
            }
        }
        if (added > 0) touch(id, now)
        return added
    }

    override suspend fun removeTrack(userId: String, id: String, trackId: String, now: Long): Boolean {
        if (ownerOf(userId, id) != true) return false
        val removed = db.execSQL(
            "DELETE FROM t_playlist_track WHERE playlist_id = ? AND ref_track_id = ?",
            listOf(id, trackId),
        ) > 0
        if (removed) touch(id, now)
        return removed
    }

    private suspend fun touch(id: String, now: Long) {
        db.execSQL("UPDATE t_playlist SET updated_at = ? WHERE id = ?", listOf(now, id))
    }

    /** null 表示歌单不存在或不属于该用户；false 仅用于内部区分。 */
    private suspend fun ownerOf(userId: String, id: String): Boolean? =
        db.form(PlaylistTable)
            .select(PlaylistTable.id)
            .where { (PlaylistTable.id eq id) and (PlaylistTable.userId eq userId) }
            .firstOrNull()
            ?.let { true }

    private suspend fun entriesOf(playlistId: String): List<PlaylistEntry> =
        db.form(PlaylistTrackTable)
            .select(PlaylistTrackTable.refTrackId, PlaylistTrackTable.addedAt)
            .where { PlaylistTrackTable.playlistId eq playlistId }
            .orderBy(PlaylistTrackTable.addedAt, SortOrder.ASC)
            .toList()
            .mapNotNull { row ->
                row.getOrNull(PlaylistTrackTable.refTrackId)?.let { PlaylistEntry(it, row[PlaylistTrackTable.addedAt]) }
            }
}

/** 播放上报（PostgreSQL）。 */
class PgPlayEventRepository(private val db: ReadWriteDatabase) : PlayEventRepository {

    override suspend fun record(userId: String, id: String, event: PlayEvent) {
        db.execSQL(
            "INSERT INTO t_play_event (id, user_id, track_id, played_at, position_ms, completed) " +
                "VALUES (?, ?, ?, ?, ?, ?)",
            listOf(id, userId, event.trackId, event.playedAt, event.positionMs, event.completed),
        )
    }

    override suspend fun recent(userId: String, limit: Int): List<PlayEvent> =
        db.form(PlayEventTable)
            .select(PlayEventTable.trackId, PlayEventTable.playedAt, PlayEventTable.positionMs, PlayEventTable.completed)
            .where { PlayEventTable.userId eq userId }
            .orderBy(PlayEventTable.playedAt, SortOrder.DESC)
            .limit(limit)
            .toList()
            .map { row ->
                PlayEvent(
                    trackId = row[PlayEventTable.trackId],
                    playedAt = row[PlayEventTable.playedAt],
                    positionMs = row[PlayEventTable.positionMs],
                    completed = row[PlayEventTable.completed],
                )
            }
}
