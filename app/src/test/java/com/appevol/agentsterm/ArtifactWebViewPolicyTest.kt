package com.appevol.agentsterm

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.ArtifactWebViewPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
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
                "content://com.aistudio.herdrmobile.k7x2qp.debugfileprovider/x",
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
        assertFalse(
            ArtifactWebViewPolicy.shouldAllowSubresourceRequest(
                "herdr://connect?host=evil",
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
