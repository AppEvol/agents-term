package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Default edge-fade depth for full-height vertical lists and scrollable panels. */
val DefaultVerticalFadeLength: Dp = 20.dp

/** Default edge-fade depth for horizontal strips, code blocks, and tables. */
val DefaultHorizontalFadeLength: Dp = 20.dp

/** Subtle edge-fade depth for compact scrollable inputs and inline trays. */
val CompactFadeLength: Dp = 14.dp

/** Edge-fade depth for compact horizontal chip/attachment strips and inline popups. */
val StripFadeLength: Dp = 16.dp

private const val OVERFLOW_RAMP_MULTIPLIER = 2f
private val FadeInColors = listOf(Color.Transparent, Color.Black)
private val FadeOutColors = listOf(Color.Black, Color.Transparent)

/**
 * Computes the rendered fade length in pixels for a given [overflowPx] past a viewport edge.
 *
 * Returns `0f` when unclipped, ramps smoothly as content scrolls past the boundary so even shallow
 * clipping feathers to transparent right at the edge without an abrupt jump, and caps at half the
 * viewport span so opposing fades never overlap.
 */
internal fun computeFadeLengthPx(
    overflowPx: Float,
    maxFadePx: Float,
    viewportSpanPx: Float,
): Float {
    if (overflowPx <= 0f || maxFadePx <= 0f || viewportSpanPx <= 0f) return 0f
    val clampedMax = maxFadePx.coerceAtMost(viewportSpanPx / 2f)
    return (overflowPx * OVERFLOW_RAMP_MULTIPLIER).coerceIn(0f, clampedMax)
}

internal fun scrollStateStartOverflowPx(scrollState: ScrollState): Float =
    if (scrollState.canScrollBackward) scrollState.value.toFloat().coerceAtLeast(0f) else 0f

internal fun scrollStateEndOverflowPx(scrollState: ScrollState): Float =
    if (scrollState.canScrollForward && scrollState.maxValue != Int.MAX_VALUE) {
        (scrollState.maxValue - scrollState.value).toFloat().coerceAtLeast(0f)
    } else {
        0f
    }

internal fun lazyListStartOverflowPx(listState: LazyListState, maxFadePx: Float): Float {
    val layoutInfo = listState.layoutInfo
    val visible = layoutInfo.visibleItemsInfo
    if (visible.isEmpty()) return 0f
    return if (layoutInfo.reverseLayout) {
        lazyListTrailingItemOverflowPx(listState, maxFadePx)
    } else {
        lazyListLeadingItemOverflowPx(listState, maxFadePx)
    }
}

internal fun lazyListEndOverflowPx(listState: LazyListState, maxFadePx: Float): Float {
    val layoutInfo = listState.layoutInfo
    val visible = layoutInfo.visibleItemsInfo
    if (visible.isEmpty()) return 0f
    return if (layoutInfo.reverseLayout) {
        lazyListLeadingItemOverflowPx(listState, maxFadePx)
    } else {
        lazyListTrailingItemOverflowPx(listState, maxFadePx)
    }
}

private fun lazyListLeadingItemOverflowPx(listState: LazyListState, maxFadePx: Float): Float {
    if (!listState.canScrollBackward) return 0f
    val layoutInfo = listState.layoutInfo
    val firstVisible = layoutInfo.visibleItemsInfo.firstOrNull() ?: return 0f
    return if (firstVisible.index > 0) {
        maxFadePx
    } else {
        (layoutInfo.viewportStartOffset - firstVisible.offset).toFloat().coerceAtLeast(0f)
    }
}

private fun lazyListTrailingItemOverflowPx(listState: LazyListState, maxFadePx: Float): Float {
    if (!listState.canScrollForward) return 0f
    val layoutInfo = listState.layoutInfo
    val lastVisible = layoutInfo.visibleItemsInfo.lastOrNull() ?: return 0f
    return if (lastVisible.index < layoutInfo.totalItemsCount - 1) {
        maxFadePx
    } else {
        val contentEnd = lastVisible.offset + lastVisible.size
        (contentEnd - layoutInfo.viewportEndOffset).toFloat().coerceAtLeast(0f)
    }
}

/**
 * Softens clipped content at the leading and trailing viewport edges of a scrollable container
 * using an alpha mask (`BlendMode.DstIn`).
 *
 * Unlike a solid-color scrim, an alpha mask dissolves content directly into whatever themed
 * backdrop, gradient, or surface sits behind it. Reading [startOverflowPx] and [endOverflowPx]
 * exclusively during the draw phase avoids recomposition and relayout during scroll, and an
 * offscreen `saveLayer` is only opened while at least one edge is overflowing.
 *
 * Place this modifier **before** `verticalScroll` / `horizontalScroll` (and **after** any outer
 * card `background` / `border`) so only the clipped inner content fades while container frames stay
 * crisp.
 */
fun Modifier.fadingEdges(
    orientation: Orientation,
    fadeLength: Dp =
        if (orientation == Orientation.Vertical) {
            DefaultVerticalFadeLength
        } else {
            DefaultHorizontalFadeLength
        },
    enabled: Boolean = true,
    startOverflowPx: () -> Float,
    endOverflowPx: () -> Float,
): Modifier =
    fadingEdgesInternal(
        orientation = orientation,
        fadeLength = fadeLength,
        enabled = enabled,
        startOverflowPx = { startOverflowPx() },
        endOverflowPx = { endOverflowPx() },
    )

/** Softens top/bottom clipped edges of a `verticalScroll` container or scrollable text field. */
fun Modifier.verticalFadingEdges(
    scrollState: ScrollState,
    fadeLength: Dp = DefaultVerticalFadeLength,
    enabled: Boolean = true,
): Modifier =
    fadingEdgesInternal(
        orientation = Orientation.Vertical,
        fadeLength = fadeLength,
        enabled = enabled,
        startOverflowPx = { scrollStateStartOverflowPx(scrollState) },
        endOverflowPx = { scrollStateEndOverflowPx(scrollState) },
    )

/** Softens leading/trailing clipped edges of a `horizontalScroll` container. */
fun Modifier.horizontalFadingEdges(
    scrollState: ScrollState,
    fadeLength: Dp = DefaultHorizontalFadeLength,
    enabled: Boolean = true,
): Modifier =
    fadingEdgesInternal(
        orientation = Orientation.Horizontal,
        fadeLength = fadeLength,
        enabled = enabled,
        startOverflowPx = { scrollStateStartOverflowPx(scrollState) },
        endOverflowPx = { scrollStateEndOverflowPx(scrollState) },
    )

/** Softens top/bottom clipped edges of a `LazyColumn`. */
fun Modifier.verticalFadingEdges(
    listState: LazyListState,
    fadeLength: Dp = DefaultVerticalFadeLength,
    enabled: Boolean = true,
): Modifier =
    fadingEdgesInternal(
        orientation = Orientation.Vertical,
        fadeLength = fadeLength,
        enabled = enabled,
        startOverflowPx = { maxFadePx -> lazyListStartOverflowPx(listState, maxFadePx) },
        endOverflowPx = { maxFadePx -> lazyListEndOverflowPx(listState, maxFadePx) },
    )

/** Softens leading/trailing clipped edges of a `LazyRow`. */
fun Modifier.horizontalFadingEdges(
    listState: LazyListState,
    fadeLength: Dp = DefaultHorizontalFadeLength,
    enabled: Boolean = true,
): Modifier =
    fadingEdgesInternal(
        orientation = Orientation.Horizontal,
        fadeLength = fadeLength,
        enabled = enabled,
        startOverflowPx = { maxFadePx -> lazyListStartOverflowPx(listState, maxFadePx) },
        endOverflowPx = { maxFadePx -> lazyListEndOverflowPx(listState, maxFadePx) },
    )

private fun Modifier.fadingEdgesInternal(
    orientation: Orientation,
    fadeLength: Dp,
    enabled: Boolean,
    startOverflowPx: (maxFadePx: Float) -> Float,
    endOverflowPx: (maxFadePx: Float) -> Float,
): Modifier {
    if (!enabled || fadeLength <= 0.dp) return this
    return this.drawWithCache {
        val layerPaint = Paint()
        onDrawWithContent {
            val maxFadePx = fadeLength.toPx()
            val spanPx = if (orientation == Orientation.Vertical) size.height else size.width
            val startFade = computeFadeLengthPx(startOverflowPx(maxFadePx), maxFadePx, spanPx)
            val endFade = computeFadeLengthPx(endOverflowPx(maxFadePx), maxFadePx, spanPx)
            if (startFade <= 0f && endFade <= 0f) {
                drawContent()
                return@onDrawWithContent
            }
            val canvas = drawContext.canvas
            canvas.saveLayer(Rect(Offset.Zero, size), layerPaint)
            try {
                drawContent()
                when (orientation) {
                    Orientation.Vertical -> drawVerticalEdgeFades(startFade, endFade)
                    Orientation.Horizontal -> {
                        val isRtl = layoutDirection == LayoutDirection.Rtl
                        val leftFade = if (isRtl) endFade else startFade
                        val rightFade = if (isRtl) startFade else endFade
                        drawHorizontalEdgeFades(leftFade, rightFade)
                    }
                }
            } finally {
                canvas.restore()
            }
        }
    }
}

private fun DrawScope.drawVerticalEdgeFades(topFadePx: Float, bottomFadePx: Float) {
    if (topFadePx > 0f) {
        drawRect(
            brush = Brush.verticalGradient(colors = FadeInColors, startY = 0f, endY = topFadePx),
            topLeft = Offset.Zero,
            size = Size(size.width, topFadePx),
            blendMode = BlendMode.DstIn,
        )
    }
    if (bottomFadePx > 0f) {
        val startY = (size.height - bottomFadePx).coerceAtLeast(0f)
        drawRect(
            brush =
                Brush.verticalGradient(colors = FadeOutColors, startY = startY, endY = size.height),
            topLeft = Offset(0f, startY),
            size = Size(size.width, size.height - startY),
            blendMode = BlendMode.DstIn,
        )
    }
}

private fun DrawScope.drawHorizontalEdgeFades(leftFadePx: Float, rightFadePx: Float) {
    if (leftFadePx > 0f) {
        drawRect(
            brush = Brush.horizontalGradient(colors = FadeInColors, startX = 0f, endX = leftFadePx),
            topLeft = Offset.Zero,
            size = Size(leftFadePx, size.height),
            blendMode = BlendMode.DstIn,
        )
    }
    if (rightFadePx > 0f) {
        val startX = (size.width - rightFadePx).coerceAtLeast(0f)
        drawRect(
            brush =
                Brush.horizontalGradient(
                    colors = FadeOutColors,
                    startX = startX,
                    endX = size.width,
                ),
            topLeft = Offset(startX, 0f),
            size = Size(size.width - startX, size.height),
            blendMode = BlendMode.DstIn,
        )
    }
}
