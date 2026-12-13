package com.appevol.agentsterm.buildlogic

import com.android.build.api.dsl.CommonExtension
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.jetbrains.kotlin.compose.compiler.gradle.ComposeCompilerGradlePluginExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

/**
 * Shared Compose configuration for `:app` and Compose library/feature modules:
 * - Enables Compose build features and applies `config/compose-stability.conf`.
 * - When `-Pagentsterm.composeCompilerReports=true` is passed (CI), forces full-module debug
 *   compilation and emits cache-keyed Compose compiler reports/metrics under
 *   `build/compose_compiler/debug/`.
 */
class AndroidComposeConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("org.jetbrains.kotlin.plugin.compose")

            val commonExt =
                extensions.findByType(CommonExtension::class.java)
                    ?: error(
                        "agentsterm.android.compose must be applied after an Android plugin in $path",
                    )
            commonExt.buildFeatures.compose = true

            extensions.configure(ComposeCompilerGradlePluginExtension::class.java) { ext ->
                ext.stabilityConfigurationFiles.add(
                    rootProject.layout.projectDirectory.file("config/compose-stability.conf"),
                )
            }

            val reportsEnabled =
                providers
                    .gradleProperty("agentsterm.composeCompilerReports")
                    .map { it.equals("true", ignoreCase = true) }
                    .orElse(false)
            val debugReportsDir = layout.buildDirectory.dir("compose_compiler/debug")

            if (reportsEnabled.get()) {
                tasks.withType(KotlinCompile::class.java).configureEach { task ->
                    if (task.name == "compileDebugKotlin") {
                        task.incremental = false
                        task.inputs.property("composeCompilerReportsMode", "full-v1")
                        task.outputs.dir(debugReportsDir)
                        task.compilerOptions.freeCompilerArgs.addAll(
                            debugReportsDir.map { dir ->
                                val outPath = dir.asFile.absolutePath
                                listOf(
                                    "-P",
                                    "plugin:androidx.compose.compiler.plugins.kotlin:reportsDestination=$outPath",
                                    "-P",
                                    "plugin:androidx.compose.compiler.plugins.kotlin:metricsDestination=$outPath",
                                )
                            },
                        )
                    }
                }
                // AGP 9 built-in Kotlin sets `incremental = true` during afterEvaluate; re-apply
                // `incremental = false` afterwards so partial incremental slices never overwrite
                // full-module Compose compiler reports.
                afterEvaluate {
                    tasks.withType(KotlinCompile::class.java).configureEach { task ->
                        if (task.name == "compileDebugKotlin") {
                            task.incremental = false
                        }
                    }
                }
            }
        }
    }
}
