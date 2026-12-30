package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_format_list_bulleted
import com.zxhhyj.starmusic.admin.resources.ic_material_label
import com.zxhhyj.starmusic.admin.resources.ic_material_person
import com.zxhhyj.starmusic.admin.resources.ic_material_search
import com.zxhhyj.starmusic.admin.resources.ic_material_translate
import com.zxhhyj.starmusic.admin.resources.ic_security
import com.zxhhyj.ui.basic.AppCenterTopBar
import com.zxhhyj.ui.basic.HorizontalNavigationBar
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.LocalStarTopBarScrollBehavior
import com.zxhhyj.ui.basic.NavigationItem
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.rememberStarTopBarScrollBehavior
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.LocalContentColor
import com.zxhhyj.ui.theme.StarTheme
import org.jetbrains.compose.resources.vectorResource

/**
 * 精简后的 6 个一级页面：
 * - 公告与邮件模板收口进「内容」子标签
 * - 审计日志收口进「安全中心」子标签
 * 窄屏底部导航不再拥挤，信息层次更清晰。
 */
enum class AdminScreen {
    Overview,
    Users,
    Plans,
    Content,
    Security,
    Admins,
}

@Composable
internal fun AdminScreen.label(strings: AdminStrings): String = when (this) {
    AdminScreen.Overview -> strings.navOverview
    AdminScreen.Users -> strings.navUsers
    AdminScreen.Plans -> strings.navPlans
    AdminScreen.Content -> strings.navContent
    AdminScreen.Security -> strings.navSecurity
    AdminScreen.Admins -> strings.navAdmins
}

@Composable
internal fun AdminScreen.icon(): ImageVector = when (this) {
    AdminScreen.Overview -> vectorResource(Res.drawable.ic_material_format_list_bulleted)
    AdminScreen.Users -> vectorResource(Res.drawable.ic_material_person)
    AdminScreen.Plans -> vectorResource(Res.drawable.ic_material_label)
    AdminScreen.Content -> vectorResource(Res.drawable.ic_material_search)
    AdminScreen.Security -> vectorResource(Res.drawable.ic_security)
    AdminScreen.Admins -> vectorResource(Res.drawable.ic_material_person)
}

@Composable
fun AdminShell(
    screen: AdminScreen,
    screens: List<AdminScreen>,
    accountSelected: Boolean = false,
    onScreenChange: (AdminScreen) -> Unit,
    email: String,
    role: String,
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
    onAccount: () -> Unit,
    onSignOut: () -> Unit,
    content: @Composable () -> Unit,
) {
    val topBarScrollBehavior = rememberStarTopBarScrollBehavior()
    CompositionLocalProvider(LocalStarTopBarScrollBehavior provides topBarScrollBehavior) {
        AdminShellLayout(
            screen = screen,
            screens = screens,
            accountSelected = accountSelected,
            onScreenChange = onScreenChange,
            email = email,
            role = role,
            language = language,
            onLanguageChange = onLanguageChange,
            onAccount = onAccount,
            onSignOut = onSignOut,
            content = content,
        )
    }
}

@Composable
private fun AdminShellLayout(
    screen: AdminScreen,
    screens: List<AdminScreen>,
    accountSelected: Boolean,
    onScreenChange: (AdminScreen) -> Unit,
    email: String,
    role: String,
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
    onAccount: () -> Unit,
    onSignOut: () -> Unit,
    content: @Composable () -> Unit,
) {
    val strings = LocalAdminStrings.current
    val currentTitle = if (accountSelected) strings.accountTitle else screen.label(strings)
    if (LocalAppWindowSize.current.isCompact) {
        Column(Modifier.fillMaxSize()) {
            AppCenterTopBar(
                title = { Text(currentTitle) },
                trailingActions = {
                    TextButton(onClick = onAccount) {
                        Text(strings.accountAction, style = StarTheme.typography.caption)
                    }
                    LanguageAction(language, onLanguageChange)
                    TextButton(onClick = onSignOut) {
                        Text(strings.signOut, style = StarTheme.typography.caption)
                    }
                },
            )
            Box(Modifier.weight(1f)) { content() }
            HorizontalNavigationBar {
                screens.forEach { entry ->
                    NavigationItem(
                        selected = !accountSelected && entry == screen,
                        onClick = { onScreenChange(entry) },
                        icon = {
                            Icon(
                                imageVector = entry.icon(),
                                contentDescription = null,
                                tint = LocalContentColor.current,
                                modifier = Modifier.size(StarTheme.sizes.navigationIcon),
                            )
                        },
                        label = { Text(entry.label(strings)) },
                    )
                }
            }
        }
    } else {
        Row(Modifier.fillMaxSize()) {
            AdminSidebar(
                screen = screen,
                screens = screens,
                accountSelected = accountSelected,
                onScreenChange = onScreenChange,
                email = email,
                role = role,
                language = language,
                onLanguageChange = onLanguageChange,
                onAccount = onAccount,
                onSignOut = onSignOut,
            )
            Column(Modifier.weight(1f).fillMaxHeight()) {
                AppCenterTopBar(title = { Text(currentTitle) })
                Box(Modifier.weight(1f)) { content() }
            }
        }
    }
}

@Composable
private fun AdminSidebar(
    screen: AdminScreen,
    screens: List<AdminScreen>,
    accountSelected: Boolean,
    onScreenChange: (AdminScreen) -> Unit,
    email: String,
    role: String,
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
    onAccount: () -> Unit,
    onSignOut: () -> Unit,
) {
    val strings = LocalAdminStrings.current
    Column(
        modifier = Modifier
            .width(StarTheme.layout.sidebarWidth)
            .fillMaxHeight()
            .background(StarTheme.colors.surface)
            .padding(vertical = StarTheme.spacing.md),
    ) {
        Column(Modifier.padding(horizontal = StarTheme.spacing.lg)) {
            Text(
                text = strings.appName,
                style = StarTheme.typography.brand,
                color = StarTheme.colors.primary,
            )
            Text(
                text = strings.appSubtitle,
                style = StarTheme.typography.micro,
                color = StarTheme.colors.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(StarTheme.spacing.xl))
        Column(
            modifier = Modifier.padding(horizontal = StarTheme.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xxs),
        ) {
            screens.forEach { entry ->
                SidebarItem(
                    selected = !accountSelected && entry == screen,
                    icon = entry.icon(),
                    label = entry.label(strings),
                    onClick = { onScreenChange(entry) },
                )
            }
        }

        Spacer(Modifier.weight(1f))

        Column(
            modifier = Modifier.padding(horizontal = StarTheme.spacing.sm),
            verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.xxs),
        ) {
            Text(
                text = "$email · ${roleLabel(role)}",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = StarTheme.spacing.md, vertical = StarTheme.spacing.sm),
                style = StarTheme.typography.micro,
                color = StarTheme.colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            SidebarAction(strings.accountTitle, onAccount, selected = accountSelected)
            LanguageRow(language, onLanguageChange)
            SidebarAction(strings.signOut, onSignOut)
        }
    }
}

@Composable
private fun SidebarItem(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(StarTheme.sizes.sidebarItemHeight)
            .clip(StarTheme.shapes.navigationItem)
            .background(if (selected) StarTheme.colors.selectedContainer else StarTheme.colors.surface)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = StarTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) StarTheme.colors.primary else StarTheme.colors.onSurfaceVariant,
            modifier = Modifier.size(StarTheme.sizes.navigationIcon),
        )
        Spacer(Modifier.width(StarTheme.spacing.md))
        Text(
            text = label,
            color = if (selected) StarTheme.colors.primary else StarTheme.colors.onSurface,
            style = StarTheme.typography.bodySmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LanguageRow(language: AdminLanguage, onLanguageChange: (AdminLanguage) -> Unit) {
    SidebarAction(
        label = language.toggleLabel,
        onClick = { onLanguageChange(language.opposite) },
        leading = {
            Icon(
                imageVector = vectorResource(Res.drawable.ic_material_translate),
                contentDescription = null,
                tint = StarTheme.colors.onSurfaceVariant,
                modifier = Modifier.size(StarTheme.sizes.navigationIcon),
            )
        },
    )
}

@Composable
private fun SidebarAction(
    label: String,
    onClick: () -> Unit,
    selected: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(StarTheme.sizes.sidebarItemHeight)
            .clip(StarTheme.shapes.navigationItem)
            .background(if (selected) StarTheme.colors.selectedContainer else StarTheme.colors.surface)
            .selectable(selected = selected, role = Role.Button, onClick = onClick)
            .padding(horizontal = StarTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(StarTheme.sizes.navigationIcon)) { leading?.invoke() }
        Spacer(Modifier.width(StarTheme.spacing.md))
        Text(
            text = label,
            color = if (selected) StarTheme.colors.primary else StarTheme.colors.onSurface,
            style = StarTheme.typography.bodySmall.copy(
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun LanguageAction(language: AdminLanguage, onLanguageChange: (AdminLanguage) -> Unit) {
    TextButton(
        onClick = { onLanguageChange(language.opposite) },
    ) {
        Icon(
            imageVector = vectorResource(Res.drawable.ic_material_translate),
            contentDescription = null,
            tint = StarTheme.colors.primary,
            modifier = Modifier.size(StarTheme.sizes.icon),
        )
        Spacer(Modifier.width(StarTheme.spacing.xs))
        Text(language.toggleLabel, style = StarTheme.typography.caption)
    }
}
