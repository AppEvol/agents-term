package com.appevol.agentsterm.terminal.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLinkDetectorTest {

    private fun rowFromText(
        text: String,
        isWrapped: Boolean = false,
        isWrapContinuation: Boolean = false,
    ): TerminalRow =
        TerminalRow(
            cells =
                text.map { ch ->
                    TerminalCell(
                        text = ch.toString(),
                        fgArgb = 0xFFFFFFFF.toInt(),
                        bgArgb = 0,
                        styleFlags = 0,
                        wide = GhosttyCellWide.NARROW,
                    )
                },
            isWrapped = isWrapped,
            isWrapContinuation = isWrapContinuation,
        )

    private fun frameOf(vararg rows: TerminalRow): TerminalFrame =
        TerminalFrame(
            cols = rows.maxOfOrNull { it.cells.size } ?: 20,
            rows = rows.size,
            defaultFgArgb = 0xFFFFFFFF.toInt(),
            defaultBgArgb = 0xFF000000.toInt(),
            cursorArgb = 0xFFFFFFFF.toInt(),
            cursor =
                TerminalCursor(
                    visible = false,
                    inViewport = false,
                    x = 0,
                    y = 0,
                    style = GhosttyCursorStyle.BLOCK,
                    blinking = false,
                    passwordInput = false,
                    wideTail = false,
                ),
            isAlternateScreen = false,
            bellRung = false,
            title = null,
            scrollbar = TerminalScrollbar(rows.size, 0, rows.size),
            grid = rows.toList(),
            revision = 1L,
        )

    @Test
    fun joinsSoftWrappedUrlAcrossRowsAndMapsSpans() {
        val frame =
            frameOf(
                rowFromText("Open https://accounts.", isWrapped = true),
                rowFromText("google.com/o/oauth2?", isWrapped = true, isWrapContinuation = true),
                rowFromText("code=1234 to sign in.", isWrapContinuation = true),
            )

        val links = TerminalLinkDetector.detectLinks(frame)
        assertEquals(1, links.size)
        val expectedUrl = "https://accounts.google.com/o/oauth2?code=1234"
        assertEquals(expectedUrl, links[0].url)
        assertEquals(
            listOf(
                TerminalLinkSpan(row = 0, startCol = 5, endCol = 21, url = expectedUrl),
                TerminalLinkSpan(row = 1, startCol = 0, endCol = 19, url = expectedUrl),
                TerminalLinkSpan(row = 2, startCol = 0, endCol = 8, url = expectedUrl),
            ),
            links[0].spans,
        )

        assertEquals(expectedUrl, TerminalLinkDetector.findLinkAt(links, col = 6, row = 0)?.url)
        assertEquals(expectedUrl, TerminalLinkDetector.findLinkAt(links, col = 10, row = 1)?.url)
        assertEquals(expectedUrl, TerminalLinkDetector.findLinkAt(links, col = 4, row = 2)?.url)
        assertNull(TerminalLinkDetector.findLinkAt(links, col = 0, row = 0))
        assertNull(TerminalLinkDetector.findLinkAt(links, col = 12, row = 2))
    }

    @Test
    fun trimsUnbalancedPunctuationAndBoxBordersWhileKeepingBalancedParens() {
        val frame =
            frameOf(
                rowFromText("│ (https://example.com/a_(b)), │"),
                rowFromText("See http://localhost:8080/cb?ok=1!"),
            )

        val links = TerminalLinkDetector.detectLinks(frame)
        assertEquals(2, links.size)
        assertEquals("https://example.com/a_(b)", links[0].url)
        assertEquals("http://localhost:8080/cb?ok=1", links[1].url)
    }

    @Test
    fun validatesSafeSchemesOnly() {
        assertTrue(TerminalLinkDetector.isSafeTerminalLinkUrl("https://example.com/login"))
        assertTrue(TerminalLinkDetector.isSafeTerminalLinkUrl("http://127.0.0.1:8080/callback"))
        assertFalse(TerminalLinkDetector.isSafeTerminalLinkUrl("javascript:alert(1)"))
        assertFalse(TerminalLinkDetector.isSafeTerminalLinkUrl("file:///etc/passwd"))
        assertFalse(TerminalLinkDetector.isSafeTerminalLinkUrl("intent://scan/#Intent;end"))
        assertFalse(TerminalLinkDetector.isSafeTerminalLinkUrl("https://"))
        assertNotNull(
            TerminalLinkDetector.extractUrlAtCharOffset(
                "Go to https://example.com/auth now",
                charOffset = 10,
            ),
        )
        assertNull(
            TerminalLinkDetector.extractUrlAtCharOffset(
                "Go to https://example.com/auth now",
                charOffset = 2,
            ),
        )
    }

    @Test
    fun detectsSchemeSplitAcrossSoftWrapAndRejectsColonSlashPaths() {
        val frame =
            frameOf(
                rowFromText("12:34:56 Compiling src/worker.rs:17:9 ok"),
                rowFromText("Link A https:", isWrapped = true),
                rowFromText("//example.com/alpha", isWrapContinuation = true),
                rowFromText("Link B https:/", isWrapped = true),
                rowFromText("/example.com/beta and http://a.test/1", isWrapContinuation = true),
            )

        val links = TerminalLinkDetector.detectLinks(frame)
        assertEquals(
            listOf(
                "https://example.com/alpha",
                "https://example.com/beta",
                "http://a.test/1",
            ),
            links.map { it.url },
        )
        assertEquals(
            "https://example.com/alpha",
            TerminalLinkDetector.findLinkAt(links, col = 12, row = 1)?.url,
        )
        assertEquals(
            "https://example.com/alpha",
            TerminalLinkDetector.findLinkAt(links, col = 2, row = 2)?.url,
        )
        assertEquals(
            "https://example.com/beta",
            TerminalLinkDetector.findLinkAt(links, col = 13, row = 3)?.url,
        )
        assertEquals(
            "https://example.com/beta",
            TerminalLinkDetector.findLinkAt(links, col = 1, row = 4)?.url,
        )
        assertNull(TerminalLinkDetector.findLinkAt(links, col = 20, row = 0))
    }

    @Test
    fun logicalLineWrapsOffscreenIdentifiesTopAndBottomBoundaryWraps() {
        val topContinuation =
            frameOf(
                rowFromText("continuation-top", isWrapped = true, isWrapContinuation = true),
                rowFromText("end-of-top-line", isWrapContinuation = true),
                rowFromText("normal-interior-line"),
                rowFromText("starts-bottom-wrap", isWrapped = true),
            )
        assertTrue(TerminalLinkDetector.logicalLineWrapsOffscreen(topContinuation.grid, row = 0))
        assertTrue(TerminalLinkDetector.logicalLineWrapsOffscreen(topContinuation.grid, row = 1))
        assertFalse(TerminalLinkDetector.logicalLineWrapsOffscreen(topContinuation.grid, row = 2))
        assertTrue(TerminalLinkDetector.logicalLineWrapsOffscreen(topContinuation.grid, row = 3))
    }
}
