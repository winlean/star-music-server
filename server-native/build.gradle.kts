// Star Music 服务端（Kotlin/Native）。
//
// 依赖 Ktor CIO + sqlx4k（PostgreSQL 驱动）。CIO 是纯 Kotlin 实现，Native 上只有它可用。
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

// PG 集成测试的结果取决于外部数据库与环境变量，不能用 up-to-date 跳过：
// 否则「测试通过」只是上一次运行留下的缓存。
tasks.withType<Test>().configureEach {
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("PostgreSQL is external test state") { true }
}

group = "com.zxhhyj.starmusic"
version = "0.1.0"

kotlin {
    // JVM 目标只为 PostgreSQL 集成测试与本地联调服务端（`jvmTest` 直连真实库）；
    // 发布制品仍然只有 linuxX64 / mingwX64 两个可执行文件。
    jvm()

    // 部署目标
    linuxX64 {
        binaries {
            executable {
                entryPoint = "com.zxhhyj.starmusic.native.main"
                baseName = "star-music-server"
            }
        }
    }
    // 本机（Windows）开发时能直接跑，省掉每次都进容器
    mingwX64 {
        binaries {
            executable {
                entryPoint = "com.zxhhyj.starmusic.native.main"
                baseName = "star-music-server"
            }
        }
    }

    sourceSets {
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            implementation(kotlin("test-junit"))
            implementation(libs.star.music.sdk)
            implementation(libs.ktor.server.test.host)
            implementation(libs.kotlinx.coroutines.test)
        }
        commonMain.dependencies {
            implementation(project(":api"))
            implementation(project(":library"))
            implementation(project(":notify"))
            implementation(project(":maintenance"))
            implementation(project(":storage"))
            implementation(project(":auth"))
            implementation(project(":billing"))

            implementation(libs.ktor.server.core)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.content.negotiation)
            implementation(libs.ktor.server.status.pages)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)

            implementation(libs.sqlx4k.postgres)
            implementation(libs.storm.core.spi)
            implementation(libs.storm.dialect.postgresql)
            implementation(libs.storm.driver.sqlx4k)
        }
        nativeMain.dependencies {
            implementation(libs.ktor.client.curl)
            implementation(libs.taglib)
        }
    }
}

// 仅使用 JVM 测试类路径，不打入 Native 发布制品。
val jvmTestCompilation = kotlin.targets.getByName("jvm").compilations.getByName("test")
for (target in listOf("Android", "Admin")) {
    tasks.register<JavaExec>("run${target}UiTestServer") {
        group = "verification"
        classpath(jvmTestCompilation.output.allOutputs, jvmTestCompilation.runtimeDependencyFiles)
        mainClass.set("com.zxhhyj.starmusic.native.UiTestServerKt")
        args(target)
        maxHeapSize = "256m"
    }
}
