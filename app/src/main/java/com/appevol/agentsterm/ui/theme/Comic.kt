package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/*
 * The comic theme's printing: paper with halftone dots and ink splatters, riveted metal bars, and
 * panels outlined in ink with a hard drop shadow. Everything is drawn from fixed seeds, so it is a
 * still that looks the same every time and scales to any screen.
 */

/** True when the current theme draws comic controls. */
val isComicControls: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.controls == ControlStyle.COMIC

/** The width of the ink outline around comic panels and controls. */
val ComicInkWidth = 2.dp

/** How far a comic panel's hard shadow falls, down and to the right. */
val ComicShadowOffset = 3.dp

/**
 * A comic panel: [fill] inside a bold [ink] outline, over a hard shadow of the same ink. The shadow
 * falls into padding this adds on the right and bottom, so it is never clipped. With [pressed] the
 * shadow shrinks, as if the panel were pushed into the page.
 */
fun Modifier.inkPanel(
    shape: Shape,
    fill: Color,
    ink: Color = ComicInk,
    pressed: Boolean = false,
    shadow: Dp = ComicShadowOffset,
): Modifier =
    padding(end = shadow, bottom = shadow)
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            val offset = (if (pressed) shadow / 3 else shadow).toPx()
            translate(offset, offset) { drawOutline(outline, ink) }
            drawOutline(outline, fill)
        }
        .border(ComicInkWidth, ink, shape)

private val HalftoneSpacing = 6.dp
private const val HALFTONE_MAX_RADIUS = 0.46f

/** Dots smaller than this many pixels are left out: they would only blur the paper. */
private const val HALFTONE_MIN_RADIUS = 0.5f

/**
 * A halftone screen over a [width] by [height] area that is solid at the corners and fades out
 * [reach] pixels in, like the shading a printer adds to the edge of a panel, with a lighter band
 * [edgeReach] pixels in from the left and right sides.
 */
private class HalftoneScreen(
    val width: Float,
    val height: Float,
    val reach: Float,
    val edgeReach: Float,
) {
    /** How dark the screen is at ([x], [y]), from 0 to 1. */
    fun shade(x: Float, y: Float): Float {
        val corner =
            min(
                min(hypot(x, y), hypot(width - x, y)),
                min(hypot(x, height - y), hypot(width - x, height - y)),
            )
        val cornerShade = (1f - corner / reach).coerceAtLeast(0f)
        if (edgeReach <= 0f) return cornerShade
        val edgeShade = (1f - min(x, width - x) / edgeReach).coerceAtLeast(0f)
        return max(cornerShade, edgeShade * 0.7f)
    }

    /** The screen's dots, as one path. */
    fun path(density: Density): Path {
        val spacing = with(density) { HalftoneSpacing.toPx() }
        val maxRadius = spacing * HALFTONE_MAX_RADIUS
        val path = Path()
        var row = 0
        var y = spacing / 2
        while (y < height) {
            // Every other row is shifted half a step, as in a real screen.
            var x = if (row % 2 == 0) spacing / 2 else spacing
            while (x < width) {
                val radius = maxRadius * shade(x, y)
                if (radius >= HALFTONE_MIN_RADIUS) path.addOval(Rect(Offset(x, y), radius))
                x += spacing
            }
            y += spacing * 0.866f
            row++
        }
        return path
    }
}

/** Halftone shading at the corners and side edges of a card, in [color]. */
fun Modifier.halftoneEdges(color: Color): Modifier = drawWithCache {
    val path =
        HalftoneScreen(
                width = size.width,
                height = size.height,
                reach = min(size.height * 0.9f, 72.dp.toPx()),
                edgeReach = 22.dp.toPx(),
            )
            .path(this)
    onDrawBehind { drawPath(path, color) }
}

private const val PAPER_SEED = 1938
private const val SPLATTER_COUNT = 9
private const val STAIN_COUNT = 5

/** A blot of ink with droplets thrown out around it. */
private fun Path.addSplatter(random: Random, center: Offset, radius: Float) {
    addOval(Rect(center, radius))
    // A few lobes off the blot make it ragged instead of round.
    repeat(random.nextInt(3, 6)) {
        val angle = random.nextFloat() * 2f * Math.PI.toFloat()
        val distance = radius * (0.55f + random.nextFloat() * 0.45f)
        val lobe = radius * (0.35f + random.nextFloat() * 0.35f)
        addOval(
            Rect(Offset(center.x + cos(angle) * distance, center.y + sin(angle) * distance), lobe),
        )
    }
    repeat(random.nextInt(6, 14)) {
        val angle = random.nextFloat() * 2f * Math.PI.toFloat()
        val distance = radius * (1.4f + random.nextFloat() * 2.2f)
        val drop = radius * (0.06f + random.nextFloat() * 0.16f)
        addOval(
            Rect(Offset(center.x + cos(angle) * distance, center.y + sin(angle) * distance), drop),
        )
    }
}

/** A point within [band] pixels of one of the four edges of a [width] by [height] page. */
private fun edgePoint(random: Random, width: Float, height: Float, band: Float): Offset {
    val along = random.nextFloat()
    val inset = random.nextFloat() * band
    return when (random.nextInt(4)) {
        0 -> Offset(along * width, inset)
        1 -> Offset(along * width, height - inset)
        2 -> Offset(inset, along * height)
        else -> Offset(width - inset, along * height)
    }
}

/** Paints [paper] over the whole drawing area: stains, then halftone corners, then ink. */
internal fun Modifier.paperTexture(background: Color, paper: PaperTexture): Modifier =
    drawWithCache {
        val random = Random(PAPER_SEED)
        val dots =
            HalftoneScreen(
                    width = size.width,
                    height = size.height,
                    reach = min(size.width, size.height) * 0.42f,
                    edgeReach = 0f,
                )
                .path(this)
        val splatters = Path()
        val band = 28.dp.toPx()
        repeat(SPLATTER_COUNT) {
            val radius = (4 + random.nextFloat() * 9).dp.toPx()
            splatters.addSplatter(random, edgePoint(random, size.width, size.height, band), radius)
        }
        val stains =
            List(STAIN_COUNT) {
                Offset(random.nextFloat() * size.width, random.nextFloat() * size.height) to
                    (80 + random.nextFloat() * 160).dp.toPx()
            }
        onDrawBehind {
            drawRect(background)
            for ((center, radius) in stains) {
                drawCircle(
                    Brush.radialGradient(listOf(paper.stain, Color.Transparent), center, radius),
                    radius,
                    center,
                )
            }
            drawPath(dots, paper.dots)
            drawPath(splatters, paper.ink)
        }
    }

private val RivetRadius = 3.dp
private val RivetInset = 8.dp

/** Rust creeping in from the ends of a metal bar, and a rivet in each corner. */
internal fun DrawScope.drawMetalTrim(trim: MetalTrim) {
    val w = size.width
    val h = size.height
    val rust = trim.rust.copy(alpha = 0.55f)
    for ((cx, cy, r) in
        listOf(Triple(0f, 0f, 0.9f), Triple(w, h, 1.1f), Triple(w * 0.62f, 0f, 0.5f))) {
        val radius = h * r
        drawCircle(
            Brush.radialGradient(listOf(rust, Color.Transparent), Offset(cx, cy), radius),
            radius,
            Offset(cx, cy),
        )
    }
    val inset = RivetInset.toPx()
    val radius = RivetRadius.toPx()
    if (h < inset * 2 + radius * 2) return
    for (center in
        listOf(
            Offset(inset, inset),
            Offset(w - inset, inset),
            Offset(inset, h - inset),
            Offset(w - inset, h - inset),
        )) {
        drawCircle(trim.rivet, radius, center)
        drawCircle(
            Color.White.copy(alpha = 0.45f),
            radius * 0.4f,
            center - Offset(radius, radius) * 0.3f,
        )
    }
}
