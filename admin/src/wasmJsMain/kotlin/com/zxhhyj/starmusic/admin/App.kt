package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.zxhhyj.ui.basic.CircularProgressIndicator
import com.zxhhyj.ui.theme.AppWindowSize
import com.zxhhyj.ui.theme.LocalAppWindowSize
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.starDarkColorScheme
import com.zxhhyj.ui.theme.starLightColorScheme
import com.zxhhyj.ui.theme.starTextStyles
import kotlinx.coroutines.launch

/**
 * 后台根组合。
 *
 * 三层与播放器一致：`StarTheme`（配色/排版/圆角）→ 窗口尺寸档位（自适应外壳）→ 会话状态。
 * 深浅色跟随系统（`prefers-color-scheme`），和用户在播放器里看到的是同一套颜色；
 * 后台不再强制深色，也不再自己维护一份 Material 3 配色。
 */
@Composable
fun App(fontFamily: FontFamily?) {
    val dark = isSystemInDarkTheme()
    val language = rememberAdminLanguage()
    val changeLanguage: (AdminLanguage) -> Unit = { selected ->
        language.value = selected
        setAdminLanguage(selected)
    }

    StarTheme(
        colorScheme = if (dark) starDarkColorScheme() else starLightColorScheme(),
        typography = starTextStyles(fontFamily),
    ) {
        CompositionLocalProvider(LocalAdminStrings provides language.value.strings) {
            BoxWithConstraints(
                Modifier.fillMaxSize().background(StarTheme.colors.background),
            ) {
                val windowSize = remember(maxWidth, maxHeight) {
                    AppWindowSize(width = maxWidth, height = maxHeight)
                }
                CompositionLocalProvider(LocalAppWindowSize provides windowSize) {
                    AdminSession(
                        language = language.value,
                        onLanguageChange = changeLanguage,
                    )
                }
            }
        }
    }
}

@Composable
private fun AdminSession(
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
) {
    var api by remember { mutableStateOf<AdminApi?>(null) }
    var restoring by remember { mutableStateOf(true) }
    var screen by remember { mutableStateOf(AdminScreen.Overview) }
    var shortcut by remember { mutableStateOf<OverviewLink?>(null) }
    var showAccount by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // 任何接口返回 401（令牌过期/被吊销/账号禁用）都回到登录页。
    val clearSession: () -> Unit = {
        AdminSessionStore.clear()
        api = null
        screen = AdminScreen.Overview
        showAccount = false
    }

    LaunchedEffect(Unit) {
        val stored = AdminSessionStore.load()
        if (stored != null) {
            val restored = AdminApi(stored.baseUrl, stored.token, stored.expiresAt)
            restored.onUnauthorized = clearSession
            runSuspendCatching { restored.me() }
                .onSuccess { api = restored }
                .onFailure { restored.clearLocalSession() }
        }
        restoring = false
    }

    if (restoring) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(Modifier.size(32.dp))
        }
        return
    }

    val current = api
    if (current == null) {
        LoginScreen(
            language = language,
            onLanguageChange = onLanguageChange,
            onLoggedIn = { created ->
                created.onUnauthorized = clearSession
                api = created
                screen = AdminScreen.Overview
                showAccount = false
            },
        )
        return
    }

    LaunchedEffect(current.canManageAdmins) {
        if (!current.canManageAdmins && screen == AdminScreen.Admins) screen = AdminScreen.Users
    }

    val visibleScreens = AdminScreen.entries.filter {
        it != AdminScreen.Admins || current.canManageAdmins
    }
    val effectiveScreen = if (screen in visibleScreens) screen else AdminScreen.Users

    AdminShell(
        screen = effectiveScreen.takeUnless { showAccount },
        screens = visibleScreens,
        onScreenChange = { selected ->
            if (selected in visibleScreens) {
                shortcut = null
                screen = selected
                showAccount = false
            }
        },
        email = current.email.ifBlank { "-" },
        role = current.role,
        language = language,
        onLanguageChange = onLanguageChange,
        onAccount = { showAccount = true },
        onSignOut = {
            val leaving = current
            scope.launch {
                leaving.logout()
                api = null
                screen = AdminScreen.Overview
                showAccount = false
            }
        },
    ) {
        if (showAccount) {
            AccountScreen(api = current, onBack = { showAccount = false })
        } else {
            when (effectiveScreen) {
                AdminScreen.Overview -> OverviewScreen(current) { link ->
                    shortcut = link
                    screen = link.screen
                }
                AdminScreen.Users -> UsersScreen(current, expiring = shortcut == OverviewLink.Expiring)
                AdminScreen.Plans -> PlansScreen(current)
                AdminScreen.Content -> ContentScreen(current, openPlays = shortcut == OverviewLink.Plays)
                AdminScreen.Announcements -> AnnouncementsScreen(current)
                AdminScreen.Maintenance -> MaintenanceScreen(current, shortcut)
                AdminScreen.Security -> SecurityScreen(current)
                AdminScreen.Admins -> AdminsScreen(current)
            }
        }
    }
}
