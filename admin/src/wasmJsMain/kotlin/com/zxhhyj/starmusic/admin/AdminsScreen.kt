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
import com.zxhhyj.music.protocol.admin.AdminAccountDto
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

/** 管理员账号管理（仅 owner 可见）。 */
@Composable
fun AdminsScreen(api: AdminApi) {
    val strings = LocalAdminStrings.current
    var admins by remember { mutableStateOf<List<AdminAccountDto>>(emptyList()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var showCreate by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    suspend fun reload() {
        error = null
        runSuspendCatching { api.admins() }
            .onSuccess {
                admins = it.admins
                loaded = true
            }
            .onFailure { error = it.message ?: strings.loadFailed }
    }

    LaunchedEffect(Unit) { reload() }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = adaptiveContentHorizontalPadding,
                    vertical = StarTheme.spacing.md,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
        ) {
            Spacer(Modifier.weight(1f))
            Button(onClick = { showCreate = !showCreate }) {
                Text(
                    if (showCreate) strings.collapseAction else strings.newAdminTitle,
                    style = StarTheme.typography.caption,
                )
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
            if (showCreate) {
                NewAdminSection(
                    api = api,
                    busy = busy,
                    onBusyChange = { busy = it },
                    onError = { error = it },
                    onCreated = {
                        showCreate = false
                        notice = null
                        scope.launch { reload() }
                    },
                )
                Spacer(Modifier.height(StarTheme.spacing.lg))
            }

            AdminRowsSection(strings.adminsTitle) {
                if (!loaded && error == null) {
                    ItemTint { Text(strings.loading) }
                } else if (admins.isEmpty()) {
                    ItemTint { Text(strings.noAdmins) }
                }
                admins.forEachIndexed { index, admin ->
                    ListRow(
                        title = admin.email,
                        subtitle = admin.id,
                        detail = buildString {
                            append(roleLabel(admin.role))
                            append(" · ")
                            append(if (admin.disabled) strings.statusDisabled else strings.statusActive)
                            append(" · ")
                            append(strings.fieldTotp).append(": ")
                            append(if (admin.totpEnabled) strings.enabledLabel else strings.disabledLabel)
                        },
                        actions = {
                            TextButton(
                                enabled = !busy,
                                onClick = {
                                    selectedId = admin.id
                                    error = null
                                    notice = null
                                },
                            ) { Text(strings.editAction, style = StarTheme.typography.caption) }
                        },
                    )
                    if (index != admins.lastIndex) ItemDivider()
                }
            }

            admins.firstOrNull { it.id == selectedId }?.let { selected ->
                Spacer(Modifier.height(StarTheme.spacing.md))
                AdminDetailSection(
                    api = api,
                    admin = selected,
                    onUpdated = { updated ->
                        admins = admins.map { if (it.id == updated.id) updated else it }
                    },
                    onDeleted = {
                        selectedId = null
                        scope.launch { reload() }
                    },
                    onError = { error = it },
                    onNotice = { notice = it },
                )
            }

            Spacer(Modifier.height(StarTheme.spacing.xl))
        }
    }
}

@Composable
private fun NewAdminSection(
    api: AdminApi,
    busy: Boolean,
    onBusyChange: (Boolean) -> Unit,
    onError: (String?) -> Unit,
    onCreated: () -> Unit,
) {
    val strings = LocalAdminStrings.current
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(ROLE_ADMIN) }
    var localError by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    AdminSection(strings.newAdminTitle) {
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            LabeledField(strings.fieldEmail, email, { email = it }, Modifier.width(240.dp))
            LabeledField(strings.passwordLabel, password, { password = it }, Modifier.width(200.dp), isSecret = true)
            ChoiceChips(
                options = listOf(
                    ROLE_ADMIN to strings.roleAdmin,
                    ROLE_VIEWER to strings.roleViewer,
                    ROLE_OWNER to strings.roleOwner,
                ),
                selected = role,
                onSelect = { role = it },
            )
            Button(
                enabled = !busy && email.isNotBlank() && password.isNotBlank(),
                onClick = {
                    onBusyChange(true)
                    localError = null
                    onError(null)
                    scope.launch {
                        runSuspendCatching { api.createAdmin(email.trim(), password, role) }
                            .onSuccess {
                                email = ""
                                password = ""
                                role = ROLE_ADMIN
                                onCreated()
                            }
                            .onFailure {
                                localError = it.message
                                onError(it.message)
                            }
                        onBusyChange(false)
                    }
                },
            ) { Text(strings.createAdminAction, style = StarTheme.typography.caption) }
        }
        localError?.let { Hint(it, isError = true) }
    }
}

@Composable
private fun AdminDetailSection(
    api: AdminApi,
    admin: AdminAccountDto,
    onUpdated: (AdminAccountDto) -> Unit,
    onDeleted: () -> Unit,
    onError: (String?) -> Unit,
    onNotice: (String?) -> Unit,
) {
    val strings = LocalAdminStrings.current
    var role by remember(admin) { mutableStateOf(admin.role) }
    var newPassword by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun fail(e: Throwable) {
        error = e.message ?: strings.loadFailed
        onError(error)
    }

    AdminSection(strings.adminDetailTitle) {
        InfoLine(strings.fieldId, admin.id)
        InfoLine(strings.fieldEmail, admin.email)
        InfoLine(strings.fieldRole, roleLabel(admin.role))
        InfoLine(
            strings.fieldStatus,
            if (admin.disabled) strings.statusDisabled else strings.statusActive,
        )
        InfoLine(
            strings.fieldTotp,
            if (admin.totpEnabled) strings.enabledLabel else strings.disabledLabel,
        )
        InfoLine(strings.fieldCreatedAt, formatMillis(admin.createdAt))

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            ChoiceChips(
                options = listOf(
                    ROLE_OWNER to strings.roleOwner,
                    ROLE_ADMIN to strings.roleAdmin,
                    ROLE_VIEWER to strings.roleViewer,
                ),
                selected = role,
                onSelect = { role = it },
                enabled = api.canWrite,
            )
            Button(
                enabled = !busy && api.canWrite && role != admin.role,
                onClick = {
                    busy = true
                    error = null
                    notice = null
                    scope.launch {
                        runSuspendCatching { api.updateAdmin(admin.id, role, null) }
                            .onSuccess(onUpdated)
                            .onFailure { fail(it) }
                        busy = false
                    }
                },
            ) { Text(strings.saveAction, style = StarTheme.typography.caption) }
            Button(
                enabled = !busy && api.canWrite,
                colors = if (!admin.disabled) {
                    ButtonDefaults.buttonColors(backgroundColor = StarTheme.colors.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                onClick = {
                    busy = true
                    error = null
                    notice = null
                    scope.launch {
                        runSuspendCatching { api.updateAdmin(admin.id, null, !admin.disabled) }
                            .onSuccess(onUpdated)
                            .onFailure { fail(it) }
                        busy = false
                    }
                },
            ) {
                Text(
                    if (admin.disabled) strings.enableAccountAction else strings.disableAccountAction,
                    style = StarTheme.typography.caption,
                )
            }
            TextButton(
                enabled = !busy && api.canWrite,
                colors = ButtonDefaults.textButtonColors(contentColor = StarTheme.colors.error),
                onClick = {
                    busy = true
                    error = null
                    notice = null
                    scope.launch {
                        runSuspendCatching { api.deleteAdmin(admin.id) }
                            .onSuccess { onDeleted() }
                            .onFailure { fail(it) }
                        busy = false
                    }
                },
            ) { Text(strings.deleteAdminAction, style = StarTheme.typography.caption) }
        }

        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
            verticalAlignment = Alignment.Bottom,
        ) {
            LabeledField(
                label = strings.newPasswordLabel,
                value = newPassword,
                onValueChange = { newPassword = it },
                modifier = Modifier.width(240.dp),
                isSecret = true,
            )
            Button(
                enabled = !busy && api.canWrite && newPassword.isNotBlank(),
                onClick = {
                    busy = true
                    error = null
                    notice = null
                    scope.launch {
                        runSuspendCatching { api.resetAdminPassword(admin.id, newPassword) }
                            .onSuccess {
                                newPassword = ""
                                notice = strings.resetPasswordDone
                                onNotice(notice)
                            }
                            .onFailure { fail(it) }
                        busy = false
                    }
                },
            ) { Text(strings.resetPasswordAction, style = StarTheme.typography.caption) }
        }

        // 统一使用顶部横幅展示结果与错误，避免底部再重复渲染一遍。
    }
}
