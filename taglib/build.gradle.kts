import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinSerialization)
}

kotlin {
    android {
        namespace = "com.zxhhyj.taglib"
        compileSdk = 37
        minSdk = libs.versions.androidMinSdk.get().toInt()
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        // commonTest 挂到 Android 主机测试上，避免 AGP 提示源集未启用。
        // Attach commonTest to Android host tests so AGP no longer reports an unused source set.
        withHostTest {}
    }

    wasmJs { browser() }

    jvm()

    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        getByName("androidMain").dependencies {
            implementation(project(":taglib-android"))
        }
        commonTest.dependencies { implementation(libs.kotlin.test) }
    }
}

// 句柄 API 的运行时测试需要一个已构建好的 JNI 库与样本文件；两者缺省时测试直接返回。
tasks.withType<Test>().configureEach {
    val libDir = providers.gradleProperty("taglibNativeDir").orNull
    if (libDir != null) systemProperty("java.library.path", libDir)
    val fixture = providers.gradleProperty("taglibFixture").orNull
    if (fixture != null) systemProperty("taglib.fixture", fixture)
}
