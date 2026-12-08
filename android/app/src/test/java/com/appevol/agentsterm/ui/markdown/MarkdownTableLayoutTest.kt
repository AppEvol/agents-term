package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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
    fun columnWidthCacheReusesWidthsForSameTableAndConfig() {
        val cache = MarkdownTableColumnWidthCache(maxEntries = 4)
        val table = sampleTable("A", "B")
        val style = sampleTableStyle()
        var computeCount = 0

        val first =
            cache.getOrCompute(
                table = table,
                availableWidthPx = 1000,
                density = 2.625f,
                fontScale = 1f,
                tableStyle = style,
            ) {
                computeCount++
                intArrayOf(120, 240)
            }
        val second =
            cache.getOrCompute(
                table = table,
                availableWidthPx = 1000,
                density = 2.625f,
                fontScale = 1f,
                tableStyle = style,
            ) {
                computeCount++
                intArrayOf(999, 999)
            }

        assertSame(first, second)
        assertArrayEquals(intArrayOf(120, 240), second)
        assertEquals(1, computeCount)
        assertEquals(1, cache.missCount)
        assertEquals(1, cache.hitCount)
    }

    @Test
    fun columnWidthCacheHitsEqualTablesAndPaintOnlyChangesAndMissesGeometryOrContentChanges() {
        val cache = MarkdownTableColumnWidthCache(maxEntries = 16)
        val tableA = sampleTable("Col1", "Col2")
        val tableAStructuralCopy = sampleTable("Col1", "Col2")
        val tableDifferentContent = sampleTable("Col1", "Different")
        val style = sampleTableStyle()
        val recoloredStyle =
            style.copy(
                headerBackground = Color.White,
                borderColor = Color.Blue,
                borderWidth = 2.dp,
                cornerRadius = 16.dp,
                headerTextStyle = style.headerTextStyle.copy(color = Color.Cyan),
                bodyTextStyle = style.bodyTextStyle.copy(color = Color.Yellow),
            )
        val resizedStyle =
            style.copy(layoutConfig = MarkdownTableLayoutConfig(maxColumnWidth = 180.dp))
        val largerFontStyle = style.copy(bodyTextStyle = style.bodyTextStyle.copy(fontSize = 18.sp))
        val paddedStyle = style.copy(cellPadding = PaddingValues(horizontal = 20.dp))

        val initial = cache.getOrCompute(tableA, 1000, 2.625f, 1f, style) { intArrayOf(100, 200) }
        // Recreated structurally equal MdBlock.Table hits the value-stable cache.
        assertNotSame(tableA, tableAStructuralCopy)
        val copyHit =
            cache.getOrCompute(tableAStructuralCopy, 1000, 2.625f, 1f, style) {
                intArrayOf(999, 999)
            }
        assertSame(initial, copyHit)

        // Paint-only theme color changes hit via pure geometry TableMetricsKey.
        val recolorHit =
            cache.getOrCompute(tableA, 1000, 2.625f, 1f, recoloredStyle) { intArrayOf(888, 888) }
        assertSame(initial, recolorHit)
        assertEquals(2, cache.hitCount)
        assertEquals(1, cache.missCount)

        // Different available width
        cache.getOrCompute(tableA, 600, 2.625f, 1f, style) { intArrayOf(90, 180) }
        // Different density
        cache.getOrCompute(tableA, 1000, 3.0f, 1f, style) { intArrayOf(110, 220) }
        // Different fontScale
        cache.getOrCompute(tableA, 1000, 2.625f, 1.3f, style) { intArrayOf(130, 260) }
        // Different layoutConfig
        cache.getOrCompute(tableA, 1000, 2.625f, 1f, resizedStyle) { intArrayOf(100, 180) }
        // Different text style geometry
        cache.getOrCompute(tableA, 1000, 2.625f, 1f, largerFontStyle) { intArrayOf(140, 280) }
        // Different cell padding
        cache.getOrCompute(tableA, 1000, 2.625f, 1f, paddedStyle) { intArrayOf(150, 300) }
        // Different table content
        cache.getOrCompute(tableDifferentContent, 1000, 2.625f, 1f, style) { intArrayOf(105, 250) }

        assertEquals(8, cache.missCount)
        assertEquals(2, cache.hitCount)
        assertEquals(8, cache.size)
    }

    @Test
    fun columnWidthCacheEvictsLeastRecentlyUsedEntry() {
        val cache = MarkdownTableColumnWidthCache(maxEntries = 2)
        val table1 = sampleTable("One", "1")
        val table2 = sampleTable("Two", "2")
        val table3 = sampleTable("Three", "3")
        val style = sampleTableStyle()

        cache.getOrCompute(table1, 1000, 2f, 1f, style) { intArrayOf(10, 20) }
        cache.getOrCompute(table2, 1000, 2f, 1f, style) { intArrayOf(30, 40) }
        // Touch table1 so table2 becomes least recently used.
        cache.getOrCompute(table1, 1000, 2f, 1f, style) { intArrayOf(99, 99) }
        assertEquals(1, cache.hitCount)

        // Adding table3 evicts table2.
        cache.getOrCompute(table3, 1000, 2f, 1f, style) { intArrayOf(50, 60) }
        assertEquals(2, cache.size)
        assertEquals(3, cache.missCount)

        // table1 and table3 remain cached; table2 misses.
        assertArrayEquals(
            intArrayOf(10, 20),
            cache.getOrCompute(table1, 1000, 2f, 1f, style) { intArrayOf(0, 0) },
        )
        assertArrayEquals(
            intArrayOf(50, 60),
            cache.getOrCompute(table3, 1000, 2f, 1f, style) { intArrayOf(0, 0) },
        )
        assertEquals(3, cache.hitCount)
        assertEquals(3, cache.missCount)

        assertArrayEquals(
            intArrayOf(31, 41),
            cache.getOrCompute(table2, 1000, 2f, 1f, style) { intArrayOf(31, 41) },
        )
        assertEquals(4, cache.missCount)
        assertEquals(2, cache.size)
    }

    private fun sampleTable(header0: String, header1: String): MdBlock.Table =
        MdBlock.Table(
            alignments = listOf(MdAlign.Start, MdAlign.Start),
            header =
                MdTableRow(
                    cells = listOf(listOf(MdInline.Text(header0)), listOf(MdInline.Text(header1))),
                ),
            rows =
                listOf(
                    MdTableRow(
                        cells =
                            listOf(listOf(MdInline.Text("val0")), listOf(MdInline.Text("val1"))),
                    ),
                ),
        )

    private fun sampleTableStyle(): MarkdownTableStyle =
        MarkdownTableStyle(
            headerTextStyle = TextStyle(fontSize = 14.sp),
            bodyTextStyle = TextStyle(fontSize = 14.sp),
            headerBackground = Color.DarkGray,
            borderColor = Color.Gray,
        )
}
