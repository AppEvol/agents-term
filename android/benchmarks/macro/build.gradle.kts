import com.android.build.gradle.internal.tasks.DeviceProviderInstrumentTestTask

plugins {
    alias(libs.plugins.android.test)
}

android {
    namespace = "com.appevol.agentsterm.macrobenchmark"
    compileSdk { version = release(36) { minorApiLevel = 1 } }

    defaultConfig {
        minSdk = 24
        targetSdk = 36
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
        disable +=
            listOf(
                "GradleDependency",
                "NewerVersionAvailable",
                "AndroidGradlePluginVersion",
                "OldTargetApi",
            )
    }
}

dependencies {
    implementation(libs.androidx.benchmark.macro.junit4)
    implementation(libs.androidx.junit)
    implementation(libs.androidx.runner)
    implementation(libs.androidx.uiautomator)
}

// Disable UTP's mid-run ddmlib SyncService file pull when benchmark runners stage outputs via
// native `adb pull` post-run. Configuring the task property directly keeps AGP 9.1.1's
// `additionalTestOutputDir` wired (avoiding MissingValueException on task execution).
val disableUtpAdditionalTestOutput =
    providers
        .gradleProperty("agentsterm.disableUtpAdditionalTestOutput")
        .map { it.equals("true", ignoreCase = true) }
        .orElse(false)

afterEvaluate {
    if (disableUtpAdditionalTestOutput.get()) {
        tasks.withType<DeviceProviderInstrumentTestTask>().configureEach {
            additionalTestOutputEnabled.set(false)
        }
    }
}
