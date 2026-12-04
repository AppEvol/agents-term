package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace

/**
 * Stateful incremental decoder for the binary frame format emitted by `ghostty_vt_jni.c`
 * (`nativeCaptureFrame`).
 *
 * Keeps an incremental viewport row cache so partial dirty updates decode only modified rows into
 * compact SoA [TerminalRow] instances without per-cell heap allocations.
 */
class TerminalFrameDecoder(
    initialCols: Int = 80,
    initialRows: Int = 24,
) {
    private var cachedCols = initialCols
    private var cachedRows = initialRows
    private var cachedGrid: Array<TerminalRow> = Array(initialRows) { TerminalRow.EMPTY }
    private var cachedTitle: String? = null
    private var frameRevision = 0L

    fun resetTitle() {
        cachedTitle = null
    }

    fun decode(
        raw: ByteArray,
        titleUpdated: Boolean = false,
        updatedTitle: String? = null,
    ): TerminalFrame =
        appTrace(AppTrace.TERMINAL_DECODE_FRAME) {
            val reader = BinaryReader(raw)
            val cols = reader.readU16()
            val rows = reader.readU16()
            val dirty = reader.readU8()
            val defaultFg = reader.readI32()
            val defaultBg = reader.readI32()
            val cursorColor = reader.readI32()
            val cursorFlags = reader.readU8()
            val cursorStyle = reader.readU8()
            val cursorX = reader.readU16()
            val cursorY = reader.readU16()
            val scrollTotal = reader.readI32()
            val scrollOffset = reader.readI32()
            val scrollLen = reader.readI32()

            val selection = decodeSelection(reader, rows)
            val dirtyRowCount = reader.readU16()

            if (titleUpdated) {
                cachedTitle = updatedTitle
            }

            if (cachedRows != rows || cachedCols != cols || dirty == DIRTY_FULL) {
                val nextGrid =
                    Array(rows) { i ->
                        if (dirty != DIRTY_FULL && i < cachedGrid.size) cachedGrid[i]
                        else TerminalRow.EMPTY
                    }
                cachedGrid = nextGrid
                cachedCols = cols
                cachedRows = rows
            }

            for (i in 0 until dirtyRowCount) {
                val rowY = reader.readU16()
                val rowFlags = reader.readU8()
                val cellCount = reader.readU16()
                val row = decodeRow(raw, reader, cellCount, rowFlags)
                if (rowY in cachedGrid.indices) {
                    cachedGrid[rowY] = row
                }
            }

            val cursor = decodeCursor(cursorFlags, cursorStyle, cursorX, cursorY)
            frameRevision++
            TerminalFrame(
                cols = cols,
                rows = rows,
                defaultFgArgb = defaultFg,
                defaultBgArgb = defaultBg,
                cursorArgb = if (cursorColor != 0) cursorColor else defaultFg,
                cursor = cursor,
                isAlternateScreen = (cursorFlags and (1 shl 5)) != 0,
                bellRung = (cursorFlags and (1 shl 6)) != 0,
                title = cachedTitle,
                scrollbar =
                    TerminalScrollbar(total = scrollTotal, offset = scrollOffset, len = scrollLen),
                grid = cachedGrid.asList().toList(),
                revision = frameRevision,
                selection = selection,
            )
        }

    private fun decodeSelection(reader: BinaryReader, rows: Int): TerminalSelection? {
        val selFlags = reader.readU8()
        if ((selFlags and 0x01) == 0) return null
        val startVisible = (selFlags and 0x02) != 0
        val endVisible = (selFlags and 0x04) != 0
        val startX = reader.readU16()
        val startY = reader.readU16()
        val endX = reader.readU16()
        val endY = reader.readU16()
        val rowSelCount = reader.readU16()
        val bounds = arrayOfNulls<IntRange>(rows)
        repeat(rowSelCount) {
            val rowY = reader.readU16()
            val sx = reader.readU16()
            val ex = reader.readU16()
            if (rowY in bounds.indices) {
                bounds[rowY] = sx..ex
            }
        }
        return TerminalSelection(
            startHandle = if (startVisible) TerminalCellPoint(startX, startY) else null,
            endHandle = if (endVisible) TerminalCellPoint(endX, endY) else null,
            rowBounds = bounds.asList(),
        )
    }

    private fun decodeRow(
        raw: ByteArray,
        reader: BinaryReader,
        cellCount: Int,
        rowFlags: Int,
    ): TerminalRow {
        val isWrapped = (rowFlags and 0x01) != 0
        val isWrapContinuation = (rowFlags and 0x02) != 0
        if (cellCount == 0) {
            return if (!isWrapped && !isWrapContinuation) {
                TerminalRow.EMPTY
            } else {
                TerminalRow(
                    cellCount = 0,
                    fgArgb = IntArray(0),
                    bgArgb = IntArray(0),
                    styleFlags = ShortArray(0),
                    wideAndFlags = ByteArray(0),
                    asciiChars = CharArray(0),
                    complexTexts = null,
                    isWrapped = isWrapped,
                    isWrapContinuation = isWrapContinuation,
                )
            }
        }

        val fgArgb = IntArray(cellCount)
        val bgArgb = IntArray(cellCount)
        val styleFlags = ShortArray(cellCount)
        val wideAndFlags = ByteArray(cellCount)
        val asciiChars = CharArray(cellCount)
        var complexTexts: Array<String?>? = null
        var hasColon = false
        var hasSlash = false

        var pos = reader.pos
        for (c in 0 until cellCount) {
            fgArgb[c] = readI32At(raw, pos)
            bgArgb[c] = readI32At(raw, pos + 4)
            styleFlags[c] = (((raw[pos + 8].toInt() and 0xFF) shl 8) or (raw[pos + 9].toInt() and 0xFF)).toShort()
            wideAndFlags[c] = raw[pos + 10]
            val utf8Len = raw[pos + 11].toInt() and 0xFF
            pos += 12

            if (utf8Len == 1) {
                val b = raw[pos++].toInt() and 0xFF
                if (b in 1..127) {
                    val ch = b.toChar()
                    asciiChars[c] = ch
                    if (ch == ':') hasColon = true else if (ch == '/') hasSlash = true
                } else {
                    val text = raw.decodeToString(startIndex = pos - 1, endIndex = pos)
                    if (complexTexts == null) complexTexts = arrayOfNulls(cellCount)
                    complexTexts[c] = text
                    asciiChars[c] = TerminalRow.ASCII_COMPLEX
                }
            } else if (utf8Len > 1) {
                val end = pos + utf8Len
                val text = raw.decodeToString(startIndex = pos, endIndex = end)
                pos = end
                if (complexTexts == null) complexTexts = arrayOfNulls(cellCount)
                complexTexts[c] = text
                asciiChars[c] = TerminalRow.ASCII_COMPLEX
                if (!hasColon && text.indexOf(':') >= 0) hasColon = true
                if (!hasSlash && text.indexOf('/') >= 0) hasSlash = true
            }
        }
        reader.pos = pos

        return TerminalRow(
            cellCount = cellCount,
            fgArgb = fgArgb,
            bgArgb = bgArgb,
            styleFlags = styleFlags,
            wideAndFlags = wideAndFlags,
            asciiChars = asciiChars,
            complexTexts = complexTexts,
            isWrapped = isWrapped,
            isWrapContinuation = isWrapContinuation,
            hasColon = hasColon,
            hasSlash = hasSlash,
        )
    }

    private fun decodeCursor(flags: Int, style: Int, x: Int, y: Int): TerminalCursor =
        TerminalCursor(
            visible = (flags and (1 shl 0)) != 0,
            inViewport = (flags and (1 shl 1)) != 0,
            x = x,
            y = y,
            style = style,
            blinking = (flags and (1 shl 2)) != 0,
            passwordInput = (flags and (1 shl 3)) != 0,
            wideTail = (flags and (1 shl 4)) != 0,
        )

    private class BinaryReader(private val data: ByteArray) {
        var pos: Int = 0

        fun readU8(): Int = data[pos++].toInt() and 0xFF

        fun readU16(): Int {
            val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
            pos += 2
            return v
        }

        fun readI32(): Int {
            val v = readI32At(data, pos)
            pos += 4
            return v
        }
    }

    companion object {
        private const val DIRTY_FULL = 2
        private const val CURSOR_FLAGS_OFFSET = 17
        private const val TITLE_CHANGED_MASK = 1 shl 7

        /** Checks the `title_changed` flag in the binary header emitted by `nativeCaptureFrame`. */
        fun isTitleChanged(raw: ByteArray): Boolean =
            raw.size > CURSOR_FLAGS_OFFSET &&
                (raw[CURSOR_FLAGS_OFFSET].toInt() and TITLE_CHANGED_MASK) != 0

        private fun readI32At(data: ByteArray, offset: Int): Int =
            ((data[offset].toInt() and 0xFF) shl 24) or
                ((data[offset + 1].toInt() and 0xFF) shl 16) or
                ((data[offset + 2].toInt() and 0xFF) shl 8) or
                (data[offset + 3].toInt() and 0xFF)
    }
}
