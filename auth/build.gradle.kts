// 认证领域层：纯 Kotlin，零外部依赖。
// 之所以零依赖：它要被 JVM（测试）和 Kotlin/Native（生产）同时编译，
// 任何 Ktor / JDBC / sqlx4k 都不该出现在这里。
plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

kotlin {
    jvm()
    linuxX64()
    mingwX64()

    sourceSets {
        // 测试只跑 JVM：Native 上跑测试要额外的 konan 链路，收益不大。
        commonMain.dependencies { implementation(libs.kotlinx.coroutines.core) }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.kotlinx.coroutines.core)
        }
    }
}
