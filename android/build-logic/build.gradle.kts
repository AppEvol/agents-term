plugins {
    `java-gradle-plugin`
    alias(libs.plugins.kotlin.jvm)
}

group = "com.appevol.agentsterm.buildlogic"

dependencies { compileOnly(libs.android.gradle.plugin) }

gradlePlugin {
    plugins {
        register("androidApplication") {
            id = "agentsterm.android.application"
            implementationClass =
                "com.appevol.agentsterm.buildlogic.AndroidApplicationConventionPlugin"
        }
        register("androidLibrary") {
            id = "agentsterm.android.library"
            implementationClass = "com.appevol.agentsterm.buildlogic.AndroidLibraryConventionPlugin"
        }
        register("androidTest") {
            id = "agentsterm.android.test"
            implementationClass = "com.appevol.agentsterm.buildlogic.AndroidTestConventionPlugin"
        }
    }
}
