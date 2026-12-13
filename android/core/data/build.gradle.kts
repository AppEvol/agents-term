plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.google.devtools.ksp)
    alias(libs.plugins.dependency.analysis)
}

android { namespace = "com.appevol.agentsterm.data" }

dependencies {
    implementation(project(":core-trace"))
    api(libs.kotlinx.coroutines.core)
    api(libs.moshi)
    implementation(libs.moshi.adapters)
    implementation(libs.okhttp)
    implementation(libs.okio)
    testImplementation(libs.junit)
    "ksp"(libs.moshi.kotlin.codegen)
}
