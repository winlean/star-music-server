package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.zxhhyj.ui.basic.AppSwitch
import com.zxhhyj.ui.basic.AppTextField
import com.zxhhyj.ui.basic.AppTab
import com.zxhhyj.ui.basic.RoundColumn
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding

/**
 * 分组标题 + 一张圆角卡片，卡片内是纵向排布的字段。
 * 与播放器的设置页同一套结构：标题用说明色，内容放在 `RoundColumn` 里。
 */
@Composable
internal fun AdminSection(
    title: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            text = title,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = adaptiveContentHorizontalPadding)
                .padding(top = StarTheme.spacing.lg, bottom = StarTheme.spacing.sm),
            color = StarTheme.colors.onSurfaceVariant,
            style = StarTheme.typography.caption,
        )
        RoundColumn {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        horizontal = StarTheme.spacing.lg,
                        vertical = StarTheme.spacing.md,
                    ),
                verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
                content = content,
            )
        }
    }
}

/** 分组标题 + 一张圆角卡片，卡片内是自带内边距的整行（`Item` 等）。 */
@Composable
internal fun AdminRowsSection(
    title: String?,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        if (title != null) {
            Text(
                text = title,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = adaptiveContentHorizontalPadding)
                    .padding(top = StarTheme.spacing.lg, bottom = StarTheme.spacing.sm),
                color = StarTheme.colors.onSurfaceVariant,
                style = StarTheme.typography.caption,
            )
        }
        RoundColumn {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

/** 标签在输入框上方；设计系统的 [AppTextField] 只画输入区。 */
@Composable
internal fun LabeledField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    isSecret: Boolean = false,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xs),
    ) {
        Text(
            text = label,
            style = StarTheme.typography.caption,
            color = StarTheme.colors.onSurfaceVariant,
        )
        AppTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            visualTransformation = if (isSecret) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            placeholder = hint?.let { text ->
                {
                    Text(
                        text = text,
                        style = StarTheme.typography.body,
                        color = StarTheme.colors.onSurfaceVariant,
                    )
                }
            },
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

/** 详情里的「标签 : 值」一行，值用等宽字体，方便对齐 ID 和时间。 */
@Composable
internal fun InfoLine(label: String, value: String, labelWidth: Dp = 96.dp) {
    Row(Modifier.fillMaxWidth().padding(vertical = StarTheme.spacing.xxs)) {
        Text(
            text = label,
            style = StarTheme.typography.caption,
            color = StarTheme.colors.onSurfaceVariant,
            modifier = Modifier.width(labelWidth),
        )
        Text(
            text = value,
            style = StarTheme.typography.caption,
            fontFamily = FontFamily.Monospace,
        )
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
            color = StarTheme.colors.onSurfaceVariant,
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

/** 芯片式单选行，用于状态/套餐/角色等少量枚举值。 */
@Composable
internal fun ChoiceChips(
    options: List<Pair<String, String>>,
    selected: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { (value, label) ->
            AppTab(
                selected = value == selected,
                onClick = { onSelect(value) },
                enabled = enabled,
            ) {
                Text(text = label, style = StarTheme.typography.caption, maxLines = 1)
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

/** 列表行：标题 + 可选副标题/细节 + 右侧动作按钮。 */
@Composable
internal fun ListRow(
    title: String,
    subtitle: String? = null,
    detail: String? = null,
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
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = StarTheme.typography.label,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            )
            subtitle?.let {
                Text(
                    text = it,
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
            detail?.let {
                Text(
                    text = it,
                    style = StarTheme.typography.micro,
                    color = StarTheme.colors.outline,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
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
        style = StarTheme.typography.micro,
        color = if (isError) StarTheme.colors.error else StarTheme.colors.onSurfaceVariant,
    )
}
