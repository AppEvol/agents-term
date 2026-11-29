plugins {
    kotlin("multiplatform")
    id("com.android.kotlin.multiplatform.library")
    alias(libs.plugins.kotlin.compose)
}

// Compile the pinned Android renderer without configuring upstream's samples or publishing tasks.
val upstream = rootProject.file("third_party/multiplatform-markdown-renderer")
kotlin {
    android {
        namespace = "com.appevol.agentsterm.upstream.markdown"
        compileSdk { version = release(36) { minorApiLevel = 1 } }
        minSdk = 24
    }
    sourceSets {
        commonMain {
            kotlin.srcDir(upstream.resolve("multiplatform-markdown-renderer/src/commonMain/kotlin"))
            kotlin.srcDir(upstream.resolve("multiplatform-markdown-renderer-m3/src/commonMain/kotlin"))
            dependencies {
                api("org.jetbrains:markdown:0.7.17")
                implementation("org.jetbrains.kotlinx:kotlinx-collections-immutable:0.4.0")
                implementation(libs.kotlinx.coroutines.core)
            }
        }
        androidMain {
            kotlin.srcDir(upstream.resolve("multiplatform-markdown-renderer/src/androidMain/kotlin"))
            dependencies {
                implementation(project.dependencies.platform(libs.androidx.compose.bom))
                implementation(libs.androidx.compose.material3)
            }
        }
    }
}
