plugins {
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.level) apply false
}

allprojects {
    configurations.configureEach {
        resolutionStrategy.cacheChangingModulesFor(0, "seconds")
    }
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.multiplatform") {
        apply(plugin = "com.zxhhyj.level")
        dependencies {
            add("levelRule", libs.level.rule.noSwallowCancellation)
            add("levelRule", libs.level.rule.noGlobalScope)
            add("levelRule", libs.level.rule.nonCancellableCleanup)
            add("levelRule", libs.level.rule.noCatchThrowable)
            add("levelRule", libs.level.rule.noDivByZero)
            add("levelRule", libs.level.rule.requireAndCheck)
        }
    }
}
