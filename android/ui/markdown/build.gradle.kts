plugins {
    id("agentsterm.android.library")
    id("agentsterm.android.compose")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.markdown.ui"
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3)
    api(project(":core-markdown"))
    implementation(project(":core-trace"))
    implementation(project(":core-ui"))
    api(libs.kotlinx.coroutines.core)
    testImplementation(project(":core-testing"))
    testImplementation(libs.androidx.activity.compose)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.core)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    debugRuntimeOnly(libs.androidx.compose.ui.test.manifest)
}
