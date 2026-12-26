package com.zxhhyj.starmusic.admin

import kotlin.coroutines.cancellation.CancellationException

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

/** 内容：曲目（含下架/恢复）、歌单、播放记录，均支持关键词/用户 ID 过滤与分页。 */
@Composable
fun ContentScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 曲目
    var trackQuery by remember { mutableStateOf("") }
    var trackUserId by remember { mutableStateOf("") }
    var includeDeleted by remember { mutableStateOf(false) }
    var tracks by remember { mutableStateOf<List<AdminTrackDto>>(emptyList()) }
    var trackTotal by remember { mutableStateOf(0) }
    var tracksLoaded by remember { mutableStateOf(false) }
    suspend fun loadTracks(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.tracks(
                query = trackQuery,
                userId = trackUserId,
                includeDeleted = includeDeleted,
                limit = 50,
                offset = if (reset) 0 else tracks.size,
            )
            tracks = if (reset) page.tracks else tracks + page.tracks
            trackTotal = page.total
            tracksLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    // 歌单
    var playlistQuery by remember { mutableStateOf("") }
    var playlistUserId by remember { mutableStateOf("") }
    var playlists by remember { mutableStateOf<List<AdminPlaylistDto>>(emptyList()) }
    var playlistTotal by remember { mutableStateOf(0) }
    var playlistsLoaded by remember { mutableStateOf(false) }
    suspend fun loadPlaylists(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.playlists(
                query = playlistQuery,
                userId = playlistUserId,
                limit = 50,
                offset = if (reset) 0 else playlists.size,
            )
            playlists = if (reset) page.playlists else playlists + page.playlists
            playlistTotal = page.total
            playlistsLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    // 播放记录
    var playQuery by remember { mutableStateOf("") }
    var playUserId by remember { mutableStateOf("") }
    var plays by remember { mutableStateOf<List<AdminPlayEventDto>>(emptyList()) }
    var playTotal by remember { mutableStateOf(0) }
    var playsLoaded by remember { mutableStateOf(false) }
    suspend fun loadPlays(reset: Boolean) {
        busy = true
        error = null
        try {
            val page = api.plays(
                query = playQuery,
                userId = playUserId,
                limit = 50,
                offset = if (reset) 0 else plays.size,
            )
            plays = if (reset) page.events else plays + page.events
            playTotal = page.total
            playsLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    suspend fun reloadAll() {
        loadTracks(true)
        loadPlaylists(true)
        loadPlays(true)
    }

    LaunchedEffect(Unit) { reloadAll() }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = adaptiveContentHorizontalPadding,
                    vertical = StarTheme.spacing.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!api.canWrite) {
                Text(
                    text = strings.readOnlyHint,
                    style = StarTheme.typography.caption,
                    color = StarTheme.colors.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Spacer(Modifier.weight(1f))
            }
            TextButton(enabled = !busy, onClick = { scope.launch { reloadAll() } }) {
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

        error?.let {
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) {
                Hint(it, isError = true)
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            // ---- 曲目 ----
            AdminSection(strings.tracksTitle) {
                FilterRow(
                    query = trackQuery,
                    onQueryChange = { trackQuery = it },
                    userId = trackUserId,
                    onUserIdChange = { trackUserId = it },
                    onSearch = { scope.launch { loadTracks(true) } },
                    busy = busy,
                    extra = {
                        ToggleRow(strings.includeDeletedLabel, includeDeleted, onChange = { includeDeleted = it })
                    },
                )
                Text(
                    text = strings.totalItems(trackTotal),
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            }
            AdminRowsSection(null) {
                if (!tracksLoaded && error == null) {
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
                                                .onSuccess { loadTracks(true) }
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
                                                .onSuccess { loadTracks(true) }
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
            if (tracks.isNotEmpty() && tracks.size < trackTotal) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(enabled = !busy, onClick = { scope.launch { loadTracks(false) } }) {
                        Text(strings.loadMore, style = StarTheme.typography.caption)
                    }
                }
            }

            // ---- 歌单 ----
            AdminSection(strings.playlistsTitle) {
                FilterRow(
                    query = playlistQuery,
                    onQueryChange = { playlistQuery = it },
                    userId = playlistUserId,
                    onUserIdChange = { playlistUserId = it },
                    onSearch = { scope.launch { loadPlaylists(true) } },
                    busy = busy,
                )
                Text(
                    text = strings.totalItems(playlistTotal),
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            }
            AdminRowsSection(null) {
                if (!playlistsLoaded && error == null) {
                    ItemTint { Text(strings.loading) }
                } else if (playlists.isEmpty()) {
                    ItemTint { Text(strings.noPlaylists) }
                }
                playlists.forEachIndexed { index, playlist ->
                    ListRow(
                        title = playlist.name,
                        subtitle = playlist.userEmail,
                        detail = strings.playlistDetail(
                            playlist.userEmail,
                            playlist.userId,
                            playlist.trackCount,
                            formatMillis(playlist.updatedAt),
                        ),
                    )
                    if (index != playlists.lastIndex) ItemDivider()
                }
            }
            if (playlists.isNotEmpty() && playlists.size < playlistTotal) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(enabled = !busy, onClick = { scope.launch { loadPlaylists(false) } }) {
                        Text(strings.loadMore, style = StarTheme.typography.caption)
                    }
                }
            }

            // ---- 播放记录 ----
            AdminSection(strings.playsTitle) {
                FilterRow(
                    query = playQuery,
                    onQueryChange = { playQuery = it },
                    userId = playUserId,
                    onUserIdChange = { playUserId = it },
                    onSearch = { scope.launch { loadPlays(true) } },
                    busy = busy,
                )
                Text(
                    text = strings.totalItems(playTotal),
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            }
            AdminRowsSection(null) {
                if (!playsLoaded && error == null) {
                    ItemTint { Text(strings.loading) }
                } else if (plays.isEmpty()) {
                    ItemTint { Text(strings.noPlays) }
                }
                plays.forEachIndexed { index, play ->
                    ListRow(
                        title = play.trackTitle?.takeIf { it.isNotBlank() } ?: play.trackId,
                        subtitle = play.userEmail,
                        detail = strings.playDetail(
                            play.userEmail,
                            formatMillis(play.playedAt),
                            play.positionMs,
                        ) + " · " + strings.playCompleted(play.completed),
                    )
                    if (index != plays.lastIndex) ItemDivider()
                }
            }
            if (plays.isNotEmpty() && plays.size < playTotal) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(enabled = !busy, onClick = { scope.launch { loadPlays(false) } }) {
                        Text(strings.loadMore, style = StarTheme.typography.caption)
                    }
                }
            }

            Spacer(Modifier.height(StarTheme.spacing.xl))
        }
    }
}

/** 关键词 + 用户 ID + 搜索；[extra] 给曲目区的"包含已删除"开关留位。 */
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
        LabeledField(strings.userIdLabel, userId, onUserIdChange, Modifier.width(260.dp))
        extra?.invoke()
        Button(enabled = !busy, onClick = onSearch) {
            Text(strings.searchAction, style = StarTheme.typography.caption)
        }
    }
}
