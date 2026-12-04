package com.appevol.agentsterm.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.terminal.GhosttyCellWide
import com.appevol.agentsterm.terminal.GhosttyCursorStyle
import com.appevol.agentsterm.terminal.GhosttyKey
import com.appevol.agentsterm.terminal.GhosttyMods
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtyTabChromeState
import com.appevol.agentsterm.terminal.PtyTabUiState
import com.appevol.agentsterm.terminal.TerminalCell
import com.appevol.agentsterm.terminal.TerminalCellPoint
import com.appevol.agentsterm.terminal.TerminalCursor
import com.appevol.agentsterm.terminal.TerminalFrame
import com.appevol.agentsterm.terminal.TerminalRow
import com.appevol.agentsterm.terminal.TerminalScrollbar
import com.appevol.agentsterm.terminal.TerminalSelection
import com.appevol.agentsterm.terminal.TerminalThemePalette
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp")
class PtyTerminalScreenTest {

    @get:Rule val composeRule = createComposeRule()

    private fun sampleFrame(): TerminalFrame {
        val row0 =
            TerminalRow(
                "user@vm:~$ ls"
                    .map { ch ->
                        TerminalCell(
                            text = ch.toString(),
                            fgArgb = 0xFFE6EDF3.toInt(),
                            bgArgb = 0,
                            styleFlags = 0,
                            wide = GhosttyCellWide.NARROW,
                        )
                    },
            )
        return TerminalFrame(
            cols = 40,
            rows = 8,
            defaultFgArgb = 0xFFE6EDF3.toInt(),
            defaultBgArgb = 0xFF0D1117.toInt(),
            cursorArgb = 0xFF58A6FF.toInt(),
            cursor =
                TerminalCursor(
                    visible = true,
                    inViewport = true,
                    x = 13,
                    y = 0,
                    style = GhosttyCursorStyle.BLOCK,
                    blinking = false,
                    passwordInput = false,
                    wideTail = false,
                ),
            isAlternateScreen = false,
            bellRung = false,
            title = "bash",
            scrollbar = TerminalScrollbar(total = 8, offset = 0, len = 8),
            grid = listOf(row0) + List(7) { TerminalRow.EMPTY },
            revision = 1L,
        )
    }

    @Test
    fun toolbarControlsDispatchExpectedKeysAndCtrlLatch() {
        val sentKeys = mutableListOf<Pair<Int, Int>>()
        var ctrlLatched = false
        var restartCount = 0
        var pasteCount = 0

        composeRule.setContent {
            AgentsTermTheme {
                PtyTerminalContent(
                    uiState =
                        PtyTabUiState(
                            connectionState = PtyConnectionState.EXITED,
                            frame = sampleFrame(),
                            exitCode = 0,
                        ),
                    display =
                        PtyTerminalDisplayState(
                            palette = TerminalThemePalette.Dark,
                            fontSizeSp = 13f,
                            ctrlLatched = ctrlLatched,
                            altLatched = false,
                        ),
                    actions =
                        PtyTerminalActions(
                            onToggleCtrl = { ctrlLatched = !ctrlLatched },
                            onSpecialKey = { key, mods, _, _ -> sentKeys.add(key to mods) },
                            onToolbarKey = { key, mods, _ -> sentKeys.add(key to mods) },
                            onPaste = { pasteCount++ },
                            onRestart = { restartCount++ },
                        ),
                )
            }
        }

        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pty_terminal_canvas").assertIsDisplayed()
        composeRule.onNodeWithTag("pty_key_tab").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("pty_key_ctrl_c").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("pty_key_esc").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("pty_key_paste").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("pty_key_up").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("pty_key_ctrl").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("pty_restart_button").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        assertTrue(ctrlLatched)
        assertEquals(1, pasteCount)
        assertEquals(1, restartCount)
        assertEquals(
            listOf(
                GhosttyKey.TAB to GhosttyMods.NONE,
                GhosttyKey.C to GhosttyMods.CTRL,
                GhosttyKey.ESCAPE to GhosttyMods.NONE,
                GhosttyKey.ARROW_UP to GhosttyMods.NONE,
            ),
            sentKeys,
        )
    }

    @Test
    fun imeEnterRoutesToGhosttyEnterAndComposingEmojiUsesCodepointCount() {
        val view = TerminalImeInputView(RuntimeEnvironment.getApplication())
        val committed = mutableListOf<String>()
        val specialKeys = mutableListOf<Int>()
        view.onCommitText = { committed.add(it) }
        view.onSpecialKey = { key, _, _, _ -> specialKeys.add(key) }

        val editorInfo = EditorInfo()
        val ic = view.onCreateInputConnection(editorInfo)

        // API 26+ must disable personalized keyboard learning.
        assertTrue(
            (editorInfo.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0,
        )

        // Newline commit routes to GhosttyKey.ENTER instead of raw LF.
        ic.commitText("\n", 1)
        assertEquals(emptyList<String>(), committed)
        assertEquals(listOf(GhosttyKey.ENTER), specialKeys)

        // Mixed text + CRLF commits text then GhosttyKey.ENTER.
        specialKeys.clear()
        ic.commitText("ls\r\n", 1)
        assertEquals(listOf("ls"), committed)
        assertEquals(listOf(GhosttyKey.ENTER), specialKeys)

        // performEditorAction routes to GhosttyKey.ENTER.
        specialKeys.clear()
        assertTrue(ic.performEditorAction(EditorInfo.IME_ACTION_DONE))
        assertEquals(listOf(GhosttyKey.ENTER), specialKeys)

        // Composing text with surrogate-pair emoji diffs and backspaces by codepoint count.
        committed.clear()
        specialKeys.clear()
        ic.setComposingText("a\uD83D\uDE00", 1)
        assertEquals(listOf("a\uD83D\uDE00"), committed)
        assertEquals(emptyList<Int>(), specialKeys)

        committed.clear()
        ic.setComposingText("a\uD83D\uDE02", 1)
        assertEquals(listOf(GhosttyKey.BACKSPACE), specialKeys)
        assertEquals(listOf("\uD83D\uDE02"), committed)

        committed.clear()
        specialKeys.clear()
        ic.setComposingText("", 1)
        assertEquals(listOf(GhosttyKey.BACKSPACE, GhosttyKey.BACKSPACE), specialKeys)
        assertEquals(emptyList<String>(), committed)

        // deleteSurroundingText handles (0, 0) as no-op and afterLength as DELETE.
        specialKeys.clear()
        ic.deleteSurroundingText(0, 0)
        assertEquals(emptyList<Int>(), specialKeys)
        ic.deleteSurroundingText(0, 1)
        assertEquals(listOf(GhosttyKey.DELETE), specialKeys)

        // deleteSurroundingTextInCodePoints emits exact counts.
        specialKeys.clear()
        ic.deleteSurroundingTextInCodePoints(2, 1)
        assertEquals(
            listOf(GhosttyKey.BACKSPACE, GhosttyKey.BACKSPACE, GhosttyKey.DELETE),
            specialKeys,
        )

        // Handled ACTION_DOWN consumes its matching ACTION_UP without double dispatch.
        specialKeys.clear()
        assertTrue(ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertEquals(listOf(GhosttyKey.ENTER), specialKeys)
    }

    @Test
    fun longPressDragAndHandleDragAutoCopyShowSelectionBarAndTapClears() {
        var selectWordCalls = 0
        val beginHandleDrags = mutableListOf<Boolean>()
        var extendCalls = 0
        var autoCopyCount = 0
        var lineCalls = 0
        var allCalls = 0
        var copyAndClearCalls = 0
        var pasteCalls = 0
        var clearCalls = 0
        var keyboardRequests = 0
        var cellW = 10f
        var cellH = 20f

        var activeFrame by mutableStateOf(sampleFrame())
        var autoCopied by mutableStateOf(false)

        composeRule.setContent {
            AgentsTermTheme {
                PtyTerminalContent(
                    uiState =
                        PtyTabUiState(
                            connectionState = PtyConnectionState.CONNECTED,
                            frame = activeFrame,
                        ),
                    display =
                        PtyTerminalDisplayState(
                            palette = TerminalThemePalette.Dark,
                            fontSizeSp = 13f,
                            selectionAutoCopied = autoCopied,
                        ),
                    actions =
                        PtyTerminalActions(
                            onResize = { _, _, cw, ch ->
                                cellW = cw.toFloat()
                                cellH = ch.toFloat()
                            },
                            onRequestKeyboard = { keyboardRequests++ },
                            onSelectWord = { col, row ->
                                selectWordCalls++
                                activeFrame =
                                    activeFrame.copy(
                                        revision = activeFrame.revision + 1,
                                        selection =
                                            TerminalSelection(
                                                startHandle = TerminalCellPoint(col, row),
                                                endHandle = TerminalCellPoint(col + 2, row),
                                                rowBounds =
                                                    List(activeFrame.rows) { idx ->
                                                        if (idx == row) col..(col + 2) else null
                                                    },
                                            ),
                                    )
                                true
                            },
                            onBeginHandleDrag = { isStart ->
                                beginHandleDrags.add(isStart)
                                true
                            },
                            onExtendSelection = { col, row ->
                                extendCalls++
                                activeFrame =
                                    activeFrame.copy(
                                        revision = activeFrame.revision + 1,
                                        selection =
                                            TerminalSelection(
                                                startHandle = TerminalCellPoint(0, 0),
                                                endHandle = TerminalCellPoint(col, row),
                                                rowBounds =
                                                    List(activeFrame.rows) { idx ->
                                                        if (idx == 0) 0..col else null
                                                    },
                                            ),
                                    )
                                true
                            },
                            onSelectionFinished = {
                                autoCopyCount++
                                autoCopied = true
                            },
                            onSelectLine = { lineCalls++ },
                            onSelectAll = { allCalls++ },
                            onCopySelectionAndClear = { copyAndClearCalls++ },
                            onPaste = { pasteCalls++ },
                            onClearSelection = {
                                clearCalls++
                                autoCopied = false
                                activeFrame =
                                    activeFrame.copy(
                                        revision = activeFrame.revision + 1,
                                        selection = null,
                                    )
                            },
                        ),
                )
            }
        }

        composeRule.waitForIdle()
        val pad = 6f * composeRule.density.density
        // Long-press and drag right across row 0 -> selects and automatically copies on release.
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 2f * cellW, pad + 0.5f * cellH))
            advanceEventTime(700L)
            moveTo(Offset(pad + 8f * cellW, pad + 0.5f * cellH))
            up()
        }
        composeRule.waitForIdle()

        assertEquals(1, selectWordCalls)
        assertTrue("Expected drag to extend selection", extendCalls >= 1)
        assertEquals(1, autoCopyCount)
        assertEquals(0, keyboardRequests)

        // Drag the end teardrop handle rightward -> triggers handle drag and re-copies on release.
        val endHandle = activeFrame.selection!!.endHandle!!
        val handleRadius = 8f * composeRule.density.density
        val endHandleX = pad + (endHandle.col + 1) * cellW + handleRadius * 0.72f
        val endHandleY = pad + (endHandle.row + 1) * cellH + handleRadius * 1.15f
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(endHandleX, endHandleY))
            advanceEventTime(40L)
            moveTo(Offset(endHandleX + 3f * cellW, endHandleY))
            advanceEventTime(40L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(listOf(false), beginHandleDrags)
        assertEquals(2, autoCopyCount)

        // Selection bar is visible and exposes Line, All, Copy, Paste, Clear actions.
        composeRule.onNodeWithTag("pty_selection_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("pty_selection_line").performClick()
        composeRule.onNodeWithTag("pty_selection_all").performClick()
        composeRule.onNodeWithTag("pty_selection_copy").performClick()
        composeRule.onNodeWithTag("pty_selection_paste").performClick()
        composeRule.waitForIdle()
        assertEquals(1, lineCalls)
        assertEquals(1, allCalls)
        assertEquals(1, copyAndClearCalls)
        assertEquals(1, pasteCalls)

        // Tapping outside handles clears selection without popping up the keyboard.
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 5f * cellW, pad + 6f * cellH))
            advanceEventTime(40L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, clearCalls)
        assertEquals(0, keyboardRequests)
        composeRule.onNodeWithTag("pty_selection_bar").assertDoesNotExist()
    }

    @Test
    fun tappingWrappedUrlOpensLinkWithoutOpeningKeyboard() {
        val openedUrls = mutableListOf<String>()
        var keyboardRequests = 0
        var cellW = 10f
        var cellH = 20f

        val row0 =
            TerminalRow(
                cells =
                    "Open https://auth.exam"
                        .map { ch ->
                            TerminalCell(
                                text = ch.toString(),
                                fgArgb = 0xFFE6EDF3.toInt(),
                                bgArgb = 0,
                                styleFlags = 0,
                                wide = GhosttyCellWide.NARROW,
                            )
                        },
                isWrapped = true,
            )
        val row1 =
            TerminalRow(
                cells =
                    "ple.com/login?ok=1 now"
                        .map { ch ->
                            TerminalCell(
                                text = ch.toString(),
                                fgArgb = 0xFFE6EDF3.toInt(),
                                bgArgb = 0,
                                styleFlags = 0,
                                wide = GhosttyCellWide.NARROW,
                            )
                        },
                isWrapContinuation = true,
            )
        val linkFrame =
            sampleFrame().copy(grid = listOf(row0, row1) + List(6) { TerminalRow.EMPTY })

        composeRule.setContent {
            AgentsTermTheme {
                PtyTerminalContent(
                    uiState =
                        PtyTabUiState(
                            connectionState = PtyConnectionState.CONNECTED,
                            frame = linkFrame,
                        ),
                    display = PtyTerminalDisplayState(palette = TerminalThemePalette.Dark),
                    actions =
                        PtyTerminalActions(
                            onResize = { _, _, cw, ch ->
                                cellW = cw.toFloat()
                                cellH = ch.toFloat()
                            },
                            onRequestKeyboard = { keyboardRequests++ },
                            onOpenLink = { openedUrls.add(it) },
                        ),
                )
            }
        }

        composeRule.waitForIdle()
        val pad = 6f * composeRule.density.density
        // Tap inside the wrapped URL on row 0 (col 8 is inside "https://auth.exam").
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 8.5f * cellW, pad + 0.5f * cellH))
            advanceEventTime(40L)
            up()
        }
        composeRule.waitForIdle()

        // Tap inside the wrapped continuation on row 1 (col 4 is inside "ple.com/login?ok=1").
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 4.5f * cellW, pad + 1.5f * cellH))
            advanceEventTime(40L)
            up()
        }
        composeRule.waitForIdle()

        assertEquals(
            listOf(
                "https://auth.example.com/login?ok=1",
                "https://auth.example.com/login?ok=1",
            ),
            openedUrls,
        )
        assertEquals(0, keyboardRequests)

        // Tap on non-link area below links -> opens keyboard as usual.
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 4.5f * cellW, pad + 5.5f * cellH))
            advanceEventTime(40L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, keyboardRequests)
    }

    @Test
    fun emptyLongPressShowsPasteBarTapDismissesAndSemanticsPasteWorks() {
        var showContextMenu by mutableStateOf(false)
        var pasteCalls = 0
        var selectAllCalls = 0
        var dismissCalls = 0
        var keyboardRequests = 0
        var cellW = 10f
        var cellH = 20f

        composeRule.setContent {
            AgentsTermTheme {
                PtyTerminalContent(
                    uiState =
                        PtyTabUiState(
                            connectionState = PtyConnectionState.CONNECTED,
                            frame = sampleFrame(),
                        ),
                    display =
                        PtyTerminalDisplayState(
                            palette = TerminalThemePalette.Dark,
                            showContextMenu = showContextMenu,
                        ),
                    actions =
                        PtyTerminalActions(
                            onResize = { _, _, cw, ch ->
                                cellW = cw.toFloat()
                                cellH = ch.toFloat()
                            },
                            onRequestKeyboard = { keyboardRequests++ },
                            onSelectWord = { _, _ -> true },
                            onSelectionFinished = { showContextMenu = true },
                            onPaste = {
                                pasteCalls++
                                showContextMenu = false
                            },
                            onSelectAll = {
                                selectAllCalls++
                                showContextMenu = false
                            },
                            onDismissContextMenu = {
                                dismissCalls++
                                showContextMenu = false
                            },
                        ),
                )
            }
        }

        composeRule.waitForIdle()
        val pad = 6f * composeRule.density.density

        // Long-press on empty area shows the floating Paste action bar without popping keyboard.
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 4f * cellW, pad + 4f * cellH))
            advanceEventTime(700L)
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pty_paste_bar").assertIsDisplayed()
        assertEquals(0, keyboardRequests)

        // Tapping Paste triggers paste and dismisses the bar.
        composeRule.onNodeWithTag("pty_context_paste").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, pasteCalls)
        composeRule.onNodeWithTag("pty_paste_bar").assertDoesNotExist()

        // Re-open via long-press -> tapping Select all works.
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 4f * cellW, pad + 4f * cellH))
            advanceEventTime(700L)
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pty_context_select_all").assertIsDisplayed().performClick()
        composeRule.waitForIdle()
        assertEquals(1, selectAllCalls)
        composeRule.onNodeWithTag("pty_paste_bar").assertDoesNotExist()

        // Re-open via long-press -> tapping terminal canvas dismisses without opening keyboard.
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 4f * cellW, pad + 4f * cellH))
            advanceEventTime(700L)
            up()
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("pty_paste_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("pty_terminal_canvas").performTouchInput {
            down(Offset(pad + 5f * cellW, pad + 5f * cellH))
            advanceEventTime(40L)
            up()
        }
        composeRule.waitForIdle()
        assertEquals(1, dismissCalls)
        assertEquals(0, keyboardRequests)
        composeRule.onNodeWithTag("pty_paste_bar").assertDoesNotExist()

        // Accessibility / UI-driver SemanticsActions.PasteText routes straight to onPaste.
        composeRule
            .onNodeWithTag("pty_terminal_canvas")
            .performSemanticsAction(SemanticsActions.PasteText)
        composeRule.waitForIdle()
        assertEquals(2, pasteCalls)
    }

    @Test
    fun imeContextMenuHardwareShortcutsAndMultilineCommitRouteToPaste() {
        val view = TerminalImeInputView(RuntimeEnvironment.getApplication())
        val committed = mutableListOf<String>()
        val specialKeys = mutableListOf<Pair<Int, Int>>()
        var clipboardPastes = 0
        val pastedTexts = mutableListOf<String>()

        view.onCommitText = { committed.add(it) }
        view.onSpecialKey = { key, mods, _, _ -> specialKeys.add(key to mods) }
        view.onPasteFromClipboard = { clipboardPastes++ }
        view.onPasteText = { pastedTexts.add(it) }

        val ic = view.onCreateInputConnection(EditorInfo())

        // IME context menu paste actions trigger clipboard paste.
        assertTrue(ic.performContextMenuAction(android.R.id.paste))
        assertTrue(ic.performContextMenuAction(android.R.id.pasteAsPlainText))
        assertEquals(2, clipboardPastes)

        // Hardware KEYCODE_PASTE triggers clipboard paste and consumes matching ACTION_UP.
        assertTrue(ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PASTE)))
        assertTrue(ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PASTE)))
        assertEquals(3, clipboardPastes)

        // Ctrl+Shift+V and Meta+V trigger clipboard paste.
        val ctrlShiftV =
            KeyEvent(
                0L,
                0L,
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_V,
                0,
                KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON,
            )
        assertTrue(ic.sendKeyEvent(ctrlShiftV))
        val metaV =
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, KeyEvent.META_META_ON)
        assertTrue(ic.sendKeyEvent(metaV))
        assertEquals(5, clipboardPastes)
        assertEquals(emptyList<Pair<Int, Int>>(), specialKeys)

        // Plain Ctrl+V still forwards Ctrl+V to the PTY (bash quoted-insert / vim visual block).
        val ctrlV =
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_V, 0, KeyEvent.META_CTRL_ON)
        assertTrue(ic.sendKeyEvent(ctrlV))
        assertEquals(5, clipboardPastes)
        assertEquals(listOf(GhosttyKey.V to GhosttyMods.CTRL), specialKeys)

        // Bare Enter newline commits still emit GhosttyKey.ENTER rather than paste.
        specialKeys.clear()
        ic.commitText("\n", 1)
        ic.commitText("\r\n", 1)
        assertEquals(
            listOf(GhosttyKey.ENTER to GhosttyMods.NONE, GhosttyKey.ENTER to GhosttyMods.NONE),
            specialKeys,
        )
        assertEquals(emptyList<String>(), pastedTexts)

        // Composing text followed by Enter only emits Enter for the trailing newline suffix.
        specialKeys.clear()
        committed.clear()
        ic.setComposingText("pwd", 1)
        ic.commitText("pwd\n", 1)
        assertEquals(listOf("pwd"), committed)
        assertEquals(listOf(GhosttyKey.ENTER to GhosttyMods.NONE), specialKeys)
        assertEquals(emptyList<String>(), pastedTexts)

        // Single-line commit routes directly to onCommitText.
        committed.clear()
        ic.commitText("hello world", 1)
        assertEquals(listOf("hello world"), committed)
        assertEquals(emptyList<String>(), pastedTexts)

        // Multiline or ESC-bearing commits (e.g. Gboard clipboard drawer) route through pasteText.
        specialKeys.clear()
        committed.clear()
        ic.commitText("echo one\necho two", 1)
        ic.commitText("\u001b[201~injected", 1)
        assertEquals(listOf("echo one\necho two", "\u001b[201~injected"), pastedTexts)
        assertEquals(emptyList<String>(), committed)
        assertEquals(emptyList<Pair<Int, Int>>(), specialKeys)
    }

    @Test
    fun readClipboardTextHandlesPlainTextHtmlHttpUriAndIgnoresImageContentUri() {
        val context = RuntimeEnvironment.getApplication()
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        cm.clearPrimaryClip()
        assertEquals("", readClipboardText(context))

        cm.setPrimaryClip(ClipData.newPlainText("cmd", "git status"))
        assertEquals("git status", readClipboardText(context))

        cm.setPrimaryClip(ClipData.newHtmlText("html", "ls -la", "<code>ls -la</code>"))
        assertEquals("ls -la", readClipboardText(context))

        cm.setPrimaryClip(ClipData.newRawUri("url", Uri.parse("https://example.com/path")))
        assertEquals("https://example.com/path", readClipboardText(context))

        cm.setPrimaryClip(
            ClipData(
                "screenshot",
                arrayOf("image/png"),
                ClipData.Item(Uri.parse("content://media/external/images/1")),
            ),
        )
        assertEquals("", readClipboardText(context))
    }

    @Test
    fun rapidFrameUpdatesDoNotRecomposeChromeAndDebouncedSemanticsPublishesAfterSettle() {
        val initialFrame = sampleFrame()
        val chromeFlow =
            MutableStateFlow(
                PtyTabChromeState(
                    connectionState = PtyConnectionState.CONNECTED,
                    defaultBgArgb = initialFrame.defaultBgArgb,
                ),
            )
        val frameFlow = MutableStateFlow<TerminalFrame?>(initialFrame)

        var parentRecompositions = 0
        composeRule.setContent {
            AgentsTermTheme {
                val chrome by chromeFlow.collectAsStateWithLifecycle()
                val frameState = frameFlow.collectAsStateWithLifecycle()
                SideEffect { parentRecompositions++ }
                PtyTerminalContent(
                    chrome = chrome,
                    frameState = frameState,
                    display = PtyTerminalDisplayState(palette = TerminalThemePalette.Dark),
                )
            }
        }
        composeRule.waitForIdle()
        val baselineRecompositions = parentRecompositions

        // Drive 30 consecutive 16ms (60Hz) frames where chrome fields stay constant.
        composeRule.mainClock.autoAdvance = false
        try {
            repeat(30) { i ->
                val row0 =
                    TerminalRow(
                        "burst line #$i"
                            .map { ch ->
                                TerminalCell(
                                    text = ch.toString(),
                                    fgArgb = 0xFFE6EDF3.toInt(),
                                    bgArgb = 0,
                                    styleFlags = 0,
                                    wide = GhosttyCellWide.NARROW,
                                )
                            },
                    )
                frameFlow.value =
                    initialFrame.copy(
                        revision = initialFrame.revision + i + 1,
                        grid = listOf(row0) + List(7) { TerminalRow.EMPTY },
                        detectedLinks = emptyList(),
                    )
                composeRule.mainClock.advanceTimeBy(16L)
            }

            assertEquals(
                "60Hz frame updates must not recompose parent/chrome scope",
                baselineRecompositions,
                parentRecompositions,
            )

            // Wait past the debounced semantics window and verify SemanticsProperties.Text updates
            // so accessibility, E2E tests, and UI driver see the settled terminal output.
            composeRule.mainClock.advanceTimeBy(SEMANTICS_DEBOUNCE_MS * 2 + 200L)
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        val deadline = System.currentTimeMillis() + 3_000L
        var semanticsText = ""
        while (System.currentTimeMillis() < deadline) {
            composeRule.waitForIdle()
            semanticsText =
                composeRule
                    .onAllNodesWithTag("pty_terminal_canvas")
                    .fetchSemanticsNodes(atLeastOneRootRequired = false)
                    .firstOrNull()
                    ?.config
                    ?.getOrNull(SemanticsProperties.Text)
                    ?.joinToString("") { it.text }
                    .orEmpty()
            if (semanticsText.contains("burst line #29")) break
            Thread.sleep(30)
        }
        assertTrue(
            "Expected debounced semantics text to include settled output, got: '$semanticsText'",
            semanticsText.contains("burst line #29"),
        )
    }
}
