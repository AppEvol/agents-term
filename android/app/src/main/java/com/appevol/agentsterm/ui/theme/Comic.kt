package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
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
 * The comic theme's printing: cream paper with halftone dots in its corners, a sky with clouds
 * behind the title bars, and panels outlined in ink with a hard drop shadow. Everything is drawn in
 * code from fixed numbers, so it looks the same every time and scales to any screen. The pictures
 * (the banner and the robot) are in ComicArt.kt.
 */

/**
 * True when the current theme draws its panels and controls by hand, in the colors of
 * [AppTheme.inks]: the comic theme and the steampunk one, which shares its layout.
 */
val isInkedControls: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.panels is PanelStyle.Inked

/** The width of the ink outline around comic panels and controls. */
val ComicInkWidth = 2.dp

/** How far a comic panel's hard shadow falls, down and to the right. */
val ComicShadowOffset = 3.dp

/**
 * A hand-drawn panel around [fill], framed the way [inks] frames them. In the comic theme that is a
 * bold ink outline over a hard shadow of the same ink; in the steampunk one, a riveted brass frame.
 * The shadow falls into padding this adds on the right and bottom, so it is never clipped. With
 * [pressed] the shadow shrinks, as if the panel were pushed into the page.
 */
internal fun Modifier.inkPanel(
    inks: PanelInks,
    shape: Shape,
    fill: Color,
    pressed: Boolean = false,
    shadow: Dp = ComicShadowOffset,
): Modifier =
    when (inks.frame) {
        PanelFrame.BRASS -> brassPanel(shape, fill, pressed, shadow)
        PanelFrame.INK ->
            padding(end = shadow, bottom = shadow)
                .drawBehind {
                    val outline = shape.createOutline(size, layoutDirection, this)
                    val offset = (if (pressed) shadow / 3 else shadow).toPx()
                    translate(offset, offset) { drawOutline(outline, inks.ink) }
                    drawOutline(outline, fill)
                }
                .border(ComicInkWidth, inks.ink, shape)
    }

/**
 * Legacy compatibility overload using [AppTheme.inks]; removed once callers migrate to semantic
 * primitives.
 */
@Composable
fun Modifier.inkPanel(
    shape: Shape,
    fill: Color,
    pressed: Boolean = false,
    shadow: Dp = ComicShadowOffset,
): Modifier = inkPanel(AppTheme.inks, shape, fill, pressed, shadow)

/**
 * The outline of a hand-drawn control that Material draws the rest of: ink in the comic theme. In
 * the steampunk one it is brass, or a dark line where it is too thin for the brass to show.
 */
internal fun inkBorder(inks: PanelInks, width: Dp = ComicInkWidth): BorderStroke =
    if (inks.frame == PanelFrame.BRASS && width >= ComicInkWidth) {
        BorderStroke(width, BrassBrush)
    } else {
        BorderStroke(width, inks.outline)
    }

/**
 * Legacy compatibility overload using [AppTheme.inks]; removed once callers migrate to semantic
 * primitives.
 */
@Composable
@ReadOnlyComposable
fun inkBorder(width: Dp = ComicInkWidth): BorderStroke = inkBorder(AppTheme.inks, width)

/**
 * Shading in [color] on the edges of a card: halftone dots in the comic theme, toasted parchment in
 * the steampunk one.
 */
internal fun Modifier.panelEdges(inks: PanelInks, color: Color): Modifier =
    when (inks.frame) {
        PanelFrame.BRASS -> burnishedEdges(color)
        PanelFrame.INK -> halftoneEdges(color)
    }

/**
 * Legacy compatibility overload using [AppTheme.inks]; removed once callers migrate to semantic
 * primitives.
 */
@Composable
@ReadOnlyComposable
fun Modifier.panelEdges(color: Color): Modifier = panelEdges(AppTheme.inks, color)

private val HalftoneSpacing = 6.dp
private const val HALFTONE_MAX_RADIUS = 0.46f

/** Dots smaller than this many pixels are left out: they would only blur the paper. */
private const val HALFTONE_MIN_RADIUS = 0.5f

/**
 * The dots of a halftone screen over a [width] by [height] area, as one path. [shade] says how dark
 * the screen is at a point, from 0 (no dot) to 1 (dots that nearly touch).
 */
internal fun halftonePath(
    density: Density,
    width: Float,
    height: Float,
    shade: (x: Float, y: Float) -> Float,
): Path {
    val spacing = with(density) { HalftoneSpacing.toPx() }
    val maxRadius = spacing * HALFTONE_MAX_RADIUS
    val path = Path()
    var row = 0
    var y = spacing / 2
    while (y < height) {
        // Every other row is shifted half a step, as in a real screen.
        var x = if (row % 2 == 0) spacing / 2 else spacing
        while (x < width) {
            val radius = maxRadius * shade(x, y).coerceIn(0f, 1f)
            if (radius >= HALFTONE_MIN_RADIUS) path.addOval(Rect(Offset(x, y), radius))
            x += spacing
        }
        y += spacing * 0.866f
        row++
    }
    return path
}

/** How dark a screen that fades out [reach] pixels from [corner] is at ([x], [y]). */
private fun cornerShade(x: Float, y: Float, corner: Offset, reach: Float): Float =
    (1f - hypot(x - corner.x, y - corner.y) / reach).coerceAtLeast(0f)

/**
 * Halftone shading in [color] at the corners of a card, with a lighter band down its left and right
 * sides.
 */
internal fun Modifier.halftoneEdges(color: Color): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val reach = min(h * 0.9f, 64.dp.toPx())
    val edgeReach = 20.dp.toPx()
    val corners = listOf(Offset.Zero, Offset(w, 0f), Offset(0f, h), Offset(w, h))
    val path =
        halftonePath(this, w, h) { x, y ->
            val corner = corners.maxOf { cornerShade(x, y, it, reach) }
            val edge = (1f - min(x, w - x) / edgeReach).coerceAtLeast(0f)
            max(corner, edge * 0.6f) * 0.8f
        }
    onDrawBehind { drawPath(path, color) }
}

/**
 * Halftone shading in [color] that is solid at the left and right ends and fades toward the middle.
 */
fun Modifier.halftoneEnds(color: Color): Modifier = drawWithCache {
    val w = size.width
    val reach = min(w * 0.3f, 96.dp.toPx())
    val path = halftonePath(this, w, size.height) { x, _ -> 1f - min(x, w - x) / reach }
    onDrawBehind { drawPath(path, color) }
}

private val PopStrokeWidth = 2.5.dp
private val PopStrokeFrom = 9.dp
private val PopStrokeTo = 17.dp
private val PopAngles = listOf(195f, 225f, 255f)

/**
 * Short strokes in [color] bursting out of the top corners, as around something that has just
 * popped onto the page. They are drawn outside the bounds, in the margin around them.
 */
fun Modifier.popStrokes(color: Color): Modifier = drawBehind {
    val from = PopStrokeFrom.toPx()
    val to = PopStrokeTo.toPx()
    val inset = 4.dp.toPx()
    for (mirror in listOf(false, true)) {
        val origin = Offset(if (mirror) size.width - inset else inset, inset)
        for (angle in PopAngles) {
            val radians = Math.toRadians((if (mirror) 540f - angle else angle).toDouble())
            val direction = Offset(cos(radians).toFloat(), sin(radians).toFloat())
            drawLine(
                color,
                origin + direction * from,
                origin + direction * to,
                strokeWidth = PopStrokeWidth.toPx(),
                cap = StrokeCap.Round,
            )
        }
    }
}

private const val PAPER_SEED = 1938
private const val STAIN_COUNT = 5

/**
 * Paints [paper] over the whole drawing area: faint stains, then halftone dots in the sky's color
 * at the top corners and in a warm one at the bottom corners.
 */
internal fun Modifier.paperTexture(background: Color, paper: PaperTexture): Modifier =
    drawWithCache {
        val w = size.width
        val h = size.height
        val random = Random(PAPER_SEED)
        val reach = min(w, h) * 0.5f
        val skyDots =
            halftonePath(this, w, min(h, reach)) { x, y ->
                max(cornerShade(x, y, Offset.Zero, reach), cornerShade(x, y, Offset(w, 0f), reach))
            }
        val warmDots =
            halftonePath(this, w, h) { x, y ->
                max(
                    cornerShade(x, y, Offset(0f, h), reach),
                    cornerShade(x, y, Offset(w, h), reach),
                )
            }
        val stains =
            List(STAIN_COUNT) {
                Offset(random.nextFloat() * w, random.nextFloat() * h) to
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
            drawPath(skyDots, paper.sky)
            drawPath(warmDots, paper.warm)
        }
    }

/** A puff of a cloud: where it is and how big, in units of the cloud's size. */
private class Puff(val x: Float, val y: Float, val radius: Float)

/** A cloud two units wide, sitting on y = 0. */
private val CloudPuffs =
    listOf(
        Puff(-0.62f, -0.2f, 0.3f),
        Puff(-0.22f, -0.42f, 0.44f),
        Puff(0.3f, -0.3f, 0.36f),
        Puff(0.68f, -0.14f, 0.24f),
        Puff(0f, -0.1f, 0.5f),
    )

/**
 * A cloud [unit] pixels to a side of [center], which is the middle of its flat base: [fill] puffs
 * outlined in [ink].
 */
internal fun DrawScope.drawCloud(center: Offset, unit: Float, fill: Color, ink: Color) {
    val stroke = ComicInkWidth.toPx() * 0.75f
    // Everything below the base is cut away, so the cloud sits flat on it.
    clipRect(bottom = center.y) {
        for (puff in CloudPuffs) {
            drawCircle(
                ink,
                puff.radius * unit + stroke,
                center + Offset(puff.x, puff.y) * unit,
            )
        }
        for (puff in CloudPuffs) {
            drawCircle(fill, puff.radius * unit, center + Offset(puff.x, puff.y) * unit)
        }
    }
    drawLine(
        ink,
        center - Offset(0.86f * unit, stroke / 2),
        center + Offset(0.86f * unit, -stroke / 2),
        strokeWidth = stroke,
        cap = StrokeCap.Round,
    )
}

/** The height of a top app bar: a sky bar's panel fills this much of the bottom of the bar. */
private val SkyBarPanelHeight = 64.dp
private val SkyBarPanelInset = 5.dp
private val SkyBarPanelCorner = 12.dp

/** A cloud in a sky bar: where its middle is across the bar, and its size. */
private class SkyCloud(val x: Float, val unit: Dp, val rise: Dp)

private val SkyBarClouds =
    listOf(
        SkyCloud(0.16f, 30.dp, 11.dp),
        SkyCloud(0.58f, 22.dp, 7.dp),
        SkyCloud(0.9f, 34.dp, 14.dp),
    )

/**
 * Paints a comic sky over a bar: halftone dots that thin out toward the bottom, clouds, and an
 * inked panel across the bottom [SkyBarPanelHeight] of the bar for its contents. The clouds peek
 * over the top of the panel, into the space behind the status bar.
 */
internal fun Modifier.skyBar(trim: SkyTrim): Modifier =
    when (trim.frame) {
        PanelFrame.BRASS -> brassSkyBar(trim)
        PanelFrame.INK -> comicSkyBar(trim)
    }

private fun Modifier.comicSkyBar(trim: SkyTrim): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val dots = halftonePath(this, w, h) { _, y -> 0.85f * (1f - y / (h * 0.8f)) }
    val inset = SkyBarPanelInset.toPx()
    val shadow = ComicShadowOffset.toPx()
    val panelTop = (h - SkyBarPanelHeight.toPx()).coerceAtLeast(0f) + inset
    val panelSize = Size(w - inset * 2 - shadow, h - panelTop - inset - shadow)
    val corner = CornerRadius(SkyBarPanelCorner.toPx())
    val stroke = ComicInkWidth.toPx()
    onDrawBehind {
        drawPath(dots, trim.sky)
        for (cloud in SkyBarClouds) {
            drawCloud(
                Offset(w * cloud.x, panelTop + cloud.rise.toPx()),
                cloud.unit.toPx(),
                trim.cloud,
                trim.ink,
            )
        }
        val topLeft = Offset(inset, panelTop)
        drawRoundRect(trim.ink, topLeft + Offset(shadow, shadow), panelSize, corner)
        drawRoundRect(trim.panel, topLeft, panelSize, corner)
        drawRoundRect(
            trim.ink,
            topLeft + Offset(stroke / 2, stroke / 2),
            Size(panelSize.width - stroke, panelSize.height - stroke),
            corner,
            style = Stroke(stroke),
        )
    }
}
