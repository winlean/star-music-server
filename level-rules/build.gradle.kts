// 编译期静态检查规则包 / Compile-time verification rule pack for star-music-server.
plugins {
    alias(libs.plugins.kotlinJvm)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(libs.level.api)
    implementation(libs.kotlinx.coroutines.core)
}
