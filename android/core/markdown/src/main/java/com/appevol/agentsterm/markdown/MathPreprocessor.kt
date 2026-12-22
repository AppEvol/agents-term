package com.appevol.agentsterm.markdown

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.parser.Parser

internal const val MAX_MATH_CHARS = 4096

internal data class MathReplacement(
    val start: Int,
    val end: Int,
    val rendered: String,
    val blockNode: MathNode? = null,
    val inlineSpans: List<InlineMathSpan>? = null,
) {
    val isSpatial: Boolean
        get() = blockNode != null
}

internal class MathPreprocessResult(
    val masked: String,
    val markerStart: Char,
    val markerBody: Char,
    val replacements: List<MathReplacement>,
    val pendingStart: Int?,
)

private data class SpanRange(val start: Int, val end: Int) {
    fun contains(offset: Int): Boolean = offset in start until end
}

private data class DelimiterToken(
    val open: String,
    val close: String,
    val isDisplay: Boolean,
)

private data class CloseMatch(
    val end: Int,
    val rejectedClose: Boolean,
)

/**
 * Recognizes TeX math before CommonMark consumes escapes or splits display equations, retaining
 * exact UTF-16 source offsets by masking matched spans with same-length sentinel characters.
 */
internal object MathPreprocessor {
    private val MATH_OPERATOR_CHARS = setOf('\\', '^', '_', '=', '+', '-', '*', '/', '<', '>')
    private val SHELL_TRAILING_DELIMS = setOf(':', ';', '|')

    fun preprocess(source: String, astParser: Parser): MathPreprocessResult? {
        if (!mayContainMath(source)) return null
        val markers = findUnusedPuaMarkers(source) ?: return null
        val (protectedRanges, containerRanges) = collectAstRanges(source, astParser)
        return scanAndMask(
            source = source,
            markerStart = markers.first,
            markerBody = markers.second,
            protectedRanges = protectedRanges,
            containerRanges = containerRanges,
        )
    }

    private fun mayContainMath(source: String): Boolean =
        source.indexOf('$') != -1 || source.contains("\\(") || source.contains("\\[")

    private fun findUnusedPuaMarkers(source: String): Pair<Char, Char>? {
        var first: Char? = null
        for (code in 0xE000..0xF8FF) {
            val ch = code.toChar()
            if (source.indexOf(ch) == -1) {
                if (first == null) {
                    first = ch
                } else {
                    return first to ch
                }
            }
        }
        return null
    }

    private fun collectAstRanges(
        source: String,
        astParser: Parser,
    ): Pair<List<SpanRange>, List<SpanRange>> {
        val document = astParser.parse(source)
        val protectedRanges = ArrayList<SpanRange>()
        val containerRanges = ArrayList<SpanRange>()
        document.accept(
            object : AbstractVisitor() {
                override fun visit(linkReferenceDefinition: LinkReferenceDefinition) {
                    addSpan(linkReferenceDefinition, protectedRanges)
                }

                override fun visit(code: Code) {
                    addSpan(code, protectedRanges)
                }

                override fun visit(fencedCodeBlock: FencedCodeBlock) {
                    addSpan(fencedCodeBlock, protectedRanges)
                }

                override fun visit(indentedCodeBlock: IndentedCodeBlock) {
                    addSpan(indentedCodeBlock, protectedRanges)
                }

                override fun visit(htmlBlock: HtmlBlock) {
                    addSpan(htmlBlock, protectedRanges)
                }

                override fun visit(htmlInline: HtmlInline) {
                    addSpan(htmlInline, protectedRanges)
                }

                override fun visit(link: Link) {
                    addSpan(link, protectedRanges)
                }

                override fun visit(image: Image) {
                    addSpan(image, protectedRanges)
                }

                override fun visit(bulletList: BulletList) {
                    addSpan(bulletList, containerRanges)
                    visitChildren(bulletList)
                }

                override fun visit(orderedList: OrderedList) {
                    addSpan(orderedList, containerRanges)
                    visitChildren(orderedList)
                }

                override fun visit(blockQuote: BlockQuote) {
                    addSpan(blockQuote, containerRanges)
                    visitChildren(blockQuote)
                }
            },
        )
        protectedRanges.sortBy { it.start }
        containerRanges.sortWith(compareBy<SpanRange>({ it.start }, { -it.end }))
        return protectedRanges to containerRanges
    }

    private fun addSpan(node: Node, out: MutableList<SpanRange>) {
        val spans = node.sourceSpans
        if (spans.isEmpty()) return
        val start = spans.first().inputIndex
        val last = spans.last()
        val end = last.inputIndex + last.length
        if (end > start) {
            out.add(SpanRange(start, end))
        }
    }

    private fun scanAndMask(
        source: String,
        markerStart: Char,
        markerBody: Char,
        protectedRanges: List<SpanRange>,
        containerRanges: List<SpanRange>,
    ): MathPreprocessResult? {
        val state = ScanState(source, protectedRanges, containerRanges)
        val replacements = ArrayList<MathReplacement>()
        var masked: StringBuilder? = null
        var pendingStart: Int? = null

        while (state.offset < source.length) {
            state.syncLineTracking()
            state.advanceCursors()
            val protectedEnd = state.protectedEndAtOffset()
            if (protectedEnd != null) {
                state.offset = protectedEnd
                continue
            }
            val token = matchDelimiter(source, state.offset)
            if (token == null) {
                state.offset += Character.charCount(source.codePointAt(state.offset))
                continue
            }
            val start = state.offset
            state.offset += token.open.length
            val outcome = processDelimiter(state, token, start)
            if (outcome.pendingStart != null && pendingStart == null) {
                pendingStart = outcome.pendingStart
            }
            val replacement = outcome.replacement
            if (replacement != null) {
                val sb = masked ?: StringBuilder(source).also { masked = it }
                maskRange(sb, replacement.start, replacement.end, markerStart, markerBody)
                replacements.add(replacement)
            }
            if (outcome.stopScanning) break
        }

        val finalMasked = masked?.toString() ?: return null
        return MathPreprocessResult(
            masked = finalMasked,
            markerStart = markerStart,
            markerBody = markerBody,
            replacements = replacements,
            pendingStart = pendingStart,
        )
    }

    private data class DelimiterOutcome(
        val replacement: MathReplacement? = null,
        val pendingStart: Int? = null,
        val stopScanning: Boolean = false,
    )

    private fun processDelimiter(
        state: ScanState,
        token: DelimiterToken,
        start: Int,
    ): DelimiterOutcome {
        val source = state.source
        if (isEscaped(source, start)) return DelimiterOutcome()
        val bodyStart = state.offset
        if (token.open == "$" && !isValidInlineDollarStart(source, bodyStart)) {
            return DelimiterOutcome()
        }
        val rejectedDisplay = token.isDisplay && state.lineHasText
        if (rejectedDisplay) {
            skipSameLineRejectedDisplay(state, token, bodyStart)
            return DelimiterOutcome()
        }
        val closeMatch =
            if (token.isDisplay) {
                findDisplayClose(
                    source,
                    bodyStart,
                    token.close,
                    state.protectedRanges,
                    state.protectedIdx,
                    state.lineBlockquoteDepth,
                )
            } else {
                findInlineClose(source, bodyStart, token.close)
            }
        if (closeMatch == null) {
            return handleUnclosed(state, token, start, bodyStart)
        }
        val spanEnd = closeMatch.end + token.close.length
        if (closeMatch.rejectedClose) {
            state.offset = spanEnd
            return DelimiterOutcome()
        }
        if (token.isDisplay) {
            state.offset = spanEnd
        }
        if (state.hasProtectedBefore(spanEnd)) return DelimiterOutcome()
        val formula = source.substring(bodyStart, closeMatch.end)
        if (token.open == "$") {
            val outcome = classifyInlineDollar(state, formula, spanEnd)
            if (outcome != null) return outcome
        }
        state.offset = spanEnd
        val replacement = buildReplacement(state, token, start, spanEnd, formula)
        return DelimiterOutcome(replacement = replacement)
    }

    private fun classifyInlineDollar(
        state: ScanState,
        formula: String,
        spanEnd: Int,
    ): DelimiterOutcome? {
        if (
            isInvalidInlineDollarBoundary(state.source, formula, spanEnd) ||
                isLikelyShellSubstitution(state.source, formula, spanEnd)
        ) {
            return DelimiterOutcome()
        }
        if (isCurrencyOrTicker(formula)) {
            state.offset = spanEnd
            return DelimiterOutcome()
        }
        return null
    }

    private fun skipSameLineRejectedDisplay(
        state: ScanState,
        token: DelimiterToken,
        bodyStart: Int,
    ) {
        val source = state.source
        val lineEnd = source.indexOf('\n', bodyStart).let { if (it == -1) source.length else it }
        val limit = minOf(lineEnd, bodyStart + MAX_MATH_CHARS)
        val close = findCloseInWindow(source, bodyStart, limit, token.close) ?: return
        if (source.substring(bodyStart, close).isNotBlank()) {
            state.offset = close + token.close.length
        }
    }

    private fun handleUnclosed(
        state: ScanState,
        token: DelimiterToken,
        start: Int,
        bodyStart: Int,
    ): DelimiterOutcome {
        if (!token.isDisplay) return DelimiterOutcome()
        val source = state.source
        val pending = if (source.length - bodyStart < MAX_MATH_CHARS) state.lineStart else null
        val raw = trimTrailingNewlines(source.substring(start))
        return DelimiterOutcome(
            replacement =
                MathReplacement(
                    start = start,
                    end = source.length,
                    rendered = raw,
                    blockNode = null,
                ),
            pendingStart = pending,
            stopScanning = true,
        )
    }

    private fun buildReplacement(
        state: ScanState,
        token: DelimiterToken,
        start: Int,
        spanEnd: Int,
        formula: String,
    ): MathReplacement {
        if (!token.isDisplay) {
            val rendered =
                if (formula.length < MAX_MATH_CHARS) {
                    UnicodeMathRenderer.render(formula, MathMode.Inline)
                } else {
                    null
                }
            return if (rendered != null) {
                MathReplacement(
                    start = start,
                    end = spanEnd,
                    rendered = rendered.text,
                    inlineSpans = rendered.inlineSpans,
                )
            } else {
                MathReplacement(
                    start = start,
                    end = spanEnd,
                    rendered = state.source.substring(start, spanEnd),
                )
            }
        }
        val cleanFormula =
            if (state.lineBlockquoteDepth > 0) {
                stripBlockquotePrefixes(formula, state.lineBlockquoteDepth)
            } else {
                formula
            }
        if (cleanFormula.length >= MAX_MATH_CHARS) {
            return MathReplacement(
                start = start,
                end = spanEnd,
                rendered = state.source.substring(start, spanEnd),
            )
        }
        val insideContainer = state.isInsideContainer(start)
        if (insideContainer && !state.precededByBlankLineOrStart()) {
            val inlineFallback = UnicodeMathRenderer.render(cleanFormula, MathMode.NestedDisplay)
            if (inlineFallback != null && !inlineFallback.isSpatial) {
                return MathReplacement(
                    start = start,
                    end = spanEnd,
                    rendered = inlineFallback.text,
                )
            }
        }
        val ast = TexMathAstParser.parse(cleanFormula)
        return if (ast != null) {
            MathReplacement(
                start = start,
                end = spanEnd,
                rendered = mathNodeToPlainText(ast),
                blockNode = ast,
            )
        } else {
            MathReplacement(
                start = start,
                end = spanEnd,
                rendered = state.source.substring(start, spanEnd),
            )
        }
    }

    private fun matchDelimiter(source: String, offset: Int): DelimiterToken? {
        val ch = source[offset]
        return when {
            ch == '$' && offset + 1 < source.length && source[offset + 1] == '$' ->
                DelimiterToken(open = "$$", close = "$$", isDisplay = true)
            ch == '$' -> DelimiterToken(open = "$", close = "$", isDisplay = false)
            ch == '\\' && offset + 1 < source.length && source[offset + 1] == '[' ->
                DelimiterToken(open = "\\[", close = "\\]", isDisplay = true)
            ch == '\\' && offset + 1 < source.length && source[offset + 1] == '(' ->
                DelimiterToken(open = "\\(", close = "\\)", isDisplay = false)
            else -> null
        }
    }

    private fun isValidInlineDollarStart(source: String, bodyStart: Int): Boolean {
        if (bodyStart >= source.length) return false
        return !source[bodyStart].isWhitespace()
    }

    private fun isLikelyShellSubstitution(
        source: String,
        formula: String,
        spanEnd: Int,
    ): Boolean {
        val first = formula[0]
        if (first != '(' && first != '{') return false
        if (spanEnd < source.length && (source[spanEnd] == '(' || source[spanEnd] == '{')) {
            return true
        }
        if (formula.last() in SHELL_TRAILING_DELIMS) return true
        return first == '{' && isShellEnvBrace(formula)
    }

    private fun isShellEnvBrace(formula: String): Boolean {
        if (formula.length < 4 || formula.last() != '}') return false
        val start = formula[1]
        if (start !in 'A'..'Z' && start != '_') return false
        for (i in 1 until formula.lastIndex) {
            val ch = formula[i]
            if (ch !in 'A'..'Z' && ch !in '0'..'9' && ch != '_') return false
        }
        return true
    }

    private fun isInvalidInlineDollarBoundary(
        source: String,
        formula: String,
        spanEnd: Int,
    ): Boolean {
        if (formula.isEmpty() || formula.last().isWhitespace()) return true
        return spanEnd < source.length && Character.isLetterOrDigit(source.codePointAt(spanEnd))
    }

    private fun isCurrencyOrTicker(formula: String): Boolean {
        val startsWithDigit =
            formula != "0" && formula[0] in '0'..'9' && formula.none { it in MATH_OPERATOR_CHARS }
        val allUppercaseTicker = formula.length > 1 && formula.all { it in 'A'..'Z' }
        return startsWithDigit || allUppercaseTicker
    }

    private fun findInlineClose(source: String, bodyStart: Int, close: String): CloseMatch? {
        val lineEnd = source.indexOf('\n', bodyStart).let { if (it == -1) source.length else it }
        val limit = minOf(lineEnd, bodyStart + MAX_MATH_CHARS)
        val end = findCloseInWindow(source, bodyStart, limit, close) ?: return null
        return CloseMatch(end = end, rejectedClose = false)
    }

    private fun findCloseInWindow(
        source: String,
        bodyStart: Int,
        limit: Int,
        close: String,
    ): Int? {
        var pos = bodyStart
        while (pos <= limit - close.length) {
            val found = source.indexOf(close, pos)
            if (found == -1 || found > limit - close.length) return null
            if (!isEscaped(source, found)) return found
            pos = found + 1
        }
        return null
    }

    private fun findDisplayClose(
        source: String,
        bodyStart: Int,
        close: String,
        protectedRanges: List<SpanRange>,
        startProtectedIdx: Int,
        blockquoteDepth: Int,
    ): CloseMatch? {
        val searchLimit =
            if (blockquoteDepth > 0) {
                findBlockquoteRangeEnd(source, bodyStart, blockquoteDepth)
            } else {
                source.length
            }
        var pos = bodyStart
        var protIdx = startProtectedIdx
        var multilineClose = false
        while (pos <= searchLimit - close.length) {
            val found = source.indexOf(close, pos)
            if (found == -1 || found > searchLimit - close.length) return null
            protIdx = advanceProtectedCursor(protectedRanges, protIdx, found)
            if (
                isEscaped(source, found) ||
                    overlapsProtectedRange(protectedRanges, protIdx, found + close.length)
            ) {
                pos = found + 1
                continue
            }
            if (!hasTrailingNonWhitespaceOnLine(source, found + close.length)) {
                return CloseMatch(end = found, rejectedClose = false)
            }
            if (multilineClose || hasNewlineBetween(source, bodyStart, found)) {
                multilineClose = true
                pos = found + 1
            } else {
                return CloseMatch(end = found, rejectedClose = true)
            }
        }
        return null
    }

    private fun advanceProtectedCursor(
        protectedRanges: List<SpanRange>,
        startIdx: Int,
        offset: Int,
    ): Int {
        var idx = startIdx
        while (idx < protectedRanges.size && protectedRanges[idx].end <= offset) {
            idx++
        }
        return idx
    }

    private fun overlapsProtectedRange(
        protectedRanges: List<SpanRange>,
        idx: Int,
        spanEnd: Int,
    ): Boolean = idx < protectedRanges.size && protectedRanges[idx].start < spanEnd

    private fun findBlockquoteRangeEnd(source: String, start: Int, requiredDepth: Int): Int {
        var i = start
        while (i < source.length) {
            val nl = source.indexOf('\n', i)
            if (nl == -1) return source.length
            val nextLineStart = nl + 1
            if (nextLineStart >= source.length) return source.length
            if (countBlockquoteDepth(source, nextLineStart) < requiredDepth) {
                return nl
            }
            i = nextLineStart
        }
        return source.length
    }

    private fun countBlockquoteDepth(source: String, lineStart: Int): Int {
        var i = lineStart
        var depth = 0
        while (i < source.length && source[i] != '\n') {
            when {
                source[i] == '>' -> {
                    depth++
                    i++
                }
                source[i] == ' ' || source[i] == '\t' -> i++
                else -> break
            }
        }
        return depth
    }

    private fun stripBlockquotePrefixes(formula: String, maxDepth: Int): String =
        formula.split('\n').joinToString("\n") { line ->
            var idx = 0
            var stripped = 0
            while (idx < line.length && stripped < maxDepth) {
                var j = idx
                while (j < line.length && (line[j] == ' ' || line[j] == '\t')) j++
                if (j < line.length && line[j] == '>') {
                    stripped++
                    idx = j + 1
                    if (idx < line.length && line[idx] == ' ') idx++
                } else {
                    break
                }
            }
            line.substring(idx)
        }

    private fun hasTrailingNonWhitespaceOnLine(source: String, start: Int): Boolean {
        var i = start
        while (i < source.length && source[i] != '\n') {
            if (!source[i].isWhitespace()) return true
            i++
        }
        return false
    }

    private fun hasNewlineBetween(source: String, start: Int, end: Int): Boolean {
        val nl = source.indexOf('\n', start)
        return nl != -1 && nl < end
    }

    private fun isEscaped(source: String, offset: Int): Boolean {
        var backslashes = 0
        var i = offset - 1
        while (i >= 0 && source[i] == '\\') {
            backslashes++
            i--
        }
        return (backslashes and 1) == 1
    }

    private fun maskRange(
        sb: StringBuilder,
        start: Int,
        end: Int,
        markerStart: Char,
        markerBody: Char,
    ) {
        sb.setCharAt(start, markerStart)
        for (i in start + 1 until end) {
            sb.setCharAt(i, markerBody)
        }
    }

    private fun trimTrailingNewlines(text: String): String {
        var end = text.length
        while (end > 0 && text[end - 1] == '\n') end--
        return if (end == text.length) text else text.substring(0, end)
    }

    private class ScanState(
        val source: String,
        val protectedRanges: List<SpanRange>,
        val containerRanges: List<SpanRange>,
    ) {
        var offset: Int = 0
        var scanned: Int = 0
        var lineStart: Int = 0
        var lineHasText: Boolean = false
        var lineBlockquoteDepth: Int = 0
        var protectedIdx: Int = 0
        var containerIdx: Int = 0

        fun syncLineTracking() {
            val nlIdx = lastNewlineInRange(source, scanned, offset)
            if (nlIdx != -1) {
                lineStart = nlIdx + 1
                lineHasText = false
                lineBlockquoteDepth = 0
            }
            val checkFrom = maxOf(scanned, lineStart)
            if (!lineHasText) {
                for (i in checkFrom until offset) {
                    val ch = source[i]
                    when {
                        ch == '>' -> lineBlockquoteDepth++
                        !ch.isWhitespace() -> {
                            lineHasText = true
                            break
                        }
                    }
                }
            }
            scanned = offset
        }

        fun precededByBlankLineOrStart(): Boolean {
            if (lineStart <= 0) return true
            val prevLineEnd = lineStart - 1
            var i = prevLineEnd - 1
            while (i >= 0 && source[i] != '\n') {
                val ch = source[i]
                if (ch != '>' && !ch.isWhitespace()) return false
                i--
            }
            return true
        }

        fun advanceCursors() {
            while (
                protectedIdx < protectedRanges.size && protectedRanges[protectedIdx].end <= offset
            ) {
                protectedIdx++
            }
            while (
                containerIdx < containerRanges.size && containerRanges[containerIdx].end <= offset
            ) {
                containerIdx++
            }
        }

        fun protectedEndAtOffset(): Int? {
            if (protectedIdx >= protectedRanges.size) return null
            val range = protectedRanges[protectedIdx]
            return if (range.contains(offset)) range.end else null
        }

        fun hasProtectedBefore(spanEnd: Int): Boolean =
            protectedIdx < protectedRanges.size && protectedRanges[protectedIdx].start < spanEnd

        fun isInsideContainer(pos: Int): Boolean =
            containerIdx < containerRanges.size && containerRanges[containerIdx].contains(pos)
    }

    private fun lastNewlineInRange(text: String, start: Int, end: Int): Int {
        for (i in end - 1 downTo start) {
            if (text[i] == '\n') return i
        }
        return -1
    }
}
