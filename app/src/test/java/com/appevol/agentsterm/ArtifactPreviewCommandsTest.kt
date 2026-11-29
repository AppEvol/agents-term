package com.appevol.agentsterm

import com.appevol.agentsterm.data.AppStateCommandException
import com.appevol.agentsterm.data.AppStateReporter
import com.appevol.agentsterm.data.AppStateSources
import com.appevol.agentsterm.data.ArtifactPreviewCapture
import com.appevol.agentsterm.data.ArtifactPreviewCommands
import com.appevol.agentsterm.data.ArtifactPreviewImage
import com.appevol.agentsterm.data.ArtifactPreviewViewport
import com.appevol.agentsterm.data.DebugRecorder
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtifactPreviewCommandsTest {
    private val rendered = mutableListOf<Pair<String, Long>>()
    private val commands =
        ArtifactPreviewCommands(
            renderer = { html, waitMs ->
                rendered += html to waitMs
                ArtifactPreviewCapture(
                    image =
                        ArtifactPreviewImage(byteArrayOf(1, 2, 3), widthPx = 1080, heightPx = 2040),
                    pageLoaded = true,
                    viewport =
                        ArtifactPreviewViewport(
                            width = 412,
                            height = 777,
                            devicePixelRatio = 2.625,
                            scrollHeight = 900,
                        ),
                    console =
                        listOf("error: fetch failed Authorization: Bearer secret123 (line 4)"),
                    webViewVersion = "131.0",
                )
            },
            encodeBase64 = { bytes -> bytes.joinToString("-") },
            clockMs = { 42L },
        )

    @Test
    fun returnsTheScreenshotViewportAndSanitizedConsole() = runTest {
        val result = commands.handle(mapOf("html" to "<h1>Deck</h1>", "waitMs" to 2500.0))

        assertEquals(listOf("<h1>Deck</h1>" to 2500L), rendered)
        assertEquals("1-2-3", result["pngBase64"])
        assertEquals(1080, result["widthPx"])
        assertEquals(2040, result["heightPx"])
        assertEquals(true, result["pageLoaded"])
        assertEquals(
            mapOf(
                "width" to 412,
                "height" to 777,
                "devicePixelRatio" to 2.625,
                "scrollHeight" to 900,
            ),
            result["viewport"],
        )
        val console = (result["console"] as List<*>).single() as String
        assertTrue(console, console.startsWith("error: fetch failed"))
        assertFalse(console, "secret123" in console)
        assertEquals("131.0", result["webViewVersion"])
    }

    @Test
    fun usesTheDefaultWaitAndClampsLongOnes() = runTest {
        commands.handle(mapOf("html" to "<p>a</p>"))
        commands.handle(mapOf("html" to "<p>b</p>", "waitMs" to 600_000))
        commands.handle(mapOf("html" to "<p>c</p>", "waitMs" to -5))

        assertEquals(listOf(1_500L, 10_000L, 0L), rendered.map { it.second })
    }

    @Test
    fun rejectsMissingEmptyAndOversizedHtml() = runTest {
        for (args in
            listOf(
                emptyMap(),
                mapOf("html" to "   "),
                mapOf("html" to 7),
                mapOf("html" to "x".repeat(2 * 1024 * 1024 + 1)),
            )) {
            assertThrows(AppStateCommandException::class.java) {
                kotlinx.coroutines.runBlocking { commands.handle(args) }
            }
        }
        assertTrue(rendered.isEmpty())
    }

    @Test
    fun reporterAnnouncesAndRoutesThePreviewCommandOnlyWhenARendererIsPresent() = runTest {
        val sources =
            object : AppStateSources {
                override fun uiState(): Map<String, Any?> = emptyMap()

                override fun workspaceJson(): String = "{}"

                override suspend fun logcat(lines: Int): String = ""

                override fun lastCrash(): String? = null

                override suspend fun screenshotPngBase64(): String = ""

                override suspend fun uploadDump(
                    note: String?,
                    includeScreenshot: Boolean,
                ): Map<String, Any?> = emptyMap()
            }
        fun reporter(preview: ArtifactPreviewCommands?) =
            AppStateReporter(
                recorder = DebugRecorder(),
                sources = sources,
                isEnabled = { true },
                appVersion = "1.0",
                device = "Pixel Test",
                artifactPreview = preview,
            )

        val with = reporter(commands)
        assertTrue(with.helloJson(), "\"artifact_preview\"" in with.helloJson())
        val answer =
            with.handleRequest("req-1", "artifact_preview", mapOf("html" to "<h1>Deck</h1>"))
        assertTrue(answer, "\"ok\":true" in answer && "\"pngBase64\":\"1-2-3\"" in answer)

        val without = reporter(null)
        assertFalse(without.helloJson(), "artifact_preview" in without.helloJson())
        val refused =
            without.handleRequest("req-2", "artifact_preview", mapOf("html" to "<h1>Deck</h1>"))
        assertTrue(refused, "\"ok\":false" in refused && "Unknown command" in refused)
    }
}
