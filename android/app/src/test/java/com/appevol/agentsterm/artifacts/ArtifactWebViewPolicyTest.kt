package com.appevol.agentsterm.artifacts

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Verifies the strict sandbox and isolation policy for the in-app HTML artifact WebView. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ArtifactWebViewPolicyTest {

    @Test
    fun usesOpaqueBaseUrlSoArtifactsRunInNullOrigin() {
        assertNull(
            "Opaque baseUrl (null) ensures about:blank null origin with zero access to daemon host",
            ArtifactWebViewPolicy.OPAQUE_BASE_URL,
        )
    }

    @Test
    fun blocksDaemonOriginHttpLocalhostAndLocalFileSubresources() {
        val daemonHost = "100.64.12.34"

        // Daemon API calls (HTTP or HTTPS) are strictly blocked.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "http://100.64.12.34:7501/api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://100.64.12.34/api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "http://my-vm.ts.net:7501/api/info",
                "my-vm.ts.net",
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://MY-VM.TS.NET/api/info",
                "my-vm.ts.net",
            ),
        )

        // Loopback, link-local, file, content, and cleartext HTTP are blocked.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "http://127.0.0.1:7501/api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://localhost/secret",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://sub.localhost/secret",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://169.254.169.254/latest/meta-data",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("file:///etc/passwd", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "content://com.appevol.agentsterm.debugfileprovider/x",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "http://example.com/script.js",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("javascript:alert(1)", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "agentsterm://connect?host=evil",
                daemonHost,
            ),
        )

        // Public HTTPS CDN resources and safe internal schemes are permitted.
        assertTrue(ArtifactWebViewPolicy.shouldAllowSubresourceRequest("about:blank", daemonHost))
        assertTrue(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "data:image/png;base64,iVBORw0KGgo=",
                daemonHost,
            ),
        )
        assertTrue(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("blob:null/1234-5678", daemonHost),
        )
        assertTrue(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://cdn.jsdelivr.net/npm/chart.js",
                daemonHost,
            ),
        )
    }

    @Test
    fun blocksTailscaleCgnatRfc1918Ipv6PrivateTrailingDotAndNonCanonicalLiterals() {
        val daemonHost = "my-vm.example.com"

        // Tailscale CGNAT (100.64.0.0/10) and .ts.net MagicDNS hosts.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://100.64.0.1/api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://100.100.100.100/",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://100.127.255.254/",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://peer-vm.tail1234.ts.net/api/tabs",
                daemonHost,
            ),
        )
        assertTrue(
            "100.63.x.x is public outside CGNAT",
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://100.63.0.1/", daemonHost),
        )
        assertTrue(
            "100.128.x.x is public outside CGNAT",
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://100.128.0.1/", daemonHost),
        )

        // RFC 1918 private networks and 0.0.0.0/8.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://10.0.0.1/internal",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://172.16.0.1/internal",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://172.31.255.254/internal",
                daemonHost,
            ),
        )
        assertTrue(
            "172.32.x.x is public",
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://172.32.0.1/", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://192.168.1.1/router",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://0.1.2.3/", daemonHost),
        )

        // IPv6 loopback (expanded), link-local, ULA (incl. Tailscale fd7a::), and IPv4-mapped IPv6.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://[0:0:0:0:0:0:0:1]/",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://[fe80::1]/", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://[fd7a:115c:a1e0::1]/api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://[fc00::1]/", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://[::ffff:127.0.0.1]/",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://[::ffff:100.64.1.2]/",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://[::ffff:7f00:1]/",
                daemonHost,
            ),
        )
        assertTrue(
            "Public IPv6 is allowed",
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://[2606:4700:4700::1111]/",
                daemonHost,
            ),
        )

        // Trailing-dot FQDN bypasses.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://localhost./", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://my-vm.example.com./api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "https://peer.tail1234.ts.net./",
                daemonHost,
            ),
        )

        // Non-canonical numeric/hex/octal/shorthand IPv4 literals.
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://2130706433/", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://0x7f000001/", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://0177.0.0.1/", daemonHost),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest("https://127.1/", daemonHost),
        )
    }

    @Test
    fun restrictsGitHubGistExternalLinkToHttpsGistHost() {
        assertTrue(
            ArtifactWebViewPolicy.isSafeGitHubGistUrl(
                "https://gist.github.com/user/0123456789abcdef",
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.isSafeGitHubGistUrl(
                "http://gist.github.com/user/0123456789abcdef",
            ),
        )
        assertFalse(ArtifactWebViewPolicy.isSafeGitHubGistUrl("https://evil.example.com/gist"))
        assertFalse(ArtifactWebViewPolicy.isSafeGitHubGistUrl("javascript:alert(1)"))
        assertFalse(ArtifactWebViewPolicy.isSafeGitHubGistUrl(null))
    }

    @Test
    fun restrictsExternalNavigationToSafeHttpsNonDaemonLinks() {
        val daemonHost = "100.99.88.77"
        assertTrue(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation(
                "https://example.com/docs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation(
                "https://100.99.88.77/api/tabs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation(
                "http://example.com/docs",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation(
                "file:///sdcard/Download/a.html",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation(
                "intent://scan/#Intent;end",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation(
                "agentsterm://connect?host=1.2.3.4",
                daemonHost,
            ),
        )
        assertFalse(
            ArtifactWebViewPolicy.shouldOpenExternalNavigation("javascript:void(0)", daemonHost),
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun configuresWebViewWithStrictSandboxSettings() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)
        try {
            ArtifactWebViewPolicy.configureSandboxedWebView(
                webView = webView,
                daemonHost = "100.64.0.1",
                onExternalUrl = {},
            )
            val settings = webView.settings
            assertTrue(
                "Interactive artifacts need JS inside isolated origin",
                settings.javaScriptEnabled,
            )
            assertFalse("File access must be disabled", settings.allowFileAccess)
            assertFalse("Content provider access must be disabled", settings.allowContentAccess)
            assertFalse(
                "File URL cross-origin access must be disabled",
                settings.allowFileAccessFromFileURLs,
            )
            assertFalse(
                "Universal file URL access must be disabled",
                settings.allowUniversalAccessFromFileURLs,
            )
            assertFalse("DOM storage must be disabled", settings.domStorageEnabled)
            assertFalse("Database storage must be disabled", settings.databaseEnabled)
            assertFalse(
                "Popup windows must be disabled",
                settings.javaScriptCanOpenWindowsAutomatically,
            )
            assertFalse("Multiple windows must be disabled", settings.supportMultipleWindows())
            assertEquals(WebSettings.MIXED_CONTENT_NEVER_ALLOW, settings.mixedContentMode)
            assertEquals(WebSettings.LOAD_NO_CACHE, settings.cacheMode)
        } finally {
            webView.destroy()
        }
    }

    @Test
    fun webViewClientBlocksDaemonSubresourcesAndNonGestureNavigations() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)
        val openedExternal = mutableListOf<String>()
        try {
            ArtifactWebViewPolicy.configureSandboxedWebView(
                webView = webView,
                daemonHost = "100.64.0.1",
                onExternalUrl = { openedExternal += it },
            )
            val client = webView.webViewClient

            val blockedResp =
                client.shouldInterceptRequest(
                    webView,
                    fakeRequest(
                        "http://100.64.0.1:7501/api/tabs",
                        isMainFrame = false,
                        hasGesture = false,
                    ),
                )
            assertNotNull("Daemon request must be intercepted with 403", blockedResp)
            assertEquals(403, blockedResp?.statusCode)

            val allowedCdnResp =
                client.shouldInterceptRequest(
                    webView,
                    fakeRequest(
                        "https://cdn.jsdelivr.net/npm/chart.js",
                        isMainFrame = false,
                        hasGesture = false,
                    ),
                )
            assertNull("Safe HTTPS CDN subresource should pass through", allowedCdnResp)

            // Script-initiated redirect without user gesture must NOT open external browser.
            assertTrue(
                client.shouldOverrideUrlLoading(
                    webView,
                    fakeRequest("https://example.com/auto", isMainFrame = true, hasGesture = false),
                ),
            )
            assertTrue(openedExternal.isEmpty())

            // User-tapped safe HTTPS link opens externally while blocking in-WebView navigation.
            assertTrue(
                client.shouldOverrideUrlLoading(
                    webView,
                    fakeRequest("https://example.com/docs", isMainFrame = true, hasGesture = true),
                ),
            )
            assertEquals(listOf("https://example.com/docs"), openedExternal)
        } finally {
            webView.destroy()
        }
    }

    @Test
    fun sandboxCspBlocksWebSocketsWhilePreservingInlineScriptsStylesAndMedia() {
        val directives =
            ArtifactWebViewPolicy.SANDBOX_CSP.split(';')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .associate { entry ->
                    val tokens = entry.split(Regex("\\s+"))
                    tokens.first() to tokens.drop(1)
                }

        assertEquals(listOf("'none'"), directives["default-src"])
        assertEquals(listOf("'none'"), directives["frame-src"])
        assertEquals(listOf("'none'"), directives["object-src"])
        assertEquals(listOf("'none'"), directives["base-uri"])

        // connect-src must block ws://, wss://, http://, and wildcards while permitting
        // https/data/blob.
        val connectSrc = directives["connect-src"].orEmpty()
        assertTrue("connect-src should allow public https:", "https:" in connectSrc)
        assertTrue("connect-src should allow data:", "data:" in connectSrc)
        assertTrue("connect-src should allow blob:", "blob:" in connectSrc)
        assertFalse("connect-src must block ws:", "ws:" in connectSrc)
        assertFalse("connect-src must block wss:", "wss:" in connectSrc)
        assertFalse("connect-src must block http:", "http:" in connectSrc)
        assertFalse("connect-src must not allow wildcard *", "*" in connectSrc)

        // Inline HTML/CSS/JS/Canvas/SVG artifacts must keep working.
        val scriptSrc = directives["script-src"].orEmpty()
        assertTrue("'unsafe-inline'" in scriptSrc)
        assertTrue("https:" in scriptSrc)
        assertFalse("'unsafe-eval'" in scriptSrc)
        assertFalse("http:" in scriptSrc)

        val styleSrc = directives["style-src"].orEmpty()
        assertTrue("'unsafe-inline'" in styleSrc)
        assertTrue("https:" in styleSrc)
        assertTrue("data:" in styleSrc)

        val imgSrc = directives["img-src"].orEmpty()
        assertTrue("https:" in imgSrc)
        assertTrue("data:" in imgSrc)
        assertTrue("blob:" in imgSrc)
    }

    @Test
    fun injectSandboxCspPlacesMetaBeforeExecutableMarkupAndPreservesDoctype() {
        val cspMeta =
            """<meta http-equiv="Content-Security-Policy" content="${ArtifactWebViewPolicy.SANDBOX_CSP}">"""

        // 1. Standard HTML5 document: injected inside <head> after <!DOCTYPE html>.
        val fullDoc =
            "<!DOCTYPE html>\n<html lang=\"en\">\n<head>\n<style>body{margin:0}</style></head><body>Hi</body></html>"
        val injectedFull = ArtifactWebViewPolicy.injectSandboxCsp(fullDoc)
        assertTrue(injectedFull.startsWith("<!DOCTYPE html>"))
        assertTrue(injectedFull.indexOf("<head>") < injectedFull.indexOf(cspMeta))
        assertTrue(injectedFull.indexOf(cspMeta) < injectedFull.indexOf("<style>"))

        // 2. Bare fragment without <head>: injected before <script>.
        val fragment = "<script>new WebSocket('ws://127.0.0.1:7501/ws')</script><h1>Hi</h1>"
        val injectedFragment = ArtifactWebViewPolicy.injectSandboxCsp(fragment)
        assertTrue(injectedFragment.startsWith(cspMeta))

        // 3. Adversarial comment smuggling (<!-- <head> -->, <!-->, unclosed <!--): never injected
        // inside a comment and always placed before <script>.
        val commentCases =
            listOf(
                "<!-- <head> --><script>new WebSocket('ws://100.64.0.1:7501')</script>",
                "<!DOCTYPE html><!-- <head> --><script>new WebSocket('ws://127.0.0.1:7501')</script>",
                "<!DOCTYPE html><!--><script>new WebSocket('ws://127.0.0.1:7501')</script>--><html><head></head>",
                "<!-- unclosed <head><script>new WebSocket('ws://127.0.0.1:7501')</script>",
                "<!DOCTYPE html><script>new WebSocket('ws://127.0.0.1:7501')</script><html><head></head></html>",
                "<!DOCTYPE html><html a=\"><script>new WebSocket('ws://127.0.0.1:7501')</script>\"><head></head>",
            )
        for (html in commentCases) {
            val injected = ArtifactWebViewPolicy.injectSandboxCsp(html)
            val cspIdx = injected.indexOf(cspMeta)
            val scriptIdx = injected.indexOf("<script>")
            assertTrue("CSP meta missing for: $html", cspIdx >= 0)
            assertTrue("CSP meta must precede <script> for: $html", cspIdx < scriptIdx)
            if (html.startsWith("<!DOCTYPE html>")) {
                assertTrue(
                    "Standards-mode doctype must remain first for: $html",
                    injected.startsWith("<!DOCTYPE html>"),
                )
            }
            val commentIdx = injected.indexOf("<!--")
            if (commentIdx >= 0) {
                assertTrue("CSP meta must not be inside comment for: $html", cspIdx < commentIdx)
            }
        }

        // 4. UTF-8 BOM + doctype preserved.
        val withBom = "\uFEFF<!doctype html><html><head><title>T</title></head></html>"
        val injectedBom = ArtifactWebViewPolicy.injectSandboxCsp(withBom)
        assertTrue(injectedBom.startsWith("\uFEFF<!doctype html>"))
        assertTrue(injectedBom.indexOf(cspMeta) < injectedBom.indexOf("<title>"))
    }

    @Test
    fun loadIsolatedHtmlPassesOpaqueBaseUrlAndInjectedCspToWebView() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val webView = WebView(context)
        try {
            val rawHtml =
                "<!DOCTYPE html><html><head><title>Demo</title></head><body>Ok</body></html>"
            ArtifactWebViewPolicy.loadIsolatedHtml(webView, rawHtml)
            val load = Shadows.shadowOf(webView).lastLoadDataWithBaseURL
            assertNotNull(load)
            assertNull("Must use opaque baseUrl", load.baseUrl)
            assertEquals("text/html", load.mimeType)
            assertEquals("UTF-8", load.encoding)
            assertTrue(load.data.contains("Content-Security-Policy"))
            assertTrue(load.data.contains("connect-src https: data: blob:"))
            assertTrue(load.data.indexOf("Content-Security-Policy") < load.data.indexOf("<title>"))
        } finally {
            webView.destroy()
        }
    }

    private fun fakeRequest(
        url: String,
        isMainFrame: Boolean,
        hasGesture: Boolean,
    ): WebResourceRequest =
        object : WebResourceRequest {
            override fun getUrl(): Uri = Uri.parse(url)

            override fun isForMainFrame(): Boolean = isMainFrame

            override fun isRedirect(): Boolean = false

            override fun hasGesture(): Boolean = hasGesture

            override fun getMethod(): String = "GET"

            override fun getRequestHeaders(): MutableMap<String, String> = mutableMapOf()
        }
}
