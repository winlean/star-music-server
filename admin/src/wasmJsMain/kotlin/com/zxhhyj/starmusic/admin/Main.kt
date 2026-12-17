package com.zxhhyj.starmusic.admin

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import kotlinx.browser.document

/**
 * wasmJs 入口。
 *
 * `ComposeViewport` 直接接管 `document.body`——后台是单页应用，不需要和别的 DOM 共存，
 * 也就不必先建一个挂载点。
 */
@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    ComposeViewport(document.body!!) {
        App()
    }
}
