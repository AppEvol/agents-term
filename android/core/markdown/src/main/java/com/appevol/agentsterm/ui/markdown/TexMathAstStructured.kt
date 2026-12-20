package com.appevol.agentsterm.ui.markdown

private val AST_LENGTH_UNITS =
    listOf("pt", "pc", "in", "bp", "cm", "mm", "dd", "cc", "sp", "em", "ex")

private data class MathEnvSpec(
    val isAligned: Boolean = false,
    val left: MathDelimiterKind = MathDelimiterKind.None,
    val right: MathDelimiterKind = MathDelimiterKind.None,
    val requireRectangular: Boolean = true,
    val alignments: List<MathAlignment> = emptyList(),
)

private val ENVIRONMENT_SPECS: Map<String, MathEnvSpec> =
    mapOf(
        "aligned" to MathEnvSpec(isAligned = true, requireRectangular = false),
        "align" to MathEnvSpec(isAligned = true, requireRectangular = false),
        "align*" to MathEnvSpec(isAligned = true, requireRectangular = false),
        "pmatrix" to MathEnvSpec(left = MathDelimiterKind.Paren, right = MathDelimiterKind.Paren),
        "bmatrix" to
            MathEnvSpec(left = MathDelimiterKind.Bracket, right = MathDelimiterKind.Bracket),
        "Bmatrix" to MathEnvSpec(left = MathDelimiterKind.Brace, right = MathDelimiterKind.Brace),
        "vmatrix" to MathEnvSpec(left = MathDelimiterKind.Pipe, right = MathDelimiterKind.Pipe),
        "Vmatrix" to
            MathEnvSpec(left = MathDelimiterKind.DoublePipe, right = MathDelimiterKind.DoublePipe),
        "matrix" to MathEnvSpec(left = MathDelimiterKind.None, right = MathDelimiterKind.None),
        "cases" to
            MathEnvSpec(
                left = MathDelimiterKind.Brace,
                right = MathDelimiterKind.None,
                requireRectangular = false,
                alignments = listOf(MathAlignment.Left, MathAlignment.Left),
            ),
    )

internal fun MathAstParserState.parseDelimited(): MathNode? {
    val left = parseDelimiterKind() ?: return null
    val body = parseSequence(StopAt.RightDelim) ?: return null
    if (!startsWith("\\right") || !isCommandBoundary(pos + 6)) return null
    pos += 6
    val right = parseDelimiterKind() ?: return null
    if (!countNode()) return null
    return MathNode.Delimited(left = left, right = right, body = body)
}

private data class ParsedDelimiter(val kind: MathDelimiterKind, val isClose: Boolean)

internal fun MathAstParserState.parseSizedDelimiterSymbol(): MathNode? {
    val delim = parseDelimiter() ?: return null
    if (!countNode()) return null
    val glyph = if (delim.isClose) delimiterCloseChar(delim.kind) else delimiterOpenChar(delim.kind)
    return MathNode.Text(glyph, MathTextStyle.Upright)
}

internal fun MathAstParserState.parseDelimiterKind(): MathDelimiterKind? = parseDelimiter()?.kind

private fun MathAstParserState.parseDelimiter(): ParsedDelimiter? {
    skipWhitespace()
    return when (take()) {
        '.' -> ParsedDelimiter(MathDelimiterKind.None, isClose = false)
        '(' -> ParsedDelimiter(MathDelimiterKind.Paren, isClose = false)
        ')' -> ParsedDelimiter(MathDelimiterKind.Paren, isClose = true)
        '[' -> ParsedDelimiter(MathDelimiterKind.Bracket, isClose = false)
        ']' -> ParsedDelimiter(MathDelimiterKind.Bracket, isClose = true)
        '|' -> ParsedDelimiter(MathDelimiterKind.Pipe, isClose = false)
        '<' -> ParsedDelimiter(MathDelimiterKind.Angle, isClose = false)
        '>' -> ParsedDelimiter(MathDelimiterKind.Angle, isClose = true)
        '\\' -> parseEscapedDelimiter()
        else -> null
    }
}

private fun MathAstParserState.parseEscapedDelimiter(): ParsedDelimiter? {
    if (pos >= input.length) return null
    val len = readAsciiAlphaLen().coerceAtLeast(1)
    val name = input.substring(pos, pos + len)
    pos += len
    return when (name) {
        "{",
        "lbrace" -> ParsedDelimiter(MathDelimiterKind.Brace, isClose = false)
        "}",
        "rbrace" -> ParsedDelimiter(MathDelimiterKind.Brace, isClose = true)
        "lbrack" -> ParsedDelimiter(MathDelimiterKind.Bracket, isClose = false)
        "rbrack" -> ParsedDelimiter(MathDelimiterKind.Bracket, isClose = true)
        "vert",
        "lvert" -> ParsedDelimiter(MathDelimiterKind.Pipe, isClose = false)
        "rvert" -> ParsedDelimiter(MathDelimiterKind.Pipe, isClose = true)
        "|",
        "Vert",
        "lVert" -> ParsedDelimiter(MathDelimiterKind.DoublePipe, isClose = false)
        "rVert" -> ParsedDelimiter(MathDelimiterKind.DoublePipe, isClose = true)
        "langle" -> ParsedDelimiter(MathDelimiterKind.Angle, isClose = false)
        "rangle" -> ParsedDelimiter(MathDelimiterKind.Angle, isClose = true)
        "lfloor" -> ParsedDelimiter(MathDelimiterKind.Floor, isClose = false)
        "rfloor" -> ParsedDelimiter(MathDelimiterKind.Floor, isClose = true)
        "lceil" -> ParsedDelimiter(MathDelimiterKind.Ceil, isClose = false)
        "rceil" -> ParsedDelimiter(MathDelimiterKind.Ceil, isClose = true)
        else -> null
    }
}

internal fun MathAstParserState.parseBinom(): MathNode? {
    val top = parseArgument() ?: return null
    val bottom = parseArgument() ?: return null
    if (!countNode()) return null
    val body = MathNode.Frac(numerator = top, denominator = bottom, showRule = false)
    if (!countNode()) return null
    return MathNode.Delimited(
        left = MathDelimiterKind.Paren,
        right = MathDelimiterKind.Paren,
        body = body,
    )
}

internal fun MathAstParserState.parseExtensibleArrow(isRight: Boolean): MathNode? {
    skipWhitespace()
    val below =
        if (peek() == '[') {
            pos++
            parseSequence(StopAt.CloseBracket) ?: return null
        } else {
            null
        }
    val above = parseArgument() ?: return null
    if (!countNode()) return null
    return MathNode.ExtensibleArrow(isRight = isRight, above = above, below = below)
}

internal fun MathAstParserState.parseBraceAnnotation(isOver: Boolean): MathNode? {
    skipWhitespace()
    if (peek() != '{') return null
    val body = parseArgument() ?: return null
    skipWhitespace()
    val expectedMarker = if (isOver) '^' else '_'
    if (peek() != expectedMarker) return null
    pos++
    val annotation = parseArgument() ?: return null
    if (!countNode()) return null
    val kind = if (isOver) MathUnderOverKind.Overbrace else MathUnderOverKind.Underbrace
    return MathNode.UnderOver(body = body, annotation = annotation, kind = kind)
}

internal fun MathAstParserState.parseUnderOverAnnotation(kind: MathUnderOverKind): MathNode? {
    val annotation = parseArgument() ?: return null
    val body = parseArgument() ?: return null
    if (!countNode()) return null
    return MathNode.UnderOver(body = body, annotation = annotation, kind = kind)
}

internal fun MathAstParserState.parseSubstack(): MathNode? {
    skipWhitespace()
    if (peek() != '{') return null
    pos++
    val rows = ArrayList<MathNode>()
    while (true) {
        if (rows.size >= MAX_MATH_ROWS) return null
        val row = parseSequence(StopAt.SubstackRow) ?: return null
        rows.add(row)
        skipWhitespace()
        if (peek() == '}') {
            pos++
            break
        }
        if (!startsWith("\\\\")) return null
        pos += 2
    }
    if (!countNode()) return null
    return MathNode.Substack(rows)
}

internal fun MathAstParserState.parseAccent(kind: MathAccentKind): MathNode? {
    val base = parseArgument() ?: return null
    if (isBlankMathNode(base)) return null
    if (!countNode()) return null
    return MathNode.Accent(base = base, kind = kind)
}

private fun isBlankMathNode(node: MathNode): Boolean =
    when (node) {
        is MathNode.Text -> node.text.isBlank()
        is MathNode.Row -> node.children.all(::isBlankMathNode)
        is MathNode.Space -> true
        else -> false
    }

private enum class EnvCellStep {
    NextCell,
    NextRow,
    NextRowWithGap,
    End,
}

private class ParsedEnvironmentGrid(
    val rows: List<List<MathNode>>,
    val extraRowGaps: List<Boolean>,
)

internal fun MathAstParserState.parseEnvironment(): MathNode? {
    val envName = parseEnvironmentName() ?: return null
    val envSpec = ENVIRONMENT_SPECS[envName] ?: return null
    if (envSpec.isAligned) {
        skipWhitespace()
        if (peek() == '[') return null
    }
    val grid = readEnvironmentGrid("\\end{$envName}") ?: return null
    if (envSpec.requireRectangular && hasRaggedRows(grid.rows)) return null
    if (!countNode()) return null
    return if (envSpec.isAligned) {
        MathNode.Aligned(rows = grid.rows, extraRowGaps = grid.extraRowGaps)
    } else {
        MathNode.Matrix(
            rows = grid.rows,
            left = envSpec.left,
            right = envSpec.right,
            alignments = envSpec.alignments,
        )
    }
}

private fun MathAstParserState.parseEnvironmentName(): String? {
    skipWhitespace()
    if (peek() != '{') return null
    pos++
    val closeIdx = input.indexOf('}', pos)
    if (closeIdx == -1) return null
    val envName = input.substring(pos, closeIdx)
    pos = closeIdx + 1
    return envName
}

private fun MathAstParserState.readEnvironmentGrid(endToken: String): ParsedEnvironmentGrid? {
    val rows = ArrayList<List<MathNode>>()
    val extraRowGaps = ArrayList<Boolean>()
    var cells = ArrayList<MathNode>()
    while (true) {
        skipWhitespace()
        if (cells.isEmpty() && startsWith(endToken)) {
            pos += endToken.length
            break
        }
        if (rows.size >= MAX_MATH_ROWS || cells.size >= MAX_MATH_GRID_COLUMNS) return null
        val cell = parseSequence(StopAt.Cell) ?: return null
        cells.add(cell)
        when (advanceEnvironmentDelimiter(endToken) ?: return null) {
            EnvCellStep.NextCell -> Unit
            EnvCellStep.NextRow -> {
                rows.add(cells)
                extraRowGaps.add(false)
                cells = ArrayList()
            }
            EnvCellStep.NextRowWithGap -> {
                rows.add(cells)
                extraRowGaps.add(true)
                cells = ArrayList()
            }
            EnvCellStep.End -> {
                rows.add(cells)
                extraRowGaps.add(false)
                break
            }
        }
    }
    return if (rows.isEmpty()) null else ParsedEnvironmentGrid(rows, extraRowGaps)
}

private fun MathAstParserState.advanceEnvironmentDelimiter(endToken: String): EnvCellStep? {
    skipWhitespace()
    return when {
        peek() == '&' -> {
            pos++
            EnvCellStep.NextCell
        }
        startsWith("\\\\") -> {
            pos += 2
            val hasExtraGap = consumeOptionalRowSpacing() ?: return null
            if (hasExtraGap) EnvCellStep.NextRowWithGap else EnvCellStep.NextRow
        }
        startsWith(endToken) -> {
            pos += endToken.length
            EnvCellStep.End
        }
        else -> null
    }
}

private fun MathAstParserState.consumeOptionalRowSpacing(): Boolean? {
    skipWhitespace()
    if (peek() != '[') return false
    val close = input.indexOf(']', pos + 1)
    if (close == -1) return null
    val raw = input.substring(pos + 1, close).trim()
    val unit = AST_LENGTH_UNITS.firstOrNull { raw.endsWith(it) } ?: return null
    val magnitude = raw.removeSuffix(unit).trim()
    if (magnitude.isEmpty() || magnitude.toDoubleOrNull() == null) return null
    pos = close + 1
    return true
}

private fun hasRaggedRows(rows: List<List<MathNode>>): Boolean {
    val expectedCols = rows[0].size
    return rows.any { it.size != expectedCols }
}
