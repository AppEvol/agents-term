plugins {
    id("agentsterm.android.test")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.macrobenchmark"

    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }

    buildTypes {
        // Non-debuggable target app variant (`:app:benchmark`) paired with this self-instrumenting
        // test APK so Jetpack Macrobenchmark measures realistic release-mode Compose performance.
        create("benchmark") {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
        // Pairs with `:app:benchmarkProfile` (unminified, non-debuggable) so
        // `BaselineProfileGenerator` captures unobfuscated rules for R8.
        create("benchmarkProfile") {
            initWith(getByName("benchmark"))
            matchingFallbacks += listOf("benchmark", "release")
        }
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
}

dependencies {
    implementation(libs.androidx.benchmark.macro.junit4)
    implementation(libs.androidx.junit)
    implementation(libs.androidx.test.monitor)
    implementation(libs.androidx.uiautomator)
    implementation(libs.junit)
    runtimeOnly(libs.androidx.runner)
}
