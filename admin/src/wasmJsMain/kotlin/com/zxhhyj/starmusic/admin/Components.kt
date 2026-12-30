package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.zxhhyj.starmusic.admin.resources.*
import com.zxhhyj.ui.basic.*
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.LocalContentColor
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.vectorResource

internal val secondaryText: Color
    @Composable get() = lerp(StarTheme.colors.onSurfaceVariant, StarTheme.colors.onSurface, if (StarTheme.colors.isDark) .42f else .17f)

internal val accentText: Color
    @Composable get() = if (StarTheme.colors.isDark) lerp(StarTheme.colors.primary, StarTheme.colors.onSurface, .42f)
        else StarTheme.colors.primary

@Composable
internal fun AdminIcon(
    resource: DrawableResource,
    description: String? = null,
    tint: Color = LocalContentColor.current,
    size: Dp = 20.dp,
) {
    Icon(vectorResource(resource), description, Modifier.size(size), tint)
}

@Composable
internal fun InitialAvatar(name: String) {
    Box(Modifier.size(36.dp).background(StarTheme.colors.selectedContainer, CircleShape), contentAlignment = Alignment.Center) {
        Text(name.take(1).uppercase(), style = StarTheme.typography.bodyMedium, color = accentText)
    }
}

@Composable
internal fun DividerLine() {
    Spacer(Modifier.fillMaxWidth().height(1.dp).background(StarTheme.colors.outline.copy(alpha = .65f)))
}

@Composable
internal fun StatusLabel(label: String, active: Boolean) {
    val color = if (active) {
        if (StarTheme.colors.isDark) Color(0xFF62D9A1) else Color(0xFF147A50)
    } else StarTheme.colors.error
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Spacer(Modifier.size(7.dp).background(color, CircleShape))
        Text(label, style = StarTheme.typography.caption, color = color)
    }
}

@Composable
internal fun AdminSection(title: String?, content: @Composable ColumnScope.() -> Unit) {
    AdminRowsSection(title) {
        Column(
            Modifier.fillMaxWidth().padding(StarTheme.spacing.lg),
            verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            content = content,
        )
    }
}

@Composable
internal fun AdminRowsSection(title: String?, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        if (title != null) {
            Text(
                title, Modifier.padding(horizontal = adaptiveContentHorizontalPadding).padding(top = 16.dp, bottom = 10.dp),
                style = StarTheme.typography.emptyTitleStrong,
            )
        }
        RoundColumn { Column(Modifier.fillMaxWidth(), content = content) }
    }
}

@Composable
internal fun MessageLine(message: String?, error: Boolean = false) {
    if (message == null) return
    Box(Modifier.fillMaxWidth().padding(horizontal = adaptiveContentHorizontalPadding).padding(bottom = 12.dp)) {
        Hint(message, isError = error)
    }
}

@Composable
internal fun ListMessage(message: String) {
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        Hint(message)
    }
}

@Composable
internal fun CreateAction(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(onClick, enabled = enabled) {
        val compact = LocalAppWindowSize.current.isCompact
        AdminIcon(Res.drawable.ic_material_add, if (compact) label else null)
        if (!compact) {
            Spacer(Modifier.width(4.dp))
            Text(label, style = StarTheme.typography.labelStrong)
        }
    }
}

@Composable
internal fun AdminTabs(labels: List<String>, selected: Int, onSelect: (Int) -> Unit, enabled: Boolean = true) {
    Row(
        Modifier.padding(horizontal = adaptiveContentHorizontalPadding).padding(bottom = 16.dp)
            .widthIn(max = StarTheme.layout.segmentsMaxWidth).fillMaxWidth()
            .clip(StarTheme.shapes.navigationItem).background(StarTheme.colors.surface).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        labels.forEachIndexed { index, label ->
            val active = selected == index
            Box(
                Modifier.weight(1f).heightIn(min = 38.dp).clip(StarTheme.shapes.card)
                    .background(if (active) StarTheme.colors.selectedContainer else Color.Transparent)
                    .selectable(active, enabled = enabled, role = Role.Tab) { onSelect(index) }.padding(4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, color = if (active) accentText else secondaryText,
                    style = if (active) StarTheme.typography.labelStrong else StarTheme.typography.label,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
        }
    }
}

@Composable
internal fun ActionRow(content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun FormGrid(columns: Int, minWidth: Dp = 180.dp, content: @Composable (Dp) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = 12.dp
        val count = ((maxWidth + gap) / (minWidth + gap)).toInt().coerceIn(1, columns)
        // 对齐像素后向下取整，防止最后一列因累计舍入多占 1px 而换行。
        val width = if (count <= 1) maxWidth else with(LocalDensity.current) {
            ((constraints.maxWidth - gap.roundToPx() * (count - 1)) / count).toDp()
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
            itemVerticalAlignment = Alignment.Bottom,
        ) { content(width) }
    }
}

@Composable
internal fun AccessAction(
    active: Boolean, disableLabel: String, enableLabel: String, target: String, enabled: Boolean,
    onToggle: () -> Unit,
) {
    if (active) {
        DestructiveAction(disableLabel, target, enabled, onToggle)
    } else {
        Button(enabled = enabled, onClick = onToggle) { Text(enableLabel, style = StarTheme.typography.label) }
    }
}

@Composable
internal fun DestructiveAction(label: String, target: String, enabled: Boolean, onConfirm: () -> Unit) {
    var confirming by remember(target) { mutableStateOf(false) }
    TextButton(
        enabled = enabled, onClick = { confirming = true },
        colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
    ) { Text(label, style = StarTheme.typography.caption) }
    if (confirming) {
        ConfirmAction(label, target, onDismiss = { confirming = false }) {
            confirming = false
            if (enabled) onConfirm()
        }
    }
}

@Composable
internal fun ConfirmAction(title: String, target: String, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    val strings = LocalAdminStrings.current
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = StarTheme.typography.emptyTitleStrong) },
        text = { Text(target, style = StarTheme.typography.bodySmall) },
        confirmButton = { Button(onClick = onConfirm) { Text(strings.confirmAction) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(strings.cancelAction) } },
    )
}

@Composable
internal fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    isSecret: Boolean = false,
    enabled: Boolean = true,
    onSubmit: (() -> Unit)? = null,
) {
    val strings = LocalAdminStrings.current
    var reveal by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = StarTheme.typography.label, color = secondaryText)
        AppTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            enabled = enabled,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (isSecret) KeyboardType.Password else KeyboardType.Text,
                imeAction = if (onSubmit == null) ImeAction.Default else ImeAction.Done,
            ),
            keyboardActions = if (onSubmit == null) KeyboardActions.Default else KeyboardActions(onDone = { onSubmit() }),
            visualTransformation = if (isSecret && !reveal) PasswordVisualTransformation() else VisualTransformation.None,
            placeholder = hint?.let { { Text(it, color = secondaryText, style = StarTheme.typography.label) } },
            trailingIcon = if (!isSecret) null else ({
                IconButton(onClick = { reveal = !reveal }, modifier = Modifier.size(26.dp)) {
                    AdminIcon(
                        if (reveal) Res.drawable.ic_material_visibility_off else Res.drawable.ic_material_visibility,
                        if (reveal) strings.hidePassword else strings.showPassword, secondaryText,
                    )
                }
            }),
        )
    }
}

/** 只要数字的输入框。 */
@Composable
internal fun NumberField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    width: Dp,
) {
    LabeledField(
        label = label,
        value = value,
        onValueChange = { input -> onValueChange(input.filter { it.isDigit() }) },
        modifier = Modifier.width(width),
    )
}

@Composable
internal fun InfoLine(label: String, value: String, labelWidth: Dp = 104.dp) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(label, style = StarTheme.typography.label, color = secondaryText, modifier = Modifier.width(labelWidth))
        SelectionContainer(Modifier.weight(1f)) {
            Text(value, style = StarTheme.typography.label)
        }
    }
}

/** 多行输入框：标签在输入框上方，适合公告正文、邮件模板等长文本。 */
@Composable
internal fun LabeledMultilineField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    minLines: Int = 3,
    enabled: Boolean = true,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xs),
    ) {
        Text(
            text = label,
            style = StarTheme.typography.caption,
            color = secondaryText,
        )
        AppTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = enabled,
            singleLine = false,
            minLines = minLines,
        )
    }
}

@Composable
internal fun ChoiceChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    FlowRow(
        modifier, horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { (value, label) ->
            AppTab(selected = value == selected, onClick = { onSelect(value) }, enabled = enabled) {
                Text(label, style = StarTheme.typography.caption)
            }
        }
    }
}

/** 开关 + 文字标签。 */
@Composable
internal fun ToggleRow(
    label: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        AppSwitch(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Spacer(Modifier.width(StarTheme.spacing.sm))
        Text(label, style = StarTheme.typography.caption)
    }
}

internal val hasTableSpace: Boolean
    @Composable get() {
        val window = LocalAppWindowSize.current
        val sidebar = if (window.isExpanded) StarTheme.layout.sidebarWidth else 0.dp
        return window.width - sidebar - adaptiveContentHorizontalPadding * 2 >= 760.dp
    }

@Composable
internal fun TableRow(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        content = content,
    )
}

@Composable
internal fun RowScope.TableCell(value: String, weight: Float, header: Boolean, detail: String? = null) {
    Column(Modifier.weight(weight), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(value, style = if (header) StarTheme.typography.labelStrong else StarTheme.typography.label)
        if (!detail.isNullOrEmpty()) Hint(detail)
    }
}

/** 列表行：标题 + 可选副标题/细节 + 右侧动作按钮。 */
@Composable
internal fun ListRow(
    title: String,
    subtitle: String? = null,
    detail: String? = null,
    leading: (@Composable () -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                horizontal = StarTheme.spacing.lg,
                vertical = StarTheme.spacing.md,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
    ) {
        leading?.invoke()
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = title,
                style = StarTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            subtitle?.let {
                Text(
                    text = it,
                    style = StarTheme.typography.caption,
                    color = secondaryText,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            detail?.let {
                Text(
                    text = it,
                    style = StarTheme.typography.caption,
                    color = secondaryText,
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xs),
            content = actions,
        )
    }
}

/** 卡片内的分区小标题。 / Sub-heading inside a card. */
@Composable
internal fun CardHeading(text: String) {
    Text(text, style = StarTheme.typography.labelStrong)
}

/** 说明文字。 / Explanatory caption. */
@Composable
internal fun Hint(text: String, isError: Boolean = false) {
    Text(
        text = text,
        style = StarTheme.typography.caption,
        color = if (isError) StarTheme.colors.error else secondaryText,
    )
}
