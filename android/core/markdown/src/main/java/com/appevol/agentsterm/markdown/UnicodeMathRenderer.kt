package com.appevol.agentsterm.markdown

import java.text.BreakIterator

/**
 * Bounded TeX-to-Unicode renderer for a deliberately small math subset. Its output is plain text
 * (plus optional inline spans) that flows with the paragraph around it.
 *
 * [MathPreprocessor] picks it for inline math, and for display math inside a list or quote that
 * continues a line of text, as long as the result fits on one line. All other display math goes to
 * [TexMathAstParser], whose AST `:ui-markdown` draws on a canvas.
 *
 * Unsupported macros, ambiguous accent scopes, and oversized layouts return `null` so callers can
 * preserve the original TeX source verbatim.
 */
internal object UnicodeMathRenderer {
    fun render(source: String, mode: MathMode): RenderedMath? {
        val parser = UnicodeMathParser(source.trim(), mode)
        val layout = parser.sequence(SequenceEnd.Input) ?: return null
        if (layout.rows.all { it.isBlank() }) return null
        val requiredWidth = if (parser.hasMatrix || layout.rows.size > 1) layout.width() else null
        return RenderedMath(
            text = layout.rows.joinToString("\n") { it.trimEnd() },
            requiredWidth = requiredWidth,
            inlineSpans = if (mode == MathMode.Inline) layout.spans else null,
        )
    }
}

internal enum class SequenceEnd {
    Input,
    Group,
    Bracket,
    Cell,
}

internal class UnicodeMathParser(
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

    fun sequence(end: SequenceEnd): UnicodeMathLayout? {
        if (depth >= MAX_MATH_DEPTH) return null
        depth++
        var result = UnicodeMathLayout.text("")
        var scripts = 0
        var hasBase = false
        while (remaining.isNotEmpty()) {
            if (end == SequenceEnd.Cell && isAtCellBoundary()) {
                remaining = remaining.trimStart()
                depth--
                return result
            }
            val ch = remaining[0]
            val closed = tryConsumeSequenceClose(ch, end)
            if (closed != null) {
                depth--
                return if (closed) result else null
            }
            val nextScripts = checkScriptState(ch, scripts, hasBase) ?: return null
            scripts = nextScripts
            val atom = atom() ?: return null
            hasBase = nextHasBase(ch, atom, hasBase)
            result = result.join(atom) ?: return null
        }
        depth--
        return if (end == SequenceEnd.Input) result else null
    }

    private fun nextHasBase(ch: Char, atom: UnicodeMathLayout, current: Boolean): Boolean {
        if (ch.isWhitespace() || ch == '^' || ch == '_') return current
        // Flattening a compound base would change the scope of a following script.
        return atom.allowsScript || atom.single()?.let(::isSingleGrapheme) == true
    }

    private fun tryConsumeSequenceClose(ch: Char, end: SequenceEnd): Boolean? =
        when {
            ch == '}' && end == SequenceEnd.Group -> {
                take()
                true
            }
            ch == '}' -> false
            ch == ']' && end == SequenceEnd.Bracket -> {
                take()
                true
            }
            else -> null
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

    fun argument(): UnicodeMathLayout? {
        remaining = remaining.trimStart()
        if (remaining.startsWith('^') || remaining.startsWith('_')) return null
        return atom()
    }

    /** Single-line child layouts retain compact limits without flattening nested fractions. */
    fun compactArgument(): UnicodeMathLayout? {
        val saved = stackAnnotations
        stackAnnotations = false
        val arg = argument()
        stackAnnotations = saved
        return arg
    }

    private fun atom(): UnicodeMathLayout? {
        if (depth >= MAX_MATH_DEPTH) return null
        depth++
        val result = atomInner()
        depth--
        return result
    }

    private fun atomInner(): UnicodeMathLayout? {
        val ch = take() ?: return null
        return when {
            ch == '{' -> sequence(SequenceEnd.Group)
            ch == '\\' -> command()
            ch == '^' || ch == '_' -> renderScript(ch)
            ch in INVALID_RAW_CHARS -> null
            ch.isWhitespace() -> {
                remaining = remaining.trimStart()
                UnicodeMathLayout.text(" ")
            }
            ch.isISOControl() -> null
            ch == '\'' -> UnicodeMathLayout.text(MATH_PRIME)
            else -> UnicodeMathLayout.text(ch.toString())
        }
    }

    private fun renderScript(marker: Char): UnicodeMathLayout? {
        val arg = compactArgument() ?: return null
        return scriptLayoutFor(arg, marker)
    }

    private fun scriptLayoutFor(arg: UnicodeMathLayout, marker: Char): UnicodeMathLayout? {
        val text = arg.single() ?: return null
        val rendered = if (arg.spans == null) texScript(text, superscript = marker == '^') else null
        if (rendered != null) return UnicodeMathLayout.text(rendered)
        if (mode == MathMode.Inline) {
            val style =
                if (marker == '^') InlineMathStyle.Superscript else InlineMathStyle.Subscript
            return UnicodeMathLayout.styled(
                fallback = "$marker{$text}",
                style = style,
                children = arg.effectiveSpans(),
            )
        }
        return UnicodeMathLayout.text("$marker{$text}")
    }

    private fun command(): UnicodeMathLayout? {
        val len = readAsciiAlphaPrefixLength(remaining)
        if (len == 0) return escapedPunctuation()
        val name = remaining.substring(0, len)
        remaining = remaining.substring(len)
        return dispatchCommand(name)
    }

    private fun escapedPunctuation(): UnicodeMathLayout? =
        when (take()) {
            ',',
            ';',
            ':',
            ' ' -> UnicodeMathLayout.text(" ")
            '!' -> UnicodeMathLayout.text("")
            '%' -> UnicodeMathLayout.text("%")
            '$' -> UnicodeMathLayout.text("$")
            '&' -> UnicodeMathLayout.text("&")
            '_' -> UnicodeMathLayout.text("_")
            '#' -> UnicodeMathLayout.text("#")
            '{' -> UnicodeMathLayout.text("{")
            '}' -> UnicodeMathLayout.text("}")
            '|' -> UnicodeMathLayout.text("‖")
            else -> null
        }

    private fun dispatchCommand(name: String): UnicodeMathLayout? =
        when (name) {
            "sum",
            "bigwedge",
            "int" ->
                if (stackAnnotations && (name != "int" || mode == MathMode.Display)) {
                    texSymbol(name)?.let { renderDisplayOperator(it) }
                } else {
                    texSymbol(name)?.let(UnicodeMathLayout::text)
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
            "tfrac",
            "cfrac" -> renderFraction()

            "binom",
            "dbinom",
            "tbinom" -> renderBinom()

            "xrightarrow" -> renderExtensibleArrow(isRight = true)
            "xleftarrow" -> renderExtensibleArrow(isRight = false)

            "sqrt" -> renderSqrt()

            "mathbb" -> argument()?.single()?.let(::texBlackboardBold)?.let(UnicodeMathLayout::text)

            "hat",
            "widehat",
            "bar",
            "tilde",
            "widetilde",
            "vec",
            "dot",
            "ddot" -> renderAccent(name)

            "overline" -> renderOverline()

            "mathrm" -> argument()
            "mathbf" -> renderStyledInline(InlineMathStyle.Bold)
            "mathit" -> renderStyledInline(InlineMathStyle.Italic)

            "text",
            "operatorname" -> renderTextCommand()

            "left",
            "right",
            "bigl",
            "bigr",
            "Bigl",
            "Bigr",
            "big",
            "Big" -> renderDelimiterCommand()

            "quad",
            "qquad" -> UnicodeMathLayout.text(" ")

            in MATH_LIMIT_WORD_OPS -> UnicodeMathLayout.text(name, allowsScript = true)

            in MATH_PLAIN_WORD_OPS -> UnicodeMathLayout.text(name)

            else -> texSymbol(name)?.let(UnicodeMathLayout::text)
        }

    private fun renderStyledInline(style: InlineMathStyle): UnicodeMathLayout? {
        val arg = argument() ?: return null
        if (mode != MathMode.Inline) return arg
        val text = arg.single() ?: return arg
        return UnicodeMathLayout.styled(
            fallback = text,
            style = style,
            children = arg.effectiveSpans(),
        )
    }

    private fun renderBinom(): UnicodeMathLayout? {
        val top = compactArgument() ?: return null
        val bottom = compactArgument() ?: return null
        if (top.single() == null || bottom.single() == null) return null
        return UnicodeMathLayout.text("(")
            .join(top)
            ?.join(UnicodeMathLayout.text(" choose "))
            ?.join(bottom)
            ?.join(UnicodeMathLayout.text(")"))
    }

    private fun renderExtensibleArrow(isRight: Boolean): UnicodeMathLayout? {
        remaining = remaining.trimStart()
        val below =
            if (remaining.startsWith('[')) {
                take()
                sequence(SequenceEnd.Bracket) ?: return null
            } else {
                null
            }
        val above = compactArgument() ?: return null
        var result = UnicodeMathLayout.text(if (isRight) "→" else "←")
        if (below != null) {
            val belowText = below.single() ?: return null
            if (belowText.isNotEmpty()) {
                val sub = scriptLayoutFor(below, marker = '_') ?: return null
                result = result.join(sub) ?: return null
            }
        }
        val aboveText = above.single() ?: return null
        if (aboveText.isNotEmpty()) {
            val sup = scriptLayoutFor(above, marker = '^') ?: return null
            result = result.join(sup) ?: return null
        }
        return result
    }

    private fun renderFraction(): UnicodeMathLayout? {
        val numLayout = compactArgument() ?: return null
        val denLayout = compactArgument() ?: return null
        val numerator = numLayout.single() ?: return null
        val denominator = denLayout.single() ?: return null
        if (mode == MathMode.Inline) {
            val left = if (needsFractionParens(numLayout)) wrapParens(numLayout) else numLayout
            val right = if (needsFractionParens(denLayout)) wrapParens(denLayout) else denLayout
            return left.join(UnicodeMathLayout.text("/"))?.join(right)
        }
        val numWidth = mathDisplayWidth(numerator)
        val denWidth = mathDisplayWidth(denominator)
        val width = maxOf(numWidth, denWidth, 1)
        if (width > MAX_MATH_COLUMNS) return null
        return UnicodeMathLayout(
            rows =
                listOf(
                    " ".repeat((width - numWidth) / 2) + numerator,
                    "─".repeat(width),
                    " ".repeat((width - denWidth) / 2) + denominator,
                ),
            baseline = 1,
        )
    }

    private fun wrapParens(layout: UnicodeMathLayout): UnicodeMathLayout =
        UnicodeMathLayout.text("(").join(layout)?.join(UnicodeMathLayout.text(")")) ?: layout

    private fun needsFractionParens(layout: UnicodeMathLayout): Boolean {
        val spans = layout.spans
        if (spans != null) return !isSimpleFractionSpans(spans)
        val text = layout.single() ?: return true
        return !isSimpleFractionAtom(text)
    }

    private fun renderSqrt(): UnicodeMathLayout? {
        remaining = remaining.trimStart()
        val radical =
            if (remaining.startsWith('[')) {
                take()
                val index = sequence(SequenceEnd.Bracket) ?: return null
                indexedRadical(index) ?: return null
            } else {
                UnicodeMathLayout.text("√")
            }
        val radicand = compactArgument() ?: return null
        if (radicand.single() == null) return null
        return radical
            .join(UnicodeMathLayout.text("("))
            ?.join(radicand)
            ?.join(UnicodeMathLayout.text(")"))
    }

    private fun indexedRadical(index: UnicodeMathLayout): UnicodeMathLayout? =
        when (index.single()?.trim()) {
            null -> null
            "" -> UnicodeMathLayout.text("√")
            "3" -> UnicodeMathLayout.text("∛")
            "4" -> UnicodeMathLayout.text("∜")
            // The thin space keeps the index from reading as an exponent of the preceding atom.
            else ->
                scriptLayoutFor(index, marker = '^')
                    ?.let { UnicodeMathLayout.text("\u2009").join(it) }
                    ?.join(UnicodeMathLayout.text("√"))
        }

    private fun renderOverline(): UnicodeMathLayout? {
        val arg = argument() ?: return null
        // Combining marks cannot span styled runs such as raised scripts.
        if (arg.spans != null) return null
        val text = arg.single() ?: return null
        return if (text.isBlank()) null else UnicodeMathLayout.text(texOverline(text))
    }

    private fun renderAccent(name: String): UnicodeMathLayout? {
        val text = argument()?.single() ?: return null
        if (!isSingleGrapheme(text) || text.isBlank() || mathDisplayWidth(text) == 0) {
            return null
        }
        val accent = texAccentChar(name) ?: return null
        return UnicodeMathLayout.text("$text$accent")
    }

    private fun renderTextCommand(): UnicodeMathLayout? {
        val trimmed = remaining.trimStart()
        if (!trimmed.startsWith('{')) return null
        val content = trimmed.substring(1)
        val out = StringBuilder()
        var i = 0
        while (i < content.length) {
            val ch = content[i]
            if (ch == '}') {
                remaining = content.substring(i + 1)
                return UnicodeMathLayout.text(out.toString())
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

    private fun renderDelimiterCommand(): UnicodeMathLayout? {
        remaining = remaining.trimStart()
        return when (val ch = take()) {
            '.' -> UnicodeMathLayout.text("")
            '(',
            ')',
            '[',
            ']',
            '|' -> UnicodeMathLayout.text(ch.toString())
            '<' -> UnicodeMathLayout.text("⟨")
            '>' -> UnicodeMathLayout.text("⟩")
            '\\' -> {
                if (remaining.isEmpty()) return null
                val len = readAsciiAlphaPrefixLength(remaining).coerceAtLeast(1)
                val name = remaining.substring(0, len)
                remaining = remaining.substring(len)
                texDelimiter(name)?.let(UnicodeMathLayout::text)
            }
            else -> null
        }
    }

    companion object {
        private val RADICALS = setOf('√', '∛', '∜')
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

        private fun isSimpleFractionSpans(spans: List<InlineMathSpan>): Boolean {
            val flattened = ArrayList<InlineMathSpan>(spans.size)
            unwrapBoldItalicSpans(spans, flattened)
            val coalesced = coalesceInlineSpans(flattened)
            val first = coalesced.firstOrNull() as? InlineMathSpan.Text ?: return false
            if (!isSimpleFractionAtom(first.text)) return false
            for (i in 1 until coalesced.size) {
                val tail = coalesced[i] as? InlineMathSpan.Styled ?: return false
                if (
                    tail.style != InlineMathStyle.Superscript &&
                        tail.style != InlineMathStyle.Subscript
                ) {
                    return false
                }
            }
            return true
        }

        private fun unwrapBoldItalicSpans(
            spans: List<InlineMathSpan>,
            out: MutableList<InlineMathSpan>,
        ) {
            for (span in spans) {
                if (
                    span is InlineMathSpan.Styled &&
                        (span.style == InlineMathStyle.Bold || span.style == InlineMathStyle.Italic)
                ) {
                    unwrapBoldItalicSpans(span.children, out)
                } else {
                    out.add(span)
                }
            }
        }

        private fun isSimpleFractionAtom(text: String): Boolean {
            if (text.isEmpty()) return false
            if (isNumberLiteral(text) || isWrappedByBalancedParens(text)) return true
            if (
                text.first() in RADICALS &&
                    text.startsWith("(", startIndex = 1) &&
                    isWrappedByBalancedParens(text.substring(1))
            )
                return true
            val iterator = BreakIterator.getCharacterInstance()
            iterator.setText(text)
            val firstEnd = iterator.next()
            if (firstEnd == BreakIterator.DONE) return false
            if (!Character.isLetterOrDigit(text.codePointAt(0))) return false
            for (i in firstEnd until text.length) {
                if (!isUnicodeScriptGlyph(text[i])) return false
            }
            return true
        }

        private fun isNumberLiteral(text: String): Boolean {
            var seenDot = false
            for (i in text.indices) {
                val ch = text[i]
                when {
                    ch in '0'..'9' -> Unit
                    ch == '.' && !seenDot && i > 0 && i < text.lastIndex -> seenDot = true
                    else -> return false
                }
            }
            return true
        }

        private fun isWrappedByBalancedParens(text: String): Boolean {
            if (text.length < 2 || text.first() != '(' || text.last() != ')') return false
            var depth = 0
            for (i in text.indices) {
                when (text[i]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0 && i < text.lastIndex) return false
                    }
                }
            }
            return depth == 0
        }
    }
}
