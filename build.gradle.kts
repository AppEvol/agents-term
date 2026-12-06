// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.androidx.benchmark) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.google.devtools.ksp) apply false
}

tasks.register("lintAllDebug") {
    group = "verification"
    description = "Runs Android Lint (lintDebug) across :app and every Android library module."
    subprojects.forEach { sub ->
        sub.plugins.withId("com.android.application") { dependsOn("${sub.path}:lintDebug") }
        sub.plugins.withId("com.android.library") { dependsOn("${sub.path}:lintDebug") }
    }
}
