package com.appevol.agentsterm.ui.markdown

/**
 * Bounded TeX-to-Unicode renderer for a deliberately small math subset.
 *
 * Unsupported macros, ambiguous accent scopes, and oversized layouts return `null` so callers can
 * preserve the original TeX source verbatim.
 */
internal object TexMathRenderer {
    fun render(source: String, mode: MathMode): RenderedMath? {
        val parser = TexMathParser(source.trim(), mode)
        val layout = parser.sequence(SequenceEnd.Input) ?: return null
        if (layout.rows.all { it.isBlank() }) return null
        val requiredWidth = if (parser.hasMatrix || layout.rows.size > 1) layout.width() else null
        return RenderedMath(
            text = layout.rows.joinToString("\n") { it.trimEnd() },
            requiredWidth = requiredWidth,
        )
    }
}

internal enum class SequenceEnd {
    Input,
    Group,
    Cell,
}

internal class TexMathParser(
    var remaining: String,
    val mode: MathMode,
) {
    var depth: Int = 0
    var stackAnnotations: Boolean = mode != MathMode.Inline
    var hasMatrix: Boolean = false

    fun take(): Char? {
        if (remaining.isEmpty()) return null
        val ch = remaining[0]
        remaining = remaining.substring(1)
        return ch
    }

    fun sequence(end: SequenceEnd): MathLayout? {
        if (depth >= MAX_MATH_DEPTH) return null
        depth++
        var result = MathLayout.text("")
        var scripts = 0
        var hasBase = false
        while (remaining.isNotEmpty()) {
            if (end == SequenceEnd.Cell && isAtCellBoundary()) {
                remaining = remaining.trimStart()
                depth--
                return result
            }
            val ch = remaining[0]
            if (ch == '}') {
                if (end != SequenceEnd.Group) return null
                take()
                depth--
                return result
            }
            val nextScripts = checkScriptState(ch, scripts, hasBase) ?: return null
            scripts = nextScripts
            val atom = atom() ?: return null
            if (!ch.isWhitespace() && ch != '^' && ch != '_') {
                // Flattening a compound base would change the scope of a following script.
                hasBase = atom.single()?.let(::isSingleGrapheme) == true
            }
            result = result.join(atom) ?: return null
        }
        depth--
        return if (end == SequenceEnd.Input) result else null
    }

    private fun isAtCellBoundary(): Boolean {
        val trimmed = remaining.trimStart()
        return trimmed.startsWith('&') ||
            trimmed.startsWith('}') ||
            trimmed.startsWith("""\\""") ||
            trimmed.startsWith("""\end{""")
    }

    private fun checkScriptState(ch: Char, scripts: Int, hasBase: Boolean): Int? {
        if (ch == '^' || ch == '_') {
            val bit = if (ch == '^') 1 else 2
            if (!hasBase || (scripts and bit) != 0) return null
            return scripts or bit
        }
        return if (ch.isWhitespace()) scripts else 0
    }

    fun argument(): MathLayout? {
        remaining = remaining.trimStart()
        if (remaining.startsWith('^') || remaining.startsWith('_')) return null
        return atom()
    }

    /** Single-line child layouts retain compact limits without flattening nested fractions. */
    fun compactArgument(): MathLayout? {
        val saved = stackAnnotations
        stackAnnotations = false
        val arg = argument()
        stackAnnotations = saved
        return arg
    }

    private fun atom(): MathLayout? {
        if (depth >= MAX_MATH_DEPTH) return null
        depth++
        val result = atomInner()
        depth--
        return result
    }

    private fun atomInner(): MathLayout? {
        val ch = take() ?: return null
        return when {
            ch == '{' -> sequence(SequenceEnd.Group)
            ch == '\\' -> command()
            ch == '^' || ch == '_' -> renderScript(ch)
            ch in INVALID_RAW_CHARS -> null
            ch.isWhitespace() -> {
                remaining = remaining.trimStart()
                MathLayout.text(" ")
            }
            ch.isISOControl() -> null
            else -> MathLayout.text(ch.toString())
        }
    }

    private fun renderScript(marker: Char): MathLayout? {
        val arg = compactArgument() ?: return null
        val text = arg.single() ?: return null
        val rendered = texScript(text, superscript = marker == '^')
        return MathLayout.text(rendered ?: "$marker{$text}")
    }

    private fun command(): MathLayout? {
        val len = readAsciiAlphaPrefixLength(remaining)
        if (len == 0) return escapedPunctuation()
        val name = remaining.substring(0, len)
        remaining = remaining.substring(len)
        return dispatchCommand(name)
    }

    private fun escapedPunctuation(): MathLayout? =
        when (take()) {
            ',',
            ';',
            ':',
            ' ' -> MathLayout.text(" ")
            '!' -> MathLayout.text("")
            '%' -> MathLayout.text("%")
            '$' -> MathLayout.text("$")
            '&' -> MathLayout.text("&")
            '_' -> MathLayout.text("_")
            '#' -> MathLayout.text("#")
            '{' -> MathLayout.text("{")
            '}' -> MathLayout.text("}")
            '|' -> MathLayout.text("‖")
            else -> null
        }

    private fun dispatchCommand(name: String): MathLayout? =
        when (name) {
            "sum",
            "bigwedge",
            "int" ->
                if (stackAnnotations && (name != "int" || mode == MathMode.Display)) {
                    texSymbol(name)?.let { renderDisplayOperator(it) }
                } else {
                    texSymbol(name)?.let(MathLayout::text)
                }

            "begin",
            "boxed",
            "underset",
            "overset",
            "underbrace",
            "substack",
            "mathcal" -> renderStructuredCommand(name)

            "frac",
            "dfrac",
            "tfrac" -> renderFraction()

            "sqrt" -> renderSqrt()

            "mathbb" -> argument()?.single()?.let(::texBlackboardBold)?.let(MathLayout::text)

            "hat",
            "widehat",
            "bar",
            "tilde",
            "widetilde",
            "vec",
            "dot",
            "ddot" -> renderAccent(name)

            "mathrm",
            "mathbf",
            "mathit" -> argument()

            "text",
            "operatorname" -> renderTextCommand()

            "left",
            "right",
            "bigl",
            "bigr" -> renderDelimiterCommand()

            "quad",
            "qquad" -> MathLayout.text(" ")

            "sin",
            "cos",
            "tan",
            "log",
            "ln",
            "exp",
            "lim",
            "max",
            "min" -> MathLayout.text(name)

            else -> texSymbol(name)?.let(MathLayout::text)
        }

    private fun renderFraction(): MathLayout? {
        val numerator = compactArgument()?.single() ?: return null
        val denominator = compactArgument()?.single() ?: return null
        if (mode == MathMode.Inline) {
            return MathLayout.text("(($numerator)/($denominator))")
        }
        val numWidth = mathDisplayWidth(numerator)
        val denWidth = mathDisplayWidth(denominator)
        val width = maxOf(numWidth, denWidth, 1)
        if (width > MAX_MATH_COLUMNS) return null
        return MathLayout(
            rows =
                listOf(
                    " ".repeat((width - numWidth) / 2) + numerator,
                    "─".repeat(width),
                    " ".repeat((width - denWidth) / 2) + denominator,
                ),
            baseline = 1,
        )
    }

    private fun renderSqrt(): MathLayout? {
        if (remaining.trimStart().startsWith('[')) return null
        val radicand = compactArgument()?.single() ?: return null
        return MathLayout.text("√($radicand)")
    }

    private fun renderAccent(name: String): MathLayout? {
        val text = argument()?.single() ?: return null
        if (!isSingleGrapheme(text) || text.isBlank() || mathDisplayWidth(text) == 0) {
            return null
        }
        val accent = texAccentChar(name) ?: return null
        return MathLayout.text("$text$accent")
    }

    private fun renderTextCommand(): MathLayout? {
        val trimmed = remaining.trimStart()
        if (!trimmed.startsWith('{')) return null
        val content = trimmed.substring(1)
        val out = StringBuilder()
        var i = 0
        while (i < content.length) {
            val ch = content[i]
            if (ch == '}') {
                remaining = content.substring(i + 1)
                return MathLayout.text(out.toString())
            }
            if (ch == '\\') {
                val next = content.getOrNull(i + 1) ?: return null
                if (next !in TEXT_ESCAPABLE_CHARS) return null
                out.append(next)
                i += 2
            } else if (ch in INVALID_TEXT_CHARS || ch.isISOControl()) {
                return null
            } else {
                out.append(ch)
                i++
            }
        }
        return null
    }

    private fun renderDelimiterCommand(): MathLayout? {
        remaining = remaining.trimStart()
        return when (val ch = take()) {
            '.' -> MathLayout.text("")
            '(',
            ')',
            '[',
            ']',
            '|' -> MathLayout.text(ch.toString())
            '<' -> MathLayout.text("⟨")
            '>' -> MathLayout.text("⟩")
            '\\' -> {
                if (remaining.isEmpty()) return null
                val len = readAsciiAlphaPrefixLength(remaining).coerceAtLeast(1)
                val name = remaining.substring(0, len)
                remaining = remaining.substring(len)
                texDelimiter(name)?.let(MathLayout::text)
            }
            else -> null
        }
    }

    companion object {
        private val INVALID_RAW_CHARS = setOf('}', '$', '%', '#', '&', '`')
        private val INVALID_TEXT_CHARS = setOf('{', '$', '%', '#', '&')
        private val TEXT_ESCAPABLE_CHARS = setOf('$', '%', '&', '_', '#', '{', '}')

        private fun isAsciiLetter(ch: Char): Boolean = ch in 'a'..'z' || ch in 'A'..'Z'

        private fun readAsciiAlphaPrefixLength(text: String): Int {
            var i = 0
            while (i < text.length && isAsciiLetter(text[i])) {
                i++
            }
            return i
        }
    }
}
