import com.android.build.gradle.internal.tasks.DeviceProviderInstrumentTestTask

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.androidx.benchmark)
}

android {
    namespace = "com.appevol.agentsterm.microbenchmark"
    compileSdk { version = release(36) { minorApiLevel = 1 } }

    defaultConfig {
        minSdk = 24
        testInstrumentationRunner = "androidx.benchmark.junit4.AndroidBenchmarkRunner"
    }

    testBuildType = "release"

    buildTypes {
        release {
            isDefault = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    sourceSets {
        getByName("androidTest") {
            setRoot("../app/src/test/microbenchmark")
        }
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
    androidTestImplementation(project(":core-data"))
    androidTestImplementation(project(":core-markdown"))
    androidTestImplementation(libs.androidx.benchmark.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.runner)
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
