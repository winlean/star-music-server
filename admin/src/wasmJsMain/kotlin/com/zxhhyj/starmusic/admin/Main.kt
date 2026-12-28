package com.zxhhyj.starmusic.admin

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.window.ComposeViewport
import com.zxhhyj.starmusic.admin.resources.Res
import com.zxhhyj.starmusic.admin.resources.star_music_ui
import kotlinx.browser.document
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getFontResourceBytes
import org.jetbrains.compose.resources.getSystemResourceEnvironment

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    MainScope().launch {
        val family = runSuspendCatching { loadAdminFont() }
            .onFailure { println("Cannot load admin font: $it") }
            .getOrNull()
        ComposeViewport(document.body!!) { App(family) }
    }
}

// Skiko 画布不会从页面 CSS 继承中文字体。首帧前为各个常用字重注册同一份字形。
@OptIn(ExperimentalTextApi::class)
private suspend fun loadAdminFont(): FontFamily {
    val bytes = getFontResourceBytes(getSystemResourceEnvironment(), Res.font.star_music_ui)
    return FontFamily(
        listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.SemiBold, FontWeight.Bold).map { weight ->
            Font(
                identity = "star-music-admin-wqy-${weight.weight}",
                data = bytes,
                weight = weight,
                style = FontStyle.Normal,
            )
        },
    )
}
