package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import com.zxhhyj.music.protocol.admin.AdminAuditDto
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.theme.StarTheme
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch

/** 审计日志：谁在什么时候把谁改成了什么，可按操作人/动作/目标/时间筛选。 */
@Composable
fun AuditScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var adminId by remember { mutableStateOf("") }
    var action by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var fromText by remember { mutableStateOf("") }
    var toText by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<AdminAuditDto>>(emptyList()) }
    var total by remember { mutableStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var csv by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun currentAdminId(): String? = adminId.trim().ifBlank { null }
    fun currentAction(): String? = action.trim().ifBlank { null }
    fun currentTarget(): String? = target.trim().ifBlank { null }
    fun currentFrom(): Long? = parseDateInput(fromText)
    fun currentTo(): Long? = parseDateInput(toText)

    var applied by remember { mutableStateOf(emptyList<String>()) }
    val fields = listOf(adminId, action, target, fromText, toText)
    val valid = validDateRange(fromText, toText)

    suspend fun load(reset: Boolean) {
        if (!validDateRange(fromText, toText)) return
        val requested = listOf(adminId, action, target, fromText, toText)
        busy = true
        error = null
        try {
            val page = api.audit(
                adminId = currentAdminId(),
                action = currentAction(),
                target = currentTarget(),
                from = currentFrom(),
                to = currentTo(),
                limit = 50,
                offset = if (reset) 0 else entries.size,
            )
            applied = requested
            entries = if (reset) page.entries else entries + page.entries
            total = page.total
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
            FormGrid(5) { width ->
                LabeledField(strings.auditAdminIdLabel, adminId, { adminId = it }, Modifier.width(width))
                LabeledField(strings.auditActionLabel, action, { action = it }, Modifier.width(width))
                LabeledField(strings.auditTargetLabel, target, { target = it }, Modifier.width(width))
                LabeledField(strings.auditFromLabel, fromText, { fromText = it }, Modifier.width(width), strings.dateHint)
                LabeledField(strings.auditToLabel, toText, { toText = it }, Modifier.width(width), strings.dateHint)
            }
            if (!valid) Hint(strings.invalidDate, isError = true)
            ActionRow {
                Button(enabled = !busy && valid, onClick = { scope.launch { load(true) } }) {
                    Text(strings.searchAction, style = StarTheme.typography.caption)
                }
                TextButton(
                    enabled = !busy,
                    onClick = {
                        adminId = ""
                        action = ""
                        target = ""
                        fromText = ""
                        toText = ""
                        scope.launch { load(true) }
                    },
                ) { Text(strings.resetAction, style = StarTheme.typography.caption) }
                TextButton(
                    enabled = !busy && valid,
                    onClick = {
                        busy = true
                        error = null
                        scope.launch {
                            runSuspendCatching {
                                api.exportAudit(
                                    adminId = currentAdminId(),
                                    action = currentAction(),
                                    target = currentTarget(),
                                    from = currentFrom(),
                                    to = currentTo(),
                                )
                            }.onSuccess {
                                val downloaded = downloadTextFile("audit.csv", it)
                                csv = if (downloaded) null else it
                            }.onFailure { error = it.message ?: strings.loadFailed }
                            busy = false
                        }
                    },
                ) { Text(strings.exportAuditAction, style = StarTheme.typography.caption) }
            }
        }
        MessageLine(error, error = true)
        Column {
            AdminRowsSection(strings.totalItems(total)) {
                if (entries.isEmpty() && error == null) {
                    ListMessage(if (busy) strings.loading else strings.auditEmpty)
                }
                entries.forEachIndexed { index, entry ->
                    AuditRow(entry)
                    if (index != entries.lastIndex) ItemDivider()
                }
            }
            if (entries.isNotEmpty() && entries.size < total && applied == fields) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    TextButton(
                        enabled = !busy,
                        onClick = { scope.launch { load(false) } },
                    ) { Text(strings.loadMore, style = StarTheme.typography.caption) }
                }
            }
            csv?.let { content ->
                AdminSection(strings.csvPreviewTitle) {
                    SelectionContainer {
                        Text(
                            text = content,
                            style = StarTheme.typography.micro,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    TextButton(onClick = { downloadTextFile("audit.csv", content) }) {
                        Text(strings.downloadAction, style = StarTheme.typography.caption)
                    }
                }
            }
            Spacer(Modifier.height(StarTheme.spacing.xl))
        }
    }
}

@Composable
private fun AuditRow(entry: AdminAuditDto) {
    val s = LocalAdminStrings.current
    ListRow(
        title = entry.action,
        subtitle = listOfNotNull(formatMillis(entry.createdAt), entry.target?.let { "${s.auditTargetLabel}  $it" }).joinToString(" · "),
        detail = listOfNotNull("${s.auditAdminIdLabel}  ${entry.adminId}", entry.detail).joinToString(" · "),
    )
}
