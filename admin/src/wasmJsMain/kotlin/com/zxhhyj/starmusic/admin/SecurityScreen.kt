package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.starmusic.security.SecurityOverview
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private enum class SecurityTab { Guard, Audit }

/** 安全中心：将「防护策略」与「审计日志」整合为子标签，减少一级导航碎片。 */
@Composable
fun SecurityScreen(api: AdminApi) {
    val s = LocalAdminStrings.current
    var activeTab by remember { mutableStateOf(SecurityTab.Guard) }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = adaptiveContentHorizontalPadding, vertical = StarTheme.spacing.md),
        ) {
            ChoiceChips(
                options = listOf(
                    SecurityTab.Guard.name to s.tabGuard,
                    SecurityTab.Audit.name to s.tabAudit,
                ),
                selected = activeTab.name,
                onSelect = { name -> activeTab = SecurityTab.valueOf(name) },
            )
        }

        when (activeTab) {
            SecurityTab.Guard -> GuardPolicyTab(api)
            SecurityTab.Audit -> AuditScreen(api)
        }
    }
}

@Composable
private fun GuardPolicyTab(api: AdminApi) {
    val s = LocalAdminStrings.current
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<SecurityOverview?>(null) }
    var editKey by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    suspend fun reload(reset: Boolean) {
        if (busy) return
        val version = editKey
        runSuspendCatching { api.security() }.onSuccess {
            if (version != editKey || busy) return@onSuccess
            snapshot = it
            error = null
            if (reset) {
                notice = null
                editKey++
            }
        }.onFailure { error = s.loadFailed }
    }
    LaunchedEffect(api) {
        while (true) {
            reload(false)
            delay(10_000)
        }
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = StarTheme.spacing.lg)) {
        val data = snapshot
        if (data == null) {
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) {
                Hint(error ?: s.loading, isError = error != null)
                TextButton(onClick = { scope.launch { reload(true) } }) { Text(s.refreshAction) }
            }
            return@Column
        }
        AdminSection(s.guardActivity) {
            InfoLine(s.guardLevel, s.guardLevels[data.pressure.ordinal], 160.dp)
            InfoLine(s.guardNodes, data.dataInstances.toString(), 160.dp)
            InfoLine(s.guardRequests, "${data.requests} / ${data.limited}", 160.dp)
            InfoLine(s.guardStreams, "${data.playing} / ${data.downloading} / ${data.uploading}", 160.dp)
            InfoLine(s.guardMail, "${data.mailToday} / ${data.policy.mailDay}", 160.dp)
            if (data.mailWarning) Hint(s.guardHigh, isError = true)
            if (!api.canManageAdmins) Hint(s.guardOwner)
        }

        var draft by remember(editKey) { mutableStateOf(data.policy) }
        var minute by remember(editKey) { mutableStateOf(draft.mailMinute.toString()) }
        var hour by remember(editKey) { mutableStateOf(draft.mailHour.toString()) }
        var day by remember(editKey) { mutableStateOf(draft.mailDay.toString()) }
        var percent by remember(editKey) { mutableStateOf(draft.warnPercent.toString()) }
        val policy = draft.copy(
            mailMinute = minute.toIntOrNull() ?: 0,
            mailHour = hour.toIntOrNull() ?: 0,
            mailDay = day.toIntOrNull() ?: 0,
            warnPercent = percent.toIntOrNull() ?: 0,
        )
        val stale = draft.revision != data.policy.revision
        val editable = api.canManageAdmins && !busy && !stale
        AdminSection(s.guardManual) {
            ToggleRow(s.guardEmergency, draft.emergency, { draft = draft.copy(emergency = it) }, editable)
            Hint(s.guardHelp, isError = draft.emergency)
            ToggleRow(s.guardAuto, draft.automatic, { draft = draft.copy(automatic = it) }, editable)
            ToggleRow(s.guardRegister, draft.registration, { draft = draft.copy(registration = it) }, editable)
            ToggleRow(s.guardSend, draft.mail, { draft = draft.copy(mail = it) }, editable)
            ToggleRow(s.guardUpload, draft.uploads, { draft = draft.copy(uploads = it) }, editable)
            ToggleRow(s.guardDownload, draft.downloads, { draft = draft.copy(downloads = it) }, editable)
        }
        AdminSection(s.guardBudget) {
            if (editable) {
                NumberField(s.guardMinute, minute, { minute = it }, 220.dp)
                NumberField(s.guardHour, hour, { hour = it }, 220.dp)
                NumberField(s.guardDay, day, { day = it }, 220.dp)
                NumberField(s.guardWarn, percent, { percent = it }, 220.dp)
            } else {
                InfoLine(s.guardMinute, minute)
                InfoLine(s.guardHour, hour)
                InfoLine(s.guardDay, day)
                InfoLine(s.guardWarn, "$percent%")
            }
            if (!policy.valid()) Hint(s.guardInvalid, isError = true)
            if (stale) Hint(s.guardConflict, isError = true)
            error?.let { Hint(it, isError = true) }
            if (policy == data.policy) notice?.let { Hint(it) }
            if (api.canManageAdmins) {
                Button(enabled = editable && policy.valid() && policy != data.policy, onClick = {
                    busy = true
                    notice = null
                    scope.launch {
                        runSuspendCatching { api.saveSecurity(policy) }.onSuccess {
                            snapshot = it
                            editKey++
                            notice = s.guardSaved
                            error = null
                        }.onFailure {
                            error = if ((it as? AdminApiException)?.status == 409) s.guardConflict else it.message ?: s.loadFailed
                        }
                        busy = false
                    }
                }) { Text(s.saveAction) }
            }
            TextButton(enabled = !busy, onClick = { scope.launch { reload(true) } }) {
                Text(if (policy != data.policy) s.guardReset else s.refreshAction)
            }
        }
    }
}
