package com.appevol.agentsterm.markdown

private const val MAX_AST_DEPTH = 24
private const val MAX_AST_NODES = 512

private val LARGE_STACKED_OPS = setOf("sum", "prod", "coprod", "bigcup", "bigcap", "bigwedge")

private val LARGE_INTEGRAL_OPS = setOf("int", "iint", "iiint", "oint")

private val BINARY_SYMBOL_NAMES =
    setOf(
        "pm",
        "mp",
        "times",
        "cdot",
        "div",
        "circ",
        "bullet",
        "oplus",
        "otimes",
        "odot",
        "cup",
        "cap",
        "setminus",
        "land",
        "wedge",
        "lor",
        "vee",
        "star",
        "ast",
    )

private val RELATION_SYMBOL_NAMES =
    setOf(
        "le",
        "leq",
        "ge",
        "geq",
        "ne",
        "neq",
        "approx",
        "propto",
        "sim",
        "simeq",
        "cong",
        "lesssim",
        "gtrsim",
        "ll",
        "gg",
        "perp",
        "parallel",
        "mid",
        "equiv",
        "in",
        "notin",
        "ni",
        "subset",
        "subseteq",
        "supset",
        "supseteq",
        "to",
        "rightarrow",
        "leftarrow",
        "leftrightarrow",
        "mapsto",
        "Leftarrow",
        "impliedby",
        "Rightarrow",
        "implies",
        "Leftrightarrow",
        "iff",
    )

/**
 * Parses display TeX formulas into an immutable [MathNode] AST, which `MathLayoutEngine` in
 * `:ui-markdown` measures and draws on a canvas.
 *
 * [MathPreprocessor] picks it for display math, except where [UnicodeMathRenderer] can fit the
 * formula into a line of text; inline math never comes here. [MarkdownParser] also uses it for
 * closed ` ```math ` fences.
 *
 * Returns `null` for unsupported syntax, unbalanced groups, or inputs that exceed depth/node
 * budgets so the caller falls back verbatim to the original TeX source.
 */
internal object TexMathAstParser {
    fun parse(source: String): MathNode? {
        val trimmed = source.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_MATH_CHARS) return null
        val parser = MathAstParserState(trimmed)
        val node = parser.parseSequence(StopAt.End) ?: return null
        return if (parser.isExhausted()) node else null
    }
}

internal enum class StopAt {
    End,
    CloseBrace,
    CloseBracket,
    RightDelim,
    Cell,
    SubstackRow,
}

internal class MathAstParserState(internal val input: String) {
    internal var pos: Int = 0
    private var depth: Int = 0
    private var nodeCount: Int = 0
    private var styleOverride: MathTextStyle? = null

    fun isExhausted(): Boolean {
        skipWhitespace()
        return pos >= input.length
    }

    internal fun countNode(): Boolean {
        nodeCount++
        return nodeCount <= MAX_AST_NODES
    }

    internal fun skipWhitespace() {
        while (pos < input.length && input[pos].isWhitespace()) {
            pos++
        }
    }

    internal fun peek(): Char? = if (pos < input.length) input[pos] else null

    internal fun take(): Char? = if (pos < input.length) input[pos++] else null

    internal fun startsWith(prefix: String): Boolean = input.startsWith(prefix, pos)

    internal fun isCommandBoundary(index: Int): Boolean =
        index >= input.length || !isAsciiLetter(input[index])

    internal fun readAsciiAlphaLen(): Int {
        var i = pos
        while (i < input.length && isAsciiLetter(input[i])) {
            i++
        }
        return i - pos
    }

    internal fun parseSequence(stop: StopAt): MathNode? {
        if (depth >= MAX_AST_DEPTH) return null
        depth++
        val items = ArrayList<MathNode>()
        val ok = readSequenceItems(stop, items)
        depth--
        if (!ok) return null
        val merged = coalesceTextNodes(items)
        return when (merged.size) {
            0 -> if (countNode()) MathNode.Text("", MathTextStyle.Upright) else null
            1 -> merged[0]
            else -> if (countNode()) MathNode.Row(merged) else null
        }
    }

    internal fun parseArgument(): MathNode? {
        skipWhitespace()
        val ch = peek() ?: return null
        if (ch == '^' || ch == '_') return null
        return parseAtom(prevWasValue = false)
    }

    private fun coalesceTextNodes(items: List<MathNode>): List<MathNode> {
        if (items.size <= 1) return items
        val out = ArrayList<MathNode>(items.size)
        for (item in items) {
            val prev = out.lastOrNull()
            if (prev is MathNode.Text && item is MathNode.Text && prev.style == item.style) {
                out[out.lastIndex] = MathNode.Text(prev.text + item.text, prev.style)
            } else {
                out.add(item)
            }
        }
        return out
    }

    private fun readSequenceItems(stop: StopAt, items: MutableList<MathNode>): Boolean {
        while (true) {
            skipWhitespace()
            if (isAtStop(stop)) return consumeStop(stop)
            if (pos >= input.length) return stop == StopAt.End
            val ch = input[pos]
            if (ch == '^' || ch == '_') {
                if (!attachScriptsToLast(items)) return false
                continue
            }
            val prev = items.lastOrNull()
            val prevWasValue = isValueAtom(prev)
            val atom = parseAtom(prevWasValue) ?: return false
            if (
                needsThinSpaceAfterOperator(prev, atom) || needsThinSpaceBeforeOperator(prev, atom)
            ) {
                if (!countNode()) return false
                items.add(MathNode.Space(MathSpacingKind.Thin))
            }
            items.add(atom)
        }
    }

    private fun isAtStop(stop: StopAt): Boolean {
        if (pos >= input.length) return stop == StopAt.End
        val ch = input[pos]
        return when (stop) {
            StopAt.End -> false
            StopAt.CloseBrace -> ch == '}'
            StopAt.CloseBracket -> ch == ']'
            StopAt.RightDelim -> startsWith("\\right") && isCommandBoundary(pos + 6)
            StopAt.Cell -> ch == '&' || ch == '}' || startsWith("\\\\") || startsWith("\\end{")
            StopAt.SubstackRow -> ch == '}' || startsWith("\\\\")
        }
    }

    private fun consumeStop(stop: StopAt): Boolean =
        when (stop) {
            StopAt.CloseBrace,
            StopAt.CloseBracket -> {
                pos++
                true
            }
            StopAt.End,
            StopAt.RightDelim,
            StopAt.Cell,
            StopAt.SubstackRow -> true
        }

    private fun attachScriptsToLast(items: MutableList<MathNode>): Boolean {
        if (items.isEmpty()) return false
        val base = items.removeAt(items.lastIndex)
        if (base is MathNode.Space || base is MathNode.Operator) return false
        var sub: MathNode? = null
        var sup: MathNode? = null
        while (true) {
            skipWhitespace()
            val marker = peek()
            if (marker != '^' && marker != '_') break
            pos++
            val arg = parseArgument() ?: return false
            if (marker == '_') {
                if (sub != null) return false
                sub = arg
            } else {
                if (sup != null) return false
                sup = arg
            }
        }
        if (!countNode()) return false
        items.add(MathNode.Script(base = base, sub = sub, sup = sup))
        return true
    }

    private fun parseAtom(prevWasValue: Boolean): MathNode? {
        if (depth >= MAX_AST_DEPTH) return null
        val ch = take() ?: return null
        return when {
            ch == '{' -> parseSequence(StopAt.CloseBrace)
            ch == '\\' -> parseCommand(prevWasValue)
            ch in INVALID_RAW_CHARS || ch.isISOControl() -> null
            else -> parseLiteralChar(ch, prevWasValue)
        }
    }

    private fun parseLiteralChar(ch: Char, prevWasValue: Boolean): MathNode? {
        if (!countNode()) return null
        return when (ch) {
            '=' -> MathNode.Operator("=", isRelation = true)
            '<' -> MathNode.Operator("<", isRelation = true)
            '>' -> MathNode.Operator(">", isRelation = true)
            '+' ->
                if (prevWasValue) {
                    MathNode.Operator("+", isRelation = false)
                } else {
                    MathNode.Text("+", MathTextStyle.Upright)
                }
            '-' ->
                if (prevWasValue) {
                    MathNode.Operator("−", isRelation = false)
                } else {
                    MathNode.Text("−", MathTextStyle.Upright)
                }
            '*' -> MathNode.Text("*", MathTextStyle.Upright)
            '\'' -> MathNode.Text(MATH_PRIME, MathTextStyle.Upright)
            else -> {
                val style =
                    styleOverride
                        ?: if (isAsciiLetter(ch)) MathTextStyle.Variable else MathTextStyle.Upright
                MathNode.Text(ch.toString(), style)
            }
        }
    }

    private fun parseCommand(prevWasValue: Boolean): MathNode? {
        val nameLen = readAsciiAlphaLen()
        if (nameLen == 0) return parseEscapedPunctuation()
        val name = input.substring(pos, pos + nameLen)
        pos += nameLen
        return dispatchCommand(name, prevWasValue)
    }

    private fun parseEscapedPunctuation(): MathNode? {
        val ch = take() ?: return null
        if (!countNode()) return null
        return when (ch) {
            ',' -> MathNode.Space(MathSpacingKind.Thin)
            ';',
            ':',
            ' ' -> MathNode.Space(MathSpacingKind.Medium)
            '!' -> MathNode.Space(MathSpacingKind.Negative)
            '%',
            '$',
            '&',
            '_',
            '#',
            '{',
            '}' -> MathNode.Text(ch.toString(), MathTextStyle.Upright)
            '|' -> MathNode.Text("‖", MathTextStyle.Upright)
            else -> null
        }
    }

    private fun dispatchCommand(name: String, prevWasValue: Boolean): MathNode? =
        when (name) {
            in LARGE_STACKED_OPS ->
                parseLargeOp(
                    texSymbol(name) ?: return null,
                    isWordOp = false,
                    limitsAboveBelow = true,
                )
            in LARGE_INTEGRAL_OPS ->
                parseLargeOp(
                    texSymbol(name) ?: return null,
                    isWordOp = false,
                    limitsAboveBelow = false,
                )
            in MATH_LIMIT_WORD_OPS -> parseWordOp(name, supportsLimits = true)
            in MATH_PLAIN_WORD_OPS -> parseWordOp(name, supportsLimits = false)
            "frac",
            "dfrac",
            "tfrac",
            "cfrac" -> parseFraction()
            "binom",
            "dbinom",
            "tbinom" -> parseBinom()
            "xrightarrow" -> parseExtensibleArrow(isRight = true)
            "xleftarrow" -> parseExtensibleArrow(isRight = false)
            "sqrt" -> parseSqrt()
            "begin" -> parseEnvironment()
            "boxed" -> parseBoxed()
            "left" -> parseDelimited()
            "right" -> null
            "bigl",
            "bigr",
            "Bigl",
            "Bigr",
            "big",
            "Big" -> parseSizedDelimiterSymbol()
            "underbrace" -> parseBraceAnnotation(isOver = false)
            "overbrace" -> parseBraceAnnotation(isOver = true)
            "underset" -> parseUnderOverAnnotation(MathUnderOverKind.Underset)
            "overset" -> parseUnderOverAnnotation(MathUnderOverKind.Overset)
            "substack" -> parseSubstack()
            "hat" -> parseAccent(MathAccentKind.Hat)
            "widehat" -> parseAccent(MathAccentKind.WideHat)
            "bar" -> parseAccent(MathAccentKind.Bar)
            "overline" -> parseAccent(MathAccentKind.Overline)
            "tilde" -> parseAccent(MathAccentKind.Tilde)
            "widetilde" -> parseAccent(MathAccentKind.WideTilde)
            "vec" -> parseAccent(MathAccentKind.Vec)
            "dot" -> parseAccent(MathAccentKind.Dot)
            "ddot" -> parseAccent(MathAccentKind.DDot)
            "text" -> parseTextCommand(MathTextStyle.Upright)
            "operatorname" -> parseTextCommand(MathTextStyle.Operator)
            "mathrm" -> parseStyledGroup(MathTextStyle.Upright)
            "mathbf" -> parseStyledGroup(MathTextStyle.Bold)
            "mathit" -> parseStyledGroup(MathTextStyle.Variable)
            "mathbb" -> parseMappedFont(::texBlackboardBold, MathTextStyle.Blackboard)
            "mathcal" -> parseMappedFont(::texCalligraphic, MathTextStyle.Calligraphic)
            "quad" -> if (countNode()) MathNode.Space(MathSpacingKind.Quad) else null
            "qquad" -> if (countNode()) MathNode.Space(MathSpacingKind.QQuad) else null
            else -> parseSymbol(name, prevWasValue)
        }

    private fun parseLargeOp(
        symbol: String,
        isWordOp: Boolean,
        limitsAboveBelow: Boolean,
    ): MathNode? {
        var lower: MathNode? = null
        var upper: MathNode? = null
        while (true) {
            skipWhitespace()
            val marker = peek()
            if (marker != '_' && marker != '^') break
            pos++
            val arg = parseArgument() ?: return null
            if (marker == '_') {
                if (lower != null) return null
                lower = arg
            } else {
                if (upper != null) return null
                upper = arg
            }
        }
        if (!countNode()) return null
        return MathNode.LargeOp(
            symbol = symbol,
            isWordOp = isWordOp,
            lower = lower,
            upper = upper,
            limitsAboveBelow = limitsAboveBelow,
        )
    }

    private fun parseWordOp(name: String, supportsLimits: Boolean): MathNode? {
        if (supportsLimits) {
            skipWhitespace()
            val next = peek()
            if (next == '_' || next == '^') {
                return parseLargeOp(symbol = name, isWordOp = true, limitsAboveBelow = true)
            }
        }
        if (!countNode()) return null
        return MathNode.Text(name, MathTextStyle.Operator)
    }

    private fun parseFraction(): MathNode? {
        val numerator = parseArgument() ?: return null
        val denominator = parseArgument() ?: return null
        if (!countNode()) return null
        return MathNode.Frac(numerator = numerator, denominator = denominator)
    }

    private fun parseSqrt(): MathNode? {
        skipWhitespace()
        val index =
            if (peek() == '[') {
                pos++
                parseSequence(StopAt.CloseBracket) ?: return null
            } else {
                null
            }
        val radicand = parseArgument() ?: return null
        if (!countNode()) return null
        return MathNode.Sqrt(radicand = radicand, index = index)
    }

    private fun parseBoxed(): MathNode? {
        val body = parseArgument() ?: return null
        if (!countNode()) return null
        return MathNode.Boxed(body)
    }

    private fun parseTextCommand(style: MathTextStyle): MathNode? {
        skipWhitespace()
        if (peek() != '{') return null
        pos++
        val out = StringBuilder()
        while (pos < input.length) {
            val ch = input[pos++]
            if (ch == '}') {
                if (!countNode()) return null
                return MathNode.Text(out.toString(), style)
            }
            if (ch == '\\') {
                if (pos >= input.length) return null
                val next = input[pos++]
                if (next !in TEXT_ESCAPABLE_CHARS) return null
                out.append(next)
            } else if (ch in INVALID_TEXT_CHARS || ch.isISOControl()) {
                return null
            } else {
                out.append(ch)
            }
        }
        return null
    }

    private fun parseStyledGroup(style: MathTextStyle): MathNode? {
        val previous = styleOverride
        styleOverride = style
        val result = parseArgument()
        styleOverride = previous
        return result
    }

    private fun parseMappedFont(
        mapper: (String) -> String?,
        style: MathTextStyle,
    ): MathNode? {
        val arg = parseArgument() ?: return null
        val raw = extractPlainText(arg) ?: return null
        val mapped = mapper(raw) ?: return null
        if (!countNode()) return null
        return MathNode.Text(mapped, style)
    }

    private fun extractPlainText(node: MathNode): String? =
        when (node) {
            is MathNode.Text -> node.text
            is MathNode.Row -> {
                val sb = StringBuilder()
                for (child in node.children) {
                    val part = extractPlainText(child) ?: return null
                    sb.append(part)
                }
                sb.toString()
            }
            else -> null
        }

    private fun parseSymbol(name: String, prevWasValue: Boolean): MathNode? {
        val symbol = texSymbol(name) ?: return null
        if (!countNode()) return null
        return when {
            name in RELATION_SYMBOL_NAMES -> MathNode.Operator(symbol, isRelation = true)
            name in BINARY_SYMBOL_NAMES ->
                if (prevWasValue || name == "cdot" || name == "times") {
                    MathNode.Operator(symbol, isRelation = false)
                } else {
                    MathNode.Text(symbol, MathTextStyle.Upright)
                }
            else -> MathNode.Text(symbol, MathTextStyle.Upright)
        }
    }

    private fun isValueAtom(node: MathNode?): Boolean =
        when (node) {
            null,
            is MathNode.Operator,
            is MathNode.Space -> false
            is MathNode.Text -> node.text.isNotEmpty() && node.text !in OPENING_OR_PUNCT_TOKENS
            else -> true
        }

    private fun isWordOperator(node: MathNode?): Boolean =
        (node is MathNode.Text && node.style == MathTextStyle.Operator) ||
            (node is MathNode.LargeOp && node.isWordOp)

    private fun needsThinSpaceBeforeOperator(prev: MathNode?, current: MathNode): Boolean {
        if (!isWordOperator(current) || !isValueAtom(prev)) return false
        return !(prev is MathNode.Text && prev.text.last().isWhitespace())
    }

    private fun needsThinSpaceAfterOperator(prev: MathNode?, current: MathNode): Boolean {
        if (!isWordOperator(prev)) return false
        return when (current) {
            is MathNode.Text ->
                current.text.isNotEmpty() && current.text !in NO_SPACE_AFTER_OP_TOKENS
            is MathNode.Script,
            is MathNode.Accent,
            is MathNode.Frac,
            is MathNode.Sqrt -> true
            else -> false
        }
    }

    companion object {
        private val INVALID_RAW_CHARS = setOf('}', '$', '%', '#', '&', '`')
        private val INVALID_TEXT_CHARS = setOf('{', '$', '%', '#', '&')
        private val TEXT_ESCAPABLE_CHARS = setOf('$', '%', '&', '_', '#', '{', '}')
        private val OPENING_OR_PUNCT_TOKENS =
            setOf("(", "[", "{", ",", ";", ":", "⟨", "⌊", "⌈", "−", "+")
        private val NO_SPACE_AFTER_OP_TOKENS =
            setOf("(", ")", "[", "]", "{", "}", ",", ".", ";", ":", "!")

        private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'
    }
}
