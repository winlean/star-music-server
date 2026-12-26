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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.AdminOpsKinds
import com.zxhhyj.music.protocol.admin.AdminMediaNodeDto
import com.zxhhyj.music.protocol.admin.AdminOpsRunDto
import com.zxhhyj.music.protocol.admin.AdminOrphanObjectDto
import com.zxhhyj.music.protocol.admin.AdminOverviewDto
import com.zxhhyj.music.protocol.admin.AdminPendingUploadDto
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_refresh
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.basic.item.ItemTint
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource

/** 总览：全站指标 + 媒体节点 + 运维任务 + 待回收/待清理列表。 */
@Composable
fun OverviewScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var overview by remember { mutableStateOf<AdminOverviewDto?>(null) }
    var nodes by remember { mutableStateOf<List<AdminMediaNodeDto>>(emptyList()) }
    var runs by remember { mutableStateOf<List<AdminOpsRunDto>>(emptyList()) }
    var orphans by remember { mutableStateOf<List<AdminOrphanObjectDto>>(emptyList()) }
    var uploads by remember { mutableStateOf<List<AdminPendingUploadDto>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        busy = true
        error = null
        try {
            overview = api.overview()
            nodes = api.nodes().nodes
            runs = api.opsRuns().runs
            orphans = api.orphans().objects
            uploads = api.pendingUploads().uploads
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) { reload() }

    fun launchOps(kind: String) {
        scope.launch {
            busy = true
            error = null
            val failure = runOps(api, kind, strings)
            if (failure == null) {
                reload()
            } else {
                error = failure
                busy = false
            }
        }
    }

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
            TextButton(enabled = !busy, onClick = { scope.launch { reload() } }) {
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
            val data = overview
            if (data == null) {
                Text(
                    text = strings.loading,
                    modifier = Modifier.padding(
                        horizontal = adaptiveContentHorizontalPadding,
                        vertical = StarTheme.spacing.lg,
                    ),
                    style = StarTheme.typography.caption,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            } else {
                AdminSection(strings.navOverview) {
                    OverviewLine(strings.overviewUsers(data.usersTotal, data.usersActive, data.usersDisabled))
                    OverviewLine(strings.overviewTracks(data.tracksTotal, data.tracksDeleted))
                    OverviewLine(
                        strings.overviewStorage(
                            formatBytes(data.storageUsedBytes),
                            if (data.storageCapacityBytes > 0) formatBytes(data.storageCapacityBytes) else "-",
                        ),
                    )
                    OverviewLine(
                        strings.overviewTrafficToday(
                            formatBytes(data.trafficTodayBytesOut),
                            formatBytes(data.trafficTodayBytesIn),
                        ),
                    )
                    OverviewLine(
                        strings.overviewTraffic30d(
                            formatBytes(data.traffic30dBytesOut),
                            formatBytes(data.traffic30dBytesIn),
                        ),
                    )
                    OverviewLine(strings.overviewUploadsGc(data.uploadsPending, data.gcPending))
                    OverviewLine(strings.overviewNodes(data.nodesOnline, data.nodesTotal))
                    OverviewLine(
                        strings.overviewSubscriptions(data.subscriptionsActive, data.subscriptionsExpiringSoon),
                    )
                    OverviewLine(strings.overviewPlaysPlaylists(data.playsToday, data.playlistsTotal))
                    OverviewLine(strings.overviewOrders(data.ordersTotal, data.paidOrdersTotal))
                }
            }

            AdminSection(strings.opsTitle) {
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                ) {
                    val enabled = api.canWrite && !busy
                    Button(
                        enabled = enabled,
                        onClick = { launchOps(AdminOpsKinds.PURGE_UPLOADS) },
                    ) { Text(strings.opsPurgeUploads, style = StarTheme.typography.caption) }
                    Button(
                        enabled = enabled,
                        onClick = { launchOps(AdminOpsKinds.PURGE_TRACKS) },
                    ) { Text(strings.opsPurgeTracks, style = StarTheme.typography.caption) }
                    Button(
                        enabled = enabled,
                        onClick = { launchOps(AdminOpsKinds.PURGE_GC) },
                    ) { Text(strings.opsPurgeGc, style = StarTheme.typography.caption) }
                    Button(
                        enabled = enabled,
                        onClick = { launchOps(AdminOpsKinds.RECONCILE) },
                    ) { Text(strings.opsReconcile, style = StarTheme.typography.caption) }
                }
                Hint(strings.opsHint)
                if (!api.canWrite) Hint(strings.readOnlyHint)
            }

            AdminRowsSection(strings.opsRunsTitle) {
                if (runs.isEmpty()) {
                    ItemTint { Text(strings.opsNoRuns) }
                }
                runs.forEachIndexed { index, run ->
                    ListRow(
                        title = "${run.kind} · ${run.status}",
                        subtitle = run.triggeredBy,
                        detail = buildString {
                            append(formatMillis(run.startedAt))
                            run.finishedAt?.let { append(" → ").append(formatMillis(it)) }
                            run.summary?.let { append(" · ").append(it) }
                        },
                    )
                    if (index != runs.lastIndex) ItemDivider()
                }
            }

            AdminRowsSection(strings.nodesTitle) {
                if (nodes.isEmpty()) {
                    ItemTint { Text(strings.nodesEmpty) }
                }
                nodes.forEachIndexed { index, node ->
                    ListRow(
                        title = node.origin,
                        subtitle = node.id,
                        detail = strings.nodeDetail(
                            formatBytes(node.capacityBytesPerSecond),
                            formatMillis(node.leaseUntil),
                            node.activeUploads,
                            node.activeStreams,
                        ) + " · " + strings.nodeRates(
                            formatBytes(node.uploadBytesPerSecond),
                            formatBytes(node.downloadBytesPerSecond),
                        ),
                        actions = {
                            Text(
                                text = if (node.online) strings.nodeOnlineLabel else strings.nodeOfflineLabel,
                                style = StarTheme.typography.caption,
                                color = if (node.online) StarTheme.colors.primary else StarTheme.colors.onSurfaceVariant,
                            )
                        },
                    )
                    if (index != nodes.lastIndex) ItemDivider()
                }
            }

            AdminRowsSection(strings.orphansTitle) {
                if (orphans.isEmpty()) {
                    ItemTint { Text(strings.orphansEmpty) }
                }
                orphans.forEachIndexed { index, orphan ->
                    ListRow(
                        title = orphan.objectKey,
                        detail = strings.orphanDetail(
                            orphan.userId,
                            orphan.reason,
                            orphan.attempts,
                            formatMillis(orphan.createdAt),
                        ),
                    )
                    if (index != orphans.lastIndex) ItemDivider()
                }
            }

            AdminRowsSection(strings.uploadsTitle) {
                if (uploads.isEmpty()) {
                    ItemTint { Text(strings.uploadsEmpty) }
                }
                uploads.forEachIndexed { index, upload ->
                    ListRow(
                        title = upload.id,
                        subtitle = upload.objectKey,
                        detail = strings.uploadDetail(
                            upload.userId,
                            formatBytes(upload.sizeBytes),
                            upload.status,
                            formatMillis(upload.expiresAt),
                        ),
                    )
                    if (index != uploads.lastIndex) ItemDivider()
                }
            }

            Spacer(Modifier.height(StarTheme.spacing.xl))
        }
    }
}

@Composable
private fun OverviewLine(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(vertical = StarTheme.spacing.xxs),
        style = StarTheme.typography.caption,
        fontFamily = FontFamily.Monospace,
    )
}

/** 返回 null 表示成功，否则返回要展示的错误文案。 */
private suspend fun runOps(api: AdminApi, kind: String, strings: AdminStrings): String? =
    runSuspendCatching { api.runOps(kind) }.fold(
        onSuccess = { null },
        onFailure = { error ->
            if (error is AdminApiException && error.status == 503) {
                strings.opsStorageUnavailable
            } else {
                error.message ?: strings.loadFailed
            }
        },
    )
