package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.theme.themedCorner

private val DefaultCellPaddingHorizontal = 10.dp
private val DefaultCellPaddingVertical = 7.dp
private val DefaultCellPadding =
    PaddingValues(horizontal = DefaultCellPaddingHorizontal, vertical = DefaultCellPaddingVertical)
private val DefaultMinColumnWidth = 56.dp
private val DefaultMaxColumnWidth = 260.dp
private val DefaultScrollColumnWidth = 180.dp
private val DefaultBorderWidth = 1.dp
private val DefaultCornerRadius = 8.dp
private val DefaultCellFontSize = 14.sp
private val DefaultCellLineHeight = 20.sp

/**
 * Column sizing limits for [MarkdownTableLayout].
 *
 * - [minColumnWidth]: short cells stay whole up to this width rather than wrapping into slivers.
 * - [maxColumnWidth]: upper bound on any single column's width.
 * - [scrollColumnWidth]: target width per column when the table overflows and scrolls sideways.
 */
@Immutable
internal data class MarkdownTableLayoutConfig(
    val minColumnWidth: Dp = DefaultMinColumnWidth,
    val maxColumnWidth: Dp = DefaultMaxColumnWidth,
    val scrollColumnWidth: Dp = DefaultScrollColumnWidth,
) {
    init {
        require(minColumnWidth >= 0.dp) { "minColumnWidth must be non-negative" }
        require(maxColumnWidth >= minColumnWidth) { "maxColumnWidth must be >= minColumnWidth" }
        require(scrollColumnWidth >= 0.dp) { "scrollColumnWidth must be non-negative" }
    }
}

private val DefaultLayoutConfig = MarkdownTableLayoutConfig()

/** Visual styling, cell typography, and column sizing configuration for [MarkdownTable]. */
@Immutable
internal data class MarkdownTableStyle(
    val headerTextStyle: TextStyle,
    val bodyTextStyle: TextStyle,
    val headerBackground: Color,
    val borderColor: Color,
    val cellPadding: PaddingValues = DefaultCellPadding,
    val borderWidth: Dp = DefaultBorderWidth,
    val cornerRadius: Dp = DefaultCornerRadius,
    val layoutConfig: MarkdownTableLayoutConfig = DefaultLayoutConfig,
) {
    init {
        require(borderWidth >= 0.dp) { "borderWidth must be non-negative" }
        require(cornerRadius >= 0.dp) { "cornerRadius must be non-negative" }
    }
}

/** Style context exposed to [MarkdownTable] header and body cell renderers. */
@Immutable
internal data class MarkdownTableCellScope(
    val style: MarkdownStyle,
    val tableStyle: MarkdownTableStyle,
)

/** Builds and remembers the default [MarkdownTableStyle] derived from [style]. */
@Composable
internal fun rememberMarkdownTableStyle(
    style: MarkdownStyle,
    cellPadding: PaddingValues = DefaultCellPadding,
    borderWidth: Dp = DefaultBorderWidth,
    cornerRadius: Dp = DefaultCornerRadius,
    layoutConfig: MarkdownTableLayoutConfig = DefaultLayoutConfig,
): MarkdownTableStyle =
    remember(
        style.body,
        style.headerBackground,
        style.outlineColor,
        cellPadding,
        borderWidth,
        cornerRadius,
        layoutConfig,
    ) {
        val bodyTextStyle =
            style.body.copy(fontSize = DefaultCellFontSize, lineHeight = DefaultCellLineHeight)
        val headerTextStyle = bodyTextStyle.copy(fontWeight = FontWeight.SemiBold)
        MarkdownTableStyle(
            headerTextStyle = headerTextStyle,
            bodyTextStyle = bodyTextStyle,
            headerBackground = style.headerBackground,
            borderColor = style.outlineColor,
            cellPadding = cellPadding,
            borderWidth = borderWidth,
            cornerRadius = cornerRadius,
            layoutConfig = layoutConfig,
        )
    }

/** Maps a Markdown column alignment to Compose [TextAlign]. */
internal fun MdAlign.toTextAlign(): TextAlign =
    when (this) {
        MdAlign.Center -> TextAlign.Center
        MdAlign.End -> TextAlign.End
        MdAlign.Start -> TextAlign.Start
    }

/** Maps a Markdown column alignment to Compose [Alignment.Horizontal] for custom non-text cells. */
internal fun MdAlign.toHorizontalAlignment(): Alignment.Horizontal =
    when (this) {
        MdAlign.Center -> Alignment.CenterHorizontally
        MdAlign.End -> Alignment.End
        MdAlign.Start -> Alignment.Start
    }

/**
 * Column widths for a table that has [available] pixels, the way browsers size an HTML table (CSS
 * 2.1 "automatic table layout"). [min] is the narrowest each column can be without breaking a word,
 * [max] is its width with every cell on one line.
 *
 * - Everything fits on one line per cell: each column is as wide as its content.
 * - Otherwise cells wrap, and the columns share the width in proportion to how much each wants.
 * - Not even the narrowest layout fits: the caller scrolls sideways. Width is then no longer
 *   scarce, so a column is as wide as its content up to [scrollColumn], instead of squeezed.
 */
internal fun tableColumnWidths(
    min: IntArray,
    max: IntArray,
    available: Int,
    scrollColumn: Int,
): IntArray {
    require(min.size == max.size) { "min and max must have the same column count" }
    if (min.isEmpty()) return IntArray(0)
    val minTotal = min.sum()
    val maxTotal = max.sum()
    return when {
        maxTotal <= available -> max.copyOf()

        minTotal >= available ->
            IntArray(min.size) { max[it].coerceAtMost(maxOf(min[it], scrollColumn)) }

        else -> {
            val spare = (available - minTotal).toFloat() / (maxTotal - minTotal)
            IntArray(min.size) { min[it] + ((max[it] - min[it]) * spare).toInt() }
        }
    }
}

/** Per-cell vertical placement offsets and resulting per-row heights for a measured table grid. */
internal class TableRowMetrics(
    val cellTopOffsets: IntArray,
    val rowHeights: IntArray,
)

/**
 * Computes per-cell vertical offsets and row heights from measured cell heights and [FirstBaseline]
 * positions. Cells that report a baseline align on a shared baseline per row (so inline code and
 * plain text sit cleanly on the same line); cells without a baseline ([AlignmentLine.Unspecified])
 * stay top-aligned without inflating the row height.
 */
internal fun tableRowMetrics(
    rowCount: Int,
    columnCount: Int,
    cellHeights: IntArray,
    cellBaselines: IntArray,
): TableRowMetrics {
    val cellCount = rowCount * columnCount
    require(cellHeights.size == cellCount && cellBaselines.size == cellCount) {
        "cellHeights and cellBaselines must have $cellCount entries"
    }
    val rowBaselines =
        IntArray(rowCount) { row ->
            var maxBaseline = 0
            for (column in 0 until columnCount) {
                val baseline = cellBaselines[row * columnCount + column]
                if (baseline != AlignmentLine.Unspecified && baseline > maxBaseline) {
                    maxBaseline = baseline
                }
            }
            maxBaseline
        }
    val cellTopOffsets =
        IntArray(cellCount) { cell ->
            val baseline = cellBaselines[cell]
            if (baseline == AlignmentLine.Unspecified) {
                0
            } else {
                rowBaselines[cell / columnCount] - baseline
            }
        }
    val rowHeights =
        IntArray(rowCount) { row ->
            var maxHeight = 0
            for (column in 0 until columnCount) {
                val cell = row * columnCount + column
                val cellBottom = cellTopOffsets[cell] + cellHeights[cell]
                if (cellBottom > maxHeight) maxHeight = cellBottom
            }
            maxHeight
        }
    return TableRowMetrics(cellTopOffsets = cellTopOffsets, rowHeights = rowHeights)
}

private val DefaultMarkdownTableHeaderCell:
    @Composable
    MarkdownTableCellScope.(columnIndex: Int, content: List<MdInline>, alignment: MdAlign) -> Unit =
    { _, content, alignment ->
        MarkdownTableHeaderCell(
            content = content,
            alignment = alignment,
            tableStyle = tableStyle,
            style = style,
        )
    }

private val DefaultMarkdownTableBodyCell:
    @Composable
    MarkdownTableCellScope.(
        rowIndex: Int,
        columnIndex: Int,
        content: List<MdInline>,
        alignment: MdAlign,
    ) -> Unit =
    { _, _, content, alignment ->
        MarkdownTableBodyCell(
            content = content,
            alignment = alignment,
            tableStyle = tableStyle,
            style = style,
        )
    }

/**
 * A GitHub-style Markdown table. It delegates grid sizing, baseline alignment, scrolling, and
 * border chrome to [MarkdownTableLayout], while delegating cell rendering to [headerCell] and
 * [bodyCell] so either side can be customized independently.
 */
@Composable
internal fun MarkdownTable(
    table: MdBlock.Table,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    tableStyle: MarkdownTableStyle = rememberMarkdownTableStyle(style),
    headerCell:
        @Composable
        MarkdownTableCellScope.(
            columnIndex: Int,
            content: List<MdInline>,
            alignment: MdAlign,
        ) -> Unit =
        DefaultMarkdownTableHeaderCell,
    bodyCell:
        @Composable
        MarkdownTableCellScope.(
            rowIndex: Int,
            columnIndex: Int,
            content: List<MdInline>,
            alignment: MdAlign,
        ) -> Unit =
        DefaultMarkdownTableBodyCell,
) {
    val columnCount = table.header.cells.size
    if (columnCount == 0) return
    val cellScope =
        remember(style, tableStyle) {
            MarkdownTableCellScope(style = style, tableStyle = tableStyle)
        }
    MarkdownTableLayout(
        columnCount = columnCount,
        bodyRowCount = table.rows.size,
        headerBackground = tableStyle.headerBackground,
        borderColor = tableStyle.borderColor,
        modifier = modifier,
        borderWidth = tableStyle.borderWidth,
        cornerRadius = tableStyle.cornerRadius,
        layoutConfig = tableStyle.layoutConfig,
        headerCell = { columnIndex ->
            cellScope.headerCell(
                columnIndex,
                table.header.cells.getOrNull(columnIndex).orEmpty(),
                table.alignments.getOrNull(columnIndex) ?: MdAlign.Start,
            )
        },
        bodyCell = { rowIndex, columnIndex ->
            cellScope.bodyCell(
                rowIndex,
                columnIndex,
                // A row may have fewer cells than the header.
                table.rows[rowIndex].cells.getOrNull(columnIndex).orEmpty(),
                table.alignments.getOrNull(columnIndex) ?: MdAlign.Start,
            )
        },
    )
}

/** Default renderer for a Markdown table header cell. */
@Composable
internal fun MarkdownTableHeaderCell(
    content: List<MdInline>,
    alignment: MdAlign,
    tableStyle: MarkdownTableStyle,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    MarkdownTableCell(
        content = content,
        textStyle = tableStyle.headerTextStyle,
        alignment = alignment,
        cellPadding = tableStyle.cellPadding,
        style = style,
        modifier = modifier,
    )
}

/** Default renderer for a Markdown table body cell. */
@Composable
internal fun MarkdownTableBodyCell(
    content: List<MdInline>,
    alignment: MdAlign,
    tableStyle: MarkdownTableStyle,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    MarkdownTableCell(
        content = content,
        textStyle = tableStyle.bodyTextStyle,
        alignment = alignment,
        cellPadding = tableStyle.cellPadding,
        style = style,
        modifier = modifier,
    )
}

/**
 * Renders a single table cell with inline Markdown formatting, alignment, wrapping, and padding.
 */
@Composable
internal fun MarkdownTableCell(
    content: List<MdInline>,
    textStyle: TextStyle,
    alignment: MdAlign,
    cellPadding: PaddingValues,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
) {
    MarkdownInlineText(
        content = content,
        textStyle = textStyle,
        style = style,
        textAlign = alignment.toTextAlign(),
        modifier = modifier.padding(cellPadding),
    )
}

/**
 * Pure table grid layout and chrome: captures parent width before horizontal scrolling (without
 * `BoxWithConstraints`), sizes columns from cell intrinsics via [tableColumnWidths], aligns each
 * row on a common [FirstBaseline], and draws the header backdrop and grid dividers.
 */
@Composable
internal fun MarkdownTableLayout(
    columnCount: Int,
    bodyRowCount: Int,
    headerBackground: Color,
    borderColor: Color,
    modifier: Modifier = Modifier,
    borderWidth: Dp = DefaultBorderWidth,
    cornerRadius: Dp = DefaultCornerRadius,
    layoutConfig: MarkdownTableLayoutConfig = DefaultLayoutConfig,
    headerCell: @Composable (columnIndex: Int) -> Unit,
    bodyCell: @Composable (rowIndex: Int, columnIndex: Int) -> Unit,
) {
    if (columnCount <= 0) return
    require(bodyRowCount >= 0) { "bodyRowCount must be non-negative" }
    val totalRows = 1 + bodyRowCount
    val cellCount = totalRows * columnCount
    val shape = themedCorner(cornerRadius)
    // Capture the parent's max width before horizontalScroll replaces it with Infinity, without
    // using BoxWithConstraints (whose layout-phase subcomposition blocks LazyColumn prefetching).
    // Backing this with snapshot state invalidates inner Layout measurement on width resizes.
    val availableWidthState = remember { mutableIntStateOf(0) }
    val contents =
        remember(columnCount, bodyRowCount, headerCell, bodyCell, headerBackground, borderColor) {
            buildList<@Composable () -> Unit>(cellCount + 3) {
                for (column in 0 until columnCount) {
                    add { headerCell(column) }
                }
                for (row in 0 until bodyRowCount) {
                    for (column in 0 until columnCount) {
                        add { bodyCell(row, column) }
                    }
                }
                add { Box(Modifier.background(headerBackground)) }
                add { repeat(totalRows - 1) { Box(Modifier.background(borderColor)) } }
                add { repeat(columnCount - 1) { Box(Modifier.background(borderColor)) } }
            }
        }
    Layout(
        modifier = modifier,
        content = {
            Box(
                modifier =
                    Modifier.clip(shape)
                        .then(
                            if (borderWidth > 0.dp) Modifier.border(borderWidth, borderColor, shape)
                            else Modifier,
                        )
                        .horizontalScroll(rememberScrollState()),
            ) {
                Layout(contents = contents) { measurables, _ ->
                    val available = availableWidthState.intValue
                    val cellGroups = measurables.subList(0, cellCount)
                    val headerBackgroundMeasurable = measurables[cellCount].single()
                    val rowLines = measurables[cellCount + 1]
                    val columnLines = measurables[cellCount + 2]

                    val widths =
                        measureColumnWidths(cellGroups, columnCount, available, layoutConfig)
                    val cellPlaceables =
                        Array(cellCount) { index ->
                            val cellConstraints =
                                Constraints.fixedWidth(widths[index % columnCount])
                            cellGroups[index].map { it.measure(cellConstraints) }
                        }
                    val cellHeights =
                        IntArray(cellCount) { index ->
                            cellPlaceables[index].maxOfOrNull { it.height } ?: 0
                        }
                    val cellBaselines =
                        IntArray(cellCount) { index ->
                            var baseline = AlignmentLine.Unspecified
                            for (placeable in cellPlaceables[index]) {
                                val line = placeable[FirstBaseline]
                                if (line != AlignmentLine.Unspecified) {
                                    baseline =
                                        if (baseline == AlignmentLine.Unspecified) line
                                        else minOf(baseline, line)
                                }
                            }
                            baseline
                        }
                    val rowMetrics =
                        tableRowMetrics(totalRows, columnCount, cellHeights, cellBaselines)
                    val width = widths.sum()
                    val height = rowMetrics.rowHeights.sum()
                    val line = borderWidth.roundToPx()

                    val header =
                        headerBackgroundMeasurable.measure(
                            Constraints.fixed(width, rowMetrics.rowHeights[0]),
                        )
                    val horizontal = rowLines.map { it.measure(Constraints.fixed(width, line)) }
                    val vertical = columnLines.map { it.measure(Constraints.fixed(line, height)) }

                    layout(width, height) {
                        header.place(0, 0, zIndex = -1f)
                        var y = 0
                        for (row in 0 until totalRows) {
                            var x = 0
                            for (column in 0 until columnCount) {
                                val cell = row * columnCount + column
                                val cellY = y + rowMetrics.cellTopOffsets[cell]
                                for (placeable in cellPlaceables[cell]) {
                                    placeable.place(x, cellY)
                                }
                                x += widths[column]
                            }
                            y += rowMetrics.rowHeights[row]
                            horizontal.getOrNull(row)?.place(0, y)
                        }
                        var x = 0
                        for (column in 0 until columnCount - 1) {
                            x += widths[column]
                            vertical[column].place(x, 0)
                        }
                    }
                }
            }
        },
    ) { measurables, constraints ->
        val maxWidth = constraints.maxWidth
        if (Snapshot.withoutReadObservation { availableWidthState.intValue } != maxWidth) {
            availableWidthState.intValue = maxWidth
        }
        val placeable = measurables[0].measure(constraints)
        layout(placeable.width, placeable.height) {
            placeable.place(0, 0)
        }
    }
}

private fun Density.measureColumnWidths(
    cellGroups: List<List<Measurable>>,
    columnCount: Int,
    available: Int,
    layoutConfig: MarkdownTableLayoutConfig,
): IntArray =
    appTrace(AppTrace.MARKDOWN_TABLE_MEASURE) {
        val minColumn = layoutConfig.minColumnWidth.roundToPx()
        val maxColumn = layoutConfig.maxColumnWidth.roundToPx()
        val min = IntArray(columnCount)
        val max = IntArray(columnCount)
        cellGroups.forEachIndexed { index, group ->
            val column = index % columnCount
            for (cell in group) {
                // One extra pixel: a text measured at exactly its intrinsic width can still wrap,
                // because the intrinsic width is rounded.
                val wanted = cell.maxIntrinsicWidth(Constraints.Infinity) + 1
                val narrowest = cell.minIntrinsicWidth(Constraints.Infinity) + 1
                max[column] = maxOf(max[column], wanted)
                // Wrapping a short cell into a sliver gains nothing: keep it whole up to minColumn.
                min[column] = maxOf(min[column], narrowest, minOf(wanted, minColumn))
            }
        }
        for (column in 0 until columnCount) {
            max[column] = minOf(max[column], maxColumn)
            min[column] = minOf(min[column], max[column])
        }
        tableColumnWidths(min, max, available, layoutConfig.scrollColumnWidth.roundToPx())
    }
