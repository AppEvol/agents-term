package com.appevol.agentsterm.ui.terminal

import android.content.Context
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroidSize
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.pasteText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.res.ResourcesCompat
import com.appevol.agentsterm.core.ui.R as CoreUiR
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.model.GhosttyCellWide
import com.appevol.agentsterm.terminal.model.GhosttyCursorStyle
import com.appevol.agentsterm.terminal.model.GhosttyStyleFlags
import com.appevol.agentsterm.terminal.model.TerminalCellPoint
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalLinkDetector
import com.appevol.agentsterm.terminal.model.TerminalLinkMatch
import com.appevol.agentsterm.terminal.model.TerminalRow
import com.appevol.agentsterm.terminal.model.TerminalSelection
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TERMINAL_PADDING_DP = 6
private const val RESIZE_DEBOUNCE_MS = 120L
private const val SELECTION_HANDLE_RADIUS_DP = 8
private const val SELECTION_HANDLE_HIT_RADIUS_DP = 28
private const val AUTO_SCROLL_INTERVAL_MS = 90L
private const val AUTO_SCROLL_EDGE_ROWS = 1.5f
private const val SELECTION_FILL_ALPHA = 0.34f
private const val LINK_UNDERLINE_ALPHA = 0.72f
private const val MAX_ALT_SCROLL_STEPS = 5
internal const val SEMANTICS_DEBOUNCE_MS = 300L
private const val SEMANTICS_A11Y_MAX_INTERVAL_MS = 1_000L

@Immutable
internal data class TerminalCanvasCallbacks(
    val onResize: (cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) -> Unit =
        { _, _, _, _ ->
        },
    val onTapTerminal: () -> Unit = {},
    val onScrollLines: (Int) -> Unit = {},
    val onAltScreenScrollKey: (isUp: Boolean) -> Unit = {},
    val onSelectWord: (col: Int, row: Int) -> Boolean = { _, _ -> false },
    val onBeginHandleDrag: (isStartHandle: Boolean) -> Boolean = { false },
    val onExtendSelection: (col: Int, row: Int) -> Boolean = { _, _ -> false },
    val onSelectionFinished: () -> Unit = {},
    val onClearSelection: () -> Unit = {},
    val onDismissContextMenu: () -> Unit = {},
    val onPaste: () -> Unit = {},
    val onResolveLinkAt: (col: Int, row: Int) -> String? = { _, _ -> null },
    val onOpenLink: (String) -> Unit = {},
    val onPinchZoom: (Float) -> Unit = {},
)

private data class TerminalFontMetrics(
    val regularTypeface: Typeface,
    val boldTypeface: Typeface,
    val italicTypeface: Typeface,
    val boldItalicTypeface: Typeface,
    val textSizePx: Float,
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    val baselineOffsetPx: Float,
)

private data class HandleGeometry(
    val padPx: Float,
    val cellWidthPx: Float,
    val cellHeightPx: Float,
    val radiusPx: Float,
    val hitRadiusPx: Float,
)

private class TerminalCanvasDrawEnv(
    val metrics: TerminalFontMetrics,
    val textPaint: Paint,
    val bgPaint: Paint,
    val decoPaint: Paint,
    val padPx: Float,
) {
    lateinit var canvas: android.graphics.Canvas
}

private class RunCharBuffer(initialCapacity: Int = 256) {
    var chars: CharArray = CharArray(initialCapacity)

    fun ensureCapacity(minSize: Int): CharArray {
        if (chars.size < minSize) {
            chars = CharArray(max(minSize, chars.size * 2))
        }
        return chars
    }
}

private class FallbackLinkCache {
    private var revision: Long = Long.MIN_VALUE
    private var links: List<TerminalLinkMatch> = emptyList()

    fun resolve(frame: TerminalFrame): List<TerminalLinkMatch> {
        frame.detectedLinks?.let {
            return it
        }
        if (revision != frame.revision) {
            revision = frame.revision
            links = TerminalLinkDetector.detectLinks(frame)
        }
        return links
    }
}

private data class TerminalGestureEnv(
    val geomProvider: () -> HandleGeometry,
    val canvasHeightPxProvider: () -> Float,
    val coroutineScope: CoroutineScope,
    val frameProvider: () -> TerminalFrame?,
    val hasContextMenuProvider: () -> Boolean,
    val linksProvider: (TerminalFrame) -> List<TerminalLinkMatch>,
    val callbacksProvider: () -> TerminalCanvasCallbacks,
    val performLongPressHaptic: () -> Unit,
    val performHandleHaptic: () -> Unit,
) {
    val geom: HandleGeometry
        get() = geomProvider()

    val canvasHeightPx: Float
        get() = canvasHeightPxProvider()
}

private data class SelectionDragSpec(
    val pointerId: androidx.compose.ui.input.pointer.PointerId,
    val initialCell: TerminalCellPoint?,
    val xBiasPx: Float,
    val yBiasPx: Float,
)

@Composable
private fun rememberTerminalFontMetrics(fontSizeSp: Float): TerminalFontMetrics {
    val context = LocalContext.current
    val density = LocalDensity.current
    val textSizePx = with(density) { fontSizeSp.sp.toPx() }

    val baseRegular =
        remember(context) {
            runCatching { ResourcesCompat.getFont(context, CoreUiR.font.jetbrains_mono) }
                .getOrNull() ?: Typeface.MONOSPACE
        }
    val baseBold =
        remember(context, baseRegular) {
            runCatching { ResourcesCompat.getFont(context, CoreUiR.font.jetbrains_mono_bold) }
                .getOrNull() ?: Typeface.create(baseRegular, Typeface.BOLD)
        }
    val baseItalic = remember(baseRegular) { Typeface.create(baseRegular, Typeface.ITALIC) }
    val baseBoldItalic = remember(baseBold) { Typeface.create(baseBold, Typeface.BOLD_ITALIC) }

    return remember(baseRegular, baseBold, baseItalic, baseBoldItalic, textSizePx) {
        val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = baseRegular
                textSize = textSizePx
            }
        val fm = paint.fontMetrics
        val cellWidth = max(4f, paint.measureText("M"))
        val cellHeight = max(8f, ceil((fm.descent - fm.ascent + fm.leading).toDouble()).toFloat())
        val baselineOffset = -fm.ascent
        TerminalFontMetrics(
            regularTypeface = baseRegular,
            boldTypeface = baseBold,
            italicTypeface = baseItalic,
            boldItalicTypeface = baseBoldItalic,
            textSizePx = textSizePx,
            cellWidthPx = cellWidth,
            cellHeightPx = cellHeight,
            baselineOffsetPx = baselineOffset,
        )
    }
}

@Composable
internal fun TerminalGridCanvas(
    frameState: State<TerminalFrame?>,
    fallbackBgColor: Color,
    fontSizeSp: Float,
    resizeKey: String,
    callbacks: TerminalCanvasCallbacks,
    modifier: Modifier = Modifier,
    hasContextMenu: Boolean = false,
) {
    val context = LocalContext.current
    val metrics = rememberTerminalFontMetrics(fontSizeSp)
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()
    val padPx = with(density) { TERMINAL_PADDING_DP.dp.toPx() }
    val handleRadiusPx = with(density) { SELECTION_HANDLE_RADIUS_DP.dp.toPx() }
    val handleHitRadiusPx = with(density) { SELECTION_HANDLE_HIT_RADIUS_DP.dp.toPx() }
    val selectionAccentColor = MaterialTheme.colorScheme.primary
    val selectionFillArgb =
        remember(selectionAccentColor) {
            selectionAccentColor.copy(alpha = SELECTION_FILL_ALPHA).toArgb()
        }
    val selectionHandleArgb = remember(selectionAccentColor) { selectionAccentColor.toArgb() }
    val linkAccentArgb =
        remember(selectionAccentColor) {
            selectionAccentColor.copy(alpha = LINK_UNDERLINE_ALPHA).toArgb()
        }

    val latestCallbacks by rememberUpdatedState(callbacks)
    val latestHasContextMenu by rememberUpdatedState(hasContextMenu)
    val latestHaptic by rememberUpdatedState(haptic)

    val textPaint =
        remember(metrics) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = metrics.regularTypeface
                textSize = metrics.textSizePx
            }
        }
    val bgPaint = remember { Paint() }
    val decoPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val handlePaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    val handlePath = remember { Path() }
    val runChars = remember { RunCharBuffer() }
    val linkCache = remember { FallbackLinkCache() }
    val drawEnv =
        remember(metrics, textPaint, bgPaint, decoPaint, padPx) {
            TerminalCanvasDrawEnv(
                metrics = metrics,
                textPaint = textPaint,
                bgPaint = bgPaint,
                decoPaint = decoPaint,
                padPx = padPx,
            )
        }

    // Decoupled accessibility/semantics text updated off the main thread only after rapid output
    // settles (or at most once per second while TalkBack touch exploration is active). Conflating
    // and checking revision after each debounce sleep avoids per-frame coroutine allocations.
    val semanticsTextState = remember { mutableStateOf<AnnotatedString?>(null) }
    LaunchedEffect(frameState, context) {
        val a11yManager =
            context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        var publishedRevision = Long.MIN_VALUE
        var lastPublishedMs = 0L
        snapshotFlow { frameState.value }
            .conflate()
            .collect { initialFrame ->
                if (initialFrame == null) {
                    publishedRevision = Long.MIN_VALUE
                    semanticsTextState.value = null
                    return@collect
                }
                if (initialFrame.revision == publishedRevision) return@collect
                var latest: TerminalFrame = initialFrame
                while (true) {
                    delay(SEMANTICS_DEBOUNCE_MS)
                    val current = frameState.value
                    if (current == null) {
                        publishedRevision = Long.MIN_VALUE
                        semanticsTextState.value = null
                        break
                    }
                    val touchExploration = a11yManager?.isTouchExplorationEnabled == true
                    val maxIntervalElapsed =
                        touchExploration &&
                            lastPublishedMs > 0L &&
                            SystemClock.uptimeMillis() - lastPublishedMs >=
                                SEMANTICS_A11Y_MAX_INTERVAL_MS
                    if (current.revision == latest.revision || maxIntervalElapsed) {
                        val plain = withContext(Dispatchers.Default) { current.toPlainText() }
                        semanticsTextState.value =
                            if (plain.isNotEmpty()) AnnotatedString(plain) else null
                        publishedRevision = current.revision
                        lastPublishedMs = SystemClock.uptimeMillis()
                        break
                    }
                    latest = current
                }
            }
    }

    val handleGeom =
        remember(
            padPx,
            metrics.cellWidthPx,
            metrics.cellHeightPx,
            handleRadiusPx,
            handleHitRadiusPx,
        ) {
            HandleGeometry(
                padPx = padPx,
                cellWidthPx = metrics.cellWidthPx,
                cellHeightPx = metrics.cellHeightPx,
                radiusPx = handleRadiusPx,
                hitRadiusPx = handleHitRadiusPx,
            )
        }

    val latestHandleGeom by rememberUpdatedState(handleGeom)

    BoxWithConstraints(
        modifier =
            modifier
                .background(fallbackBgColor)
                .pointerInput(frameState) {
                    val gestureEnv =
                        TerminalGestureEnv(
                            geomProvider = { latestHandleGeom },
                            canvasHeightPxProvider = { size.height.toFloat() },
                            coroutineScope = coroutineScope,
                            frameProvider = { frameState.value },
                            hasContextMenuProvider = { latestHasContextMenu },
                            linksProvider = { f -> linkCache.resolve(f) },
                            callbacksProvider = { latestCallbacks },
                            performLongPressHaptic = {
                                latestHaptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            },
                            performHandleHaptic = {
                                latestHaptic.performHapticFeedback(
                                    HapticFeedbackType.TextHandleMove,
                                )
                            },
                        )
                    awaitEachGesture { handleTerminalGesture(gestureEnv) }
                }
                .semantics {
                    contentDescription = "Interactive terminal"
                    val a11yText = semanticsTextState.value
                    if (a11yText != null) {
                        text = a11yText
                    }
                    pasteText {
                        latestCallbacks.onPaste()
                        true
                    }
                }
                .testTag("pty_terminal_canvas"),
    ) {
        val availWidthPx = (constraints.maxWidth - (padPx * 2f)).coerceAtLeast(metrics.cellWidthPx)
        val availHeightPx =
            (constraints.maxHeight - (padPx * 2f)).coerceAtLeast(metrics.cellHeightPx)
        val computedCols =
            floor((availWidthPx / metrics.cellWidthPx).toDouble())
                .toInt()
                .coerceIn(PtyTabSession.MIN_COLS, PtyTabSession.MAX_COLS)
        val computedRows =
            floor((availHeightPx / metrics.cellHeightPx).toDouble())
                .toInt()
                .coerceIn(PtyTabSession.MIN_ROWS, PtyTabSession.MAX_ROWS)

        var hasSentInitialResize by remember(resizeKey) { mutableStateOf(false) }
        val cellWidthPxInt = metrics.cellWidthPx.roundToInt().coerceAtLeast(1)
        val cellHeightPxInt = metrics.cellHeightPx.roundToInt().coerceAtLeast(1)
        LaunchedEffect(resizeKey, computedCols, computedRows, cellWidthPxInt, cellHeightPxInt) {
            if (!hasSentInitialResize) {
                hasSentInitialResize = true
                latestCallbacks.onResize(
                    computedCols,
                    computedRows,
                    cellWidthPxInt,
                    cellHeightPxInt,
                )
            } else {
                delay(RESIZE_DEBOUNCE_MS)
                latestCallbacks.onResize(
                    computedCols,
                    computedRows,
                    cellWidthPxInt,
                    cellHeightPxInt,
                )
            }
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val f = frameState.value ?: return@Canvas
            appTrace(AppTrace.TERMINAL_CANVAS_DRAW) {
                val canvas = drawContext.canvas.nativeCanvas
                drawEnv.canvas = canvas
                val cw = metrics.cellWidthPx
                val ch = metrics.cellHeightPx

                bgPaint.color = f.defaultBgArgb
                canvas.drawRect(0f, 0f, size.width, size.height, bgPaint)

                val runBuf = runChars.ensureCapacity(f.cols)
                val selection = f.selection

                for (rowIdx in f.grid.indices) {
                    val row = f.grid[rowIdx]
                    val topY = padPx + rowIdx * ch
                    val bottomY = topY + ch

                    // Pass 1: coalesce contiguous cell backgrounds.
                    drawRowBackgrounds(drawEnv, row, topY, bottomY)

                    // Pass 1.5: selection highlight fill for this row.
                    val rowSel = selection?.boundsForRow(rowIdx)
                    if (rowSel != null && f.cols > 0) {
                        val startCol = rowSel.first.coerceIn(0, f.cols - 1)
                        val endCol = rowSel.last.coerceIn(startCol, f.cols - 1)
                        bgPaint.color = selectionFillArgb
                        canvas.drawRect(
                            padPx + startCol * cw,
                            topY,
                            padPx + (endCol + 1) * cw,
                            bottomY,
                            bgPaint,
                        )
                    }

                    // Pass 2: draw coalesced styled text runs and decorations.
                    drawRowTextAndDecorations(drawEnv, row, runBuf, topY)

                    // Pass 2.5a: subtle underline for OSC 8 hyperlink cells.
                    drawOsc8LinkUnderlines(drawEnv, row, linkAccentArgb, topY)
                }

                // Pass 2.5b: subtle underlines for detected plain-text URLs.
                drawDetectedLinkUnderlines(
                    drawEnv,
                    linkCache.resolve(f),
                    linkAccentArgb,
                    f.grid.size,
                )

                // Pass 3: cursor.
                drawTerminalCursor(drawEnv, f)

                // Pass 4: selection teardrop handles.
                if (selection != null) {
                    drawSelectionHandles(
                        canvas = canvas,
                        paint = handlePaint,
                        path = handlePath,
                        selection = selection,
                        geom = handleGeom,
                        handleArgb = selectionHandleArgb,
                    )
                }
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.handleTerminalGesture(env: TerminalGestureEnv) {
    val down = awaitFirstDown(requireUnconsumed = false)
    val initialFrame = env.frameProvider()

    // Case 1: Dragging an existing start or end selection handle.
    val hitHandle =
        initialFrame?.selection?.let { sel ->
            hitTestSelectionHandle(down.position, sel, env.geom)
        }
    if (hitHandle != null) {
        down.consume()
        env.performHandleHaptic()
        if (env.callbacksProvider().onBeginHandleDrag(hitHandle)) {
            trackSelectionDrag(
                env = env,
                spec =
                    SelectionDragSpec(
                        pointerId = down.id,
                        initialCell = null,
                        xBiasPx = if (hitHandle) 0f else -env.geom.cellWidthPx * 0.5f,
                        yBiasPx = -env.geom.radiusPx * 1.15f,
                    ),
            )
            env.callbacksProvider().onSelectionFinished()
        }
        return
    }

    // Case 2: Disambiguate tap vs vertical scroll drag vs pinch zoom vs long-press selection.
    var releasedBeforeTimeout = false
    var firstDragChange: PointerInputChange? = null
    var multiTouchStarted = false

    val waited =
        withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val event = awaitPointerEvent()
                if (event.changes.count { it.pressed } >= 2) {
                    multiTouchStarted = true
                    event.changes.forEach { it.consume() }
                    return@withTimeoutOrNull Unit
                }
                val change = event.changes.firstOrNull { it.id == down.id }
                if (change == null || !change.pressed) {
                    releasedBeforeTimeout = true
                    return@withTimeoutOrNull Unit
                }
                if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                    firstDragChange = change
                    return@withTimeoutOrNull Unit
                }
            }
        }

    when {
        multiTouchStarted -> trackPinchZoom(env)

        releasedBeforeTimeout -> handleTerminalTap(down.position, env)

        firstDragChange != null -> trackScrollDrag(down.id, firstDragChange, env)

        waited == null -> handleTerminalLongPress(down, env)
    }
}

private suspend fun AwaitPointerEventScope.trackPinchZoom(env: TerminalGestureEnv) {
    val touchSlop = viewConfiguration.touchSlop
    var zoomAccum = 1f
    var pastTouchSlop = false

    while (true) {
        val event = awaitPointerEvent()
        val pressedCount = event.changes.count { it.pressed }
        event.changes.forEach { it.consume() }
        if (pressedCount == 0) break
        if (pressedCount < 2) continue

        val zoomChange = event.calculateZoom()
        if (!zoomChange.isFinite() || zoomChange <= 0f || zoomChange == 1f) continue

        if (pastTouchSlop) {
            env.callbacksProvider().onPinchZoom(zoomChange)
        } else {
            zoomAccum *= zoomChange
            val centroidSize = event.calculateCentroidSize(useCurrent = false)
            if (abs(1f - zoomAccum) * centroidSize > touchSlop) {
                pastTouchSlop = true
                env.callbacksProvider().onPinchZoom(zoomAccum)
                zoomAccum = 1f
            }
        }
    }
}

private suspend fun AwaitPointerEventScope.handleTerminalLongPress(
    down: PointerInputChange,
    env: TerminalGestureEnv,
) {
    val f = env.frameProvider() ?: return
    val anchor = pixelToCell(down.position, env.geom, f.cols, f.rows, clamp = true) ?: return
    env.performLongPressHaptic()
    if (env.callbacksProvider().onSelectWord(anchor.col, anchor.row)) {
        trackSelectionDrag(
            env = env,
            spec =
                SelectionDragSpec(
                    pointerId = down.id,
                    initialCell = anchor,
                    xBiasPx = 0f,
                    yBiasPx = 0f,
                ),
        )
        env.callbacksProvider().onSelectionFinished()
    }
}

private fun handleTerminalTap(position: Offset, env: TerminalGestureEnv) {
    val frame = env.frameProvider()
    val callbacks = env.callbacksProvider()
    if (frame?.selection != null) {
        callbacks.onClearSelection()
        return
    }
    if (env.hasContextMenuProvider()) {
        callbacks.onDismissContextMenu()
        return
    }
    if (frame != null) {
        val cell = pixelToCell(position, env.geom, frame.cols, frame.rows, clamp = false)
        if (cell != null) {
            val rowObj = frame.grid.getOrNull(cell.row)
            val needsNativeLookup =
                rowObj != null &&
                    ((cell.col in 0 until rowObj.cellCount && rowObj.hasHyperlinkAt(cell.col)) ||
                        TerminalLinkDetector.logicalLineWrapsOffscreen(frame.grid, cell.row))
            val url =
                if (needsNativeLookup) {
                    callbacks.onResolveLinkAt(cell.col, cell.row)
                        ?: TerminalLinkDetector.findLinkAt(
                                env.linksProvider(frame),
                                cell.col,
                                cell.row,
                            )
                            ?.url
                } else {
                    TerminalLinkDetector.findLinkAt(env.linksProvider(frame), cell.col, cell.row)
                        ?.url
                }
            if (url != null) {
                callbacks.onOpenLink(url)
                return
            }
        }
    }
    callbacks.onTapTerminal()
}

private suspend fun AwaitPointerEventScope.trackScrollDrag(
    pointerId: androidx.compose.ui.input.pointer.PointerId,
    firstChange: PointerInputChange,
    env: TerminalGestureEnv,
) {
    val threshold = env.geom.cellHeightPx.coerceAtLeast(12f)
    var accumPx = 0f

    fun applyDelta(dy: Float) {
        accumPx += dy
        val steps = (accumPx / threshold).toInt()
        if (steps != 0) {
            accumPx -= steps * threshold
            val isAlt = env.frameProvider()?.isAlternateScreen == true
            val cb = env.callbacksProvider()
            if (isAlt) {
                val count = abs(steps).coerceAtMost(MAX_ALT_SCROLL_STEPS)
                repeat(count) { cb.onAltScreenScrollKey(steps > 0) }
            } else {
                // Dragging finger down reveals older lines (negative Ghostty delta).
                cb.onScrollLines(-steps)
            }
        }
    }

    applyDelta(firstChange.positionChange().y)
    firstChange.consume()

    while (true) {
        val event = awaitPointerEvent()
        if (event.changes.count { it.pressed } >= 2) {
            event.changes.forEach { it.consume() }
            trackPinchZoom(env)
            return
        }
        val change = event.changes.firstOrNull { it.id == pointerId } ?: break
        if (!change.pressed) {
            change.consume()
            break
        }
        val dy = change.positionChange().y
        if (dy != 0f) {
            applyDelta(dy)
            change.consume()
        }
    }
}

private class SelectionDragTracker(
    private val env: TerminalGestureEnv,
    private val spec: SelectionDragSpec,
) {
    private var lastCell = spec.initialCell
    private var initializedDirection = spec.initialCell == null
    private var autoScrollDir = 0
    private var autoScrollJob: Job? = null
    private val edgeZonePx = (env.geom.cellHeightPx * AUTO_SCROLL_EDGE_ROWS).coerceAtLeast(24f)

    fun onMove(position: Offset) {
        val f = env.frameProvider() ?: return
        if (f.cols <= 0 || f.rows <= 0) return
        updateCell(position, f)
        updateAutoScroll(computeAutoScrollDirection(position.y, f.isAlternateScreen))
    }

    fun cancel() {
        autoScrollJob?.cancel()
        autoScrollJob = null
    }

    private fun updateCell(position: Offset, frame: TerminalFrame) {
        val adjusted = Offset(position.x + spec.xBiasPx, position.y + spec.yBiasPx)
        val cell = pixelToCell(adjusted, env.geom, frame.cols, frame.rows, clamp = true) ?: return
        if (cell == lastCell) return
        maybeReverseAnchor(cell)
        lastCell = cell
        env.callbacksProvider().onExtendSelection(cell.col, cell.row)
    }

    private fun maybeReverseAnchor(cell: TerminalCellPoint) {
        val anchor = spec.initialCell
        if (initializedDirection || anchor == null) return
        initializedDirection = true
        val beforeAnchor =
            cell.row < anchor.row || (cell.row == anchor.row && cell.col < anchor.col)
        if (beforeAnchor) {
            env.callbacksProvider().onBeginHandleDrag(true)
        }
    }

    private fun computeAutoScrollDirection(y: Float, isAltScreen: Boolean): Int =
        when {
            isAltScreen -> 0
            y < edgeZonePx -> -1
            y > env.canvasHeightPx - edgeZonePx -> 1
            else -> 0
        }

    private fun updateAutoScroll(dir: Int) {
        if (dir == autoScrollDir) return
        autoScrollDir = dir
        cancel()
        if (dir == 0) return
        autoScrollJob =
            env.coroutineScope.launch {
                while (isActive) {
                    delay(AUTO_SCROLL_INTERVAL_MS)
                    val f = env.frameProvider() ?: break
                    if (f.isAlternateScreen) break
                    val cb = env.callbacksProvider()
                    cb.onScrollLines(dir)
                    val edgeRow = if (dir < 0) 0 else (f.rows - 1).coerceAtLeast(0)
                    cb.onExtendSelection(lastCell?.col ?: 0, edgeRow)
                }
            }
    }
}

private suspend fun AwaitPointerEventScope.trackSelectionDrag(
    env: TerminalGestureEnv,
    spec: SelectionDragSpec,
) {
    val tracker = SelectionDragTracker(env, spec)
    try {
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == spec.pointerId } ?: break
            if (!change.pressed) {
                change.consume()
                break
            }
            tracker.onMove(change.position)
            change.consume()
        }
    } finally {
        tracker.cancel()
    }
}

private fun pixelToCell(
    position: Offset,
    geom: HandleGeometry,
    cols: Int,
    rows: Int,
    clamp: Boolean,
): TerminalCellPoint? {
    if (cols <= 0 || rows <= 0) return null
    val rawCol = floor(((position.x - geom.padPx) / geom.cellWidthPx).toDouble()).toInt()
    val rawRow = floor(((position.y - geom.padPx) / geom.cellHeightPx).toDouble()).toInt()
    if (!clamp && (rawCol !in 0 until cols || rawRow !in 0 until rows)) {
        return null
    }
    return TerminalCellPoint(
        col = rawCol.coerceIn(0, cols - 1),
        row = rawRow.coerceIn(0, rows - 1),
    )
}

private fun handleTeardropCenter(
    point: TerminalCellPoint,
    isStart: Boolean,
    geom: HandleGeometry,
): Offset {
    val anchorX = geom.padPx + (if (isStart) point.col else point.col + 1) * geom.cellWidthPx
    val anchorY = geom.padPx + (point.row + 1) * geom.cellHeightPx
    val dx = if (isStart) -geom.radiusPx * 0.72f else geom.radiusPx * 0.72f
    val dy = geom.radiusPx * 1.15f
    return Offset(anchorX + dx, anchorY + dy)
}

/** Returns `true` for start handle hit, `false` for end handle hit, or `null` if neither hit. */
private fun hitTestSelectionHandle(
    position: Offset,
    selection: TerminalSelection,
    geom: HandleGeometry,
): Boolean? {
    val startDist =
        selection.startHandle?.let {
            (position - handleTeardropCenter(it, isStart = true, geom = geom)).getDistance()
        }
    val endDist =
        selection.endHandle?.let {
            (position - handleTeardropCenter(it, isStart = false, geom = geom)).getDistance()
        }
    val startHit = startDist != null && startDist <= geom.hitRadiusPx
    val endHit = endDist != null && endDist <= geom.hitRadiusPx
    return when {
        startHit && endHit -> startDist <= endDist
        startHit -> true
        endHit -> false
        else -> null
    }
}

private fun drawRowBackgrounds(
    env: TerminalCanvasDrawEnv,
    row: TerminalRow,
    topY: Float,
    bottomY: Float,
) {
    val count = row.cellCount
    val bgs = row.bgArgb
    val cw = env.metrics.cellWidthPx
    var col = 0
    while (col < count) {
        val bg = bgs[col]
        if (bg == 0) {
            col++
            continue
        }
        val startCol = col
        while (col < count && bgs[col] == bg) {
            col++
        }
        env.bgPaint.color = bg
        env.canvas.drawRect(
            env.padPx + startCol * cw,
            topY,
            env.padPx + col * cw,
            bottomY,
            env.bgPaint,
        )
    }
}

private fun drawRowTextAndDecorations(
    env: TerminalCanvasDrawEnv,
    row: TerminalRow,
    runBuf: CharArray,
    topY: Float,
) {
    val count = row.cellCount
    val baselineY = topY + env.metrics.baselineOffsetPx
    var col = 0
    while (col < count) {
        if (isCellSkippedOrBlank(row, col)) {
            col++
            continue
        }
        val fg = row.fgAt(col)
        val flags = row.styleFlagsAt(col)
        applyCellTextPaint(env, fg, flags)
        col =
            if (isCellCoalescableAscii(row, col, flags)) {
                drawCoalescedAsciiRun(env, row, col, fg, flags, runBuf, topY, baselineY)
            } else {
                drawSingleCell(env, row, col, flags, topY, baselineY)
                col + 1
            }
    }
}

private fun hasAnyDecoration(flags: Int): Boolean =
    GhosttyStyleFlags.underlineStyle(flags) != 0 ||
        (flags and (GhosttyStyleFlags.STRIKETHROUGH or GhosttyStyleFlags.OVERLINE)) != 0

private fun isCellSkippedOrBlank(row: TerminalRow, col: Int): Boolean {
    val wide = row.wideAt(col)
    val flags = row.styleFlagsAt(col)
    if (
        wide == GhosttyCellWide.SPACER_TAIL ||
            wide == GhosttyCellWide.SPACER_HEAD ||
            (flags and GhosttyStyleFlags.INVISIBLE) != 0
    ) {
        return true
    }
    val ch = row.asciiChars[col]
    val isEmpty =
        ch == TerminalRow.ASCII_EMPTY ||
            (ch == TerminalRow.ASCII_COMPLEX && row.complexTexts?.get(col).isNullOrEmpty())
    return isEmpty && !hasAnyDecoration(flags)
}

private fun isCellCoalescableAscii(row: TerminalRow, col: Int, flags: Int): Boolean {
    if (row.wideAt(col) != GhosttyCellWide.NARROW || (flags and GhosttyStyleFlags.INVISIBLE) != 0) {
        return false
    }
    val ch = row.asciiChars[col]
    return ch == TerminalRow.ASCII_EMPTY || ch in ' '..'~'
}

private fun applyCellTextPaint(env: TerminalCanvasDrawEnv, fgArgb: Int, flags: Int) {
    val isBold = (flags and GhosttyStyleFlags.BOLD) != 0
    val isItalic = (flags and GhosttyStyleFlags.ITALIC) != 0
    val isFaint = (flags and GhosttyStyleFlags.FAINT) != 0
    env.textPaint.typeface =
        when {
            isBold && isItalic -> env.metrics.boldItalicTypeface
            isBold -> env.metrics.boldTypeface
            isItalic -> env.metrics.italicTypeface
            else -> env.metrics.regularTypeface
        }
    env.textPaint.color = if (isFaint) applyFaintAlpha(fgArgb) else fgArgb
}

private fun drawSingleCell(
    env: TerminalCanvasDrawEnv,
    row: TerminalRow,
    startCol: Int,
    flags: Int,
    topY: Float,
    baselineY: Float,
) {
    val cw = env.metrics.cellWidthPx
    val left = env.padPx + startCol * cw
    val text = row.textAt(startCol)
    if (text.isNotEmpty()) {
        env.canvas.drawText(text, left, baselineY, env.textPaint)
    }
    if (hasAnyDecoration(flags)) {
        val spanCols = if (row.wideAt(startCol) == GhosttyCellWide.WIDE) 2 else 1
        drawCellDecorations(
            canvas = env.canvas,
            paint = env.decoPaint,
            fg = env.textPaint.color,
            flags = flags,
            bounds =
                CellDecorationBounds(
                    left = left,
                    right = env.padPx + (startCol + spanCols) * cw,
                    topY = topY,
                    baselineY = baselineY,
                    cellHeight = env.metrics.cellHeightPx,
                ),
        )
    }
}

private fun drawCoalescedAsciiRun(
    env: TerminalCanvasDrawEnv,
    row: TerminalRow,
    startCol: Int,
    fg: Int,
    flags: Int,
    runBuf: CharArray,
    topY: Float,
    baselineY: Float,
): Int {
    val count = row.cellCount
    val fgs = row.fgArgb
    val styles = row.styleFlags
    val ascii = row.asciiChars
    val expectedStyle = flags.toShort()
    var col = startCol
    var runLen = 0
    while (col < count && runLen < runBuf.size) {
        if (fgs[col] != fg || styles[col] != expectedStyle) break
        if (row.wideAt(col) != GhosttyCellWide.NARROW) break
        val ch = ascii[col]
        val outChar =
            when {
                ch == TerminalRow.ASCII_EMPTY -> ' '
                ch in ' '..'~' -> ch
                else -> break
            }
        runBuf[runLen++] = outChar
        col++
    }
    val cw = env.metrics.cellWidthPx
    val left = env.padPx + startCol * cw
    val right = env.padPx + col * cw
    env.canvas.drawText(runBuf, 0, runLen, left, baselineY, env.textPaint)
    if (hasAnyDecoration(flags)) {
        drawCellDecorations(
            canvas = env.canvas,
            paint = env.decoPaint,
            fg = env.textPaint.color,
            flags = flags,
            bounds =
                CellDecorationBounds(
                    left = left,
                    right = right,
                    topY = topY,
                    baselineY = baselineY,
                    cellHeight = env.metrics.cellHeightPx,
                ),
        )
    }
    return col
}

private fun drawOsc8LinkUnderlines(
    env: TerminalCanvasDrawEnv,
    row: TerminalRow,
    linkArgb: Int,
    topY: Float,
) {
    val count = row.cellCount
    val cw = env.metrics.cellWidthPx
    val ch = env.metrics.cellHeightPx
    val baselineY = topY + env.metrics.baselineOffsetPx
    val thickness = max(1.25f, ch * 0.06f)
    val y = (baselineY + thickness * 1.4f).coerceAtMost(topY + ch - thickness)
    env.decoPaint.color = linkArgb
    env.decoPaint.style = Paint.Style.FILL
    var col = 0
    while (col < count) {
        val hasLink =
            row.hasHyperlinkAt(col) && GhosttyStyleFlags.underlineStyle(row.styleFlagsAt(col)) == 0
        if (!hasLink) {
            col++
            continue
        }
        val startCol = col
        while (
            col < count &&
                row.hasHyperlinkAt(col) &&
                GhosttyStyleFlags.underlineStyle(row.styleFlagsAt(col)) == 0
        ) {
            col++
        }
        env.canvas.drawRect(
            env.padPx + startCol * cw,
            y,
            env.padPx + col * cw,
            y + thickness,
            env.decoPaint,
        )
    }
}

private fun drawDetectedLinkUnderlines(
    env: TerminalCanvasDrawEnv,
    links: List<TerminalLinkMatch>,
    linkArgb: Int,
    rowCount: Int,
) {
    if (links.isEmpty()) return
    val cw = env.metrics.cellWidthPx
    val ch = env.metrics.cellHeightPx
    val thickness = max(1.25f, ch * 0.06f)
    env.decoPaint.color = linkArgb
    env.decoPaint.style = Paint.Style.FILL
    for (match in links) {
        for (span in match.spans) {
            if (span.row !in 0 until rowCount) continue
            val topY = env.padPx + span.row * ch
            val y =
                (topY + env.metrics.baselineOffsetPx + thickness * 1.4f).coerceAtMost(
                    topY + ch - thickness,
                )
            env.canvas.drawRect(
                env.padPx + span.startCol * cw,
                y,
                env.padPx + (span.endCol + 1) * cw,
                y + thickness,
                env.decoPaint,
            )
        }
    }
}

private fun drawTerminalCursor(env: TerminalCanvasDrawEnv, frame: TerminalFrame) {
    val cur = frame.cursor
    if (!cur.visible || !cur.inViewport || cur.y !in frame.grid.indices) return
    val cw = env.metrics.cellWidthPx
    val ch = env.metrics.cellHeightPx
    val cursorCol = if (cur.wideTail) (cur.x - 1).coerceAtLeast(0) else cur.x
    val row = frame.grid[cur.y]
    val isWideCursor =
        cur.wideTail ||
            (cursorCol in 0 until row.cellCount && row.wideAt(cursorCol) == GhosttyCellWide.WIDE)
    val cx = env.padPx + cursorCol * cw
    val cy = env.padPx + cur.y * ch
    val cursorWidth = if (isWideCursor) cw * 2f else cw
    val stroke = max(2f, cw * 0.14f)
    when (cur.style) {
        GhosttyCursorStyle.BAR -> {
            env.bgPaint.color = frame.cursorArgb
            env.canvas.drawRect(cx, cy, cx + stroke, cy + ch, env.bgPaint)
        }

        GhosttyCursorStyle.UNDERLINE -> {
            env.bgPaint.color = frame.cursorArgb
            env.canvas.drawRect(cx, cy + ch - stroke, cx + cursorWidth, cy + ch, env.bgPaint)
        }

        GhosttyCursorStyle.BLOCK_HOLLOW -> {
            env.decoPaint.style = Paint.Style.STROKE
            env.decoPaint.strokeWidth = stroke
            env.decoPaint.color = frame.cursorArgb
            env.canvas.drawRect(cx, cy, cx + cursorWidth, cy + ch, env.decoPaint)
            env.decoPaint.style = Paint.Style.FILL
        }

        else -> {
            env.bgPaint.color = (frame.cursorArgb and 0x00FFFFFF) or (0x88 shl 24)
            env.canvas.drawRect(cx, cy, cx + cursorWidth, cy + ch, env.bgPaint)
        }
    }
}

private fun drawSelectionHandles(
    canvas: android.graphics.Canvas,
    paint: Paint,
    path: Path,
    selection: TerminalSelection,
    geom: HandleGeometry,
    handleArgb: Int,
) {
    paint.color = handleArgb
    paint.style = Paint.Style.FILL
    selection.startHandle?.let { pt ->
        drawSingleHandle(canvas, paint, path, pt, isStart = true, geom = geom)
    }
    selection.endHandle?.let { pt ->
        drawSingleHandle(canvas, paint, path, pt, isStart = false, geom = geom)
    }
}

private fun drawSingleHandle(
    canvas: android.graphics.Canvas,
    paint: Paint,
    path: Path,
    point: TerminalCellPoint,
    isStart: Boolean,
    geom: HandleGeometry,
) {
    val edgeX = geom.padPx + (if (isStart) point.col else point.col + 1) * geom.cellWidthPx
    val topY = geom.padPx + point.row * geom.cellHeightPx
    val bottomY = topY + geom.cellHeightPx
    val stemHalf = max(1.25f, geom.cellWidthPx * 0.1f)
    canvas.drawRect(edgeX - stemHalf, topY, edgeX + stemHalf, bottomY, paint)

    val center = handleTeardropCenter(point, isStart = isStart, geom = geom)
    val r = geom.radiusPx
    canvas.drawCircle(center.x, center.y, r, paint)

    // Pointed corner connecting the circle cleanly to the cell selection edge.
    path.reset()
    path.moveTo(edgeX, bottomY)
    if (isStart) {
        path.lineTo(center.x, center.y - r)
        path.lineTo(center.x + r, center.y)
    } else {
        path.lineTo(center.x - r, center.y)
        path.lineTo(center.x, center.y - r)
    }
    path.close()
    canvas.drawPath(path, paint)
}

private fun applyFaintAlpha(argb: Int): Int {
    val alpha = ((argb ushr 24) * 145) / 255
    return (argb and 0x00FFFFFF) or (alpha shl 24)
}

private data class CellDecorationBounds(
    val left: Float,
    val right: Float,
    val topY: Float,
    val baselineY: Float,
    val cellHeight: Float,
)

private fun drawCellDecorations(
    canvas: android.graphics.Canvas,
    paint: Paint,
    fg: Int,
    flags: Int,
    bounds: CellDecorationBounds,
) {
    paint.color = fg
    paint.style = Paint.Style.FILL
    val thickness = max(1.5f, bounds.cellHeight * 0.07f)
    if (GhosttyStyleFlags.underlineStyle(flags) != 0) {
        val y =
            (bounds.baselineY + thickness * 1.4f).coerceAtMost(
                bounds.topY + bounds.cellHeight - thickness,
            )
        canvas.drawRect(bounds.left, y, bounds.right, y + thickness, paint)
    }
    if ((flags and GhosttyStyleFlags.STRIKETHROUGH) != 0) {
        val y = bounds.topY + bounds.cellHeight * 0.52f
        canvas.drawRect(bounds.left, y, bounds.right, y + thickness, paint)
    }
    if ((flags and GhosttyStyleFlags.OVERLINE) != 0) {
        canvas.drawRect(bounds.left, bounds.topY, bounds.right, bounds.topY + thickness, paint)
    }
}
