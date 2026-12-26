package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.music.protocol.admin.AdminTotpSetupResponse
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.theme.StarTheme
import com.zxhhyj.ui.theme.adaptiveContentHorizontalPadding
import kotlinx.coroutines.launch

/** 当前登录管理员的账号安全：修改密码与 TOTP 两步验证。 */
@Composable
fun AccountScreen(api: AdminApi, onBack: () -> Unit) {
    val strings = LocalAdminStrings.current
    val scope = rememberCoroutineScope()
    var email by remember { mutableStateOf(api.email) }
    var role by remember { mutableStateOf(api.role) }
    var totpEnabled by remember { mutableStateOf(api.totpEnabled) }
    var currentPassword by remember { mutableStateOf("") }
    var newPassword by remember { mutableStateOf("") }
    var totpPassword by remember { mutableStateOf("") }
    var totpCode by remember { mutableStateOf("") }
    var setup by remember { mutableStateOf<AdminTotpSetupResponse?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    horizontal = adaptiveContentHorizontalPadding,
                    vertical = StarTheme.spacing.sm,
                ),
        ) {
            TextButton(onClick = onBack) {
                Text(strings.backAction, style = StarTheme.typography.caption)
            }
        }

        AdminSection(strings.accountTitle) {
            InfoLine(strings.fieldEmail, email)
            InfoLine(strings.fieldRole, roleLabel(role))
            InfoLine(
                strings.fieldTotp,
                if (totpEnabled) strings.enabledLabel else strings.disabledLabel,
            )
        }

        AdminSection(strings.changePasswordTitle) {
            LabeledField(
                label = strings.currentPasswordLabel,
                value = currentPassword,
                onValueChange = { currentPassword = it },
                isSecret = true,
            )
            LabeledField(
                label = strings.newPasswordLabel,
                value = newPassword,
                onValueChange = { newPassword = it },
                isSecret = true,
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
            ) {
                Button(
                    enabled = !busy && currentPassword.isNotBlank() && newPassword.isNotBlank(),
                    onClick = {
                        busy = true
                        error = null
                        notice = null
                        scope.launch {
                            runSuspendCatching { api.changePassword(currentPassword, newPassword) }
                                .onSuccess {
                                    email = it.email
                                    role = it.role
                                    totpEnabled = it.totpEnabled
                                    currentPassword = ""
                                    newPassword = ""
                                    notice = strings.passwordChanged
                                }
                                .onFailure { error = it.message }
                            busy = false
                        }
                    },
                ) { Text(strings.changePasswordAction, style = StarTheme.typography.caption) }
            }
        }

        AdminSection(strings.totpTitle) {
            if (totpEnabled) {
                Hint(strings.totpDisableHint)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                ) {
                    LabeledField(
                        label = strings.passwordLabel,
                        value = totpPassword,
                        onValueChange = { totpPassword = it },
                        modifier = Modifier.weight(1f),
                        isSecret = true,
                    )
                    Button(
                        enabled = !busy && totpPassword.isNotBlank(),
                        colors = ButtonDefaults.buttonColors(backgroundColor = StarTheme.colors.error),
                        onClick = {
                            busy = true
                            error = null
                            notice = null
                            scope.launch {
                                runSuspendCatching { api.totpDisable(totpPassword) }
                                    .onSuccess {
                                        totpPassword = ""
                                        totpEnabled = false
                                        setup = null
                                        notice = strings.disabledLabel
                                    }
                                    .onFailure { error = it.message }
                                busy = false
                            }
                        },
                    ) { Text(strings.totpDisableAction, style = StarTheme.typography.caption) }
                }
            } else {
                val pending = setup
                if (pending == null) {
                    Button(
                        enabled = !busy,
                        onClick = {
                            busy = true
                            error = null
                            notice = null
                            scope.launch {
                                runSuspendCatching { api.totpSetup() }
                                    .onSuccess { setup = it }
                                    .onFailure { error = it.message }
                                busy = false
                            }
                        },
                    ) { Text(strings.totpSetupAction, style = StarTheme.typography.caption) }
                } else {
                    InfoLine(strings.totpSecretLabel, pending.secret, labelWidth = 120.dp)
                    InfoLine(strings.totpUriLabel, pending.otpauthUri, labelWidth = 120.dp)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                    ) {
                        LabeledField(
                            label = strings.totpCodeLabel,
                            value = totpCode,
                            onValueChange = { totpCode = it.filter { c -> c.isDigit() } },
                            modifier = Modifier.weight(1f),
                        )
                        Button(
                            enabled = !busy && totpCode.isNotBlank(),
                            onClick = {
                                busy = true
                                error = null
                                notice = null
                                scope.launch {
                                    runSuspendCatching { api.totpEnable(pending.secret, totpCode) }
                                        .onSuccess {
                                            totpCode = ""
                                            totpEnabled = true
                                            setup = null
                                            notice = strings.enabledLabel
                                        }
                                        .onFailure { error = it.message }
                                    busy = false
                                }
                            },
                        ) { Text(strings.totpEnableAction, style = StarTheme.typography.caption) }
                    }
                }
            }
        }

        notice?.let {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = adaptiveContentHorizontalPadding)
                    .padding(vertical = StarTheme.spacing.sm),
            ) {
                Hint(it)
            }
        }
        error?.let {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = adaptiveContentHorizontalPadding)
                    .padding(vertical = StarTheme.spacing.sm),
            ) {
                Hint(it, isError = true)
            }
        }
        Spacer(Modifier.padding(bottom = StarTheme.spacing.xl))
    }
}
