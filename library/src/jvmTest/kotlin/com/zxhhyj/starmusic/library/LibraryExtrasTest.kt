package com.zxhhyj.starmusic.library

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val NOW = 1_800_000_000_000L

private fun seedTracks(): InMemoryTrackRepository = InMemoryTrackRepository(
    listOf(
        Track("t1", "u1", "u/u1/t1", "晴天", "周杰伦", "叶惠美", 200_000, 10, "audio/mpeg", NOW),
        Track("t2", "u1", "u/u1/t2", "夜曲", "周杰伦", "十一月的萧邦", 210_000, 10, "audio/mpeg", NOW - 1),
        Track("t3", "u1", "u/u1/t3", "Song For You", "ZARD", null, 190_000, 10, "audio/mpeg", NOW - 2),
        Track("t9", "u2", "u/u2/t9", "晴天", "别人的", null, 100_000, 10, "audio/mpeg", NOW),
    ),
)

private fun service(tracks: InMemoryTrackRepository = seedTracks()) = LibraryService(
    tracks = tracks,
    quotas = InMemoryQuotaRepository(),
    plans = InMemoryPlanRepository(),
)

class LibrarySearchTest {
    @Test
    fun matchesTitleArtistAndAlbumCaseInsensitively() = runBlocking<Unit> {
        val s = service()
        assertEquals(listOf("t1"), s.search("u1", "晴天", null).map { it.id })
        assertEquals(listOf("t1", "t2"), s.search("u1", "周杰伦", null).map { it.id })
        assertEquals(listOf("t1"), s.search("u1", "叶惠美", null).map { it.id })
        // 大小写不敏感
        assertEquals(listOf("t3"), s.search("u1", "song for you", null).map { it.id })
        assertEquals(listOf("t3"), s.search("u1", "ZARD", null).map { it.id })
    }

    @Test
    fun isScopedToTheCaller() = runBlocking<Unit> {
        val s = service()
        assertTrue(s.search("u2", "周杰伦", null).isEmpty())
        assertEquals(listOf("t9"), s.search("u2", "晴天", null).map { it.id })
    }

    @Test
    fun blankQueryReturnsNothing() = runBlocking<Unit> {
        val s = service()
        assertTrue(s.search("u1", "   ", null).isEmpty())
        assertTrue(s.search("u1", null, null).isEmpty())
    }
}

class LibraryLyricsTest {
    @Test
    fun writesReadsAndClearsLyrics() = runBlocking<Unit> {
        val s = service()
        assertNull(s.lyrics("u1", "t1"))
        s.setLyrics("u1", "t1", "[00:01.00]第一句\n[00:05.00]第二句")
        assertTrue(s.lyrics("u1", "t1")!!.contains("第一句"))
        s.setLyrics("u1", "t1", "   ")
        assertNull(s.lyrics("u1", "t1"), "空白应视为清除")
    }

    @Test
    fun rejectsUnknownTrackAndOversizedText() = runBlocking<Unit> {
        val s = service()
        assertFailsWith<LibraryError.TrackNotFound> { s.setLyrics("u1", "missing", "x") }
        assertFailsWith<LibraryError.TrackNotFound> { s.setLyrics("u2", "t1", "x") }
        assertFailsWith<LibraryError.InvalidArgument> {
            s.setLyrics("u1", "t1", "x".repeat(200_001))
        }
    }
}

class LibraryPlaylistTest {
    private var counter = 0
    private fun nextId(): String = "pl${counter++}"

    @Test
    fun createsWithTracksAndListsCounts() = runBlocking<Unit> {
        val s = service()
        val playlist = s.createPlaylist("u1", " 通勤 ", listOf("t1", "t2", "t2"), NOW) { nextId() }
        assertEquals("通勤", playlist.name)
        assertEquals(2, playlist.trackCount)
        assertEquals(listOf("t1", "t2"), playlist.entries.map { it.trackId })
        assertEquals(1, s.playlists("u1").size)
        assertEquals(2, s.playlists("u1").single().trackCount)
    }

    @Test
    fun addIgnoresForeignAndDuplicateTracks() = runBlocking<Unit> {
        val s = service()
        val playlist = s.createPlaylist("u1", "列表", emptyList(), NOW) { nextId() }
        val added = s.addPlaylistTracks("u1", playlist.id, listOf("t1", "t1", "t9", "t3"), NOW + 1)
        assertEquals(2, added, "只有 t1/t3 属于 u1，且 t1 去重")
        assertEquals(listOf("t1", "t3"), s.playlist("u1", playlist.id).entries.map { it.trackId })
    }

    @Test
    fun renameAndRemoveTrack() = runBlocking<Unit> {
        val s = service()
        val playlist = s.createPlaylist("u1", "旧名", listOf("t1"), NOW) { nextId() }
        s.renamePlaylist("u1", playlist.id, "新名", NOW + 2)
        assertEquals("新名", s.playlist("u1", playlist.id).name)
        s.removePlaylistTrack("u1", playlist.id, "t1", NOW + 3)
        assertTrue(s.playlist("u1", playlist.id).entries.isEmpty())
        assertFailsWith<LibraryError.TrackNotFound> { s.removePlaylistTrack("u1", playlist.id, "t1", NOW + 4) }
    }

    @Test
    fun playlistsArePrivate() = runBlocking<Unit> {
        val s = service()
        val playlist = s.createPlaylist("u1", "私密", emptyList(), NOW) { nextId() }
        assertFailsWith<LibraryError.PlaylistNotFound> { s.playlist("u2", playlist.id) }
        assertFailsWith<LibraryError.PlaylistNotFound> { s.renamePlaylist("u2", playlist.id, "抢", NOW) }
        assertFailsWith<LibraryError.PlaylistNotFound> { s.deletePlaylist("u2", playlist.id) }
        assertFailsWith<LibraryError.PlaylistNotFound> { s.addPlaylistTracks("u2", playlist.id, listOf("t9"), NOW) }
        assertEquals(1, s.playlists("u1").size)
    }

    @Test
    fun rejectsBadNames() = runBlocking<Unit> {
        val s = service()
        assertFailsWith<LibraryError.InvalidArgument> { s.createPlaylist("u1", "   ", emptyList(), NOW) { nextId() } }
        assertFailsWith<LibraryError.InvalidArgument> {
            s.createPlaylist("u1", "x".repeat(101), emptyList(), NOW) { nextId() }
        }
    }

    @Test
    fun deleteRemovesPlaylist() = runBlocking<Unit> {
        val s = service()
        val playlist = s.createPlaylist("u1", "删除我", listOf("t1"), NOW) { nextId() }
        s.deletePlaylist("u1", playlist.id)
        assertTrue(s.playlists("u1").isEmpty())
        assertFailsWith<LibraryError.PlaylistNotFound> { s.deletePlaylist("u1", playlist.id) }
    }
}

class LibraryPlayReportTest {
    @Test
    fun recordsAndListsRecentPlays() = runBlocking<Unit> {
        val s = service()
        var n = 0
        s.recordPlay("u1", "t1", 1_000, false, NOW) { "p${n++}" }
        s.recordPlay("u1", "t2", 210_000, true, NOW + 5_000) { "p${n++}" }
        val recent = s.recentPlays("u1", null)
        assertEquals(listOf("t2", "t1"), recent.map { it.trackId }, "最新的在前")
        assertTrue(recent.first().completed)
        assertTrue(s.recentPlays("u2", null).isEmpty())
    }

    @Test
    fun rejectsUnknownTrackAndClampsPosition() = runBlocking<Unit> {
        val s = service()
        assertFailsWith<LibraryError.TrackNotFound> { s.recordPlay("u1", "missing", 0, false, NOW) { "p" } }
        s.recordPlay("u1", "t1", -5, false, NOW) { "p1" }
        s.recordPlay("u1", "t1", Int.MAX_VALUE, false, NOW) { "p2" }
        val positions = s.recentPlays("u1", null).map { it.positionMs }
        assertTrue(positions.all { it in 0..(24 * 60 * 60 * 1000) }, positions.toString())
    }
}
