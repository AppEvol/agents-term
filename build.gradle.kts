import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.testing.Test

// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.benchmark) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.google.devtools.ksp) apply false
    alias(libs.plugins.dependency.analysis)
}

dependencyAnalysis {
    structure {
        // Cohesive multi-artifact families where callers declare the primary artifact and
        // legitimately reference symbols from its internal sub-artifacts.
        bundle("core-trace") {
            primary(":core-trace")
            includeDependency("androidx.tracing:tracing")
        }
        bundle("compose-ui") {
            primary("androidx.compose.ui:ui")
            includeDependency("androidx.compose.ui:ui-geometry")
            includeDependency("androidx.compose.ui:ui-graphics")
            includeDependency("androidx.compose.ui:ui-text")
            includeDependency("androidx.compose.ui:ui-unit")
        }
        bundle("compose-foundation") {
            primary("androidx.compose.foundation:foundation")
            includeDependency("androidx.compose.foundation:foundation-layout")
        }
        bundle("compose-animation") {
            primary("androidx.compose.animation:animation")
            includeDependency("androidx.compose.animation:animation-core")
        }
        bundle("compose-runtime") {
            primary("androidx.compose.runtime:runtime")
            includeDependency("androidx.compose.runtime:runtime-annotation")
        }
        bundle("compose-ui-test") {
            primary("androidx.compose.ui:ui-test-junit4")
            includeDependency("androidx.compose.ui:ui-test")
        }
        bundle("androidx-activity") {
            primary("androidx.activity:activity-compose")
            includeDependency("androidx.activity:activity")
        }
        bundle("androidx-core") {
            primary("androidx.core:core-ktx")
            includeDependency("androidx.core:core")
        }
        bundle("androidx-lifecycle") {
            primary("androidx.lifecycle:lifecycle-runtime-compose")
            includeDependency("androidx.lifecycle:lifecycle-common")
        }
        bundle("robolectric") {
            primary("org.robolectric:robolectric")
            includeDependency("org.robolectric:annotations")
            includeDependency("org.robolectric:pluginapi")
            includeDependency("org.robolectric:shadows-framework")
        }
        bundle("roborazzi") {
            primary("io.github.takahirom.roborazzi:roborazzi")
            includeDependency("io.github.takahirom.roborazzi:roborazzi-core")
        }
        bundle("androidx-benchmark-macro") {
            primary("androidx.benchmark:benchmark-macro-junit4")
            includeDependency("androidx.benchmark:benchmark-macro")
            includeDependency("androidx.benchmark:benchmark-common")
        }
        bundle("androidx-benchmark-micro") {
            primary("androidx.benchmark:benchmark-junit4")
            includeDependency("androidx.benchmark:benchmark-common")
        }
        bundle("apache-sshd") {
            primary("org.apache.sshd:sshd-core")
            includeDependency("org.apache.sshd:sshd-common")
        }
    }
    issues {
        all {
            onAny { severity("fail") }
        }
    }
}

tasks.register("lintAllDebug") {
    group = "verification"
    description = "Runs Android Lint (lintDebug) across :app and every Android library module."
    subprojects.forEach { sub ->
        sub.plugins.withId("com.android.application") { dependsOn("${sub.path}:lintDebug") }
        sub.plugins.withId("com.android.library") { dependsOn("${sub.path}:lintDebug") }
    }
}

// Runs dependency-analysis projectHealth across every subproject except :microbenchmark
// (whose only source set is release androidTest, requiring release variant analysis).
// Pair with
// -Pdependency.analysis.android.ignored.variants=release,releaseE2e,benchmark,benchmarkProfile
// so :app and the library modules do not recompile release/benchmark/releaseE2e variants.
tasks.register("buildHealthDebug") {
    group = "verification"
    description =
        "Runs dependency-analysis projectHealth across all modules except :microbenchmark."
    subprojects.forEach { sub ->
        if (sub.path != ":microbenchmark") {
            sub.plugins.withId("com.autonomousapps.dependency-analysis") {
                dependsOn("${sub.path}:projectHealth")
            }
        }
    }
}

// Declare non-Kotlin external inputs read by JVM unit tests so Gradle build-cache hits on
// testDebugUnitTest never mask changes to TLA+ specs, host JNI libraries, or build-hash scripts.
val ghosttyHostLibFile =
    project(":feature-terminal").layout.buildDirectory.file("ghostty-vt/host/libghostty_vt_jni.so")

project(":core-sync").tasks.withType<Test>().configureEach {
    inputs.dir(rootProject.file("specs/tla")).withPathSensitivity(PathSensitivity.RELATIVE)
    inputs
        .file(rootProject.file("scripts/run-tla-checks.sh"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
}

project(":feature-terminal").tasks.withType<Test>().configureEach {
    inputs.file(ghosttyHostLibFile).withPathSensitivity(PathSensitivity.NAME_ONLY)
}

// ThemeEncapsulationTest scans raw .kt sources under every module's
// src/main/java/com/appevol/agentsterm
// (including :macrobenchmark and :release-e2e, which are not on :app's runtime classpath).
val themeEncapsulationSourceDirs = subprojects.mapNotNull { sub ->
    sub.file("src/main/java/com/appevol/agentsterm")
        .takeIf { it.isDirectory }
        ?.let { dir ->
            sub.name.replace('-', '_') to dir
        }
}

project(":app").tasks.withType<Test>().configureEach {
    inputs.file(ghosttyHostLibFile).withPathSensitivity(PathSensitivity.NAME_ONLY)
    inputs
        .file(rootProject.file("scripts/daemon_build_hash.py"))
        .withPathSensitivity(PathSensitivity.RELATIVE)
    themeEncapsulationSourceDirs.forEach { (subName, dir) ->
        inputs
            .dir(dir)
            .withPropertyName("themeEncapsulationSource_$subName")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}

project(":core-testing").tasks.withType<Test>().configureEach {
    inputs.dir(rootProject.file("contracts")).withPathSensitivity(PathSensitivity.RELATIVE)
    themeEncapsulationSourceDirs.forEach { (subName, dir) ->
        inputs
            .dir(dir)
            .withPropertyName("themeEncapsulationSource_$subName")
            .withPathSensitivity(PathSensitivity.RELATIVE)
    }
}
