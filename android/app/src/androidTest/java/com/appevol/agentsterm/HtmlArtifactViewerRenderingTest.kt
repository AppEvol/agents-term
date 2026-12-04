package com.appevol.agentsterm

import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.appevol.agentsterm.artifacts.HtmlArtifactViewerDialog
import com.appevol.agentsterm.data.HtmlArtifact
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Renders a page in the real artifact viewer (a WebView inside a Compose dialog) and checks the
 * layout the page sees. Full-height pages (`height: 100%`, `100vh`) are common for slide decks and
 * dashboards, and they collapse to nothing when the WebView reports a zero-height viewport.
 */
// WindowInspector, used to reach the dialog's WebView, needs API 29.
@SdkSuppress(minSdkVersion = 29)
@RunWith(AndroidJUnit4::class)
class HtmlArtifactViewerRenderingTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun fullHeightPageFillsTheViewer() {
        composeRule.setContent {
            HtmlArtifactViewerDialog(
                artifact =
                    HtmlArtifact(id = "art_full_height", tabId = "tab_1", title = "Full height"),
                daemonHost = null,
                loadHtml = { Result.success(FULL_HEIGHT_PAGE) },
                onShare = {},
                onShowMessage = {},
                onDismiss = {},
            )
        }

        var layout = ""
        composeRule.waitUntil(timeoutMillis = 20_000) {
            layout = findViewerWebView()?.let { evaluate(it, LAYOUT_PROBE) }.orEmpty()
            layout.startsWith("\"ready")
        }

        // "ready|<html clientHeight>|<#fill height>|<innerHeight>" in CSS pixels.
        val (clientHeight, fillHeight, innerHeight) =
            layout.trim('"').split('|').drop(1).map { it.toInt() }
        assertTrue("viewport height should be positive: $layout", innerHeight > 200)
        assertEquals("html height: $layout", innerHeight, clientHeight)
        assertEquals("height: 100% element: $layout", innerHeight, fillHeight)
    }

    private fun findViewerWebView(): WebView? {
        var found: WebView? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = WindowInspector.getGlobalWindowViews().firstNotNullOfOrNull { it.findWebView() }
        }
        return found
    }

    private fun View.findWebView(): WebView? =
        when (this) {
            is WebView -> this
            is ViewGroup ->
                (0 until childCount).firstNotNullOfOrNull { getChildAt(it).findWebView() }
            else -> null
        }

    private fun evaluate(webView: WebView, script: String): String {
        val done = CountDownLatch(1)
        var result = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            webView.evaluateJavascript(script) { value ->
                result = value.orEmpty()
                done.countDown()
            }
        }
        done.await(5, TimeUnit.SECONDS)
        return result
    }

    private companion object {
        const val FULL_HEIGHT_PAGE =
            """<!DOCTYPE html>
<html><head><meta name="viewport" content="width=device-width, initial-scale=1">
<style>html, body { margin: 0; height: 100%; overflow: hidden; } #fill { height: 100%; }</style>
</head><body><div id="fill">Full height</div></body></html>"""

        const val LAYOUT_PROBE =
            """(function () {
  var fill = document.getElementById('fill');
  if (!fill || document.readyState !== 'complete') return 'loading';
  return 'ready|' + document.documentElement.clientHeight + '|' + fill.offsetHeight + '|' + window.innerHeight;
})()"""
    }
}
