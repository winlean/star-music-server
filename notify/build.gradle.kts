// 出站通知（目前是邮件）：Tencent SES。
//
// 目标与 server-native 对齐（jvm 用于测试，linux/mingw 用于部署），依赖 Ktor client CIO——
// Native 上可用的纯 Kotlin HTTP 客户端。
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

group = "com.zxhhyj.starmusic"
version = "0.1.0"

kotlin {
    jvm()
    linuxX64()
    mingwX64()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":api"))
            implementation(project(":auth"))
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        // curl 引擎只发布 native 变体：CIO 在 Native 上不支持 TLS，而 COS/SES 都是 HTTPS。
        nativeMain.dependencies {
            implementation(libs.ktor.client.curl)
        }
        jvmTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}
