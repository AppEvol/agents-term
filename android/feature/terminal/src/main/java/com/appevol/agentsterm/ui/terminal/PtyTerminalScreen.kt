package com.appevol.agentsterm.ui.terminal

import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.feature.terminal.R
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtyPasteOutcome
import com.appevol.agentsterm.terminal.PtyTabChromeState
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.PtyTabUiState
import com.appevol.agentsterm.terminal.model.GhosttyKey
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalLinkDetector
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.terminal.toChromeState
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.PtyTheme
import com.appevol.agentsterm.ui.theme.StripFadeLength
import com.appevol.agentsterm.ui.theme.ThemedAlertDialog
import com.appevol.agentsterm.ui.theme.ThemedTextButton
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import kotlin.math.abs
import kotlin.math.round
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal const val DEFAULT_TERMINAL_FONT_SP = 13f
internal const val MIN_TERMINAL_FONT_SP = 8f
internal const val MAX_TERMINAL_FONT_SP = 22f
internal const val TERMINAL_FONT_STEP_SP = 1f
private const val FONT_SIZE_EPSILON = 0.05f
private const val FONT_SIZE_BADGE_TIMEOUT_MS = 1_500L

internal fun clampTerminalFontSizeSp(sizeSp: Float): Float =
    sizeSp.coerceIn(MIN_TERMINAL_FONT_SP, MAX_TERMINAL_FONT_SP)

internal fun stepTerminalFontSizeSp(currentSp: Float, deltaSp: Float): Float =
    clampTerminalFontSizeSp(round(currentSp + deltaSp))

@Immutable
data class PtyTerminalDisplayState(
    val palette: TerminalThemePalette = TerminalThemePalette.Dark,
    val fontSizeSp: Float = DEFAULT_TERMINAL_FONT_SP,
    val ctrlLatched: Boolean = false,
    val altLatched: Boolean = false,
    val selectionAutoCopied: Boolean = false,
    val showContextMenu: Boolean = false,
    val sessionKey: String = "",
)

@Immutable
data class PtyTerminalActions(
    val onToggleCtrl: () -> Unit = {},
    val onToggleAlt: () -> Unit = {},
    val onCommitText: (String) -> Unit = {},
    val onSpecialKey: (key: Int, mods: Int, unshiftedCodepoint: Int, utf8: String?) -> Unit =
        { _, _, _, _ ->
        },
    val onToolbarKey: (key: Int, mods: Int, unshiftedCodepoint: Int) -> Unit = { _, _, _ -> },
    val onAltScreenScrollKey: ((isUp: Boolean) -> Unit)? = null,
    val onResize: (cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) -> Unit =
        { _, _, _, _ ->
        },
    val onScrollLines: (Int) -> Unit = {},
    val onScrollToBottom: () -> Unit = {},
    val onReconnect: () -> Unit = {},
    val onRestart: () -> Unit = {},
    val onPaste: () -> Unit = {},
    val onPasteText: (String) -> Unit = {},
    val onCopyScreen: () -> Unit = {},
    val onSelectWord: (col: Int, row: Int) -> Boolean = { _, _ -> false },
    val onBeginHandleDrag: (isStartHandle: Boolean) -> Boolean = { false },
    val onExtendSelection: (col: Int, row: Int) -> Boolean = { _, _ -> false },
    val onSelectionFinished: () -> Unit = {},
    val onSelectLine: () -> Unit = {},
    val onSelectAll: () -> Unit = {},
    val onCopySelectionAndClear: () -> Unit = {},
    val onClearSelection: () -> Unit = {},
    val onDismissContextMenu: () -> Unit = {},
    val onResolveLinkAt: (col: Int, row: Int) -> String? = { _, _ -> null },
    val onOpenLink: (String) -> Unit = {},
    val onZoomIn: () -> Unit = {},
    val onZoomOut: () -> Unit = {},
    val onResetZoom: () -> Unit = {},
    val onPinchZoom: (Float) -> Unit = {},
    val onToggleKeyboard: () -> Unit = {},
    val onRequestKeyboard: () -> Unit = {},
    val onInputViewBound: (TerminalImeInputView?) -> Unit = {},
)

@Composable
fun terminalThemePalette(theme: PtyTheme = PtyTheme.FOLLOW_APP): TerminalThemePalette {
    val isDark =
        when (theme) {
            PtyTheme.FOLLOW_APP ->
                return AppTheme.terminalPalette
                    ?: if (MaterialTheme.colorScheme.background.luminance() < 0.5f)
                        TerminalThemePalette.Dark
                    else TerminalThemePalette.Light

            PtyTheme.LIGHT -> false

            PtyTheme.DARK -> true
        }
    return if (isDark) TerminalThemePalette.Dark else TerminalThemePalette.Light
}

@Composable
fun PtyTerminalWorkspace(
    tab: TabRecord,
    session: PtyTabSession,
    palette: TerminalThemePalette,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier,
    scrollToTopNonce: Int = 0,
) {
    val chrome by session.chromeState.collectAsStateWithLifecycle()
    val frameState = session.frameState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val uriHandler = LocalUriHandler.current
    val copiedSelectionMsg = stringResource(R.string.pty_copied_selection)
    val copiedScreenMsg = stringResource(R.string.pty_copied_screen)
    val clipboardEmptyMsg = stringResource(R.string.pty_clipboard_empty)
    val linkOpenFailedMsg = stringResource(R.string.pty_link_open_failed)

    var fontSizeSp by rememberSaveable(tab.id) { mutableFloatStateOf(DEFAULT_TERMINAL_FONT_SP) }
    var ctrlLatched by remember(tab.id) { mutableStateOf(false) }
    var altLatched by remember(tab.id) { mutableStateOf(false) }
    var selectionAutoCopied by remember(tab.id) { mutableStateOf(false) }
    var showContextMenu by remember(tab.id) { mutableStateOf(false) }
    var pendingUnsafePaste by remember(tab.id) { mutableStateOf<String?>(null) }
    var inputViewRef by remember(tab.id) { mutableStateOf<TerminalImeInputView?>(null) }

    LaunchedEffect(session) {
        session.ensureConnected()
    }
    var handledScrollToTopNonce by remember(tab.id) { mutableIntStateOf(scrollToTopNonce) }
    LaunchedEffect(tab.id, scrollToTopNonce) {
        if (scrollToTopNonce != handledScrollToTopNonce) {
            handledScrollToTopNonce = scrollToTopNonce
            session.scrollToTop()
        }
    }
    LaunchedEffect(chrome.hasSelection) {
        if (!chrome.hasSelection) {
            selectionAutoCopied = false
        }
    }

    val actions =
        remember(
            tab.id,
            session,
            context,
            clipboard,
            uriHandler,
            onShowMessage,
            copiedSelectionMsg,
            copiedScreenMsg,
            clipboardEmptyMsg,
            linkOpenFailedMsg,
        ) {
            fun consumeLatchedMods(): Int {
                var mods = GhosttyMods.NONE
                if (ctrlLatched) mods = mods or GhosttyMods.CTRL
                if (altLatched) mods = mods or GhosttyMods.ALT
                if (mods != GhosttyMods.NONE) {
                    ctrlLatched = false
                    altLatched = false
                }
                return mods
            }

            fun copyActiveSelection(clearAfter: Boolean): Boolean {
                val selected = session.getSelectionText().orEmpty()
                if (selected.isBlank()) return false
                clipboard.setText(AnnotatedString(selected))
                if (clearAfter) {
                    session.clearSelection()
                    selectionAutoCopied = false
                } else {
                    selectionAutoCopied = true
                }
                onShowMessage(copiedSelectionMsg)
                return true
            }

            fun pasteTextWithSafety(text: String) {
                showContextMenu = false
                if (text.isEmpty()) {
                    onShowMessage(clipboardEmptyMsg)
                    return
                }
                when (val outcome = session.pasteText(text, allowUnsafe = false)) {
                    PtyPasteOutcome.Sent -> Unit
                    PtyPasteOutcome.Empty -> Unit
                    is PtyPasteOutcome.NeedsConfirmation -> {
                        session.clearSelection()
                        pendingUnsafePaste = outcome.text
                    }
                }
            }

            PtyTerminalActions(
                onToggleCtrl = { ctrlLatched = !ctrlLatched },
                onToggleAlt = { altLatched = !altLatched },
                onCommitText = { committed ->
                    showContextMenu = false
                    val mods = consumeLatchedMods()
                    session.sendText(committed, latchedMods = mods)
                },
                onSpecialKey = { key, mods, codepoint, utf8 ->
                    showContextMenu = false
                    val combinedMods = mods or consumeLatchedMods()
                    session.sendKey(
                        key = key,
                        mods = combinedMods,
                        utf8 = utf8,
                        unshiftedCodepoint = codepoint,
                    )
                },
                onToolbarKey = { key, mods, codepoint ->
                    showContextMenu = false
                    val combinedMods = mods or consumeLatchedMods()
                    session.sendKey(key = key, mods = combinedMods, unshiftedCodepoint = codepoint)
                },
                onAltScreenScrollKey = { isUp ->
                    showContextMenu = false
                    session.sendKey(
                        key = if (isUp) GhosttyKey.ARROW_UP else GhosttyKey.ARROW_DOWN,
                        mods = GhosttyMods.NONE,
                        unshiftedCodepoint = 0,
                    )
                },
                onResize = { cols, rows, cw, ch ->
                    session.resize(cols = cols, rows = rows, cellWidthPx = cw, cellHeightPx = ch)
                },
                onScrollLines = { delta ->
                    showContextMenu = false
                    session.scrollLines(delta)
                },
                onScrollToBottom = {
                    showContextMenu = false
                    session.scrollToBottom()
                },
                onReconnect = { session.connect() },
                onRestart = { session.restart() },
                onPaste = {
                    val clipText =
                        readClipboardText(
                            context = context,
                            composeClipboardText = clipboard.getText()?.text,
                        )
                    pasteTextWithSafety(clipText)
                },
                onPasteText = { text -> pasteTextWithSafety(text) },
                onCopyScreen = {
                    showContextMenu = false
                    if (!copyActiveSelection(clearAfter = true)) {
                        val text = session.getViewportPlainText()
                        if (text.isNotEmpty()) {
                            clipboard.setText(AnnotatedString(text))
                            onShowMessage(copiedScreenMsg)
                        }
                    }
                },
                onSelectWord = { col, row ->
                    showContextMenu = false
                    selectionAutoCopied = false
                    session.selectWord(col, row)
                },
                onBeginHandleDrag = { isStart ->
                    showContextMenu = false
                    selectionAutoCopied = false
                    session.beginSelectionHandleDrag(isStart)
                },
                onExtendSelection = { col, row -> session.extendSelection(col, row) },
                onSelectionFinished = {
                    if (copyActiveSelection(clearAfter = false)) {
                        showContextMenu = false
                    } else {
                        session.clearSelection()
                        selectionAutoCopied = false
                        showContextMenu = true
                    }
                },
                onSelectLine = {
                    showContextMenu = false
                    val sel = session.frameState.value?.selection
                    val pt = sel?.startHandle ?: sel?.endHandle
                    if (pt != null && session.selectLine(pt.col, pt.row)) {
                        copyActiveSelection(clearAfter = false)
                    }
                },
                onSelectAll = {
                    showContextMenu = false
                    if (session.selectAll()) {
                        copyActiveSelection(clearAfter = false)
                    }
                },
                onCopySelectionAndClear = {
                    showContextMenu = false
                    copyActiveSelection(clearAfter = true)
                },
                onClearSelection = {
                    showContextMenu = false
                    selectionAutoCopied = false
                    session.clearSelection()
                },
                onDismissContextMenu = { showContextMenu = false },
                onResolveLinkAt = { col, row -> session.resolveLinkAt(col, row) },
                onOpenLink = { url ->
                    if (TerminalLinkDetector.isSafeTerminalLinkUrl(url)) {
                        runCatching { uriHandler.openUri(url) }
                            .onFailure { onShowMessage(linkOpenFailedMsg) }
                    }
                },
                onZoomIn = {
                    fontSizeSp = stepTerminalFontSizeSp(fontSizeSp, TERMINAL_FONT_STEP_SP)
                },
                onZoomOut = {
                    fontSizeSp = stepTerminalFontSizeSp(fontSizeSp, -TERMINAL_FONT_STEP_SP)
                },
                onResetZoom = { fontSizeSp = DEFAULT_TERMINAL_FONT_SP },
                onPinchZoom = { zoomFactor ->
                    if (zoomFactor.isFinite() && zoomFactor > 0f) {
                        fontSizeSp = clampTerminalFontSizeSp(fontSizeSp * zoomFactor)
                    }
                },
                onToggleKeyboard = { inputViewRef?.toggleKeyboard() },
                onRequestKeyboard = { inputViewRef?.focusAndShowKeyboard() },
                onInputViewBound = { inputViewRef = it },
            )
        }

    PtyTerminalContent(
        chrome = chrome,
        frameState = frameState,
        display =
            PtyTerminalDisplayState(
                palette = palette,
                fontSizeSp = fontSizeSp,
                ctrlLatched = ctrlLatched,
                altLatched = altLatched,
                selectionAutoCopied = selectionAutoCopied,
                showContextMenu = showContextMenu,
                sessionKey = tab.id,
            ),
        modifier = modifier,
        actions = actions,
    )

    val unsafeText = pendingUnsafePaste
    if (unsafeText != null) {
        ThemedAlertDialog(
            onDismissRequest = { pendingUnsafePaste = null },
            title = { Text(stringResource(R.string.pty_unsafe_paste_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = stringResource(R.string.pty_unsafe_paste_body),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Surface(
                        shape = themedCorner(8.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = unsafeText.take(240),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = MonoFontFamily,
                            maxLines = 5,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }
            },
            confirmButton = {
                ThemedTextButton(
                    onClick = {
                        pendingUnsafePaste = null
                        session.pasteText(unsafeText, allowUnsafe = true)
                    },
                    modifier = Modifier.testTag("pty_confirm_unsafe_paste"),
                ) {
                    Text(stringResource(R.string.pty_unsafe_paste_confirm))
                }
            },
            dismissButton = {
                ThemedTextButton(onClick = { pendingUnsafePaste = null }) {
                    Text(stringResource(CoreUiR.string.action_cancel))
                }
            },
        )
    }
}

@Composable
fun PtyTerminalContent(
    uiState: PtyTabUiState,
    display: PtyTerminalDisplayState,
    modifier: Modifier = Modifier,
    actions: PtyTerminalActions = PtyTerminalActions(),
) {
    val frameState = rememberUpdatedState(uiState.frame)
    val chrome = remember(uiState) { uiState.toChromeState() }
    PtyTerminalContent(
        chrome = chrome,
        frameState = frameState,
        display = display,
        modifier = modifier,
        actions = actions,
    )
}

@Composable
fun PtyTerminalContent(
    chrome: PtyTabChromeState,
    frameState: State<TerminalFrame?>,
    display: PtyTerminalDisplayState,
    modifier: Modifier = Modifier,
    actions: PtyTerminalActions = PtyTerminalActions(),
) {
    val bgColor =
        remember(chrome.defaultBgArgb, display.palette) {
            Color(
                chrome.defaultBgArgb ?: (0xFF000000.toInt() or display.palette.backgroundRgb),
            )
        }
    val canvasCallbacks =
        remember(actions) {
            val altScreenScrollKey =
                actions.onAltScreenScrollKey
                    ?: { isUp ->
                        actions.onToolbarKey(
                            if (isUp) GhosttyKey.ARROW_UP else GhosttyKey.ARROW_DOWN,
                            GhosttyMods.NONE,
                            0,
                        )
                    }
            TerminalCanvasCallbacks(
                onResize = actions.onResize,
                onTapTerminal = actions.onRequestKeyboard,
                onScrollLines = actions.onScrollLines,
                onAltScreenScrollKey = altScreenScrollKey,
                onSelectWord = actions.onSelectWord,
                onBeginHandleDrag = actions.onBeginHandleDrag,
                onExtendSelection = actions.onExtendSelection,
                onSelectionFinished = actions.onSelectionFinished,
                onClearSelection = actions.onClearSelection,
                onDismissContextMenu = actions.onDismissContextMenu,
                onPaste = actions.onPaste,
                onResolveLinkAt = actions.onResolveLinkAt,
                onOpenLink = actions.onOpenLink,
                onPinchZoom = actions.onPinchZoom,
            )
        }
    var lastSeenFontSizeSp by
        remember(display.sessionKey) { mutableFloatStateOf(display.fontSizeSp) }
    var showFontSizeBadge by remember(display.sessionKey) { mutableStateOf(false) }
    LaunchedEffect(display.sessionKey, display.fontSizeSp) {
        if (abs(display.fontSizeSp - lastSeenFontSizeSp) >= FONT_SIZE_EPSILON) {
            lastSeenFontSizeSp = display.fontSizeSp
            showFontSizeBadge = true
            delay(FONT_SIZE_BADGE_TIMEOUT_MS)
            showFontSizeBadge = false
        }
    }

    Column(
        modifier =
            modifier
                .fillMaxSize()
                .background(bgColor)
                .navigationBarsPadding()
                .imePadding()
                .testTag("pty_terminal_workspace"),
    ) {
        PtyStatusBanner(
            chrome = chrome,
            onReconnect = actions.onReconnect,
            onRestart = actions.onRestart,
        )

        Box(
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            // Hidden Android IME anchor view for direct soft-keyboard + hardware-key input.
            val inputStatus =
                remember(chrome.connectionState, chrome.isReplaying, chrome.isPasswordInput) {
                    buildString {
                        append(chrome.connectionState.name.lowercase())
                        if (chrome.isReplaying) append(", replaying")
                        if (chrome.isPasswordInput) append(", password")
                    }
                }
            TerminalImeInputAnchor(
                onCommitText = actions.onCommitText,
                onSpecialKey = actions.onSpecialKey,
                onPasteFromClipboard = actions.onPaste,
                onPasteText = actions.onPasteText,
                onBound = actions.onInputViewBound,
                statusDescription = inputStatus,
                modifier = Modifier.size(1.dp).align(Alignment.TopStart),
            )

            TerminalGridCanvas(
                frameState = frameState,
                fallbackBgColor = bgColor,
                fontSizeSp = display.fontSizeSp,
                resizeKey = display.sessionKey,
                hasContextMenu = display.showContextMenu,
                callbacks = canvasCallbacks,
                modifier = Modifier.fillMaxSize(),
            )

            if (chrome.hasSelection) {
                PtySelectionBar(
                    autoCopied = display.selectionAutoCopied,
                    onSelectLine = actions.onSelectLine,
                    onSelectAll = actions.onSelectAll,
                    onCopy = actions.onCopySelectionAndClear,
                    onPaste = actions.onPaste,
                    onClear = actions.onClearSelection,
                    modifier =
                        Modifier.align(Alignment.TopCenter)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            } else if (display.showContextMenu) {
                PtyPasteActionBar(
                    onPaste = actions.onPaste,
                    onSelectAll = actions.onSelectAll,
                    onDismiss = actions.onDismissContextMenu,
                    modifier =
                        Modifier.align(Alignment.TopCenter)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            } else if (showFontSizeBadge) {
                PtyFontSizeBadge(
                    fontSizeSp = display.fontSizeSp,
                    frameState = frameState,
                    modifier =
                        Modifier.align(Alignment.TopCenter)
                            .padding(horizontal = 8.dp, vertical = 8.dp),
                )
            }

            if (chrome.showScrollToBottom) {
                SmallFloatingActionButton(
                    onClick = actions.onScrollToBottom,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier =
                        Modifier.align(Alignment.BottomEnd)
                            .padding(10.dp)
                            .testTag("pty_scroll_bottom_button"),
                ) {
                    Icon(
                        imageVector = AppIcons.ArrowDownward,
                        contentDescription = stringResource(CoreUiR.string.scroll_to_bottom),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            if (chrome.isPasswordInput) {
                Surface(
                    shape = themedCorner(8.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.92f),
                    modifier =
                        Modifier.align(Alignment.TopEnd)
                            .padding(8.dp)
                            .testTag("pty_password_indicator"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(13.dp),
                        )
                        Text(
                            text = stringResource(R.string.pty_password_input_hint),
                            style = MaterialTheme.typography.labelSmall,
                        )
                    }
                }
            }
        }

        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

        PtyControlToolbar(
            ctrlLatched = display.ctrlLatched,
            altLatched = display.altLatched,
            hasSelection = chrome.hasSelection,
            fontSizeSp = display.fontSizeSp,
            actions = actions,
        )
    }
}

@Composable
private fun PtySelectionBar(
    autoCopied: Boolean,
    onSelectLine: () -> Unit,
    onSelectAll: () -> Unit,
    onCopy: () -> Unit,
    onPaste: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = themedCorner(12.dp),
        color = AppTheme.surfaces.floatingContainer.copy(alpha = 0.96f),
        shadowElevation = 4.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.testTag("pty_selection_bar"),
    ) {
        val barScrollState = rememberScrollState()
        Row(
            modifier =
                Modifier.horizontalFadingEdges(barScrollState, StripFadeLength)
                    .horizontalScroll(barScrollState)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.padding(horizontal = 4.dp),
            ) {
                if (autoCopied) {
                    Icon(
                        imageVector = Icons.Rounded.Check,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp),
                    )
                }
                Text(
                    text =
                        stringResource(
                            if (autoCopied) R.string.pty_selection_copied
                            else R.string.pty_selection_selected,
                        ),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color =
                        if (autoCopied) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                )
            }
            VerticalDivider(
                modifier = Modifier.height(16.dp).padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            PtySelectionChip(
                label = stringResource(R.string.pty_selection_line),
                tag = "pty_selection_line",
                onClick = onSelectLine,
            )
            PtySelectionChip(
                label = stringResource(R.string.pty_selection_all),
                tag = "pty_selection_all",
                onClick = onSelectAll,
            )
            PtySelectionChip(
                label = stringResource(R.string.pty_selection_copy),
                tag = "pty_selection_copy",
                onClick = onCopy,
            )
            PtySelectionChip(
                label = stringResource(R.string.pty_action_paste),
                tag = "pty_selection_paste",
                onClick = onPaste,
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(36.dp)
                        .clip(themedCorner(8.dp))
                        .clickable(onClick = onClear)
                        .testTag("pty_selection_clear"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.pty_selection_clear),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun PtyPasteActionBar(
    onPaste: () -> Unit,
    onSelectAll: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = themedCorner(12.dp),
        color = AppTheme.surfaces.floatingContainer.copy(alpha = 0.96f),
        shadowElevation = 4.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.testTag("pty_paste_bar"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                modifier =
                    Modifier.defaultMinSize(minHeight = 36.dp)
                        .clip(themedCorner(8.dp))
                        .clickable(onClick = onPaste)
                        .padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("pty_context_paste"),
            ) {
                Icon(
                    imageVector = AppIcons.ContentPaste,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(14.dp),
                )
                Text(
                    text = stringResource(R.string.pty_action_paste),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            VerticalDivider(
                modifier = Modifier.height(16.dp).padding(horizontal = 4.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            PtySelectionChip(
                label = stringResource(R.string.pty_context_select_all),
                tag = "pty_context_select_all",
                onClick = onSelectAll,
            )
            Box(
                contentAlignment = Alignment.Center,
                modifier =
                    Modifier.size(36.dp)
                        .clip(themedCorner(8.dp))
                        .clickable(onClick = onDismiss)
                        .testTag("pty_context_dismiss"),
            ) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.pty_context_dismiss),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

@Composable
private fun PtySelectionChip(
    label: String,
    tag: String,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier =
            Modifier.defaultMinSize(minHeight = 36.dp)
                .clip(themedCorner(8.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .testTag(tag),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun PtyStatusBanner(
    chrome: PtyTabChromeState,
    onReconnect: () -> Unit,
    onRestart: () -> Unit,
) {
    when (chrome.connectionState) {
        PtyConnectionState.CONNECTING,
        PtyConnectionState.RECONNECTING -> {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("pty_status_connecting"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                    Text(
                        text =
                            if (chrome.connectionState == PtyConnectionState.RECONNECTING) {
                                stringResource(R.string.pty_status_reconnecting)
                            } else {
                                stringResource(R.string.pty_status_connecting)
                            },
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.weight(1f),
                    )
                    ThemedTextButton(
                        onClick = onReconnect,
                        modifier = Modifier.testTag("pty_reconnect_button"),
                    ) {
                        Text(stringResource(CoreUiR.string.action_retry))
                    }
                }
            }
        }

        PtyConnectionState.EXITED -> {
            Surface(
                color = AppTheme.surfaces.floatingContainer,
                modifier = Modifier.fillMaxWidth().testTag("pty_status_exited"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val codeLabel =
                        chrome.exitCode?.let { " (exit $it)" }
                            ?: chrome.exitSignal?.let { " (signal $it)" }
                            ?: ""
                    Text(
                        text = stringResource(R.string.pty_status_exited, codeLabel),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    ThemedTextButton(
                        onClick = onRestart,
                        modifier = Modifier.testTag("pty_restart_button"),
                    ) {
                        Icon(
                            imageVector = AppIcons.RestartAlt,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(R.string.pty_action_restart))
                    }
                }
            }
        }

        PtyConnectionState.ERROR -> {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("pty_status_error"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text =
                            chrome.errorMessage
                                ?: stringResource(R.string.pty_status_error_default),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    ThemedTextButton(
                        onClick = onReconnect,
                        modifier = Modifier.testTag("pty_retry_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(stringResource(CoreUiR.string.action_retry))
                    }
                }
            }
        }

        PtyConnectionState.IDLE,
        PtyConnectionState.CONNECTED -> Unit
    }
}

@Composable
private fun PtyFontSizeBadge(
    fontSizeSp: Float,
    frameState: State<TerminalFrame?>,
    modifier: Modifier = Modifier,
) {
    val gridSize by
        remember(frameState) {
            derivedStateOf {
                frameState.value?.takeIf { it.cols > 0 && it.rows > 0 }?.let { it.cols to it.rows }
            }
        }
    val roundedSp = fontSizeSp.roundToInt()
    val label =
        gridSize?.let { (cols, rows) ->
            stringResource(R.string.pty_font_size_badge_with_grid, roundedSp, cols, rows)
        } ?: stringResource(R.string.pty_font_size_label, roundedSp)

    Surface(
        shape = themedCorner(12.dp),
        color = AppTheme.surfaces.floatingContainer.copy(alpha = 0.94f),
        shadowElevation = 3.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.testTag("pty_font_size_badge"),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontFamily = MonoFontFamily,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }
}

@Composable
private fun PtyControlToolbar(
    ctrlLatched: Boolean,
    altLatched: Boolean,
    hasSelection: Boolean,
    fontSizeSp: Float,
    actions: PtyTerminalActions,
) {
    val toolbarBg = MaterialTheme.colorScheme.surfaceContainerLow
    val scrollState = rememberScrollState()
    val canScrollBackward by remember { derivedStateOf { scrollState.canScrollBackward } }
    val canScrollForward by remember { derivedStateOf { scrollState.canScrollForward } }
    val canZoomOut = fontSizeSp > MIN_TERMINAL_FONT_SP + FONT_SIZE_EPSILON
    val canZoomIn = fontSizeSp < MAX_TERMINAL_FONT_SP - FONT_SIZE_EPSILON
    val isCustomFontSize = abs(fontSizeSp - DEFAULT_TERMINAL_FONT_SP) >= FONT_SIZE_EPSILON

    Surface(
        color = toolbarBg,
        modifier = Modifier.fillMaxWidth().testTag("pty_control_toolbar"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Pin high-frequency Paste action at the leading edge so it never scrolls off-screen.
            PtyIconKeyCap(
                icon = AppIcons.ContentPaste,
                description = stringResource(R.string.pty_action_paste),
                tag = "pty_key_paste",
                onClick = actions.onPaste,
            )
            VerticalDivider(
                modifier = Modifier.height(22.dp).padding(horizontal = 5.dp),
                color = MaterialTheme.colorScheme.outlineVariant,
            )
            Box(modifier = Modifier.weight(1f)) {
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .horizontalFadingEdges(scrollState, fadeLength = 28.dp)
                            .horizontalScroll(scrollState)
                            .testTag("pty_toolbar"),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PtyKeyCap(
                        label = "Tab",
                        tag = "pty_key_tab",
                        onClick = { actions.onToolbarKey(GhosttyKey.TAB, GhosttyMods.NONE, 0) },
                    )
                    PtyKeyCap(
                        label = "Ctrl",
                        tag = "pty_key_ctrl",
                        active = ctrlLatched,
                        toggleable = true,
                        onClick = actions.onToggleCtrl,
                    )
                    PtyKeyCap(
                        label = "^C",
                        tag = "pty_key_ctrl_c",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.C, GhosttyMods.CTRL, 'c'.code)
                        },
                    )
                    PtyKeyCap(
                        label = "Esc",
                        tag = "pty_key_esc",
                        onClick = { actions.onToolbarKey(GhosttyKey.ESCAPE, GhosttyMods.NONE, 0) },
                    )
                    PtyIconKeyCap(
                        icon = Icons.AutoMirrored.Rounded.KeyboardArrowLeft,
                        description = "Left arrow",
                        tag = "pty_key_left",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.ARROW_LEFT, GhosttyMods.NONE, 0)
                        },
                    )
                    PtyIconKeyCap(
                        icon = Icons.Rounded.KeyboardArrowDown,
                        description = "Down arrow",
                        tag = "pty_key_down",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.ARROW_DOWN, GhosttyMods.NONE, 0)
                        },
                    )
                    PtyIconKeyCap(
                        icon = Icons.Rounded.KeyboardArrowUp,
                        description = "Up arrow",
                        tag = "pty_key_up",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.ARROW_UP, GhosttyMods.NONE, 0)
                        },
                    )
                    PtyIconKeyCap(
                        icon = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                        description = "Right arrow",
                        tag = "pty_key_right",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.ARROW_RIGHT, GhosttyMods.NONE, 0)
                        },
                    )
                    PtyKeyCap(
                        label = "Alt",
                        tag = "pty_key_alt",
                        active = altLatched,
                        toggleable = true,
                        onClick = actions.onToggleAlt,
                    )
                    PtyIconKeyCap(
                        icon = AppIcons.ContentCopy,
                        description =
                            stringResource(
                                if (hasSelection) R.string.pty_action_copy_selection
                                else R.string.pty_action_copy_screen,
                            ),
                        tag = "pty_key_copy",
                        onClick = actions.onCopyScreen,
                    )
                    PtyIconKeyCap(
                        icon = AppIcons.ZoomOut,
                        description = stringResource(R.string.pty_action_zoom_out),
                        tag = "pty_key_zoom_out",
                        enabled = canZoomOut,
                        onClick = actions.onZoomOut,
                    )
                    PtyKeyCap(
                        label =
                            stringResource(R.string.pty_font_size_label, fontSizeSp.roundToInt()),
                        tag = "pty_key_font_size",
                        active = isCustomFontSize,
                        contentDescription =
                            stringResource(
                                R.string.pty_action_reset_font_size,
                                fontSizeSp.roundToInt(),
                                DEFAULT_TERMINAL_FONT_SP.roundToInt(),
                            ),
                        onClick = actions.onResetZoom,
                    )
                    PtyIconKeyCap(
                        icon = AppIcons.ZoomIn,
                        description = stringResource(R.string.pty_action_zoom_in),
                        tag = "pty_key_zoom_in",
                        enabled = canZoomIn,
                        onClick = actions.onZoomIn,
                    )
                    PtyKeyCap(
                        label = "Home",
                        tag = "pty_key_home",
                        onClick = { actions.onToolbarKey(GhosttyKey.HOME, GhosttyMods.NONE, 0) },
                    )
                    PtyKeyCap(
                        label = "End",
                        tag = "pty_key_end",
                        onClick = { actions.onToolbarKey(GhosttyKey.END, GhosttyMods.NONE, 0) },
                    )
                    PtyKeyCap(
                        label = "PgUp",
                        tag = "pty_key_pgup",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.PAGE_UP, GhosttyMods.NONE, 0)
                        },
                    )
                    PtyKeyCap(
                        label = "PgDn",
                        tag = "pty_key_pgdn",
                        onClick = {
                            actions.onToolbarKey(GhosttyKey.PAGE_DOWN, GhosttyMods.NONE, 0)
                        },
                    )
                    PtyIconKeyCap(
                        icon = AppIcons.Keyboard,
                        description = stringResource(R.string.pty_action_keyboard),
                        tag = "pty_key_keyboard",
                        onClick = actions.onToggleKeyboard,
                    )
                }

                if (canScrollBackward) {
                    PtyToolbarOverflowIndicator(
                        isEnd = false,
                        modifier =
                            Modifier.align(Alignment.CenterStart)
                                .testTag("pty_toolbar_overflow_start"),
                    )
                }
                if (canScrollForward) {
                    PtyToolbarOverflowIndicator(
                        isEnd = true,
                        modifier =
                            Modifier.align(Alignment.CenterEnd).testTag("pty_toolbar_overflow_end"),
                    )
                }
            }
        }
    }
}

@Composable
private fun PtyToolbarOverflowIndicator(
    isEnd: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        contentAlignment = if (isEnd) Alignment.CenterEnd else Alignment.CenterStart,
        modifier = modifier.width(24.dp).height(36.dp).padding(horizontal = 2.dp),
    ) {
        Icon(
            imageVector =
                if (isEnd) {
                    Icons.AutoMirrored.Rounded.KeyboardArrowRight
                } else {
                    Icons.AutoMirrored.Rounded.KeyboardArrowLeft
                },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.9f),
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun PtyKeyCap(
    label: String,
    tag: String,
    active: Boolean = false,
    toggleable: Boolean = false,
    enabled: Boolean = true,
    contentDescription: String? = null,
    onClick: () -> Unit,
) {
    Surface(
        shape = themedCorner(8.dp),
        color =
            if (active) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceContainerHigh
            },
        border =
            BorderStroke(
                width = if (active) 1.5.dp else 1.dp,
                color =
                    if (active) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
            ),
        modifier =
            Modifier.defaultMinSize(minWidth = 34.dp, minHeight = 36.dp)
                .clip(themedCorner(8.dp))
                .semantics {
                    if (contentDescription != null) {
                        this.contentDescription = contentDescription
                    }
                    if (toggleable) {
                        selected = active
                        toggleableState = ToggleableState(active)
                    }
                    role = if (toggleable) Role.Switch else Role.Button
                }
                .clickable(enabled = enabled, onClick = onClick)
                .testTag(tag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 6.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = MonoFontFamily,
                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
                color =
                    when {
                        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        active -> MaterialTheme.colorScheme.onPrimaryContainer
                        else -> MaterialTheme.colorScheme.onSurface
                    },
            )
        }
    }
}

@Composable
private fun PtyIconKeyCap(
    icon: ImageVector,
    description: String,
    tag: String,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Surface(
        shape = themedCorner(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier =
            Modifier.defaultMinSize(minWidth = 34.dp, minHeight = 36.dp)
                .clip(themedCorner(8.dp))
                .clickable(enabled = enabled, onClick = onClick)
                .testTag(tag),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 6.dp),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = description,
                tint =
                    if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                    },
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

internal fun readClipboardText(
    context: Context,
    composeClipboardText: String? = null,
): String {
    if (!composeClipboardText.isNullOrEmpty()) return composeClipboardText
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
    val clip = cm.primaryClip ?: return ""
    if (clip.itemCount <= 0) return ""
    val item = clip.getItemAt(0) ?: return ""
    item.text
        ?.toString()
        ?.takeIf { it.isNotEmpty() }
        ?.let {
            return it
        }
    val desc = clip.description
    val isTextMime =
        desc != null &&
            (desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
                desc.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) ||
                desc.hasMimeType("text/*"))
    if (isTextMime) {
        return item.coerceToText(context)?.toString().orEmpty()
    }
    val uri = item.uri
    if (uri != null && (uri.scheme == "http" || uri.scheme == "https")) {
        return uri.toString()
    }
    return ""
}
