// HTTP 层：只依赖 ktor-server-core（不绑引擎），所以能在 JVM 上用 test-host 跑集成测试。
// 引擎（CIO）和 main() 留给 :server-native，那里才是真正的 Native 产物。
// 依赖 :storage 是因为取流端点要反代对象存储的字节，并据此精确记账。
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    jvm()
    linuxX64()
    mingwX64()

    sourceSets {
        commonMain { kotlin.srcDir(rootProject.file("security-contract")) }
        commonMain.dependencies {
            api(libs.star.music.protocol)
            implementation(project(":auth"))
            implementation(project(":billing"))
            implementation(project(":library"))
            implementation(project(":storage"))
            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.content.negotiation)
            implementation(libs.ktor.server.status.pages)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.ktor.server.test.host)
            implementation(libs.ktor.client.content.negotiation)
        }
    }
}
