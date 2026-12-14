package com.appevol.agentsterm.ui

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BenchmarkHarnessGuardTest {
    @Test
    fun benchmarkHarnessIsExcludedAndUnregisteredOutsideBenchmarkBuildType() {
        assertFalse(
            "BENCHMARK_HARNESS_ENABLED must be false in non-benchmark builds",
            BuildConfig.BENCHMARK_HARNESS_ENABLED,
        )

        val app = ApplicationProvider.getApplicationContext<Application>()
        val resolved =
            app.packageManager.queryIntentActivities(
                Intent("com.appevol.agentsterm.BENCHMARK").setPackage(app.packageName),
                0,
            )
        assertTrue(
            "BenchmarkActivity must not be registered in non-benchmark manifests",
            resolved.isEmpty(),
        )

        val benchmarkOnlyClasses =
            listOf(
                "com.appevol.agentsterm.benchmark.BenchmarkActivity",
                "com.appevol.agentsterm.benchmark.BenchmarkAppContainer",
                "com.appevol.agentsterm.benchmark.OfflineBenchmarkApiClient",
                "com.appevol.agentsterm.benchmark.BenchmarkWorkloads",
                "com.appevol.agentsterm.ui.BenchmarkHarnessKt",
                "com.appevol.agentsterm.sync.RepositoryBenchmarkBridge",
            )
        for (className in benchmarkOnlyClasses) {
            val loaded = runCatching { Class.forName(className) }.isSuccess
            assertFalse(
                "$className must not be compiled into non-benchmark builds",
                loaded,
            )
        }
    }
}
