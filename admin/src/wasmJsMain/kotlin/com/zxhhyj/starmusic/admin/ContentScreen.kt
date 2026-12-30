package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import com.zxhhyj.starmusic.admin.resources.ic_material_refresh
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.basic.item.ItemTint
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource
import kotlin.coroutines.cancellation.CancellationException

private enum class ContentTab { Tracks, Playlists, Plays, Announcements, Templates }

/**
 * 内容与运营页（精简版）：
 * 将原本纵向堆叠的曲目、歌单、播放记录以及公告、邮件模板收口为 5 个按需加载的子标签，
 * 每次只请求当前选中的标签数据，彻底消除超长滚动页面与重复提示。
 */
@Composable
fun ContentScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var activeTab by remember { mutableStateOf(ContentTab.Tracks) }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = adaptiveContentHorizontalPadding, vertical = StarTheme.spacing.md),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ChoiceChips(
                options = listOf(
                    ContentTab.Tracks.name to strings.tracksTitle,
                    ContentTab.Playlists.name to strings.playlistsTitle,
                    ContentTab.Plays.name to strings.playsTitle,
                    ContentTab.Announcements.name to strings.announcementsTitle,
                    ContentTab.Templates.name to strings.emailTemplatesTitle,
                ),
                selected = activeTab.name,
                onSelect = { name -> activeTab = ContentTab.valueOf(name) },
            )
        }

        when (activeTab) {
            ContentTab.Tracks -> TracksTab(api)
            ContentTab.Playlists -> PlaylistsTab(api)
            ContentTab.Plays -> PlaysTab(api)
            ContentTab.Announcements -> AnnouncementsTabContent(api)
            ContentTab.Templates -> EmailTemplatesTabContent(api)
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

    suspend fun load(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.tracks(
                query = query,
                userId = userId,
                includeDeleted = includeDeleted,
                limit = 50,
                offset = if (reset) 0 else tracks.size,
            )
            tracks = if (reset) page.tracks else tracks + page.tracks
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
        AdminSection(strings.tracksTitle) {
            FilterRow(
                query = query,
                onQueryChange = { query = it },
                userId = userId,
                onUserIdChange = { userId = it },
                onSearch = { scope.launch { load(true) } },
                busy = busy,
                extra = {
                    ToggleRow(strings.includeDeletedLabel, includeDeleted, onChange = { includeDeleted = it })
                },
            )
            Text(
                text = strings.totalItems(total),
                style = StarTheme.typography.micro,
                color = StarTheme.colors.onSurfaceVariant,
            )
            error?.let { Hint(it, isError = true) }
        }
        AdminRowsSection(null) {
            if (!loaded && error == null) {
                ItemTint { Text(strings.loading) }
            } else if (tracks.isEmpty()) {
                ItemTint { Text(strings.noTracks) }
            }
            tracks.forEachIndexed { index, track ->
                ListRow(
                    title = track.title?.takeIf { it.isNotBlank() } ?: track.id,
                    subtitle = "${track.artist ?: "-"} · ${track.album ?: "-"} · ${track.userEmail}",
                    detail = strings.trackDetail(
                        track.userId,
                        formatBytes(track.sizeBytes),
                        formatMillis(track.createdAt),
                    ) + if (track.deletedAt != null) " · ${strings.deletedLabel}" else "",
                    actions = {
                        if (track.deletedAt != null) {
                            TextButton(
                                enabled = !busy && api.canWrite,
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        runSuspendCatching { api.restoreTrack(track.id) }
                                            .onSuccess { load(true) }
                                            .onFailure { error = it.message }
                                        busy = false
                                    }
                                },
                            ) { Text(strings.restoreAction, style = StarTheme.typography.caption) }
                        } else {
                            TextButton(
                                enabled = !busy && api.canWrite,
                                colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        runSuspendCatching { api.deleteTrack(track.id) }
                                            .onSuccess { load(true) }
                                            .onFailure { error = it.message }
                                        busy = false
                                    }
                                },
                            ) { Text(strings.takedownAction, style = StarTheme.typography.caption) }
                        }
                    },
                )
                if (index != tracks.lastIndex) ItemDivider()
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

    suspend fun load(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.playlists(query = query, userId = userId, limit = 50, offset = if (reset) 0 else playlists.size)
            playlists = if (reset) page.playlists else playlists + page.playlists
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
        AdminSection(strings.playlistsTitle) {
            FilterRow(query, { query = it }, userId, { userId = it }, { scope.launch { load(true) } }, busy)
            Text(strings.totalItems(total), style = StarTheme.typography.micro, color = StarTheme.colors.onSurfaceVariant)
            error?.let { Hint(it, isError = true) }
        }
        AdminRowsSection(null) {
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

    suspend fun load(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.plays(query = query, userId = userId, limit = 50, offset = if (reset) 0 else plays.size)
            plays = if (reset) page.events else plays + page.events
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
        AdminSection(strings.playsTitle) {
            FilterRow(query, { query = it }, userId, { userId = it }, { scope.launch { load(true) } }, busy)
            Text(strings.totalItems(total), style = StarTheme.typography.micro, color = StarTheme.colors.onSurfaceVariant)
            error?.let { Hint(it, isError = true) }
        }
        AdminRowsSection(null) {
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
) {
    val strings = LocalAdminStrings.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
        verticalAlignment = Alignment.Bottom,
    ) {
        LabeledField(strings.keywordLabel, query, onQueryChange, Modifier.width(200.dp))
        LabeledField(strings.userIdLabel, userId, onUserIdChange, Modifier.width(240.dp))
        extra?.invoke()
        Button(enabled = !busy, onClick = onSearch) {
            Text(strings.searchAction, style = StarTheme.typography.caption)
        }
        TextButton(enabled = !busy, onClick = onSearch) {
            Icon(
                imageVector = vectorResource(Res.drawable.ic_material_refresh),
                contentDescription = null,
                tint = StarTheme.colors.primary,
                modifier = Modifier.size(StarTheme.sizes.icon),
            )
            Spacer(Modifier.width(StarTheme.spacing.xs))
            Text(strings.refreshAction, style = StarTheme.typography.caption)
        }
    }
}
