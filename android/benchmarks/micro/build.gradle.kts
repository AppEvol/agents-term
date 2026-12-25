import com.appevol.agentsterm.buildlogic.configureUtpAdditionalTestOutputToggle

plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.androidx.benchmark)
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.microbenchmark"

    defaultConfig {
        testInstrumentationRunner = "androidx.benchmark.junit4.AndroidBenchmarkRunner"
    }

    testBuildType = "release"

    buildTypes { release { isDefault = true } }
}

dependencies {
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(project(":core-data"))
    androidTestImplementation(project(":core-markdown"))
    androidTestImplementation(project(":core-terminal"))
    androidTestImplementation(project(":core-ui"))
    androidTestImplementation(libs.androidx.benchmark.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.tracing)
    androidTestImplementation(libs.junit)
    androidTestImplementation(libs.kotlinx.coroutines.core)
    androidTestImplementation(libs.moshi)
    androidTestRuntimeOnly(libs.androidx.runner)
}

configureUtpAdditionalTestOutputToggle()
