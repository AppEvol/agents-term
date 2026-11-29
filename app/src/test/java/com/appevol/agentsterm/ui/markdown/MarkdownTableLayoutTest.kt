package com.appevol.agentsterm.ui.markdown

import androidx.compose.ui.Alignment
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.text.style.TextAlign
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class MarkdownTableLayoutTest {
    @Test
    fun columnsTakeTheirContentWidthWhenEverythingFits() {
        assertArrayEquals(
            intArrayOf(100, 200),
            tableColumnWidths(
                intArrayOf(50, 80),
                intArrayOf(100, 200),
                available = 400,
                scrollColumn = 180,
            ),
        )
    }

    @Test
    fun columnsAtExactAvailableWidthKeepMaxWidths() {
        assertArrayEquals(
            intArrayOf(100, 200),
            tableColumnWidths(
                intArrayOf(50, 80),
                intArrayOf(100, 200),
                available = 300,
                scrollColumn = 180,
            ),
        )
    }

    @Test
    fun columnsShareTheWidthInProportionWhenCellsMustWrap() {
        // 100 spare pixels over the minimum; the columns want 50 and 150 more.
        assertArrayEquals(
            intArrayOf(75, 175),
            tableColumnWidths(
                intArrayOf(50, 100),
                intArrayOf(100, 250),
                available = 250,
                scrollColumn = 180,
            ),
        )
    }

    @Test
    fun aTableThatMustScrollGivesItsColumnsRoom() {
        // Scrolling anyway, so cells need not wrap: content width, up to the scroll column width.
        // A column whose longest word is wider than that keeps its minimum.
        assertArrayEquals(
            intArrayOf(150, 180, 220),
            tableColumnWidths(
                intArrayOf(120, 150, 220),
                intArrayOf(150, 400, 300),
                available = 200,
                scrollColumn = 180,
            ),
        )
    }

    @Test
    fun emptyColumnArraysReturnEmptyWidths() {
        assertArrayEquals(
            IntArray(0),
            tableColumnWidths(IntArray(0), IntArray(0), available = 400, scrollColumn = 180),
        )
    }

    @Test
    fun rowMetricsAlignDifferentBaselinesWithinEachRow() {
        val metrics =
            tableRowMetrics(
                rowCount = 2,
                columnCount = 2,
                cellHeights = intArrayOf(40, 38, 60, 40),
                cellBaselines = intArrayOf(30, 26, 28, 32),
            )
        // Row 0 max baseline is 30 -> col 1 shifts down by 4 (38 + 4 = 42 > 40).
        // Row 1 max baseline is 32 -> col 0 shifts down by 4 (60 + 4 = 64 > 40).
        assertArrayEquals(intArrayOf(0, 4, 4, 0), metrics.cellTopOffsets)
        assertArrayEquals(intArrayOf(42, 64), metrics.rowHeights)
    }

    @Test
    fun rowMetricsKeepUnspecifiedBaselineCellsTopAlignedWithoutInflatingRow() {
        val metrics =
            tableRowMetrics(
                rowCount = 2,
                columnCount = 2,
                cellHeights = intArrayOf(40, 24, 40, 56),
                cellBaselines =
                    intArrayOf(
                        30,
                        AlignmentLine.Unspecified,
                        30,
                        AlignmentLine.Unspecified,
                    ),
            )
        // Row 0: short custom cell without baseline stays at top (0), row height stays 40.
        // Row 1: taller custom cell without baseline stays at top (0), row height grows only to 56.
        assertArrayEquals(intArrayOf(0, 0, 0, 0), metrics.cellTopOffsets)
        assertArrayEquals(intArrayOf(40, 56), metrics.rowHeights)
    }

    @Test
    fun rowMetricsHandleRowsWhereNoCellHasBaseline() {
        val metrics =
            tableRowMetrics(
                rowCount = 1,
                columnCount = 3,
                cellHeights = intArrayOf(20, 36, 28),
                cellBaselines =
                    intArrayOf(
                        AlignmentLine.Unspecified,
                        AlignmentLine.Unspecified,
                        AlignmentLine.Unspecified,
                    ),
            )
        assertArrayEquals(intArrayOf(0, 0, 0), metrics.cellTopOffsets)
        assertArrayEquals(intArrayOf(36), metrics.rowHeights)
    }

    @Test
    fun alignMappingsMatchComposeAlignments() {
        assertEquals(TextAlign.Start, MdAlign.Start.toTextAlign())
        assertEquals(TextAlign.Center, MdAlign.Center.toTextAlign())
        assertEquals(TextAlign.End, MdAlign.End.toTextAlign())
        assertEquals(Alignment.Start, MdAlign.Start.toHorizontalAlignment())
        assertEquals(Alignment.CenterHorizontally, MdAlign.Center.toHorizontalAlignment())
        assertEquals(Alignment.End, MdAlign.End.toHorizontalAlignment())
    }
}
