// 计费与配额领域：套餐权益、流量判定、配额预占。
// 与 :auth 一样零外部依赖，JVM / Native 双端可编。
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
