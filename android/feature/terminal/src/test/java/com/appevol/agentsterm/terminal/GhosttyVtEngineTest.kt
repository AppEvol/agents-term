package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.terminal.model.GhosttyCellWide
import com.appevol.agentsterm.terminal.model.GhosttyKey
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalCellPoint
import com.appevol.agentsterm.terminal.model.TerminalLinkDetector
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.lang.reflect.Modifier
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32C
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Exercises the real `libghostty-vt` 1.1.0 native library through [GhosttyTerminalEngine] on the
 * host JVM: VT parsing, styled cells, dirty-row batching, WRITE_PTY reply suppression on replay,
 * mode-synchronized key encoding, bracketed paste, alternate screen, and snapshots.
 */
class GhosttyVtEngineTest {

    @Test
    fun rendersStyledCellsAndBatchesDirtyRows() {
        GhosttyTerminalEngine(initialCols = 40, initialRows = 6).use { engine ->
            engine.setThemeColors(TerminalThemePalette.Dark)

            val payload =
                "Hello, \u001b[1;38;2;255;128;0mworld\u001b[0m!\r\n" +
                    "\u001b[4munderlined\u001b[0m \u001b[7minverse\u001b[0m"
            engine.writeVt(payload.encodeToByteArray())

            val frame = engine.captureFrame(forceFull = false)
            assertNotNull("Expected initial dirty frame", frame)
            assertEquals(40, frame!!.cols)
            assertEquals(6, frame.rows)
            assertEquals("Hello, world!", frame.grid[0].toPlainText())
            assertEquals("underlined inverse", frame.grid[1].toPlainText())

            // Verify bold + 24-bit RGB orange on 'w' at col 7 of row 0.
            val wCell = frame.grid[0].cells[7]
            assertEquals("w", wCell.text)
            assertTrue("Expected bold style", wCell.isBold)
            assertEquals(0xFFFF8000.toInt(), wCell.fgArgb)

            // Verify underline on row 1 col 0.
            assertTrue(frame.grid[1].cells[0].hasUnderline)

            // Verify inverse swapped default fg into bg on 'i' at row 1 col 11.
            val invCell = frame.grid[1].cells[11]
            assertEquals("i", invCell.text)
            assertEquals(frame.defaultFgArgb, invCell.bgArgb)
            assertEquals(frame.defaultBgArgb, invCell.fgArgb)

            // Clean state returns null when forceFull is false.
            assertNull(engine.captureFrame(forceFull = false))

            // Writing to a single row updates only that row while preserving row 0.
            engine.writeVt("\r\nline 3".encodeToByteArray())
            val partial = engine.captureFrame(forceFull = false)
            assertNotNull(partial)
            assertEquals("Hello, world!", partial!!.grid[0].toPlainText())
            assertEquals("line 3", partial.grid[2].toPlainText())
        }
    }

    @Test
    fun writePtyRepliesWorkLiveAndAreSuppressedDuringReplay() {
        GhosttyTerminalEngine(initialCols = 80, initialRows = 24).use { engine ->
            // DSR cursor position query (CSI 6 n) generates a CSI row;col R reply.
            val dsr = "\u001b[6n".encodeToByteArray()

            val suppressed = engine.writeVt(dsr, suppressReplies = true)
            assertNull(
                "Replaying historical VT output must suppress outbound WRITE_PTY replies",
                suppressed,
            )

            val live = engine.writeVt(dsr, suppressReplies = false)
            assertNotNull("Live DSR query must produce a WRITE_PTY reply", live)
            assertEquals("\u001b[1;1R", live!!.decodeToString())
        }
    }

    @Test
    fun keyEncoderSynchronizesWithTerminalModes() {
        GhosttyTerminalEngine(initialCols = 80, initialRows = 24).use { engine ->
            // Normal cursor key mode -> CSI A.
            val normalUp = engine.encodeKey(GhosttyKey.ARROW_UP)
            assertEquals("\u001b[A", normalUp?.decodeToString())

            // Application cursor keys (DECCKM, CSI ? 1 h) -> SS3 A (used by less/vim).
            engine.writeVt("\u001b[?1h".encodeToByteArray())
            val appUp = engine.encodeKey(GhosttyKey.ARROW_UP)
            assertEquals("\u001bOA", appUp?.decodeToString())

            // Ctrl+C -> ETX (0x03), Tab -> 0x09, Esc -> 0x1b, Enter -> CR (0x0D).
            assertArrayEquals(
                byteArrayOf(0x03),
                engine.encodeKey(
                    GhosttyKey.C,
                    mods = GhosttyMods.CTRL,
                    utf8 = "c",
                    unshiftedCodepoint = 'c'.code,
                ),
            )
            assertArrayEquals(byteArrayOf(0x09), engine.encodeKey(GhosttyKey.TAB))
            assertArrayEquals(byteArrayOf(0x1B), engine.encodeKey(GhosttyKey.ESCAPE))
            assertArrayEquals(byteArrayOf(0x0D), engine.encodeKey(GhosttyKey.ENTER))

            // Ctrl+@ -> NUL (0x00), Ctrl+^ -> RS (0x1E), Ctrl+_ -> US (0x1F), Ctrl+Shift+- -> US
            // (0x1F).
            assertEquals(GhosttyKey.DIGIT_2, GhosttyKey.fromAsciiChar('@'))
            assertEquals(GhosttyKey.DIGIT_6, GhosttyKey.fromAsciiChar('^'))
            assertEquals(GhosttyKey.MINUS, GhosttyKey.fromAsciiChar('_'))
            assertArrayEquals(
                byteArrayOf(0x00),
                engine.encodeKey(
                    GhosttyKey.fromAsciiChar('@'),
                    mods = GhosttyMods.CTRL,
                    utf8 = "@",
                    unshiftedCodepoint = '@'.code,
                ),
            )
            assertArrayEquals(
                byteArrayOf(0x1E),
                engine.encodeKey(
                    GhosttyKey.fromAsciiChar('^'),
                    mods = GhosttyMods.CTRL,
                    utf8 = "^",
                    unshiftedCodepoint = '^'.code,
                ),
            )
            assertArrayEquals(
                byteArrayOf(0x1F),
                engine.encodeKey(
                    GhosttyKey.fromAsciiChar('_'),
                    mods = GhosttyMods.CTRL,
                    utf8 = "_",
                    unshiftedCodepoint = '_'.code,
                ),
            )
            assertArrayEquals(
                byteArrayOf(0x1F),
                engine.encodeKey(
                    GhosttyKey.MINUS,
                    mods = GhosttyMods.CTRL or GhosttyMods.SHIFT,
                    utf8 = "_",
                    unshiftedCodepoint = '-'.code,
                ),
            )
        }
    }

    @Test
    fun jniBoundsChecksRejectInvalidResizeAndWriteVtArgs() {
        GhosttyTerminalEngine(initialCols = 40, initialRows = 10).use { engine ->
            assertFalse(engine.resize(cols = 0, rows = 10))
            assertFalse(engine.resize(cols = 70_000, rows = 10))
            assertFalse(engine.resize(cols = 40, rows = 70_000))
            // Overflowing offset + length must be rejected safely without crashing.
            assertNull(engine.writeVt(byteArrayOf(0x41, 0x42), offset = Int.MAX_VALUE, length = 2))
        }
    }

    @Test
    fun pasteApiEnforcesSafetyAndBracketedPaste() {
        GhosttyTerminalEngine(initialCols = 80, initialRows = 24).use { engine ->
            assertTrue(engine.isPasteSafe("hello world"))
            assertFalse(engine.isPasteSafe("echo hi\n"))

            // Safe plain paste writes bytes directly.
            assertEquals(
                "hello",
                engine.encodePaste("hello", allowUnsafe = false)?.decodeToString(),
            )

            // Multiline paste outside bracketed paste is rejected unless confirmed.
            assertNull(engine.encodePaste("line1\nline2", allowUnsafe = false))
            assertNotNull(engine.encodePaste("line1\nline2", allowUnsafe = true))

            // With bracketed paste (mode 2004), multiline paste is framed and allowed safely.
            engine.writeVt("\u001b[?2004h".encodeToByteArray())
            val bracketed =
                engine.encodePaste("line1\nline2", allowUnsafe = false)?.decodeToString()
            assertEquals("\u001b[200~line1\nline2\u001b[201~", bracketed)
        }
    }

    @Test
    fun alternateScreenTitleScrollbackAndSnapshotRoundTrip() {
        GhosttyTerminalEngine(initialCols = 40, initialRows = 4).use { engine ->
            engine.writeVt("\u001b]2;My Shell\u0007".encodeToByteArray())
            for (i in 1..10) {
                engine.writeVt("row-$i\r\n".encodeToByteArray())
            }
            val primaryFrame = engine.captureFrame(forceFull = true)!!
            assertFalse(primaryFrame.isAlternateScreen)
            assertEquals("My Shell", primaryFrame.title)
            assertTrue("Expected scrollback rows", primaryFrame.scrollbar.scrollbackRows > 0)
            assertTrue(primaryFrame.scrollbar.isAtBottom)

            // Scroll up into history, then return to bottom.
            engine.scrollViewportDelta(-4)
            val scrolled = engine.captureFrame(forceFull = false)!!
            assertFalse(scrolled.scrollbar.isAtBottom)
            engine.scrollViewportBottom()
            val atBottom = engine.captureFrame(forceFull = false)!!
            assertTrue(atBottom.scrollbar.isAtBottom)

            // Enter alternate screen (like less), verify flag & content, snapshot round-trip.
            engine.writeVt("\u001b[?1049hALT SCREEN CONTENT".encodeToByteArray())
            val altFrame = engine.captureFrame(forceFull = true)!!
            assertTrue(altFrame.isAlternateScreen)
            assertTrue(altFrame.toPlainText().contains("ALT SCREEN CONTENT"))

            val snap = engine.snapshotEncode()
            assertNotNull(snap)
            assertTrue(snap!!.isNotEmpty())

            GhosttyTerminalEngine(initialCols = 20, initialRows = 2).use { restored ->
                assertTrue(restored.snapshotDecode(snap))
                val restoredFrame = restored.captureFrame(forceFull = true)!!
                assertTrue(restoredFrame.isAlternateScreen)
                assertTrue(restoredFrame.toPlainText().contains("ALT SCREEN CONTENT"))
                assertEquals(40, restoredFrame.cols)
                assertEquals(4, restoredFrame.rows)

                // Exit alternate screen returns to the original primary screen.
                restored.writeVt("\u001b[?1049l".encodeToByteArray())
                val backToPrimary = restored.captureFrame(forceFull = true)!!
                assertFalse(backToPrimary.isAlternateScreen)
                assertTrue(backToPrimary.toPlainText().contains("row-10"))
            }
        }
    }

    @Test
    fun selectionWordLineRangeHandlesUnwrapAndScrollbackPersistence() {
        GhosttyTerminalEngine(initialCols = 20, initialRows = 5).use { engine ->
            // Line 0 wraps across rows 0 and 1 ("0123456789abcdefghij" + "klmnop").
            engine.writeVt("0123456789abcdefghijklmnop\r\n".encodeToByteArray())
            engine.writeVt("hello world today\r\n".encodeToByteArray())
            engine.writeVt("final line\r\n".encodeToByteArray())
            val initial = engine.captureFrame(forceFull = true)!!
            assertTrue(initial.grid[0].isWrapped)
            assertTrue(initial.grid[1].isWrapContinuation)
            assertNull(initial.selection)

            // Word selection on "world" (row 2, col 7).
            assertTrue(engine.selectWord(col = 7, row = 2))
            assertEquals("world", engine.getSelectionText())
            val wordFrame = engine.captureFrame(forceFull = false)!!
            val wordSelection = wordFrame.selection!!
            assertEquals(6..10, wordSelection.boundsForRow(2))
            assertEquals(TerminalCellPoint(6, 2), wordSelection.startHandle)
            assertEquals(TerminalCellPoint(10, 2), wordSelection.endHandle)

            // Drag end handle rightward to include " today".
            assertTrue(engine.beginSelectionHandleDrag(isStartHandle = false))
            assertTrue(engine.extendSelection(col = 16, row = 2))
            assertEquals("world today", engine.getSelectionText())

            // Drag start handle leftward to include "hello ".
            assertTrue(engine.beginSelectionHandleDrag(isStartHandle = true))
            assertTrue(engine.extendSelection(col = 0, row = 2))
            assertEquals("hello world today", engine.getSelectionText())

            // Line selection on soft-wrapped row unwraps seamlessly without spurious newline.
            assertTrue(engine.selectLine(col = 2, row = 1))
            assertEquals("0123456789abcdefghijklmnop", engine.getSelectionText())

            // Viewport plain text also unwraps wrapped rows.
            val viewportText = engine.getViewportPlainText()!!
            assertTrue(viewportText.contains("0123456789abcdefghijklmnop\nhello world today"))

            // Push enough lines to scroll the wrapped line into scrollback while keeping selection.
            for (i in 1..6) {
                engine.writeVt("extra-$i\r\n".encodeToByteArray())
            }
            val scrolledFrame = engine.captureFrame(forceFull = false)!!
            assertNotNull(scrolledFrame.selection)
            // Original selected line scrolled off the viewport, so handles are off-screen,
            // yet the tracked selection still holds the full text.
            assertNull(scrolledFrame.selection!!.startHandle)
            assertEquals("0123456789abcdefghijklmnop", engine.getSelectionText())

            // Select all covers scrollback and active rows.
            assertTrue(engine.selectAll())
            val allText = engine.getSelectionText()!!
            assertTrue(allText.contains("0123456789abcdefghijklmnop"))
            assertTrue(allText.contains("extra-6"))

            // Clear selection removes highlight and returns null text.
            engine.clearSelection()
            val clearedFrame = engine.captureFrame(forceFull = false)!!
            assertNull(clearedFrame.selection)
            assertNull(engine.getSelectionText())
        }
    }

    @Test
    fun osc8HyperlinksAndOffscreenWrappedUrlResolutionWork() {
        GhosttyTerminalEngine(initialCols = 24, initialRows = 4).use { engine ->
            val oauthUrl = "https://auth.example.com/oauth2/authorize?client_id=abc123&scope=openid"
            engine.writeVt("Visit $oauthUrl\r\n".encodeToByteArray())
            engine.writeVt(
                "\u001b]8;;https://docs.example.com/login\u001b\\Click here\u001b]8;;\u001b\\\r\n"
                    .encodeToByteArray(),
            )
            // Push one more line so the first row of the wrapped OAuth URL scrolls above viewport.
            engine.writeVt("ready\r\n".encodeToByteArray())

            val frame = engine.captureFrame(forceFull = true)!!
            // Row 0 is now a continuation of the wrapped OAuth URL whose start is in scrollback.
            assertTrue(frame.grid[0].isWrapContinuation)

            val logicalLine = engine.getLogicalLineAtViewport(col = 4, row = 0)
            assertNotNull(logicalLine)
            val resolvedUrl =
                TerminalLinkDetector.extractUrlAtCharOffset(
                    logicalLine!!.text,
                    logicalLine.charOffset,
                )
            assertEquals(oauthUrl, resolvedUrl)

            // Find the row containing "Click here" and verify OSC 8 hyperlink metadata & URI.
            val oscRowIdx = frame.grid.indexOfFirst { it.toPlainText().contains("Click here") }
            assertTrue("Expected OSC 8 row in viewport", oscRowIdx >= 0)
            assertTrue(frame.grid[oscRowIdx].cells[0].hasHyperlink)
            assertEquals(
                "https://docs.example.com/login",
                engine.getHyperlinkUri(col = 0, row = oscRowIdx),
            )
            assertNull(engine.getHyperlinkUri(col = 20, row = oscRowIdx))
        }
    }

    @Test
    fun soaDecoderKeepsPureAsciiRowsComplexFreeAndPreservesWideUtf8AndPlainText() {
        GhosttyTerminalEngine(initialCols = 40, initialRows = 5).use { engine ->
            engine.writeVt("plain ascii line: /tmp/ok\r\n".encodeToByteArray())
            engine.writeVt("日本語 🚀 café\r\n".encodeToByteArray())
            engine.writeVt("   \r\n".encodeToByteArray())

            val frame = engine.captureFrame(forceFull = true)!!
            val asciiRow = frame.grid[0]
            assertNull("Pure ASCII row should not allocate complexTexts", asciiRow.complexTexts)
            assertTrue(asciiRow.hasColon)
            assertTrue(asciiRow.hasSlash)
            assertEquals("plain ascii line: /tmp/ok", asciiRow.toPlainText())

            val unicodeRow = frame.grid[1]
            assertNotNull("Unicode/wide row should populate complexTexts", unicodeRow.complexTexts)
            assertEquals(GhosttyCellWide.WIDE, unicodeRow.wideAt(0))
            assertEquals(GhosttyCellWide.SPACER_TAIL, unicodeRow.wideAt(1))
            assertEquals("日本語 🚀 café", unicodeRow.toPlainText())

            // Frame toPlainText trims trailing blank rows while preserving interior lines.
            assertEquals("plain ascii line: /tmp/ok\n日本語 🚀 café", frame.toPlainText())
        }
    }

    @Test
    fun enforcesMaxGridBoundsOnCreateResizeAndSnapshotDecode() {
        // nativeCreate rejects dimensions outside 1..1024 x 1..512.
        for ((cols, rows) in
            listOf(
                0 to 24,
                -1 to 24,
                80 to 0,
                80 to -1,
                1025 to 24,
                80 to 513,
                65_535 to 65_535,
            )) {
            assertThrows(
                "Expected create rejection for ${cols}x$rows",
                IllegalArgumentException::class.java,
            ) {
                GhosttyTerminalEngine(initialCols = cols, initialRows = rows).close()
            }
        }

        // Exact maximum grid dimensions (1024x512) are accepted.
        GhosttyTerminalEngine(initialCols = 1024, initialRows = 512).use { maxEngine ->
            val maxFrame = maxEngine.captureFrame(forceFull = true)!!
            assertEquals(1024, maxFrame.cols)
            assertEquals(512, maxFrame.rows)
        }

        // nativeResize enforces the exact same 1..1024 x 1..512 cap.
        GhosttyTerminalEngine(initialCols = 40, initialRows = 10).use { engine ->
            engine.writeVt("preserved".encodeToByteArray())
            for ((cols, rows) in
                listOf(
                    0 to 10,
                    -5 to 10,
                    40 to 0,
                    40 to -5,
                    1025 to 10,
                    40 to 513,
                    65_535 to 65_535,
                )) {
                assertFalse(
                    "Expected resize rejection for ${cols}x$rows",
                    engine.resize(cols, rows),
                )
            }
            val unchanged = engine.captureFrame(forceFull = true)!!
            assertEquals(40, unchanged.cols)
            assertEquals(10, unchanged.rows)
            assertEquals("preserved", unchanged.grid[0].toPlainText())

            // Valid resize up to the cap and back succeeds.
            assertTrue(engine.resize(cols = 1024, rows = 512))
            val resized = engine.captureFrame(forceFull = true)!!
            assertEquals(1024, resized.cols)
            assertEquals(512, resized.rows)
            assertTrue(engine.resize(cols = 40, rows = 10))

            // nativeSnapshotDecode rejects crafted snapshots declaring out-of-bounds dimensions
            // without crashing or replacing the active terminal state.
            val validSnapshot = engine.snapshotEncode()!!
            for ((cols, rows) in
                listOf(
                    0 to 10,
                    40 to 0,
                    1025 to 10,
                    40 to 513,
                    65_535 to 65_535,
                )) {
                val oversized = patchSnapshotV1Dimensions(validSnapshot, cols = cols, rows = rows)
                assertFalse(
                    "Expected snapshotDecode rejection for ${cols}x$rows",
                    engine.snapshotDecode(oversized),
                )
            }
            val stillIntact = engine.captureFrame(forceFull = true)!!
            assertEquals(40, stillIntact.cols)
            assertEquals(10, stillIntact.rows)
            assertEquals("preserved", stillIntact.grid[0].toPlainText())
            assertTrue(engine.snapshotDecode(validSnapshot))
        }
    }

    @Test
    fun clampsScrollbackBytesSafelyAcross32And64BitBounds() {
        val defaultScrollback = 4L * 1024L * 1024L
        val minScrollback = 64L * 1024L
        val maxScrollback = 64L * 1024L * 1024L

        val cases =
            listOf(
                0L to defaultScrollback,
                -1L to defaultScrollback,
                Long.MIN_VALUE to defaultScrollback,
                1L to minScrollback,
                (minScrollback - 1L) to minScrollback,
                (512L * 1024L) to (512L * 1024L),
                (1L shl 32) to maxScrollback,
                ((1L shl 32) + 123L) to maxScrollback,
                Long.MAX_VALUE to maxScrollback,
            )

        for ((requested, expected) in cases) {
            GhosttyTerminalEngine(
                    initialCols = 40,
                    initialRows = 4,
                    maxScrollbackBytes = requested,
                )
                .use { engine ->
                    val snapshot = engine.snapshotEncode()!!
                    assertEquals(
                        "Scrollback mismatch for requested=$requested",
                        expected,
                        readSnapshotV1MaxScrollbackBytes(snapshot),
                    )
                }
        }

        // 4 GiB must clamp to 64 MiB (not truncate to 0 on 32-bit or disable scrollback).
        GhosttyTerminalEngine(
                initialCols = 40,
                initialRows = 4,
                maxScrollbackBytes = 1L shl 32,
            )
            .use { engine ->
                for (i in 1..12) {
                    engine.writeVt("line-$i\r\n".encodeToByteArray())
                }
                val frame = engine.captureFrame(forceFull = true)!!
                assertTrue("Expected retained scrollback rows", frame.scrollbar.scrollbackRows > 0)
            }
    }

    @Test
    fun capsPtyReplyBurstAtomicallyWithoutPartialEscapeSequences() {
        GhosttyTerminalEngine(initialCols = 80, initialRows = 24).use { engine ->
            // At cursor (1, 1), each DSR query (CSI 6 n) generates a 6-byte reply: "\u001b[1;1R".
            val dsr = "\u001b[6n"
            val expectedReply = "\u001b[1;1R"
            val maxRepliesIn256KiB = (256 * 1024) / expectedReply.length // 43,690 * 6 = 262,140

            // Large burst within the 256 KiB cap (and above the 16 KiB shrink threshold) succeeds
            // completely and drains cleanly.
            val atCap = engine.writeVt(dsr.repeat(maxRepliesIn256KiB).encodeToByteArray())
            assertNotNull("Reply burst within 256 KiB cap must succeed", atCap)
            assertEquals(maxRepliesIn256KiB * expectedReply.length, atCap!!.size)
            val atCapText = atCap.decodeToString()
            assertTrue(atCapText.startsWith(expectedReply))
            assertTrue(atCapText.endsWith(expectedReply))

            // One extra query crosses 256 KiB (262,146 > 262,144): the entire reply batch must be
            // dropped atomically so no partial escape sequence is ever sent to the shell.
            val overByOne = engine.writeVt(dsr.repeat(maxRepliesIn256KiB + 1).encodeToByteArray())
            assertNull(
                "Reply burst exceeding 256 KiB must drop atomically without partial replies",
                overByOne,
            )

            val hugeBurst = engine.writeVt(dsr.repeat(60_000).encodeToByteArray())
            assertNull("Huge query burst must drop atomically", hugeBurst)

            // Subsequent normal writes continue generating exact replies cleanly.
            val recovered = engine.writeVt(dsr.encodeToByteArray())
            assertNotNull("Terminal replies must recover cleanly after overflow drop", recovered)
            assertEquals(expectedReply, recovered!!.decodeToString())
        }
    }

    @Test
    fun restrictsRawJniClassesToNonPublicVisibilityWithExpectedNativeSurface() {
        val vtClass = Class.forName("com.appevol.agentsterm.terminal.GhosttyVtNative")
        val selClass = Class.forName("com.appevol.agentsterm.terminal.GhosttyVtSelectionNative")

        assertFalse(
            "GhosttyVtNative must not be public",
            Modifier.isPublic(vtClass.modifiers),
        )
        assertFalse(
            "GhosttyVtSelectionNative must not be public",
            Modifier.isPublic(selClass.modifiers),
        )

        val vtNativeCount = vtClass.declaredMethods.count { Modifier.isNative(it.modifiers) }
        val selNativeCount = selClass.declaredMethods.count { Modifier.isNative(it.modifiers) }
        assertEquals(14, vtNativeCount)
        assertEquals(11, selNativeCount)
    }

    private fun findSnapshotV1TerminalRecordOffset(snapshot: ByteArray): Pair<Int, Int> {
        assertTrue("Snapshot shorter than envelope", snapshot.size >= 10)
        assertEquals("GHOSTSNP", snapshot.decodeToString(0, 8))
        val version = ByteBuffer.wrap(snapshot, 8, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertEquals(1, version)

        var pos = 10
        while (snapshot.size - pos >= 10) {
            val header = ByteBuffer.wrap(snapshot, pos, 10).order(ByteOrder.LITTLE_ENDIAN)
            val tag = header.short.toInt() and 0xFFFF
            val payloadLen = header.int
            if (tag == 1) {
                return pos to payloadLen
            }
            pos += 10 + payloadLen
        }
        error("TERMINAL record not found in snapshot")
    }

    private fun readSnapshotV1MaxScrollbackBytes(snapshot: ByteArray): Long {
        val (recordOffset, payloadLen) = findSnapshotV1TerminalRecordOffset(snapshot)
        assertTrue(payloadLen >= 95)
        return ByteBuffer.wrap(snapshot, recordOffset + 10 + 87, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .long
    }

    private fun patchSnapshotV1Dimensions(snapshot: ByteArray, cols: Int, rows: Int): ByteArray {
        val copy = snapshot.copyOf()
        val (recordOffset, payloadLen) = findSnapshotV1TerminalRecordOffset(copy)
        val payloadOffset = recordOffset + 10
        ByteBuffer.wrap(copy, payloadOffset, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(cols.toShort())
            .putShort(rows.toShort())
        val crc = CRC32C()
        crc.update(copy, recordOffset, 6)
        crc.update(copy, payloadOffset, payloadLen)
        ByteBuffer.wrap(copy, recordOffset + 6, 4)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(crc.value.toInt())
        return copy
    }
}
