package com.appevol.agentsterm.buildlogic

import com.android.build.api.dsl.TestExtension
import org.gradle.api.Plugin
import org.gradle.api.Project

class AndroidTestConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.test")
            extensions.configure(TestExtension::class.java) { ext ->
                ext.configureAgentsTermAndroidDefaults()
                ext.defaultConfig.targetSdk = AgentsTermSdk.TARGET_SDK
            }
            configureUtpAdditionalTestOutputToggle()
        }
    }
}
