package com.appevol.agentsterm.terminal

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
            val matches = ArrayList<TerminalLinkMatch>()
            var rowIdx = 0
            while (rowIdx < grid.size) {
                var endRow = rowIdx
                while (
                    endRow + 1 < grid.size &&
                        (grid[endRow].isWrapped || grid[endRow + 1].isWrapContinuation)
                ) {
                    endRow++
                }
                collectLogicalLineMatches(grid, rowIdx, endRow, matches)
                rowIdx = endRow + 1
            }
            matches
        }

    fun findLinkAt(links: List<TerminalLinkMatch>, col: Int, row: Int): TerminalLinkMatch? =
        links.firstOrNull { match ->
            match.spans.any { span -> span.row == row && col in span.startCol..span.endCol }
        }

    fun extractUrlAtCharOffset(lineText: String, charOffset: Int): String? {
        if (lineText.isEmpty() || charOffset !in lineText.indices) return null
        for (rawMatch in urlCandidateRegex.findAll(lineText)) {
            val endExclusive = trimUrlEnd(lineText, rawMatch.range.first, rawMatch.range.last + 1)
            if (charOffset in rawMatch.range.first until endExclusive) {
                val url = lineText.substring(rawMatch.range.first, endExclusive)
                return url.takeIf(::isSafeTerminalLinkUrl)
            }
        }
        return null
    }

    private class LogicalLineBuffer(
        val text: String,
        val charRows: IntArrayList,
        val charCols: IntArrayList,
        val charEndCols: IntArrayList,
    )

    private fun buildLogicalLine(
        grid: List<TerminalRow>,
        startRow: Int,
        endRow: Int,
    ): LogicalLineBuffer {
        val builder = StringBuilder()
        val charRows = IntArrayList()
        val charCols = IntArrayList()
        val charEndCols = IntArrayList()
        for (r in startRow..endRow) {
            appendRowCells(grid[r].cells, r, builder, charRows, charCols, charEndCols)
        }
        return LogicalLineBuffer(builder.toString(), charRows, charCols, charEndCols)
    }

    private fun appendRowCells(
        cells: List<TerminalCell>,
        rowIdx: Int,
        builder: StringBuilder,
        charRows: IntArrayList,
        charCols: IntArrayList,
        charEndCols: IntArrayList,
    ) {
        for (c in cells.indices) {
            val cell = cells[c]
            if (
                cell.wide == GhosttyCellWide.SPACER_TAIL || cell.wide == GhosttyCellWide.SPACER_HEAD
            ) {
                continue
            }
            val text = if (cell.text.isEmpty()) " " else cell.text
            val cellEndCol =
                if (cell.wide == GhosttyCellWide.WIDE && c + 1 < cells.size) c + 1 else c
            builder.append(text)
            repeat(text.length) {
                charRows.add(rowIdx)
                charCols.add(c)
                charEndCols.add(cellEndCol)
            }
        }
    }

    private fun collectLogicalLineMatches(
        grid: List<TerminalRow>,
        startRow: Int,
        endRow: Int,
        out: MutableList<TerminalLinkMatch>,
    ) {
        val logical = buildLogicalLine(grid, startRow, endRow)
        val line = logical.text
        if (line.isEmpty() || !line.contains("://")) return

        for (rawMatch in urlCandidateRegex.findAll(line)) {
            val matchStart = rawMatch.range.first
            val matchEndExclusive = trimUrlEnd(line, matchStart, rawMatch.range.last + 1)
            val url =
                if (matchEndExclusive > matchStart) line.substring(matchStart, matchEndExclusive)
                else ""
            if (!isSafeTerminalLinkUrl(url)) continue
            val spans = buildRowSpans(url, matchStart, matchEndExclusive, logical)
            if (spans.isNotEmpty()) {
                out.add(TerminalLinkMatch(url = url, spans = spans))
            }
        }
    }

    private fun buildRowSpans(
        url: String,
        startIdx: Int,
        endExclusive: Int,
        logical: LogicalLineBuffer,
    ): List<TerminalLinkSpan> {
        val spans = ArrayList<TerminalLinkSpan>()
        var curRow = logical.charRows[startIdx]
        var curStartCol = logical.charCols[startIdx]
        var curEndCol = logical.charEndCols[startIdx]

        for (i in (startIdx + 1) until endExclusive) {
            val r = logical.charRows[i]
            val c = logical.charCols[i]
            val ec = logical.charEndCols[i]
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

    private fun trimUrlEnd(text: String, start: Int, initialEndExclusive: Int): Int {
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

    private fun isUnbalancedCloser(text: String, start: Int, end: Int, ch: Char): Boolean {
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

        fun add(value: Int) {
            if (size == data.size) {
                data = data.copyOf(data.size * 2)
            }
            data[size++] = value
        }

        operator fun get(index: Int): Int = data[index]
    }
}
