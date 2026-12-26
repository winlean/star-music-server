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
import com.zxhhyj.music.protocol.admin.AdminAnnouncementDto
import com.zxhhyj.music.protocol.admin.AdminEmailTemplateDto
import com.zxhhyj.music.protocol.admin.AdminSaveAnnouncementRequest
import com.zxhhyj.music.protocol.admin.AdminUpdateEmailTemplateRequest
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_refresh
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.RoundColumn
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.basic.item.ItemTint
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource

/** 公告（新建/编辑/删除）与邮件模板（必须包含 {code} 占位符）。 */
@Composable
fun AnnouncementsScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var announcements by remember { mutableStateOf<List<AdminAnnouncementDto>>(emptyList()) }
    var templates by remember { mutableStateOf<List<AdminEmailTemplateDto>>(emptyList()) }
    var announcementsLoaded by remember { mutableStateOf(false) }
    var templatesLoaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 公告表单
    var editingId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var active by remember { mutableStateOf(true) }
    var publishedAtText by remember { mutableStateOf("") }
    var expiresAtText by remember { mutableStateOf("") }

    fun resetAnnouncementForm() {
        editingId = null
        title = ""
        content = ""
        active = true
        publishedAtText = ""
        expiresAtText = ""
    }

    suspend fun reloadAnnouncements() {
        runSuspendCatching { api.announcements() }
            .onSuccess {
                announcements = it.announcements
                announcementsLoaded = true
            }
            .onFailure { error = it.message ?: strings.loadFailed }
    }

    suspend fun reloadTemplates() {
        runSuspendCatching { api.emailTemplates() }
            .onSuccess {
                templates = it.templates
                templatesLoaded = true
            }
            .onFailure { error = it.message ?: strings.loadFailed }
    }

    suspend fun reloadAll() {
        error = null
        reloadAnnouncements()
        reloadTemplates()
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
        notice?.let {
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) {
                Hint(it)
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
            if (api.canWrite) {
                AdminSection(if (editingId == null) strings.newAnnouncementTitle else strings.editAnnouncementTitle) {
                    LabeledField(strings.fieldTitle, title, { title = it })
                    LabeledMultilineField(strings.fieldContent, content, { content = it }, minLines = 4)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        LabeledField(
                            strings.fieldPublishedAtMs,
                            publishedAtText,
                            { publishedAtText = it.filter { c -> c.isDigit() } },
                            Modifier.width(220.dp),
                        )
                        LabeledField(
                            strings.fieldExpiresAtMs,
                            expiresAtText,
                            { expiresAtText = it.filter { c -> c.isDigit() } },
                            Modifier.width(220.dp),
                        )
                        ToggleRow(strings.fieldActive, active, onChange = { active = it })
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            enabled = !busy && title.isNotBlank() && content.isNotBlank(),
                            onClick = {
                                busy = true
                                error = null
                                notice = null
                                val request = AdminSaveAnnouncementRequest(
                                    title = title.trim(),
                                    content = content,
                                    active = active,
                                    publishedAt = publishedAtText.toLongOrNull(),
                                    expiresAt = expiresAtText.toLongOrNull(),
                                )
                                scope.launch {
                                    runSuspendCatching {
                                        val current = editingId
                                        if (current == null) {
                                            api.createAnnouncement(request)
                                        } else {
                                            api.updateAnnouncement(current, request)
                                        }
                                    }.onSuccess {
                                        resetAnnouncementForm()
                                        reloadAnnouncements()
                                    }.onFailure { error = it.message }
                                    busy = false
                                }
                            },
                        ) {
                            Text(
                                text = if (editingId == null) strings.createAction else strings.saveAction,
                                style = StarTheme.typography.caption,
                            )
                        }
                        if (editingId != null) {
                            TextButton(
                                enabled = !busy,
                                onClick = { resetAnnouncementForm() },
                            ) { Text(strings.resetAction, style = StarTheme.typography.caption) }
                        }
                    }
                }
            }

            AdminRowsSection(strings.announcementsTitle) {
                if (!announcementsLoaded && error == null) {
                    ItemTint { Text(strings.loading) }
                } else if (announcements.isEmpty()) {
                    ItemTint { Text(strings.noAnnouncements) }
                }
                announcements.forEachIndexed { index, item ->
                    ListRow(
                        title = item.title,
                        subtitle = strings.announcementMeta(
                            item.publishedAt?.let { formatMillis(it) } ?: "-",
                            item.expiresAt?.let { formatMillis(it) } ?: "-",
                        ),
                        detail = buildString {
                            append(if (item.active) strings.enabledLabel else strings.disabledLabel)
                            append(" · ").append(item.id)
                        },
                        actions = {
                            if (api.canWrite) {
                                TextButton(
                                    enabled = !busy,
                                    onClick = {
                                        editingId = item.id
                                        title = item.title
                                        content = item.content
                                        active = item.active
                                        publishedAtText = item.publishedAt?.toString() ?: ""
                                        expiresAtText = item.expiresAt?.toString() ?: ""
                                        notice = null
                                    },
                                ) { Text(strings.editAction, style = StarTheme.typography.caption) }
                                TextButton(
                                    enabled = !busy,
                                    colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
                                    onClick = {
                                        busy = true
                                        error = null
                                        notice = null
                                        scope.launch {
                                            runSuspendCatching { api.deleteAnnouncement(item.id) }
                                                .onSuccess {
                                                    if (editingId == item.id) resetAnnouncementForm()
                                                    reloadAnnouncements()
                                                }
                                                .onFailure { error = it.message }
                                            busy = false
                                        }
                                    },
                                ) { Text(strings.deleteAction, style = StarTheme.typography.caption) }
                            }
                        },
                    )
                    if (index != announcements.lastIndex) ItemDivider()
                }
            }

            AdminSection(strings.emailTemplatesTitle) {
                Hint(strings.templatePlaceholderHint)
            }
            AdminRowsSection(null) {
                if (!templatesLoaded && error == null) {
                    ItemTint { Text(strings.loading) }
                } else if (templates.isEmpty()) {
                    ItemTint { Text(strings.noTemplates) }
                }
                templates.forEach { template ->
                    EmailTemplateEditor(
                        api = api,
                        template = template,
                        onSaved = { scope.launch { reloadTemplates() } },
                    )
                    ItemDivider()
                }
            }

            Spacer(Modifier.height(StarTheme.spacing.xl))
        }
    }
}

@Composable
private fun EmailTemplateEditor(
    api: AdminApi,
    template: AdminEmailTemplateDto,
    onSaved: () -> Unit,
) {
    val strings = LocalAdminStrings.current
    var subject by remember(template) { mutableStateOf(template.subject) }
    var textBody by remember(template) { mutableStateOf(template.textBody) }
    var htmlBody by remember(template) { mutableStateOf(template.htmlBody) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    RoundColumn {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(StarTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = template.code,
                    style = StarTheme.typography.labelStrong,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = formatMillis(template.updatedAt),
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                )
            }
            LabeledField(strings.templateSubject, subject, { subject = it }, modifier = Modifier.fillMaxWidth())
            LabeledMultilineField(strings.templateTextBody, textBody, { textBody = it }, minLines = 3)
            LabeledMultilineField(strings.templateHtmlBody, htmlBody, { htmlBody = it }, minLines = 3)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                Button(
                    enabled = !busy && api.canWrite,
                    onClick = {
                        error = null
                        if (!textBody.contains("{code}") || !htmlBody.contains("{code}")) {
                            error = strings.templatePlaceholderRequired
                            return@Button
                        }
                        busy = true
                        scope.launch {
                            runSuspendCatching {
                                api.updateEmailTemplate(
                                    template.code,
                                    AdminUpdateEmailTemplateRequest(
                                        subject = subject.trim(),
                                        textBody = textBody,
                                        htmlBody = htmlBody,
                                    ),
                                )
                            }.onSuccess {
                                error = null
                                onSaved()
                            }.onFailure { error = it.message }
                            busy = false
                        }
                    },
                ) { Text(strings.saveAction, style = StarTheme.typography.caption) }
            }
            Hint(strings.templatePlaceholderHint)
            error?.let { Hint(it, isError = true) }
        }
    }
}
