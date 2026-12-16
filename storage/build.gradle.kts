// 对象存储（腾讯云 COS）：预签名 URL + 服务端侧对象操作。
plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
    jvm()
    linuxX64()
    mingwX64()

    sourceSets {
        commonMain.dependencies {
            implementation(project(":auth"))      // Sha256/Hmac 之外只用 Base64 与时间
            implementation(project(":maintenance")) // 实现 ObjectStorage
            implementation(project(":library"))     // 实现 ObjectCatalog
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.cio)
            implementation(libs.kotlinx.coroutines.core)
        }
        // curl 引擎只发布 native 变体：CIO 在 Native 上不支持 TLS，而 COS/SES 都是 HTTPS。
        nativeMain.dependencies {
            implementation(libs.ktor.client.curl)
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.ktor.client.mock)
        }
    }
}
