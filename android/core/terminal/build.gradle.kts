plugins { id("agentsterm.android.library") }

android { namespace = "com.appevol.agentsterm.terminal" }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime)
    implementation(project(":core-trace"))
    testImplementation(libs.junit)
}
