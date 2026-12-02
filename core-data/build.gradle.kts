plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.google.devtools.ksp)
}

android {
    namespace = "com.appevol.agentsterm.data"
    compileSdk { version = release(36) { minorApiLevel = 1 } }

    defaultConfig {
        minSdk = 24
    }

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
    implementation(project(":core-markdown"))
    api(libs.kotlinx.coroutines.core)
    api(libs.moshi.kotlin)
    implementation(libs.okhttp)
    "ksp"(libs.moshi.kotlin.codegen)
}
