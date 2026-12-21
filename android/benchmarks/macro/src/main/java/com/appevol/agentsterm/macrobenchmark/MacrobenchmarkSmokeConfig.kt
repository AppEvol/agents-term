package com.appevol.agentsterm.macrobenchmark

import androidx.test.platform.app.InstrumentationRegistry

private const val ARG_ITERATIONS = "agentsterm.macrobenchmarkIterations"
private const val ARG_SMOKE_MODE = "agentsterm.benchmarkSmoke"
private const val DEFAULT_MACROBENCHMARK_ITERATIONS = 3
private const val SMOKE_MACROBENCHMARK_ITERATIONS = 1

internal fun isBenchmarkSmokeMode(): Boolean =
    InstrumentationRegistry.getArguments()
        .getString(ARG_SMOKE_MODE)
        .equals("true", ignoreCase = true)

internal fun macrobenchmarkIterations(
    defaultIterations: Int = DEFAULT_MACROBENCHMARK_ITERATIONS,
): Int {
    val parsed =
        InstrumentationRegistry.getArguments().getString(ARG_ITERATIONS)?.trim()?.toIntOrNull()
    if (parsed != null && parsed > 0) {
        return parsed
    }
    return if (isBenchmarkSmokeMode()) SMOKE_MACROBENCHMARK_ITERATIONS else defaultIterations
}
