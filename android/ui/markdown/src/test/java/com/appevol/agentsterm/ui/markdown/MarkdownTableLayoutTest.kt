package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.MdAlign
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.markdown.MdTableRow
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

    @Test
    fun packAndUnpackCellIntrinsicsRoundTrip() {
        val cases = listOf(0 to 0, 1 to 1, 120 to 48, 4096 to 512, Int.MAX_VALUE to 1024)
        for ((maxPx, minPx) in cases) {
            val packed = packCellIntrinsics(maxWidthPx = maxPx, minWidthPx = minPx)
            assertEquals(maxPx, unpackMaxWidthPx(packed))
            assertEquals(minPx, unpackMinWidthPx(packed))
        }
    }

    @Test
    fun cellIntrinsicsCacheReusesUnchangedRowsAcrossStreamingTableGrowthAndInvalidatesOnChanges() {
        val cache = MarkdownTableColumnWidthCache(maxEntries = 16, maxCellEntries = 64)
        val headerStyle = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        val bodyStyle = TextStyle(fontSize = 14.sp)
        var measureCalls = 0

        fun measureCell(
            text: AnnotatedString,
            style: TextStyle,
            density: Float = 2.625f,
            fontScale: Float = 1f,
            layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        ): Long =
            cache.getOrComputeCellIntrinsics(
                text = text,
                resolvedTextStyle = style,
                density = density,
                fontScale = fontScale,
                layoutDirection = layoutDirection,
            ) {
                measureCalls++
                packCellIntrinsics(maxWidthPx = text.length * 10, minWidthPx = text.length * 4)
            }

        val header = listOf(AnnotatedString("Metric"), AnnotatedString("Value"))
        val row0 = listOf(AnnotatedString("Latency"), AnnotatedString("12ms"))
        val row1 = listOf(AnnotatedString("Memory"), AnnotatedString("48MB"))
        val row2 = listOf(AnnotatedString("FPS"), AnnotatedString("120"))

        // Streaming frame 1: header + row0 (4 cells) -> all 4 miss.
        header.forEach { measureCell(it, headerStyle) }
        row0.forEach { measureCell(it, bodyStyle) }
        assertEquals(4, measureCalls)
        assertEquals(4, cache.cellIntrinsicsMissCount)
        assertEquals(0, cache.cellIntrinsicsHitCount)

        // Streaming frame 2: table grows with row1 -> header + row0 (4 cells) hit, only row1 (2
        // cells) misses.
        header.forEach { measureCell(it, headerStyle) }
        row0.forEach { measureCell(it, bodyStyle) }
        row1.forEach { measureCell(it, bodyStyle) }
        assertEquals(6, measureCalls)
        assertEquals(6, cache.cellIntrinsicsMissCount)
        assertEquals(4, cache.cellIntrinsicsHitCount)

        // Streaming frame 3: table grows with row2 -> header + row0 + row1 (6 cells) hit, only row2
        // (2 cells) misses.
        // Also pass a structurally equal recreated AnnotatedString to verify value equality hit.
        header.forEach { measureCell(AnnotatedString(it.text), headerStyle) }
        row0.forEach { measureCell(it, bodyStyle) }
        row1.forEach { measureCell(it, bodyStyle) }
        row2.forEach { measureCell(it, bodyStyle) }
        assertEquals(8, measureCalls)
        assertEquals(8, cache.cellIntrinsicsMissCount)
        assertEquals(10, cache.cellIntrinsicsHitCount)

        // Recomputes when cell text changes.
        val updatedText = measureCell(AnnotatedString("Latency (p99)"), bodyStyle)
        assertEquals(130, unpackMaxWidthPx(updatedText))
        assertEquals(9, cache.cellIntrinsicsMissCount)

        // Recomputes when text style changes (e.g. font size or weight).
        measureCell(row0[0], bodyStyle.copy(fontSize = 18.sp))
        assertEquals(10, cache.cellIntrinsicsMissCount)

        // Recomputes when density, fontScale, or layoutDirection changes.
        measureCell(row0[0], bodyStyle, density = 3.0f)
        measureCell(row0[0], bodyStyle, fontScale = 1.25f)
        measureCell(row0[0], bodyStyle, layoutDirection = LayoutDirection.Rtl)
        assertEquals(13, cache.cellIntrinsicsMissCount)
        assertEquals(13, cache.cellIntrinsicsSize)

        // clear() resets cell intrinsics map and counters.
        cache.clear()
        assertEquals(0, cache.cellIntrinsicsSize)
        assertEquals(0, cache.cellIntrinsicsHitCount)
        assertEquals(0, cache.cellIntrinsicsMissCount)
    }

    @Test
    fun cellIntrinsicsCacheEvictsLeastRecentlyUsedEntry() {
        val cache = MarkdownTableColumnWidthCache(maxEntries = 4, maxCellEntries = 2)
        val style = TextStyle(fontSize = 14.sp)
        val cellA = AnnotatedString("Cell A")
        val cellB = AnnotatedString("Cell B")
        val cellC = AnnotatedString("Cell C")

        cache.getOrComputeCellIntrinsics(cellA, style, 2f, 1f, LayoutDirection.Ltr) {
            packCellIntrinsics(100, 40)
        }
        cache.getOrComputeCellIntrinsics(cellB, style, 2f, 1f, LayoutDirection.Ltr) {
            packCellIntrinsics(200, 80)
        }
        // Touch cellA so cellB becomes LRU.
        val hitA =
            cache.getOrComputeCellIntrinsics(cellA, style, 2f, 1f, LayoutDirection.Ltr) {
                packCellIntrinsics(999, 999)
            }
        assertEquals(100, unpackMaxWidthPx(hitA))
        assertEquals(1, cache.cellIntrinsicsHitCount)

        // Inserting cellC evicts cellB.
        cache.getOrComputeCellIntrinsics(cellC, style, 2f, 1f, LayoutDirection.Ltr) {
            packCellIntrinsics(300, 120)
        }
        assertEquals(2, cache.cellIntrinsicsSize)
        assertEquals(3, cache.cellIntrinsicsMissCount)

        // cellA and cellC remain cached; cellB misses and recomputes.
        val stillA =
            cache.getOrComputeCellIntrinsics(cellA, style, 2f, 1f, LayoutDirection.Ltr) {
                packCellIntrinsics(0, 0)
            }
        assertEquals(100, unpackMaxWidthPx(stillA))
        val recomputedB =
            cache.getOrComputeCellIntrinsics(cellB, style, 2f, 1f, LayoutDirection.Ltr) {
                packCellIntrinsics(210, 85)
            }
        assertEquals(210, unpackMaxWidthPx(recomputedB))
        assertEquals(2, cache.cellIntrinsicsHitCount)
        assertEquals(4, cache.cellIntrinsicsMissCount)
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
