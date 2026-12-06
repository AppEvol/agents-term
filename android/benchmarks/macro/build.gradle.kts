plugins { id("agentsterm.android.test") }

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
    implementation(libs.androidx.runner)
    implementation(libs.androidx.uiautomator)
}
