package com.appevol.agentsterm.buildlogic

import com.android.build.api.dsl.CommonExtension
import com.android.build.gradle.internal.tasks.DeviceProviderInstrumentTestTask
import org.gradle.api.JavaVersion
import org.gradle.api.Project

object AgentsTermSdk {
    const val COMPILE_SDK_MAJOR = 36
    const val COMPILE_SDK_MINOR = 1
    const val MIN_SDK = 24
    const val TARGET_SDK = 36
    val JAVA_VERSION: JavaVersion = JavaVersion.VERSION_11

    // "A newer version exists" nags would break CI whenever a dependency or SDK ships a release.
    val DISABLED_LINT_CHECKS =
        listOf(
            "GradleDependency",
            "NewerVersionAvailable",
            "AndroidGradlePluginVersion",
            "OldTargetApi",
        )
}

internal fun CommonExtension.configureAgentsTermAndroidDefaults() {
    compileSdk {
        version =
            release(AgentsTermSdk.COMPILE_SDK_MAJOR) {
                minorApiLevel = AgentsTermSdk.COMPILE_SDK_MINOR
            }
    }
    defaultConfig.minSdk = AgentsTermSdk.MIN_SDK
    compileOptions.apply {
        sourceCompatibility = AgentsTermSdk.JAVA_VERSION
        targetCompatibility = AgentsTermSdk.JAVA_VERSION
    }
    lint.apply {
        warningsAsErrors = true
        abortOnError = true
        // `lintAllDebug` already runs full Android Lint across all modules with
        // `warningsAsErrors = true`, making `lintVital` a redundant fatal-only subset that added
        // 3.5-5.4 min in `Build APK & Unit Tests` and ~2 min in `Macrobenchmarks`.
        checkReleaseBuilds = false
        disable += AgentsTermSdk.DISABLED_LINT_CHECKS
    }
}

/**
 * Disables UTP's mid-run ddmlib SyncService file pull when benchmark runners stage outputs via
 * native `adb pull` post-run. Configuring the task property directly keeps AGP 9.1.1's
 * `additionalTestOutputDir` wired (avoiding MissingValueException on task execution).
 */
fun Project.configureUtpAdditionalTestOutputToggle() {
    val disableUtpAdditionalTestOutput =
        providers
            .gradleProperty("agentsterm.disableUtpAdditionalTestOutput")
            .map { it.equals("true", ignoreCase = true) }
            .orElse(false)

    afterEvaluate {
        if (disableUtpAdditionalTestOutput.get()) {
            tasks.withType(DeviceProviderInstrumentTestTask::class.java).configureEach { task ->
                task.additionalTestOutputEnabled.set(false)
            }
        }
    }
}
