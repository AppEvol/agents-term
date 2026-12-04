package com.appevol.agentsterm.ui.terminal

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import com.appevol.agentsterm.R
import com.appevol.agentsterm.terminal.GhosttyCellWide
import com.appevol.agentsterm.terminal.GhosttyCursorStyle
import com.appevol.agentsterm.terminal.GhosttyStyleFlags
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.TerminalCell
import com.appevol.agentsterm.terminal.TerminalCellPoint
import com.appevol.agentsterm.terminal.TerminalFrame
import com.appevol.agentsterm.terminal.TerminalLinkDetector
import com.appevol.agentsterm.terminal.TerminalLinkMatch
import com.appevol.agentsterm.terminal.TerminalSelection
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private const val TERMINAL_PADDING_DP = 6
private const val RESIZE_DEBOUNCE_MS = 120L
private const val SELECTION_HANDLE_RADIUS_DP = 8
private const val SELECTION_HANDLE_HIT_RADIUS_DP = 28
private const val AUTO_SCROLL_INTERVAL_MS = 90L
private const val AUTO_SCROLL_EDGE_ROWS = 1.5f
private const val SELECTION_FILL_ALPHA = 0.34f
private const val LINK_UNDERLINE_ALPHA = 0.72f
private const val MAX_ALT_SCROLL_STEPS = 5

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

private data class TerminalCanvasDrawEnv(
    val canvas: android.graphics.Canvas,
    val metrics: TerminalFontMetrics,
    val textPaint: Paint,
    val bgPaint: Paint,
    val decoPaint: Paint,
    val padPx: Float,
)

private data class TerminalGestureEnv(
    val geom: HandleGeometry,
    val canvasHeightPx: Float,
    val coroutineScope: CoroutineScope,
    val frameProvider: () -> TerminalFrame?,
    val hasContextMenuProvider: () -> Boolean,
    val linksProvider: () -> List<TerminalLinkMatch>,
    val callbacksProvider: () -> TerminalCanvasCallbacks,
    val performLongPressHaptic: () -> Unit,
    val performHandleHaptic: () -> Unit,
)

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
            runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono) }.getOrNull()
                ?: Typeface.MONOSPACE
        }
    val baseBold =
        remember(context, baseRegular) {
            runCatching { ResourcesCompat.getFont(context, R.font.jetbrains_mono_bold) }.getOrNull()
                ?: Typeface.create(baseRegular, Typeface.BOLD)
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
    frame: TerminalFrame?,
    fallbackBgColor: Color,
    fontSizeSp: Float,
    resizeKey: Any,
    callbacks: TerminalCanvasCallbacks,
    modifier: Modifier = Modifier,
    hasContextMenu: Boolean = false,
) {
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
    val latestFrame by rememberUpdatedState(frame)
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

    val screenAccessibilityText =
        remember(frame?.revision) {
            frame?.toPlainText().orEmpty()
        }
    val detectedLinks =
        remember(frame?.revision) {
            frame?.let(TerminalLinkDetector::detectLinks).orEmpty()
        }
    val latestDetectedLinks by rememberUpdatedState(detectedLinks)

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

    BoxWithConstraints(
        modifier =
            modifier
                .background(fallbackBgColor)
                .pointerInput(handleGeom) {
                    val gestureEnv =
                        TerminalGestureEnv(
                            geom = handleGeom,
                            canvasHeightPx = size.height.toFloat(),
                            coroutineScope = coroutineScope,
                            frameProvider = { latestFrame },
                            hasContextMenuProvider = { latestHasContextMenu },
                            linksProvider = { latestDetectedLinks },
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
                    if (screenAccessibilityText.isNotEmpty()) {
                        text = AnnotatedString(screenAccessibilityText)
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
            val f = frame ?: return@Canvas
            appTrace(AppTrace.TERMINAL_CANVAS_DRAW) {
                val canvas = drawContext.canvas.nativeCanvas
                val drawEnv =
                    TerminalCanvasDrawEnv(
                        canvas = canvas,
                        metrics = metrics,
                        textPaint = textPaint,
                        bgPaint = bgPaint,
                        decoPaint = decoPaint,
                        padPx = padPx,
                    )
                val cw = metrics.cellWidthPx
                val ch = metrics.cellHeightPx

                bgPaint.color = f.defaultBgArgb
                canvas.drawRect(0f, 0f, size.width, size.height, bgPaint)

                val runBuilder = StringBuilder(f.cols)
                val selection = f.selection

                for (rowIdx in f.grid.indices) {
                    val row = f.grid[rowIdx]
                    val cells = row.cells
                    val topY = padPx + rowIdx * ch
                    val bottomY = topY + ch

                    // Pass 1: coalesce contiguous cell backgrounds.
                    drawRowBackgrounds(drawEnv, cells, topY, bottomY)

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
                    drawRowTextAndDecorations(drawEnv, cells, runBuilder, topY)

                    // Pass 2.5a: subtle underline for OSC 8 hyperlink cells.
                    drawOsc8LinkUnderlines(drawEnv, cells, linkAccentArgb, topY)
                }

                // Pass 2.5b: subtle underlines for detected plain-text URLs.
                drawDetectedLinkUnderlines(drawEnv, detectedLinks, linkAccentArgb, f.grid.size)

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

    // Case 2: Disambiguate tap vs vertical scroll drag vs long-press selection.
    var releasedBeforeTimeout = false
    var firstDragChange: PointerInputChange? = null

    val waited =
        withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
            while (true) {
                val event = awaitPointerEvent()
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
        releasedBeforeTimeout -> handleTerminalTap(down.position, env)

        firstDragChange != null -> trackScrollDrag(down.id, firstDragChange, env)

        waited == null -> {
            val f = env.frameProvider() ?: return
            val anchor =
                pixelToCell(down.position, env.geom, f.cols, f.rows, clamp = true) ?: return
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
            val url =
                callbacks.onResolveLinkAt(cell.col, cell.row)
                    ?: TerminalLinkDetector.findLinkAt(env.linksProvider(), cell.col, cell.row)?.url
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
    cells: List<TerminalCell>,
    topY: Float,
    bottomY: Float,
) {
    val cw = env.metrics.cellWidthPx
    var col = 0
    while (col < cells.size) {
        val bg = cells[col].bgArgb
        if (bg == 0) {
            col++
            continue
        }
        val startCol = col
        while (col < cells.size && cells[col].bgArgb == bg) {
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
    cells: List<TerminalCell>,
    runBuilder: StringBuilder,
    topY: Float,
) {
    val baselineY = topY + env.metrics.baselineOffsetPx
    var col = 0
    while (col < cells.size) {
        val cell = cells[col]
        if (cell.isSkippedOrBlank()) {
            col++
            continue
        }
        applyCellTextPaint(env, cell)
        col =
            if (cell.isCoalescableAscii()) {
                drawCoalescedAsciiRun(env, cells, col, runBuilder, topY, baselineY)
            } else {
                drawSingleCell(env, cell, col, topY, baselineY)
                col + 1
            }
    }
}

private fun TerminalCell.isSkippedOrBlank(): Boolean {
    if (wide == GhosttyCellWide.SPACER_TAIL || wide == GhosttyCellWide.SPACER_HEAD || isInvisible) {
        return true
    }
    return text.isEmpty() && !hasUnderline && !isStrikethrough && !isOverline
}

private fun applyCellTextPaint(env: TerminalCanvasDrawEnv, cell: TerminalCell) {
    env.textPaint.typeface =
        when {
            cell.isBold && cell.isItalic -> env.metrics.boldItalicTypeface
            cell.isBold -> env.metrics.boldTypeface
            cell.isItalic -> env.metrics.italicTypeface
            else -> env.metrics.regularTypeface
        }
    env.textPaint.color = if (cell.isFaint) applyFaintAlpha(cell.fgArgb) else cell.fgArgb
}

private fun drawSingleCell(
    env: TerminalCanvasDrawEnv,
    cell: TerminalCell,
    startCol: Int,
    topY: Float,
    baselineY: Float,
) {
    val cw = env.metrics.cellWidthPx
    val left = env.padPx + startCol * cw
    if (cell.text.isNotEmpty()) {
        env.canvas.drawText(cell.text, left, baselineY, env.textPaint)
    }
    if (cell.hasUnderline || cell.isStrikethrough || cell.isOverline) {
        val spanCols = if (cell.wide == GhosttyCellWide.WIDE) 2 else 1
        drawCellDecorations(
            canvas = env.canvas,
            paint = env.decoPaint,
            fg = env.textPaint.color,
            flags = cell.styleFlags,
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
    cells: List<TerminalCell>,
    startCol: Int,
    runBuilder: StringBuilder,
    topY: Float,
    baselineY: Float,
): Int {
    val first = cells[startCol]
    val fg = first.fgArgb
    val flags = first.styleFlags
    var col = startCol
    runBuilder.setLength(0)
    while (col < cells.size && cells[col].canCoalesceWith(fg, flags)) {
        val next = cells[col]
        runBuilder.append(if (next.text.isEmpty()) ' ' else next.text[0])
        col++
    }
    val cw = env.metrics.cellWidthPx
    val left = env.padPx + startCol * cw
    val right = env.padPx + col * cw
    env.canvas.drawText(runBuilder.toString(), left, baselineY, env.textPaint)
    if (first.hasUnderline || first.isStrikethrough || first.isOverline) {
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
    cells: List<TerminalCell>,
    linkArgb: Int,
    topY: Float,
) {
    val cw = env.metrics.cellWidthPx
    val ch = env.metrics.cellHeightPx
    val baselineY = topY + env.metrics.baselineOffsetPx
    val thickness = max(1.25f, ch * 0.06f)
    val y = (baselineY + thickness * 1.4f).coerceAtMost(topY + ch - thickness)
    env.decoPaint.color = linkArgb
    env.decoPaint.style = Paint.Style.FILL
    var col = 0
    while (col < cells.size) {
        if (!cells[col].hasHyperlink || cells[col].hasUnderline) {
            col++
            continue
        }
        val startCol = col
        while (col < cells.size && cells[col].hasHyperlink && !cells[col].hasUnderline) {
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
    val isWideCursor =
        cur.wideTail || frame.grid[cur.y].cells.getOrNull(cursorCol)?.wide == GhosttyCellWide.WIDE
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

private fun TerminalCell.isCoalescableAscii(): Boolean {
    val singleAscii = text.isEmpty() || (text.length == 1 && text[0] in ' '..'~')
    return wide == GhosttyCellWide.NARROW && !isInvisible && singleAscii
}

private fun TerminalCell.canCoalesceWith(fg: Int, flags: Int): Boolean =
    fgArgb == fg && styleFlags == flags && isCoalescableAscii()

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
