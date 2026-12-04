package com.appevol.agentsterm.ui.markdown

import kotlin.math.abs

private const val BULLET_MIN_FENCE_LEN = 3
private const val BULLET_MAX_FENCE_INDENT = 3
private const val BULLET_MAX_ORDERED_DIGITS = 9
private const val BULLET_MAX_ATX_HASHES = 6
private const val BULLET_TAB_STOP = 4

/**
 * Rewrites leading `• ` to `- ` outside fenced code while preserving exact string length and line
 * endings (`\r\n` vs `\n`) so parser [org.commonmark.node.SourceSpan] input indices match the
 * original [markdown] string 1:1.
 *
 * Tracks CommonMark fenced-code rules (0-3 space indent, matching fence char and length, no
 * backticks in backtick-fence info strings, and container termination when leaving an enclosing
 * blockquote or list item) so full and incremental streaming parses agree.
 */
internal fun normalizeDotBullets(markdown: String): String {
    if ('•' !in markdown) return markdown
    val scanner = BulletNormalizerState(markdown)
    return scanner.normalize()
}

private class BulletNormalizerState(private val markdown: String) {
    private var out: StringBuilder? = null
    private var openFenceChar = '\u0000'
    private var openFenceLen = 0
    private var openFenceQuoteDepth = 0
    private var openFenceMinIndent = 0
    private var activeQuoteDepth = 0
    private var activeListIndent = 0
    private var prevInParagraph = false

    fun normalize(): String {
        var pos = 0
        val len = markdown.length
        while (pos < len) {
            val nlIdx = markdown.indexOf('\n', pos)
            val lineEnd = if (nlIdx == -1) len else nlIdx
            val contentEnd = trimTrailingCr(markdown, pos, lineEnd)
            processLine(pos, contentEnd)
            pos = if (nlIdx == -1) len else nlIdx + 1
        }
        return out?.toString() ?: markdown
    }

    private fun processLine(lineStart: Int, contentEnd: Int) {
        val (quoteDepth, afterQuotes) = parseQuotePrefix(markdown, lineStart, contentEnd)
        val (leadingCols, afterIndent) = measureLeadingColumns(markdown, afterQuotes, contentEnd)
        val isBlank = afterIndent >= contentEnd

        maybeCloseContainerFence(quoteDepth, leadingCols, isBlank)
        if (openFenceLen > 0) {
            handleInsideFence(afterQuotes, contentEnd)
            return
        }
        handleOutsideFence(quoteDepth, afterQuotes, leadingCols, afterIndent, contentEnd, isBlank)
    }

    private fun maybeCloseContainerFence(quoteDepth: Int, leadingCols: Int, isBlank: Boolean) {
        if (openFenceLen <= 0) return
        val leftQuote = quoteDepth < openFenceQuoteDepth
        val leftList = !isBlank && leadingCols < openFenceMinIndent
        if (!leftQuote && !leftList) return
        closeFence()
        activeListIndent = 0
        if (leftQuote) activeQuoteDepth = quoteDepth
        prevInParagraph = false
    }

    private fun handleInsideFence(afterQuotes: Int, contentEnd: Int) {
        val scanStart = advanceColumns(markdown, afterQuotes, contentEnd, openFenceMinIndent)
        if (isClosingFenceLine(markdown, scanStart, contentEnd, openFenceChar, openFenceLen)) {
            closeFence()
        }
        prevInParagraph = false
    }

    private fun handleOutsideFence(
        quoteDepth: Int,
        afterQuotes: Int,
        leadingCols: Int,
        afterIndent: Int,
        contentEnd: Int,
        isBlank: Boolean,
    ) {
        updateContainerContext(quoteDepth, leadingCols, isBlank)
        val effectiveIndent = if (leadingCols >= activeListIndent) activeListIndent else 0
        val contentStart = advanceColumns(markdown, afterQuotes, contentEnd, effectiveIndent)
        val openFence = parseOpeningFenceLine(markdown, contentStart, contentEnd)
        if (openFence != 0) {
            openFenceChar = if (openFence > 0) '`' else '~'
            openFenceLen = abs(openFence)
            openFenceQuoteDepth = quoteDepth
            openFenceMinIndent = effectiveIndent
            prevInParagraph = false
            return
        }
        val bulletIdx = skipLeadingIndent(markdown, afterQuotes, contentEnd)
        if (isDotBullet(markdown, bulletIdx, contentEnd)) {
            val builder = out ?: StringBuilder(markdown).also { out = it }
            builder.setCharAt(bulletIdx, '-')
        }
        val markerIndent = parseListMarkerContentIndent(markdown, afterQuotes, contentEnd)
        if (markerIndent > 0) {
            activeListIndent = markerIndent
            prevInParagraph = !isBlank
        } else {
            prevInParagraph = !isBlank && !isAtxHeadingLine(markdown, afterIndent, contentEnd)
        }
    }

    private fun updateContainerContext(quoteDepth: Int, leadingCols: Int, isBlank: Boolean) {
        if (quoteDepth != activeQuoteDepth) {
            activeQuoteDepth = quoteDepth
            activeListIndent = 0
            prevInParagraph = false
        } else if (!isBlank && leadingCols < activeListIndent && !prevInParagraph) {
            activeListIndent = 0
        }
    }

    private fun closeFence() {
        openFenceChar = '\u0000'
        openFenceLen = 0
        openFenceQuoteDepth = 0
        openFenceMinIndent = 0
    }
}

private fun trimTrailingCr(text: String, start: Int, end: Int): Int =
    if (end > start && text[end - 1] == '\r') end - 1 else end

private fun skipLeadingIndent(text: String, start: Int, end: Int): Int {
    var i = start
    while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
    return i
}

private fun isDotBullet(text: String, start: Int, end: Int): Boolean =
    start + 1 < end && text[start] == '•' && text[start + 1] == ' '

private fun parseQuotePrefix(text: String, start: Int, end: Int): Pair<Int, Int> {
    var depth = 0
    var i = start
    while (i < end) {
        val markerPos = skipUpToThreeSpaces(text, i, end)
        if (markerPos >= end || text[markerPos] != '>') break
        depth++
        val afterMarker = markerPos + 1
        i = if (afterMarker < end && text[afterMarker] == ' ') afterMarker + 1 else afterMarker
    }
    return depth to i
}

private fun skipUpToThreeSpaces(text: String, start: Int, end: Int): Int {
    var p = start
    var spaces = 0
    while (p < end && text[p] == ' ' && spaces < BULLET_MAX_FENCE_INDENT) {
        p++
        spaces++
    }
    return p
}

private fun measureLeadingColumns(text: String, start: Int, end: Int): Pair<Int, Int> {
    var cols = 0
    var i = start
    while (i < end) {
        when (text[i]) {
            ' ' -> cols++
            '\t' -> cols += BULLET_TAB_STOP - (cols % BULLET_TAB_STOP)
            else -> return cols to i
        }
        i++
    }
    return cols to i
}

private fun advanceColumns(text: String, start: Int, end: Int, targetCols: Int): Int {
    if (targetCols <= 0) return start
    var cols = 0
    var i = start
    while (i < end && cols < targetCols) {
        when (text[i]) {
            ' ' -> cols++
            '\t' -> cols += BULLET_TAB_STOP - (cols % BULLET_TAB_STOP)
            else -> break
        }
        i++
    }
    return i
}

private fun parseOpeningFenceLine(text: String, start: Int, end: Int): Int {
    val i = skipUpToThreeSpaces(text, start, end)
    if (i >= end) return 0
    val ch = text[i]
    if (ch != '`' && ch != '~') return 0
    var p = i
    while (p < end && text[p] == ch) p++
    val fenceLen = p - i
    if (fenceLen < BULLET_MIN_FENCE_LEN) return 0
    if (ch == '`') {
        for (k in p until end) {
            if (text[k] == '`') return 0
        }
        return fenceLen
    }
    return -fenceLen
}

private fun isClosingFenceLine(
    text: String,
    start: Int,
    end: Int,
    fenceChar: Char,
    openingLen: Int,
): Boolean {
    val i = skipUpToThreeSpaces(text, start, end)
    if (i >= end || text[i] != fenceChar) return false
    var p = i
    while (p < end && text[p] == fenceChar) p++
    if (p - i < openingLen) return false
    while (p < end) {
        if (text[p] != ' ' && text[p] != '\t') return false
        p++
    }
    return true
}

private fun parseListMarkerContentIndent(text: String, start: Int, end: Int): Int {
    val i = skipUpToThreeSpaces(text, start, end)
    if (i >= end) return 0
    val spaces = i - start
    val markerEnd = matchListMarkerEnd(text, i, end)
    if (markerEnd <= i) return 0
    val markerCols = spaces + (markerEnd - i)
    if (markerEnd >= end) return markerCols + 1
    if (text[markerEnd] != ' ' && text[markerEnd] != '\t') return 0
    return markerCols + measureListPaddingCols(text, markerEnd, end, markerCols)
}

private fun isBulletMarkerChar(ch: Char): Boolean =
    when (ch) {
        '-',
        '*',
        '+',
        '•' -> true

        else -> false
    }

private fun matchListMarkerEnd(text: String, start: Int, end: Int): Int {
    val ch = text[start]
    if (isBulletMarkerChar(ch)) return start + 1
    if (ch !in '0'..'9') return start
    var d = start
    while (d < end && text[d] in '0'..'9' && d - start < BULLET_MAX_ORDERED_DIGITS) d++
    return if (d < end && (text[d] == '.' || text[d] == ')')) d + 1 else start
}

private fun measureListPaddingCols(text: String, start: Int, end: Int, baseCols: Int): Int {
    var i = start
    var padCols = 0
    while (i < end && (text[i] == ' ' || text[i] == '\t')) {
        padCols +=
            if (text[i] == '\t') BULLET_TAB_STOP - ((baseCols + padCols) % BULLET_TAB_STOP) else 1
        i++
    }
    return if (i >= end || padCols > BULLET_TAB_STOP) 1 else padCols
}

private fun isAtxHeadingLine(text: String, start: Int, end: Int): Boolean {
    if (start >= end || text[start] != '#') return false
    var i = start
    while (i < end && text[i] == '#' && i - start < BULLET_MAX_ATX_HASHES) i++
    return i == end || text[i] == ' ' || text[i] == '\t'
}
