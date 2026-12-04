package com.appevol.agentsterm

import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.artifacts.AndroidArtifactPreviewRenderer
import kotlin.math.abs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Renders a page with the hidden artifact preview and checks the pixels it returns. The page uses
 * what real artifacts rely on and what a detached or hidden WebView easily gets wrong: percentage
 * heights, and a canvas painted from `requestAnimationFrame`.
 */
@RunWith(AndroidJUnit4::class)
class ArtifactPreviewRendererTest {
    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun rendersFullHeightLayoutAnimatedCanvasAndConsoleOutput() {
        val renderer =
            AndroidArtifactPreviewRenderer(
                activity = { composeRule.activity },
                daemonHost = { null },
            )
        composeRule.waitForIdle()

        val capture = runBlocking { renderer.render(PAGE, waitMs = 1_000) }

        assertTrue("page should finish loading", capture.pageLoaded)
        val bitmap = BitmapFactory.decodeByteArray(capture.image.png, 0, capture.image.png.size)
        assertEquals(capture.image.widthPx, bitmap.width)
        assertEquals(capture.image.heightPx, bitmap.height)
        assertTrue(
            "preview should be phone sized: ${bitmap.width}x${bitmap.height}",
            bitmap.height > bitmap.width,
        )

        // Top half: a `height: 50%` block. Bottom half: a canvas filled from requestAnimationFrame.
        assertColor("top half", Color.RED, bitmap.getPixel(bitmap.width / 2, bitmap.height / 4))
        assertColor(
            "bottom half",
            Color.BLUE,
            bitmap.getPixel(bitmap.width / 2, bitmap.height * 3 / 4),
        )

        val viewport = capture.viewport
        assertNotNull("viewport", viewport)
        val expectedCssHeight = bitmap.height / viewport!!.devicePixelRatio
        assertTrue(
            "viewport ${viewport.width}x${viewport.height} @${viewport.devicePixelRatio} vs ${bitmap.height}px",
            abs(viewport.height - expectedCssHeight) <= 2,
        )
        assertEquals("the page does not scroll", viewport.height, viewport.scrollHeight)

        assertTrue(
            "console: ${capture.console}",
            capture.console.any { "error: preview-console-check" in it },
        )
        assertTrue("console: ${capture.console}", capture.console.any { "preview-uncaught" in it })
    }

    private fun assertColor(label: String, expected: Int, actual: Int) {
        val close =
            abs(Color.red(expected) - Color.red(actual)) < 16 &&
                abs(Color.green(expected) - Color.green(actual)) < 16 &&
                abs(Color.blue(expected) - Color.blue(actual)) < 16
        assertTrue(
            "$label: expected #${Integer.toHexString(expected)}, got #${Integer.toHexString(actual)}",
            close,
        )
    }

    private companion object {
        const val PAGE =
            """<!DOCTYPE html>
<html><head><meta name="viewport" content="width=device-width, initial-scale=1">
<style>
  html, body { margin: 0; height: 100%; overflow: hidden; background: #fff; }
  #top { height: 50%; background: #f00; }
  canvas { display: block; width: 100%; height: 50%; }
</style></head>
<body><div id="top"></div><canvas id="c"></canvas>
<script>
  console.error('preview-console-check');
  requestAnimationFrame(function () {
    var c = document.getElementById('c');
    c.width = c.clientWidth; c.height = c.clientHeight;
    var ctx = c.getContext('2d');
    ctx.fillStyle = '#00f';
    ctx.fillRect(0, 0, c.width, c.height);
  });
  setTimeout(function () { throw new Error('preview-uncaught'); }, 0);
</script></body></html>"""
    }
}
