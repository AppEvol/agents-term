package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.MultiParagraphIntrinsics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.resolveDefaults
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.markdown.MdAlign
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.markdown.MdTableRow
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.theme.themedCornerRadius
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Computes column widths directly from [table]'s cell text via [MultiParagraphIntrinsics] without
 * composing offscreen cells.
 *
 * Each cell builds a single [MultiParagraphIntrinsics] instance and reads both `maxIntrinsicWidth`
 * and `minIntrinsicWidth` from it (half the intrinsics work of probing Compose `Measurable`s
 * twice), while populating [inlineCache] for the cells it touches.
 */
internal fun Density.computeTableColumnWidths(
    table: MdBlock.Table,
    availableWidthPx: Int,
    style: MarkdownStyle,
    tableStyle: MarkdownTableStyle,
    fontFamilyResolver: FontFamily.Resolver,
    layoutDirection: LayoutDirection,
    inlineCache: InlineTextCache?,
    columnWidthCache: MarkdownTableColumnWidthCache? = null,
): IntArray =
    appTrace(AppTrace.MARKDOWN_TABLE_MEASURE) {
        val columnCount = table.header.cells.size
        if (columnCount == 0) return@appTrace IntArray(0)
        val layoutConfig = tableStyle.layoutConfig
        val minColumn = layoutConfig.minColumnWidth.roundToPx()
        val maxColumn = layoutConfig.maxColumnWidth.roundToPx()
        val horizPaddingPx =
            tableStyle.cellPadding.calculateLeftPadding(layoutDirection).roundToPx() +
                tableStyle.cellPadding.calculateRightPadding(layoutDirection).roundToPx()
        val resolvedHeaderStyle = resolveDefaults(tableStyle.headerTextStyle, layoutDirection)
        val resolvedBodyStyle = resolveDefaults(tableStyle.bodyTextStyle, layoutDirection)
        val headerStyleKey = resolvedHeaderStyle.withoutPaintColors()
        val bodyStyleKey = resolvedBodyStyle.withoutPaintColors()
        val min = IntArray(columnCount)
        val max = IntArray(columnCount)

        fun accumulateRow(
            cells: List<List<MdInline>>,
            resolvedTextStyle: TextStyle,
            styleKey: TextStyle,
        ) {
            for (column in 0 until columnCount) {
                val content = cells.getOrNull(column).orEmpty()
                val text =
                    if (content.isEmpty()) {
                        AnnotatedString("")
                    } else {
                        (inlineCache?.getOrBuild(content, style.inline)
                                ?: buildInlineTextWithMeta(content, style.inline))
                            .text
                    }
                val wanted: Int
                val narrowest: Int
                if (text.isEmpty()) {
                    wanted = horizPaddingPx + 1
                    narrowest = horizPaddingPx + 1
                } else {
                    val packed =
                        columnWidthCache?.getOrComputeCellIntrinsics(
                            text = text,
                            resolvedTextStyle = styleKey,
                            density = density,
                            fontScale = fontScale,
                            layoutDirection = layoutDirection,
                        ) {
                            measureCellIntrinsics(
                                text = text,
                                resolvedTextStyle = resolvedTextStyle,
                                density = this,
                                fontFamilyResolver = fontFamilyResolver,
                            )
                        }
                            ?: measureCellIntrinsics(
                                text = text,
                                resolvedTextStyle = resolvedTextStyle,
                                density = this,
                                fontFamilyResolver = fontFamilyResolver,
                            )
                    // One extra pixel: a text measured at exactly its intrinsic width can still
                    // wrap because the intrinsic width is rounded.
                    wanted = unpackMaxWidthPx(packed) + horizPaddingPx + 1
                    narrowest = unpackMinWidthPx(packed) + horizPaddingPx + 1
                }
                if (wanted > max[column]) max[column] = wanted
                val minCandidate = maxOf(narrowest, minOf(wanted, minColumn))
                if (minCandidate > min[column]) min[column] = minCandidate
            }
        }

        accumulateRow(table.header.cells, resolvedHeaderStyle, headerStyleKey)
        for (row in table.rows) {
            accumulateRow(row.cells, resolvedBodyStyle, bodyStyleKey)
        }
        finalizeTableColumnWidths(min, max, maxColumn, availableWidthPx, layoutConfig)
    }

private fun measureCellIntrinsics(
    text: AnnotatedString,
    resolvedTextStyle: TextStyle,
    density: Density,
    fontFamilyResolver: FontFamily.Resolver,
): Long {
    val intrinsics =
        MultiParagraphIntrinsics(
            annotatedString = text,
            style = resolvedTextStyle,
            placeholders = emptyList(),
            density = density,
            fontFamilyResolver = fontFamilyResolver,
        )
    return packCellIntrinsics(
        maxWidthPx = ceil(intrinsics.maxIntrinsicWidth).toInt(),
        minWidthPx = ceil(intrinsics.minIntrinsicWidth).toInt(),
    )
}

/** Positional metadata for one row of a virtualized Markdown table. */
@Immutable
data class VirtualizedTableRowSpec(
    val table: MdBlock.Table,
    val row: MdTableRow,
    val tableScrollKey: String,
    val isHeader: Boolean,
    val isFirstRow: Boolean,
    val isLastRow: Boolean,
)

private class RowChromeHolder {
    var columnWidths: IntArray = IntArray(0)
    var viewportWidth: Int = 0
    var rowHeight: Int = 0
    var lineWidthPx: Int = 0
}

/**
 * Renders a single row (header or body) of a top-level Markdown table as an independent
 * `LazyColumn` item.
 *
 * Column widths are computed once per [MdBlock.Table] via [computeTableColumnWidths] and cached in
 * [LocalMarkdownTableColumnWidthCache], so each row composes and measures only its own cells in
 * O(columns). Sibling rows share a [SharedHorizontalScrollState] from
 * [LocalSharedHorizontalScrollStore] so dragging sideways on any row scrolls the entire table in
 * lockstep without recomposing.
 */
@Composable
fun VirtualizedMarkdownTableRow(
    spec: VirtualizedTableRowSpec,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    tableStyle: MarkdownTableStyle = rememberMarkdownTableStyle(style),
    scrollStateOverride: SharedHorizontalScrollState? = null,
) {
    val columnCount = spec.table.header.cells.size
    if (columnCount == 0) return

    val renderCache = LocalMarkdownRenderCache.current
    val columnWidthCache =
        LocalMarkdownTableColumnWidthCache.current
            ?: renderCache?.tableColumnWidthCache
            ?: remember { MarkdownTableColumnWidthCache() }
    val inlineCache = LocalInlineTextCache.current ?: renderCache?.inlineTextCache
    val scrollStore = LocalSharedHorizontalScrollStore.current ?: renderCache?.horizontalScrollStore
    val metricsKey = remember(tableStyle) { TableMetricsKey.from(tableStyle) }
    val fontFamilyResolver = LocalFontFamilyResolver.current
    val layoutDirection = LocalLayoutDirection.current
    val scrollState =
        scrollStateOverride
            ?: remember(scrollStore, spec.tableScrollKey) {
                scrollStore?.stateFor(spec.tableScrollKey) ?: SharedHorizontalScrollState()
            }

    val effectiveCorner = themedCornerRadius(tableStyle.cornerRadius)
    val rowShape =
        remember(effectiveCorner, spec.isFirstRow, spec.isLastRow) {
            slicedRowShape(effectiveCorner, spec.isFirstRow, spec.isLastRow)
        }
    val cellPaddingModifier =
        remember(tableStyle.cellPadding) { Modifier.padding(tableStyle.cellPadding) }
    val chromeHolder = remember { RowChromeHolder() }

    val measurePolicy =
        remember(
            spec.table,
            style,
            tableStyle,
            metricsKey,
            columnCount,
            columnWidthCache,
            inlineCache,
            fontFamilyResolver,
            layoutDirection,
            scrollState,
            chromeHolder,
        ) {
            MeasurePolicy { measurables, constraints ->
                val available =
                    if (constraints.hasBoundedWidth) constraints.maxWidth else Int.MAX_VALUE
                val widths =
                    columnWidthCache.getOrCompute(
                        table = spec.table,
                        availableWidthPx = available,
                        density = density,
                        fontScale = fontScale,
                        metricsKey = metricsKey,
                        layoutDirection = layoutDirection,
                    ) {
                        computeTableColumnWidths(
                            table = spec.table,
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
                    Array(columnCount) { column ->
                        measurables[column].measure(Constraints.fixedWidth(widths[column]))
                    }
                val cellHeights = IntArray(columnCount) { column -> cellPlaceables[column].height }
                val cellBaselines =
                    IntArray(columnCount) { column -> cellPlaceables[column][FirstBaseline] }
                val rowMetrics =
                    tableRowMetrics(
                        rowCount = 1,
                        columnCount = columnCount,
                        cellHeights = cellHeights,
                        cellBaselines = cellBaselines,
                    )
                val tableWidth = widths.sum()
                val viewportWidth =
                    if (constraints.hasBoundedWidth) {
                        minOf(tableWidth, constraints.maxWidth).coerceAtLeast(constraints.minWidth)
                    } else {
                        tableWidth
                    }
                val rowHeight = rowMetrics.rowHeights[0]
                scrollState.updateBounds(
                    contentWidthPx = tableWidth,
                    viewportWidthPx = viewportWidth,
                )
                chromeHolder.columnWidths = widths
                chromeHolder.viewportWidth = viewportWidth
                chromeHolder.rowHeight = rowHeight
                chromeHolder.lineWidthPx = tableStyle.borderWidth.roundToPx()

                layout(viewportWidth, rowHeight) {
                    val scrollX = scrollState.offsetPx.roundToInt()
                    var x = -scrollX
                    for (column in 0 until columnCount) {
                        cellPlaceables[column].place(x, rowMetrics.cellTopOffsets[column])
                        x += widths[column]
                    }
                }
            }
        }

    val cellTextStyle = if (spec.isHeader) tableStyle.headerTextStyle else tableStyle.bodyTextStyle
    val alignments = spec.table.alignments
    val rowCells = spec.row.cells

    Layout(
        modifier =
            modifier
                .clip(rowShape)
                .sharedHorizontalScrollable(scrollState)
                .drawWithContent {
                    drawContent()
                    drawSlicedCardBorder(
                        isFirst = spec.isFirstRow,
                        isLast = spec.isLastRow,
                        borderColor = tableStyle.borderColor,
                        borderWidthPx = chromeHolder.lineWidthPx.toFloat(),
                        cornerRadiusPx = effectiveCorner.toPx(),
                        widthPx = chromeHolder.viewportWidth.toFloat(),
                        heightPx = chromeHolder.rowHeight.toFloat(),
                    )
                }
                .sharedHorizontalFadingEdges(scrollState)
                .drawBehind {
                    drawVirtualizedRowBackgroundAndDividers(
                        holder = chromeHolder,
                        scrollOffsetPx = scrollState.offsetPx,
                        isHeader = spec.isHeader,
                        isFirstRow = spec.isFirstRow,
                        headerBackground = tableStyle.headerBackground,
                        borderColor = tableStyle.borderColor,
                    )
                },
        content = {
            for (column in 0 until columnCount) {
                val align = (alignments.getOrNull(column) ?: MdAlign.Start).toTextAlign()
                MarkdownInlineText(
                    content = rowCells.getOrNull(column).orEmpty(),
                    textStyle = cellTextStyle,
                    style = style,
                    textAlign = align,
                    leafKey = "c$column",
                    modifier = cellPaddingModifier,
                )
            }
        },
        measurePolicy = measurePolicy,
    )
}

internal fun slicedRowShape(cornerRadius: Dp, isFirst: Boolean, isLast: Boolean): Shape =
    when {
        cornerRadius <= 0.dp -> RectangleShape
        isFirst && isLast -> RoundedCornerShape(cornerRadius)
        isFirst -> RoundedCornerShape(topStart = cornerRadius, topEnd = cornerRadius)
        isLast -> RoundedCornerShape(bottomStart = cornerRadius, bottomEnd = cornerRadius)
        else -> RectangleShape
    }

private fun DrawScope.drawVirtualizedRowBackgroundAndDividers(
    holder: RowChromeHolder,
    scrollOffsetPx: Float,
    isHeader: Boolean,
    isFirstRow: Boolean,
    headerBackground: Color,
    borderColor: Color,
) {
    val width = holder.viewportWidth.toFloat()
    val height = holder.rowHeight.toFloat()
    if (width <= 0f || height <= 0f) return

    if (isHeader) {
        drawRect(color = headerBackground, topLeft = Offset.Zero, size = Size(width, height))
    }

    val lineF = holder.lineWidthPx.toFloat()
    if (lineF <= 0f) return

    if (!isFirstRow) {
        drawRect(color = borderColor, topLeft = Offset.Zero, size = Size(width, lineF))
    }

    val widths = holder.columnWidths
    var x = 0
    for (column in 0 until widths.size - 1) {
        x += widths[column]
        val drawnX = x.toFloat() - scrollOffsetPx
        if (drawnX + lineF > 0f && drawnX < width) {
            drawRect(color = borderColor, topLeft = Offset(drawnX, 0f), size = Size(lineF, height))
        }
    }
}
