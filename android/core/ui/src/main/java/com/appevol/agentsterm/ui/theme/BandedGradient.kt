package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.background
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * A vertical gradient with any number of unevenly placed stops, drawn as a stack of two-color bands
 * rather than as one multi-stop shader.
 *
 * Do not replace this with `Brush.verticalGradient(colorStops = ...)`: a gradient with more than a
 * few stops takes a different shader path that crashes the software GPU of the CI emulator (`-gpu
 * swiftshader_indirect`), which takes the whole instrumented test run down with it. Plain two- and
 * three-color gradients are fine.
 */
@Immutable
internal class BandedGradient(private vararg val stops: Pair<Float, Color>) {
    /**
     * Precomputes two-color vertical band brushes for a fixed vertical span `[topY, topY +
     * height]`.
     */
    fun compile(topY: Float, height: Float): CompiledBandedGradient {
        val bands =
            buildList(stops.lastIndex.coerceAtLeast(0)) {
                for (i in 0 until stops.lastIndex) {
                    val (fromStop, fromColor) = stops[i]
                    val (toStop, toColor) = stops[i + 1]
                    // Whole pixels, so neighbouring bands meet without a seam.
                    val top = topY + (height * fromStop).roundToInt()
                    val bottom = topY + (height * toStop).roundToInt()
                    if (bottom <= top) continue
                    add(
                        Band(
                            top = top,
                            height = bottom - top,
                            brush =
                                Brush.verticalGradient(
                                    listOf(fromColor, toColor),
                                    startY = top,
                                    endY = bottom,
                                ),
                        ),
                    )
                }
            }
        return CompiledBandedGradient(bands)
    }

    internal class Band(val top: Float, val height: Float, val brush: Brush)

    /** Cached two-color vertical bands ready to draw at any horizontal offset and width. */
    class CompiledBandedGradient internal constructor(private val bands: List<Band>) {
        fun draw(scope: DrawScope, left: Float = 0f, width: Float = scope.size.width) {
            if (width <= 0f) return
            for (i in bands.indices) {
                val band = bands[i]
                scope.drawRect(
                    brush = band.brush,
                    topLeft = Offset(left, band.top),
                    size = Size(width, band.height),
                )
            }
        }
    }
}

internal fun Modifier.background(gradient: BandedGradient): Modifier = drawWithCache {
    val compiled = gradient.compile(topY = 0f, height = size.height)
    onDrawBehind { compiled.draw(this) }
}

/**
 * Paints a bar's background: its banded gradient if it has one, otherwise its brush, and then its
 * themed trims and optional bottom divider.
 */
internal fun Modifier.barBackground(style: BarStyle, barHeight: Dp = 64.dp): Modifier {
    val base = if (style.bands != null) background(style.bands) else background(style.background)
    val withDivider =
        style.bottomDivider?.let { divider ->
            base.drawBehind {
                val stroke = 1.dp.toPx()
                drawRect(
                    color = divider,
                    topLeft = Offset(0f, size.height - stroke),
                    size = Size(size.width, stroke),
                )
            }
        } ?: base
    return withDivider.applyBarTrims(style, barHeight)
}

private fun Modifier.applyBarTrims(style: BarStyle, barHeight: Dp): Modifier {
    var result = this
    style.sky?.let { result = result.skyBar(it, barHeight) }
    style.garland?.let { result = result.garlandBar(it) }
    style.botanical?.let { result = result.botanicalBar(it) }
    style.vacation?.let { result = result.vacationBar(it) }
    style.feverMuseum?.let { result = result.feverMuseumBar(it) }
    style.paris?.let { result = result.parisBar(it) }
    style.cyber?.let { result = result.cyberpunkBar(it) }
    style.halftone?.let { result = result.halftoneBar(it) }
    return result
}
