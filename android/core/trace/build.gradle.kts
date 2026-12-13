plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.dependency.analysis)
}

android { namespace = "com.appevol.agentsterm.trace" }

dependencies {
    api(libs.androidx.tracing)
    testImplementation(libs.junit)
}
