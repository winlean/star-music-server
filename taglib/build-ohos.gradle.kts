plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
}

layout.buildDirectory.set(layout.projectDirectory.dir("build/ohos"))

kotlin {
    ohosArm64()
    sourceSets {
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        getByName("ohosArm64Main") {
            kotlin.srcDir("src/ohosMain/kotlin")
            dependencies { implementation(project(":taglib-ohos")) }
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
