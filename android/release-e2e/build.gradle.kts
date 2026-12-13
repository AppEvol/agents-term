plugins {
    id("agentsterm.android.test")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.releasee2e"

    defaultConfig { testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }

    buildTypes {
        // Pairs with `:app:releaseE2e` (R8-minified, resource-shrunk, non-debuggable,
        // OFFICIAL_RELEASE_BUILD=true) using self-instrumenting UiAutomator so the target APK
        // stays strictly `android:debuggable=false`.
        create("releaseE2e") {
            isDebuggable = true
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += listOf("release")
        }
    }

    targetProjectPath = ":app"
    experimentalProperties["android.experimental.self-instrumenting"] = true
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.junit)
    implementation(libs.androidx.test.monitor)
    implementation(libs.androidx.uiautomator)
    implementation(libs.junit)
    runtimeOnly(libs.androidx.runner)
}
