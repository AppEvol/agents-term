package com.appevol.agentsterm.macrobenchmark

import android.annotation.SuppressLint
import androidx.benchmark.Arguments
import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StartupMacrobenchmark {
    @get:Rule val benchmarkRule = MacrobenchmarkRule()

    @Test fun coldStartup() = runColdStartup(CompilationMode.None())

    @Test
    fun coldStartupWithBaselineProfile() =
        runColdStartup(
            CompilationMode.Partial(
                baselineProfileMode = BaselineProfileMode.UseIfAvailable,
                warmupIterations = 2,
            ),
        )

    // Android 15 (API 35) drops broadcasts sent to force-stopped apps unless
    // --include-stopped-packages is passed, which tracing-perfetto-handshake 1.0.x omits for
    // ENABLE_TRACING_COLD_START. Keep Perfetto system tracing + atrace sections active here while
    // disabling the Perfetto SDK broadcast handshake during StartupMode.COLD.
    @SuppressLint("RestrictedApi")
    private fun runColdStartup(compilationMode: CompilationMode) {
        val previousOverride = Arguments.perfettoSdkTracingEnableOverride
        Arguments.perfettoSdkTracingEnableOverride = false
        try {
            benchmarkRule.measureRepeated(
                packageName = TARGET_PACKAGE_NAME,
                metrics = listOf(StartupTimingMetric()),
                compilationMode = compilationMode,
                iterations = 3,
                startupMode = StartupMode.COLD,
                setupBlock = {
                    pressHome()
                },
            ) {
                startActivityAndWait()
            }
        } finally {
            Arguments.perfettoSdkTracingEnableOverride = previousOverride
        }
    }
}
