plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.dependency.analysis)
}

android { namespace = "com.appevol.agentsterm.terminal.model" }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime.annotation)
    implementation(project(":core-trace"))
    testImplementation(libs.junit)
}
