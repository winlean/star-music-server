// 后台维护任务（清理 / 对账）：纯 Kotlin，零外部依赖。
plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
    jvm()
    linuxX64()
    mingwX64()

    sourceSets {
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}
