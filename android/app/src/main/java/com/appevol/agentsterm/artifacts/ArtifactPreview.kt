package com.appevol.agentsterm.artifacts

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.PixelCopy
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.webkit.WebView
import androidx.annotation.RequiresApi
import androidx.core.graphics.createBitmap
import androidx.core.graphics.drawable.toDrawable
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.appevol.agentsterm.connect.encodeBase64
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.debug.AppStateCommandException
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener

/** One rendering of an HTML artifact in the phone's WebView. */
class ArtifactPreviewCapture(
    val image: ArtifactPreviewImage,
    /** False when the page had not finished loading before the capture. */
    val pageLoaded: Boolean,
    /** Layout the page sees, in CSS pixels; null when the page could not be asked. */
    val viewport: ArtifactPreviewViewport?,
    /** Console output and uncaught script errors, oldest first. */
    val console: List<String>,
    val webViewVersion: String?,
)

class ArtifactPreviewImage(val png: ByteArray, val widthPx: Int, val heightPx: Int)

class ArtifactPreviewViewport(
    val width: Int,
    val height: Int,
    val devicePixelRatio: Double,
    /** Height of the whole document; larger than [height] when the page scrolls. */
    val scrollHeight: Int,
)

/** Renders HTML the way the artifact viewer would, without showing anything to the user. */
fun interface ArtifactPreviewRenderer {
    suspend fun render(html: String, waitMs: Long): ArtifactPreviewCapture
}

/**
 * The `artifact_preview` app-state command: an agent on the VM sends the HTML it is about to
 * register and gets back a screenshot of it in this phone's WebView, plus what the page logged. The
 * preview shows only the agent's own HTML, never the user's screen.
 */
class ArtifactPreviewCommands(
    private val renderer: ArtifactPreviewRenderer,
    private val encodeBase64: (ByteArray) -> String,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    suspend fun handle(args: Map<String, Any?>): Map<String, Any?> {
        val html =
            (args["html"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw AppStateCommandException(
                    "artifact_preview needs a non-empty 'html' string.",
                )
        if (html.length > MAX_HTML_CHARS) {
            throw AppStateCommandException("The HTML exceeds the 2 MB artifact limit.")
        }
        val waitMs =
            ((args["waitMs"] as? Number)?.toLong() ?: DEFAULT_WAIT_MS).coerceIn(0, MAX_WAIT_MS)
        val capture = renderer.render(html, waitMs)
        return mapOf(
            "capturedAt" to clockMs(),
            "pngBase64" to encodeBase64(capture.image.png),
            "widthPx" to capture.image.widthPx,
            "heightPx" to capture.image.heightPx,
            "pageLoaded" to capture.pageLoaded,
            "viewport" to
                capture.viewport?.let {
                    mapOf(
                        "width" to it.width,
                        "height" to it.height,
                        "devicePixelRatio" to it.devicePixelRatio,
                        "scrollHeight" to it.scrollHeight,
                    )
                },
            "console" to capture.console.map { sanitizeDebugText(it) },
            "webViewVersion" to capture.webViewVersion,
        )
    }

    companion object {
        const val COMMAND = "artifact_preview"
        const val DEFAULT_WAIT_MS = 1_500L
        const val MAX_WAIT_MS = 10_000L
        private const val MAX_HTML_CHARS = 2 * 1024 * 1024
    }
}

/**
 * Renders the page in a real WebView inside a window that is laid out like the artifact viewer but
 * fully transparent and untouchable, then copies that window's pixels. The page goes through the
 * same engine, sandbox policy, size and drawing path as the viewer, while nothing changes on the
 * user's screen and their touches and keyboard are left alone.
 */
class AndroidArtifactPreviewRenderer(
    private val activity: () -> Activity?,
    private val daemonHost: () -> String?,
) : ArtifactPreviewRenderer {
    private val oneAtATime = Mutex()

    override suspend fun render(html: String, waitMs: Long): ArtifactPreviewCapture =
        oneAtATime.withLock {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                throw AppStateCommandException("Artifact previews need Android 8 or newer.")
            }
            val raw =
                withContext(Dispatchers.Main) {
                    val host =
                        activity()
                            ?: throw AppStateCommandException(
                                "The app is in the background; previews need it on screen.",
                            )
                    captureOnMain(host, html, waitMs)
                }
            val image =
                withContext(Dispatchers.Default) {
                    try {
                        ArtifactPreviewImage(
                            png = raw.bitmap.toPng(),
                            widthPx = raw.bitmap.width,
                            heightPx = raw.bitmap.height,
                        )
                    } finally {
                        raw.bitmap.recycle()
                    }
                }
            ArtifactPreviewCapture(
                image = image,
                pageLoaded = raw.pageLoaded,
                viewport = raw.viewport,
                console = raw.console,
                webViewVersion = raw.webViewVersion,
            )
        }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun captureOnMain(
        host: Activity,
        html: String,
        waitMs: Long,
    ): RawPreviewCapture {
        val (width, height) = viewerContentSize(host)
        var dialog: Dialog? = null
        var webView: WebView? = null
        try {
            val console = ArrayList<String>()
            val loaded = CompletableDeferred<Unit>()
            val view = WebView(host).also { webView = it }
            ArtifactWebViewPolicy.configureSandboxedWebView(
                webView = view,
                daemonHost = daemonHost(),
                onExternalUrl = {},
                onConsoleMessage = { line ->
                    if (console.size < MAX_CONSOLE_LINES) console += line
                },
                onPageFinished = { loaded.complete(Unit) },
            )
            val window =
                hiddenWindow(host, view, width, height).also { dialog = it }.window
                    ?: throw AppStateCommandException("The preview window could not be created.")
            ArtifactWebViewPolicy.loadIsolatedHtml(view, html)

            val pageLoaded = withTimeoutOrNull(PAGE_LOAD_TIMEOUT_MS) { loaded.await() } != null
            delay(waitMs)
            val viewport = readViewport(view)
            val bitmap =
                copyPixels(window, width, height)
                    ?: throw AppStateCommandException("The preview window could not be captured.")
            return RawPreviewCapture(
                bitmap = bitmap,
                pageLoaded = pageLoaded,
                viewport = viewport,
                console = console.toList(),
                webViewVersion = WebView.getCurrentWebViewPackage()?.versionName,
            )
        } finally {
            runCatching { dialog?.dismiss() }
            runCatching { (webView?.parent as? ViewGroup)?.removeView(webView) }
            runCatching { webView?.destroy() }
        }
    }

    private class RawPreviewCapture(
        val bitmap: Bitmap,
        val pageLoaded: Boolean,
        val viewport: ArtifactPreviewViewport?,
        val console: List<String>,
        val webViewVersion: String?,
    )

    /**
     * Shows [view] in a [width] x [height] window that the compositor draws with zero opacity. The
     * window keeps rendering like any visible one (so scripts, animations and
     * `requestAnimationFrame` run), and [PixelCopy] reads its surface before opacity is applied.
     */
    private fun hiddenWindow(host: Activity, view: WebView, width: Int, height: Int): Dialog {
        val dialog = Dialog(host, android.R.style.Theme_Translucent_NoTitleBar)
        dialog.setCancelable(false)
        dialog.setContentView(
            view,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        dialog.window?.apply {
            setBackgroundDrawable(Color.WHITE.toDrawable())
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            )
            setWindowAnimations(0)
            attributes = attributes.apply {
                alpha = 0f
                gravity = Gravity.TOP or Gravity.START
                this.width = width
                this.height = height
            }
        }
        dialog.show()
        return dialog
    }

    /** Pixel size of the WebView inside the artifact viewer dialog on this screen. */
    private fun viewerContentSize(host: Activity): Pair<Int, Int> {
        val decor = host.window.decorView
        val bars =
            ViewCompat.getRootWindowInsets(decor)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val topBarPx = (VIEWER_TOP_BAR_DP * host.resources.displayMetrics.density).roundToInt()
        val width = decor.width - (bars?.left ?: 0) - (bars?.right ?: 0)
        val height = decor.height - (bars?.top ?: 0) - (bars?.bottom ?: 0) - topBarPx
        if (width <= 0 || height <= 0) {
            throw AppStateCommandException("The app window is not laid out yet; try again.")
        }
        return width to height
    }

    private suspend fun readViewport(view: WebView): ArtifactPreviewViewport? {
        val raw =
            withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                suspendCancellableCoroutine<String?> { cont ->
                    view.evaluateJavascript(VIEWPORT_PROBE) { value ->
                        if (cont.isActive) cont.resume(value)
                    }
                }
            } ?: return null
        return runCatching {
            // evaluateJavascript returns the script's string result as a JSON string literal.
            val json = JSONObject(JSONTokener(raw).nextValue() as String)
            ArtifactPreviewViewport(
                width = json.getInt("w"),
                height = json.getInt("h"),
                devicePixelRatio = json.getDouble("dpr"),
                scrollHeight = json.getInt("scrollH"),
            )
        }
            .getOrNull()
    }

    private suspend fun copyPixels(window: Window, width: Int, height: Int): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        val bitmap = createBitmap(width, height)
        val copied =
            withTimeoutOrNull(COPY_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    try {
                        PixelCopy.request(
                            window,
                            bitmap,
                            { result ->
                                if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
                            },
                            Handler(Looper.getMainLooper()),
                        )
                    } catch (_: IllegalArgumentException) {
                        // The window has no surface yet.
                        if (cont.isActive) cont.resume(false)
                    }
                }
            }
        return bitmap.takeIf { copied == true }
    }

    private fun Bitmap.toPng(): ByteArray =
        ByteArrayOutputStream().use { out ->
            compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }

    private companion object {
        /**
         * Height of the viewer dialog's title bar: a 48dp icon button plus 6dp padding each side.
         */
        const val VIEWER_TOP_BAR_DP = 60
        const val PAGE_LOAD_TIMEOUT_MS = 10_000L
        const val PROBE_TIMEOUT_MS = 2_000L
        const val COPY_TIMEOUT_MS = 3_000L
        const val MAX_CONSOLE_LINES = 50
        const val VIEWPORT_PROBE =
            "JSON.stringify({w: window.innerWidth, h: window.innerHeight, " +
                "dpr: window.devicePixelRatio, scrollH: document.documentElement.scrollHeight})"
    }
}
