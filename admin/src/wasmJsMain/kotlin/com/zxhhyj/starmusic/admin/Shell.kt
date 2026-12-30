package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.zxhhyj.starmusic.admin.resources.*
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.IconButton
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import org.jetbrains.compose.resources.DrawableResource
import org.jetbrains.compose.resources.vectorResource

enum class AdminScreen(val icon: DrawableResource, val label: (AdminStrings) -> String) {
    Overview(Res.drawable.ic_dashboard, { it.navOverview }),
    Users(Res.drawable.ic_material_person, { it.navUsers }),
    Plans(Res.drawable.ic_material_label, { it.navPlans }),
    Content(Res.drawable.ic_material_library_music, { it.navContent }),
    Announcements(Res.drawable.ic_campaign, { it.navAnnouncements }),
    Maintenance(Res.drawable.ic_material_miscellaneous_services, { it.opsTitle }),
    Security(Res.drawable.ic_security, { it.navSecurity }),
    Admins(Res.drawable.ic_shield, { it.navAdmins }),
}

private val LocalOpenMenu = compositionLocalOf<(() -> Unit)?> { null }

@Composable
fun AdminShell(
    screen: AdminScreen?,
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
    val wide = LocalAppWindowSize.current.isExpanded
    var menuOpen by remember(wide) { mutableStateOf(false) }
    val sidebar: @Composable () -> Unit = {
        AdminSidebar(
            screen, screens, email, role, language,
            onScreenChange = { menuOpen = false; onScreenChange(it) },
            onAccount = { menuOpen = false; onAccount() },
            onSignOut = { menuOpen = false; onSignOut() },
            onLanguageChange = onLanguageChange,
            onClose = if (wide) null else ({ menuOpen = false }),
        )
    }

    // 保持内容在同一个组合位置，跨断点调整窗口时不丢筛选和编辑状态。
    Row(Modifier.fillMaxSize()) {
        if (wide) sidebar()
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.widthIn(max = StarTheme.layout.contentMaxWidth).fillMaxSize()) {
                val openMenu: (() -> Unit)? = if (wide) null else ({ menuOpen = true })
                CompositionLocalProvider(LocalOpenMenu provides openMenu, content = content)
            }
        }
    }
    if (menuOpen) {
        Dialog(
            onDismissRequest = { menuOpen = false },
            properties = DialogProperties(usePlatformDefaultWidth = false),
        ) {
            Row(Modifier.fillMaxSize()) {
                sidebar()
                Spacer(Modifier.weight(1f).fillMaxHeight().clickable { menuOpen = false })
            }
        }
    }
}

@Composable
internal fun Brand() {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(
            vectorResource(Res.drawable.ic_app_logo), null,
            Modifier.size(StarTheme.sizes.brand).clip(StarTheme.shapes.brand),
            tint = Color.Unspecified,
        )
        Spacer(Modifier.width(StarTheme.spacing.md))
        Column {
            Text(LocalAdminStrings.current.appName, style = StarTheme.typography.brand)
            Text(LocalAdminStrings.current.appSubtitle, style = StarTheme.typography.micro, color = secondaryText)
        }
    }
}

@Composable
private fun AdminSidebar(
    screen: AdminScreen?,
    screens: List<AdminScreen>,
    email: String,
    role: String,
    language: AdminLanguage,
    onScreenChange: (AdminScreen) -> Unit,
    onLanguageChange: (AdminLanguage) -> Unit,
    onAccount: () -> Unit,
    onSignOut: () -> Unit,
    onClose: (() -> Unit)?,
) {
    val strings = LocalAdminStrings.current
    val colors = StarTheme.colors
    Column(
        Modifier.width(StarTheme.layout.sidebarWidth).fillMaxHeight().background(colors.surface)
            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Brand()
            Spacer(Modifier.weight(1f))
            if (onClose != null) IconButton(onClick = onClose) {
                AdminIcon(Res.drawable.ic_material_clear, strings.closeAction)
            }
        }
        Spacer(Modifier.height(24.dp))
        screens.forEach { entry ->
            if (entry == AdminScreen.Users || entry == AdminScreen.Maintenance) {
                Text(
                    if (entry == AdminScreen.Users) strings.operationsGroup else strings.systemGroup,
                    modifier = Modifier.padding(start = 12.dp, top = 22.dp, bottom = 8.dp),
                    color = secondaryText,
                    style = StarTheme.typography.labelStrong,
                )
            }
            val selected = entry == screen
            Row(
                modifier = Modifier.fillMaxWidth().height(StarTheme.sizes.sidebarItemHeight)
                    .clip(StarTheme.shapes.navigationItem)
                    .background(if (selected) colors.selectedContainer else Color.Transparent)
                    .selectable(selected, role = Role.Tab) { onScreenChange(entry) }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                AdminIcon(entry.icon, tint = if (selected) accentText else secondaryText)
                Text(
                    entry.label(strings),
                    style = StarTheme.typography.bodySmall.copy(fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal),
                    color = if (selected) accentText else colors.onSurface,
                )
            }
            Spacer(Modifier.height(2.dp))
        }
        Spacer(Modifier.height(24.dp))
        Spacer(Modifier.weight(1f))
        DividerLine()
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().clip(StarTheme.shapes.navigationItem)
                .background(if (screen == null) colors.selectedContainer else Color.Transparent)
                .clickable(role = Role.Button, onClickLabel = strings.accountTitle, onClick = onAccount)
                .padding(horizontal = 6.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            InitialAvatar(email)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text("${strings.accountAction} · ${roleLabel(role)}", style = StarTheme.typography.labelStrong)
                Text(email, style = StarTheme.typography.caption, color = secondaryText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            AdminIcon(Res.drawable.ic_material_keyboard_arrow_right, strings.accountTitle, tint = secondaryText)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            LanguageAction(language, onLanguageChange)
            TextButton(onClick = onSignOut) {
                AdminIcon(Res.drawable.ic_logout, tint = secondaryText)
                Spacer(Modifier.width(6.dp))
                Text(strings.signOut, style = StarTheme.typography.caption, color = secondaryText)
            }
        }
    }
}

@Composable
internal fun LanguageAction(language: AdminLanguage, onLanguageChange: (AdminLanguage) -> Unit) {
    TextButton(onClick = { onLanguageChange(language.opposite) }) {
        AdminIcon(Res.drawable.ic_material_translate, LocalAdminStrings.current.switchLanguageDescription, secondaryText)
        Spacer(Modifier.width(6.dp))
        Text(language.toggleLabel, style = StarTheme.typography.caption, color = secondaryText)
    }
}

@Composable
internal fun PageHeader(
    title: String,
    busy: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val strings = LocalAdminStrings.current
    val compact = LocalAppWindowSize.current.isCompact
    val menu = LocalOpenMenu.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = adaptiveContentHorizontalPadding)
            .padding(top = if (compact) 10.dp else 26.dp, bottom = if (compact) 12.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (menu != null) IconButton(onClick = menu) {
            AdminIcon(Res.drawable.ic_menu, strings.openMenu)
        }
        Text(
            title, Modifier.weight(1f).semantics { heading() },
            style = if (compact) StarTheme.typography.pageTitleCompact.copy(fontWeight = FontWeight.SemiBold)
                else StarTheme.typography.pageTitle,
        )
        if (onRefresh != null) {
            if (compact) {
                IconButton(onClick = onRefresh, enabled = !busy) {
                    AdminIcon(Res.drawable.ic_material_refresh, strings.refreshAction, if (busy) secondaryText else accentText)
                }
            } else {
                TextButton(onClick = onRefresh, enabled = !busy) {
                    AdminIcon(Res.drawable.ic_material_refresh)
                    Spacer(Modifier.width(6.dp))
                    Text(if (busy) strings.loading else strings.refreshAction, style = StarTheme.typography.label)
                }
            }
        }
        actions()
    }
}
