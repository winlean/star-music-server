package com.zxhhyj.starmusic.admin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.unit.dp
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.ic_material_keyboard_arrow_right
import com.zxhhyj.starmusic.admin.resources.ic_security
import com.zxhhyj.ui.basic.Button
import com.zxhhyj.ui.basic.ButtonDefaults
import com.zxhhyj.ui.basic.Card
import com.zxhhyj.ui.basic.CircularProgressIndicator
import com.zxhhyj.ui.basic.Icon
import com.zxhhyj.ui.basic.Text
import com.zxhhyj.ui.basic.TextButton
import com.zxhhyj.ui.theme.StarTheme
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.vectorResource

@Composable
fun LoginScreen(
    language: AdminLanguage,
    onLanguageChange: (AdminLanguage) -> Unit,
    onLoggedIn: (AdminApi) -> Unit,
) {
    val strings = LocalAdminStrings.current
    var baseUrl by remember { mutableStateOf("") }
    var email by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var totpCode by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    val passkeyAvailable = remember { isPasskeySupported() }
    var showCode by remember { mutableStateOf(false) }
    var serverExpanded by remember { mutableStateOf(false) }
    val canSubmit = !busy && email.isNotBlank() && password.isNotBlank()

    fun login(passkey: Boolean = false) {
        if (busy || (!passkey && !canSubmit)) return
        busy = true
        error = null
        scope.launch {
            try {
                val api = AdminApi(baseUrl.trim())
                if (passkey) {
                    api.passkeyLogin(email.trim().ifEmpty { null })
                } else {
                    api.login(email.trim(), password, totpCode)
                }
                onLoggedIn(api)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = when {
                    e is AdminApiException && e.status == 401 &&
                        e.message.contains("totp", ignoreCase = true) -> {
                        showCode = true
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
    }

    Box(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(Modifier.widthIn(max = 432.dp).fillMaxWidth()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Brand()
                Spacer(Modifier.weight(1f))
                LanguageAction(language, onLanguageChange)
            }
            Spacer(Modifier.height(22.dp))
            Card(Modifier.fillMaxWidth(), shape = StarTheme.shapes.navigationItem) {
                Column(
                    Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Text(strings.loginTitle, style = StarTheme.typography.sectionTitle)
                    Hint(strings.loginSubtitle)
                    LabeledField(strings.emailLabel, email, { email = it }, enabled = !busy)
                    LabeledField(
                        strings.passwordLabel, password, { password = it },
                        isSecret = true, enabled = !busy, onSubmit = { login() },
                    )
                    if (showCode) {
                        LabeledField(
                            strings.totpCodeLabel, totpCode, { totpCode = it.filter(Char::isDigit) },
                            enabled = !busy, onSubmit = { login() },
                        )
                    }
                    error?.let { Hint(it, isError = true) }
                    Button(
                        onClick = { login() }, enabled = canSubmit,
                        modifier = Modifier.fillMaxWidth().height(46.dp),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(20.dp))
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(strings.loginAction, style = StarTheme.typography.bodyMedium)
                    }
                    if (passkeyAvailable) {
                        Button(
                            onClick = { login(passkey = true) }, enabled = !busy,
                            modifier = Modifier.fillMaxWidth().height(46.dp),
                            colors = ButtonDefaults.buttonColors(
                                backgroundColor = StarTheme.colors.selectedContainer, contentColor = accentText,
                            ),
                        ) {
                            AdminIcon(Res.drawable.ic_security)
                            Spacer(Modifier.width(8.dp))
                            Text(strings.passkeyLoginAction, style = StarTheme.typography.bodyMedium)
                        }
                    }
                    DividerLine()
                    TextButton(
                        onClick = {
                            serverExpanded = !serverExpanded
                            showCode = serverExpanded || totpCode.isNotBlank()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            baseUrl.ifBlank { strings.loginAdvancedToggle },
                            modifier = Modifier.weight(1f),
                            color = if (baseUrl.isBlank()) secondaryText else accentText,
                            style = StarTheme.typography.label,
                        )
                        Icon(
                            vectorResource(Res.drawable.ic_material_keyboard_arrow_right), null,
                            Modifier.size(20.dp).rotate(if (serverExpanded) 90f else 0f), tint = secondaryText,
                        )
                    }
                    if (serverExpanded) {
                        LabeledField(
                            strings.apiBaseLabel, baseUrl, { baseUrl = it },
                            hint = AdminApi.LOCAL_BASE_URL, enabled = !busy, onSubmit = { login() },
                        )
                    }
                }
            }
        }
    }
}
