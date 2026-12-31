package com.appevol.agentsterm.terminal.model

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace

@Immutable
data class TerminalCell(
    val text: String,
    val fgArgb: Int,
    /** `0` means default terminal background (no explicit cell background fill). */
    val bgArgb: Int,
    val styleFlags: Int,
    val wide: Int,
    val hasHyperlink: Boolean = false,
) {
    val isBold: Boolean
        get() = (styleFlags and GhosttyStyleFlags.BOLD) != 0

    val isItalic: Boolean
        get() = (styleFlags and GhosttyStyleFlags.ITALIC) != 0

    val isFaint: Boolean
        get() = (styleFlags and GhosttyStyleFlags.FAINT) != 0

    val isInvisible: Boolean
        get() = (styleFlags and GhosttyStyleFlags.INVISIBLE) != 0

    val isStrikethrough: Boolean
        get() = (styleFlags and GhosttyStyleFlags.STRIKETHROUGH) != 0

    val isOverline: Boolean
        get() = (styleFlags and GhosttyStyleFlags.OVERLINE) != 0

    val hasUnderline: Boolean
        get() = GhosttyStyleFlags.underlineStyle(styleFlags) != 0
}

/**
 * Structure-of-Arrays representation of one terminal viewport row.
 *
 * Keeps pure-ASCII rows down to 5 primitive arrays and zero per-cell heap objects, while still
 * exposing a lightweight [cells] view and [cellAt] helper for tests and callers.
 */
@Immutable
class TerminalRow(
    val cellCount: Int,
    val fgArgb: IntArray,
    val bgArgb: IntArray,
    val styleFlags: ShortArray,
    val wideAndFlags: ByteArray,
    val asciiChars: CharArray,
    val complexTexts: Array<String?>?,
    val isWrapped: Boolean = false,
    val isWrapContinuation: Boolean = false,
    val hasColon: Boolean = false,
    val hasSlash: Boolean = false,
) {
    constructor(
        cells: List<TerminalCell>,
        isWrapped: Boolean = false,
        isWrapContinuation: Boolean = false,
    ) : this(
        packed = packCells(cells),
        isWrapped = isWrapped,
        isWrapContinuation = isWrapContinuation,
    )

    private constructor(
        packed: PackedRowArrays,
        isWrapped: Boolean,
        isWrapContinuation: Boolean,
    ) : this(
        cellCount = packed.cellCount,
        fgArgb = packed.fgArgb,
        bgArgb = packed.bgArgb,
        styleFlags = packed.styleFlags,
        wideAndFlags = packed.wideAndFlags,
        asciiChars = packed.asciiChars,
        complexTexts = packed.complexTexts,
        isWrapped = isWrapped,
        isWrapContinuation = isWrapContinuation,
        hasColon = packed.hasColon,
        hasSlash = packed.hasSlash,
    )

    /** Lightweight list view backed directly by the SoA arrays (mainly for tests/diagnostics). */
    val cells: List<TerminalCell>
        get() =
            if (cellCount == 0) {
                emptyList()
            } else {
                object : AbstractList<TerminalCell>() {
                    override val size: Int
                        get() = cellCount

                    override fun get(index: Int): TerminalCell {
                        if (index !in 0 until cellCount) {
                            throw IndexOutOfBoundsException("Index $index out of bounds $cellCount")
                        }
                        return cellAt(index)
                    }
                }
            }

    fun fgAt(col: Int): Int = fgArgb[col]

    fun bgAt(col: Int): Int = bgArgb[col]

    fun styleFlagsAt(col: Int): Int = styleFlags[col].toInt() and 0xFFFF

    fun wideAt(col: Int): Int = wideAndFlags[col].toInt() and WIDE_MASK

    fun hasHyperlinkAt(col: Int): Boolean = (wideAndFlags[col].toInt() and HYPERLINK_BIT) != 0

    fun asciiCharAt(col: Int): Char = asciiChars[col]

    fun complexTextAt(col: Int): String? = complexTexts?.get(col)

    fun textAt(col: Int): String {
        val ch = asciiChars[col]
        return when {
            ch == ASCII_EMPTY -> ""
            ch == ASCII_COMPLEX -> complexTexts?.get(col).orEmpty()
            ch.code < ASCII_STRINGS.size -> ASCII_STRINGS[ch.code]
            else -> ch.toString()
        }
    }

    fun cellAt(col: Int): TerminalCell =
        TerminalCell(
            text = textAt(col),
            fgArgb = fgArgb[col],
            bgArgb = bgArgb[col],
            styleFlags = styleFlagsAt(col),
            wide = wideAt(col),
            hasHyperlink = hasHyperlinkAt(col),
        )

    /** Returns `true` when [toPlainText] for this row would be empty. */
    fun isPlainTextBlank(): Boolean {
        for (c in 0 until cellCount) {
            val wide = wideAt(c)
            if (wide == GhosttyCellWide.SPACER_TAIL || wide == GhosttyCellWide.SPACER_HEAD) {
                continue
            }
            val ch = asciiChars[c]
            if (ch == ASCII_EMPTY) continue
            if (ch == ASCII_COMPLEX) {
                val text = complexTexts?.get(c)
                if (!text.isNullOrBlank()) return false
            } else if (!ch.isWhitespace()) {
                return false
            }
        }
        return true
    }

    private fun findLastNonTrailingBlankIndex(): Int {
        val ascii = asciiChars
        var idx = cellCount - 1
        while (idx >= 0 && (ascii[idx] == ASCII_EMPTY || ascii[idx] == ' ')) {
            idx--
        }
        return idx
    }

    private fun isSpacerCell(col: Int): Boolean {
        val wide = wideAndFlags[col].toInt() and WIDE_MASK
        return wide == GhosttyCellWide.SPACER_TAIL || wide == GhosttyCellWide.SPACER_HEAD
    }

    /** Appends this row's plain text (trailing whitespace trimmed) directly into [sb]. */
    fun appendPlainTextTo(sb: StringBuilder) {
        if (cellCount == 0) return
        val lastNonEmpty = findLastNonTrailingBlankIndex()
        if (lastNonEmpty < 0) return
        val ascii = asciiChars
        val rowStart = sb.length
        for (c in 0..lastNonEmpty) {
            if (isSpacerCell(c)) continue
            when (val ch = ascii[c]) {
                ASCII_EMPTY -> sb.append(' ')
                ASCII_COMPLEX -> {
                    val text = complexTexts?.get(c)
                    if (text.isNullOrEmpty()) sb.append(' ') else sb.append(text)
                }
                else -> sb.append(ch)
            }
        }
        var end = sb.length
        while (end > rowStart && sb[end - 1].isWhitespace()) {
            end--
        }
        sb.setLength(end)
    }

    /**
     * Plain-text rendering of this row (trailing spaces trimmed), useful for
     * copy/accessibility/tests.
     */
    fun toPlainText(): String {
        if (cellCount == 0) return ""
        val sb = StringBuilder(cellCount)
        appendPlainTextTo(sb)
        return sb.toString()
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TerminalRow) return false
        return cellCount == other.cellCount &&
            isWrapped == other.isWrapped &&
            isWrapContinuation == other.isWrapContinuation &&
            fgArgb.contentEquals(other.fgArgb) &&
            bgArgb.contentEquals(other.bgArgb) &&
            styleFlags.contentEquals(other.styleFlags) &&
            wideAndFlags.contentEquals(other.wideAndFlags) &&
            asciiChars.contentEquals(other.asciiChars) &&
            complexTexts.contentEquals(other.complexTexts)
    }

    override fun hashCode(): Int {
        var result = cellCount
        result = 31 * result + isWrapped.hashCode()
        result = 31 * result + isWrapContinuation.hashCode()
        result = 31 * result + fgArgb.contentHashCode()
        result = 31 * result + bgArgb.contentHashCode()
        result = 31 * result + styleFlags.contentHashCode()
        result = 31 * result + wideAndFlags.contentHashCode()
        result = 31 * result + asciiChars.contentHashCode()
        result = 31 * result + (complexTexts?.contentHashCode() ?: 0)
        return result
    }

    companion object {
        const val ASCII_EMPTY: Char = '\u0000'
        const val ASCII_COMPLEX: Char = '\uFFFF'
        const val WIDE_MASK: Int = 0x03
        const val HYPERLINK_BIT: Int = 0x80

        private val EMPTY_INT_ARRAY = IntArray(0)
        private val EMPTY_SHORT_ARRAY = ShortArray(0)
        private val EMPTY_BYTE_ARRAY = ByteArray(0)
        private val EMPTY_CHAR_ARRAY = CharArray(0)

        /** Interned 1-char ASCII strings so [textAt]/[cellAt] never allocate for ASCII cells. */
        private val ASCII_STRINGS: Array<String> = Array(128) { i -> i.toChar().toString() }

        val EMPTY =
            TerminalRow(
                cellCount = 0,
                fgArgb = EMPTY_INT_ARRAY,
                bgArgb = EMPTY_INT_ARRAY,
                styleFlags = EMPTY_SHORT_ARRAY,
                wideAndFlags = EMPTY_BYTE_ARRAY,
                asciiChars = EMPTY_CHAR_ARRAY,
                complexTexts = null,
            )

        private class PackedRowArrays(
            val cellCount: Int,
            val fgArgb: IntArray,
            val bgArgb: IntArray,
            val styleFlags: ShortArray,
            val wideAndFlags: ByteArray,
            val asciiChars: CharArray,
            val complexTexts: Array<String?>?,
            val hasColon: Boolean,
            val hasSlash: Boolean,
        )

        private fun packCells(cells: List<TerminalCell>): PackedRowArrays {
            val count = cells.size
            if (count == 0) {
                return PackedRowArrays(
                    cellCount = 0,
                    fgArgb = EMPTY_INT_ARRAY,
                    bgArgb = EMPTY_INT_ARRAY,
                    styleFlags = EMPTY_SHORT_ARRAY,
                    wideAndFlags = EMPTY_BYTE_ARRAY,
                    asciiChars = EMPTY_CHAR_ARRAY,
                    complexTexts = null,
                    hasColon = false,
                    hasSlash = false,
                )
            }
            val fg = IntArray(count)
            val bg = IntArray(count)
            val style = ShortArray(count)
            val wideFlags = ByteArray(count)
            val ascii = CharArray(count)
            var complex: Array<String?>? = null
            var hasColon = false
            var hasSlash = false
            for (i in 0 until count) {
                val cell = cells[i]
                fg[i] = cell.fgArgb
                bg[i] = cell.bgArgb
                style[i] = cell.styleFlags.toShort()
                wideFlags[i] =
                    ((cell.wide and WIDE_MASK) or (if (cell.hasHyperlink) HYPERLINK_BIT else 0))
                        .toByte()
                val text = cell.text
                if (text.isEmpty()) {
                    ascii[i] = ASCII_EMPTY
                } else if (text.length == 1 && text[0].code in 1..127) {
                    val ch = text[0]
                    ascii[i] = ch
                    if (ch == ':') hasColon = true else if (ch == '/') hasSlash = true
                } else {
                    if (complex == null) complex = arrayOfNulls(count)
                    complex[i] = text
                    ascii[i] = ASCII_COMPLEX
                    if (!hasColon && text.indexOf(':') >= 0) hasColon = true
                    if (!hasSlash && text.indexOf('/') >= 0) hasSlash = true
                }
            }
            return PackedRowArrays(
                cellCount = count,
                fgArgb = fg,
                bgArgb = bg,
                styleFlags = style,
                wideAndFlags = wideFlags,
                asciiChars = ascii,
                complexTexts = complex,
                hasColon = hasColon,
                hasSlash = hasSlash,
            )
        }
    }
}

@Immutable
data class TerminalCursor(
    val visible: Boolean,
    val inViewport: Boolean,
    val x: Int,
    val y: Int,
    val style: Int,
    val blinking: Boolean,
    val passwordInput: Boolean,
    val wideTail: Boolean,
)

@Immutable
data class TerminalScrollbar(
    val total: Int,
    val offset: Int,
    val len: Int,
) {
    val scrollbackRows: Int
        get() = (total - len).coerceAtLeast(0)

    val isAtBottom: Boolean
        get() = offset + len >= total
}

@Immutable
data class TerminalCellPoint(
    val col: Int,
    val row: Int,
)

@Immutable
data class TerminalSelection(
    val startHandle: TerminalCellPoint?,
    val endHandle: TerminalCellPoint?,
    val rowBounds: List<IntRange?>,
) {
    fun boundsForRow(row: Int): IntRange? = rowBounds.getOrNull(row)
}

@Immutable
data class TerminalFrame(
    val cols: Int,
    val rows: Int,
    val defaultFgArgb: Int,
    val defaultBgArgb: Int,
    val cursorArgb: Int,
    val cursor: TerminalCursor,
    val isAlternateScreen: Boolean,
    val bellRung: Boolean,
    val title: String?,
    val scrollbar: TerminalScrollbar,
    val grid: List<TerminalRow>,
    val revision: Long,
    val selection: TerminalSelection? = null,
    val detectedLinks: List<TerminalLinkMatch>? = null,
) {
    /**
     * Plain text of the visible viewport rows joined by newlines (trailing blank lines trimmed).
     */
    fun toPlainText(): String =
        appTrace(AppTrace.TERMINAL_PLAIN_TEXT) {
            var lastNonBlank = grid.lastIndex
            while (lastNonBlank >= 0 && grid[lastNonBlank].isPlainTextBlank()) {
                lastNonBlank--
            }
            if (lastNonBlank < 0) return@appTrace ""
            val sb = StringBuilder((lastNonBlank + 1) * (cols.coerceAtLeast(1) + 1))
            for (r in 0..lastNonBlank) {
                if (r > 0) sb.append('\n')
                grid[r].appendPlainTextTo(sb)
            }
            sb.toString()
        }
}

/** Terminal color palette passed to Ghostty so the PTY canvas harmonizes with AgentsTerm themes. */
@Immutable
data class TerminalThemePalette(
    val foregroundRgb: Int,
    val backgroundRgb: Int,
    val cursorRgb: Int,
    val ansi16Rgb: IntArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TerminalThemePalette) return false
        return foregroundRgb == other.foregroundRgb &&
            backgroundRgb == other.backgroundRgb &&
            cursorRgb == other.cursorRgb &&
            ansi16Rgb.contentEquals(other.ansi16Rgb)
    }

    override fun hashCode(): Int {
        var result = foregroundRgb
        result = 31 * result + backgroundRgb
        result = 31 * result + cursorRgb
        result = 31 * result + ansi16Rgb.contentHashCode()
        return result
    }

    companion object {
        val Dark =
            TerminalThemePalette(
                foregroundRgb = 0xE6EDF3,
                backgroundRgb = 0x0D1117,
                cursorRgb = 0x58A6FF,
                ansi16Rgb =
                    intArrayOf(
                        0x484F58,
                        0xFF7B72,
                        0x3FB950,
                        0xD29922,
                        0x58A6FF,
                        0xBC8CFF,
                        0x39C5CF,
                        0xB1BAC4,
                        0x6E7681,
                        0xFFA198,
                        0x56D364,
                        0xE3B341,
                        0x79C0FF,
                        0xD2A8FF,
                        0x56D4DD,
                        0xF0F6FC,
                    ),
            )

        val Light =
            TerminalThemePalette(
                foregroundRgb = 0x1F2328,
                backgroundRgb = 0xFFFFFF,
                cursorRgb = 0x0969DA,
                ansi16Rgb =
                    intArrayOf(
                        0x24292F,
                        0xCF222E,
                        0x116329,
                        0x9A6700,
                        0x0969DA,
                        0x8250DF,
                        0x1B7C83,
                        0x6E7781,
                        0x57606A,
                        0xA40E26,
                        0x1A7F37,
                        0xBF8700,
                        0x218BFF,
                        0xA475F9,
                        0x3192AA,
                        0x8C959F,
                    ),
            )

        /**
         * Green phosphor for the 90s Hacking app theme. The ANSI colors lean green but keep their
         * hues, so diffs, errors and prompts that rely on color still read.
         */
        val Hacking90s =
            TerminalThemePalette(
                foregroundRgb = 0xC9F7D3,
                backgroundRgb = 0x050B07,
                cursorRgb = 0xEAFFEF,
                ansi16Rgb =
                    intArrayOf(
                        0x1C3A26,
                        0xFF4D4D,
                        0x2FC95C,
                        0xE6C229,
                        0x4AA3F0,
                        0xC792EA,
                        0x2EE6C8,
                        0xB5E8C1,
                        0x5C7A66,
                        0xFF8080,
                        0x3FE06C,
                        0xFFE566,
                        0x7CC4FF,
                        0xE0B8FF,
                        0x7DFFE6,
                        0xEAFFEF,
                    ),
            )

        /**
         * Neo-Tokyo obsidian terminal with electric cyan, hot magenta, and cyber-yellow accents.
         */
        val Cyberpunk =
            TerminalThemePalette(
                foregroundRgb = 0xF0F6FF,
                backgroundRgb = 0x080914,
                cursorRgb = 0x2AEFFF,
                ansi16Rgb =
                    intArrayOf(
                        0x262B4A,
                        0xFF4D6D,
                        0x1EF5A0,
                        0xFFD32A,
                        0x2AEFFF,
                        0xFF63AB,
                        0x00D4E6,
                        0xC4D0EE,
                        0x6B77A8,
                        0xFF7A94,
                        0x5CFFB9,
                        0xFFE466,
                        0x7AF7FF,
                        0xFF94C8,
                        0x66EEFF,
                        0xF0F6FF,
                    ),
            )

        /** Deep evergreen winter night with warm snow text and candlelight gold cursor. */
        val Christmas =
            TerminalThemePalette(
                foregroundRgb = 0xF6F1E3,
                backgroundRgb = 0x07130D,
                cursorRgb = 0xF5C85B,
                ansi16Rgb =
                    intArrayOf(
                        0x284737,
                        0xFF6B73,
                        0x55CE80,
                        0xF5C85B,
                        0x72B8EB,
                        0xD7A6FF,
                        0x67E3D2,
                        0xE4DFCE,
                        0x5A7E6B,
                        0xFF9AA0,
                        0x8AF0AE,
                        0xFFE08A,
                        0xA8DBFF,
                        0xE8C7FF,
                        0x9AF2E6,
                        0xFFFBF0,
                    ),
            )

        /**
         * Warm porcelain cream with deep forest-espresso text and botanical garden ANSI accents.
         */
        val GardenTea =
            TerminalThemePalette(
                foregroundRgb = 0x222A1F,
                backgroundRgb = 0xFAF5E8,
                cursorRgb = 0x8C464F,
                ansi16Rgb =
                    intArrayOf(
                        0x2C3528,
                        0xA5333A,
                        0x3A6B3E,
                        0x9A6314,
                        0x2F5E8A,
                        0x6E4D82,
                        0x2D6D67,
                        0x6E7768,
                        0x5A6454,
                        0xC24A52,
                        0x4E8752,
                        0x8A5610,
                        0x4478A8,
                        0x87639C,
                        0x3F8780,
                        0x4B5546,
                    ),
            )

        /**
         * Sun-baked ivory plaster with deep espresso ink, peacock emerald, terracotta, and gold
         * ANSI accents for the Vacation theme.
         */
        val Vacation =
            TerminalThemePalette(
                foregroundRgb = 0x1A2421,
                backgroundRgb = 0xFBF6EA,
                cursorRgb = 0xB84A2F,
                ansi16Rgb =
                    intArrayOf(
                        0x1A2421,
                        0xB33225,
                        0x1B644D,
                        0x966114,
                        0x1F637A,
                        0x7A4B63,
                        0x1B5E58,
                        0x55615B,
                        0x4A5650,
                        0x963822,
                        0x257C60,
                        0x8C641D,
                        0x287893,
                        0x935C78,
                        0x236C64,
                        0x2E3B36,
                    ),
            )

        /** Warm cream paper with crisp Luna blue and classic XP ANSI hues. */
        val Retro =
            TerminalThemePalette(
                foregroundRgb = 0x141410,
                backgroundRgb = 0xFFFDF5,
                cursorRgb = 0x0054E3,
                ansi16Rgb =
                    intArrayOf(
                        0x141410,
                        0xC4210F,
                        0x1F7A16,
                        0xB85C00,
                        0x0054E3,
                        0x6B3FA0,
                        0x00757A,
                        0x5E5A4C,
                        0x4A473A,
                        0xA81A0B,
                        0x165E10,
                        0x8F4700,
                        0x0041B3,
                        0x542F82,
                        0x005A5E,
                        0x2F2D25,
                    ),
            )

        /** Obsidian-slate dark terminal matching the Midnight app palette. */
        val Midnight =
            TerminalThemePalette(
                foregroundRgb = 0xE8EEF8,
                backgroundRgb = 0x0B0F17,
                cursorRgb = 0x4F8CFF,
                ansi16Rgb =
                    intArrayOf(
                        0x2A364F,
                        0xEF5350,
                        0x34D399,
                        0xF5A623,
                        0x4F8CFF,
                        0x9E7BFF,
                        0x22D3EE,
                        0xC6D2E6,
                        0x6E80A3,
                        0xFF8A80,
                        0x6EE7B7,
                        0xFBC75C,
                        0x8AB4F8,
                        0xC4B5FD,
                        0x67E8F9,
                        0xE8EEF8,
                    ),
            )

        /** Crisp pure-white terminal matching the Daylight app palette. */
        val Daylight =
            TerminalThemePalette(
                foregroundRgb = 0x0F172A,
                backgroundRgb = 0xFFFFFF,
                cursorRgb = 0x1D4ED8,
                ansi16Rgb =
                    intArrayOf(
                        0x0F172A,
                        0xDC2626,
                        0x047857,
                        0xB45309,
                        0x1D4ED8,
                        0x6D28D9,
                        0x0E7490,
                        0x526073,
                        0x475569,
                        0xB91C1C,
                        0x065F46,
                        0x92400E,
                        0x1E40AF,
                        0x5B21B6,
                        0x155E75,
                        0x1E293B,
                    ),
            )

        /** Warm comic paper with bold ink-saturated ANSI hues. */
        val Comic =
            TerminalThemePalette(
                foregroundRgb = 0x1C1A17,
                backgroundRgb = 0xFDF6E6,
                cursorRgb = 0x1F6B5C,
                ansi16Rgb =
                    intArrayOf(
                        0x1C1A17,
                        0xB8321F,
                        0x1E7442,
                        0x8F5300,
                        0x1D49AC,
                        0x5E3E93,
                        0x1F6B5C,
                        0x5D5648,
                        0x4F4A40,
                        0x9E2616,
                        0x145B32,
                        0x764200,
                        0x163A8D,
                        0x4B2F78,
                        0x155246,
                        0x2B2721,
                    ),
            )

        /** Aged parchment terminal with walnut ink, brass, copper, verdigris, and wax-red hues. */
        val Steampunk =
            TerminalThemePalette(
                foregroundRgb = 0x2B1A0E,
                backgroundRgb = 0xFAEBCB,
                cursorRgb = 0x165A56,
                ansi16Rgb =
                    intArrayOf(
                        0x2B1A0E,
                        0xA32E1C,
                        0x236E3E,
                        0x854C0B,
                        0x1C4B9E,
                        0x5B3D88,
                        0x165A56,
                        0x5C4630,
                        0x4E3826,
                        0x8C2314,
                        0x1A5730,
                        0x6E3D07,
                        0x153B7D,
                        0x482F6E,
                        0x0F4642,
                        0x332012,
                    ),
            )

        /**
         * Moody chiaroscuro Renaissance gallery terminal: smoked umber canvas, warm parchment ink,
         * antique gold, Venetian vermilion, copper verdigris, and Byzantine ultramarine.
         */
        val FeverMuseum =
            TerminalThemePalette(
                foregroundRgb = 0xF5E9D3,
                backgroundRgb = 0x15110E,
                cursorRgb = 0xD8A94F,
                ansi16Rgb =
                    intArrayOf(
                        0x221B17,
                        0xE06250,
                        0x72B380,
                        0xE5B24C,
                        0x7CA4E6,
                        0xC68CB8,
                        0x6FB5B0,
                        0xD9C7AE,
                        0x6E5B49,
                        0xF08370,
                        0x8FD19C,
                        0xF2C872,
                        0x9BBDF2,
                        0xDCA7D0,
                        0x8FD4CE,
                        0xFAF0DC,
                    ),
            )

        /**
         * Parisian Haussmann editorial terminal: limestone-ivory canvas, charcoal-navy ink, café
         * bordeaux-rouge, bouquiniste green, champagne brass, and enamel slate-blue.
         */
        val Paris =
            TerminalThemePalette(
                foregroundRgb = 0x17202A,
                backgroundRgb = 0xF3F0E9,
                cursorRgb = 0xA62B3D,
                ansi16Rgb =
                    intArrayOf(
                        0x17202A,
                        0xA62B3D,
                        0x22614F,
                        0x8E5D12,
                        0x1E3754,
                        0x6B4573,
                        0x275B82,
                        0x646F7B,
                        0x4A5664,
                        0x871F30,
                        0x194C3D,
                        0x744B0D,
                        0x162B43,
                        0x55335C,
                        0x1E4868,
                        0x2C3845,
                    ),
            )

        /** Abyssal indigo and wisteria dark terminal inspired by halftone-nature-theme (MIT). */
        val HalftoneJellyfishDark =
            TerminalThemePalette(
                foregroundRgb = 0xF0ECFF,
                backgroundRgb = 0x08071B,
                cursorRgb = 0xC6B2F5,
                ansi16Rgb =
                    intArrayOf(
                        0x241B52,
                        0xFFA3B0,
                        0x5EEAD4,
                        0xF6CF78,
                        0x93C5FD,
                        0xB99EFF,
                        0x7DD3FC,
                        0xC9BDF2,
                        0x8D80BA,
                        0xFB9FD4,
                        0x7CE8B8,
                        0xFBD38D,
                        0x9BB8FF,
                        0xF0ABFC,
                        0x94EDD0,
                        0xF0ECFF,
                    ),
            )

        /** Porcelain white and deep violet terminal inspired by halftone-nature-theme (MIT). */
        val HalftoneJellyfishLight =
            TerminalThemePalette(
                foregroundRgb = 0x170C36,
                backgroundRgb = 0xFFFFFF,
                cursorRgb = 0x491FB0,
                ansi16Rgb =
                    intArrayOf(
                        0x170C36,
                        0xB22B24,
                        0x0E6248,
                        0x984B06,
                        0x1B4FD8,
                        0x491FB0,
                        0x0A5D7A,
                        0x564973,
                        0x665787,
                        0xA8195E,
                        0x0E5A44,
                        0x854308,
                        0x3D1F9C,
                        0x8A1D70,
                        0x1B5B4F,
                        0x240B5C,
                    ),
            )
    }
}
