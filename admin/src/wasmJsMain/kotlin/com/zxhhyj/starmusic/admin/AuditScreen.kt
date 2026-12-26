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
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminAuditDto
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
    fun currentFrom(): Long? = fromText.toLongOrNull()
    fun currentTo(): Long? = toText.toLongOrNull()

    suspend fun load(reset: Boolean) {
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

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(
                    horizontal = adaptiveContentHorizontalPadding,
                    vertical = StarTheme.spacing.md,
                ),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            LabeledField(strings.auditAdminIdLabel, adminId, { adminId = it }, Modifier.width(160.dp))
            LabeledField(strings.auditActionLabel, action, { action = it }, Modifier.width(180.dp))
            LabeledField(strings.auditTargetLabel, target, { target = it }, Modifier.width(180.dp))
            LabeledField(
                strings.auditFromLabel,
                fromText,
                { fromText = it.filter { c -> c.isDigit() } },
                Modifier.width(180.dp),
            )
            LabeledField(
                strings.auditToLabel,
                toText,
                { toText = it.filter { c -> c.isDigit() } },
                Modifier.width(180.dp),
            )
            Button(enabled = !busy, onClick = { scope.launch { load(true) } }) {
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
            TextButton(enabled = !busy, onClick = { scope.launch { load(true) } }) {
                Icon(
                    imageVector = vectorResource(Res.drawable.ic_material_refresh),
                    contentDescription = null,
                    tint = StarTheme.colors.primary,
                    modifier = Modifier.size(StarTheme.sizes.icon),
                )
                Spacer(Modifier.width(StarTheme.spacing.xs))
                Text(strings.refreshAction, style = StarTheme.typography.caption)
            }
            Button(
                enabled = !busy,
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
                            csv = it
                            downloadTextFile("audit.csv", it)
                        }.onFailure { error = it.message ?: strings.loadFailed }
                        busy = false
                    }
                },
            ) { Text(strings.exportAuditAction, style = StarTheme.typography.caption) }
        }

        error?.let {
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) {
                Hint(it, isError = true)
            }
        }

        Text(
            text = strings.totalItems(total),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptiveContentHorizontalPadding)
                .padding(top = StarTheme.spacing.sm, bottom = StarTheme.spacing.xs),
            style = StarTheme.typography.caption,
            color = StarTheme.colors.onSurfaceVariant,
        )

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            AdminRowsSection(null) {
                if (entries.isEmpty()) {
                    ItemTint { Text(strings.auditEmpty) }
                }
                entries.forEachIndexed { index, entry ->
                    AuditRow(entry)
                    if (index != entries.lastIndex) ItemDivider()
                }
            }
            if (entries.isNotEmpty() && entries.size < total) {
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
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = StarTheme.spacing.lg,
                vertical = StarTheme.sizes.itemVerticalPadding,
            ),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = formatMillis(entry.createdAt),
                style = StarTheme.typography.micro,
                fontFamily = FontFamily.Monospace,
                color = StarTheme.colors.onSurfaceVariant,
            )
            Spacer(Modifier.width(StarTheme.spacing.md))
            Text(
                text = entry.action,
                style = StarTheme.typography.label,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            entry.target?.let {
                Spacer(Modifier.width(StarTheme.spacing.md))
                Text(
                    text = it,
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = entry.adminId,
            style = StarTheme.typography.micro,
            fontFamily = FontFamily.Monospace,
            color = StarTheme.colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        entry.detail?.let {
            Text(
                text = it,
                style = StarTheme.typography.micro,
                color = StarTheme.colors.outline,
            )
        }
    }
}
