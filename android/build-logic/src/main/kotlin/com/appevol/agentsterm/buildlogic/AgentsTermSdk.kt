package com.appevol.agentsterm.buildlogic

import com.android.build.api.dsl.CommonExtension
import com.android.build.gradle.internal.tasks.DeviceProviderInstrumentTestTask
import org.gradle.api.JavaVersion
import org.gradle.api.Project
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService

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
 * Configures JVM unit tests with the Java 21 toolchain (required by Robolectric on API 36), bounded
 * parallel forks, Roborazzi golden record/verify flags, and the wire-contract fixture dir.
 */
internal fun Project.configureAgentsTermUnitTests() {
    val goldensMode = providers.gradleProperty("goldens").orNull
    val javaToolchains = extensions.getByType(JavaToolchainService::class.java)
    val unitTestJavaLauncher = javaToolchains.launcherFor { spec ->
        spec.languageVersion.set(JavaLanguageVersion.of(21))
    }
    val snapshotsDir = file("src/test/snapshots")
    val contractsDir = rootProject.file("contracts")
    val wireV1Dir = rootProject.file("contracts/wire-v1").absolutePath

    tasks.withType(Test::class.java).configureEach { test ->
        test.javaLauncher.set(unitTestJavaLauncher)
        test.maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 2)
        val record = goldensMode == "record"
        test.systemProperty("roborazzi.test.record", record)
        test.systemProperty("roborazzi.test.verify", !record)
        if (snapshotsDir.isDirectory) {
            test.inputs.dir(snapshotsDir).withPathSensitivity(PathSensitivity.RELATIVE)
        }
        if (contractsDir.isDirectory) {
            test.inputs.dir(contractsDir).withPathSensitivity(PathSensitivity.RELATIVE)
        }
        test.systemProperty("agentsterm.contractsDir", wireV1Dir)
        if (record) {
            test.outputs.upToDateWhen { false }
        }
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
