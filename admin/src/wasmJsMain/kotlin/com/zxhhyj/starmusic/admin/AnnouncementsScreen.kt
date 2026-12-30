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
import com.zxhhyj.music.protocol.admin.AdminAnnouncementDto
import com.zxhhyj.music.protocol.admin.AdminEmailTemplateDto
import com.zxhhyj.music.protocol.admin.AdminSaveAnnouncementRequest
import com.zxhhyj.music.protocol.admin.AdminUpdateEmailTemplateRequest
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

private val CODE_TEMPLATE_CODES = setOf("register", "login", "reset", "bind")

/** 公告子标签：新建表单默认折叠，点击按钮展开；列表项支持行内触发编辑与删除。 */
@Composable
fun AnnouncementsTabContent(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var announcements by remember { mutableStateOf<List<AdminAnnouncementDto>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var showForm by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    var editingId by remember { mutableStateOf<String?>(null) }
    var title by remember { mutableStateOf("") }
    var content by remember { mutableStateOf("") }
    var active by remember { mutableStateOf(true) }
    var publishedAtText by remember { mutableStateOf("") }
    var expiresAtText by remember { mutableStateOf("") }

    fun resetForm() {
        editingId = null
        title = ""
        content = ""
        active = true
        publishedAtText = ""
        expiresAtText = ""
        showForm = false
    }

    suspend fun reload() {
        error = null
        runSuspendCatching { api.announcements() }
            .onSuccess {
                announcements = it.announcements
                loaded = true
            }
            .onFailure { error = it.message ?: strings.loadFailed }
    }

    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptiveContentHorizontalPadding, vertical = StarTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
        ) {
            if (!api.canWrite) {
                Text(strings.readOnlyHint, style = StarTheme.typography.caption, color = StarTheme.colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            } else {
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = {
                        if (showForm && editingId == null) {
                            resetForm()
                        } else {
                            editingId = null
                            title = ""
                            content = ""
                            active = true
                            publishedAtText = ""
                            expiresAtText = ""
                            showForm = true
                        }
                    },
                ) {
                    Text(
                        if (showForm && editingId == null) strings.collapseAction else strings.newAnnouncementTitle,
                        style = StarTheme.typography.caption,
                    )
                }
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
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) { Hint(it, isError = true) }
        }

        if (api.canWrite && showForm) {
            AdminSection(if (editingId == null) strings.newAnnouncementTitle else strings.editAnnouncementTitle) {
                LabeledField(strings.fieldTitle, title, { title = it })
                LabeledMultilineField(strings.fieldContent, content, { content = it }, minLines = 3)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    LabeledField(
                        strings.fieldPublishedAtMs,
                        publishedAtText,
                        { publishedAtText = it.filter { c -> c.isDigit() } },
                        Modifier.width(200.dp),
                    )
                    LabeledField(
                        strings.fieldExpiresAtMs,
                        expiresAtText,
                        { expiresAtText = it.filter { c -> c.isDigit() } },
                        Modifier.width(200.dp),
                    )
                    ToggleRow(strings.fieldActive, active, onChange = { active = it })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm)) {
                    Button(
                        enabled = !busy && title.isNotBlank() && content.isNotBlank(),
                        onClick = {
                            busy = true
                            error = null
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
                                    if (current == null) api.createAnnouncement(request)
                                    else api.updateAnnouncement(current, request)
                                }.onSuccess {
                                    resetForm()
                                    reload()
                                }.onFailure { error = it.message }
                                busy = false
                            }
                        },
                    ) { Text(if (editingId == null) strings.createAction else strings.saveAction, style = StarTheme.typography.caption) }
                    TextButton(enabled = !busy, onClick = { resetForm() }) {
                        Text(strings.collapseAction, style = StarTheme.typography.caption)
                    }
                }
            }
        }

        AdminRowsSection(strings.announcementsTitle) {
            if (!loaded && error == null) {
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
                    detail = "${if (item.active) strings.enabledLabel else strings.disabledLabel} · ${item.id}",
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
                                    showForm = true
                                },
                            ) { Text(strings.editAction, style = StarTheme.typography.caption) }
                            TextButton(
                                enabled = !busy,
                                colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
                                onClick = {
                                    busy = true
                                    error = null
                                    scope.launch {
                                        runSuspendCatching { api.deleteAnnouncement(item.id) }
                                            .onSuccess {
                                                if (editingId == item.id) resetForm()
                                                reload()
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
        Spacer(Modifier.height(StarTheme.spacing.xl))
    }
}

/** 邮件模板子标签：默认折叠为紧凑行，点「编辑」展开修改；去除重复提示并放行非验证码模板占位符。 */
@Composable
fun EmailTemplatesTabContent(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var templates by remember { mutableStateOf<List<AdminEmailTemplateDto>>(emptyList()) }
    var expandedCode by remember { mutableStateOf<String?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        error = null
        runSuspendCatching { api.emailTemplates() }
            .onSuccess {
                templates = it.templates
                loaded = true
            }
            .onFailure { error = it.message ?: strings.loadFailed }
    }

    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptiveContentHorizontalPadding, vertical = StarTheme.spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = strings.templatePlaceholderHint,
                style = StarTheme.typography.caption,
                color = StarTheme.colors.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = { scope.launch { reload() } }) {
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
            Column(Modifier.padding(horizontal = adaptiveContentHorizontalPadding)) { Hint(it, isError = true) }
        }

        AdminRowsSection(strings.emailTemplatesTitle) {
            if (!loaded && error == null) {
                ItemTint { Text(strings.loading) }
            } else if (templates.isEmpty()) {
                ItemTint { Text(strings.noTemplates) }
            }
            templates.forEachIndexed { index, template ->
                val expanded = expandedCode == template.code
                ListRow(
                    title = template.code,
                    subtitle = template.subject,
                    detail = if (template.updatedAt > 0L) formatMillis(template.updatedAt) else null,
                    actions = {
                        TextButton(onClick = { expandedCode = if (expanded) null else template.code }) {
                            Text(
                                if (expanded) strings.collapseAction else strings.editAction,
                                style = StarTheme.typography.caption,
                            )
                        }
                    },
                )
                if (expanded) {
                    EmailTemplateEditor(
                        api = api,
                        template = template,
                        onSaved = {
                            expandedCode = null
                            scope.launch { reload() }
                        },
                    )
                }
                if (index != templates.lastIndex) ItemDivider()
            }
        }
        Spacer(Modifier.height(StarTheme.spacing.xl))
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

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = StarTheme.spacing.lg, vertical = StarTheme.spacing.md),
        verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
    ) {
        LabeledField(strings.templateSubject, subject, { subject = it }, modifier = Modifier.fillMaxWidth())
        LabeledMultilineField(strings.templateTextBody, textBody, { textBody = it }, minLines = 3)
        LabeledMultilineField(strings.templateHtmlBody, htmlBody, { htmlBody = it }, minLines = 3)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            Button(
                enabled = !busy && api.canWrite,
                onClick = {
                    error = null
                    if (template.code in CODE_TEMPLATE_CODES &&
                        (!textBody.contains("{code}") || !htmlBody.contains("{code}"))
                    ) {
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
        error?.let { Hint(it, isError = true) }
    }
}
