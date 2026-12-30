package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.AdminOpsKinds
import com.zxhhyj.music.protocol.admin.AdminOpsRunDto
import com.zxhhyj.music.protocol.admin.AdminOrphanObjectDto
import com.zxhhyj.music.protocol.admin.AdminPendingUploadDto
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.theme.StarTheme
import kotlinx.coroutines.launch

private enum class MaintenanceTab { Tasks, Uploads, Orphans }

@Composable
internal fun MaintenanceScreen(api: AdminApi, shortcut: OverviewLink?) {
    val s = LocalAdminStrings.current
    val scope = rememberCoroutineScope()
    val tasks = linkedMapOf(
        AdminOpsKinds.PURGE_UPLOADS to s.opsPurgeUploads,
        AdminOpsKinds.PURGE_TRACKS to s.opsPurgeTracks,
        AdminOpsKinds.PURGE_GC to s.opsPurgeGc,
        AdminOpsKinds.RECONCILE to s.opsReconcile,
        "free-inactive-cleanup" to s.opsFreeInactiveCleanup,
    )
    var tab by remember {
        mutableStateOf(when (shortcut) {
            OverviewLink.Uploads -> MaintenanceTab.Uploads
            OverviewLink.Orphans -> MaintenanceTab.Orphans
            else -> MaintenanceTab.Tasks
        })
    }
    var runs by remember { mutableStateOf<List<AdminOpsRunDto>>(emptyList()) }
    var uploads by remember { mutableStateOf<List<AdminPendingUploadDto>>(emptyList()) }
    var orphans by remember { mutableStateOf<List<AdminOrphanObjectDto>>(emptyList()) }
    var pending by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun reload() {
        busy = true
        error = null
        runSuspendCatching {
            when (tab) {
                MaintenanceTab.Tasks -> runs = api.opsRuns().runs
                MaintenanceTab.Uploads -> uploads = api.pendingUploads().uploads
                MaintenanceTab.Orphans -> orphans = api.orphans().objects
            }
        }.onFailure { error = it.message ?: s.loadFailed }
        busy = false
    }
    LaunchedEffect(tab) { reload() }

    pending?.let { kind ->
        ConfirmAction(tasks.getValue(kind), s.confirmRun, onDismiss = { pending = null }) {
            pending = null
            if (!busy && api.canWrite) {
                scope.launch {
                    busy = true
                    error = null
                    runSuspendCatching { api.runOps(kind) }.onSuccess { run ->
                        reload()
                        if (run.status == "failed") error = run.summary ?: s.failedLabel
                    }.onFailure {
                        error = if (it is AdminApiException && it.status == 503) s.opsStorageUnavailable
                            else it.message ?: s.loadFailed
                    }
                    busy = false
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        PageHeader(s.opsTitle, busy, onRefresh = { scope.launch { reload() } })
        AdminTabs(listOf(s.tabOps, s.uploadsTitle, s.orphansTitle), tab.ordinal, {
            tab = MaintenanceTab.entries[it]
        }, enabled = !busy)
        MessageLine(error, error = true)
        if (!api.canWrite) MessageLine(s.readOnlyHint)
        key(tab) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                when (tab) {
                    MaintenanceTab.Tasks -> {
                        if (api.canWrite) {
                            AdminSection(null) {
                                CardHeading(s.taskLabel)
                                Hint(s.opsHint)
                                tasks.entries.forEach { (kind, label) ->
                                    DividerLine()
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(label, Modifier.weight(1f), style = StarTheme.typography.bodySmall)
                                        TextButton(enabled = !busy, onClick = { pending = kind }) { Text(s.runAction) }
                                    }
                                }
                            }
                        }
                        AdminRowsSection(s.opsRunsTitle) {
                            if (runs.isEmpty() && error == null) ListMessage(if (busy) s.loading else s.opsNoRuns)
                            runs.forEachIndexed { index, run ->
                                if (index > 0) ItemDivider()
                                ListRow(
                                    title = tasks[run.kind] ?: run.kind,
                                    subtitle = listOfNotNull(run.triggeredBy, formatMillis(run.startedAt),
                                        run.finishedAt?.let(::formatMillis)).joinToString(" · "),
                                    detail = run.summary,
                                ) {
                                    when (run.status) {
                                        "success" -> StatusLabel(s.finishedLabel, true)
                                        "failed" -> StatusLabel(s.failedLabel, false)
                                        "running" -> Hint(s.runningLabel)
                                        else -> Hint(run.status)
                                    }
                                }
                            }
                        }
                    }
                    MaintenanceTab.Uploads -> AdminRowsSection(null) {
                        if (uploads.isEmpty() && error == null) ListMessage(if (busy) s.loading else s.uploadsEmpty)
                        uploads.forEachIndexed { index, upload ->
                            if (index > 0) ItemDivider()
                            ListRow(upload.id, upload.objectKey, s.uploadDetail(upload.userId,
                                formatBytes(upload.sizeBytes), upload.status, formatMillis(upload.expiresAt)))
                        }
                    }
                    MaintenanceTab.Orphans -> AdminRowsSection(null) {
                        if (orphans.isEmpty() && error == null) ListMessage(if (busy) s.loading else s.orphansEmpty)
                        orphans.forEachIndexed { index, orphan ->
                            if (index > 0) ItemDivider()
                            ListRow(orphan.objectKey, detail = s.orphanDetail(orphan.userId,
                                orphan.reason, orphan.attempts, formatMillis(orphan.createdAt)))
                        }
                    }
                }
            }
        }
    }
}
