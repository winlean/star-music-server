package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_translate
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.Card
import com.zxhhyj.ui.basic.CircularProgressIndicator
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.basic.item.ItemDivider
import com.zxhhyj.ui.theme.StarTheme
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource
import kotlin.coroutines.cancellation.CancellationException

/**
 * 登录页：优先展示 Passkey 一键登录，下方保留精简的邮箱/密码表单，
 * TOTP 与自定义 API 地址折叠进“高级选项”，避免首屏塞满 4 个输入框。
 */
@Composable
fun LoginScreen(
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
    onLoggedIn: (AdminApi) -> Unit,
) {
    val strings = LocalAdminStrings.current
    val passkeyAvailable = remember { isPasskeySupported() }
    var baseUrl by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var totpCode by remember { mutableStateOf("") }
    var showAdvanced by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    Box(Modifier.fillMaxSize()) {
        TextButton(
            onClick = { onLanguageChange(language.opposite) },
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(StarTheme.spacing.lg),
        ) {
            Icon(
                imageVector = vectorResource(Res.drawable.ic_material_translate),
                contentDescription = strings.switchLanguageDescription,
                tint = StarTheme.colors.primary,
                modifier = Modifier.size(StarTheme.sizes.icon),
            )
            Spacer(Modifier.width(StarTheme.spacing.xs))
            Text(language.toggleLabel, style = StarTheme.typography.caption)
        }

        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .padding(StarTheme.spacing.lg),
        ) {
            Text(
                text = strings.appName,
                style = StarTheme.typography.pageTitle,
                color = StarTheme.colors.primary,
            )
            Text(
                text = strings.appSubtitle,
                style = StarTheme.typography.caption,
                color = StarTheme.colors.onSurfaceVariant,
            )

            Spacer(Modifier.size(StarTheme.spacing.lg))

            Card(Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(StarTheme.spacing.xxl),
                    verticalArrangement = Arrangement.spacedBy(StarTheme.spacing.md),
                ) {
                    Text(
                        text = strings.loginTitle,
                        style = StarTheme.typography.sectionTitle,
                    )
                    Text(
                        text = strings.loginSubtitle,
                        style = StarTheme.typography.caption,
                        color = StarTheme.colors.onSurfaceVariant,
                    )

                    if (passkeyAvailable) {
                        Button(
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                busy = true
                                error = null
                                scope.launch {
                                    try {
                                        val api = AdminApi(baseUrl.ifBlank { "" })
                                        api.passkeyLogin(email.trim().takeIf { it.isNotEmpty() })
                                        onLoggedIn(api)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = when {
                                            e is AdminApiException && e.status == 403 -> strings.loginDisabled
                                            e is AdminApiException && e.status == 429 -> strings.loginTooManyAttempts
                                            else -> e.message ?: strings.loginFailed
                                        }
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) {
                            Text(strings.passkeyLoginAction, style = StarTheme.typography.caption)
                        }
                        ItemDivider()
                        Text(
                            text = strings.loginPasswordToggle,
                            style = StarTheme.typography.micro,
                            color = StarTheme.colors.onSurfaceVariant,
                        )
                    }

                    LabeledField(strings.emailLabel, email, { email = it })
                    LabeledField(strings.passwordLabel, password, { password = it }, isSecret = true)

                    if (showAdvanced) {
                        LabeledField(
                            label = strings.totpLabel,
                            value = totpCode,
                            onValueChange = { totpCode = it.filter { c -> c.isDigit() } },
                        )
                        LabeledField(
                            label = strings.apiBaseLabel,
                            value = baseUrl,
                            onValueChange = { baseUrl = it },
                            hint = AdminApi.LOCAL_BASE_URL,
                        )
                    }

                    error?.let {
                        Text(
                            text = it,
                            style = StarTheme.typography.caption,
                            color = StarTheme.colors.error,
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(StarTheme.spacing.sm),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Button(
                            enabled = !busy && email.isNotBlank() && password.isNotBlank(),
                            onClick = {
                                busy = true
                                error = null
                                scope.launch {
                                    try {
                                        val api = AdminApi(baseUrl.ifBlank { "" })
                                        api.login(email.trim(), password, totpCode)
                                        onLoggedIn(api)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        error = when {
                                            e is AdminApiException && e.status == 401 &&
                                                e.message.contains("totp", ignoreCase = true) -> {
                                                showAdvanced = true
                                                strings.loginTotpInvalid
                                            }
                                            e is AdminApiException && e.status == 401 -> strings.loginWrongCredentials
                                            e is AdminApiException && e.status == 403 -> strings.loginDisabled
                                            e is AdminApiException && e.status == 429 -> strings.loginTooManyAttempts
                                            else -> e.message ?: strings.loginFailed
                                        }
                                    } finally {
                                        busy = false
                                    }
                                }
                            },
                        ) { Text(strings.loginAction, style = StarTheme.typography.caption) }
                        if (busy) CircularProgressIndicator(Modifier.size(20.dp))
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = { showAdvanced = !showAdvanced }) {
                            Text(
                                text = if (showAdvanced) strings.collapseAction else strings.loginAdvancedToggle,
                                style = StarTheme.typography.micro,
                            )
                        }
                    }
                }
            }
        }
    }
}
