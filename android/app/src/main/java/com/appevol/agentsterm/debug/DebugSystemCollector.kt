package com.appevol.agentsterm.debug

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Base64
import android.view.PixelCopy
import android.view.WindowManager
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.appevol.agentsterm.data.DebugDumpUploadRequest
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Persists uncaught Java/Kotlin exceptions into internal app storage so the next launch can attach
 * the crash stack trace to a VM debug dump.
 */
object CrashLogStore {
    private val installed = AtomicBoolean(false)

    private fun crashFile(context: Context): File {
        val dir = File(context.filesDir, "debug")
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "last_crash.txt")
    }

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val content = buildString {
                    appendLine("Timestamp: ${formatIsoUtc(System.currentTimeMillis())}")
                    appendLine("Thread: ${thread.name} (id=${thread.id})")
                    appendLine()
                    append(sanitizeDebugText(sw.toString()))
                }
                crashFile(appContext).writeText(content, Charsets.UTF_8)
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    fun readLastCrash(context: Context): String? {
        val f = crashFile(context)
        if (!f.exists()) return null
        return runCatching { f.readText(Charsets.UTF_8).takeIf { it.isNotBlank() } }.getOrNull()
    }

    fun hasLastCrash(context: Context): Boolean {
        val f = crashFile(context)
        return f.exists() && f.length() > 0L
    }

    fun clearLastCrash(context: Context) {
        runCatching {
            val f = crashFile(context)
            if (f.exists()) f.delete()
        }
    }
}

fun buildDeviceInfoSummary(): String =
    "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})"

suspend fun collectAppLogcat(maxLines: Int = 400): String? =
    withContext(Dispatchers.IO) {
        withTimeoutOrNull(3_000L) {
            runCatching {
                val pid = Process.myPid().toString()
                val proc =
                    ProcessBuilder(
                            "logcat",
                            "-d",
                            "-v",
                            "threadtime",
                            "--pid=$pid",
                            "-t",
                            maxLines.coerceIn(50, 2000).toString(),
                        )
                        .redirectErrorStream(true)
                        .start()
                try {
                    val output =
                        proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    proc.waitFor()
                    sanitizeDebugText(output).takeLast(120_000).takeIf { it.isNotBlank() }
                } finally {
                    proc.destroy()
                }
            }
                .getOrNull()
        }
    }

/**
 * Draws the app's other windows (in z-order) onto a canvas that already shows the Activity window.
 */
private fun drawOverlayWindows(activity: Activity, canvas: Canvas) {
    val decorView = activity.window.decorView
    val origin = IntArray(2).also { decorView.getLocationOnScreen(it) }
    val location = IntArray(2)
    for (root in appWindowRoots(activity)) {
        if (root === decorView) continue
        val params = root.layoutParams as? WindowManager.LayoutParams
        if (params != null && params.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) {
            canvas.drawColor(Color.argb((params.dimAmount.coerceIn(0f, 1f) * 255).toInt(), 0, 0, 0))
        }
        root.getLocationOnScreen(location)
        val saved = canvas.save()
        try {
            canvas.translate(
                (location[0] - origin[0]).toFloat(),
                (location[1] - origin[1]).toFloat(),
            )
            root.draw(canvas)
        } catch (_: Throwable) {
            // A window that cannot be drawn in software is left out rather than failing the
            // capture.
        } finally {
            canvas.restoreToCount(saved)
        }
    }
}

/**
 * True when the Activity window or any visible overlay window (dialog, sheet, popup) currently has
 * [WindowManager.LayoutParams.FLAG_SECURE] set.
 */
internal fun hasSecureWindow(activity: Activity): Boolean {
    val activityFlags = activity.window?.attributes?.flags ?: 0
    if (activityFlags and WindowManager.LayoutParams.FLAG_SECURE != 0) return true
    return appWindowRoots(activity).any { root ->
        val flags = (root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0
        flags and WindowManager.LayoutParams.FLAG_SECURE != 0
    }
}

/**
 * Captures the app (the Activity window plus any dialog, sheet or menu on top of it) as a
 * downscaled Base64 PNG for visual glitch inspection. Returns null safely if no Activity is
 * attached, a visible window has [WindowManager.LayoutParams.FLAG_SECURE] set, or capture fails.
 */
suspend fun captureWindowScreenshotBase64(activity: Activity?): String? {
    if (activity == null || activity.isFinishing || activity.isDestroyed) return null
    val window = activity.window ?: return null
    val decorView = window.decorView
    val width = decorView.width
    val height = decorView.height
    if (width <= 0 || height <= 0) return null
    val isSecure =
        if (Looper.myLooper() == Looper.getMainLooper()) {
            hasSecureWindow(activity)
        } else {
            withContext(Dispatchers.Main.immediate) { hasSecureWindow(activity) }
        }
    if (isSecure) return null

    return runCatching {
        val rawBitmap = createBitmap(width, height)
        val copied =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                withTimeoutOrNull(2_000L) {
                    suspendCancellableCoroutine { cont ->
                        try {
                            PixelCopy.request(
                                window,
                                rawBitmap,
                                { result ->
                                    if (cont.isActive) {
                                        cont.resume(result == PixelCopy.SUCCESS)
                                    }
                                },
                                Handler(Looper.getMainLooper()),
                            )
                        } catch (_: Throwable) {
                            if (cont.isActive) cont.resume(false)
                        }
                    }
                } ?: false
            } else {
                false
            }

        withContext(Dispatchers.Main) {
            val canvas = Canvas(rawBitmap)
            if (!copied) decorView.draw(canvas)
            // Dialogs, bottom sheets and popup menus are separate windows: draw them on top.
            runCatching { drawOverlayWindows(activity, canvas) }
        }

        withContext(Dispatchers.Default) {
            val maxWidth = SCREENSHOT_MAX_WIDTH
            val finalBitmap =
                if (rawBitmap.width > maxWidth) {
                    val scaledHeight =
                        (rawBitmap.height.toFloat() * maxWidth / rawBitmap.width)
                            .toInt()
                            .coerceAtLeast(1)
                    rawBitmap.scale(maxWidth, scaledHeight).also { rawBitmap.recycle() }
                } else {
                    rawBitmap
                }

            try {
                val out = ByteArrayOutputStream()
                finalBitmap.compress(Bitmap.CompressFormat.PNG, 90, out)
                val bytes = out.toByteArray()
                // Guard against unexpectedly huge bitmaps (> 4 MB raw PNG)
                if (bytes.isEmpty() || bytes.size > 4 * 1024 * 1024) {
                    null
                } else {
                    Base64.encodeToString(bytes, Base64.NO_WRAP)
                }
            } finally {
                finalBitmap.recycle()
            }
        }
    }
        .getOrNull()
}

const val DEBUG_DUMPS_DIR = "debug_dumps"

/**
 * Deletes all exported debug ZIP archives in internal storage (`filesDir/debug_dumps/`).
 *
 * @return the number of deleted files.
 */
fun clearExportedDebugBundles(context: Context): Int {
    val dir = File(context.filesDir, DEBUG_DUMPS_DIR)
    if (!dir.isDirectory) return 0
    var deleted = 0
    dir.listFiles()?.forEach { file ->
        if (runCatching { file.delete() }.getOrDefault(false)) {
            deleted++
        }
    }
    return deleted
}

/**
 * Exports a debug dump into a local ZIP archive inside app-private filesDir/debug_dumps/ so the
 * user can share or save it to Google Drive / Files even when the VM is unreachable.
 */
suspend fun exportDebugBundleZip(
    context: Context,
    request: DebugDumpUploadRequest,
): File =
    withContext(Dispatchers.IO) {
        val dir = File(context.filesDir, DEBUG_DUMPS_DIR)
        if (!dir.exists()) dir.mkdirs()

        // Keep only the most recent 10 exported zip archives to avoid filling device storage
        dir.listFiles()
            ?.sortedByDescending { it.lastModified() }
            ?.drop(9)
            ?.forEach { runCatching { it.delete() } }

        val safeId = request.dumpId.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "dump" }
        val zipFile = File(dir, "agentsterm-debug-$safeId.zip")

        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            fun addTextEntry(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }

            addTextEntry("summary.md", buildDebugSummaryMarkdown(request))
            addTextEntry("state.json", request.workspaceStateJson)
            addTextEntry("events.ndjson", request.eventsNdjson)
            val logcat = request.logcat
            if (!logcat.isNullOrBlank()) {
                addTextEntry("logcat.txt", logcat)
            }
            val lastCrash = request.lastCrash
            if (!lastCrash.isNullOrBlank()) {
                addTextEntry("crash.txt", lastCrash)
            }
            val screenshotBase64 = request.screenshotPngBase64
            if (!screenshotBase64.isNullOrBlank()) {
                runCatching {
                    val pngBytes = Base64.decode(screenshotBase64, Base64.DEFAULT)
                    if (pngBytes.isNotEmpty()) {
                        zos.putNextEntry(ZipEntry("screenshot.png"))
                        zos.write(pngBytes)
                        zos.closeEntry()
                    }
                }
            }
        }

        zipFile
    }

fun shareDebugBundleFile(context: Context, zipFile: File) {
    val uri =
        FileProvider.getUriForFile(
            context,
            "${context.packageName}.debugfileprovider",
            zipFile,
        )
    val shareIntent =
        Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "AgentsTerm Debug Dump (${zipFile.name})")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    val chooser =
        Intent.createChooser(shareIntent, "Share or Save Debug Dump").apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    context.startActivity(chooser)
}
