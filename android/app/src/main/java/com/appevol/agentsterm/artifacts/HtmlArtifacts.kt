package com.appevol.agentsterm.artifacts

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.os.Build
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.FileProvider
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.PublishArtifactGistResponse
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.sync.AgentsTermApiClient
import java.io.ByteArrayInputStream
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

const val ARTIFACT_VIEWER_BASE_URL = "https://appevol.github.io/agents-term/view/"
private const val ARTIFACT_GIST_PREFIX = "#gist="
private const val SHARED_ARTIFACTS_FOLDER = "shared_artifacts"
private const val SHARED_ARTIFACTS_MAX_AGE_MS = 24L * 60L * 60L * 1000L
private const val ARTIFACT_FILE_PROVIDER_SUFFIX = ".debugfileprovider"
private const val BYTES_PER_KB = 1024.0
private const val BYTES_PER_MB = 1024.0 * 1024.0
private val GIST_ID_REGEX = Regex("^[a-fA-F0-9]{10,64}$")
private val NON_SLUG_CHARS = Regex("[^a-z0-9]+")

/**
 * Helpers for the GitHub Pages HTML artifact viewer (`#gist=<gistId>`, strictly validated 10..64
 * hex chars), size formatting, and safe `.html` export filenames.
 */
object HtmlArtifactCodec {

    fun isValidGistId(gistId: String?): Boolean =
        !gistId.isNullOrBlank() && GIST_ID_REGEX.matches(gistId.trim())

    fun buildGistViewerUrl(
        gistId: String,
        viewerBaseUrl: String = ARTIFACT_VIEWER_BASE_URL,
    ): String? {
        val clean = gistId.trim()
        if (!isValidGistId(clean)) return null
        return "${normalizeViewerBaseUrl(viewerBaseUrl)}$ARTIFACT_GIST_PREFIX$clean"
    }

    fun formatByteSize(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / BYTES_PER_KB)
            else -> String.format(Locale.US, "%.1f MB", safe / BYTES_PER_MB)
        }
    }

    fun sanitizeFilename(title: String, artifactId: String): String {
        val slug =
            NON_SLUG_CHARS.replace(title.lowercase(Locale.US), "-").trim('-').take(48).ifBlank {
                NON_SLUG_CHARS.replace(artifactId.lowercase(Locale.US), "-").trim('-').ifBlank {
                    "artifact"
                }
            }
        return "$slug.html"
    }

    private fun normalizeViewerBaseUrl(raw: String): String {
        val trimmed = raw.trim().substringBefore('#')
        return if (trimmed.endsWith('/')) trimmed else "$trimmed/"
    }
}

/**
 * Caches HTML artifact contents in memory and in the app's cache folder so re-opening or sharing an
 * artifact does not download it again. An artifact's HTML can be replaced on the VM (`artifact
 * update`), so a cached copy is only used while it still matches the artifact's current `sha256`.
 */
class ArtifactContentStore(
    private val cacheDir: File?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val download: suspend (tabId: String, artifactId: String) -> Result<String>,
) {
    private val memoryLock = Any()
    private val memory =
        object : LinkedHashMap<String, String>(MEMORY_CACHE_ENTRIES + 1, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, String>?,
            ): Boolean = size > MEMORY_CACHE_ENTRIES
        }

    private fun memoryKey(artifactId: String, sha256: String?): String =
        if (sha256.isNullOrBlank()) artifactId else "$artifactId@$sha256"

    private fun putMemory(artifactId: String, sha256: String?, html: String) {
        synchronized(memoryLock) { memory[memoryKey(artifactId, sha256)] = html }
    }

    /**
     * Returns the HTML of [artifactId]. [sha256] is the artifact's current content hash; when it is
     * known, a cached copy with a different hash is discarded and downloaded again.
     */
    suspend fun loadContent(
        tabId: String,
        artifactId: String,
        sha256: String? = null,
    ): Result<String> {
        val inMemory = synchronized(memoryLock) { memory[memoryKey(artifactId, sha256)] }
        if (inMemory != null) return Result.success(inMemory)
        val diskFile = cacheFile(artifactId)
        if (diskFile != null) {
            val onDisk =
                withContext(ioDispatcher) {
                    runCatching {
                        diskFile
                            .takeIf { it.isFile }
                            ?.readBytes()
                            ?.takeIf { bytes ->
                                sha256.isNullOrBlank() ||
                                    sha256Hex(bytes).equals(sha256, ignoreCase = true)
                            }
                            ?.toString(Charsets.UTF_8)
                    }
                        .getOrNull()
                }
            if (onDisk != null) {
                putMemory(artifactId, sha256, onDisk)
                return Result.success(onDisk)
            }
        }
        return download(tabId, artifactId).onSuccess { html ->
            putMemory(artifactId, sha256, html)
            if (diskFile != null) {
                withContext(ioDispatcher) {
                    runCatching {
                        val parent = diskFile.parentFile ?: return@runCatching
                        parent.mkdirs()
                        val temp = File.createTempFile("${diskFile.name}.", ".tmp", parent)
                        var renamed = false
                        try {
                            temp.writeText(html, Charsets.UTF_8)
                            renamed = temp.renameTo(diskFile)
                            if (!renamed) {
                                diskFile.writeText(html, Charsets.UTF_8)
                            }
                        } finally {
                            if (!renamed) temp.delete()
                        }
                    }
                }
            }
        }
    }

    private fun cacheFile(artifactId: String): File? {
        val dir = cacheDir ?: return null
        if (!SAFE_ID.matches(artifactId)) return null
        return File(File(dir, CACHE_FOLDER), "$artifactId.html")
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val CACHE_FOLDER = "html_artifacts"
        private const val MEMORY_CACHE_ENTRIES = 16
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
    }
}

/** Coordinates HTML artifact content caching and optional Secret Gist publishing for the UI. */
class HtmlArtifactController(
    cacheDir: File?,
    private val api: AgentsTermApiClient,
    private val readConfig: () -> ConnectionConfig,
    private val onArtifactUpdated: (tabId: String, artifact: HtmlArtifact) -> Unit,
    private val debugRecorder: DebugRecorder? = null,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val contentStore =
        ArtifactContentStore(cacheDir, ioDispatcher) { tabId, artifactId ->
            val cfg = readConfig()
            if (!cfg.isValid) {
                Result.failure(IllegalStateException("Not connected to a VM daemon"))
            } else {
                runCatching { api.downloadArtifactContent(cfg, tabId, artifactId) }
                    .onFailure { err -> if (err is CancellationException) throw err }
            }
        }

    suspend fun loadContent(tabId: String, artifact: HtmlArtifact): Result<String> {
        val currentHash = artifact.sha256
        return contentStore.loadContent(tabId, artifact.id, currentHash)
    }

    suspend fun publishGist(
        tabId: String,
        artifactId: String,
        force: Boolean = false,
    ): Result<PublishArtifactGistResponse> {
        val cfg = readConfig()
        if (!cfg.isValid) {
            return Result.failure(IllegalStateException("Not connected to a VM daemon"))
        }
        debugRecorder?.record(
            "ui",
            "publish_artifact_gist",
            "Publishing artifact=$artifactId in tab=$tabId force=$force",
        )
        return runCatching {
            val resp = api.publishArtifactGist(cfg, tabId, artifactId, force = force)
            onArtifactUpdated(tabId, resp.artifact)
            resp
        }
            .onFailure { err ->
                if (err is CancellationException) throw err
            }
    }
}

/**
 * Writes [html] to a FileProvider-accessible cache file and prunes stale exports older than 24h.
 */
fun exportHtmlArtifactFile(
    context: Context,
    artifact: HtmlArtifact,
    html: String,
    nowMs: Long = System.currentTimeMillis(),
): File {
    val dir = File(context.cacheDir, SHARED_ARTIFACTS_FOLDER).apply { mkdirs() }
    dir.listFiles()?.forEach { old ->
        if (nowMs - old.lastModified() > SHARED_ARTIFACTS_MAX_AGE_MS) old.delete()
    }
    val filename = HtmlArtifactCodec.sanitizeFilename(artifact.title, artifact.id)
    val file = File(dir, filename)
    file.writeText(html, Charsets.UTF_8)
    return file
}

/** Shares an exported `.html` file using Android's native share sheet via [FileProvider]. */
fun shareHtmlArtifactFile(
    context: Context,
    file: File,
    title: String,
    chooserTitle: String,
) {
    val uri =
        FileProvider.getUriForFile(
            context,
            context.packageName + ARTIFACT_FILE_PROVIDER_SUFFIX,
            file,
        )
    val shareIntent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/html"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            clipData = ClipData.newRawUri(file.name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    val chooser =
        Intent.createChooser(shareIntent, chooserTitle).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    context.startActivity(chooser)
}

/** Shares a `#gist=` viewer link via Android's native share sheet. */
fun shareArtifactLink(
    context: Context,
    url: String,
    title: String,
    chooserTitle: String,
) {
    val shareIntent =
        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
            putExtra(Intent.EXTRA_SUBJECT, title)
        }
    val chooser =
        Intent.createChooser(shareIntent, chooserTitle).apply {
            if (context !is Activity) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    context.startActivity(chooser)
}

/**
 * Security policy for the in-app HTML artifact WebView:
 * - Loaded via `loadDataWithBaseURL(baseUrl = null, ...)` so the document executes in an opaque
 *   `about:blank` origin (`origin === "null"`), completely isolated from the daemon host & token.
 * - Zero exposed `@JavascriptInterface` bridges, `allowFileAccess = false`, `allowContentAccess =
 *   false`, no DOM storage / database / geolocation / mixed content / third-party cookies.
 * - Subresource requests are restricted to `https://` (excluding the daemon host and
 *   loopback/link-local addresses) plus internal `about:blank`/`data:`/`blob:`. All `http://`,
 *   `file://`, `content://`, custom schemes, and daemon-targeted requests are blocked with
 *   HTTP 403.
 * - Top-level navigations never load inside the WebView; safe `https://` links may open externally.
 */
object ArtifactWebViewPolicy {

    private const val MAX_CONSOLE_MESSAGE_CHARS = 300

    /**
     * Base URL passed to `WebView.loadDataWithBaseURL` — `null` gives an opaque `about:blank`
     * origin.
     */
    val OPAQUE_BASE_URL: String? = null

    /**
     * Strict CSP injected into sandboxed HTML artifacts before loading in WebView.
     *
     * Preserves inline HTML/CSS/JS/Canvas/SVG and HTTPS CDN capabilities while blocking `ws://` and
     * `wss://` WebSocket connections (which Android's `shouldInterceptRequest` cannot intercept),
     * cleartext `http://` requests, nested frames, plugins, and `<base>` hijacking.
     */
    const val SANDBOX_CSP =
        "default-src 'none'; " +
            "script-src 'unsafe-inline' https: blob:; " +
            "style-src 'unsafe-inline' https: data:; " +
            "img-src https: data: blob:; " +
            "font-src https: data:; " +
            "media-src https: data: blob:; " +
            "worker-src blob:; " +
            "connect-src https: data: blob:; " +
            "frame-src 'none'; " +
            "object-src 'none'; " +
            "base-uri 'none';"

    private const val SANDBOX_CSP_META =
        """<meta http-equiv="Content-Security-Policy" content="$SANDBOX_CSP">"""

    fun normalizeHost(rawHost: String?): String? {
        var stripped = rawHost?.trim().orEmpty()
        when {
            stripped.startsWith("http://", ignoreCase = true) ->
                stripped = stripped.substring("http://".length)
            stripped.startsWith("https://", ignoreCase = true) ->
                stripped = stripped.substring("https://".length)
        }
        val cleaned =
            stripped
                .substringBefore('/')
                .substringBefore('?')
                .substringBefore('#')
                .substringAfterLast('@')
                .trim()
                .takeIf { it.isNotEmpty() } ?: return null
        val withoutBrackets =
            if (cleaned.startsWith("[")) {
                cleaned.substringAfter('[').substringBefore(']')
            } else if (cleaned.count { it == ':' } == 1) {
                cleaned.substringBefore(':')
            } else {
                cleaned
            }
        val withoutZone = withoutBrackets.substringBefore('%')
        return withoutZone.trimEnd('.').lowercase(Locale.US).takeIf { it.isNotEmpty() }
    }

    fun isBlockedHost(host: String?, daemonHost: String?): Boolean {
        val normalized = normalizeHost(host) ?: return true
        val normalizedDaemon = normalizeHost(daemonHost)
        if (normalizedDaemon != null && normalized == normalizedDaemon) return true
        if (isBlockedHostname(normalized)) return true
        if (':' in normalized) return isBlockedIpv6Literal(normalized)
        return isBlockedOrNonCanonicalIpv4(normalized)
    }

    private fun isBlockedHostname(host: String): Boolean =
        host == "localhost" ||
            host.endsWith(".localhost") ||
            host.endsWith(".ts.net") ||
            host.endsWith(".local")

    private fun isBlockedIpv4Bytes(a: Int, b: Int, c: Int, d: Int): Boolean {
        val isUnspecifiedOrLoopback = a == 0 || a == 127
        val isPrivateOrCgnat =
            a == 10 ||
                (a == 100 && b in 64..127) ||
                (a == 172 && b in 16..31) ||
                (a == 192 && b == 168)
        val isLinkLocalOrReserved = (a == 169 && b == 254) || a >= 224
        return isUnspecifiedOrLoopback ||
            isPrivateOrCgnat ||
            isLinkLocalOrReserved ||
            (c < 0 || d < 0)
    }

    private fun isNumericIpv4Label(label: String): Boolean {
        if (label.isEmpty()) return false
        if (label.startsWith("0x") && label.length > 2) {
            return label.drop(2).all { it in '0'..'9' || it in 'a'..'f' }
        }
        return label.all { it in '0'..'9' }
    }

    private fun parseCanonicalIpv4(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val octets = IntArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || (part.length > 1 && part[0] == '0')) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            octets[i] = value
        }
        return octets
    }

    private fun isBlockedOrNonCanonicalIpv4(host: String): Boolean {
        val labels = host.split('.')
        if (labels.none { isNumericIpv4Label(it) }) return false
        if (labels.all { isNumericIpv4Label(it) }) {
            val canonical = parseCanonicalIpv4(host) ?: return true
            return isBlockedIpv4Bytes(canonical[0], canonical[1], canonical[2], canonical[3])
        }
        return false
    }

    private fun isBlockedIpv6Literal(host: String): Boolean {
        val bytes = parseIpv6Bytes(host) ?: return true
        if (isLocalOrPrivateIpv6(bytes)) return true
        if (isIpv4EmbeddedIpv6(bytes)) {
            return isBlockedIpv4Bytes(bytes[12], bytes[13], bytes[14], bytes[15])
        }
        return false
    }

    private fun isLocalOrPrivateIpv6(bytes: IntArray): Boolean {
        val zeroPrefix15 = (0..14).all { bytes[it] == 0 }
        if (zeroPrefix15 && (bytes[15] == 0 || bytes[15] == 1)) return true
        val isLinkLocal = bytes[0] == 0xfe && (bytes[1] and 0xc0) == 0x80
        val isUla = (bytes[0] and 0xfe) == 0xfc
        val isMulticast = bytes[0] == 0xff
        return isLinkLocal || isUla || isMulticast
    }

    private fun isIpv4EmbeddedIpv6(bytes: IntArray): Boolean =
        matchesPrefix(bytes, IPV4_MAPPED_PREFIX) ||
            matchesPrefix(bytes, IPV4_COMPAT_PREFIX) ||
            matchesPrefix(bytes, IPV4_SIIT_PREFIX) ||
            matchesPrefix(bytes, NAT64_WELL_KNOWN_PREFIX) ||
            matchesPrefix(bytes, NAT64_LOCAL_PREFIX)

    private fun matchesPrefix(bytes: IntArray, prefix: IntArray): Boolean {
        for (i in prefix.indices) {
            if (bytes[i] != prefix[i]) return false
        }
        return true
    }

    private val IPV4_MAPPED_PREFIX = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff)
    private val IPV4_COMPAT_PREFIX = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
    private val IPV4_SIIT_PREFIX = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0xff, 0xff, 0, 0)
    private val NAT64_WELL_KNOWN_PREFIX = intArrayOf(0, 0x64, 0xff, 0x9b, 0, 0, 0, 0, 0, 0, 0, 0)
    private val NAT64_LOCAL_PREFIX = intArrayOf(0, 0x64, 0xff, 0x9b, 0, 0x01)

    private fun parseIpv6Bytes(host: String): IntArray? {
        val compressedIdx = host.indexOf("::")
        if (compressedIdx >= 0 && host.indexOf("::", compressedIdx + 2) >= 0) return null
        val leftPart = if (compressedIdx >= 0) host.substring(0, compressedIdx) else host
        val rightPart = if (compressedIdx >= 0) host.substring(compressedIdx + 2) else ""
        val leftGroups =
            parseIpv6Side(leftPart, allowEmbeddedIpv4 = compressedIdx < 0) ?: return null
        val rightGroups = parseIpv6Side(rightPart, allowEmbeddedIpv4 = true) ?: return null
        val totalGroups = leftGroups.size + rightGroups.size
        if (compressedIdx < 0 && totalGroups != 8) return null
        if (compressedIdx >= 0 && totalGroups >= 8) return null
        val groups = IntArray(8)
        for (i in leftGroups.indices) groups[i] = leftGroups[i]
        val rightStart = 8 - rightGroups.size
        for (i in rightGroups.indices) groups[rightStart + i] = rightGroups[i]
        val bytes = IntArray(16)
        for (i in 0..7) {
            bytes[i * 2] = (groups[i] shr 8) and 0xFF
            bytes[i * 2 + 1] = groups[i] and 0xFF
        }
        return bytes
    }

    private fun parseIpv6Side(side: String, allowEmbeddedIpv4: Boolean): List<Int>? {
        if (side.isEmpty()) return emptyList()
        val tokens = side.split(':')
        val groups = ArrayList<Int>(tokens.size + 1)
        for (idx in tokens.indices) {
            val token = tokens[idx]
            if (token.isEmpty()) return null
            if ('.' in token) {
                if (!allowEmbeddedIpv4 || idx != tokens.lastIndex) return null
                val ipv4 = parseCanonicalIpv4(token) ?: return null
                groups.add((ipv4[0] shl 8) or ipv4[1])
                groups.add((ipv4[2] shl 8) or ipv4[3])
            } else {
                if (token.length > 4) return null
                val value = token.toIntOrNull(16) ?: return null
                if (value !in 0..0xFFFF) return null
                groups.add(value)
            }
        }
        return groups
    }

    fun isSafeGitHubGistUrl(url: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
        return parsed.scheme.equals("https", ignoreCase = true) &&
            normalizeHost(parsed.host) == "gist.github.com"
    }

    fun shouldAllowSubresourceRequest(url: String?, daemonHost: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        if (trimmed.isEmpty()) return false
        if (
            trimmed.equals("about:blank", ignoreCase = true) ||
                trimmed.equals("about:srcdoc", ignoreCase = true)
        ) {
            return true
        }
        val lower = trimmed.lowercase(Locale.US)
        if (lower.startsWith("data:")) {
            return true
        }
        if (lower.startsWith("blob:")) {
            val inner = trimmed.substring("blob:".length)
            if (inner.startsWith("null/", ignoreCase = true)) return true
            return isAllowedHttpsUrl(inner, daemonHost)
        }
        return isAllowedHttpsUrl(trimmed, daemonHost)
    }

    private fun isAllowedHttpsUrl(url: String, daemonHost: String?): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host ?: return false
        return !isBlockedHost(host, daemonHost)
    }

    fun shouldOpenExternalNavigation(url: String?, daemonHost: String?): Boolean {
        val trimmed = url?.trim().orEmpty()
        val parsed = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!parsed.scheme.equals("https", ignoreCase = true)) return false
        val host = parsed.host ?: return false
        return !isBlockedHost(host, daemonHost)
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    fun configureSandboxedWebView(
        webView: WebView,
        daemonHost: String?,
        onExternalUrl: (String) -> Unit,
        /** Receives each console line and uncaught script error as `level: message (line N)`. */
        onConsoleMessage: ((String) -> Unit)? = null,
        onPageFinished: (() -> Unit)? = null,
    ) {
        with(webView.settings) {
            // Interactive HTML artifacts require JavaScript; isolation is enforced by opaque
            // origin,
            // zero JS bridges, disabled file/content/storage access, and strict request filtering.
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            domStorageEnabled = false
            databaseEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
            builtInZoomControls = true
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeBrowsingEnabled = true
            }
        }
        runCatching {
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        }
        webView.webChromeClient =
            object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?,
                ) {
                    callback?.invoke(origin, false, false)
                }

                override fun onPermissionRequest(request: PermissionRequest?) {
                    request?.deny()
                }

                override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                    if (message != null && onConsoleMessage != null) {
                        val level = message.messageLevel().name.lowercase(Locale.US)
                        val text = message.message().take(MAX_CONSOLE_MESSAGE_CHARS)
                        onConsoleMessage("$level: $text (line ${message.lineNumber()})")
                    }
                    return super.onConsoleMessage(message)
                }
            }
        webView.webViewClient =
            object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    onPageFinished?.invoke()
                }

                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val requestUrl = request?.url?.toString()
                    if (shouldAllowSubresourceRequest(requestUrl, daemonHost)) {
                        return null
                    }
                    return WebResourceResponse(
                        "text/plain",
                        "utf-8",
                        403,
                        "Forbidden",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0)),
                    )
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val targetUrl = request?.url?.toString()
                    val isUserMainNav = request?.isForMainFrame == true && request.hasGesture()
                    if (
                        isUserMainNav &&
                            targetUrl != null &&
                            shouldOpenExternalNavigation(targetUrl, daemonHost)
                    ) {
                        onExternalUrl(targetUrl)
                    }
                    // Always block in-WebView navigation so the artifact stays sandboxed.
                    return true
                }
            }
    }

    /**
     * Injects [SANDBOX_CSP] as the first `<meta http-equiv="Content-Security-Policy">` before any
     * document markup can execute, while preserving any leading BOM and `<!DOCTYPE ...>` so
     * standards-mode layout (`height: 100%`, `100vh`) is unaffected.
     */
    fun injectSandboxCsp(html: String): String {
        val insertIndex = findCspInsertionIndex(html)
        return buildString(html.length + SANDBOX_CSP_META.length) {
            append(html, 0, insertIndex)
            append(SANDBOX_CSP_META)
            append(html, insertIndex, html.length)
        }
    }

    private fun findCspInsertionIndex(html: String): Int {
        val bomEnd = if (html.startsWith('\uFEFF')) 1 else 0
        var cursor = skipHtmlWhitespace(html, bomEnd)
        var fallback = bomEnd

        val doctypeEnd = scanDoctypeEnd(html, cursor)
        if (doctypeEnd != null) {
            fallback = doctypeEnd
            cursor = skipHtmlWhitespace(html, doctypeEnd)
        }

        val afterHtml = scanSimpleStartTagEnd(html, cursor, "html")
        if (afterHtml != null) {
            cursor = skipHtmlWhitespace(html, afterHtml)
        }

        return scanSimpleStartTagEnd(html, cursor, "head") ?: fallback
    }

    private fun isHtmlWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000C'

    private fun skipHtmlWhitespace(html: String, start: Int): Int {
        var i = start
        while (i < html.length && isHtmlWhitespace(html[i])) i++
        return i
    }

    private fun scanDoctypeEnd(html: String, start: Int): Int? {
        if (!html.regionMatches(start, "<!doctype", 0, 9, ignoreCase = true)) return null
        val next = start + 9
        if (next >= html.length) return null
        val ch = html[next]
        if (!isHtmlWhitespace(ch) && ch != '>') return null
        val close = html.indexOf('>', next)
        return if (close >= 0) close + 1 else null
    }

    private fun scanSimpleStartTagEnd(html: String, start: Int, tagName: String): Int? {
        val prefixLen = 1 + tagName.length
        if (start + prefixLen >= html.length || html[start] != '<') return null
        if (!html.regionMatches(start + 1, tagName, 0, tagName.length, ignoreCase = true)) {
            return null
        }
        val boundary = html[start + prefixLen]
        if (!isHtmlWhitespace(boundary) && boundary != '>') return null
        var i = start + prefixLen
        var quote = '\u0000'
        while (i < html.length) {
            val c = html[i]
            if (c == '<') return null
            if (quote != '\u0000') {
                if (c == quote) quote = '\u0000'
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '>') {
                return i + 1
            }
            i++
        }
        return null
    }

    fun loadIsolatedHtml(webView: WebView, html: String) {
        webView.loadDataWithBaseURL(
            OPAQUE_BASE_URL,
            injectSandboxCsp(html),
            "text/html",
            "UTF-8",
            null,
        )
    }
}
