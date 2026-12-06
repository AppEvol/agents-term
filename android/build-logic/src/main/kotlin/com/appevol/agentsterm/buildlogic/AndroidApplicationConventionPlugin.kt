package com.appevol.agentsterm.buildlogic

import com.android.build.api.dsl.ApplicationExtension
import org.gradle.api.Plugin
import org.gradle.api.Project

class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.application")
            extensions.configure(ApplicationExtension::class.java) { ext ->
                ext.configureAgentsTermAndroidDefaults()
                ext.defaultConfig.targetSdk = AgentsTermSdk.TARGET_SDK
            }
        }
    }
}
