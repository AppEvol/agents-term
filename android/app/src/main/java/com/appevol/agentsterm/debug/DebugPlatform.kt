package com.appevol.agentsterm.debug

import android.app.Activity
import android.app.Application
import android.util.Base64
import android.widget.Toast
import com.appevol.agentsterm.R
import com.appevol.agentsterm.artifacts.AndroidArtifactPreviewRenderer
import com.appevol.agentsterm.artifacts.ArtifactPreviewRenderer
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Abstraction over process-wide crash-log persistence so tests never touch real files/handlers. */
interface CrashLogPlatform {
    fun install()

    fun hasLastCrash(): Boolean

    fun readLastCrash(): String?

    fun clearLastCrash()
}

/** Abstraction over [ScreenRecordingService] and [ScreenRecorder] side effects. */
interface ScreenRecordingPlatform {
    fun cleanupStale()

    fun stopAndDiscard(reason: String)

    fun discardFinished()

    fun createRecorder(): ScreenRecorder
}

/**
 * Wraps Android framework and process-global debug side effects used by [DebugController] so
 * ViewModel and debug-controller unit tests run deterministically without real OS calls.
 */
interface DebugPlatform {
    val crashLog: CrashLogPlatform
    val recording: ScreenRecordingPlatform
    val deviceInfoSummary: String

    fun clearExportedDebugBundles()

    suspend fun exportDebugBundleZip(payload: DebugDumpUploadRequest): File

    suspend fun collectLogcat(maxLines: Int): String?

    fun currentActivity(): Activity?

    suspend fun captureScreenshot(activity: Activity): String?

    suspend fun showScreenshotToast(activity: Activity)

    fun showControlToast(activity: Activity)

    fun encodeBase64(bytes: ByteArray): String

    fun createUiDriver(): AppUiDriver

    fun createArtifactPreviewRenderer(daemonHost: () -> String): ArtifactPreviewRenderer
}

/** Real Android implementation of [DebugPlatform] backed by [Application] and OS services. */
class AndroidDebugPlatform(
    private val application: Application,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main,
) : DebugPlatform {
    override val crashLog: CrashLogPlatform =
        object : CrashLogPlatform {
            override fun install() = CrashLogStore.install(application)

            override fun hasLastCrash(): Boolean = CrashLogStore.hasLastCrash(application)

            override fun readLastCrash(): String? = CrashLogStore.readLastCrash(application)

            override fun clearLastCrash() = CrashLogStore.clearLastCrash(application)
        }

    override val recording: ScreenRecordingPlatform =
        object : ScreenRecordingPlatform {
            override fun cleanupStale() = ScreenRecordingService.cleanupStaleRecordings(application)

            override fun stopAndDiscard(reason: String) =
                ScreenRecordingService.stopAndDiscard(application, reason)

            override fun discardFinished() = ScreenRecordingService.discardFinished(application)

            override fun createRecorder(): ScreenRecorder =
                AndroidScreenRecorder(
                    context = application,
                    activity = { ForegroundActivityTracker.current() },
                )
        }

    override val deviceInfoSummary: String
        get() = buildDeviceInfoSummary()

    override fun clearExportedDebugBundles() {
        clearExportedDebugBundles(application)
    }

    override suspend fun exportDebugBundleZip(payload: DebugDumpUploadRequest): File =
        exportDebugBundleZip(application, payload)

    override suspend fun collectLogcat(maxLines: Int): String? =
        collectAppLogcat(maxLines = maxLines)

    override fun currentActivity(): Activity? = ForegroundActivityTracker.current()

    override suspend fun captureScreenshot(activity: Activity): String? =
        captureWindowScreenshotBase64(activity)

    override suspend fun showScreenshotToast(activity: Activity) {
        withContext(mainDispatcher) {
            Toast.makeText(activity, R.string.app_state_screenshot_toast, Toast.LENGTH_SHORT).show()
        }
    }

    override fun showControlToast(activity: Activity) {
        Toast.makeText(activity, R.string.app_state_control_toast, Toast.LENGTH_SHORT).show()
    }

    override fun encodeBase64(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.NO_WRAP)

    override fun createUiDriver(): AppUiDriver = createUiDriverWithHeader { UiHeaderMetadata() }

    internal fun createUiDriverWithHeader(readHeader: () -> UiHeaderMetadata): AppUiDriver =
        AndroidUiDriver(
            activity = { ForegroundActivityTracker.current() },
            readHeader = readHeader,
        )

    override fun createArtifactPreviewRenderer(daemonHost: () -> String): ArtifactPreviewRenderer =
        AndroidArtifactPreviewRenderer(
            activity = { ForegroundActivityTracker.current() },
            daemonHost = daemonHost,
        )
}
