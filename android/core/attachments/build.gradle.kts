plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.dependency.analysis)
}

android {
    namespace = "com.appevol.agentsterm.attachments"
    testOptions { unitTests { isIncludeAndroidResources = true } }
}

dependencies {
    api(project(":core-data"))
    api(libs.kotlinx.coroutines.core)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.exifinterface)
    testImplementation(project(":core-testing"))
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.robolectric)
    testRuntimeOnly(libs.androidx.core)
}
