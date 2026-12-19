package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/*
 * The Cyberpunk theme's Neo-Tokyo HUD artistry: obsidian-indigo screens with whisper-soft margin
 * PCB circuit traces, stepped neon cyan-to-magenta title bar trim, chamfered octagonal HUD frames
 * with glowing corner brackets and hatch ticks, and a procedural rain-slicked cyberpunk skyline on
 * the Connect hero. Everything is drawn from fixed seeds so it scales cleanly at every density and
 * stays deterministic in golden tests. All paths, brushes, strokes, and random layouts are cached
 * inside drawWithCache so redraws allocate nothing and ambient glows draw as bounded circles.
 */

internal val CyberpunkMaxCut: Dp = 10.dp

private const val CIRCUIT_SEED = 2077
private const val SKYLINE_SEED = 2099
private val CircuitFieldHeight = 1000.dp

private class CachedCircuitTrace(
    val path: Path,
    val end: Offset,
    val color: Color,
    val nodeCoreColor: Color,
)

private class CachedCrosshair(
    val hStart: Offset,
    val hEnd: Offset,
    val vStart: Offset,
    val vEnd: Offset,
    val color: Color,
)

private class CachedSegment(val start: Offset, val end: Offset)

private class CachedRect(
    val topLeft: Offset,
    val size: Size,
    val color: Color,
    val alpha: Float = 1f,
)

private class TowerRim(
    val color: Color,
    val start: Offset,
    val end: Offset,
    val sideColor: Color,
    val sideStart: Offset,
    val sideEnd: Offset,
)

private class TowerSign(
    val halo: CachedRect,
    val rail: CachedRect,
    val segments: Array<CachedRect>,
)

private class CachedTower(
    val silhouette: Path,
    val bodyColor: Color,
    val rim: TowerRim,
    val spire: CachedSegment?,
    val sign: TowerSign?,
    val windows: Array<CachedRect>,
)

private class CityGlow(val center: Offset, val radius: Float, val brush: Brush)

private class CityArc(
    val path: Path,
    val color: Color,
    val haloStroke: Stroke,
    val coreStroke: Stroke,
)

private class CityStrokes(
    val rimPx: Float,
    val sideRimPx: Float,
    val spirePx: Float,
    val beaconRadiusPx: Float,
    val gridPx: Float,
    val rainPx: Float,
)

private class CitySkyline(
    val far: Array<CachedTower>,
    val mid: Array<CachedTower>,
    val near: Array<CachedTower>,
    val arcs: Array<CityArc>,
    val strokes: CityStrokes,
)

private class CityStreet(
    val topY: Float,
    val brush: Brush,
    val horizonBrush: Brush,
    val horizonStartX: Float,
    val gridLines: Array<CachedSegment>,
    val gridAlphas: FloatArray,
    val reflections: Array<CachedRect>,
)

private class CityRain(val drops: Array<CachedSegment>, val alphas: FloatArray)

private class CachedHeroCity(
    val w: Float,
    val h: Float,
    val skyBrush: Brush,
    val magentaGlow: CityGlow,
    val cyanGlow: CityGlow,
    val skyline: CitySkyline,
    val street: CityStreet,
    val rain: CityRain,
)

private class CachedCyberTitleBar(
    val neonBrush: Brush,
    val steppedPath: Path,
    val haloStroke: Stroke,
    val coreStroke: Stroke,
    val leftTab: Path,
    val hatches: Array<CachedSegment>,
    val hatchStroke: Float,
    val dotRadius: Float,
    val dots: Array<Offset>,
)

private data class SkylineTower(
    val xFrac: Float,
    val widthFrac: Float,
    val heightFrac: Float,
    val hasSpire: Boolean,
    val chamferLeft: Boolean,
    val signSide: Int, // -1 left, 0 none, 1 right
    val signAccent: Int, // 0 cyan, 1 magenta, 2 amber
)

private fun buildRadialGlow(color: Color, alpha: Float, center: Offset, radius: Float): CityGlow {
    val safeRadius = radius.coerceAtLeast(1f)
    return CityGlow(
        center = center,
        radius = safeRadius,
        brush =
            Brush.radialGradient(
                listOf(color.copy(alpha = alpha), Color.Transparent),
                center,
                safeRadius,
            ),
    )
}

/**
 * Obsidian-indigo screen backdrop with whisper-soft cyan/magenta edge atmosphere, faint PCB circuit
 * traces along the outer margins, and subtle HUD crosshair ticks.
 */
internal fun Modifier.cyberpunkBackdrop(
    background: Color,
    texture: CyberCircuitTexture,
): Modifier = drawWithCache {
    val width = size.width
    val fieldHeight = CircuitFieldHeight.toPx()
    val traceStrokePx = 1.dp.toPx()
    val traceStroke = Stroke(traceStrokePx, cap = StrokeCap.Square, join = StrokeJoin.Miter)
    val nodeStroke = Stroke(traceStrokePx)
    val nodeRadius = 2.dp.toPx()
    val nodeCoreRadius = nodeRadius * 0.45f
    val traces = buildCachedMarginTraces(width, fieldHeight, texture)
    val crosshairs = buildCachedCrosshairs(width, fieldHeight, texture.tick)
    val baseGradient =
        Brush.verticalGradient(
            listOf(background, CyberpunkSurface, background),
            startY = 0f,
            endY = fieldHeight,
        )
    val topLeftGlow =
        buildRadialGlow(
            texture.primaryGlow,
            0.06f,
            Offset(width * 0.08f, width * 0.28f),
            width * 0.72f,
        )
    val midRightGlow =
        buildRadialGlow(
            texture.secondaryGlow,
            0.055f,
            Offset(width * 0.94f, width * 0.92f),
            width * 0.75f,
        )
    val lowerLeftGlow =
        buildRadialGlow(
            texture.primaryGlow,
            0.045f,
            Offset(width * 0.06f, width * 1.65f),
            width * 0.68f,
        )
    onDrawBehind {
        drawRect(baseGradient)
        clipRect {
            drawCircle(topLeftGlow.brush, topLeftGlow.radius, topLeftGlow.center)
            drawCircle(midRightGlow.brush, midRightGlow.radius, midRightGlow.center)
            drawCircle(lowerLeftGlow.brush, lowerLeftGlow.radius, lowerLeftGlow.center)
            for (i in traces.indices) {
                val trace = traces[i]
                drawPath(trace.path, trace.color, style = traceStroke)
                drawCircle(trace.color, nodeRadius, trace.end, style = nodeStroke)
                drawCircle(trace.nodeCoreColor, nodeCoreRadius, trace.end)
            }
            for (i in crosshairs.indices) {
                val cross = crosshairs[i]
                drawLine(cross.color, cross.hStart, cross.hEnd, traceStrokePx)
                drawLine(cross.color, cross.vStart, cross.vEnd, traceStrokePx)
            }
        }
    }
}

private fun buildCachedMarginTraces(
    width: Float,
    fieldHeight: Float,
    texture: CyberCircuitTexture,
): Array<CachedCircuitTrace> {
    val random = Random(CIRCUIT_SEED)
    val marginWidth = width * 0.24f
    val count = 14
    return Array(count) { i ->
        val rightSide = i % 2 == 1
        val startX = if (rightSide) width + 2f else -2f
        val dir = if (rightSide) -1f else 1f
        val y0 = (i + 0.35f) * (fieldHeight / count) + (random.nextFloat() - 0.5f) * 28f
        val seg1 = marginWidth * (0.28f + random.nextFloat() * 0.36f)
        val diag = marginWidth * (0.14f + random.nextFloat() * 0.16f)
        val dySign = if (random.nextBoolean()) 1f else -1f
        val seg2 = marginWidth * (0.18f + random.nextFloat() * 0.25f)
        val p1x = startX + dir * seg1
        val p2x = p1x + dir * diag
        val p2y = y0 + dySign * diag
        val end = Offset(p2x + dir * seg2, p2y)
        val path =
            Path().apply {
                moveTo(startX, y0)
                lineTo(p1x, y0)
                lineTo(p2x, p2y)
                lineTo(end.x, end.y)
            }
        val alpha = 0.12f + random.nextFloat() * 0.08f
        val color =
            if (i % 3 == 0) texture.primaryGlow.copy(alpha = alpha * 0.85f)
            else texture.trace.copy(alpha = alpha * 1.45f)
        CachedCircuitTrace(path, end, color, color.copy(alpha = color.alpha * 0.55f))
    }
}

private fun buildCachedCrosshairs(
    width: Float,
    fieldHeight: Float,
    tickColor: Color,
): Array<CachedCrosshair> {
    val random = Random(CIRCUIT_SEED + 7)
    val count = 10
    return Array(count) { i ->
        val rightSide = i % 2 == 0
        val x =
            if (rightSide) width * (0.86f + random.nextFloat() * 0.11f)
            else width * (0.03f + random.nextFloat() * 0.11f)
        val y = (i + 0.5f) * (fieldHeight / count)
        val half = 3f + random.nextFloat() * 2.5f
        val alpha = 0.14f + random.nextFloat() * 0.08f
        CachedCrosshair(
            hStart = Offset(x - half, y),
            hEnd = Offset(x + half, y),
            vStart = Offset(x, y - half),
            vEnd = Offset(x, y + half),
            color = tickColor.copy(alpha = alpha),
        )
    }
}

private fun Density.buildCyberTitleBar(w: Float, h: Float, trim: CyberTrim): CachedCyberTitleBar {
    val stepY = h - 3.dp.toPx()
    val riseY = h - 8.dp.toPx()
    val leftTabEnd = w * 0.16f
    val stepRiseStart = w * 0.72f
    val stepRiseEnd = w * 0.75f
    val steppedPath =
        Path().apply {
            moveTo(0f, stepY)
            lineTo(stepRiseStart, stepY)
            lineTo(stepRiseEnd, riseY)
            lineTo(w, riseY)
        }
    val leftTab =
        Path().apply {
            moveTo(0f, stepY - 1.dp.toPx())
            lineTo(leftTabEnd, stepY - 1.dp.toPx())
            lineTo(leftTabEnd - 5.dp.toPx(), h)
            lineTo(0f, h)
            close()
        }
    val hatchTop = riseY + 2.5.dp.toPx()
    val hatchBottom = h - 1.dp.toPx()
    val hatchStart = stepRiseEnd + 4.dp.toPx()
    val hatchStep = 4.dp.toPx()
    val hatchSkew = 2.5.dp.toPx()
    val hatches =
        Array(6) { i ->
            val x = hatchStart + i * hatchStep
            CachedSegment(Offset(x + hatchSkew, hatchTop), Offset(x, hatchBottom))
        }
    return CachedCyberTitleBar(
        neonBrush = Brush.horizontalGradient(listOf(trim.primaryNeon, trim.secondaryNeon)),
        steppedPath = steppedPath,
        haloStroke = Stroke(5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
        coreStroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
        leftTab = leftTab,
        hatches = hatches,
        hatchStroke = 1.dp.toPx(),
        dotRadius = 1.6.dp.toPx(),
        dots =
            arrayOf(
                Offset(leftTabEnd + 36.dp.toPx(), h - 1.5.dp.toPx()),
                Offset(w - 14.dp.toPx(), h - 3.dp.toPx()),
            ),
    )
}

/**
 * Draws the stepped neon cyan-to-magenta HUD bar trim along the bottom of a title bar, or a subtle
 * ambient cyber glow inside a drawer VM header card when [trim.subtle] is true.
 */
internal fun Modifier.cyberpunkBar(trim: CyberTrim): Modifier = drawWithCache {
    if (trim.subtle) {
        val topGlow =
            Brush.horizontalGradient(
                listOf(
                    trim.primaryNeon.copy(alpha = 0.08f),
                    Color.Transparent,
                    trim.secondaryNeon.copy(alpha = 0.08f),
                ),
            )
        onDrawWithContent {
            drawContent()
            drawRect(topGlow, Offset.Zero, size)
        }
    } else {
        val bar = buildCyberTitleBar(size.width, size.height, trim)
        val hatchColor = trim.secondaryNeon.copy(alpha = 0.55f)
        onDrawWithContent {
            drawContent()
            drawPath(bar.steppedPath, bar.neonBrush, alpha = 0.24f, style = bar.haloStroke)
            drawPath(bar.steppedPath, bar.neonBrush, alpha = 0.95f, style = bar.coreStroke)
            drawPath(bar.leftTab, trim.primaryNeon)
            for (i in bar.hatches.indices) {
                drawLine(hatchColor, bar.hatches[i].start, bar.hatches[i].end, bar.hatchStroke)
            }
            drawCircle(trim.tickAccent, bar.dotRadius, bar.dots[0])
            drawCircle(trim.tickAccent, bar.dotRadius, bar.dots[1])
        }
    }
}

private fun buildHudCornerBrackets(
    w: Float,
    h: Float,
    inset: Float,
    cut: Float,
    density: Density,
): Array<Path> =
    with(density) {
        val armH = (w * 0.10f).coerceIn(10.dp.toPx(), 26.dp.toPx())
        val armV = (h * 0.20f).coerceIn(10.dp.toPx(), 24.dp.toPx())
        val tl =
            Path().apply {
                moveTo(inset, inset + cut + armV)
                lineTo(inset, inset + cut)
                lineTo(inset + cut, inset)
                lineTo(inset + cut + armH, inset)
            }
        val bl =
            Path().apply {
                moveTo(inset, h - inset - cut - armV * 0.7f)
                lineTo(inset, h - inset - cut)
                lineTo(inset + cut, h - inset)
                lineTo(inset + cut + armH, h - inset)
            }
        val tr =
            Path().apply {
                moveTo(w - inset - cut - armH, inset)
                lineTo(w - inset - cut, inset)
                lineTo(w - inset, inset + cut)
                lineTo(w - inset, inset + cut + armV * 0.7f)
            }
        val br =
            Path().apply {
                moveTo(w - inset, h - inset - cut - armV)
                lineTo(w - inset, h - inset - cut)
                lineTo(w - inset - cut, h - inset)
                lineTo(w - inset - cut - armH, h - inset)
            }
        arrayOf(tl, bl, tr, br)
    }

private fun buildHudFrameTicks(
    w: Float,
    h: Float,
    inset: Float,
    cut: Float,
    density: Density,
): Array<CachedSegment> =
    with(density) {
        val hatchStart = inset + cut + 28.dp.toPx()
        val hatchStep = 4.dp.toPx()
        val hatchLen = 3.5.dp.toPx()
        val hatchSkew = 2.dp.toPx()
        val brStart = w - inset - cut - 48.dp.toPx()
        val topY = inset + 1.5.dp.toPx()
        val botY = h - inset - 1.5.dp.toPx()
        Array(10) { i ->
            if (i < 5) {
                val x = hatchStart + i * hatchStep
                CachedSegment(Offset(x + hatchSkew, topY), Offset(x, topY + hatchLen))
            } else {
                val x = brStart + (i - 5) * hatchStep
                CachedSegment(Offset(x + hatchSkew, botY - hatchLen), Offset(x, botY))
            }
        }
    }

private fun chamferedRectPath(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    cut: Float,
): Path =
    Path().apply {
        moveTo(left + cut, top)
        lineTo(right - cut, top)
        lineTo(right, top + cut)
        lineTo(right, bottom - cut)
        lineTo(right - cut, bottom)
        lineTo(left + cut, bottom)
        lineTo(left, bottom - cut)
        lineTo(left, top + cut)
        close()
    }

private fun DrawScope.drawHudCornerCrosshair(
    center: Offset,
    half: Float,
    color: Color,
    strokeWidth: Float,
) {
    drawLine(
        color,
        Offset(center.x - half, center.y),
        Offset(center.x + half, center.y),
        strokeWidth,
    )
    drawLine(
        color,
        Offset(center.x, center.y - half),
        Offset(center.x, center.y + half),
        strokeWidth,
    )
}

/**
 * Draws the signature chamfered Cyberpunk HUD frame around a card or banner: a crisp octagonal
 * cyan-to-magenta gradient hairline, soft outer neon halo, thickened opposing corner brackets, and
 * optional micro hatch ticks + corner crosshairs.
 */
internal fun Modifier.cyberpunkHudFrame(
    cut: Dp = 10.dp,
    accentStart: Color = CyberpunkNeonCyan,
    accentEnd: Color = CyberpunkNeonMagenta,
    showTicks: Boolean = true,
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val cutPx = cut.toPx().coerceAtMost(size.minDimension * 0.25f)
    val inset = 1.dp.toPx()
    val framePath = chamferedRectPath(inset, inset, w - inset, h - inset, cutPx)
    val gradBrush = Brush.horizontalGradient(listOf(accentStart, accentEnd))
    val haloStroke = Stroke(4.dp.toPx(), join = StrokeJoin.Miter)
    val coreStroke = Stroke(1.25.dp.toPx(), join = StrokeJoin.Miter)
    val bracketStroke = Stroke(2.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    val brackets = buildHudCornerBrackets(w, h, inset, cutPx, this)
    val hasTicks = showTicks && w > 120.dp.toPx() && h > 72.dp.toPx()
    val ticks = if (hasTicks) buildHudFrameTicks(w, h, inset, cutPx, this) else emptyArray()
    val tickStrokePx = 1.dp.toPx()
    val startTickColor = accentStart.copy(alpha = 0.65f)
    val endTickColor = accentEnd.copy(alpha = 0.65f)
    val crossHalf = 2.dp.toPx()
    val crossOff = inset + cutPx * 0.72f + 4.dp.toPx()
    val tlCrossCenter = Offset(crossOff, crossOff)
    val brCrossCenter = Offset(w - crossOff, h - crossOff)
    val tlCrossColor = accentStart.copy(alpha = 0.55f)
    val brCrossColor = accentEnd.copy(alpha = 0.55f)
    onDrawWithContent {
        drawContent()
        drawPath(framePath, gradBrush, alpha = 0.16f, style = haloStroke)
        drawPath(framePath, gradBrush, alpha = 0.88f, style = coreStroke)
        drawPath(brackets[0], accentStart, style = bracketStroke)
        drawPath(brackets[1], accentStart, style = bracketStroke)
        drawPath(brackets[2], accentEnd, style = bracketStroke)
        drawPath(brackets[3], accentEnd, style = bracketStroke)
        if (hasTicks) {
            for (i in 0 until 5) {
                drawLine(startTickColor, ticks[i].start, ticks[i].end, tickStrokePx)
            }
            for (i in 5 until 10) {
                drawLine(endTickColor, ticks[i].start, ticks[i].end, tickStrokePx)
            }
            drawHudCornerCrosshair(tlCrossCenter, crossHalf, tlCrossColor, tickStrokePx)
            drawHudCornerCrosshair(brCrossCenter, crossHalf, brCrossColor, tickStrokePx)
        }
    }
}

private val FarSkylineTowers =
    listOf(
        SkylineTower(0.49f, 0.08f, 0.52f, hasSpire = false, chamferLeft = true, 0, 0),
        SkylineTower(0.58f, 0.09f, 0.66f, hasSpire = true, chamferLeft = false, 1, 0),
        SkylineTower(0.68f, 0.07f, 0.48f, hasSpire = false, chamferLeft = true, 0, 1),
        SkylineTower(0.76f, 0.10f, 0.74f, hasSpire = true, chamferLeft = true, -1, 1),
        SkylineTower(0.87f, 0.09f, 0.62f, hasSpire = false, chamferLeft = false, 0, 0),
        SkylineTower(0.95f, 0.07f, 0.70f, hasSpire = true, chamferLeft = true, -1, 2),
    )

private val MidSkylineTowers =
    listOf(
        SkylineTower(0.55f, 0.09f, 0.44f, hasSpire = false, chamferLeft = false, 1, 2),
        SkylineTower(0.65f, 0.11f, 0.68f, hasSpire = true, chamferLeft = true, -1, 0),
        SkylineTower(0.80f, 0.10f, 0.60f, hasSpire = false, chamferLeft = false, 1, 1),
        SkylineTower(0.91f, 0.11f, 0.78f, hasSpire = true, chamferLeft = true, -1, 1),
    )

private val NearSkylineTowers =
    listOf(
        SkylineTower(0.61f, 0.08f, 0.34f, hasSpire = false, chamferLeft = true, 1, 0),
        SkylineTower(0.85f, 0.09f, 0.48f, hasSpire = false, chamferLeft = false, -1, 0),
        SkylineTower(0.96f, 0.07f, 0.56f, hasSpire = false, chamferLeft = true, -1, 2),
    )

private fun accentColorFor(accent: Int): Color =
    when (accent) {
        1 -> CyberpunkNeonMagenta
        2 -> CyberpunkSignAmber
        else -> CyberpunkNeonCyan
    }

private fun Density.buildTowerWindows(
    left: Float,
    top: Float,
    width: Float,
    bottom: Float,
    alpha: Float,
    random: Random,
): Array<CachedRect> {
    val cols = 3
    val padX = width * 0.16f
    val cellW = (width - padX * 2f) / cols
    val winW = (cellW * 0.58f).coerceAtLeast(1.5f)
    val winH = 2.dp.toPx()
    val rowStep = 6.dp.toPx()
    val rects = mutableListOf<CachedRect>()
    var y = top
    while (y < bottom) {
        for (c in 0 until cols) {
            val roll = random.nextFloat()
            if (roll <= 0.56f) continue
            val winColor =
                when {
                    roll > 0.90f -> CyberpunkNeonMagenta
                    roll > 0.76f -> CyberpunkSignAmber
                    else -> CyberpunkNeonCyan
                }
            rects +=
                CachedRect(
                    topLeft = Offset(left + padX + c * cellW, y),
                    size = Size(winW, winH),
                    color = winColor,
                    alpha = alpha * (0.45f + random.nextFloat() * 0.45f),
                )
        }
        y += rowStep
    }
    return rects.toTypedArray()
}

private fun Density.buildVerticalNeonSign(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    side: Int,
    accent: Int,
    alpha: Float,
): TowerSign {
    val signColor = accentColorFor(accent)
    val signW = (width * 0.16f).coerceIn(2.6.dp.toPx(), 5.dp.toPx())
    val signH = (height * 0.36f).coerceIn(14.dp.toPx(), 36.dp.toPx())
    val signX = if (side < 0) left - signW * 0.35f else left + width - signW * 0.65f
    val signY = top + height * 0.16f
    val pad = 2.dp.toPx()
    val halo =
        CachedRect(
            Offset(signX - pad, signY - pad),
            Size(signW + pad * 2f, signH + pad * 2f),
            signColor,
            alpha * 0.22f,
        )
    val rail = CachedRect(Offset(signX, signY), Size(signW, signH), CyberpunkObsidian, 0.72f)
    // Segmented dashed neon-tube glyphs instead of a solid rectangle.
    val segCount = 5
    val gap = 2.dp.toPx()
    val segH = ((signH - gap * (segCount - 1)) / segCount).coerceAtLeast(1.8.dp.toPx())
    val inset = 0.5.dp.toPx()
    val brightAlpha = (alpha * 1.15f).coerceAtMost(0.95f)
    val segments =
        Array(segCount) { i ->
            val segW = if (i % 2 == 0) signW else (signW * 0.72f).coerceAtLeast(1.5.dp.toPx())
            val segX = signX + (signW - segW) * 0.5f
            val y = signY + i * (segH + gap)
            val h = if (i == 2) (segH * 0.76f).coerceAtLeast(1.4.dp.toPx()) else segH - inset
            CachedRect(Offset(segX, y), Size(segW, h), signColor, brightAlpha)
        }
    return TowerSign(halo, rail, segments)
}

private fun Density.buildCachedTower(
    w: Float,
    h: Float,
    streetY: Float,
    tower: SkylineTower,
    bodyColor: Color,
    windowAlpha: Float,
    random: Random,
): CachedTower {
    val left = w * tower.xFrac
    val tw = w * tower.widthFrac
    val th = streetY * tower.heightFrac
    val top = streetY - th
    val bevel = if (tower.chamferLeft) tw * 0.24f else 0f
    val silhouette =
        Path().apply {
            moveTo(left + bevel, top)
            lineTo(left + tw, top)
            lineTo(left + tw, streetY)
            lineTo(left, streetY)
            lineTo(left, top + bevel)
            close()
        }
    val rimColor = accentColorFor(tower.signAccent).copy(alpha = windowAlpha * 0.70f)
    val rim =
        TowerRim(
            color = rimColor,
            start = Offset(left + bevel, top + 0.5f),
            end = Offset(left + tw, top + 0.5f),
            sideColor = rimColor.copy(alpha = rimColor.alpha * 0.60f),
            sideStart = Offset(left + tw - 0.5f, top),
            sideEnd = Offset(left + tw - 0.5f, streetY),
        )
    val spireX = left + tw * 0.68f
    val spire =
        if (tower.hasSpire) {
            CachedSegment(
                Offset(spireX, top),
                Offset(spireX, (top - h * 0.13f).coerceAtLeast(h * 0.04f)),
            )
        } else {
            null
        }
    val sign =
        if (tower.signSide != 0) {
            buildVerticalNeonSign(left, top, tw, th, tower.signSide, tower.signAccent, windowAlpha)
        } else {
            null
        }
    return CachedTower(
        silhouette = silhouette,
        bodyColor = bodyColor,
        rim = rim,
        spire = spire,
        sign = sign,
        windows =
            buildTowerWindows(
                left,
                top + bevel + 4.dp.toPx(),
                tw,
                streetY - 6.dp.toPx(),
                windowAlpha,
                random,
            ),
    )
}

private fun Density.buildCachedSkylineLayer(
    w: Float,
    h: Float,
    streetY: Float,
    towers: List<SkylineTower>,
    bodyColor: Color,
    windowAlpha: Float,
): Array<CachedTower> {
    val random = Random(SKYLINE_SEED + towers.size * 31)
    return Array(towers.size) { i ->
        buildCachedTower(w, h, streetY, towers[i], bodyColor, windowAlpha, random)
    }
}

private fun Density.buildStreetReflections(
    w: Float,
    h: Float,
    streetY: Float,
    texture: CyberCircuitTexture,
): Array<CachedRect> {
    val streetH = h - streetY
    val fracs = floatArrayOf(0.56f, 0.61f, 0.68f, 0.75f, 0.81f, 0.87f, 0.92f, 0.96f)
    val colors =
        arrayOf(
            texture.primaryGlow,
            CyberpunkSignAmber,
            texture.primaryGlow,
            texture.secondaryGlow,
            texture.primaryGlow,
            texture.secondaryGlow,
            CyberpunkSignAmber,
            texture.secondaryGlow,
        )
    val list = ArrayList<CachedRect>(fracs.size * 3)
    for (i in fracs.indices) {
        val x = w * fracs[i]
        val col = colors[i]
        val barW = (3f + (i % 3) * 1.4f).dp.toPx()
        // Three broken vertical shimmer bars per lane mirroring overhead signage.
        list +=
            CachedRect(
                Offset(x - barW * 0.5f, streetY + streetH * 0.08f),
                Size(barW, streetH * 0.18f),
                col,
                0.24f,
            )
        list +=
            CachedRect(
                Offset(x - barW * 0.65f, streetY + streetH * 0.34f),
                Size(barW * 1.3f, streetH * 0.20f),
                col,
                0.18f,
            )
        list +=
            CachedRect(
                Offset(x - barW * 0.45f, streetY + streetH * 0.64f),
                Size(barW * 0.9f, streetH * 0.14f),
                col,
                0.12f,
            )
    }
    return list.toTypedArray()
}

private fun Density.buildCityStreet(
    w: Float,
    h: Float,
    streetY: Float,
    texture: CyberCircuitTexture,
): CityStreet {
    val vanish = Offset(w * 0.78f, streetY)
    val segments = ArrayList<CachedSegment>(11)
    val alphas = FloatArray(11)
    var idx = 0
    for (i in -3..4) {
        segments += CachedSegment(vanish, Offset(vanish.x + i * (w * 0.085f), h))
        alphas[idx++] = 0.22f
    }
    for (row in 1..3) {
        val t = row / 4f
        val y = streetY + (h - streetY) * (t * t)
        segments += CachedSegment(Offset(w * 0.50f, y), Offset(w, y))
        alphas[idx++] = 0.16f + t * 0.14f
    }
    val horizonStartX = w * 0.46f
    return CityStreet(
        topY = streetY,
        brush =
            Brush.verticalGradient(
                listOf(CyberpunkTowerNear, CyberpunkObsidian),
                startY = streetY,
                endY = h.coerceAtLeast(streetY + 1f),
            ),
        horizonBrush =
            Brush.horizontalGradient(
                listOf(
                    Color.Transparent,
                    texture.primaryGlow.copy(alpha = 0.55f),
                    texture.secondaryGlow.copy(alpha = 0.65f),
                ),
                startX = horizonStartX,
                endX = w.coerceAtLeast(horizonStartX + 1f),
            ),
        horizonStartX = horizonStartX,
        gridLines = segments.toTypedArray(),
        gridAlphas = alphas,
        reflections = buildStreetReflections(w, h, streetY, texture),
    )
}

private fun Density.buildCitySkyline(
    w: Float,
    h: Float,
    streetY: Float,
    texture: CyberCircuitTexture,
): CitySkyline {
    val arc1 =
        CityArc(
            path =
                Path().apply {
                    moveTo(w * 0.55f, h * 0.68f)
                    quadraticTo(w * 0.76f, h * 0.30f, w * 0.99f, h * 0.48f)
                },
            color = texture.primaryGlow,
            haloStroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round),
            coreStroke = Stroke(1.25.dp.toPx(), cap = StrokeCap.Round),
        )
    val arc2 =
        CityArc(
            path =
                Path().apply {
                    moveTo(w * 0.61f, h * 0.76f)
                    quadraticTo(w * 0.80f, h * 0.48f, w * 0.99f, h * 0.64f)
                },
            color = texture.secondaryGlow,
            haloStroke = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round),
            coreStroke = Stroke(1.dp.toPx(), cap = StrokeCap.Round),
        )
    val strokes =
        CityStrokes(
            rimPx = 1.dp.toPx(),
            sideRimPx = 0.8.dp.toPx(),
            spirePx = 1.dp.toPx(),
            beaconRadiusPx = 1.5.dp.toPx(),
            gridPx = 0.8.dp.toPx(),
            rainPx = 0.8.dp.toPx(),
        )
    return CitySkyline(
        far = buildCachedSkylineLayer(w, h, streetY, FarSkylineTowers, CyberpunkTowerFar, 0.32f),
        mid = buildCachedSkylineLayer(w, h, streetY, MidSkylineTowers, CyberpunkTowerMid, 0.56f),
        near = buildCachedSkylineLayer(w, h, streetY, NearSkylineTowers, CyberpunkTowerNear, 0.74f),
        arcs = arrayOf(arc1, arc2),
        strokes = strokes,
    )
}

private fun buildCityRain(w: Float, h: Float): CityRain {
    val random = Random(SKYLINE_SEED + 13)
    val alphas = FloatArray(18)
    val drops =
        Array(18) { i ->
            val x = w * (0.50f + random.nextFloat() * 0.48f)
            val y = h * (0.04f + random.nextFloat() * 0.72f)
            val len = 10f + random.nextFloat() * 14f
            alphas[i] = 0.10f + random.nextFloat() * 0.16f
            CachedSegment(Offset(x, y), Offset(x - len * 0.18f, y + len))
        }
    return CityRain(drops, alphas)
}

private fun Density.buildCachedHeroCity(
    w: Float,
    h: Float,
    texture: CyberCircuitTexture,
): CachedHeroCity {
    val streetY = h * 0.84f
    return CachedHeroCity(
        w = w,
        h = h,
        skyBrush =
            Brush.verticalGradient(listOf(CyberpunkSkyTop, CyberpunkSkyMid, CyberpunkSkyHorizon)),
        magentaGlow =
            buildRadialGlow(texture.secondaryGlow, 0.28f, Offset(w * 0.90f, h * 0.66f), w * 0.48f),
        cyanGlow =
            buildRadialGlow(texture.primaryGlow, 0.24f, Offset(w * 0.70f, h * 0.54f), w * 0.40f),
        skyline = buildCitySkyline(w, h, streetY, texture),
        street = buildCityStreet(w, h, streetY, texture),
        rain = buildCityRain(w, h),
    )
}

private fun DrawScope.drawCachedTowers(towers: Array<CachedTower>, strokes: CityStrokes) {
    for (i in towers.indices) {
        val tower = towers[i]
        drawPath(tower.silhouette, tower.bodyColor)
        drawLine(tower.rim.color, tower.rim.start, tower.rim.end, strokes.rimPx)
        drawLine(tower.rim.sideColor, tower.rim.sideStart, tower.rim.sideEnd, strokes.sideRimPx)
        val spire = tower.spire
        if (spire != null) {
            drawLine(CyberpunkTrace, spire.start, spire.end, strokes.spirePx, alpha = 0.7f)
            drawCircle(CyberpunkNeonMagenta, strokes.beaconRadiusPx, spire.end, alpha = 0.9f)
        }
        for (j in tower.windows.indices) {
            val win = tower.windows[j]
            drawRect(win.color, win.topLeft, win.size, alpha = win.alpha)
        }
        val sign = tower.sign
        if (sign != null) {
            drawRect(sign.halo.color, sign.halo.topLeft, sign.halo.size, alpha = sign.halo.alpha)
            drawRect(sign.rail.color, sign.rail.topLeft, sign.rail.size, alpha = sign.rail.alpha)
            for (s in sign.segments.indices) {
                val seg = sign.segments[s]
                drawRect(seg.color, seg.topLeft, seg.size, alpha = seg.alpha)
            }
        }
    }
}

private fun DrawScope.drawCityStreet(
    street: CityStreet,
    w: Float,
    h: Float,
    glow: Color,
    strokes: CityStrokes,
) {
    drawRect(street.brush, Offset(0f, street.topY), Size(w, h - street.topY))
    for (r in street.reflections.indices) {
        val ref = street.reflections[r]
        drawRect(ref.color, ref.topLeft, ref.size, alpha = ref.alpha)
    }
    drawLine(
        street.horizonBrush,
        Offset(street.horizonStartX, street.topY),
        Offset(w, street.topY),
        strokes.rimPx,
    )
    for (g in street.gridLines.indices) {
        val seg = street.gridLines[g]
        drawLine(glow, seg.start, seg.end, strokes.gridPx, alpha = street.gridAlphas[g])
    }
}

/**
 * Procedural Compose Canvas Neo-Tokyo night megacity skyline for the Connect hero card: layered
 * dark towers with segmented neon cyan, magenta, and amber vertical signage, window grids, arcing
 * data-stream light trails, wet street reflection grid with puddle reflections, and subtle rain.
 */
@Composable
internal fun CyberpunkHeroScene(
    texture: CyberCircuitTexture,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.drawWithCache {
            val city = buildCachedHeroCity(size.width, size.height, texture)
            val skyline = city.skyline
            val strokes = skyline.strokes
            onDrawBehind {
                clipRect {
                    drawRect(city.skyBrush)
                    drawCircle(
                        city.magentaGlow.brush,
                        city.magentaGlow.radius,
                        city.magentaGlow.center,
                    )
                    drawCircle(city.cyanGlow.brush, city.cyanGlow.radius, city.cyanGlow.center)
                    drawCachedTowers(skyline.far, strokes)
                    val arc1 = skyline.arcs[0]
                    drawPath(arc1.path, arc1.color, alpha = 0.24f, style = arc1.haloStroke)
                    drawPath(arc1.path, arc1.color, alpha = 0.75f, style = arc1.coreStroke)
                    val arc2 = skyline.arcs[1]
                    drawPath(arc2.path, arc2.color, alpha = 0.20f, style = arc2.haloStroke)
                    drawPath(arc2.path, arc2.color, alpha = 0.70f, style = arc2.coreStroke)
                    drawCachedTowers(skyline.mid, strokes)
                    drawCachedTowers(skyline.near, strokes)
                    drawCityStreet(city.street, city.w, city.h, texture.primaryGlow, strokes)
                    for (d in city.rain.drops.indices) {
                        val drop = city.rain.drops[d]
                        drawLine(
                            texture.primaryGlow,
                            drop.start,
                            drop.end,
                            strokes.rainPx,
                            StrokeCap.Round,
                            alpha = city.rain.alphas[d],
                        )
                    }
                }
            }
        },
    )
}
