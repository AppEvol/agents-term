package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.AlignmentLine
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.layout.MultiContentMeasurePolicy
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.MdAlign
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.theme.horizontalFadingEdges
import com.appevol.agentsterm.ui.theme.themedCorner
import java.util.LinkedHashMap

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
data class MarkdownTableLayoutConfig(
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
data class MarkdownTableStyle(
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

internal fun TextStyle.withoutPaintColors(): TextStyle =
    if (color == Color.Unspecified && background == Color.Unspecified) {
        this
    } else {
        copy(color = Color.Unspecified, background = Color.Unspecified)
    }

private const val CELL_WIDTH_SHIFT = 32
private const val CELL_WIDTH_MASK = 0xFFFFFFFFL

/** Packs non-negative cell `(maxWidthPx, minWidthPx)` into one primitive `Long`. */
internal fun packCellIntrinsics(maxWidthPx: Int, minWidthPx: Int): Long =
    (maxWidthPx.toLong() shl CELL_WIDTH_SHIFT) or (minWidthPx.toLong() and CELL_WIDTH_MASK)

/** Unpacks `maxWidthPx` from a [packCellIntrinsics] value. */
internal fun unpackMaxWidthPx(packed: Long): Int = (packed ushr CELL_WIDTH_SHIFT).toInt()

/** Unpacks `minWidthPx` from a [packCellIntrinsics] value. */
internal fun unpackMinWidthPx(packed: Long): Int = packed.toInt()

/**
 * Pure geometry and typography subset of [MarkdownTableStyle] that affects computed column widths.
 *
 * Strips paint-only tokens (`headerBackground`, `borderColor`, `borderWidth`, `cornerRadius`, and
 * text paint colors) so theme color switches reuse cached column widths without re-measuring cell
 * intrinsics.
 */
@Immutable
internal data class TableMetricsKey(
    val headerTextStyle: TextStyle,
    val bodyTextStyle: TextStyle,
    val cellPadding: PaddingValues,
    val layoutConfig: MarkdownTableLayoutConfig,
) {
    companion object {
        fun from(tableStyle: MarkdownTableStyle): TableMetricsKey =
            TableMetricsKey(
                headerTextStyle = tableStyle.headerTextStyle.withoutPaintColors(),
                bodyTextStyle = tableStyle.bodyTextStyle.withoutPaintColors(),
                cellPadding = tableStyle.cellPadding,
                layoutConfig = tableStyle.layoutConfig,
            )
    }
}

/**
 * Bounded LRU cache of computed column widths ([IntArray]) and per-cell intrinsic widths for
 * default-rendered [MarkdownTable]s.
 *
 * Table-level entries are keyed by value-stable [MdBlock.Table] (using its O(1) memoized hashCode
 * with `===` fast-path and structural `==` fallback), available parent width in pixels, display
 * density, font scale, and pure geometry [TableMetricsKey]. Per-cell entries cache packed
 * `(maxWidthPx << 32) | minWidthPx` intrinsic measurements so streaming tables that append rows
 * reuse already-measured rows in O(1) without reconstructing `MultiParagraphIntrinsics`. Owned per
 * tab by [MarkdownRenderCache] so tab eviction releases entries deterministically without weak
 * references or process-global state.
 */
class MarkdownTableColumnWidthCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxCellEntries: Int = DEFAULT_MAX_CELL_ENTRIES,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxCellEntries > 0) { "maxCellEntries must be positive" }
    }

    private val map =
        object : LinkedHashMap<CacheKey, IntArray>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<CacheKey, IntArray>?,
            ): Boolean = size > maxEntries
        }

    private val cellIntrinsicsMap =
        object : LinkedHashMap<CellIntrinsicsKey, Long>(CELL_INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<CellIntrinsicsKey, Long>?,
            ): Boolean = size > maxCellEntries
        }

    /** Number of cache hits; exposed for tests. */
    var hitCount: Int = 0
        private set

    /** Number of cache misses (fresh column-width measurements); exposed for tests. */
    var missCount: Int = 0
        private set

    /** Current number of cached entries; exposed for tests. */
    val size: Int
        get() = synchronized(this) { map.size }

    /** Number of per-cell intrinsics cache hits; exposed for tests. */
    internal var cellIntrinsicsHitCount: Int = 0
        private set

    /** Number of per-cell intrinsics cache misses; exposed for tests. */
    internal var cellIntrinsicsMissCount: Int = 0
        private set

    /** Current number of cached per-cell intrinsics entries; exposed for tests. */
    internal val cellIntrinsicsSize: Int
        get() = synchronized(this) { cellIntrinsicsMap.size }

    fun getOrCompute(
        table: MdBlock.Table,
        availableWidthPx: Int,
        density: Float,
        fontScale: Float,
        tableStyle: MarkdownTableStyle,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        compute: () -> IntArray,
    ): IntArray =
        getOrCompute(
            table = table,
            availableWidthPx = availableWidthPx,
            density = density,
            fontScale = fontScale,
            metricsKey = TableMetricsKey.from(tableStyle),
            layoutDirection = layoutDirection,
            compute = compute,
        )

    internal fun getOrCompute(
        table: MdBlock.Table,
        availableWidthPx: Int,
        density: Float,
        fontScale: Float,
        metricsKey: TableMetricsKey,
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        compute: () -> IntArray,
    ): IntArray {
        val key =
            CacheKey(
                table = table,
                availableWidthPx = availableWidthPx,
                density = density,
                fontScale = fontScale,
                metricsKey = metricsKey,
                layoutDirection = layoutDirection,
            )
        synchronized(this) {
            map[key]?.let { cached ->
                hitCount++
                return cached
            }
        }
        val computed = compute()
        synchronized(this) {
            missCount++
            map[key] = computed
        }
        return computed
    }

    fun getOrComputeCellIntrinsics(
        text: AnnotatedString,
        resolvedTextStyle: TextStyle,
        density: Float,
        fontScale: Float,
        layoutDirection: LayoutDirection,
        compute: () -> Long,
    ): Long {
        val key =
            CellIntrinsicsKey(
                text = text,
                resolvedTextStyle = resolvedTextStyle,
                density = density,
                fontScale = fontScale,
                layoutDirection = layoutDirection,
            )
        synchronized(this) {
            cellIntrinsicsMap[key]?.let { cached ->
                cellIntrinsicsHitCount++
                return cached
            }
        }
        val computed = compute()
        synchronized(this) {
            cellIntrinsicsMissCount++
            cellIntrinsicsMap[key] = computed
        }
        return computed
    }

    fun clear() {
        synchronized(this) {
            map.clear()
            hitCount = 0
            missCount = 0
            cellIntrinsicsMap.clear()
            cellIntrinsicsHitCount = 0
            cellIntrinsicsMissCount = 0
        }
    }

    private class CacheKey(
        private val table: MdBlock.Table,
        private val availableWidthPx: Int,
        private val density: Float,
        private val fontScale: Float,
        private val metricsKey: TableMetricsKey,
        private val layoutDirection: LayoutDirection,
    ) {
        private val cachedHashCode: Int = computeHashCode()

        private fun computeHashCode(): Int {
            var result = table.hashCode()
            result = 31 * result + availableWidthPx
            result = 31 * result + density.hashCode()
            result = 31 * result + fontScale.hashCode()
            result = 31 * result + metricsKey.hashCode()
            result = 31 * result + layoutDirection.hashCode()
            return result
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CacheKey) return false
            if (cachedHashCode != other.cachedHashCode) return false
            return availableWidthPx == other.availableWidthPx &&
                density == other.density &&
                fontScale == other.fontScale &&
                layoutDirection == other.layoutDirection &&
                metricsKey == other.metricsKey &&
                (table === other.table || table == other.table)
        }

        override fun hashCode(): Int = cachedHashCode
    }

    private class CellIntrinsicsKey(
        private val text: AnnotatedString,
        private val resolvedTextStyle: TextStyle,
        private val density: Float,
        private val fontScale: Float,
        private val layoutDirection: LayoutDirection,
    ) {
        private val cachedHashCode: Int = computeHashCode()

        private fun computeHashCode(): Int {
            var result = text.hashCode()
            result = 31 * result + resolvedTextStyle.hashCode()
            result = 31 * result + density.hashCode()
            result = 31 * result + fontScale.hashCode()
            result = 31 * result + layoutDirection.hashCode()
            return result
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is CellIntrinsicsKey) return false
            if (cachedHashCode != other.cachedHashCode) return false
            return density == other.density &&
                fontScale == other.fontScale &&
                layoutDirection == other.layoutDirection &&
                (resolvedTextStyle === other.resolvedTextStyle ||
                    resolvedTextStyle == other.resolvedTextStyle) &&
                (text === other.text || text == other.text)
        }

        override fun hashCode(): Int = cachedHashCode
    }

    companion object {
        private const val DEFAULT_MAX_ENTRIES = 128
        private const val DEFAULT_MAX_CELL_ENTRIES = 2048
        private const val INITIAL_CAPACITY = 64
        private const val CELL_INITIAL_CAPACITY = 128
        private const val LOAD_FACTOR = 0.75f
    }
}

val LocalMarkdownTableColumnWidthCache =
    staticCompositionLocalOf<MarkdownTableColumnWidthCache?> { null }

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
 * A GitHub-style Markdown table. Default cell rendering runs through a flattened single-pass layout
 * with column-width caching; custom [headerCell] or [bodyCell] renderers delegate to
 * [MarkdownTableLayout] so arbitrary multi-node or empty cells stay aligned.
 */
@Composable
internal fun MarkdownTable(
    table: MdBlock.Table,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    tableStyle: MarkdownTableStyle = rememberMarkdownTableStyle(style),
    leafPath: String = "",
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
    if (
        headerCell === DefaultMarkdownTableHeaderCell && bodyCell === DefaultMarkdownTableBodyCell
    ) {
        DefaultMarkdownTable(
            table = table,
            style = style,
            tableStyle = tableStyle,
            leafPath = leafPath,
            modifier = modifier,
        )
        return
    }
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

@Composable
private fun DefaultMarkdownTable(
    table: MdBlock.Table,
    style: MarkdownStyle,
    tableStyle: MarkdownTableStyle,
    modifier: Modifier = Modifier,
    leafPath: String = "",
) {
    val columnCount = table.header.cells.size
    val bodyRowCount = table.rows.size
    val totalRows = 1 + bodyRowCount
    val cellCount = totalRows * columnCount
    val renderCache = LocalMarkdownRenderCache.current
    val columnWidthCache =
        LocalMarkdownTableColumnWidthCache.current
            ?: renderCache?.tableColumnWidthCache
            ?: remember { MarkdownTableColumnWidthCache() }
    val inlineCache = LocalInlineTextCache.current ?: renderCache?.inlineTextCache
    val metricsKey = remember(tableStyle) { TableMetricsKey.from(tableStyle) }
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val layoutDirection = LocalLayoutDirection.current
    val availableWidthHolder = remember { AvailableWidthHolder() }
    val gridMetricsState = remember { mutableStateOf<TableGridMetrics?>(null) }
    val cellPaddingModifier =
        remember(tableStyle.cellPadding) { Modifier.padding(tableStyle.cellPadding) }
    val shape = themedCorner(tableStyle.cornerRadius)
    val scrollState = rememberScrollState()
    val chromeModifier =
        remember(
            availableWidthHolder,
            gridMetricsState,
            shape,
            scrollState,
            tableStyle.headerBackground,
            tableStyle.borderColor,
            tableStyle.borderWidth,
        ) {
            Modifier.tableContainer(
                availableWidthHolder = availableWidthHolder,
                gridMetricsState = gridMetricsState,
                shape = shape,
                scrollState = scrollState,
                headerBackground = tableStyle.headerBackground,
                borderColor = tableStyle.borderColor,
                borderWidth = tableStyle.borderWidth,
            )
        }
    val tableModifier = modifier.then(chromeModifier)

    val measurePolicy =
        remember(
            table,
            style,
            tableStyle,
            metricsKey,
            columnCount,
            bodyRowCount,
            columnWidthCache,
            inlineCache,
            fontFamilyResolver,
            layoutDirection,
        ) {
            MeasurePolicy { measurables, _ ->
                val available = availableWidthHolder.widthPx
                val widths =
                    columnWidthCache.getOrCompute(
                        table = table,
                        availableWidthPx = available,
                        density = density,
                        fontScale = fontScale,
                        metricsKey = metricsKey,
                        layoutDirection = layoutDirection,
                    ) {
                        computeTableColumnWidths(
                            table = table,
                            availableWidthPx = available,
                            style = style,
                            tableStyle = tableStyle,
                            fontFamilyResolver = fontFamilyResolver,
                            layoutDirection = layoutDirection,
                            inlineCache = inlineCache,
                            columnWidthCache = columnWidthCache,
                        )
                    }
                val cellPlaceables =
                    Array(cellCount) { index ->
                        measurables[index].measure(
                            Constraints.fixedWidth(widths[index % columnCount]),
                        )
                    }
                val cellHeights = IntArray(cellCount) { index -> cellPlaceables[index].height }
                val cellBaselines =
                    IntArray(cellCount) { index -> cellPlaceables[index][FirstBaseline] }
                val rowMetrics = tableRowMetrics(totalRows, columnCount, cellHeights, cellBaselines)
                val width = widths.sum()
                val height = rowMetrics.rowHeights.sum()
                val line = tableStyle.borderWidth.roundToPx()
                updateGridMetrics(
                    gridMetricsState,
                    widths,
                    rowMetrics.rowHeights,
                    width,
                    height,
                    line,
                )
                layout(width, height) {
                    var y = 0
                    for (row in 0 until totalRows) {
                        var x = 0
                        val rowOffset = row * columnCount
                        for (column in 0 until columnCount) {
                            val cell = rowOffset + column
                            cellPlaceables[cell].place(x, y + rowMetrics.cellTopOffsets[cell])
                            x += widths[column]
                        }
                        y += rowMetrics.rowHeights[row]
                    }
                }
            }
        }

    Layout(
        modifier = tableModifier,
        content = {
            val alignments = table.alignments
            val headerCells = table.header.cells
            for (column in 0 until columnCount) {
                val align = (alignments.getOrNull(column) ?: MdAlign.Start).toTextAlign()
                MarkdownInlineText(
                    content = headerCells.getOrNull(column).orEmpty(),
                    textStyle = tableStyle.headerTextStyle,
                    style = style,
                    textAlign = align,
                    leafKey = childMarkdownLeafPath(leafPath, "h$column"),
                    modifier = cellPaddingModifier,
                )
            }
            val rows = table.rows
            for (row in 0 until bodyRowCount) {
                val rowCells = rows[row].cells
                for (column in 0 until columnCount) {
                    val align = (alignments.getOrNull(column) ?: MdAlign.Start).toTextAlign()
                    MarkdownInlineText(
                        content = rowCells.getOrNull(column).orEmpty(),
                        textStyle = tableStyle.bodyTextStyle,
                        style = style,
                        textAlign = align,
                        leafKey = childMarkdownLeafPath(leafPath, "r${row}c$column"),
                        modifier = cellPaddingModifier,
                    )
                }
            }
        },
        measurePolicy = measurePolicy,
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
 * `BoxWithConstraints` or snapshot-state double measurement), sizes columns from cell intrinsics
 * via [tableColumnWidths], aligns each row on a common [FirstBaseline], and paints the header
 * backdrop and grid dividers in `drawBehind`.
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
    val availableWidthHolder = remember { AvailableWidthHolder() }
    val gridMetricsState = remember { mutableStateOf<TableGridMetrics?>(null) }
    val shape = themedCorner(cornerRadius)
    val scrollState = rememberScrollState()
    val chromeModifier =
        remember(
            availableWidthHolder,
            gridMetricsState,
            shape,
            scrollState,
            headerBackground,
            borderColor,
            borderWidth,
        ) {
            Modifier.tableContainer(
                availableWidthHolder = availableWidthHolder,
                gridMetricsState = gridMetricsState,
                shape = shape,
                scrollState = scrollState,
                headerBackground = headerBackground,
                borderColor = borderColor,
                borderWidth = borderWidth,
            )
        }
    val tableModifier = modifier.then(chromeModifier)
    val contents =
        remember(columnCount, bodyRowCount, headerCell, bodyCell) {
            buildList<@Composable () -> Unit>(cellCount) {
                for (column in 0 until columnCount) {
                    add { headerCell(column) }
                }
                for (row in 0 until bodyRowCount) {
                    for (column in 0 until columnCount) {
                        add { bodyCell(row, column) }
                    }
                }
            }
        }
    val measurePolicy =
        remember(columnCount, bodyRowCount, borderWidth, layoutConfig) {
            MultiContentMeasurePolicy { cellGroups, _ ->
                val available = availableWidthHolder.widthPx
                val widths = measureColumnWidths(cellGroups, columnCount, available, layoutConfig)
                val cellPlaceables =
                    Array(cellCount) { index ->
                        val cellConstraints = Constraints.fixedWidth(widths[index % columnCount])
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
                val rowMetrics = tableRowMetrics(totalRows, columnCount, cellHeights, cellBaselines)
                val width = widths.sum()
                val height = rowMetrics.rowHeights.sum()
                val line = borderWidth.roundToPx()
                updateGridMetrics(
                    gridMetricsState,
                    widths,
                    rowMetrics.rowHeights,
                    width,
                    height,
                    line,
                )
                layout(width, height) {
                    var y = 0
                    for (row in 0 until totalRows) {
                        var x = 0
                        val rowOffset = row * columnCount
                        for (column in 0 until columnCount) {
                            val cell = rowOffset + column
                            val cellY = y + rowMetrics.cellTopOffsets[cell]
                            for (placeable in cellPlaceables[cell]) {
                                placeable.place(x, cellY)
                            }
                            x += widths[column]
                        }
                        y += rowMetrics.rowHeights[row]
                    }
                }
            }
        }
    Layout(
        contents = contents,
        modifier = tableModifier,
        measurePolicy = measurePolicy,
    )
}

private class AvailableWidthHolder {
    var widthPx: Int = 0
}

private class TableGridMetrics(
    val columnWidths: IntArray,
    val rowHeights: IntArray,
    val tableWidth: Int,
    val tableHeight: Int,
    val lineWidthPx: Int,
) {
    fun matches(
        columnWidths: IntArray,
        rowHeights: IntArray,
        tableWidth: Int,
        tableHeight: Int,
        lineWidthPx: Int,
    ): Boolean =
        this.tableWidth == tableWidth &&
            this.tableHeight == tableHeight &&
            this.lineWidthPx == lineWidthPx &&
            this.columnWidths.contentEquals(columnWidths) &&
            this.rowHeights.contentEquals(rowHeights)
}

private fun updateGridMetrics(
    state: MutableState<TableGridMetrics?>,
    columnWidths: IntArray,
    rowHeights: IntArray,
    tableWidth: Int,
    tableHeight: Int,
    lineWidthPx: Int,
) {
    val current = Snapshot.withoutReadObservation { state.value }
    if (
        current == null ||
            !current.matches(columnWidths, rowHeights, tableWidth, tableHeight, lineWidthPx)
    ) {
        state.value =
            TableGridMetrics(
                columnWidths = columnWidths,
                rowHeights = rowHeights,
                tableWidth = tableWidth,
                tableHeight = tableHeight,
                lineWidthPx = lineWidthPx,
            )
    }
}

private fun Modifier.tableContainer(
    availableWidthHolder: AvailableWidthHolder,
    gridMetricsState: State<TableGridMetrics?>,
    shape: Shape,
    scrollState: ScrollState,
    headerBackground: Color,
    borderColor: Color,
    borderWidth: Dp,
): Modifier =
    // Capturing maxWidth on the same LayoutNode before horizontalScroll avoids snapshot-state
    // writes during measure (single-pass layout) while still re-running the inner measure policy
    // whenever incoming width constraints change.
    this.layout { measurable, constraints ->
            availableWidthHolder.widthPx = constraints.maxWidth
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) {
                placeable.place(0, 0)
            }
        }
        .clip(shape)
        .then(
            if (borderWidth > 0.dp) Modifier.border(borderWidth, borderColor, shape) else Modifier,
        )
        .horizontalFadingEdges(scrollState)
        .horizontalScroll(scrollState)
        .drawBehind {
            drawTableChrome(
                metrics = gridMetricsState.value,
                headerBackground = headerBackground,
                borderColor = borderColor,
            )
        }

private fun DrawScope.drawTableChrome(
    metrics: TableGridMetrics?,
    headerBackground: Color,
    borderColor: Color,
) {
    if (metrics == null) return
    val width = metrics.tableWidth.toFloat()
    val height = metrics.tableHeight.toFloat()
    if (width <= 0f || height <= 0f) return

    val headerHeight = metrics.rowHeights[0].toFloat()
    if (headerHeight > 0f) {
        drawRect(
            color = headerBackground,
            topLeft = Offset.Zero,
            size = Size(width, headerHeight),
        )
    }

    val line = metrics.lineWidthPx
    if (line <= 0) return
    val lineF = line.toFloat()

    var y = 0
    val rowHeights = metrics.rowHeights
    for (row in 0 until rowHeights.size - 1) {
        y += rowHeights[row]
        drawRect(
            color = borderColor,
            topLeft = Offset(0f, y.toFloat()),
            size = Size(width, lineF),
        )
    }

    var x = 0
    val columnWidths = metrics.columnWidths
    for (column in 0 until columnWidths.size - 1) {
        x += columnWidths[column]
        drawRect(
            color = borderColor,
            topLeft = Offset(x.toFloat(), 0f),
            size = Size(lineF, height),
        )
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
                if (wanted > max[column]) max[column] = wanted
                // Wrapping a short cell into a sliver gains nothing: keep it whole up to minColumn.
                val minCandidate = maxOf(narrowest, minOf(wanted, minColumn))
                if (minCandidate > min[column]) min[column] = minCandidate
            }
        }
        finalizeTableColumnWidths(min, max, maxColumn, available, layoutConfig)
    }

internal fun Density.finalizeTableColumnWidths(
    min: IntArray,
    max: IntArray,
    maxColumn: Int,
    available: Int,
    layoutConfig: MarkdownTableLayoutConfig,
): IntArray {
    for (column in min.indices) {
        max[column] = minOf(max[column], maxColumn)
        min[column] = minOf(min[column], max[column])
    }
    return tableColumnWidths(min, max, available, layoutConfig.scrollColumnWidth.roundToPx())
}
