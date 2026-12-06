plugins { id("agentsterm.android.library") }

android { namespace = "com.appevol.agentsterm.trace" }

dependencies {
    api(libs.androidx.tracing.ktx)
    testImplementation(libs.junit)
}
