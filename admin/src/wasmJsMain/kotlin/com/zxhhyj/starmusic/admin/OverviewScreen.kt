package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminMediaNodeDto
import com.zxhhyj.music.protocol.admin.AdminOverviewDto
import com.zxhhyj.starmusic.admin.resources.*
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.DrawableResource

internal enum class OverviewLink(val screen: AdminScreen) {
    Users(AdminScreen.Users), Tracks(AdminScreen.Content), Plays(AdminScreen.Content),
    Expiring(AdminScreen.Users), Uploads(AdminScreen.Maintenance), Orphans(AdminScreen.Maintenance),
}

@Composable
internal fun OverviewScreen(api: AdminApi, open: (OverviewLink) -> Unit) {
    val strings = LocalAdminStrings.current
    var overview by remember { mutableStateOf<AdminOverviewDto?>(null) }
    var nodes by remember { mutableStateOf<List<AdminMediaNodeDto>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        busy = true
        error = null
        try {
            overview = api.overview()
            nodes = api.nodes().nodes
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: strings.loadFailed
        } finally {
            busy = false
        }
    }

    LaunchedEffect(Unit) { reload() }
    Column(Modifier.fillMaxSize()) {
        PageHeader(strings.navOverview, busy, onRefresh = { scope.launch { reload() } })
        MessageLine(error, error = true)
        if (!api.canWrite) MessageLine(strings.readOnlyHint)
        val data = overview
        if (data == null) {
            if (busy) ListMessage(strings.loading)
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = adaptiveContentHorizontalPadding)) {
            val split = maxWidth >= 730.dp
            val metricColumns = if (maxWidth >= 700.dp) 4 else 2
            val gap = if (split) 16.dp else 12.dp
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                val metrics = listOf(
                    Metric(Res.drawable.ic_material_person, strings.userCount, data.usersTotal,
                        "${strings.statusActive} ${formatCount(data.usersActive)} · ${strings.statusDisabled} ${data.usersDisabled}", OverviewLink.Users),
                    Metric(Res.drawable.ic_material_library_music, strings.trackCount, data.tracksTotal,
                        "${strings.deletedLabel} ${data.tracksDeleted}", OverviewLink.Tracks),
                    Metric(Res.drawable.ic_material_play_arrow, strings.playCount, data.playsToday,
                        "${strings.playlistsTitle} ${data.playlistsTotal}", OverviewLink.Plays),
                    Metric(Res.drawable.ic_material_label, strings.subscriptions, data.subscriptionsActive,
                        "${strings.paidLabel} ${data.paidOrdersTotal} / ${data.ordersTotal} ${strings.ordersLabel}", null),
                )
                metrics.chunked(metricColumns).forEach { group ->
                    Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                        group.forEach { metric ->
                            MetricTile(metric, Modifier.weight(1f).fillMaxHeight(), open)
                        }
                    }
                }
                DashboardPair(split, first = { StoragePanel(data) }, second = { TrafficPanel(data) })
                DashboardPair(split, first = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PanelTitle(strings.queueTitle)
                        QueueRow(strings.filterExpiring, data.subscriptionsExpiringSoon) { open(OverviewLink.Expiring) }
                        DividerLine()
                        QueueRow(strings.uploadsTitle, data.uploadsPending) { open(OverviewLink.Uploads) }
                        DividerLine()
                        QueueRow(strings.orphansTitle, data.gcPending) { open(OverviewLink.Orphans) }
                    }
                }, second = { NodesPanel(data, nodes, busy) })
            }
        }
    }
}

private data class Metric(
    val icon: DrawableResource,
    val label: String,
    val count: Int,
    val detail: String,
    val link: OverviewLink?,
)

@Composable
private fun MetricTile(metric: Metric, modifier: Modifier, open: (OverviewLink) -> Unit) {
    val link = metric.link
    Column(
        modifier.clip(StarTheme.shapes.navigationItem).background(StarTheme.colors.surface)
            .then(if (link == null) Modifier else Modifier.clickable(role = Role.Button) { open(link) })
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AdminIcon(metric.icon, tint = accentText)
            Text(metric.label, Modifier.weight(1f), style = StarTheme.typography.labelStrong)
            if (link != null) AdminIcon(Res.drawable.ic_material_keyboard_arrow_right, tint = secondaryText, size = 16.dp)
        }
        Text(formatCount(metric.count), style = if (metric.count >= 1_000_000 || LocalAppWindowSize.current.width < 1120.dp) StarTheme.typography.pageTitleCompact.copy(fontWeight = FontWeight.Bold) else StarTheme.typography.pageTitle)
        Hint(metric.detail)
    }
}

@Composable
private fun DashboardPair(split: Boolean, first: @Composable () -> Unit, second: @Composable () -> Unit) {
    val panel = Modifier.clip(StarTheme.shapes.navigationItem).background(StarTheme.colors.surface).padding(20.dp)
    if (split) {
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.weight(.43f).fillMaxHeight().then(panel)) { first() }
            Box(Modifier.weight(.57f).fillMaxHeight().then(panel)) { second() }
        }
    } else {
        Box(Modifier.fillMaxWidth().then(panel)) { first() }
        Box(Modifier.fillMaxWidth().then(panel)) { second() }
    }
}

@Composable
private fun PanelTitle(title: String) {
    Text(title, style = StarTheme.typography.emptyTitleStrong)
}

@Composable
private fun QueueRow(label: String, count: Int, onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 40.dp).clip(StarTheme.shapes.card)
            .clickable(role = Role.Button, onClick = onOpen),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, Modifier.weight(1f), style = StarTheme.typography.bodySmall)
        Text(formatCount(count), style = StarTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        AdminIcon(Res.drawable.ic_material_keyboard_arrow_right, tint = secondaryText)
    }
}

@Composable
private fun StoragePanel(data: AdminOverviewDto) {
    val strings = LocalAdminStrings.current
    val capacity = data.storageCapacityBytes
    val used = data.storageUsedBytes
    val ratio = if (capacity > 0) used.toFloat() / capacity else null
    val colors = StarTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(22.dp)) {
        PanelTitle(strings.fieldStorage)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            if (ratio != null) {
                Box(Modifier.size(if (LocalAppWindowSize.current.width < 1200.dp) 88.dp else 112.dp), contentAlignment = Alignment.Center) {
                    Canvas(Modifier.fillMaxSize().padding(6.dp)) {
                        val stroke = Stroke(width = 10.dp.toPx(), cap = StrokeCap.Round)
                        drawCircle(colors.background, style = stroke)
                        if (ratio > 0f) drawArc(colors.primary, -90f, ratio.coerceAtMost(1f) * 360f, false, style = stroke)
                    }
                    Text("${(ratio * 100).roundToInt()}%", style = StarTheme.typography.brand)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                StorageValue(strings.storageUsed, formatBytes(used))
                if (capacity > 0) StorageValue(strings.storageLeft, formatBytes((capacity - used).coerceAtLeast(0)))
                DividerLine()
                StorageValue(strings.storageCapacity, if (capacity > 0) formatBytes(capacity) else "-")
            }
        }
    }
}

@Composable
private fun StorageValue(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = StarTheme.typography.caption, color = secondaryText)
        Text(value, style = StarTheme.typography.labelStrong)
    }
}

@Composable
private fun TrafficPanel(data: AdminOverviewDto) {
    val strings = LocalAdminStrings.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        PanelTitle(strings.trafficTitle)
        TrafficSplit(strings.today, data.trafficTodayBytesOut, data.trafficTodayBytesIn)
        TrafficSplit(strings.month, data.traffic30dBytesOut, data.traffic30dBytesIn)
    }
}

@Composable
private fun TrafficSplit(label: String, down: Long, up: Long) {
    val strings = LocalAdminStrings.current
    val downColor = StarTheme.colors.primary
    val upColor = secondaryText
    val narrow = LocalAppWindowSize.current.width < 420.dp
    Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (narrow) Text(label, style = StarTheme.typography.labelStrong)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (!narrow) Text(label, Modifier.weight(1f), style = StarTheme.typography.labelStrong)
            AdminIcon(Res.drawable.ic_material_arrow_downward, tint = accentText, size = 16.dp)
            Text("${strings.trafficDown} ${formatBytes(down)}", style = StarTheme.typography.caption)
            AdminIcon(Res.drawable.ic_material_arrow_upward, tint = upColor, size = 16.dp)
            Text("${strings.trafficUp} ${formatBytes(up)}", style = StarTheme.typography.caption)
        }
        Row(Modifier.fillMaxWidth().height(8.dp).clip(StarTheme.shapes.pill).background(StarTheme.colors.background)) {
            if (down > 0) Spacer(Modifier.weight(down.toFloat()).fillMaxHeight().background(downColor))
            if (up > 0) Spacer(Modifier.weight(up.toFloat()).fillMaxHeight().background(upColor))
        }
    }
}

@Composable
private fun NodesPanel(data: AdminOverviewDto, nodes: List<AdminMediaNodeDto>?, busy: Boolean) {
    val strings = LocalAdminStrings.current
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            PanelTitle(strings.nodesTitle)
            Spacer(Modifier.weight(1f))
            Hint("${data.nodesOnline} / ${data.nodesTotal} ${strings.nodeOnlineLabel}")
        }
        when {
            nodes == null -> ListMessage(if (busy) strings.loading else strings.loadFailed)
            nodes.isEmpty() -> ListMessage(strings.nodesEmpty)
            else -> nodes.forEachIndexed { index, node ->
                var expanded by remember(node.id) { mutableStateOf(false) }
                if (index > 0) DividerLine()
                Row(
                    Modifier.fillMaxWidth().clip(StarTheme.shapes.card).clickable { expanded = !expanded },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AdminIcon(Res.drawable.ic_server, tint = secondaryText)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(node.origin, style = StarTheme.typography.labelStrong, maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                        Hint(strings.nodeRates(formatBytes(node.uploadBytesPerSecond), formatBytes(node.downloadBytesPerSecond)))
                        if (expanded) {
                            Hint(node.id)
                            Hint(strings.nodeDetail(formatBytes(node.capacityBytesPerSecond), formatMillis(node.leaseUntil), node.activeUploads, node.activeStreams))
                        }
                    }
                    StatusLabel(if (node.online) strings.nodeOnlineLabel else strings.nodeOfflineLabel, node.online)
                    Box(Modifier.rotate(if (expanded) 90f else 0f)) {
                        AdminIcon(Res.drawable.ic_material_keyboard_arrow_right, tint = secondaryText, size = 16.dp)
                    }
                }
            }
        }
    }
}
