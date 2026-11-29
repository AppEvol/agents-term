package com.appevol.agentsterm.ui.terminal

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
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
import com.appevol.agentsterm.terminal.TerminalFrame
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

private const val TERMINAL_PADDING_DP = 6
private const val RESIZE_DEBOUNCE_MS = 120L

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
    onResize: (cols: Int, rows: Int, cellWidthPx: Int, cellHeightPx: Int) -> Unit,
    onTapTerminal: () -> Unit,
    onScrollLines: (Int) -> Unit,
    onAltScreenScrollKey: (isUp: Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val metrics = rememberTerminalFontMetrics(fontSizeSp)
    val density = LocalDensity.current
    val padPx = with(density) { TERMINAL_PADDING_DP.dp.toPx() }
    val latestOnResize by rememberUpdatedState(onResize)
    val latestOnTapTerminal by rememberUpdatedState(onTapTerminal)
    val latestFrame by rememberUpdatedState(frame)
    val latestScrollLines by rememberUpdatedState(onScrollLines)
    val latestAltScroll by rememberUpdatedState(onAltScreenScrollKey)

    val textPaint =
        remember(metrics) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = metrics.regularTypeface
                textSize = metrics.textSizePx
            }
        }
    val bgPaint = remember { Paint() }
    val decoPaint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }

    val screenAccessibilityText =
        remember(frame?.revision) {
            frame?.toPlainText().orEmpty()
        }

    BoxWithConstraints(
        modifier =
            modifier
                .background(fallbackBgColor)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { latestOnTapTerminal() })
                }
                .pointerInput(metrics.cellHeightPx) {
                    var accumPx = 0f
                    detectVerticalDragGestures(
                        onDragStart = { accumPx = 0f },
                        onVerticalDrag = { _, dragAmount ->
                            accumPx += dragAmount
                            val threshold = metrics.cellHeightPx.coerceAtLeast(12f)
                            val steps = (accumPx / threshold).toInt()
                            if (steps != 0) {
                                accumPx -= steps * threshold
                                val isAlt = latestFrame?.isAlternateScreen == true
                                if (isAlt) {
                                    val count = abs(steps).coerceAtMost(5)
                                    repeat(count) {
                                        latestAltScroll(steps > 0)
                                    }
                                } else {
                                    // Dragging finger down reveals older lines (negative Ghostty
                                    // delta).
                                    latestScrollLines(-steps)
                                }
                            }
                        },
                    )
                }
                .semantics {
                    contentDescription = "Interactive terminal"
                    if (screenAccessibilityText.isNotEmpty()) {
                        text = AnnotatedString(screenAccessibilityText)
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
                latestOnResize(computedCols, computedRows, cellWidthPxInt, cellHeightPxInt)
            } else {
                delay(RESIZE_DEBOUNCE_MS)
                latestOnResize(computedCols, computedRows, cellWidthPxInt, cellHeightPxInt)
            }
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val f = frame ?: return@Canvas
            val canvas = drawContext.canvas.nativeCanvas
            val cw = metrics.cellWidthPx
            val ch = metrics.cellHeightPx
            val baselineOffset = metrics.baselineOffsetPx

            bgPaint.color = f.defaultBgArgb
            canvas.drawRect(0f, 0f, size.width, size.height, bgPaint)

            val runBuilder = StringBuilder(f.cols)

            for (rowIdx in f.grid.indices) {
                val row = f.grid[rowIdx]
                val cells = row.cells
                val topY = padPx + rowIdx * ch
                val bottomY = topY + ch

                // Pass 1: coalesce contiguous cell backgrounds.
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
                    bgPaint.color = bg
                    canvas.drawRect(
                        padPx + startCol * cw,
                        topY,
                        padPx + col * cw,
                        bottomY,
                        bgPaint,
                    )
                }

                // Pass 2: draw coalesced styled text runs and decorations.
                val baselineY = topY + baselineOffset
                col = 0
                while (col < cells.size) {
                    val cell = cells[col]
                    if (
                        cell.wide == GhosttyCellWide.SPACER_TAIL ||
                            cell.wide == GhosttyCellWide.SPACER_HEAD ||
                            cell.isInvisible
                    ) {
                        col++
                        continue
                    }

                    val hasText = cell.text.isNotEmpty()
                    val hasLineDeco = cell.hasUnderline || cell.isStrikethrough || cell.isOverline
                    if (!hasText && !hasLineDeco) {
                        col++
                        continue
                    }

                    val fg = cell.fgArgb
                    val flags = cell.styleFlags
                    val startCol = col

                    textPaint.typeface =
                        when {
                            cell.isBold && cell.isItalic -> metrics.boldItalicTypeface
                            cell.isBold -> metrics.boldTypeface
                            cell.isItalic -> metrics.italicTypeface
                            else -> metrics.regularTypeface
                        }
                    textPaint.color = if (cell.isFaint) applyFaintAlpha(fg) else fg

                    if (!cell.isCoalescableAscii()) {
                        if (hasText) {
                            canvas.drawText(cell.text, padPx + startCol * cw, baselineY, textPaint)
                        }
                        val spanCols = if (cell.wide == GhosttyCellWide.WIDE) 2 else 1
                        if (hasLineDeco) {
                            drawCellDecorations(
                                canvas = canvas,
                                paint = decoPaint,
                                fg = textPaint.color,
                                flags = flags,
                                bounds =
                                    CellDecorationBounds(
                                        left = padPx + startCol * cw,
                                        right = padPx + (startCol + spanCols) * cw,
                                        topY = topY,
                                        baselineY = baselineY,
                                        cellHeight = ch,
                                    ),
                            )
                        }
                        col += 1
                    } else {
                        runBuilder.setLength(0)
                        while (col < cells.size && cells[col].canCoalesceWith(fg, flags)) {
                            val next = cells[col]
                            runBuilder.append(if (next.text.isEmpty()) ' ' else next.text[0])
                            col++
                        }
                        val runText = runBuilder.toString()
                        val left = padPx + startCol * cw
                        val right = padPx + col * cw
                        canvas.drawText(runText, left, baselineY, textPaint)
                        if (hasLineDeco) {
                            drawCellDecorations(
                                canvas = canvas,
                                paint = decoPaint,
                                fg = textPaint.color,
                                flags = flags,
                                bounds =
                                    CellDecorationBounds(
                                        left = left,
                                        right = right,
                                        topY = topY,
                                        baselineY = baselineY,
                                        cellHeight = ch,
                                    ),
                            )
                        }
                    }
                }
            }

            // Pass 3: cursor.
            val cur = f.cursor
            if (cur.visible && cur.inViewport && cur.y in f.grid.indices) {
                val cursorCol = if (cur.wideTail) (cur.x - 1).coerceAtLeast(0) else cur.x
                val isWideCursor =
                    cur.wideTail ||
                        f.grid[cur.y].cells.getOrNull(cursorCol)?.wide == GhosttyCellWide.WIDE
                val cx = padPx + cursorCol * cw
                val cy = padPx + cur.y * ch
                val cursorWidth = if (isWideCursor) cw * 2f else cw
                val stroke = max(2f, cw * 0.14f)
                when (cur.style) {
                    GhosttyCursorStyle.BAR -> {
                        bgPaint.color = f.cursorArgb
                        canvas.drawRect(cx, cy, cx + stroke, cy + ch, bgPaint)
                    }

                    GhosttyCursorStyle.UNDERLINE -> {
                        bgPaint.color = f.cursorArgb
                        canvas.drawRect(cx, cy + ch - stroke, cx + cursorWidth, cy + ch, bgPaint)
                    }

                    GhosttyCursorStyle.BLOCK_HOLLOW -> {
                        decoPaint.style = Paint.Style.STROKE
                        decoPaint.strokeWidth = stroke
                        decoPaint.color = f.cursorArgb
                        canvas.drawRect(cx, cy, cx + cursorWidth, cy + ch, decoPaint)
                        decoPaint.style = Paint.Style.FILL
                    }

                    else -> {
                        // Semi-transparent block cursor keeps underlying glyph legible.
                        bgPaint.color = (f.cursorArgb and 0x00FFFFFF) or (0x88 shl 24)
                        canvas.drawRect(cx, cy, cx + cursorWidth, cy + ch, bgPaint)
                    }
                }
            }
        }
    }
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
