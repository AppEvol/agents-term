package com.appevol.agentsterm.markdown

private val TEX_LENGTH_UNITS =
    listOf("pt", "pc", "in", "bp", "cm", "mm", "dd", "cc", "sp", "em", "ex")

private class DisplayLimits(val lower: UnicodeMathLayout?, val upper: UnicodeMathLayout?)

internal fun UnicodeMathParser.renderDisplayOperator(symbol: String): UnicodeMathLayout? {
    val limits = parseDisplayLimits() ?: return null
    val width = maxOf(limits.lower?.width() ?: 0, limits.upper?.width() ?: 0, 1)
    val symWidth = mathDisplayWidth(symbol)
    val leftPad = ((width - symWidth) / 2).coerceAtLeast(0)
    val rightPad = (width - symWidth - leftPad).coerceAtLeast(0)
    var base = UnicodeMathLayout.text(" ".repeat(leftPad) + symbol + " ".repeat(rightPad))
    if (limits.lower != null) {
        base = base.annotated(limits.lower, MathAnnotationPosition.Below) ?: return null
    }
    if (limits.upper != null) {
        base = base.annotated(limits.upper, MathAnnotationPosition.Above) ?: return null
    }
    return base
}

private fun UnicodeMathParser.parseDisplayLimits(): DisplayLimits? {
    var lower: UnicodeMathLayout? = null
    var upper: UnicodeMathLayout? = null
    while (true) {
        val trimmed = remaining.trimStart()
        val marker = trimmed.firstOrNull()
        if (marker != '_' && marker != '^') break
        val isDuplicate = if (marker == '_') lower != null else upper != null
        if (isDuplicate) return null
        remaining = trimmed.substring(1)
        val parsed = compactArgument() ?: return null
        if (marker == '_') lower = parsed else upper = parsed
    }
    return DisplayLimits(lower = lower, upper = upper)
}

internal fun UnicodeMathParser.renderStructuredCommand(name: String): UnicodeMathLayout? =
    when (name) {
        "begin" -> renderGrid()
        "boxed" -> renderBoxed()
        "underset",
        "overset" -> renderAnnotation(isBelow = name == "underset")
        "underbrace" -> renderUnderbrace()
        "substack" -> renderSubstack()
        "mathcal" -> argument()?.single()?.let(::texCalligraphic)?.let(UnicodeMathLayout::text)
        else -> null
    }

private fun UnicodeMathParser.renderBoxed(): UnicodeMathLayout? {
    if (mode == MathMode.Inline) return null
    val inner = argument() ?: return null
    val width = inner.width()
    if (inner.rows.size + 2 > MAX_MATH_ROWS || width + 4 > MAX_MATH_COLUMNS) {
        return null
    }
    val border = "─".repeat(width + 2)
    val rows = ArrayList<String>(inner.rows.size + 2)
    rows.add("┌$border┐")
    for (row in inner.rows) {
        val padding = " ".repeat((width - mathDisplayWidth(row)).coerceAtLeast(0))
        rows.add("│ $row$padding │")
    }
    rows.add("└$border┘")
    return UnicodeMathLayout(rows = rows, baseline = inner.baseline + 1)
}

private fun UnicodeMathParser.renderAnnotation(isBelow: Boolean): UnicodeMathLayout? {
    val annotation = compactArgument() ?: return null
    val base = argument() ?: return null
    if (stackAnnotations) {
        val position = if (isBelow) MathAnnotationPosition.Below else MathAnnotationPosition.Above
        return base.annotated(annotation, position)
    }
    val annotationText = annotation.single() ?: return null
    val baseText = base.single() ?: return null
    val marker = if (isBelow) '_' else '^'
    // Parenthesize the base so an annotation cannot attach to only its last atom.
    return UnicodeMathLayout.text("($baseText)$marker{$annotationText}")
}

private fun UnicodeMathParser.renderUnderbrace(): UnicodeMathLayout? {
    if (mode != MathMode.Display || !stackAnnotations) return null
    remaining = remaining.trimStart()
    if (!remaining.startsWith('{')) return null
    val expression = compactArgument()?.single()?.trim() ?: return null
    val afterExpr = remaining.trimStart()
    if (!afterExpr.startsWith('_')) return null
    remaining = afterExpr.substring(1).trimStart()
    if (!remaining.startsWith('{')) return null
    val label = compactArgument()?.single()?.trim() ?: return null
    val width = mathDisplayWidth(expression)
    val labelWidth = mathDisplayWidth(label)
    if (width == 0 || labelWidth == 0) return null

    // Use the same left-center column for the marker tip and the label.
    val tip = (width - 1) / 2
    val labelCenter = (labelWidth - 1) / 2
    val exprPadding = (labelCenter - tip).coerceAtLeast(0)
    val labelPadding = (tip - labelCenter).coerceAtLeast(0)
    if (maxOf(exprPadding + width, labelPadding + labelWidth) > MAX_MATH_COLUMNS) {
        return null
    }
    val marker =
        when (width) {
            1 -> "┬"
            2 -> "└┘"
            else -> "└${"─".repeat((width - 3) / 2)}┬${"─".repeat((width - 2) / 2)}┘"
        }
    val padding = " ".repeat(exprPadding)
    return UnicodeMathLayout(
        rows =
            listOf(
                "$padding$expression",
                "$padding$marker",
                "${" ".repeat(labelPadding)}$label",
            ),
        baseline = 0,
    )
}

private fun UnicodeMathParser.renderSubstack(): UnicodeMathLayout? {
    val trimmed = remaining.trimStart()
    if (!trimmed.startsWith('{')) return null
    remaining = trimmed.substring(1)
    val rows = ArrayList<String>()
    while (true) {
        if (rows.size == MAX_MATH_ROWS) return null
        remaining = remaining.trimStart()
        val row = sequence(SequenceEnd.Cell)?.single()?.trim() ?: return null
        rows.add(row)
        if (remaining.startsWith('}')) {
            remaining = remaining.substring(1)
            break
        }
        if (!remaining.startsWith("""\\""")) return null
        remaining = remaining.substring(2)
    }
    return UnicodeMathLayout.text("(${rows.joinToString("; ")})")
}

private class ParsedGrid(
    val rows: List<List<UnicodeMathLayout>>,
    val widths: List<Int>,
    val isMatrix: Boolean,
)

private fun UnicodeMathParser.renderGrid(): UnicodeMathLayout? {
    if (mode == MathMode.Inline) return null
    val parsed = parseGridCells() ?: return null
    return layoutGrid(parsed)
}

private class GridHeader(val endToken: String, val isMatrix: Boolean)

private fun UnicodeMathParser.parseGridHeader(): GridHeader? {
    val trimmed = remaining.trimStart()
    if (!trimmed.startsWith('{')) return null
    val closeBrace = trimmed.indexOf('}')
    if (closeBrace == -1) return null
    val envName = trimmed.substring(1, closeBrace)
    val endToken =
        when (envName) {
            "aligned" -> """\end{aligned}"""
            "pmatrix" -> """\end{pmatrix}"""
            else -> return null
        }
    val isMatrix = envName == "pmatrix"
    val afterHeader = trimmed.substring(closeBrace + 1)
    if (!isMatrix && afterHeader.trimStart().startsWith('[')) return null
    remaining = afterHeader
    return GridHeader(endToken = endToken, isMatrix = isMatrix)
}

private fun UnicodeMathParser.parseGridCells(): ParsedGrid? {
    val header = parseGridHeader() ?: return null
    val rows = ArrayList<List<UnicodeMathLayout>>()
    var cells = ArrayList<UnicodeMathLayout>()
    val widths = ArrayList<Int>()
    while (true) {
        remaining = remaining.trimStart()
        if (cells.isEmpty() && remaining.startsWith(header.endToken)) {
            remaining = remaining.substring(header.endToken.length)
            break
        }
        if (rows.size == MAX_MATH_ROWS || cells.size == MAX_MATH_GRID_COLUMNS) return null
        val cell = parseSingleGridCell(header.isMatrix) ?: return null
        updateColumnWidth(widths, cells.size, cell.width())
        cells.add(cell)
        when (advanceGridDelimiter(header.endToken, header.isMatrix) ?: return null) {
            GridStep.NextCell -> Unit
            GridStep.NextRow -> {
                rows.add(cells)
                cells = ArrayList()
            }
            GridStep.End -> {
                rows.add(cells)
                break
            }
        }
    }
    return ParsedGrid(rows = rows, widths = widths, isMatrix = header.isMatrix)
}

private enum class GridStep {
    NextCell,
    NextRow,
    End,
}

private fun UnicodeMathParser.parseSingleGridCell(isMatrix: Boolean): UnicodeMathLayout? {
    val rawCell = sequence(SequenceEnd.Cell) ?: return null
    val cell =
        if (rawCell.rows.size == 1) {
            UnicodeMathLayout(rows = listOf(rawCell.rows[0].trim()), baseline = 0)
        } else {
            rawCell
        }
    return if (isMatrix && cell.width() == 0) null else cell
}

private fun updateColumnWidth(widths: MutableList<Int>, colIdx: Int, width: Int) {
    if (widths.size == colIdx) {
        widths.add(width)
    } else if (width > widths[colIdx]) {
        widths[colIdx] = width
    }
}

private fun UnicodeMathParser.advanceGridDelimiter(endToken: String, isMatrix: Boolean): GridStep? {
    if (remaining.startsWith('&')) {
        remaining = remaining.substring(1)
        return GridStep.NextCell
    }
    if (remaining.startsWith(endToken)) {
        remaining = remaining.substring(endToken.length)
        return GridStep.End
    }
    if (!remaining.startsWith("""\\""")) return null
    val afterBreak = remaining.substring(2)
    remaining =
        if (isMatrix) {
            afterBreak.removePrefix("*")
        } else {
            afterBreak.trimStart()
        }
    if (!consumeOptionalRowSpacing()) return null
    return GridStep.NextRow
}

private fun UnicodeMathParser.consumeOptionalRowSpacing(): Boolean {
    if (!remaining.startsWith('[')) return true
    val closeBracket = remaining.indexOf(']')
    if (closeBracket == -1) return false
    val distance = remaining.substring(1, closeBracket).trim()
    val unit = TEX_LENGTH_UNITS.firstOrNull { distance.endsWith(it) } ?: return false
    val number = distance.removeSuffix(unit).trim().toDoubleOrNull() ?: return false
    if (!number.isFinite()) return false
    remaining = remaining.substring(closeBracket + 1)
    return true
}

private fun UnicodeMathParser.layoutGrid(grid: ParsedGrid): UnicodeMathLayout? {
    val output = ArrayList<String>()
    var layoutBaseline = 0
    val maxContentWidth = if (grid.isMatrix) MAX_MATH_COLUMNS - 4 else MAX_MATH_COLUMNS
    for (cells in grid.rows) {
        if (grid.isMatrix && cells.size != grid.widths.size) return null
        val baseline = cells.maxOfOrNull { it.baseline } ?: return null
        if (output.isEmpty()) layoutBaseline = baseline
        val height = cells.maxOfOrNull { baseline + it.rows.size - it.baseline } ?: return null
        if (output.size + height > MAX_MATH_ROWS) return null
        for (lineIndex in 0 until height) {
            val line = buildGridLine(cells, grid.widths, grid.isMatrix, baseline, lineIndex)
            if (mathDisplayWidth(line) > maxContentWidth) return null
            output.add(if (grid.isMatrix) line else line.trimEnd())
        }
    }
    if (grid.isMatrix) {
        if (output.isEmpty()) return null
        layoutBaseline = (output.size - 1) / 2
        wrapMatrixParens(output)
        hasMatrix = true
    }
    return UnicodeMathLayout(rows = output, baseline = layoutBaseline)
}

private fun buildGridLine(
    cells: List<UnicodeMathLayout>,
    widths: List<Int>,
    isMatrix: Boolean,
    baseline: Int,
    lineIndex: Int,
): String {
    val sb = StringBuilder()
    for (index in cells.indices) {
        val cell = cells[index]
        val rowIdx = lineIndex - (baseline - cell.baseline)
        val text = if (rowIdx in cell.rows.indices) cell.rows[rowIdx] else ""
        val leading =
            when {
                isMatrix -> (widths[index] - cell.width()) / 2
                index % 2 == 0 -> widths[index] - cell.width()
                else -> 0
            }
        sb.append(" ".repeat(leading))
        sb.append(text)
        val trailing = (widths[index] - leading - mathDisplayWidth(text)).coerceAtLeast(0)
        sb.append(" ".repeat(trailing))
        if (index + 1 < cells.size) {
            sb.append(if (!isMatrix && index % 2 == 0) " " else "  ")
        }
    }
    return sb.toString()
}

private fun wrapMatrixParens(rows: MutableList<String>) {
    val last = rows.lastIndex
    for (index in rows.indices) {
        val (left, right) =
            when {
                last == 0 -> '(' to ')'
                index == 0 -> '⎛' to '⎞'
                index == last -> '⎝' to '⎠'
                else -> '⎜' to '⎟'
            }
        rows[index] = "$left ${rows[index]} $right"
    }
}
