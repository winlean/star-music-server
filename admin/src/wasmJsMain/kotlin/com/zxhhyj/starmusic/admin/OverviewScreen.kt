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
import com.zxhhyj.ui.basic.LinearProgressIndicator
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.basic.item.ItemTint
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource
import kotlin.coroutines.cancellation.CancellationException

private enum class OverviewTab { Ops, Nodes, Queues }

/**
 * 总览：上方展示全站核心指标与存储进度条，下方按「运维任务 / 媒体节点 / 待清理队列」分 Tab 切换，
 * 避免一次把 6 个长列表堆在同一页。
 */
@Composable
fun OverviewScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var activeTab by remember { mutableStateOf(OverviewTab.Ops) }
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
            when (activeTab) {
                OverviewTab.Ops -> runs = api.opsRuns().runs
                OverviewTab.Nodes -> nodes = api.nodes().nodes
                OverviewTab.Queues -> {
                    orphans = api.orphans().objects
                    uploads = api.pendingUploads().uploads
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(activeTab) { reload() }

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
                    if (data.storageCapacityBytes > 0) {
                        val ratio = (data.storageUsedBytes.toDouble() / data.storageCapacityBytes).coerceIn(0.0, 1.0)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
                        ) {
                            Text(
                                text = strings.bucketLabel,
                                style = StarTheme.typography.caption,
                                color = StarTheme.colors.onSurfaceVariant,
                            )
                            LinearProgressIndicator(
                                progress = ratio.toFloat(),
                                modifier = Modifier.weight(1f),
                                color = if (ratio > 0.9) StarTheme.colors.error else StarTheme.colors.primary,
                                strokeWidth = 8.dp,
                            )
                            Text(
                                text = strings.bucketSummary(
                                    formatBytes(data.storageUsedBytes),
                                    formatBytes(data.storageCapacityBytes),
                                    formatBytes((data.storageCapacityBytes - data.storageUsedBytes).coerceAtLeast(0)),
                                ),
                                style = StarTheme.typography.micro,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        ItemDivider()
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xl),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xxs)) {
                            OverviewLine(strings.overviewUsers(data.usersTotal, data.usersActive, data.usersDisabled))
                            OverviewLine(strings.overviewSubscriptions(data.subscriptionsActive, data.subscriptionsExpiringSoon))
                            OverviewLine(strings.overviewOrders(data.ordersTotal, data.paidOrdersTotal))
                            OverviewLine(strings.overviewTracks(data.tracksTotal, data.tracksDeleted))
                            OverviewLine(strings.overviewPlaysPlaylists(data.playsToday, data.playlistsTotal))
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xxs)) {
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
                            OverviewLine(strings.overviewNodes(data.nodesOnline, data.nodesTotal))
                            OverviewLine(strings.overviewUploadsGc(data.uploadsPending, data.gcPending))
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = adaptiveContentHorizontalPadding)
                    .padding(top = StarTheme.spacing.lg),
            ) {
                ChoiceChips(
                    options = listOf(
                        OverviewTab.Ops.name to strings.tabOps,
                        OverviewTab.Nodes.name to strings.tabNodes,
                        OverviewTab.Queues.name to strings.tabQueues,
                    ),
                    selected = activeTab.name,
                    onSelect = { name -> activeTab = OverviewTab.valueOf(name) },
                )
            }

            when (activeTab) {
                OverviewTab.Ops -> {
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
                            Button(
                                enabled = enabled,
                                onClick = { launchOps("free-inactive-cleanup") },
                            ) { Text(strings.opsFreeInactiveCleanup, style = StarTheme.typography.caption) }
                        }
                        Hint(strings.opsHint)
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
                }

                OverviewTab.Nodes -> {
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
                }

                OverviewTab.Queues -> {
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
