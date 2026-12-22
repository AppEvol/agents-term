package com.appevol.agentsterm.debug

import com.appevol.agentsterm.data.debug.DebugRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JankStatsTrackerTest {
    @Test
    fun aggregatesFramesPerScreenAndComputesPercentages() {
        val tracker = JankStatsTracker(maxRecentJank = 5)
        tracker.recordFrame(
            durationMs = 8.4,
            isJank = false,
            states = mapOf(JankStatsTracker.STATE_KEY_SCREEN to "workspace:chat"),
            tsMs = 1_000L,
        )
        tracker.recordFrame(
            durationMs = 24.6,
            isJank = true,
            states = mapOf(JankStatsTracker.STATE_KEY_SCREEN to "workspace:chat"),
            tsMs = 1_100L,
        )
        tracker.recordFrame(
            durationMs = 12.0,
            isJank = false,
            states = mapOf(JankStatsTracker.STATE_KEY_SCREEN to "workspace:terminal"),
            tsMs = 1_200L,
        )
        tracker.recordFrame(
            durationMs = 42.3,
            isJank = true,
            states = emptyMap(),
            tsMs = 1_300L,
        )

        val snap = tracker.snapshot()
        assertEquals(4L, snap.totalFrames)
        assertEquals(2L, snap.jankyFrames)
        assertEquals(50.0, snap.jankPercent, 0.01)
        assertEquals(42.3, snap.maxFrameDurationMs, 0.01)
        assertEquals(2, snap.recentJank.size)
        assertEquals("workspace:chat", snap.recentJank[0].screen)
        assertEquals("unknown", snap.recentJank[1].screen)

        val chatStats = requireNotNull(snap.byScreen["workspace:chat"])
        assertEquals(2L, chatStats.totalFrames)
        assertEquals(1L, chatStats.jankyFrames)
        assertEquals(50.0, chatStats.jankPercent, 0.01)
        assertEquals(24.6, chatStats.maxDurationMs, 0.01)

        val map = snap.toMap()
        assertEquals(4L, map["totalFrames"])
        assertEquals(2L, map["jankyFrames"])
        assertEquals(50.0, map["jankPercent"])
        assertTrue(snap.summaryLine().contains("frames=4 janky=2"))
    }

    @Test
    fun boundsRecentJankRingBufferAndRateLimitsSevereLogs() {
        val recorder = DebugRecorder()
        val tracker =
            JankStatsTracker(
                debugRecorder = recorder,
                maxRecentJank = 2,
                severeJankThresholdMs = 50.0,
                logMinIntervalMs = 1_000L,
            )

        // Below threshold: not logged.
        tracker.recordFrame(
            durationMs = 30.0,
            isJank = true,
            states = mapOf("screen" to "workspace:chat"),
            tsMs = 1_000L,
        )
        // First severe jank: logged.
        tracker.recordFrame(
            durationMs = 60.0,
            isJank = true,
            states = mapOf("screen" to "workspace:chat"),
            tsMs = 2_000L,
        )
        // Second severe jank within 1000ms: rate-limited.
        tracker.recordFrame(
            durationMs = 75.0,
            isJank = true,
            states = mapOf("screen" to "workspace:chat"),
            tsMs = 2_500L,
        )
        // Third severe jank after interval: logged again.
        tracker.recordFrame(
            durationMs = 80.0,
            isJank = true,
            states = mapOf("screen" to "workspace:terminal"),
            tsMs = 3_100L,
        )

        val snap = tracker.snapshot()
        assertEquals(2, snap.recentJank.size)
        assertEquals(75.0, snap.recentJank[0].durationMs, 0.01)
        assertEquals(80.0, snap.recentJank[1].durationMs, 0.01)

        val perfLogs = recorder.snapshot().filter { it.category == "perf" }
        assertEquals(2, perfLogs.size)
        assertEquals("jank_frame", perfLogs[0].event)
        assertTrue(perfLogs[0].detail.contains("60.0ms"))
        assertTrue(perfLogs[1].detail.contains("80.0ms"))

        tracker.reset()
        assertEquals(0L, tracker.snapshot().totalFrames)
        assertEquals(0, tracker.snapshot().recentJank.size)
    }
}
