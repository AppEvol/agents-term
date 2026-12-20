plugins {
    id("agentsterm.android.library")
    id("agentsterm.android.compose")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.feature.reminders"
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    api(libs.androidx.activity.compose)
    api(libs.androidx.compose.foundation)
    api(libs.androidx.compose.runtime)
    api(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.animation)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.runtime.saveable)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.lifecycle.runtime.compose)
    api(project(":core-data"))
    api(project(":core-sync"))
    implementation(project(":core-ui"))
    implementation(project(":ui-markdown"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.moshi)
    implementation(libs.okio)
    testImplementation(project(":core-testing"))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.androidx.core)
    debugRuntimeOnly(libs.androidx.compose.ui.test.manifest)
}
