package com.appevol.agentsterm.buildlogic

import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.Plugin
import org.gradle.api.Project

class AndroidLibraryConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.library")
            extensions.configure(LibraryExtension::class.java) { ext ->
                ext.configureAgentsTermAndroidDefaults()
                ext.testOptions.targetSdk = AgentsTermSdk.TARGET_SDK
            }
            configureAgentsTermUnitTests()
        }
    }
}
