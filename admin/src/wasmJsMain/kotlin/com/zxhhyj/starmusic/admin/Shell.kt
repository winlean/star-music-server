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
import androidx.compose.ui.unit.dp
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_security
import com.zxhhyj.starmusic.admin.resources.ic_material_format_list_bulleted
import com.zxhhyj.starmusic.admin.resources.ic_material_label
import com.zxhhyj.starmusic.admin.resources.ic_material_person
import com.zxhhyj.starmusic.admin.resources.ic_material_search
import com.zxhhyj.starmusic.admin.resources.ic_material_translate
import com.zxhhyj.ui.basic.AppCenterTopBar
import com.zxhhyj.ui.basic.HorizontalNavigationBar
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.NavigationItem
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.LocalStarTopBarScrollBehavior
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.rememberStarTopBarScrollBehavior
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.LocalContentColor
import com.zxhhyj.ui.theme.StarTheme
import org.jetbrains.compose.resources.vectorResource

/** 后台页面；顺序即侧栏与底部导航的顺序。 / The console pages, in navigation order. */
enum class AdminScreen {
    Overview,
    Security,
    Users,
    Plans,
    Content,
    Announcements,
    Audit,
    Admins,
}

@Composable
internal fun AdminScreen.label(strings: AdminStrings): String = when (this) {
    AdminScreen.Overview -> strings.navOverview
    AdminScreen.Security -> strings.navSecurity
    AdminScreen.Users -> strings.navUsers
    AdminScreen.Plans -> strings.navPlans
    AdminScreen.Content -> strings.navContent
    AdminScreen.Announcements -> strings.navAnnouncements
    AdminScreen.Audit -> strings.navAudit
    AdminScreen.Admins -> strings.navAdmins
}

@Composable
internal fun AdminScreen.icon(): ImageVector = when (this) {
    AdminScreen.Security -> vectorResource(Res.drawable.ic_security)
    AdminScreen.Overview -> vectorResource(Res.drawable.ic_material_format_list_bulleted)
    AdminScreen.Users -> vectorResource(Res.drawable.ic_material_person)
    AdminScreen.Plans -> vectorResource(Res.drawable.ic_material_label)
    AdminScreen.Content -> vectorResource(Res.drawable.ic_material_search)
    AdminScreen.Announcements -> vectorResource(Res.drawable.ic_material_label)
    AdminScreen.Audit -> vectorResource(Res.drawable.ic_material_format_list_bulleted)
    AdminScreen.Admins -> vectorResource(Res.drawable.ic_material_person)
}

/**
 * 后台外壳：宽屏用常驻侧栏，窄屏收起侧栏、把同一组入口放到标题栏下方与底部导航。
 *
 * [screens] 由调用方按角色过滤（viewer/admin 看不到"管理员"）。
 */
@Composable
fun AdminShell(
    screen: AdminScreen,
    screens: List<AdminScreen>,
    onScreenChange: (AdminScreen) -> Unit,
    email: String,
    role: String,
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
    onAccount: () -> Unit,
    onSignOut: () -> Unit,
    content: @Composable () -> Unit,
) {
    // 固定标题栏也要有稳定的高度状态，否则每次重组都会新建一份（`compositionLocalOf` 的默认值不缓存）。
    // A fixed bar still needs a stable height state: the composition-local default is not cached.
    val topBarScrollBehavior = rememberStarTopBarScrollBehavior()
    CompositionLocalProvider(LocalStarTopBarScrollBehavior provides topBarScrollBehavior) {
        AdminShellLayout(
            screen = screen,
            screens = screens,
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
    if (LocalAppWindowSize.current.isCompact) {
        Column(Modifier.fillMaxSize()) {
            AppCenterTopBar(
                title = { Text(screen.label(strings)) },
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
                        selected = entry == screen,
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
                onScreenChange = onScreenChange,
                email = email,
                role = role,
                language = language,
                onLanguageChange = onLanguageChange,
                onAccount = onAccount,
                onSignOut = onSignOut,
            )
            Column(Modifier.weight(1f).fillMaxHeight()) {
                AppCenterTopBar(title = { Text(screen.label(strings)) })
                Box(Modifier.weight(1f)) { content() }
            }
        }
    }
}

@Composable
private fun AdminSidebar(
    screen: AdminScreen,
    screens: List<AdminScreen>,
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
                    selected = entry == screen,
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
                text = email,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = StarTheme.spacing.md, vertical = StarTheme.spacing.sm),
                style = StarTheme.typography.micro,
                color = StarTheme.colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = roleLabel(role),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = StarTheme.spacing.md),
                style = StarTheme.typography.micro,
                color = StarTheme.colors.outline,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            SidebarAction(strings.accountTitle, onAccount)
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
    leading: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(StarTheme.sizes.sidebarItemHeight)
            .clip(StarTheme.shapes.navigationItem)
            .selectable(selected = false, role = Role.Button, onClick = onClick)
            .padding(horizontal = StarTheme.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // 固定留出图标位，带图标和不带图标的动作文字才能对齐。
        Box(Modifier.size(StarTheme.sizes.navigationIcon)) { leading?.invoke() }
        Spacer(Modifier.width(StarTheme.spacing.md))
        Text(
            text = label,
            color = StarTheme.colors.onSurface,
            style = StarTheme.typography.bodySmall,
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
