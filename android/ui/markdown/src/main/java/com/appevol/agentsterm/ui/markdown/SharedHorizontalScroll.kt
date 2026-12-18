package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import com.appevol.agentsterm.ui.theme.DefaultHorizontalFadeLength
import com.appevol.agentsterm.ui.theme.fadingEdges
import java.util.LinkedHashMap

/**
 * Horizontal scroll offset shared across multiple virtualized `LazyColumn` items belonging to the
 * same wide table or chunked code block.
 *
 * Dragging horizontally on any visible row/chunk updates [offsetPx], and every sibling row/chunk
 * reads [offsetPx] only during layout placement and draw — keeping horizontal scrolling smooth with
 * zero recomposition.
 */
@Stable
class SharedHorizontalScrollState(initialOffsetPx: Float = 0f) {
    private val _offsetPx = mutableFloatStateOf(initialOffsetPx.coerceAtLeast(0f))

    /** Current horizontal scroll offset in pixels (`0f..maxOffsetPx`). */
    val offsetPx: Float
        get() = _offsetPx.floatValue

    private val _maxOffsetPx = mutableFloatStateOf(0f)

    /** Maximum scroll offset in pixels (`(contentWidth - viewportWidth).coerceAtLeast(0)`). */
    val maxOffsetPx: Float
        get() = _maxOffsetPx.floatValue

    private var lastViewportWidthPx: Int = -1

    val scrollableState: ScrollableState = ScrollableState { delta ->
        val current = _offsetPx.floatValue
        val max = _maxOffsetPx.floatValue
        if (max <= 0f) {
            0f
        } else {
            val next = (current - delta).coerceIn(0f, max)
            val consumed = current - next
            _offsetPx.floatValue = next
            consumed
        }
    }

    /** Replaces horizontal scroll bounds from an authoritative content/viewport width pair. */
    fun updateBounds(contentWidthPx: Int, viewportWidthPx: Int) {
        lastViewportWidthPx = viewportWidthPx
        val nextMax = (contentWidthPx - viewportWidthPx).coerceAtLeast(0).toFloat()
        if (_maxOffsetPx.floatValue != nextMax) {
            _maxOffsetPx.floatValue = nextMax
        }
        if (_offsetPx.floatValue > nextMax) {
            _offsetPx.floatValue = nextMax
        }
    }

    /**
     * Updates bounds for chunked content whose chunks share a common estimate but may individually
     * measure slightly wider. Resets bounds when [viewportWidthPx] changes (e.g. rotation).
     */
    fun syncChunkBounds(contentWidthPx: Int, viewportWidthPx: Int, reset: Boolean = false) {
        val candidateMax = (contentWidthPx - viewportWidthPx).coerceAtLeast(0).toFloat()
        val nextMax =
            if (reset || viewportWidthPx != lastViewportWidthPx) {
                lastViewportWidthPx = viewportWidthPx
                candidateMax
            } else if (candidateMax > _maxOffsetPx.floatValue) {
                candidateMax
            } else {
                _maxOffsetPx.floatValue
            }
        if (_maxOffsetPx.floatValue != nextMax) {
            _maxOffsetPx.floatValue = nextMax
        }
        if (_offsetPx.floatValue > nextMax) {
            _offsetPx.floatValue = nextMax
        }
    }

    /** Programmatically jumps to [targetPx], clamped to `[0f, maxOffsetPx]`. */
    fun scrollToPx(targetPx: Float) {
        _offsetPx.floatValue = targetPx.coerceIn(0f, _maxOffsetPx.floatValue)
    }
}

/**
 * Bounded LRU store mapping a table or code-block key to its [SharedHorizontalScrollState] so
 * sibling `LazyColumn` items scroll horizontally in lockstep and preserve position across vertical
 * recycling.
 */
@Stable
class SharedHorizontalScrollStore(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    private val states =
        object : LinkedHashMap<String, SharedHorizontalScrollState>(32, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, SharedHorizontalScrollState>?,
            ): Boolean = size > maxEntries
        }

    fun stateFor(key: String): SharedHorizontalScrollState =
        states.getOrPut(key) { SharedHorizontalScrollState() }

    /** Number of tracked horizontal scroll states; exposed for tests. */
    val entryCount: Int
        get() = states.size

    fun clear() {
        states.clear()
    }

    companion object {
        private const val DEFAULT_MAX_ENTRIES = 128
    }
}

internal val LocalSharedHorizontalScrollStore =
    staticCompositionLocalOf<SharedHorizontalScrollStore?> { null }

/** Attaches horizontal drag & fling handling driven by [state]. */
internal fun Modifier.sharedHorizontalScrollable(state: SharedHorizontalScrollState): Modifier =
    scrollable(
        state = state.scrollableState,
        orientation = Orientation.Horizontal,
        reverseDirection = false,
    )

/** Applies horizontal edge fades driven by [state] without disturbing outer sliced card borders. */
internal fun Modifier.sharedHorizontalFadingEdges(state: SharedHorizontalScrollState): Modifier =
    fadingEdges(
        orientation = Orientation.Horizontal,
        fadeLength = DefaultHorizontalFadeLength,
        startOverflowPx = { state.offsetPx },
        endOverflowPx = { (state.maxOffsetPx - state.offsetPx).coerceAtLeast(0f) },
    )

/**
 * Draws the outer border of one vertical slice (first, middle, last, or single) of a virtualized
 * rounded-rectangle card (such as a table row or chunked code block).
 *
 * Top and bottom slices clip an extended `drawRoundRect` to the slice height so corner arcs match
 * `Modifier.border(borderWidth, borderColor, RoundedCornerShape(cornerRadius))` seamlessly with
 * zero double-drawn horizontal edges between adjacent slices.
 */
internal fun DrawScope.drawSlicedCardBorder(
    isFirst: Boolean,
    isLast: Boolean,
    borderColor: Color,
    borderWidthPx: Float,
    cornerRadiusPx: Float,
    widthPx: Float = size.width,
    heightPx: Float = size.height,
) {
    if (borderWidthPx <= 0f || widthPx <= 0f || heightPx <= 0f) return
    val halfStroke = borderWidthPx / 2f
    val insetWidth = (widthPx - borderWidthPx).coerceAtLeast(0f)
    val radius = (cornerRadiusPx - halfStroke).coerceAtLeast(0f)
    val corner = CornerRadius(radius, radius)
    val stroke = Stroke(width = borderWidthPx)
    when {
        isFirst && isLast -> {
            drawRoundRect(
                color = borderColor,
                topLeft = Offset(halfStroke, halfStroke),
                size = Size(insetWidth, (heightPx - borderWidthPx).coerceAtLeast(0f)),
                cornerRadius = corner,
                style = stroke,
            )
        }

        isFirst -> {
            val extension = radius + borderWidthPx
            clipRect(left = 0f, top = 0f, right = widthPx, bottom = heightPx) {
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(halfStroke, halfStroke),
                    size = Size(insetWidth, heightPx + extension),
                    cornerRadius = corner,
                    style = stroke,
                )
            }
        }

        isLast -> {
            val extension = radius + borderWidthPx
            clipRect(left = 0f, top = 0f, right = widthPx, bottom = heightPx) {
                drawRoundRect(
                    color = borderColor,
                    topLeft = Offset(halfStroke, -extension),
                    size = Size(insetWidth, heightPx + extension - halfStroke),
                    cornerRadius = corner,
                    style = stroke,
                )
            }
        }

        else -> {
            drawRect(
                color = borderColor,
                topLeft = Offset.Zero,
                size = Size(borderWidthPx, heightPx),
            )
            drawRect(
                color = borderColor,
                topLeft = Offset((widthPx - borderWidthPx).coerceAtLeast(0f), 0f),
                size = Size(borderWidthPx, heightPx),
            )
        }
    }
}
