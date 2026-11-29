package com.appevol.agentsterm

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.loadOfflineBenchmarkState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BenchmarkHarnessGuardTest {
    @Test
    fun benchmarkHarnessIsDisabledAndUnregisteredOutsideBenchmarkBuildType() {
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

        val viewModel = MainViewModel(app)
        var threw = false
        try {
            viewModel.loadOfflineBenchmarkState(WorkspaceState())
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("loadOfflineBenchmarkState must reject non-benchmark builds", threw)
    }
}
