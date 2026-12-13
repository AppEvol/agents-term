plugins {
    id("agentsterm.android.library")
    id("agentsterm.android.compose")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.feature.desktop"
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    api(project(":core-data"))
    api(project(":core-sync"))
    implementation(project(":core-trace"))
    implementation(project(":core-ui"))
    api(libs.kotlinx.coroutines.core)
    api(libs.okhttp)
    api(libs.okio)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    debugRuntimeOnly(libs.androidx.compose.ui.test.manifest)
}
