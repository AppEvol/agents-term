package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.MdAlign
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.markdown.MdTableRow
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w448dp-h915dp-420dpi")
class MarkdownTableUiTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun markdownTableRelayoutsColumnsWhenParentWidthChanges() {
        val markdown =
            """
            | Column One | Column Two |
            | --- | --- |
            | Alpha beta gamma delta | Epsilon zeta eta theta |
            | Iota kappa lambda mu | Nu xi omicron pi |
            """
                .trimIndent()
        var containerWidth by mutableStateOf(420.dp)

        composeRule.setContent {
            AgentsTermTheme {
                Box(
                    modifier = Modifier.width(containerWidth).testTag("table_container"),
                ) {
                    MarkdownText(markdown = markdown)
                }
            }
        }
        composeRule.waitForIdle()

        val wideBounds = boundsForTag("table_container")

        // Narrow the parent container: cells must wrap into taller rows instead of keeping stale
        // wide widths.
        containerWidth = 220.dp
        composeRule.waitForIdle()
        val narrowBounds = boundsForTag("table_container")
        assertTrue(
            "Expected table height to increase when parent width narrows from 420dp to 220dp " +
                "(wide=${wideBounds.height}, narrow=${narrowBounds.height})",
            narrowBounds.height > wideBounds.height,
        )

        // Widening back must re-measure and restore the original shorter height.
        containerWidth = 420.dp
        composeRule.waitForIdle()
        assertEquals(wideBounds.height, boundsForTag("table_container").height, 1f)
    }

    @Test
    fun customHeaderAndBodyCellRenderersRespectContentAwareColumnWidthsAndAlignments() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Center, MdAlign.End),
                header = textRow("ID", "Status", "Description"),
                rows =
                    listOf(
                        MdTableRow(
                            cells =
                                listOf(
                                    listOf(MdInline.Text("1")),
                                    listOf(MdInline.Code("ok")),
                                    listOf(MdInline.Text("Wide column content here")),
                                ),
                        ),
                    ),
            )
        val seenHeaderAlignments = mutableMapOf<Int, MdAlign>()
        val seenBodyAlignments = mutableMapOf<Int, MdAlign>()

        setTableContent(width = 420.dp) { style ->
            MarkdownTable(
                table = table,
                style = style,
                headerCell = { columnIndex, content, alignment ->
                    seenHeaderAlignments[columnIndex] = alignment
                    Text(
                        text = "H$columnIndex:" + content.plainText(),
                        style = tableStyle.headerTextStyle,
                        textAlign = alignment.toTextAlign(),
                        modifier =
                            Modifier.testTag("header_$columnIndex").padding(tableStyle.cellPadding),
                    )
                },
                bodyCell = { rowIndex, columnIndex, content, alignment ->
                    seenBodyAlignments[columnIndex] = alignment
                    MarkdownTableBodyCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("body_${rowIndex}_$columnIndex"),
                    )
                },
            )
        }

        composeRule.onNodeWithText("H0:ID").assertIsDisplayed()
        composeRule.onNodeWithText("H1:Status").assertIsDisplayed()
        composeRule.onNodeWithText("H2:Description").assertIsDisplayed()
        assertEquals(
            mapOf(0 to MdAlign.Start, 1 to MdAlign.Center, 2 to MdAlign.End),
            seenHeaderAlignments,
        )
        assertEquals(
            mapOf(0 to MdAlign.Start, 1 to MdAlign.Center, 2 to MdAlign.End),
            seenBodyAlignments,
        )

        val header0 = boundsForTag("header_0")
        val header2 = boundsForTag("header_2")
        assertEquals(header0.width, boundsForTag("body_0_0").width, 1f)
        assertEquals(header2.width, boundsForTag("body_0_2").width, 1f)
        assertTrue(
            "Expected wide column (${header2.width}) to be wider than narrow column (${header0.width})",
            header2.width > header0.width,
        )
    }

    @Test
    fun customCellRenderersAlignBaselinesAndKeepNonBaselineCellsTopAligned() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Start),
                header = textRow("Left", "Right"),
                rows = listOf(textRow("Large", "Small"), textRow("Text", "Swatch")),
            )
        var largeBaseline = 0f
        var smallBaseline = 0f

        setTableContent(width = 360.dp) { style ->
            MarkdownTable(
                table = table,
                style = style,
                bodyCell = { rowIndex, columnIndex, content, _ ->
                    MixedBaselineTestCell(
                        rowIndex = rowIndex,
                        columnIndex = columnIndex,
                        text = content.plainText(),
                        tableStyle = tableStyle,
                        onLargeBaseline = { largeBaseline = it },
                        onSmallBaseline = { smallBaseline = it },
                    )
                },
            )
        }

        val largeBounds = boundsForTag("large_text")
        val smallBounds = boundsForTag("small_text")
        assertTrue(
            "Expected large baseline ($largeBaseline) > small baseline ($smallBaseline)",
            largeBaseline > smallBaseline,
        )
        assertEquals(largeBounds.top + largeBaseline, smallBounds.top + smallBaseline, 2f)

        // A custom cell with no FirstBaseline stays top-aligned with the row instead of shifting
        // below the baseline.
        assertEquals(boundsForTag("row1_text").top, boundsForTag("row1_box").top, 1f)
    }

    @Test
    fun raggedRowsWithFewerCellsThanHeaderRenderAllColumnsCleanly() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Center, MdAlign.End),
                header = textRow("Col A", "Col B", "Col C"),
                rows = listOf(textRow("Only A"), textRow("A2", "B2"), MdTableRow(emptyList())),
            )
        val receivedEmpty = mutableSetOf<Pair<Int, Int>>()

        setTableContent(width = 400.dp) { style ->
            MarkdownTable(
                table = table,
                style = style,
                headerCell = { columnIndex, content, alignment ->
                    MarkdownTableHeaderCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("ragged_h_$columnIndex"),
                    )
                },
                bodyCell = { rowIndex, columnIndex, content, alignment ->
                    if (content.isEmpty()) receivedEmpty.add(rowIndex to columnIndex)
                    MarkdownTableBodyCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("ragged_${rowIndex}_$columnIndex"),
                    )
                },
            )
        }

        assertEquals(setOf(0 to 1, 0 to 2, 1 to 2, 2 to 0, 2 to 1, 2 to 2), receivedEmpty)
        for (column in 0 until 3) {
            val headerBounds = boundsForTag("ragged_h_$column")
            for (row in 0 until 3) {
                val cellBounds = boundsForTag("ragged_${row}_$column")
                assertEquals(
                    "Column $column left mismatch on row $row",
                    headerBounds.left,
                    cellBounds.left,
                    1f,
                )
                assertEquals(
                    "Column $column width mismatch on row $row",
                    headerBounds.width,
                    cellBounds.width,
                    1f,
                )
                assertTrue(
                    "Expected positive height for row $row col $column",
                    cellBounds.height > 0f,
                )
            }
        }
    }

    @Test
    fun columnAlignmentsPositionRenderedTextAtStartCenterAndEnd() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Center, MdAlign.End),
                header =
                    textRow("Left Aligned Header", "Center Aligned Header", "Right Aligned Header"),
                rows = listOf(textRow("L", "C", "R")),
            )

        setTableContent(width = 440.dp) { style ->
            MarkdownTable(
                table = table,
                style = style,
                bodyCell = { _, columnIndex, content, alignment ->
                    MarkdownTableBodyCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("aligned_col_$columnIndex"),
                    )
                },
            )
        }

        val startLayout = textLayoutForTag("aligned_col_0")
        val centerLayout = textLayoutForTag("aligned_col_1")
        val endLayout = textLayoutForTag("aligned_col_2")

        assertTrue(
            "Expected Start glyph near left edge (left=${startLayout.getLineLeft(0)})",
            startLayout.getLineLeft(0) < 2f,
        )
        val centerMid = (centerLayout.getLineLeft(0) + centerLayout.getLineRight(0)) / 2f
        assertTrue(
            "Expected Center glyph centered (glyphMid=$centerMid, boxMid=${centerLayout.size.width / 2f})",
            abs(centerMid - centerLayout.size.width / 2f) < 3f,
        )
        assertTrue(
            "Expected End glyph near right edge (right=${endLayout.getLineRight(0)}, width=${endLayout.size.width})",
            abs(endLayout.getLineRight(0) - endLayout.size.width) < 2f &&
                endLayout.getLineLeft(0) > endLayout.size.width / 2f,
        )
    }

    @Test
    fun narrowColumnWrapsLongUnbrokenTokenWithinMaxColumnWidth() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Start),
                header = textRow("Key", "Token"),
                rows =
                    listOf(
                        textRow("id", "supercalifragilisticexpialidocious_unbroken_token_123456"),
                    ),
            )
        var maxColumnWidthPx = 0f

        setTableContent(width = 360.dp) { style ->
            val maxWidthDp = 110.dp
            maxColumnWidthPx = with(LocalDensity.current) { maxWidthDp.toPx() }
            val tableStyle =
                rememberMarkdownTableStyle(
                    style = style,
                    layoutConfig =
                        MarkdownTableLayoutConfig(
                            minColumnWidth = 48.dp,
                            maxColumnWidth = maxWidthDp,
                            scrollColumnWidth = maxWidthDp,
                        ),
                )
            MarkdownTable(
                table = table,
                style = style,
                tableStyle = tableStyle,
                headerCell = { columnIndex, content, alignment ->
                    MarkdownTableHeaderCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("wrap_h_$columnIndex"),
                    )
                },
                bodyCell = { rowIndex, columnIndex, content, alignment ->
                    MarkdownTableBodyCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("wrap_${rowIndex}_$columnIndex"),
                    )
                },
            )
        }

        val headerBounds = boundsForTag("wrap_h_1")
        val longCellBounds = boundsForTag("wrap_0_1")
        val longLayout = textLayoutForTag("wrap_0_1")

        assertEquals(maxColumnWidthPx, longCellBounds.width, 2f)
        assertEquals(headerBounds.width, longCellBounds.width, 1f)
        assertTrue(
            "Expected long token to wrap onto multiple lines (lineCount=${longLayout.lineCount})",
            longLayout.lineCount > 1,
        )
        assertTrue(
            "Expected wrapped cell (${longCellBounds.height}) taller than header (${headerBounds.height})",
            longCellBounds.height > headerBounds.height,
        )
    }

    @Test
    fun emptyCellRendererEmittingNoNodesDoesNotCrashOrShiftAdjacentColumns() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Start),
                header = textRow("First", "Second"),
                rows =
                    listOf(
                        MdTableRow(cells = listOf(emptyList(), listOf(MdInline.Text("Present")))),
                    ),
            )

        setTableContent(width = 360.dp) { style ->
            MarkdownTable(
                table = table,
                style = style,
                headerCell = { columnIndex, content, alignment ->
                    MarkdownTableHeaderCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("omit_h_$columnIndex"),
                    )
                },
                bodyCell = { _, columnIndex, content, alignment ->
                    if (content.isEmpty()) return@MarkdownTable
                    MarkdownTableBodyCell(
                        content = content,
                        alignment = alignment,
                        tableStyle = tableStyle,
                        style = style,
                        modifier = Modifier.testTag("omit_b_$columnIndex"),
                    )
                },
            )
        }

        val headerCol1 = boundsForTag("omit_h_1")
        val bodyCol1 = boundsForTag("omit_b_1")
        assertEquals(headerCol1.left, bodyCol1.left, 1f)
        assertEquals(headerCol1.width, bodyCol1.width, 1f)
    }

    @Test
    fun defaultMarkdownTableMeasuresOnceAndReusesColumnWidthCacheAcrossRemount() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Center, MdAlign.End),
                header = textRow("Column", "Metric", "Notes"),
                rows =
                    listOf(
                        textRow("Alpha", "12ms", "First row of table content"),
                        textRow("Beta", "18ms", "Second row with longer description"),
                    ),
            )
        val cache = MarkdownTableColumnWidthCache()
        var showTable by mutableStateOf(true)

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMarkdownTableColumnWidthCache provides cache) {
                    val style =
                        rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
                    Box(modifier = Modifier.width(420.dp).testTag("cached_table_host")) {
                        if (showTable) {
                            MarkdownTable(table = table, style = style)
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()

        // Single-pass measurement on first appearance (no snapshot-state double measure).
        assertEquals("Expected single initial column-width measure", 1, cache.missCount)
        assertEquals("Expected no cache hit on initial measure", 0, cache.hitCount)
        val initialBounds = boundsForTag("cached_table_host")
        assertTrue("Expected positive table height", initialBounds.height > 0f)

        // Simulate LazyColumn scrolling the table off screen and back on screen.
        showTable = false
        composeRule.waitForIdle()
        showTable = true
        composeRule.waitForIdle()

        assertEquals(
            "Remounting the same table must reuse cached widths without re-measuring intrinsics",
            1,
            cache.missCount,
        )
        assertEquals("Expected single cache hit on remount", 1, cache.hitCount)
        assertEquals(initialBounds.height, boundsForTag("cached_table_host").height, 1f)
    }

    @Test
    fun defaultMarkdownTableRemeasuresOnceOnWidthChangeAndHitsCacheWhenRestored() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.Start),
                header = textRow("Column One", "Column Two"),
                rows =
                    listOf(
                        textRow("Alpha beta gamma delta", "Epsilon zeta eta theta"),
                        textRow("Iota kappa lambda mu", "Nu xi omicron pi"),
                    ),
            )
        val cache = MarkdownTableColumnWidthCache()
        var containerWidth by mutableStateOf(420.dp)

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMarkdownTableColumnWidthCache provides cache) {
                    val style =
                        rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
                    Box(modifier = Modifier.width(containerWidth).testTag("resize_table_host")) {
                        MarkdownTable(table = table, style = style)
                    }
                }
            }
        }
        composeRule.waitForIdle()

        assertEquals(1, cache.missCount)
        assertEquals(0, cache.hitCount)
        val wideHeight = boundsForTag("resize_table_host").height

        // Narrow parent width: remeasures once for the new width and wraps taller.
        containerWidth = 220.dp
        composeRule.waitForIdle()
        val narrowHeight = boundsForTag("resize_table_host").height
        assertTrue(
            "Expected taller table after narrowing (wide=$wideHeight, narrow=$narrowHeight)",
            narrowHeight > wideHeight,
        )
        assertEquals(2, cache.missCount)
        assertEquals(0, cache.hitCount)

        // Restore original width: hits cached column widths in a single pass.
        containerWidth = 420.dp
        composeRule.waitForIdle()
        assertEquals(wideHeight, boundsForTag("resize_table_host").height, 1f)
        assertEquals(2, cache.missCount)
        assertEquals(1, cache.hitCount)
    }

    @Test
    fun defaultMarkdownTableUsesLocalRenderCacheSkipsThemeColorRemeasureAndHasNoGlobalDefault() {
        val table =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.End),
                header = textRow("Column", "Metric"),
                rows = listOf(textRow("Alpha", "12ms"), textRow("Beta", "18ms")),
            )
        val renderCache = MarkdownRenderCache()
        var activeTheme by mutableStateOf(AppThemeId.MIDNIGHT)
        var observedDefaultLocal: MarkdownTableColumnWidthCache? = MarkdownTableColumnWidthCache()

        composeRule.setContent {
            observedDefaultLocal = LocalMarkdownTableColumnWidthCache.current
            AgentsTermTheme(theme = activeTheme) {
                CompositionLocalProvider(LocalMarkdownRenderCache provides renderCache) {
                    val style =
                        rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
                    Box(modifier = Modifier.width(420.dp)) {
                        MarkdownTable(table = table, style = style)
                    }
                }
            }
        }
        composeRule.waitForIdle()

        assertNull(
            "LocalMarkdownTableColumnWidthCache must default to null (no process-global singleton)",
            observedDefaultLocal,
        )
        assertEquals(1, renderCache.tableColumnWidthCache.missCount)

        // Switching between themes with identical typography/geometry (Midnight <-> Daylight) must
        // reuse cached column widths via pure-geometry TableMetricsKey.
        activeTheme = AppThemeId.DAYLIGHT
        composeRule.waitForIdle()

        assertEquals(
            "Theme color switch must not re-measure table column widths",
            1,
            renderCache.tableColumnWidthCache.missCount,
        )
        assertTrue(
            "Expected cache hit after theme color switch",
            renderCache.tableColumnWidthCache.hitCount >= 1,
        )
    }

    @Test
    fun streamingTableGrowthReusesCachedCellIntrinsicsAndMatchesUncachedColumnWidths() {
        val header = textRow("Stage", "Latency", "Notes")
        val row0 = textRow("Parse", "1.4ms", "CommonMark AST")
        val row1 = textRow("Measure", "0.8ms", "Cached cell intrinsics")
        val row2 = textRow("Draw", "0.6ms", "Single-pass layout and chrome")

        val table1 =
            MdBlock.Table(
                alignments = listOf(MdAlign.Start, MdAlign.End, MdAlign.Start),
                header = header,
                rows = listOf(row0),
            )
        val table2 = table1.copy(rows = listOf(row0, row1))
        val table3 = table1.copy(rows = listOf(row0, row1, row2))

        val renderCache = MarkdownRenderCache()
        var currentTable by mutableStateOf(table1)
        lateinit var capturedDensity: Density
        lateinit var capturedResolver: FontFamily.Resolver
        lateinit var capturedDirection: LayoutDirection
        lateinit var capturedStyle: MarkdownStyle
        lateinit var capturedTableStyle: MarkdownTableStyle
        var availableWidthPx = 0

        composeRule.setContent {
            AgentsTermTheme {
                CompositionLocalProvider(LocalMarkdownRenderCache provides renderCache) {
                    capturedDensity = LocalDensity.current
                    capturedResolver = LocalFontFamilyResolver.current
                    capturedDirection = LocalLayoutDirection.current
                    capturedStyle =
                        rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
                    capturedTableStyle = rememberMarkdownTableStyle(capturedStyle)
                    availableWidthPx = with(capturedDensity) { 420.dp.roundToPx() }
                    Box(modifier = Modifier.width(420.dp)) {
                        MarkdownTable(
                            table = currentTable,
                            style = capturedStyle,
                            tableStyle = capturedTableStyle,
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        val widthCache = renderCache.tableColumnWidthCache
        // Initial table: 2 rows x 3 cols = 6 cell intrinsics misses, 0 hits.
        assertEquals(1, widthCache.missCount)
        assertEquals(6, widthCache.cellIntrinsicsMissCount)
        assertEquals(0, widthCache.cellIntrinsicsHitCount)

        // Append row1: table-level cache misses (new MdBlock.Table), but header + row0 (6 cells)
        // hit the per-cell intrinsics cache and only row1's 3 cells miss.
        currentTable = table2
        composeRule.waitForIdle()
        assertEquals(2, widthCache.missCount)
        assertEquals(9, widthCache.cellIntrinsicsMissCount)
        assertEquals(6, widthCache.cellIntrinsicsHitCount)

        // Append row2: header + row0 + row1 (9 cells) hit, only row2's 3 cells miss.
        currentTable = table3
        composeRule.waitForIdle()
        assertEquals(3, widthCache.missCount)
        assertEquals(12, widthCache.cellIntrinsicsMissCount)
        assertEquals(15, widthCache.cellIntrinsicsHitCount)

        // Computed column widths with per-cell intrinsics cache must match uncached measurement
        // pixel-for-pixel.
        val cachedWidths =
            with(capturedDensity) {
                computeTableColumnWidths(
                    table = table3,
                    availableWidthPx = availableWidthPx,
                    style = capturedStyle,
                    tableStyle = capturedTableStyle,
                    fontFamilyResolver = capturedResolver,
                    layoutDirection = capturedDirection,
                    inlineCache = renderCache.inlineTextCache,
                    columnWidthCache = widthCache,
                )
            }
        val uncachedWidths =
            with(capturedDensity) {
                computeTableColumnWidths(
                    table = table3,
                    availableWidthPx = availableWidthPx,
                    style = capturedStyle,
                    tableStyle = capturedTableStyle,
                    fontFamilyResolver = capturedResolver,
                    layoutDirection = capturedDirection,
                    inlineCache = null,
                    columnWidthCache = null,
                )
            }
        assertArrayEquals(uncachedWidths, cachedWidths)
        // Re-running computeTableColumnWidths with cache hit all 12 cells without adding misses.
        assertEquals(12, widthCache.cellIntrinsicsMissCount)
        assertEquals(27, widthCache.cellIntrinsicsHitCount)
    }

    private fun setTableContent(width: Dp, content: @Composable (MarkdownStyle) -> Unit) {
        composeRule.setContent {
            AgentsTermTheme {
                val style = rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
                Box(modifier = Modifier.width(width)) {
                    content(style)
                }
            }
        }
        composeRule.waitForIdle()
    }

    private fun boundsForTag(tag: String) =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    private fun textLayoutForTag(tag: String): TextLayoutResult {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
        checkNotNull(action) { "Missing GetTextLayoutResult semantics action on $tag" }
        action.invoke(results)
        return results.single()
    }

    private fun textRow(vararg cells: String): MdTableRow =
        MdTableRow(cells = cells.map { listOf(MdInline.Text(it)) })

    private fun List<MdInline>.plainText(): String =
        joinToString(separator = "") { inline ->
            when (inline) {
                is MdInline.Text -> inline.text
                is MdInline.Code -> inline.code
                is MdInline.Styled -> inline.children.plainText()
                is MdInline.Link -> inline.children.plainText()
                is MdInline.Image -> inline.alt.ifBlank { inline.target }
                is MdInline.FootnoteRef -> "[${inline.index}]"
                MdInline.LineBreak -> "\n"
            }
        }
}

@Composable
private fun MixedBaselineTestCell(
    rowIndex: Int,
    columnIndex: Int,
    text: String,
    tableStyle: MarkdownTableStyle,
    onLargeBaseline: (Float) -> Unit,
    onSmallBaseline: (Float) -> Unit,
) {
    when {
        rowIndex == 0 && columnIndex == 0 ->
            Text(
                text = text,
                style = tableStyle.bodyTextStyle.copy(fontSize = 24.sp, lineHeight = 30.sp),
                onTextLayout = { onLargeBaseline(it.firstBaseline) },
                modifier = Modifier.testTag("large_text").padding(tableStyle.cellPadding),
            )

        rowIndex == 0 && columnIndex == 1 ->
            Text(
                text = text,
                style = tableStyle.bodyTextStyle.copy(fontSize = 12.sp, lineHeight = 16.sp),
                onTextLayout = { onSmallBaseline(it.firstBaseline) },
                modifier = Modifier.testTag("small_text").padding(tableStyle.cellPadding),
            )

        rowIndex == 1 && columnIndex == 0 ->
            Text(
                text = text,
                style = tableStyle.bodyTextStyle,
                modifier = Modifier.testTag("row1_text").padding(tableStyle.cellPadding),
            )

        else ->
            Box(
                modifier = Modifier.testTag("row1_box").size(16.dp).background(Color.Magenta),
            )
    }
}
