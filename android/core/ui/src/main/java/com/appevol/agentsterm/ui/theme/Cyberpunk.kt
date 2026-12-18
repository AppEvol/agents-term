package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/*
 * The Cyberpunk theme's Neo-Tokyo HUD artistry: obsidian-indigo screens with whisper-soft margin
 * PCB circuit traces, stepped neon cyan-to-magenta title bar trim, chamfered octagonal HUD frames
 * with glowing corner brackets and hatch ticks, and a procedural rain-slicked cyberpunk skyline on
 * the Connect hero. Everything is drawn from fixed seeds so it scales cleanly at every density and
 * stays deterministic in golden tests.
 */

internal val CyberpunkMaxCut: Dp = 10.dp

private const val CIRCUIT_SEED = 2077
private const val SKYLINE_SEED = 2099
private val CircuitFieldHeight = 1000.dp

private class CircuitTrace(
    val points: List<Offset>,
    val alpha: Float,
    val accent: Boolean,
)

private class HudCrosshair(
    val center: Offset,
    val halfSize: Float,
    val alpha: Float,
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
    val traces = generateMarginTraces(width, fieldHeight)
    val crosshairs = generateHudCrosshairs(width, fieldHeight)
    val baseGradient =
        Brush.verticalGradient(
            listOf(background, CyberpunkSurface, background),
            startY = 0f,
            endY = fieldHeight,
        )
    val topLeftGlow =
        Brush.radialGradient(
            colors = listOf(texture.primaryGlow.copy(alpha = 0.06f), Color.Transparent),
            center = Offset(width * 0.08f, width * 0.28f),
            radius = width * 0.72f,
        )
    val midRightGlow =
        Brush.radialGradient(
            colors = listOf(texture.secondaryGlow.copy(alpha = 0.055f), Color.Transparent),
            center = Offset(width * 0.94f, width * 0.92f),
            radius = width * 0.75f,
        )
    val lowerLeftGlow =
        Brush.radialGradient(
            colors = listOf(texture.primaryGlow.copy(alpha = 0.045f), Color.Transparent),
            center = Offset(width * 0.06f, width * 1.65f),
            radius = width * 0.68f,
        )
    val traceStroke = 1.dp.toPx()
    val nodeRadius = 2.dp.toPx()

    onDrawBehind {
        drawRect(baseGradient)
        clipRect {
            drawRect(topLeftGlow)
            drawRect(midRightGlow)
            drawRect(lowerLeftGlow)
            for (trace in traces) {
                drawCircuitTrace(trace, texture, traceStroke, nodeRadius)
            }
            for (cross in crosshairs) {
                drawCrosshair(cross.center, cross.halfSize, texture.tick.copy(alpha = cross.alpha))
            }
        }
    }
}

private fun generateMarginTraces(width: Float, fieldHeight: Float): List<CircuitTrace> {
    val random = Random(CIRCUIT_SEED)
    val traces = mutableListOf<CircuitTrace>()
    val marginWidth = width * 0.24f
    val count = 14
    for (i in 0 until count) {
        val rightSide = i % 2 == 1
        val startX = if (rightSide) width + 2f else -2f
        val dir = if (rightSide) -1f else 1f
        val y0 = (i + 0.35f) * (fieldHeight / count) + (random.nextFloat() - 0.5f) * 28f
        val seg1 = marginWidth * (0.28f + random.nextFloat() * 0.36f)
        val diag = marginWidth * (0.14f + random.nextFloat() * 0.16f)
        val dySign = if (random.nextBoolean()) 1f else -1f
        val seg2 = marginWidth * (0.18f + random.nextFloat() * 0.25f)
        val p0 = Offset(startX, y0)
        val p1 = Offset(startX + dir * seg1, y0)
        val p2 = Offset(p1.x + dir * diag, y0 + dySign * diag)
        val p3 = Offset(p2.x + dir * seg2, p2.y)
        traces +=
            CircuitTrace(
                points = listOf(p0, p1, p2, p3),
                alpha = 0.12f + random.nextFloat() * 0.08f,
                accent = i % 3 == 0,
            )
    }
    return traces
}

private fun generateHudCrosshairs(width: Float, fieldHeight: Float): List<HudCrosshair> {
    val random = Random(CIRCUIT_SEED + 7)
    val list = mutableListOf<HudCrosshair>()
    val count = 10
    for (i in 0 until count) {
        val rightSide = i % 2 == 0
        val x =
            if (rightSide) {
                width * (0.86f + random.nextFloat() * 0.11f)
            } else {
                width * (0.03f + random.nextFloat() * 0.11f)
            }
        val y = (i + 0.5f) * (fieldHeight / count)
        list +=
            HudCrosshair(
                center = Offset(x, y),
                halfSize = 3f + random.nextFloat() * 2.5f,
                alpha = 0.14f + random.nextFloat() * 0.08f,
            )
    }
    return list
}

private fun DrawScope.drawCircuitTrace(
    trace: CircuitTrace,
    texture: CyberCircuitTexture,
    strokePx: Float,
    nodeRadius: Float,
) {
    val color =
        if (trace.accent) {
            texture.primaryGlow.copy(alpha = trace.alpha * 0.85f)
        } else {
            texture.trace.copy(alpha = trace.alpha * 1.45f)
        }
    val path =
        Path().apply {
            val first = trace.points.first()
            moveTo(first.x, first.y)
            for (idx in 1 until trace.points.size) {
                val pt = trace.points[idx]
                lineTo(pt.x, pt.y)
            }
        }
    drawPath(path, color, style = Stroke(strokePx, cap = StrokeCap.Square, join = StrokeJoin.Miter))
    val end = trace.points.last()
    drawCircle(color, radius = nodeRadius, center = end, style = Stroke(strokePx))
    drawCircle(color.copy(alpha = color.alpha * 0.55f), radius = nodeRadius * 0.45f, center = end)
}

private fun DrawScope.drawCrosshair(center: Offset, half: Float, color: Color) {
    val stroke = 1.dp.toPx()
    drawLine(color, Offset(center.x - half, center.y), Offset(center.x + half, center.y), stroke)
    drawLine(color, Offset(center.x, center.y - half), Offset(center.x, center.y + half), stroke)
}

/**
 * Draws the stepped neon cyan-to-magenta HUD bar trim along the bottom of a title bar, or a subtle
 * ambient cyber glow inside a drawer VM header card when [trim.subtle] is true.
 */
internal fun Modifier.cyberpunkBar(trim: CyberTrim): Modifier = drawWithContent {
    drawContent()
    if (trim.subtle) {
        drawCyberPanelHeaderAccent(trim)
    } else {
        drawCyberTitleBarTrim(trim)
    }
}

private fun DrawScope.drawCyberTitleBarTrim(trim: CyberTrim) {
    val w = size.width
    val h = size.height
    val stepY = h - 3.dp.toPx()
    val riseY = h - 8.dp.toPx()
    val leftTabEnd = w * 0.16f
    val stepRiseStart = w * 0.72f
    val stepRiseEnd = w * 0.75f

    // Subtle neon ambient halo directly above the divider line.
    val neonBrush = Brush.horizontalGradient(listOf(trim.primaryNeon, trim.secondaryNeon))
    val steppedPath =
        Path().apply {
            moveTo(0f, stepY)
            lineTo(stepRiseStart, stepY)
            lineTo(stepRiseEnd, riseY)
            lineTo(w, riseY)
        }
    drawPath(
        path = steppedPath,
        brush = neonBrush,
        alpha = 0.24f,
        style = Stroke(width = 5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
    )
    drawPath(
        path = steppedPath,
        brush = neonBrush,
        alpha = 0.95f,
        style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
    )

    // Bold glowing cyan chamfered anchor tab on the bottom-left edge.
    val leftTab =
        Path().apply {
            moveTo(0f, stepY - 1.dp.toPx())
            lineTo(leftTabEnd, stepY - 1.dp.toPx())
            lineTo(leftTabEnd - 5.dp.toPx(), h)
            lineTo(0f, h)
            close()
        }
    drawPath(leftTab, trim.primaryNeon)

    // Tiny diagonal HUD hatch ticks below the raised right shoulder.
    val hatchStroke = 1.dp.toPx()
    val hatchColor = trim.secondaryNeon.copy(alpha = 0.55f)
    val hatchTop = riseY + 2.5.dp.toPx()
    val hatchBottom = h - 1.dp.toPx()
    val hatchStart = stepRiseEnd + 4.dp.toPx()
    val hatchStep = 4.dp.toPx()
    for (i in 0 until 6) {
        val x = hatchStart + i * hatchStep
        drawLine(
            color = hatchColor,
            start = Offset(x + 2.5.dp.toPx(), hatchTop),
            end = Offset(x, hatchBottom),
            strokeWidth = hatchStroke,
        )
    }

    // Two cyber-yellow HUD status micro-dots like the golden mockup.
    val dotRadius = 1.6.dp.toPx()
    drawCircle(trim.tickAccent, dotRadius, Offset(leftTabEnd + 36.dp.toPx(), h - 1.5.dp.toPx()))
    drawCircle(trim.tickAccent, dotRadius, Offset(w - 14.dp.toPx(), h - 3.dp.toPx()))
}

private fun DrawScope.drawCyberPanelHeaderAccent(trim: CyberTrim) {
    val w = size.width
    val topGlow =
        Brush.horizontalGradient(
            listOf(
                trim.primaryNeon.copy(alpha = 0.08f),
                Color.Transparent,
                trim.secondaryNeon.copy(alpha = 0.08f),
            ),
        )
    drawRect(topGlow, topLeft = Offset.Zero, size = Size(w, size.height))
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
): Modifier = drawWithContent {
    drawContent()
    val cutPx = cut.toPx().coerceAtMost(size.minDimension * 0.25f)
    val inset = 1.dp.toPx()
    val framePath = chamferedRectPath(inset, inset, size.width - inset, size.height - inset, cutPx)
    val gradBrush = Brush.horizontalGradient(listOf(accentStart, accentEnd))

    // Soft layered neon glow along the frame contour.
    drawPath(
        path = framePath,
        brush = gradBrush,
        alpha = 0.16f,
        style = Stroke(width = 4.dp.toPx(), join = StrokeJoin.Miter),
    )
    // Primary crisp hairline frame.
    drawPath(
        path = framePath,
        brush = gradBrush,
        alpha = 0.88f,
        style = Stroke(width = 1.25.dp.toPx(), join = StrokeJoin.Miter),
    )

    // Brightened corner HUD brackets on left-cyan and right-magenta edges.
    drawHudCornerBrackets(inset, cutPx, accentStart, accentEnd)

    if (showTicks && size.width > 120.dp.toPx() && size.height > 72.dp.toPx()) {
        drawHudFrameTicks(inset, cutPx, accentStart, accentEnd)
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

private fun DrawScope.drawHudCornerBrackets(
    inset: Float,
    cut: Float,
    leftColor: Color,
    rightColor: Color,
) {
    val w = size.width
    val h = size.height
    val armH = (w * 0.10f).coerceIn(10.dp.toPx(), 26.dp.toPx())
    val armV = (h * 0.20f).coerceIn(10.dp.toPx(), 24.dp.toPx())
    val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)

    // Top-left cyan bracket.
    val tl =
        Path().apply {
            moveTo(inset, inset + cut + armV)
            lineTo(inset, inset + cut)
            lineTo(inset + cut, inset)
            lineTo(inset + cut + armH, inset)
        }
    drawPath(tl, leftColor, style = stroke)

    // Bottom-left cyan bracket.
    val bl =
        Path().apply {
            moveTo(inset, h - inset - cut - armV * 0.7f)
            lineTo(inset, h - inset - cut)
            lineTo(inset + cut, h - inset)
            lineTo(inset + cut + armH, h - inset)
        }
    drawPath(bl, leftColor, style = stroke)

    // Top-right magenta bracket.
    val tr =
        Path().apply {
            moveTo(w - inset - cut - armH, inset)
            lineTo(w - inset - cut, inset)
            lineTo(w - inset, inset + cut)
            lineTo(w - inset, inset + cut + armV * 0.7f)
        }
    drawPath(tr, rightColor, style = stroke)

    // Bottom-right magenta bracket.
    val br =
        Path().apply {
            moveTo(w - inset, h - inset - cut - armV)
            lineTo(w - inset, h - inset - cut)
            lineTo(w - inset - cut, h - inset)
            lineTo(w - inset - cut - armH, h - inset)
        }
    drawPath(br, rightColor, style = stroke)
}

private fun DrawScope.drawHudFrameTicks(
    inset: Float,
    cut: Float,
    leftColor: Color,
    rightColor: Color,
) {
    val w = size.width
    val h = size.height
    val tickStroke = 1.dp.toPx()
    val hatchStart = inset + cut + 28.dp.toPx()
    val hatchStep = 4.dp.toPx()
    val hatchLen = 3.5.dp.toPx()

    // Top-left micro hatch marks.
    for (i in 0 until 5) {
        val x = hatchStart + i * hatchStep
        drawLine(
            color = leftColor.copy(alpha = 0.65f),
            start = Offset(x + 2.dp.toPx(), inset + 1.5.dp.toPx()),
            end = Offset(x, inset + 1.5.dp.toPx() + hatchLen),
            strokeWidth = tickStroke,
        )
    }

    // Bottom-right micro hatch marks.
    val brStart = w - inset - cut - 48.dp.toPx()
    for (i in 0 until 5) {
        val x = brStart + i * hatchStep
        drawLine(
            color = rightColor.copy(alpha = 0.65f),
            start = Offset(x + 2.dp.toPx(), h - inset - 1.5.dp.toPx() - hatchLen),
            end = Offset(x, h - inset - 1.5.dp.toPx()),
            strokeWidth = tickStroke,
        )
    }

    // Tiny HUD corner crosshairs.
    val crossHalf = 2.dp.toPx()
    val crossOffset = inset + cut * 0.72f + 4.dp.toPx()
    drawCrosshair(Offset(crossOffset, crossOffset), crossHalf, leftColor.copy(alpha = 0.55f))
    drawCrosshair(
        Offset(w - crossOffset, h - crossOffset),
        crossHalf,
        rightColor.copy(alpha = 0.55f),
    )
}

private val FarSkylineTowers =
    listOf(
        SkylineTower(0.42f, 0.08f, 0.52f, hasSpire = false, chamferLeft = true, 0, 0),
        SkylineTower(0.51f, 0.09f, 0.66f, hasSpire = true, chamferLeft = false, 1, 0),
        SkylineTower(0.61f, 0.07f, 0.48f, hasSpire = false, chamferLeft = true, 0, 1),
        SkylineTower(0.69f, 0.10f, 0.74f, hasSpire = true, chamferLeft = true, -1, 1),
        SkylineTower(0.80f, 0.09f, 0.62f, hasSpire = false, chamferLeft = false, 0, 0),
        SkylineTower(0.89f, 0.11f, 0.70f, hasSpire = true, chamferLeft = true, -1, 2),
    )

private val MidSkylineTowers =
    listOf(
        SkylineTower(0.48f, 0.09f, 0.44f, hasSpire = false, chamferLeft = false, 1, 2),
        SkylineTower(0.58f, 0.11f, 0.68f, hasSpire = true, chamferLeft = true, -1, 0),
        SkylineTower(0.73f, 0.10f, 0.60f, hasSpire = false, chamferLeft = false, 1, 1),
        SkylineTower(0.85f, 0.13f, 0.78f, hasSpire = true, chamferLeft = true, -1, 1),
    )

private val NearSkylineTowers =
    listOf(
        SkylineTower(0.54f, 0.08f, 0.34f, hasSpire = false, chamferLeft = true, 1, 0),
        SkylineTower(0.78f, 0.09f, 0.48f, hasSpire = false, chamferLeft = false, -1, 0),
        SkylineTower(0.91f, 0.10f, 0.56f, hasSpire = false, chamferLeft = true, -1, 2),
    )

/**
 * Procedural Compose Canvas Neo-Tokyo night megacity skyline for the Connect hero card: layered
 * dark towers with glowing neon cyan, magenta, and amber vertical signage, window grids, arcing
 * data-stream light trails, wet street reflection grid, and subtle diagonal rain streaks.
 */
@Composable
internal fun CyberpunkHeroScene(
    texture: CyberCircuitTexture,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val skyBrush =
                Brush.verticalGradient(
                    listOf(CyberpunkSkyTop, CyberpunkSkyMid, CyberpunkSkyHorizon),
                )
            val magentaHaze =
                Brush.radialGradient(
                    colors = listOf(texture.secondaryGlow.copy(alpha = 0.28f), Color.Transparent),
                    center = Offset(w * 0.88f, h * 0.66f),
                    radius = w * 0.48f,
                )
            val cyanHaze =
                Brush.radialGradient(
                    colors = listOf(texture.primaryGlow.copy(alpha = 0.24f), Color.Transparent),
                    center = Offset(w * 0.66f, h * 0.54f),
                    radius = w * 0.40f,
                )
            val rainDrops = generateHeroRain(w, h)

            onDrawBehind {
                clipRect {
                    drawRect(skyBrush)
                    drawRect(magentaHaze)
                    drawRect(cyanHaze)
                    drawSkylineLayer(FarSkylineTowers, CyberpunkTowerFar, windowAlpha = 0.28f)
                    drawNeonDataArcs(texture)
                    drawSkylineLayer(MidSkylineTowers, CyberpunkTowerMid, windowAlpha = 0.55f)
                    drawSkylineLayer(NearSkylineTowers, CyberpunkTowerNear, windowAlpha = 0.72f)
                    drawWetStreetReflections(texture)
                    drawHeroRain(rainDrops, texture.primaryGlow)
                }
            }
        },
    )
}

private fun DrawScope.drawSkylineLayer(
    towers: List<SkylineTower>,
    bodyColor: Color,
    windowAlpha: Float,
) {
    val streetY = size.height * 0.84f
    val random = Random(SKYLINE_SEED + towers.size * 31)
    for (tower in towers) {
        drawSkylineTower(tower, streetY, bodyColor, windowAlpha, random)
    }
}

private fun DrawScope.drawSkylineTower(
    tower: SkylineTower,
    streetY: Float,
    bodyColor: Color,
    windowAlpha: Float,
    random: Random,
) {
    val left = size.width * tower.xFrac
    val tw = size.width * tower.widthFrac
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
    drawPath(silhouette, bodyColor)

    val rimColor =
        when (tower.signAccent) {
            1 -> CyberpunkNeonMagenta.copy(alpha = windowAlpha * 0.7f)
            2 -> CyberpunkSignAmber.copy(alpha = windowAlpha * 0.65f)
            else -> CyberpunkNeonCyan.copy(alpha = windowAlpha * 0.7f)
        }
    drawLine(
        color = rimColor,
        start = Offset(left + bevel, top + 0.5f),
        end = Offset(left + tw, top + 0.5f),
        strokeWidth = 1.dp.toPx(),
    )
    drawLine(
        color = rimColor.copy(alpha = rimColor.alpha * 0.6f),
        start = Offset(left + tw - 0.5f, top),
        end = Offset(left + tw - 0.5f, streetY),
        strokeWidth = 0.8.dp.toPx(),
    )

    if (tower.hasSpire) {
        val spireX = left + tw * 0.68f
        val spireTop = (top - size.height * 0.13f).coerceAtLeast(size.height * 0.04f)
        drawLine(
            color = CyberpunkTrace.copy(alpha = 0.7f),
            start = Offset(spireX, top),
            end = Offset(spireX, spireTop),
            strokeWidth = 1.dp.toPx(),
        )
        drawCircle(
            color = CyberpunkNeonMagenta.copy(alpha = 0.9f),
            radius = 1.5.dp.toPx(),
            center = Offset(spireX, spireTop),
        )
    }

    drawTowerWindows(
        left,
        top + bevel + 4.dp.toPx(),
        tw,
        streetY - 6.dp.toPx(),
        windowAlpha,
        random,
    )

    if (tower.signSide != 0) {
        drawVerticalNeonSign(left, top, tw, th, tower.signSide, tower.signAccent, windowAlpha)
    }
}

private fun DrawScope.drawTowerWindows(
    left: Float,
    top: Float,
    width: Float,
    bottom: Float,
    alpha: Float,
    random: Random,
) {
    val cols = 3
    val padX = width * 0.16f
    val cellW = (width - padX * 2f) / cols
    val winW = (cellW * 0.58f).coerceAtLeast(1.5f)
    val rowStep = 6.dp.toPx()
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
            drawRect(
                color = winColor.copy(alpha = alpha * (0.45f + random.nextFloat() * 0.45f)),
                topLeft = Offset(left + padX + c * cellW, y),
                size = Size(winW, 2.dp.toPx()),
            )
        }
        y += rowStep
    }
}

private fun DrawScope.drawVerticalNeonSign(
    left: Float,
    top: Float,
    width: Float,
    height: Float,
    side: Int,
    accent: Int,
    alpha: Float,
) {
    val signColor =
        when (accent) {
            1 -> CyberpunkNeonMagenta
            2 -> CyberpunkSignAmber
            else -> CyberpunkNeonCyan
        }
    val signW = (width * 0.16f).coerceIn(2.5.dp.toPx(), 5.dp.toPx())
    val signH = (height * 0.34f).coerceIn(14.dp.toPx(), 34.dp.toPx())
    val signX = if (side < 0) left - signW * 0.35f else left + width - signW * 0.65f
    val signY = top + height * 0.18f

    // Soft neon outer halo.
    drawRect(
        color = signColor.copy(alpha = alpha * 0.25f),
        topLeft = Offset(signX - 2.dp.toPx(), signY - 2.dp.toPx()),
        size = Size(signW + 4.dp.toPx(), signH + 4.dp.toPx()),
    )
    // Bright neon sign strip.
    drawRect(
        color = signColor.copy(alpha = (alpha * 1.1f).coerceAtMost(0.95f)),
        topLeft = Offset(signX, signY),
        size = Size(signW, signH),
    )
}

private fun DrawScope.drawNeonDataArcs(texture: CyberCircuitTexture) {
    val w = size.width
    val h = size.height
    val arc1 =
        Path().apply {
            moveTo(w * 0.52f, h * 0.68f)
            quadraticTo(w * 0.74f, h * 0.30f, w * 0.98f, h * 0.48f)
        }
    drawPath(
        arc1,
        texture.primaryGlow.copy(alpha = 0.24f),
        style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
    )
    drawPath(
        arc1,
        texture.primaryGlow.copy(alpha = 0.75f),
        style = Stroke(width = 1.25.dp.toPx(), cap = StrokeCap.Round),
    )

    val arc2 =
        Path().apply {
            moveTo(w * 0.58f, h * 0.76f)
            quadraticTo(w * 0.78f, h * 0.48f, w * 0.99f, h * 0.64f)
        }
    drawPath(
        arc2,
        texture.secondaryGlow.copy(alpha = 0.20f),
        style = Stroke(width = 3.5.dp.toPx(), cap = StrokeCap.Round),
    )
    drawPath(
        arc2,
        texture.secondaryGlow.copy(alpha = 0.70f),
        style = Stroke(width = 1.dp.toPx(), cap = StrokeCap.Round),
    )
}

private fun DrawScope.drawWetStreetReflections(texture: CyberCircuitTexture) {
    val w = size.width
    val h = size.height
    val streetY = h * 0.84f
    val streetBrush =
        Brush.verticalGradient(
            listOf(CyberpunkTowerNear, CyberpunkObsidian),
            startY = streetY,
            endY = h,
        )
    drawRect(streetBrush, topLeft = Offset(0f, streetY), size = Size(w, h - streetY))

    // Glowing horizon seam.
    drawLine(
        brush =
            Brush.horizontalGradient(
                listOf(
                    Color.Transparent,
                    texture.primaryGlow.copy(alpha = 0.55f),
                    texture.secondaryGlow.copy(alpha = 0.65f),
                ),
            ),
        start = Offset(w * 0.42f, streetY),
        end = Offset(w, streetY),
        strokeWidth = 1.dp.toPx(),
    )

    // Perspective wet-pavement cyber grid lines on the right half.
    val vanish = Offset(w * 0.74f, streetY)
    val gridColor = texture.primaryGlow.copy(alpha = 0.22f)
    for (i in -3..4) {
        val bottomX = vanish.x + i * (w * 0.085f)
        drawLine(gridColor, vanish, Offset(bottomX, h), strokeWidth = 0.8.dp.toPx())
    }
    for (row in 1..3) {
        val t = row / 4f
        val y = streetY + (h - streetY) * (t * t)
        drawLine(
            color = gridColor.copy(alpha = 0.16f + t * 0.14f),
            start = Offset(w * 0.46f, y),
            end = Offset(w, y),
            strokeWidth = 0.8.dp.toPx(),
        )
    }
}

private class RainStreak(val start: Offset, val length: Float, val alpha: Float)

private fun generateHeroRain(w: Float, h: Float): List<RainStreak> {
    val random = Random(SKYLINE_SEED + 13)
    return List(18) {
        val x = w * (0.46f + random.nextFloat() * 0.52f)
        val y = h * (0.04f + random.nextFloat() * 0.72f)
        RainStreak(
            start = Offset(x, y),
            length = 10f + random.nextFloat() * 14f,
            alpha = 0.10f + random.nextFloat() * 0.16f,
        )
    }
}

private fun DrawScope.drawHeroRain(drops: List<RainStreak>, tint: Color) {
    val stroke = 0.8.dp.toPx()
    for (drop in drops) {
        drawLine(
            color = tint.copy(alpha = drop.alpha),
            start = drop.start,
            end = Offset(drop.start.x - drop.length * 0.18f, drop.start.y + drop.length),
            strokeWidth = stroke,
            cap = StrokeCap.Round,
        )
    }
}
