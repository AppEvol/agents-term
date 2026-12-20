plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.sync"
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    api(project(":core-data"))
    implementation(project(":core-trace"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.moshi)
    api(libs.okhttp)
    implementation(libs.okio)
    testImplementation(project(":core-testing"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}
