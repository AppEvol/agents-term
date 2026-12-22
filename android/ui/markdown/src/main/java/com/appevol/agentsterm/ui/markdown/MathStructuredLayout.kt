package com.appevol.agentsterm.ui.markdown

import android.graphics.Path
import com.appevol.agentsterm.markdown.MathAccentKind
import com.appevol.agentsterm.markdown.MathAlignment
import com.appevol.agentsterm.markdown.MathDelimiterKind
import com.appevol.agentsterm.markdown.MathNode
import com.appevol.agentsterm.markdown.MathUnderOverKind
import kotlin.math.max

internal fun MathLayoutEngine.layoutAccent(node: MathNode.Accent, level: Int): MathBox {
    val fontSize = fontSizeFor(level)
    val base = layoutNode(node.base, level)
    val stroke = ruleThickness(fontSize)
    val gap = fontSize * 0.13f
    val accentBaseY = -(base.visualAscent + gap)
    val accentWidth =
        when (node.kind) {
            MathAccentKind.WideHat,
            MathAccentKind.WideTilde,
            MathAccentKind.Bar -> max(base.width * 0.92f, fontSize * 0.45f)
            MathAccentKind.Overline -> base.width
            MathAccentKind.Vec -> max(base.width * 0.95f, fontSize * 0.56f)
            MathAccentKind.Hat,
            MathAccentKind.Tilde ->
                minOf(max(base.width * 0.78f, fontSize * 0.36f), fontSize * 0.58f)
            MathAccentKind.Dot,
            MathAccentKind.DDot -> fontSize * 0.36f
        }
    val totalWidth = max(base.width, accentWidth)
    val baseX = (totalWidth - base.width) * 0.5f
    val accentX = (totalWidth - accentWidth) * 0.5f
    val accentBox = buildAccentBox(node.kind, accentWidth, fontSize, stroke)

    return MathBox.Container(
        children =
            listOf(
                MathBox.Placed(base, dx = baseX, dy = 0f),
                MathBox.Placed(accentBox, dx = accentX, dy = accentBaseY),
            ),
        width = totalWidth,
        ascent = max(base.ascent, -accentBaseY + accentBox.ascent),
        descent = base.descent,
    )
}

private fun buildAccentBox(
    kind: MathAccentKind,
    width: Float,
    fontSize: Float,
    stroke: Float,
): MathBox =
    when (kind) {
        MathAccentKind.Hat,
        MathAccentKind.WideHat ->
            buildHatAccentBox(kind == MathAccentKind.WideHat, width, fontSize, stroke)
        MathAccentKind.Bar,
        MathAccentKind.Overline ->
            MathBox.HorizontalRule(width, stroke, yOffsetFromBaseline = -stroke * 0.5f)
        MathAccentKind.Tilde,
        MathAccentKind.WideTilde -> buildTildeAccentBox(width, fontSize, stroke)
        MathAccentKind.Vec -> buildVecAccentBox(width, fontSize, stroke)
        MathAccentKind.Dot -> buildDotsAccentBox(count = 1, width, fontSize, stroke)
        MathAccentKind.DDot -> buildDotsAccentBox(count = 2, width, fontSize, stroke)
    }

private fun buildHatAccentBox(
    wide: Boolean,
    width: Float,
    fontSize: Float,
    stroke: Float,
): MathBox {
    val h = fontSize * if (wide) 0.22f else 0.18f
    val path =
        Path().apply {
            moveTo(0f, 0f)
            lineTo(width * 0.5f, -h)
            lineTo(width, 0f)
        }
    return MathBox.StrokedPath(path, stroke, width, ascent = h + stroke, descent = stroke * 0.5f)
}

private fun buildTildeAccentBox(width: Float, fontSize: Float, stroke: Float): MathBox {
    val amp = fontSize * 0.11f
    val path =
        Path().apply {
            moveTo(0f, -amp * 0.4f)
            cubicTo(width * 0.3f, -amp * 1.8f, width * 0.7f, amp * 0.8f, width, -amp * 0.6f)
        }
    return MathBox.StrokedPath(
        path,
        stroke,
        width,
        ascent = amp * 1.6f + stroke,
        descent = stroke * 0.5f,
    )
}

private fun buildVecAccentBox(width: Float, fontSize: Float, stroke: Float): MathBox {
    val head = fontSize * 0.14f
    val shaftY = -head * 0.8f
    val path =
        Path().apply {
            moveTo(0f, shaftY)
            lineTo(width, shaftY)
            moveTo(width - head * 1.15f, shaftY - head * 0.8f)
            lineTo(width, shaftY)
            lineTo(width - head * 1.15f, shaftY + head * 0.8f)
        }
    return MathBox.StrokedPath(
        path,
        stroke,
        width,
        ascent = head * 1.8f + stroke,
        descent = stroke * 0.5f,
    )
}

private fun buildDotsAccentBox(count: Int, width: Float, fontSize: Float, stroke: Float): MathBox {
    val r = (stroke * 0.95f).coerceAtLeast(1.4f)
    val path =
        Path().apply {
            if (count == 1) {
                addCircle(width * 0.5f, -r, r, Path.Direction.CW)
            } else {
                val sep = fontSize * 0.13f
                addCircle(width * 0.5f - sep, -r, r, Path.Direction.CW)
                addCircle(width * 0.5f + sep, -r, r, Path.Direction.CW)
            }
        }
    return MathBox.FilledPath(path, width, ascent = r * 2f, descent = 0f)
}

private const val DELIM_OUTER_PAD_RATIO = 0.12f
private const val MATRIX_OUTER_PAD_RATIO = 0.16f

internal fun MathLayoutEngine.layoutDelimited(
    left: MathDelimiterKind,
    right: MathDelimiterKind,
    body: MathBox,
    level: Int,
    outerPadRatio: Float = DELIM_OUTER_PAD_RATIO,
): MathBox {
    val fontSize = fontSizeFor(level)
    val axis = axisHeight(fontSize)
    val stroke = ruleThickness(fontSize) * 1.05f
    val halfSpan =
        max(
            max(body.ascent - axis, body.descent + axis),
            fontSize * 0.58f,
        ) + fontSize * 0.08f
    val topY = -(axis + halfSpan)
    val bottomY = -axis + halfSpan
    val delimHeight = bottomY - topY

    val leftWidth = delimiterWidth(left, delimHeight, fontSize)
    val rightWidth = delimiterWidth(right, delimHeight, fontSize)
    val innerPad = fontSize * 0.10f
    val outerPad = fontSize * outerPadRatio

    val children = ArrayList<MathBox.Placed>(3)
    var x = 0f
    if (left != MathDelimiterKind.None) {
        x += outerPad
        val leftPath = buildDelimiterPath(left, isLeft = true, leftWidth, topY, bottomY, stroke)
        children.add(
            MathBox.Placed(
                MathBox.StrokedPath(leftPath, stroke, leftWidth, ascent = -topY, descent = bottomY),
                dx = x,
                dy = 0f,
            ),
        )
        x += leftWidth + innerPad
    }
    children.add(MathBox.Placed(body, dx = x, dy = 0f))
    x += body.width
    if (right != MathDelimiterKind.None) {
        x += innerPad
        val rightPath = buildDelimiterPath(right, isLeft = false, rightWidth, topY, bottomY, stroke)
        children.add(
            MathBox.Placed(
                MathBox.StrokedPath(
                    rightPath,
                    stroke,
                    rightWidth,
                    ascent = -topY,
                    descent = bottomY,
                ),
                dx = x,
                dy = 0f,
            ),
        )
        x += rightWidth + outerPad
    }

    return MathBox.Container(
        children = children,
        width = x,
        ascent = max(body.ascent, -topY),
        descent = max(body.descent, bottomY),
    )
}

private fun delimiterWidth(kind: MathDelimiterKind, height: Float, fontSize: Float): Float =
    when (kind) {
        MathDelimiterKind.None -> 0f
        MathDelimiterKind.Pipe -> fontSize * 0.24f
        MathDelimiterKind.DoublePipe -> fontSize * 0.42f
        MathDelimiterKind.Brace ->
            (fontSize * 0.42f + height * 0.05f).coerceAtMost(fontSize * 0.68f)
        else -> (fontSize * 0.34f + height * 0.04f).coerceAtMost(fontSize * 0.58f)
    }

private class GridMetrics(
    val measured: List<List<MathBox>>,
    val colWidths: FloatArray,
    val rowAscents: FloatArray,
    val rowDescents: FloatArray,
)

private fun MathLayoutEngine.measureGrid(rows: List<List<MathNode>>, level: Int): GridMetrics? {
    val measured = rows.map { row -> row.map { layoutNode(it, level) } }
    val colCount = measured.maxOfOrNull { it.size } ?: 0
    if (colCount == 0) return null
    val colWidths = FloatArray(colCount)
    val rowAscents = FloatArray(measured.size)
    val rowDescents = FloatArray(measured.size)
    for (r in measured.indices) {
        for (c in measured[r].indices) {
            val cell = measured[r][c]
            colWidths[c] = max(colWidths[c], cell.width)
            rowAscents[r] = max(rowAscents[r], cell.ascent)
            rowDescents[r] = max(rowDescents[r], cell.descent)
        }
    }
    return GridMetrics(measured, colWidths, rowAscents, rowDescents)
}

internal fun MathLayoutEngine.layoutMatrix(node: MathNode.Matrix, level: Int): MathBox {
    val fontSize = fontSizeFor(level)
    val axis = axisHeight(fontSize)
    val grid = measureGrid(node.rows, level) ?: return MathBox.Empty(0f)

    val colGap = fontSize * 0.95f
    val rowGap = fontSize * 0.40f
    val colCount = grid.colWidths.size
    val totalW = grid.colWidths.sum() + colGap * (colCount - 1).coerceAtLeast(0)
    val totalH =
        grid.measured.indices
            .sumOf { (grid.rowAscents[it] + grid.rowDescents[it]).toDouble() }
            .toFloat() + rowGap * (grid.measured.size - 1).coerceAtLeast(0)
    val startTopY = -axis - totalH * 0.5f

    val children = ArrayList<MathBox.Placed>(grid.measured.size * colCount)
    var yTop = startTopY
    for (r in grid.measured.indices) {
        val rowBaselineY = yTop + grid.rowAscents[r]
        var x = 0f
        for (c in grid.measured[r].indices) {
            val cell = grid.measured[r][c]
            val align = node.alignments.getOrElse(c) { MathAlignment.Center }
            val dx =
                when (align) {
                    MathAlignment.Left -> x
                    MathAlignment.Center -> x + (grid.colWidths[c] - cell.width) * 0.5f
                    MathAlignment.Right -> x + (grid.colWidths[c] - cell.width)
                }
            children.add(MathBox.Placed(cell, dx = dx, dy = rowBaselineY))
            x += grid.colWidths[c] + colGap
        }
        yTop += grid.rowAscents[r] + grid.rowDescents[r] + rowGap
    }

    val gridBox =
        MathBox.Container(
            children = children,
            width = totalW,
            ascent = -startTopY,
            descent = startTopY + totalH,
        )
    return layoutDelimited(
        node.left,
        node.right,
        gridBox,
        level,
        outerPadRatio = MATRIX_OUTER_PAD_RATIO,
    )
}

internal fun MathLayoutEngine.layoutAligned(node: MathNode.Aligned, level: Int): MathBox {
    val fontSize = fontSizeFor(level)
    val axis = axisHeight(fontSize)
    val grid = measureGrid(node.rows, level) ?: return MathBox.Empty(0f)
    val colCount = grid.colWidths.size

    // In LaTeX `aligned`, even columns (0, 2, ...) are right-aligned and odd columns (1, 3, ...)
    // are left-aligned, with wide separation between alignment pairs (after odd columns).
    val (colOffsets, totalW) =
        computeAlignedColumnOffsets(grid.colWidths, pairGap = fontSize * 1.45f)
    val totalH = computeAlignedTotalHeight(grid, node.extraRowGaps, fontSize)
    val startTopY = -axis - totalH * 0.5f

    val children = ArrayList<MathBox.Placed>(grid.measured.size * colCount)
    var yTop = startTopY
    for (r in grid.measured.indices) {
        val rowBaselineY = yTop + grid.rowAscents[r]
        placeAlignedRow(
            grid.measured[r],
            grid.colWidths,
            colOffsets,
            colCount,
            rowBaselineY,
            children,
        )
        val extra = node.extraRowGaps.getOrElse(r) { false }
        yTop += grid.rowAscents[r] + grid.rowDescents[r] + fontSize * if (extra) 0.78f else 0.44f
    }

    return MathBox.Container(
        children = children,
        width = totalW,
        ascent = -startTopY,
        descent = startTopY + totalH,
    )
}

private fun computeAlignedColumnOffsets(
    colWidths: FloatArray,
    pairGap: Float,
): Pair<FloatArray, Float> {
    val offsets = FloatArray(colWidths.size)
    var x = 0f
    for (c in colWidths.indices) {
        offsets[c] = x
        x += colWidths[c]
        if (c < colWidths.lastIndex && (c and 1) == 1) {
            x += pairGap
        }
    }
    return offsets to x
}

private fun computeAlignedTotalHeight(
    grid: GridMetrics,
    extraRowGaps: List<Boolean>,
    fontSize: Float,
): Float {
    var totalH = 0f
    for (r in grid.measured.indices) {
        totalH += grid.rowAscents[r] + grid.rowDescents[r]
        if (r < grid.measured.lastIndex) {
            val extra = extraRowGaps.getOrElse(r) { false }
            totalH += fontSize * if (extra) 0.78f else 0.44f
        }
    }
    return totalH
}

private fun placeAlignedRow(
    row: List<MathBox>,
    colWidths: FloatArray,
    colOffsets: FloatArray,
    colCount: Int,
    rowBaselineY: Float,
    out: MutableList<MathBox.Placed>,
) {
    for (c in row.indices) {
        val cell = row[c]
        val rightAligned = (c and 1) == 0 && colCount > 1
        val dx =
            if (rightAligned) {
                colOffsets[c] + (colWidths[c] - cell.width)
            } else {
                colOffsets[c]
            }
        out.add(MathBox.Placed(cell, dx = dx, dy = rowBaselineY))
    }
}

internal fun MathLayoutEngine.layoutBoxed(node: MathNode.Boxed, level: Int): MathBox {
    val fontSize = fontSizeFor(level)
    val body = layoutNode(node.body, level)
    val stroke = ruleThickness(fontSize) * 1.1f
    val padH = fontSize * 0.58f
    val padV = fontSize * 0.46f
    val totalW = body.width + padH * 2f
    val ascent = body.ascent + padV
    val descent = body.descent + padV
    val border = MathBox.BorderRect(stroke, width = totalW, ascent = ascent, descent = descent)
    return MathBox.Container(
        children =
            listOf(
                MathBox.Placed(border, dx = 0f, dy = 0f),
                MathBox.Placed(body, dx = padH, dy = 0f),
            ),
        width = totalW,
        ascent = ascent,
        descent = descent,
    )
}

internal fun MathLayoutEngine.layoutUnderOver(node: MathNode.UnderOver, level: Int): MathBox {
    val fontSize = fontSizeFor(level)
    val body = layoutNode(node.body, level)
    val annotation = layoutNode(node.annotation, minOf(level + 1, 2))
    val stroke = ruleThickness(fontSize)
    val isBrace =
        node.kind == MathUnderOverKind.Underbrace || node.kind == MathUnderOverKind.Overbrace
    val isOver = node.kind == MathUnderOverKind.Overbrace || node.kind == MathUnderOverKind.Overset

    val braceWidth = if (isBrace) max(body.width, fontSize * 0.85f) else 0f
    val totalW = max(max(body.width, annotation.width), braceWidth)
    val bodyX = (totalW - body.width) * 0.5f
    val annX = (totalW - annotation.width) * 0.5f
    val gap = fontSize * 0.14f

    val children = ArrayList<MathBox.Placed>(3)
    children.add(MathBox.Placed(body, dx = bodyX, dy = 0f))

    var ascent = body.ascent
    var descent = body.descent

    if (isBrace) {
        val braceH = fontSize * 0.34f
        val bracePath =
            buildHorizontalBracePath(braceWidth, braceH, isOver = isOver, strokeWidth = stroke)
        val braceBox =
            MathBox.StrokedPath(
                path = bracePath,
                strokeWidth = stroke,
                width = braceWidth,
                ascent = braceH * 0.5f,
                descent = braceH * 0.5f,
            )
        val braceX = (totalW - braceWidth) * 0.5f
        if (isOver) {
            val braceCenterY = -(body.ascent + gap + braceH * 0.5f)
            val annBaselineY = braceCenterY - braceH * 0.5f - gap - annotation.descent
            children.add(MathBox.Placed(braceBox, dx = braceX, dy = braceCenterY))
            children.add(MathBox.Placed(annotation, dx = annX, dy = annBaselineY))
            ascent = max(ascent, -(annBaselineY - annotation.ascent))
        } else {
            val braceCenterY = body.descent + gap + braceH * 0.5f
            val annBaselineY = braceCenterY + braceH * 0.5f + gap + annotation.ascent
            children.add(MathBox.Placed(braceBox, dx = braceX, dy = braceCenterY))
            children.add(MathBox.Placed(annotation, dx = annX, dy = annBaselineY))
            descent = max(descent, annBaselineY + annotation.descent)
        }
    } else if (isOver) {
        val annBaselineY = -(body.ascent + gap + annotation.descent)
        children.add(MathBox.Placed(annotation, dx = annX, dy = annBaselineY))
        ascent = max(ascent, -(annBaselineY - annotation.ascent))
    } else {
        val annBaselineY = body.descent + gap + annotation.ascent
        children.add(MathBox.Placed(annotation, dx = annX, dy = annBaselineY))
        descent = max(descent, annBaselineY + annotation.descent)
    }

    return MathBox.Container(
        children = children,
        width = totalW,
        ascent = ascent,
        descent = descent,
    )
}

internal fun MathLayoutEngine.layoutExtensibleArrow(
    node: MathNode.ExtensibleArrow,
    level: Int,
): MathBox {
    val fontSize = fontSizeFor(level)
    val axis = axisHeight(fontSize)
    val stroke = ruleThickness(fontSize) * 1.05f
    val scriptLevel = minOf(level + 1, 2)
    val above = layoutNode(node.above, scriptLevel)
    val below = node.below?.let { layoutNode(it, scriptLevel) }

    val labelWidth = max(above.width, below?.width ?: 0f)
    val headLen = fontSize * 0.24f
    val headHalfH = fontSize * 0.20f
    val arrowWidth = max(labelWidth + headLen + fontSize * 0.42f, fontSize * 1.45f)
    val relationPad = fontSize * 0.26f
    val shaftY = -axis
    val shaftPath =
        Path().apply {
            moveTo(0f, shaftY)
            lineTo(arrowWidth, shaftY)
            if (node.isRight) {
                moveTo(arrowWidth - headLen, shaftY - headHalfH)
                lineTo(arrowWidth, shaftY)
                lineTo(arrowWidth - headLen, shaftY + headHalfH)
            } else {
                moveTo(headLen, shaftY - headHalfH)
                lineTo(0f, shaftY)
                lineTo(headLen, shaftY + headHalfH)
            }
        }
    val arrowBox =
        MathBox.StrokedPath(
            path = shaftPath,
            strokeWidth = stroke,
            width = arrowWidth,
            ascent = max(axis + headHalfH + stroke, 0f),
            descent = max(-axis + headHalfH + stroke, 0f),
        )

    val coreWidth = max(arrowWidth, labelWidth)
    val gap = fontSize * 0.14f
    val labelNudge = if (node.isRight) -headLen * 0.20f else headLen * 0.20f
    val children = ArrayList<MathBox.Placed>(3)
    children.add(
        MathBox.Placed(arrowBox, dx = relationPad + (coreWidth - arrowWidth) * 0.5f, dy = 0f),
    )

    var ascent = arrowBox.ascent
    var descent = arrowBox.descent
    val aboveDx = relationPad + (coreWidth - above.width) * 0.5f + labelNudge
    val aboveBaselineY = shaftY - headHalfH - gap - above.visualDescent
    children.add(MathBox.Placed(above, dx = aboveDx, dy = aboveBaselineY))
    ascent = max(ascent, -(aboveBaselineY - above.visualAscent))

    if (below != null) {
        val belowDx = relationPad + (coreWidth - below.width) * 0.5f + labelNudge
        val belowBaselineY = shaftY + headHalfH + gap + below.visualAscent
        children.add(MathBox.Placed(below, dx = belowDx, dy = belowBaselineY))
        descent = max(descent, belowBaselineY + below.visualDescent)
    }

    return MathBox.Container(
        children = children,
        width = coreWidth + relationPad * 2f,
        ascent = ascent,
        descent = descent,
    )
}

internal fun MathLayoutEngine.layoutSubstack(node: MathNode.Substack, level: Int): MathBox {
    if (node.rows.isEmpty()) return MathBox.Empty(0f)
    val fontSize = fontSizeFor(level)
    val boxes = node.rows.map { layoutNode(it, level) }
    val maxW = boxes.maxOf { it.width }
    val gap = fontSize * 0.12f
    val totalH =
        boxes.sumOf { it.height.toDouble() }.toFloat() + gap * (boxes.size - 1).coerceAtLeast(0)
    val startTopY = -totalH * 0.5f

    val children = ArrayList<MathBox.Placed>(boxes.size)
    var yTop = startTopY
    for (box in boxes) {
        val baselineY = yTop + box.ascent
        children.add(MathBox.Placed(box, dx = (maxW - box.width) * 0.5f, dy = baselineY))
        yTop += box.height + gap
    }
    return MathBox.Container(
        children = children,
        width = maxW,
        ascent = -startTopY,
        descent = startTopY + totalH,
    )
}
