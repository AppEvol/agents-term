plugins {
    id("agentsterm.android.library")
    id("agentsterm.android.compose")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.core.ui"
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.material3)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.kotlinx.coroutines.core)
    api(project(":core-data"))
    api(project(":core-terminal"))
    testImplementation(libs.androidx.activity.compose)
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.androidx.junit)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    debugRuntimeOnly(libs.androidx.compose.ui.test.manifest)
}
