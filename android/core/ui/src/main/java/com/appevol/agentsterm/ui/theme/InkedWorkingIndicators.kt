package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/*
 * Theme-specific busy indicators for the hand-drawn themes: chunky ink-outlined bouncing dots for
 * Comic, and a pair of counter-rotating interlocking brass gears for Steampunk. Both read `phase()`
 * exclusively inside `onDrawBehind` and pre-allocate all drawing resources in `drawWithCache`.
 */

private const val TWO_PI = 2.0 * PI
private const val RAD_TO_DEG = 180.0 / PI

// Comic indicator geometry and bounce timing.
private val ComicIndicatorWidth = 34.dp
private val ComicIndicatorHeight = 14.dp
private val ComicDotRadius = 2.9.dp
private val ComicDotOutline = 1.25.dp
private val ComicDotShadowOffset = 1.dp
private val ComicDotFirstX = 5.8.dp
private val ComicDotStepX = 10.7.dp
private val ComicDotBaseY = 9.0.dp
private val ComicDotMaxLift = 4.6.dp
private const val COMIC_PHASE_BASE = 0.56f
private const val COMIC_PHASE_STEP = 0.24f

// Steampunk indicator geometry and meshing tooth counts.
private val SteamIndicatorWidth = 28.dp
private val SteamIndicatorHeight = 14.dp
private const val LEFT_GEAR_TEETH = 8
private const val RIGHT_GEAR_TEETH = 6
private const val LEFT_GEAR_CYCLE_DEG = 90f
private const val RIGHT_GEAR_CYCLE_DEG = -120f
private const val RIGHT_GEAR_MESH_OFFSET_DEG = 180f / RIGHT_GEAR_TEETH

private class ComicDotPaint(
    val ink: Color,
    val outline: Stroke,
    val halfOutline: Float,
    val shadowShift: Float,
    val highlightRadius: Float,
)

private class IndicatorGear(
    val path: Path,
    val center: Offset,
    val fill: Brush,
    val recessRadius: Float,
    val rivetRadius: Float,
    val glintOffset: Offset,
    val glintRadius: Float,
)

private class GearPaint(
    val outline: Stroke,
    val recessStroke: Stroke,
    val rivetStroke: Stroke,
    val recessFill: Color,
    val rivetFill: Color,
    val shadowShift: Offset,
)

/**
 * Comic busy indicator: three chunky ink-outlined dots in teal, mustard, and orange hopping in a
 * staggered wave with subtle comic squash-and-stretch and hard ink drop shadows.
 */
@Composable
internal fun ComicWorkingIndicator(
    phase: () -> Float,
    inks: PanelInks,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = ComicIndicatorWidth, height = ComicIndicatorHeight).drawWithCache {
            val radius = ComicDotRadius.toPx()
            val outlinePx = ComicDotOutline.toPx()
            val firstX = ComicDotFirstX.toPx()
            val stepX = ComicDotStepX.toPx()
            val baseY = ComicDotBaseY.toPx()
            val maxLift = ComicDotMaxLift.toPx()
            val paint =
                ComicDotPaint(
                    ink = inks.ink,
                    outline = Stroke(width = outlinePx),
                    halfOutline = outlinePx * 0.5f,
                    shadowShift = ComicDotShadowOffset.toPx(),
                    highlightRadius = radius * 0.24f,
                )
            onDrawBehind {
                val currentPhase = phase()
                for (i in 0..2) {
                    val fill =
                        when (i) {
                            0 -> inks.accentMid
                            1 -> inks.action
                            else -> inks.pop
                        }
                    val angle = (currentPhase - i * COMIC_PHASE_STEP + COMIC_PHASE_BASE) * TWO_PI
                    val wave = sin(angle).toFloat()
                    val hop = wave.coerceAtLeast(0f)
                    val rx = radius * (1f - 0.06f * wave)
                    val ry = radius * (1f + 0.07f * wave)
                    val center = Offset(firstX + i * stepX, baseY - hop * maxLift)
                    drawComicDot(center, rx, ry, fill, paint)
                }
            }
        },
    )
}

private fun DrawScope.drawComicDot(
    center: Offset,
    rx: Float,
    ry: Float,
    fill: Color,
    paint: ComicDotPaint,
) {
    val shadowRx = rx + paint.halfOutline
    val shadowRy = ry + paint.halfOutline
    drawOval(
        color = paint.ink,
        topLeft =
            Offset(
                center.x - shadowRx + paint.shadowShift,
                center.y - shadowRy + paint.shadowShift,
            ),
        size = Size(shadowRx * 2f, shadowRy * 2f),
    )
    val dotTopLeft = Offset(center.x - rx, center.y - ry)
    val dotSize = Size(rx * 2f, ry * 2f)
    drawOval(color = fill, topLeft = dotTopLeft, size = dotSize)
    drawOval(color = paint.ink, topLeft = dotTopLeft, size = dotSize, style = paint.outline)
    drawCircle(
        color = Color.White,
        radius = paint.highlightRadius,
        center = Offset(center.x - rx * 0.34f, center.y - ry * 0.34f),
    )
}

/**
 * Steampunk busy indicator: a pair of counter-rotating interlocking brass and copper gears (8 teeth
 * meshing cleanly with 6 teeth) with walnut ink outlines, recessed inner rings, and verdigris hub
 * rivets.
 */
@Composable
internal fun SteampunkWorkingIndicator(
    phase: () -> Float,
    inks: PanelInks,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = SteamIndicatorWidth, height = SteamIndicatorHeight).drawWithCache {
            val leftCenter = Offset(10.6.dp.toPx(), 7.0.dp.toPx())
            val rightCenter = Offset(18.65.dp.toPx(), 6.0.dp.toPx())
            val leftOuter = 5.55.dp.toPx()
            val rightOuter = 4.35.dp.toPx()
            val leftGear =
                buildIndicatorGear(
                    center = leftCenter,
                    outerRadius = leftOuter,
                    rootRadius = 3.55.dp.toPx(),
                    teeth = LEFT_GEAR_TEETH,
                    recessRadius = 2.55.dp.toPx(),
                    rivetRadius = 1.15.dp.toPx(),
                    colors = listOf(SteamBrassLight, SteamAmber, SteamBrass, SteamBrassDeep),
                )
            val rightGear =
                buildIndicatorGear(
                    center = rightCenter,
                    outerRadius = rightOuter,
                    rootRadius = 2.35.dp.toPx(),
                    teeth = RIGHT_GEAR_TEETH,
                    recessRadius = 1.65.dp.toPx(),
                    rivetRadius = 0.9.dp.toPx(),
                    colors = listOf(SteamBrassLight, SteamCopper, SteamBrassDeep),
                )
            val meshAngleDeg =
                (atan2(rightCenter.y - leftCenter.y, rightCenter.x - leftCenter.x) * RAD_TO_DEG)
                    .toFloat()
            val paint =
                GearPaint(
                    outline = Stroke(width = 0.85.dp.toPx(), join = StrokeJoin.Round),
                    recessStroke = Stroke(width = 0.55.dp.toPx()),
                    rivetStroke = Stroke(width = 0.65.dp.toPx()),
                    recessFill = SteamBrassDeep.copy(alpha = 0.25f),
                    rivetFill = inks.accentMid,
                    shadowShift = Offset(0.35.dp.toPx(), 0.45.dp.toPx()),
                )
            onDrawBehind {
                val currentPhase = phase()
                val leftAngle = meshAngleDeg + LEFT_GEAR_CYCLE_DEG * currentPhase
                val rightAngle =
                    meshAngleDeg + RIGHT_GEAR_MESH_OFFSET_DEG + RIGHT_GEAR_CYCLE_DEG * currentPhase
                drawGearShadow(leftGear, leftAngle, paint.shadowShift)
                drawGearShadow(rightGear, rightAngle, paint.shadowShift)
                drawIndicatorGear(leftGear, leftAngle, paint)
                drawIndicatorGear(rightGear, rightAngle, paint)
            }
        },
    )
}

private fun buildIndicatorGear(
    center: Offset,
    outerRadius: Float,
    rootRadius: Float,
    teeth: Int,
    recessRadius: Float,
    rivetRadius: Float,
    colors: List<Color>,
): IndicatorGear =
    IndicatorGear(
        path = smallGearPath(outerRadius, rootRadius, teeth),
        center = center,
        fill =
            Brush.radialGradient(
                colors = colors,
                center = Offset.Zero,
                radius = outerRadius.coerceAtLeast(1f),
            ),
        recessRadius = recessRadius,
        rivetRadius = rivetRadius,
        glintOffset = Offset(-rivetRadius * 0.3f, -rivetRadius * 0.3f),
        glintRadius = rivetRadius * 0.34f,
    )

/**
 * A small gear centered at the origin with tooth 0 pointing along `+X`, leaving clean valleys at
 * half-tooth angles so a meshing gear can interlock without tip-to-root collisions.
 */
private fun smallGearPath(outerRadius: Float, rootRadius: Float, teeth: Int): Path {
    val path = Path()
    val step = (TWO_PI / teeth).toFloat()
    for (tooth in 0 until teeth) {
        val centerAngle = tooth * step
        val a0 = centerAngle - 0.28f * step
        val a1 = centerAngle - 0.14f * step
        val a2 = centerAngle + 0.14f * step
        val a3 = centerAngle + 0.28f * step
        val x0 = cos(a0) * rootRadius
        val y0 = sin(a0) * rootRadius
        if (tooth == 0) path.moveTo(x0, y0) else path.lineTo(x0, y0)
        path.lineTo(cos(a1) * outerRadius, sin(a1) * outerRadius)
        path.lineTo(cos(a2) * outerRadius, sin(a2) * outerRadius)
        path.lineTo(cos(a3) * rootRadius, sin(a3) * rootRadius)
    }
    path.close()
    return path
}

private fun DrawScope.drawGearShadow(gear: IndicatorGear, angleDegrees: Float, shift: Offset) {
    translate(left = gear.center.x + shift.x, top = gear.center.y + shift.y) {
        rotate(degrees = angleDegrees, pivot = Offset.Zero) {
            drawPath(gear.path, PanelShadow)
        }
    }
}

private fun DrawScope.drawIndicatorGear(
    gear: IndicatorGear,
    angleDegrees: Float,
    paint: GearPaint,
) {
    translate(left = gear.center.x, top = gear.center.y) {
        rotate(degrees = angleDegrees, pivot = Offset.Zero) {
            drawPath(gear.path, gear.fill)
            drawPath(gear.path, SteamInk, style = paint.outline)
        }
        drawCircle(paint.recessFill, radius = gear.recessRadius, center = Offset.Zero)
        drawCircle(
            color = SteamBrassDeep,
            radius = gear.recessRadius,
            center = Offset.Zero,
            style = paint.recessStroke,
        )
        drawCircle(paint.rivetFill, radius = gear.rivetRadius, center = Offset.Zero)
        drawCircle(
            color = SteamInk,
            radius = gear.rivetRadius,
            center = Offset.Zero,
            style = paint.rivetStroke,
        )
        drawCircle(
            color = SteamBrassLight,
            radius = gear.glintRadius,
            center = gear.glintOffset,
        )
    }
}
