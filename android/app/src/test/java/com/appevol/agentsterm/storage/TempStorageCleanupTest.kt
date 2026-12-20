package com.appevol.agentsterm.storage

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import com.appevol.agentsterm.debug.DEBUG_DUMPS_DIR
import com.appevol.agentsterm.debug.ScreenRecording
import com.appevol.agentsterm.debug.ScreenRecordingService
import com.appevol.agentsterm.debug.ScreenRecordingState
import com.appevol.agentsterm.debug.clearExportedDebugBundles
import com.appevol.agentsterm.debug.exportDebugBundleZip
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.chat.exportInlineImageCacheFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TempStorageCleanupTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        ScreenRecordingService.state.value = ScreenRecordingState.Idle
        ScreenRecordingService.recordingsDir(context).deleteRecursively()
        TestIo.childWithin(context.filesDir, DEBUG_DUMPS_DIR).deleteRecursively()
    }

    @After
    fun tearDown() {
        ScreenRecordingService.state.value = ScreenRecordingState.Idle
        ScreenRecordingService.recordingsDir(context).deleteRecursively()
        TestIo.childWithin(context.filesDir, DEBUG_DUMPS_DIR).deleteRecursively()
    }

    private fun sampleRecording(file: File, finished: Boolean): ScreenRecording =
        ScreenRecording(
            id = "rec12345",
            startedAtMs = 1_000L,
            width = 720,
            height = 1280,
            maxDurationMs = 60_000L,
            fps = 30,
            file = file,
            durationMs = if (finished) 3_000L else null,
            stopReason = if (finished) "stopped" else null,
        )

    @Test
    fun stopAndDiscardDeletesFinishedRecordingAndOrphanMp4s() {
        val dir = ScreenRecordingService.recordingsDir(context).apply { mkdirs() }
        val finishedFile =
            TestIo.childWithin(dir, "rec12345.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val orphanFile =
            TestIo.childWithin(dir, "stale.mp4").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        ScreenRecordingService.state.value =
            ScreenRecordingState.Active(sampleRecording(finishedFile, finished = true))

        ScreenRecordingService.stopAndDiscard(context, "recording_disabled")

        assertEquals(ScreenRecordingState.Idle, ScreenRecordingService.state.value)
        assertFalse(finishedFile.exists())
        assertFalse(orphanFile.exists())
    }

    @Test
    fun cleanupStaleRecordingsDeletesFinishedFilesButPreservesActiveRecording() {
        val dir = ScreenRecordingService.recordingsDir(context).apply { mkdirs() }
        val activeFile =
            TestIo.childWithin(dir, "live.mp4").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        ScreenRecordingService.state.value =
            ScreenRecordingState.Active(sampleRecording(activeFile, finished = false))

        ScreenRecordingService.cleanupStaleRecordings(context)
        assertTrue("Active recording must not be deleted", activeFile.exists())

        // Once no recording is actively running, startup cleanup removes stale files.
        val staleFile =
            TestIo.childWithin(dir, "leftover.mp4").apply { writeBytes(byteArrayOf(9, 9)) }
        ScreenRecordingService.state.value =
            ScreenRecordingState.Active(sampleRecording(activeFile, finished = true))
        ScreenRecordingService.cleanupStaleRecordings(context)

        assertEquals(ScreenRecordingState.Idle, ScreenRecordingService.state.value)
        assertFalse(activeFile.exists())
        assertFalse(staleFile.exists())
    }

    @Test
    fun clearExportedDebugBundlesDeletesAllExportedZips() = runBlocking {
        val request1 =
            DebugDumpUploadRequest(
                dumpId = "dump-1",
                createdAt = 1_700_000_000_000L,
                appVersion = "1.0",
                deviceInfo = "Test Device",
                connectionSummary = "100.71.219.26:7501",
                workspaceStateJson = "{}",
                eventsNdjson = "",
            )
        val request2 = request1.copy(dumpId = "dump-2")
        val zip1 = exportDebugBundleZip(context, request1)
        val zip2 = exportDebugBundleZip(context, request2)
        assertTrue(zip1.exists())
        assertTrue(zip2.exists())

        val deleted = clearExportedDebugBundles(context)
        assertEquals(2, deleted)
        assertFalse(zip1.exists())
        assertFalse(zip2.exists())
        assertEquals(0, clearExportedDebugBundles(context))
    }

    @Test
    fun exportInlineImageCacheFilePrunesStaleFilesAndSanitizesName() {
        val dir =
            TestIo.childWithin(context.cacheDir, "shared_attachments").apply {
                deleteRecursively()
                mkdirs()
            }
        val nowMs = 10_000_000_000L
        val twoDaysAgoMs = nowMs - 2L * 24 * 60 * 60 * 1000
        val staleFile =
            TestIo.childWithin(dir, "old.png").apply {
                writeBytes(byteArrayOf(1))
                setLastModified(twoDaysAgoMs)
            }
        val freshFile =
            TestIo.childWithin(dir, "recent.png").apply {
                writeBytes(byteArrayOf(2))
                setLastModified(nowMs - 60_000L)
            }

        val exported =
            exportInlineImageCacheFile(
                context = context,
                path = "/tmp/my chart (1).png#v2",
                bytes = byteArrayOf(7, 8, 9),
                nowMs = nowMs,
            )

        assertFalse("Stale inline share file should be pruned", staleFile.exists())
        assertTrue("Fresh inline share file should be kept", freshFile.exists())
        assertEquals("inline_my_chart__1_.png", exported.name)
        assertTrue(exported.readBytes().contentEquals(byteArrayOf(7, 8, 9)))
        dir.deleteRecursively()
    }
}
