package com.appevol.agentsterm.ui

import android.app.Application
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.di.DefaultAppContainer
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

        val viewModel = MainViewModel(DefaultAppContainer(app))
        var loadThrew = false
        try {
            viewModel.loadOfflineBenchmarkState(WorkspaceState())
        } catch (_: IllegalStateException) {
            loadThrew = true
        }
        assertTrue("loadOfflineBenchmarkState must reject non-benchmark builds", loadThrew)

        var eventThrew = false
        try {
            viewModel.applyOfflineBenchmarkEvent(
                WsServerEvent.MessageDelta(tabId = "t1", messageId = "m1"),
            )
        } catch (_: IllegalStateException) {
            eventThrew = true
        }
        assertTrue("applyOfflineBenchmarkEvent must reject non-benchmark builds", eventThrew)

        var bufferedDeltaThrew = false
        try {
            viewModel.applyOfflineBenchmarkDeltaBuffered(
                WsServerEvent.MessageDelta(tabId = "t1", messageId = "m1"),
            )
        } catch (_: IllegalStateException) {
            bufferedDeltaThrew = true
        }
        assertTrue(
            "applyOfflineBenchmarkDeltaBuffered must reject non-benchmark builds",
            bufferedDeltaThrew,
        )

        var seedPtyThrew = false
        try {
            viewModel.seedOfflinePtyBenchmarkSession(
                "bench-tab-pty",
                "hello\r\n".encodeToByteArray(),
            )
        } catch (_: IllegalStateException) {
            seedPtyThrew = true
        }
        assertTrue("seedOfflinePtyBenchmarkSession must reject non-benchmark builds", seedPtyThrew)

        var injectPtyThrew = false
        try {
            viewModel.injectOfflinePtyBenchmarkOutput(
                "bench-tab-pty",
                "hello\r\n".encodeToByteArray(),
            )
        } catch (_: IllegalStateException) {
            injectPtyThrew = true
        }
        assertTrue(
            "injectOfflinePtyBenchmarkOutput must reject non-benchmark builds",
            injectPtyThrew,
        )
    }
}
