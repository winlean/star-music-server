import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// 管理后台：Compose Multiplatform 的 wasmJs 单页应用。
//
// 为什么是 wasm 而不是另起一套前端：DTO 直接复用 :sdk:star-music-protocol 的 @Serializable 类型，
// 接口字段改了编译期就红，不用等联调；而且运营侧不需要为了一个后台再学一套前端工具链。
// 代价也认：首屏 1–2MB（gzip 后）、老 Safari 上偏慢——后台是内部工具，这个代价可以接受。
//
// 产物：admin/build/dist/wasmJs/productionExecutable/，由 Caddy 同域托管（deploy/Caddyfile）。
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser()
        binaries.executable()
    }

    sourceSets {
        commonMain { kotlin.srcDir(rootProject.file("security-contract")) }
        // 资源代码生成（Res 类）要求 commonMain 里有 components-resources 的直接依赖，
        // 见 compose 插件 ResourcesExtension.generateResClass 的 auto 判定。
        // Res-class generation requires a direct components-resources dependency in commonMain.
        commonMain.dependencies {
            implementation(compose.components.resources)
        }

        wasmJsMain.dependencies {
            implementation(libs.star.music.protocol)
            // 视觉全部来自设计系统：后台不再单独引 Material 3，避免两套配色/控件各改各的。
            // All visuals come from :designsystem; no separate Material 3 dependency here.
            implementation(libs.star.ui.compose)

            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.ui)

            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.client.js)
            implementation(libs.ktor.serialization.kotlinx.json)
        }
    }
}

// 后台自己的图标（导航/搜索/刷新）与设计系统的资源分开：设计系统只提供控件与它自用的图标，
// 业务图标留在使用方，避免设计系统变成第二个资源仓库。
// Admin-owned icons stay here; the design system only ships icons its own components need.
compose.resources {
    publicResClass = true
    packageOfResClass = "com.zxhhyj.starmusic.admin.resources"
    generateResClass = auto
}

