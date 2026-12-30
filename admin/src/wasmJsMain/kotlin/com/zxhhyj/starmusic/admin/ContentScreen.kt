package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminPlayEventDto
import com.zxhhyj.music.protocol.admin.AdminPlaylistDto
import com.zxhhyj.music.protocol.admin.AdminTrackDto
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_album
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.basic.item.ItemTint
import com.zxhhyj.ui.theme.StarTheme
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

private enum class ContentTab { Tracks, Playlists, Plays }

@Composable
fun ContentScreen(api: AdminApi, openPlays: Boolean = false) {
    val strings = LocalAdminStrings.current
    var tab by remember { mutableStateOf(if (openPlays) ContentTab.Plays else ContentTab.Tracks) }
    Column(Modifier.fillMaxSize()) {
        PageHeader(strings.navContent)
        AdminTabs(listOf(strings.tracksTitle, strings.playlistsTitle, strings.playsTitle), tab.ordinal,
            onSelect = { tab = ContentTab.entries[it] })
        if (!api.canWrite) MessageLine(strings.readOnlyHint)
        when (tab) {
            ContentTab.Tracks -> TracksTab(api)
            ContentTab.Playlists -> PlaylistsTab(api)
            ContentTab.Plays -> PlaysTab(api)
        }
    }
}

@Composable
private fun TracksTab(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var query by remember { mutableStateOf("") }
    var userId by remember { mutableStateOf("") }
    var includeDeleted by remember { mutableStateOf(false) }
    var tracks by remember { mutableStateOf<List<AdminTrackDto>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    var appliedDeleted by remember { mutableStateOf(false) }
    var applied by remember { mutableStateOf("" to "") }
    suspend fun load(reset: Boolean) {
        val deleted = if (reset) includeDeleted else appliedDeleted
        val request = if (reset) query to userId else applied
        busy = true
        error = null
        try {
            val page = api.tracks(
                query = request.first,
                userId = request.second,
                includeDeleted = deleted,
                limit = 50,
                offset = if (reset) 0 else tracks.size,
            )
            tracks = if (reset) page.tracks else tracks + page.tracks
            appliedDeleted = deleted
            applied = request
            total = page.total
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) { load(true) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AdminSection(null) {
            FilterRow(
                query = query,
                onQueryChange = { query = it },
                userId = userId,
                onUserIdChange = { userId = it },
                onSearch = { scope.launch { load(true) } },
                busy = busy,
                onReset = { includeDeleted = false },
                extra = {
                    ToggleRow(strings.includeDeletedLabel, includeDeleted, onChange = { includeDeleted = it })
                },
            )
            error?.let { Hint(it, isError = true) }
        }
        AdminRowsSection(if (loaded) strings.totalItems(total) else null) {
            if (!loaded && error == null) {
                ItemTint { Text(strings.loading) }
            } else if (tracks.isEmpty()) {
                ItemTint { Text(strings.noTracks) }
            }
            val table = hasTableSpace
            if (table && tracks.isNotEmpty()) {
                TrackRow(null, true, api.canWrite)
                DividerLine()
            }
            tracks.forEachIndexed { index, track ->
                TrackRow(track, table, api.canWrite, busy) {
                    busy = true
                    error = null
                    scope.launch {
                        runSuspendCatching {
                            if (track.deletedAt == null) api.deleteTrack(track.id) else api.restoreTrack(track.id)
                        }.onSuccess { load(true) }.onFailure { error = it.message }
                        busy = false
                    }
                }
                if (index != tracks.lastIndex) DividerLine()
            }
        }
        if (tracks.isNotEmpty() && tracks.size < total) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                TextButton(enabled = !busy, onClick = { scope.launch { load(false) } }) {
                    Text(strings.loadMore, style = StarTheme.typography.caption)
                }
            }
        }
        Spacer(Modifier.height(StarTheme.spacing.xl))
    }
}

@Composable
private fun TrackRow(
    track: AdminTrackDto?, table: Boolean, editable: Boolean,
    busy: Boolean = false, onToggle: () -> Unit = {},
) {
    val s = LocalAdminStrings.current
    val title = track?.title?.takeIf { it.isNotBlank() } ?: track?.id
    val artist = track?.let { "${it.artist ?: "-"} · ${it.album ?: "-"}" }
    val deleted = if (track?.deletedAt != null) s.deletedLabel else null
    val action: @Composable () -> Unit = {
        if (editable) {
            Box(Modifier.width(if (table) 96.dp else 76.dp), contentAlignment = Alignment.CenterEnd) {
                if (track != null) {
                    if (track.deletedAt != null) {
                        TextButton(enabled = !busy, onClick = onToggle) { Text(s.restoreAction, style = StarTheme.typography.caption) }
                    } else {
                        DestructiveAction(s.takedownAction, title ?: track.id, !busy, onToggle)
                    }
                }
            }
        }
    }
    if (table) {
        TableRow {
            val header = track == null
            if (track == null) Spacer(Modifier.width(30.dp))
            else AdminIcon(Res.drawable.ic_material_album, tint = secondaryText, size = 30.dp)
            TableCell(title ?: s.tracksTitle, 1.6f, header, artist)
            TableCell(track?.userEmail ?: s.fieldEmail, 1.55f, header, track?.userId)
            TableCell(track?.let { formatBytes(it.sizeBytes) } ?: s.fileSize, .65f, header, deleted)
            TableCell(track?.let { formatMillis(it.createdAt) } ?: s.fieldCreatedAt, 1.1f, header)
            action()
        }
    } else if (track != null) {
        ListRow(
            title = title ?: track.id,
            subtitle = "$artist · ${track.userEmail}",
            detail = s.trackDetail(track.userId, formatBytes(track.sizeBytes), formatMillis(track.createdAt)) +
                if (deleted != null) " · $deleted" else "",
        ) { action() }
    }
}

@Composable
private fun PlaylistsTab(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var query by remember { mutableStateOf("") }
    var userId by remember { mutableStateOf("") }
    var playlists by remember { mutableStateOf<List<AdminPlaylistDto>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    var applied by remember { mutableStateOf("" to "") }
    suspend fun load(reset: Boolean) {
        val request = if (reset) query to userId else applied
        busy = true
        error = null
        try {
            val page = api.playlists(query = request.first, userId = request.second, limit = 50, offset = if (reset) 0 else playlists.size)
            playlists = if (reset) page.playlists else playlists + page.playlists
            applied = request
            total = page.total
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) { load(true) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AdminSection(null) {
            FilterRow(query, { query = it }, userId, { userId = it }, { scope.launch { load(true) } }, busy)
            error?.let { Hint(it, isError = true) }
        }
        AdminRowsSection(if (loaded) strings.totalItems(total) else null) {
            if (!loaded && error == null) {
                ItemTint { Text(strings.loading) }
            } else if (playlists.isEmpty()) {
                ItemTint { Text(strings.noPlaylists) }
            }
            playlists.forEachIndexed { index, playlist ->
                ListRow(
                    title = playlist.name,
                    subtitle = playlist.userEmail,
                    detail = strings.playlistDetail(playlist.userEmail, playlist.userId, playlist.trackCount, formatMillis(playlist.updatedAt)),
                )
                if (index != playlists.lastIndex) ItemDivider()
            }
        }
        if (playlists.isNotEmpty() && playlists.size < total) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                TextButton(enabled = !busy, onClick = { scope.launch { load(false) } }) {
                    Text(strings.loadMore, style = StarTheme.typography.caption)
                }
            }
        }
        Spacer(Modifier.height(StarTheme.spacing.xl))
    }
}

@Composable
private fun PlaysTab(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var query by remember { mutableStateOf("") }
    var userId by remember { mutableStateOf("") }
    var plays by remember { mutableStateOf<List<AdminPlayEventDto>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var loaded by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    var applied by remember { mutableStateOf("" to "") }
    suspend fun load(reset: Boolean) {
        val request = if (reset) query to userId else applied
        busy = true
        error = null
        try {
            val page = api.plays(query = request.first, userId = request.second, limit = 50, offset = if (reset) 0 else plays.size)
            plays = if (reset) page.events else plays + page.events
            applied = request
            total = page.total
            loaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) { load(true) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        AdminSection(null) {
            FilterRow(query, { query = it }, userId, { userId = it }, { scope.launch { load(true) } }, busy)
            error?.let { Hint(it, isError = true) }
        }
        AdminRowsSection(if (loaded) strings.totalItems(total) else null) {
            if (!loaded && error == null) {
                ItemTint { Text(strings.loading) }
            } else if (plays.isEmpty()) {
                ItemTint { Text(strings.noPlays) }
            }
            plays.forEachIndexed { index, play ->
                ListRow(
                    title = play.trackTitle?.takeIf { it.isNotBlank() } ?: play.trackId,
                    subtitle = play.userEmail,
                    detail = strings.playDetail(play.userEmail, formatMillis(play.playedAt), play.positionMs) +
                        " · " + strings.playCompleted(play.completed),
                )
                if (index != plays.lastIndex) ItemDivider()
            }
        }
        if (plays.isNotEmpty() && plays.size < total) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                TextButton(enabled = !busy, onClick = { scope.launch { load(false) } }) {
                    Text(strings.loadMore, style = StarTheme.typography.caption)
                }
            }
        }
        Spacer(Modifier.height(StarTheme.spacing.xl))
    }
}

@Composable
private fun FilterRow(
    query: String,
    onQueryChange: (String) -> Unit,
    userId: String,
    onUserIdChange: (String) -> Unit,
    onSearch: () -> Unit,
    busy: Boolean,
    extra: (@Composable () -> Unit)? = null,
    onReset: () -> Unit = {},
) {
    val strings = LocalAdminStrings.current
    val submit = { if (!busy) onSearch() }
    FormGrid(2, minWidth = 150.dp) { width ->
        LabeledField(strings.keywordLabel, query, onQueryChange, Modifier.width(width), onSubmit = submit)
        LabeledField(strings.userIdLabel, userId, onUserIdChange, Modifier.width(width), onSubmit = submit)
    }
    ActionRow {
        Button(enabled = !busy, onClick = onSearch) {
            Text(strings.searchAction, style = StarTheme.typography.label)
        }
        TextButton(enabled = !busy, onClick = {
            onQueryChange("")
            onUserIdChange("")
            onReset()
            onSearch()
        }) { Text(strings.resetAction, style = StarTheme.typography.label) }
        extra?.invoke()
    }
}
