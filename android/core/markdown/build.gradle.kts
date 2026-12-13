plugins {
    id("agentsterm.android.library")
    alias(libs.plugins.dependency.analysis)
}

android { namespace = "com.appevol.agentsterm.markdown" }

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.runtime.annotation)
    implementation(project(":core-trace"))
    implementation(libs.commonmark)
    implementation(libs.commonmark.ext.autolink)
    implementation(libs.commonmark.ext.gfm.strikethrough)
    implementation(libs.commonmark.ext.gfm.tables)
    implementation(libs.commonmark.ext.task.list.items)
    testImplementation(libs.junit)
}
