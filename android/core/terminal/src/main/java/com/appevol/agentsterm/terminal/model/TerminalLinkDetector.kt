package com.appevol.agentsterm.terminal.model

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace

/** A single viewport row segment belonging to a detected clickable URL. */
@Immutable
data class TerminalLinkSpan(
    val row: Int,
    val startCol: Int,
    val endCol: Int,
    val url: String,
)

/** A detected clickable URL in the terminal viewport, possibly spanning multiple wrapped rows. */
@Immutable
data class TerminalLinkMatch(
    val url: String,
    val spans: List<TerminalLinkSpan>,
)

/**
 * Detects clickable `http://` and `https://` URLs across soft-wrapped terminal rows and maps each
 * match back to its viewport cell spans.
 */
object TerminalLinkDetector {
    private val urlCandidateRegex =
        Regex("""https?://[^\s\u0000-\u001F\u007F<>"'`\u2500-\u259F]+""", RegexOption.IGNORE_CASE)

    private val trailingTrimChars = setOf('.', ',', ';', ':', '!', '?', '\'', '"', '`')

    fun isSafeTerminalLinkUrl(url: String): Boolean {
        val trimmed = url.trim()
        val schemeEnd =
            when {
                trimmed.startsWith("https://", ignoreCase = true) -> "https://".length
                trimmed.startsWith("http://", ignoreCase = true) -> "http://".length
                else -> return false
            }
        if (trimmed.length <= schemeEnd) return false
        val rest = trimmed.substring(schemeEnd)
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty()) return false
        return trimmed.none { it.isWhitespace() || it.isISOControl() }
    }

    fun detectLinks(frame: TerminalFrame): List<TerminalLinkMatch> =
        appTrace(AppTrace.TERMINAL_LINK_DETECT) {
            val grid = frame.grid
            if (grid.isEmpty()) return@appTrace emptyList()
            var matches: ArrayList<TerminalLinkMatch>? = null
            var scratch: LogicalLineScratch? = null
            var rowIdx = 0
            while (rowIdx < grid.size) {
                var endRow = rowIdx
                while (
                    endRow + 1 < grid.size &&
                        (grid[endRow].isWrapped || grid[endRow + 1].isWrapContinuation)
                ) {
                    endRow++
                }
                if (containsSchemeDelimiter(grid, rowIdx, endRow)) {
                    val buf = scratch ?: LogicalLineScratch().also { scratch = it }
                    val out = matches ?: ArrayList<TerminalLinkMatch>().also { matches = it }
                    collectLogicalLineMatches(grid, rowIdx, endRow, buf, out)
                }
                rowIdx = endRow + 1
            }
            matches ?: emptyList()
        }

    fun findLinkAt(links: List<TerminalLinkMatch>, col: Int, row: Int): TerminalLinkMatch? =
        links.firstOrNull { match ->
            match.spans.any { span -> span.row == row && col in span.startCol..span.endCol }
        }

    fun extractUrlAtCharOffset(lineText: String, charOffset: Int): String? {
        if (lineText.isEmpty() || charOffset !in lineText.indices || !lineText.contains("://")) {
            return null
        }
        for (rawMatch in urlCandidateRegex.findAll(lineText)) {
            val endExclusive = trimUrlEnd(lineText, rawMatch.range.first, rawMatch.range.last + 1)
            if (charOffset in rawMatch.range.first until endExclusive) {
                val url = lineText.substring(rawMatch.range.first, endExclusive)
                return url.takeIf(::isSafeTerminalLinkUrl)
            }
        }
        return null
    }

    /**
     * Returns `true` when the soft-wrapped logical line spanning [row] extends beyond the visible
     * viewport (above row 0 or below the last row), meaning full URL resolution needs native
     * scrollback inspection.
     */
    fun logicalLineWrapsOffscreen(grid: List<TerminalRow>, row: Int): Boolean {
        if (row !in grid.indices) return false
        var startRow = row
        while (
            startRow > 0 && (grid[startRow - 1].isWrapped || grid[startRow].isWrapContinuation)
        ) {
            startRow--
        }
        if (startRow == 0 && grid[0].isWrapContinuation) return true

        var endRow = row
        while (
            endRow + 1 < grid.size &&
                (grid[endRow].isWrapped || grid[endRow + 1].isWrapContinuation)
        ) {
            endRow++
        }
        return endRow == grid.lastIndex && grid[endRow].isWrapped
    }

    private class LogicalLineScratch {
        val builder = StringBuilder(128)
        val charRows = IntArrayList(128)
        val charCols = IntArrayList(128)
        val charEndCols = IntArrayList(128)

        fun reset() {
            builder.setLength(0)
            charRows.clear()
            charCols.clear()
            charEndCols.clear()
        }
    }

    /**
     * Zero-allocation fast-path checking whether any cell sequence across `startRow..endRow`
     * contains `"://"`. Rejects >99% of terminal rows before allocating or populating coordinate
     * arrays.
     */
    private fun containsSchemeDelimiter(
        grid: List<TerminalRow>,
        startRow: Int,
        endRow: Int,
    ): Boolean {
        var anyColon = false
        var anySlash = false
        for (r in startRow..endRow) {
            val row = grid[r]
            if (row.hasColon) anyColon = true
            if (row.hasSlash) anySlash = true
        }
        if (!anyColon || !anySlash) return false

        var state = 0
        for (r in startRow..endRow) {
            state = scanRowForSchemeDelimiter(grid[r], state)
            if (state == SCHEME_MATCHED) return true
        }
        return false
    }

    private fun scanRowForSchemeDelimiter(row: TerminalRow, initialState: Int): Int {
        var state = initialState
        val count = row.cellCount
        val ascii = row.asciiChars
        val complex = row.complexTexts
        for (c in 0 until count) {
            val wide = row.wideAt(c)
            if (wide == GhosttyCellWide.SPACER_TAIL || wide == GhosttyCellWide.SPACER_HEAD) {
                continue
            }
            val ch = ascii[c]
            state =
                when (ch) {
                    TerminalRow.ASCII_EMPTY -> 0
                    TerminalRow.ASCII_COMPLEX -> advanceSchemeState(complex?.get(c), state)
                    else -> advanceSchemeChar(ch, state)
                }
            if (state == SCHEME_MATCHED) return SCHEME_MATCHED
        }
        return state
    }

    private fun advanceSchemeState(text: String?, initialState: Int): Int {
        if (text.isNullOrEmpty()) return 0
        var state = initialState
        for (i in 0 until text.length) {
            state = advanceSchemeChar(text[i], state)
            if (state == SCHEME_MATCHED) return SCHEME_MATCHED
        }
        return state
    }

    private fun advanceSchemeChar(ch: Char, state: Int): Int =
        when (ch) {
            ':' -> 1
            '/' ->
                when (state) {
                    1 -> 2
                    2 -> SCHEME_MATCHED
                    else -> 0
                }
            else -> 0
        }

    private fun buildLogicalLine(
        grid: List<TerminalRow>,
        startRow: Int,
        endRow: Int,
        scratch: LogicalLineScratch,
    ) {
        scratch.reset()
        for (r in startRow..endRow) {
            appendRowCells(grid[r], r, scratch)
        }
    }

    private fun appendRowCells(
        row: TerminalRow,
        rowIdx: Int,
        scratch: LogicalLineScratch,
    ) {
        val count = row.cellCount
        val ascii = row.asciiChars
        val complex = row.complexTexts
        val builder = scratch.builder
        val charRows = scratch.charRows
        val charCols = scratch.charCols
        val charEndCols = scratch.charEndCols

        for (c in 0 until count) {
            val wide = row.wideAt(c)
            if (wide == GhosttyCellWide.SPACER_TAIL || wide == GhosttyCellWide.SPACER_HEAD) {
                continue
            }
            val cellEndCol = if (wide == GhosttyCellWide.WIDE && c + 1 < count) c + 1 else c
            val ch = ascii[c]
            if (ch == TerminalRow.ASCII_EMPTY) {
                builder.append(' ')
                charRows.add(rowIdx)
                charCols.add(c)
                charEndCols.add(cellEndCol)
            } else if (ch != TerminalRow.ASCII_COMPLEX) {
                builder.append(ch)
                charRows.add(rowIdx)
                charCols.add(c)
                charEndCols.add(cellEndCol)
            } else {
                val text = complex?.get(c).orEmpty().ifEmpty { " " }
                builder.append(text)
                repeat(text.length) {
                    charRows.add(rowIdx)
                    charCols.add(c)
                    charEndCols.add(cellEndCol)
                }
            }
        }
    }

    private fun collectLogicalLineMatches(
        grid: List<TerminalRow>,
        startRow: Int,
        endRow: Int,
        scratch: LogicalLineScratch,
        out: MutableList<TerminalLinkMatch>,
    ) {
        buildLogicalLine(grid, startRow, endRow, scratch)
        val line = scratch.builder
        if (line.isEmpty()) return

        for (rawMatch in urlCandidateRegex.findAll(line)) {
            val matchStart = rawMatch.range.first
            val matchEndExclusive = trimUrlEnd(line, matchStart, rawMatch.range.last + 1)
            val url =
                if (matchEndExclusive > matchStart) line.substring(matchStart, matchEndExclusive)
                else ""
            if (!isSafeTerminalLinkUrl(url)) continue
            val spans = buildRowSpans(url, matchStart, matchEndExclusive, scratch)
            if (spans.isNotEmpty()) {
                out.add(TerminalLinkMatch(url = url, spans = spans))
            }
        }
    }

    private fun buildRowSpans(
        url: String,
        startIdx: Int,
        endExclusive: Int,
        scratch: LogicalLineScratch,
    ): List<TerminalLinkSpan> {
        val spans = ArrayList<TerminalLinkSpan>()
        var curRow = scratch.charRows[startIdx]
        var curStartCol = scratch.charCols[startIdx]
        var curEndCol = scratch.charEndCols[startIdx]

        for (i in (startIdx + 1) until endExclusive) {
            val r = scratch.charRows[i]
            val c = scratch.charCols[i]
            val ec = scratch.charEndCols[i]
            if (r == curRow) {
                if (c < curStartCol) curStartCol = c
                if (ec > curEndCol) curEndCol = ec
            } else {
                spans.add(TerminalLinkSpan(curRow, curStartCol, curEndCol, url))
                curRow = r
                curStartCol = c
                curEndCol = ec
            }
        }
        spans.add(TerminalLinkSpan(curRow, curStartCol, curEndCol, url))
        return spans
    }

    private fun trimUrlEnd(text: CharSequence, start: Int, initialEndExclusive: Int): Int {
        var end = initialEndExclusive
        while (end > start) {
            val ch = text[end - 1]
            if (ch in trailingTrimChars) {
                end--
            } else if (isUnbalancedCloser(text, start, end, ch)) {
                end--
            } else {
                break
            }
        }
        return end
    }

    private fun isUnbalancedCloser(text: CharSequence, start: Int, end: Int, ch: Char): Boolean {
        val opener =
            when (ch) {
                ')' -> '('
                ']' -> '['
                '}' -> '{'
                else -> return false
            }
        var opens = 0
        var closes = 0
        for (i in start until end) {
            when (text[i]) {
                opener -> opens++
                ch -> closes++
            }
        }
        return closes > opens
    }

    private class IntArrayList(initialCapacity: Int = 128) {
        private var data = IntArray(initialCapacity)
        private var size = 0

        fun clear() {
            size = 0
        }

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        operator fun get(index: Int): Int = data[index]
    }

    private const val SCHEME_MATCHED = 3
}
