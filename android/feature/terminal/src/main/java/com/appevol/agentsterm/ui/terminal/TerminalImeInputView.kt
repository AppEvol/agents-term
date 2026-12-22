package com.appevol.agentsterm.ui.terminal

import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.text.InputType
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.appevol.agentsterm.terminal.model.GhosttyKey
import com.appevol.agentsterm.terminal.model.GhosttyMods

@Composable
internal fun TerminalImeInputAnchor(
    onCommitText: (String) -> Unit,
    onSpecialKey: (key: Int, mods: Int, unshiftedCodepoint: Int, utf8: String?) -> Unit,
    onBound: (TerminalImeInputView?) -> Unit,
    modifier: Modifier = Modifier,
    onPasteFromClipboard: () -> Unit = {},
    onPasteText: ((String) -> Unit)? = null,
    statusDescription: String? = null,
) {
    val latestCommit by rememberUpdatedState(onCommitText)
    val latestSpecial by rememberUpdatedState(onSpecialKey)
    val latestPasteClipboard by rememberUpdatedState(onPasteFromClipboard)
    val latestPasteText by rememberUpdatedState(onPasteText)
    val latestOnBound by rememberUpdatedState(onBound)
    var isViewFocused by remember { mutableStateOf(false) }

    AndroidView(
        factory = { ctx ->
            TerminalImeInputView(ctx).also { view ->
                view.onCommitText = { latestCommit(it) }
                view.onSpecialKey = { k, m, cp, u -> latestSpecial(k, m, cp, u) }
                view.onPasteFromClipboard = { latestPasteClipboard() }
                view.onPasteText =
                    if (latestPasteText != null) {
                        { text -> latestPasteText?.invoke(text) }
                    } else {
                        null
                    }
                view.onFocusStateChanged = { isViewFocused = it }
                isViewFocused = view.isFocused
                latestOnBound(view)
            }
        },
        update = { view ->
            view.onCommitText = { latestCommit(it) }
            view.onSpecialKey = { k, m, cp, u -> latestSpecial(k, m, cp, u) }
            view.onPasteFromClipboard = { latestPasteClipboard() }
            view.onPasteText =
                if (latestPasteText != null) {
                    { text -> latestPasteText?.invoke(text) }
                } else {
                    null
                }
            view.onFocusStateChanged = { isViewFocused = it }
            isViewFocused = view.isFocused
            latestOnBound(view)
        },
        onRelease = { view ->
            view.onFocusStateChanged = null
            isViewFocused = false
            latestOnBound(null)
        },
        modifier =
            modifier.testTag("pty_terminal_input").semantics {
                contentDescription = "PTY terminal input"
                if (!statusDescription.isNullOrBlank()) {
                    stateDescription = statusDescription
                }
                focused = isViewFocused
            },
    )
}

/**
 * Lightweight Android [View] that hosts a raw terminal [InputConnection] without autocorrect,
 * predictive suggestions, or keyboard learning, forwarding committed text and hardware/soft keys
 * straight to Ghostty's key encoder.
 */
class TerminalImeInputView(context: Context) : View(context) {
    var onCommitText: (String) -> Unit = {}
    var onSpecialKey: (key: Int, mods: Int, unshiftedCodepoint: Int, utf8: String?) -> Unit =
        { _, _, _, _ ->
        }
    var onPasteFromClipboard: () -> Unit = {}
    var onPasteText: ((String) -> Unit)? = null
    internal var onFocusStateChanged: ((Boolean) -> Unit)? = null
    private val handledKeyCodes = mutableSetOf<Int>()

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        onFocusStateChanged?.invoke(gainFocus)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType =
            InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        var imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        outAttrs.imeOptions = imeOptions
        return TerminalInputConnection(this)
    }

    fun focusAndShowKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun toggleKeyboard() {
        val imm =
            context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        val imeVisible =
            ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (imeVisible) {
            imm.hideSoftInputFromWindow(windowToken, 0)
        } else {
            focusAndShowKeyboard()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (dispatchAndroidKeyEvent(event)) return true
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (consumeHandledKeyUp(event)) return true
        return super.onKeyUp(keyCode, event)
    }

    internal fun consumeHandledKeyUp(event: KeyEvent): Boolean =
        event.action == KeyEvent.ACTION_UP && handledKeyCodes.remove(event.keyCode)

    internal fun dispatchAndroidKeyEvent(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val mods = androidMetaToGhosttyMods(event.metaState)
        if (isPasteKeyShortcut(event.keyCode, mods)) {
            handledKeyCodes.add(event.keyCode)
            onPasteFromClipboard()
            return true
        }
        val special = mapAndroidSpecialKey(event.keyCode)
        if (special != null) {
            handledKeyCodes.add(event.keyCode)
            onSpecialKey(special, mods, 0, null)
            return true
        }
        if (dispatchModifiedAsciiKey(event, mods)) return true
        val unicode = event.unicodeChar
        if (unicode != 0 && (unicode and KeyCharacterMap.COMBINING_ACCENT) == 0) {
            handledKeyCodes.add(event.keyCode)
            onCommitText(String(Character.toChars(unicode)))
            return true
        }
        return false
    }

    private fun dispatchModifiedAsciiKey(event: KeyEvent, mods: Int): Boolean {
        if ((mods and (GhosttyMods.CTRL or GhosttyMods.ALT)) == 0) return false
        val baseChar = event.getUnicodeChar(0)
        if (baseChar !in 1..127) return false
        val ch = baseChar.toChar()
        val gKey = GhosttyKey.fromAsciiChar(ch)
        if (gKey == GhosttyKey.UNIDENTIFIED) return false
        val shiftedChar = event.getUnicodeChar(event.metaState and KeyEvent.META_SHIFT_MASK)
        val effectiveChar = if (shiftedChar in 1..127) shiftedChar.toChar() else ch
        handledKeyCodes.add(event.keyCode)
        onSpecialKey(gKey, mods, ch.lowercaseChar().code, effectiveChar.toString())
        return true
    }

    private class TerminalInputConnection(
        private val target: TerminalImeInputView,
    ) : BaseInputConnection(target, false) {
        private var composingText: String = ""

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val committed = text?.toString().orEmpty()
            replaceComposingWith(committed, keepComposing = false)
            return true
        }

        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
            val next = text?.toString().orEmpty()
            replaceComposingWith(next, keepComposing = true)
            return true
        }

        override fun finishComposingText(): Boolean {
            composingText = ""
            return true
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0) {
                val backspaces = dropTrailingCharsFromComposing(beforeLength)
                repeat(backspaces) {
                    target.onSpecialKey(GhosttyKey.BACKSPACE, GhosttyMods.NONE, 0, null)
                }
            }
            if (afterLength > 0) {
                repeat(afterLength) {
                    target.onSpecialKey(GhosttyKey.DELETE, GhosttyMods.NONE, 0, null)
                }
            }
            return true
        }

        override fun deleteSurroundingTextInCodePoints(
            beforeLength: Int,
            afterLength: Int,
        ): Boolean {
            if (beforeLength > 0) {
                dropTrailingCodePointsFromComposing(beforeLength)
                repeat(beforeLength) {
                    target.onSpecialKey(GhosttyKey.BACKSPACE, GhosttyMods.NONE, 0, null)
                }
            }
            if (afterLength > 0) {
                repeat(afterLength) {
                    target.onSpecialKey(GhosttyKey.DELETE, GhosttyMods.NONE, 0, null)
                }
            }
            return true
        }

        override fun performContextMenuAction(id: Int): Boolean =
            when (id) {
                android.R.id.paste,
                android.R.id.pasteAsPlainText -> {
                    composingText = ""
                    target.onPasteFromClipboard()
                    true
                }

                else -> super.performContextMenuAction(id)
            }

        override fun performEditorAction(editorAction: Int): Boolean {
            composingText = ""
            target.onSpecialKey(GhosttyKey.ENTER, GhosttyMods.NONE, 0, null)
            return true
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.action == KeyEvent.ACTION_DOWN && target.dispatchAndroidKeyEvent(event)) {
                return true
            }
            if (target.consumeHandledKeyUp(event)) {
                return true
            }
            return super.sendKeyEvent(event)
        }

        private fun dropTrailingCharsFromComposing(charCount: Int): Int {
            if (composingText.isEmpty()) return charCount
            if (charCount >= composingText.length) {
                val composingCodePoints = composingText.codePointCount(0, composingText.length)
                val extraChars = charCount - composingText.length
                composingText = ""
                return composingCodePoints + extraChars
            }
            var cutIdx = composingText.length - charCount
            if (
                cutIdx > 0 &&
                    Character.isLowSurrogate(composingText[cutIdx]) &&
                    Character.isHighSurrogate(composingText[cutIdx - 1])
            ) {
                cutIdx--
            }
            val removedCodePoints = composingText.codePointCount(cutIdx, composingText.length)
            composingText = composingText.substring(0, cutIdx)
            return removedCodePoints
        }

        private fun dropTrailingCodePointsFromComposing(codePointCount: Int) {
            if (composingText.isEmpty()) return
            val totalCodePoints = composingText.codePointCount(0, composingText.length)
            if (codePointCount >= totalCodePoints) {
                composingText = ""
            } else {
                val keepCodePoints = totalCodePoints - codePointCount
                val cutIdx = composingText.offsetByCodePoints(0, keepCodePoints)
                composingText = composingText.substring(0, cutIdx)
            }
        }

        private fun emitCommittedText(text: String) {
            var start = 0
            var i = 0
            while (i < text.length) {
                val ch = text[i]
                if (ch == '\r' || ch == '\n') {
                    if (i > start) {
                        target.onCommitText(text.substring(start, i))
                    }
                    target.onSpecialKey(GhosttyKey.ENTER, GhosttyMods.NONE, 0, null)
                    if (ch == '\r' && i + 1 < text.length && text[i + 1] == '\n') {
                        i++
                    }
                    start = i + 1
                }
                i++
            }
            if (start < text.length) {
                target.onCommitText(text.substring(start))
            }
        }

        private fun replaceComposingWith(next: String, keepComposing: Boolean) {
            var idx = 0
            val maxLen = minOf(composingText.length, next.length)
            while (idx < maxLen) {
                val cp1 = composingText.codePointAt(idx)
                val cp2 = next.codePointAt(idx)
                if (cp1 != cp2) break
                idx += Character.charCount(cp1)
            }
            val backspaces = composingText.codePointCount(idx, composingText.length)
            repeat(backspaces) {
                target.onSpecialKey(GhosttyKey.BACKSPACE, GhosttyMods.NONE, 0, null)
            }
            val suffix = next.substring(idx)
            if (suffix.isNotEmpty()) {
                val pasteHandler = if (!keepComposing) target.onPasteText else null
                if (pasteHandler != null && shouldRouteCommitAsPaste(suffix)) {
                    pasteHandler(suffix)
                } else {
                    emitCommittedText(suffix)
                }
            }
            composingText = if (keepComposing) next else ""
        }
    }
}

private fun isPasteKeyShortcut(keyCode: Int, mods: Int): Boolean =
    when (keyCode) {
        KeyEvent.KEYCODE_PASTE -> true
        KeyEvent.KEYCODE_V -> {
            val isCtrlShift = mods == (GhosttyMods.CTRL or GhosttyMods.SHIFT)
            val isSuperOnly =
                (mods and GhosttyMods.SUPER) != 0 &&
                    (mods and (GhosttyMods.CTRL or GhosttyMods.ALT)) == 0
            isCtrlShift || isSuperOnly
        }
        else -> false
    }

private fun shouldRouteCommitAsPaste(text: String): Boolean {
    if (text == "\n" || text == "\r" || text == "\r\n") return false
    return text.any { it == '\n' || it == '\r' || it == '\u001b' }
}

internal fun androidMetaToGhosttyMods(metaState: Int): Int {
    var mods = GhosttyMods.NONE
    if ((metaState and KeyEvent.META_SHIFT_ON) != 0) mods = mods or GhosttyMods.SHIFT
    if ((metaState and KeyEvent.META_CTRL_ON) != 0) mods = mods or GhosttyMods.CTRL
    if ((metaState and KeyEvent.META_ALT_ON) != 0) mods = mods or GhosttyMods.ALT
    if ((metaState and KeyEvent.META_META_ON) != 0) mods = mods or GhosttyMods.SUPER
    return mods
}

internal fun mapAndroidSpecialKey(keyCode: Int): Int? =
    when (keyCode) {
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER -> GhosttyKey.ENTER
        KeyEvent.KEYCODE_DEL -> GhosttyKey.BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> GhosttyKey.DELETE
        KeyEvent.KEYCODE_TAB -> GhosttyKey.TAB
        KeyEvent.KEYCODE_ESCAPE -> GhosttyKey.ESCAPE
        KeyEvent.KEYCODE_DPAD_UP -> GhosttyKey.ARROW_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> GhosttyKey.ARROW_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> GhosttyKey.ARROW_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> GhosttyKey.ARROW_RIGHT
        KeyEvent.KEYCODE_MOVE_HOME -> GhosttyKey.HOME
        KeyEvent.KEYCODE_MOVE_END -> GhosttyKey.END
        KeyEvent.KEYCODE_PAGE_UP -> GhosttyKey.PAGE_UP
        KeyEvent.KEYCODE_PAGE_DOWN -> GhosttyKey.PAGE_DOWN
        KeyEvent.KEYCODE_INSERT -> GhosttyKey.INSERT
        else -> null
    }
