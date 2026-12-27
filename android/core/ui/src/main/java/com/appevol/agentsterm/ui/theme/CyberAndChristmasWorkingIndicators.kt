package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/*
 * Theme-specific working indicators for the Cyberpunk and Christmas themes. All paths, brushes,
 * strokes, and layouts are pre-built inside drawWithCache so per-frame phase redraws allocate
 * nothing.
 */

private val CyberIndicatorWidth = 42.dp
private val CyberIndicatorHeight = 11.dp
private const val CYBER_SEGMENTS = 6
private const val CYBER_INITIAL_HEAD = 3.85f
private const val CYBER_CORE_PEAK_BEHIND = 0.65f
private const val CYBER_CORE_HALF_WIDTH = 0.85f

private val ChristmasIndicatorWidth = 38.dp
private val ChristmasIndicatorHeight = 13.dp
private const val CHRISTMAS_NEEDLE_SPRIGS = 15
private const val TWO_PI = (2.0 * PI).toFloat()
private const val NEEDLE_ANGLE_RAD = (52.0 * PI / 180.0).toFloat()

private val ChristmasBulbT = floatArrayOf(0.14f, 0.38f, 0.62f, 0.86f)
private val ChristmasBulbColors =
    arrayOf(ChristmasBulbRed, ChristmasBulbGold, ChristmasBulbGreen, ChristmasBulbIce)
private val ChristmasBulbPhaseOffsets = floatArrayOf(0.0f, 0.46f, 0.10f, 0.56f)

private class CyberIndicatorCache(
    val trackPath: Path,
    val trackStroke: Stroke,
    val topLeftNotch: Path,
    val bottomRightNotch: Path,
    val notchStroke: Stroke,
    val segments: Array<Path>,
    val cores: Array<Path>,
    val glowStroke: Stroke,
    val unlitColor: Color,
)

private class ChristmasBulbCache(
    val color: Color,
    val dimColor: Color,
    val filamentGlowColor: Color,
    val phaseOffset: Float,
    val center: Offset,
    val glintCenter: Offset,
    val socketTopLeft: Offset,
    val bulbPath: Path,
    val haloBrush: Brush,
)

private class ChristmasBulbMetrics(
    val haloRadius: Float,
    val filamentRadius: Float,
    val glintRadius: Float,
    val socketSize: Size,
    val socketCorner: CornerRadius,
)

private class ChristmasIndicatorCache(
    val cordPath: Path,
    val needlesPath: Path,
    val needleHighlightsPath: Path,
    val cordStroke: Stroke,
    val needleStroke: Stroke,
    val bulbs: Array<ChristmasBulbCache>,
    val metrics: ChristmasBulbMetrics,
)

/**
 * Chamfered Neo-Tokyo HUD scanner rail for the Cyberpunk theme, sweeping a cyan-to-magenta neon
 * energy wave across 6 slanted parallelogram segments.
 */
@Composable
internal fun CyberpunkWorkingIndicator(phase: () -> Float, modifier: Modifier = Modifier) {
    Spacer(
        modifier.size(width = CyberIndicatorWidth, height = CyberIndicatorHeight).drawWithCache {
            val cache = buildCyberIndicatorCache(size.width, size.height)
            onDrawBehind {
                val p = normalizePhase(phase())
                val head = (CYBER_INITIAL_HEAD + p * CYBER_SEGMENTS) % CYBER_SEGMENTS
                drawPath(cache.trackPath, CyberpunkSurfaceLowest)
                drawPath(cache.trackPath, CyberpunkQuietCyan, style = cache.trackStroke)
                drawPath(
                    cache.topLeftNotch,
                    CyberpunkNeonCyan,
                    alpha = 0.9f,
                    style = cache.notchStroke,
                )
                drawPath(
                    cache.bottomRightNotch,
                    CyberpunkNeonCyan,
                    alpha = 0.9f,
                    style = cache.notchStroke,
                )
                for (i in 0 until CYBER_SEGMENTS) {
                    val behind = ((head - i) % CYBER_SEGMENTS + CYBER_SEGMENTS) % CYBER_SEGMENTS
                    val intensity = cyberSegmentIntensity(behind)
                    val fillColor =
                        if (intensity > 0.001f) {
                            lerp(cache.unlitColor, cyberWaveColor(behind), intensity)
                        } else {
                            cache.unlitColor
                        }
                    if (intensity > 0.2f) {
                        drawPath(
                            cache.segments[i],
                            fillColor,
                            alpha = 0.24f * intensity,
                            style = cache.glowStroke,
                        )
                    }
                    drawPath(cache.segments[i], fillColor)
                    val coreFactor = cyberCoreFactor(behind)
                    if (coreFactor > 0.01f) {
                        drawPath(cache.cores[i], CyberpunkInk, alpha = 0.84f * coreFactor)
                    }
                }
            }
        },
    )
}

/**
 * Miniature evergreen fairy-light string for the Christmas theme, with 4 festive bulbs twinkling in
 * a warm staggered cosine wave along a gently scalloped pine cord.
 */
@Composable
internal fun ChristmasWorkingIndicator(phase: () -> Float, modifier: Modifier = Modifier) {
    Spacer(
        modifier
            .size(width = ChristmasIndicatorWidth, height = ChristmasIndicatorHeight)
            .drawWithCache {
                val cache = buildChristmasIndicatorCache(size.width)
                onDrawBehind {
                    val p = normalizePhase(phase())
                    drawPath(cache.cordPath, ChristmasGarlandGreen, style = cache.cordStroke)
                    drawPath(cache.needlesPath, ChristmasGarlandGreen, style = cache.needleStroke)
                    drawPath(
                        cache.needleHighlightsPath,
                        ChristmasPineGreen,
                        style = cache.needleStroke,
                    )
                    for (i in cache.bulbs.indices) {
                        val bulb = cache.bulbs[i]
                        val metrics = cache.metrics
                        val twinkle = christmasTwinkle(p, bulb.phaseOffset)
                        drawCircle(
                            brush = bulb.haloBrush,
                            radius = metrics.haloRadius,
                            center = bulb.center,
                            alpha = 0.14f + 0.86f * twinkle,
                        )
                        drawPath(bulb.bulbPath, lerp(bulb.dimColor, bulb.color, twinkle))
                        drawCircle(
                            color = bulb.filamentGlowColor,
                            radius = metrics.filamentRadius,
                            center = bulb.center,
                            alpha = 0.16f + 0.42f * twinkle,
                        )
                        drawCircle(
                            color = Color.White,
                            radius = metrics.glintRadius,
                            center = bulb.glintCenter,
                            alpha = 0.22f + 0.73f * twinkle,
                        )
                        drawRoundRect(
                            color = ChristmasGold,
                            topLeft = bulb.socketTopLeft,
                            size = metrics.socketSize,
                            cornerRadius = metrics.socketCorner,
                        )
                    }
                }
            },
    )
}

private fun normalizePhase(raw: Float): Float = ((raw % 1f) + 1f) % 1f

private fun smoothstep(t: Float): Float {
    val c = t.coerceIn(0f, 1f)
    return c * c * (3f - 2f * c)
}

private fun cyberSegmentIntensity(behind: Float): Float =
    when {
        behind > 5.15f -> smoothstep((behind - 5.15f) / 0.85f)
        behind <= 1.05f -> 1f
        behind < 3.45f -> smoothstep(1f - (behind - 1.05f) / 2.40f)
        else -> 0f
    }

private fun cyberWaveColor(behind: Float): Color =
    when {
        behind > 5.15f || behind <= 0.35f -> CyberpunkNeonCyan
        behind <= 0.95f -> lerp(CyberpunkNeonCyan, CyberpunkCyan, (behind - 0.35f) / 0.60f)
        behind <= 1.75f -> lerp(CyberpunkCyan, CyberpunkMagenta, (behind - 0.95f) / 0.80f)
        behind <= 2.45f -> lerp(CyberpunkMagenta, CyberpunkNeonMagenta, (behind - 1.75f) / 0.70f)
        else -> CyberpunkNeonMagenta
    }

private fun cyberCoreFactor(behind: Float): Float {
    val rawDist = abs(behind - CYBER_CORE_PEAK_BEHIND)
    val dist = minOf(rawDist, CYBER_SEGMENTS - rawDist)
    if (dist >= CYBER_CORE_HALF_WIDTH) return 0f
    return smoothstep(1f - dist / CYBER_CORE_HALF_WIDTH)
}

private fun christmasTwinkle(phase: Float, offset: Float): Float =
    0.5f + 0.5f * cos(TWO_PI * (phase - offset))

private fun Density.buildCyberIndicatorCache(w: Float, h: Float): CyberIndicatorCache {
    val strokePx = 1.dp.toPx()
    val inset = strokePx * 0.5f
    val cut = 2.5.dp.toPx().coerceAtMost(minOf(w, h) * 0.35f)
    val trackPath = buildChamferedTrackPath(inset, inset, w - inset, h - inset, cut)
    val notches = buildCyberNotches(w, h, inset, cut, 3.5.dp.toPx(), 1.8.dp.toPx())
    val padX = 3.6.dp.toPx()
    val lean = 1.5.dp.toPx()
    val gap = 1.55.dp.toPx()
    val usableW = w - padX * 2f - lean - gap * (CYBER_SEGMENTS - 1)
    val segW = (usableW / CYBER_SEGMENTS).coerceAtLeast(1f)
    val segTop = 2.3.dp.toPx()
    val segBottom = (h - segTop).coerceAtLeast(segTop + 1f)
    val segH = segBottom - segTop
    val segments =
        Array(CYBER_SEGMENTS) { i ->
            buildSlantedSegmentPath(padX + i * (segW + gap), segTop, segW, segBottom, lean)
        }
    val coreInsetX = 1.1.dp.toPx()
    val coreInsetY = 1.6.dp.toPx().coerceAtMost(segH * 0.35f)
    val coreLean = lean * ((segH - coreInsetY * 2f) / segH)
    val coreW = (segW - coreInsetX * 2f).coerceAtLeast(1f)
    val cores =
        Array(CYBER_SEGMENTS) { i ->
            val x = padX + i * (segW + gap) + coreInsetX + (lean - coreLean) * 0.5f
            buildSlantedSegmentPath(x, segTop + coreInsetY, coreW, segBottom - coreInsetY, coreLean)
        }
    return CyberIndicatorCache(
        trackPath = trackPath,
        trackStroke = Stroke(strokePx, join = StrokeJoin.Miter),
        topLeftNotch = notches[0],
        bottomRightNotch = notches[1],
        notchStroke = Stroke(1.25.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
        segments = segments,
        cores = cores,
        glowStroke = Stroke(2.2.dp.toPx(), join = StrokeJoin.Miter),
        unlitColor = CyberpunkOutlineVariant.copy(alpha = 0.55f),
    )
}

private fun buildCyberNotches(
    w: Float,
    h: Float,
    inset: Float,
    cut: Float,
    armH: Float,
    armV: Float,
): Array<Path> {
    val topLeft =
        Path().apply {
            moveTo(inset, inset + cut + armV)
            lineTo(inset, inset + cut)
            lineTo(inset + cut, inset)
            lineTo(inset + cut + armH, inset)
        }
    val bottomRight =
        Path().apply {
            moveTo(w - inset, h - inset - cut - armV)
            lineTo(w - inset, h - inset - cut)
            lineTo(w - inset - cut, h - inset)
            lineTo(w - inset - cut - armH, h - inset)
        }
    return arrayOf(topLeft, bottomRight)
}

private fun buildChamferedTrackPath(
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

private fun buildSlantedSegmentPath(
    bottomLeftX: Float,
    topY: Float,
    width: Float,
    bottomY: Float,
    lean: Float,
): Path =
    Path().apply {
        moveTo(bottomLeftX + lean, topY)
        lineTo(bottomLeftX + width + lean, topY)
        lineTo(bottomLeftX + width, bottomY)
        lineTo(bottomLeftX, bottomY)
        close()
    }

private fun Density.buildChristmasIndicatorCache(w: Float): ChristmasIndicatorCache {
    val unit = 1.dp.toPx()
    val startX = 1.5f * unit
    val endX = w - 1.5f * unit
    val span = (endX - startX).coerceAtLeast(unit)
    val topY = 2.2f * unit
    val sag = 2.1f * unit
    val cordPath =
        Path().apply {
            moveTo(startX, topY)
            quadraticTo((startX + endX) * 0.5f, topY + sag * 2f, endX, topY)
        }
    val needlesPath = Path()
    val needleHighlightsPath = Path()
    populateEvergreenNeedles(
        needlesPath = needlesPath,
        highlightsPath = needleHighlightsPath,
        startX = startX,
        span = span,
        topY = topY,
        sag = sag,
        needleLen = 1.45f * unit,
    )
    val haloRadius = 4.5f * unit
    val bulbs =
        Array(ChristmasBulbColors.size) { i ->
            val t = ChristmasBulbT[i]
            val x = startX + t * span
            val cordY = topY + 4f * t * (1f - t) * sag
            buildChristmasBulbCache(
                x = x,
                cordY = cordY,
                color = ChristmasBulbColors[i],
                phaseOffset = ChristmasBulbPhaseOffsets[i],
                haloRadius = haloRadius,
                unit = unit,
            )
        }
    return ChristmasIndicatorCache(
        cordPath = cordPath,
        needlesPath = needlesPath,
        needleHighlightsPath = needleHighlightsPath,
        cordStroke = Stroke(1.15f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round),
        needleStroke = Stroke(0.75f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round),
        bulbs = bulbs,
        metrics =
            ChristmasBulbMetrics(
                haloRadius = haloRadius,
                filamentRadius = 0.95f * unit,
                glintRadius = 0.52f * unit,
                socketSize = Size(2.1f * unit, 1.55f * unit),
                socketCorner = CornerRadius(0.55f * unit),
            ),
    )
}

private fun populateEvergreenNeedles(
    needlesPath: Path,
    highlightsPath: Path,
    startX: Float,
    span: Float,
    topY: Float,
    sag: Float,
    needleLen: Float,
) {
    for (i in 0 until CHRISTMAS_NEEDLE_SPRIGS) {
        val t = 0.05f + 0.90f * i / (CHRISTMAS_NEEDLE_SPRIGS - 1).toFloat()
        val x = startX + t * span
        val y = topY + 4f * t * (1f - t) * sag
        val heading = 4f * (1f - 2f * t) * sag / span
        val upperAngle = heading - NEEDLE_ANGLE_RAD
        val lowerAngle = heading + NEEDLE_ANGLE_RAD
        val upperTarget = if (i % 3 == 1) highlightsPath else needlesPath
        upperTarget.moveTo(x, y)
        upperTarget.lineTo(x + cos(upperAngle) * needleLen, y + sin(upperAngle) * needleLen)
        needlesPath.moveTo(x, y)
        needlesPath.lineTo(x + cos(lowerAngle) * needleLen, y + sin(lowerAngle) * needleLen)
    }
}

private fun buildChristmasBulbCache(
    x: Float,
    cordY: Float,
    color: Color,
    phaseOffset: Float,
    haloRadius: Float,
    unit: Float,
): ChristmasBulbCache {
    val neckY = cordY + 1.15f * unit
    val bulbHeight = 4.2f * unit
    val center = Offset(x, neckY + bulbHeight * 0.57f)
    val bulbPath = buildTeardropBulbPath(x, neckY, bulbHeight, 0.8f * unit, 2.1f * unit)
    val haloBrush =
        Brush.radialGradient(
            0.0f to color.copy(alpha = 0.48f),
            0.48f to color.copy(alpha = 0.16f),
            1.0f to Color.Transparent,
            center = center,
            radius = haloRadius.coerceAtLeast(1f),
        )
    return ChristmasBulbCache(
        color = color,
        dimColor = lerp(ChristmasSurface, color, 0.55f),
        filamentGlowColor = lerp(ChristmasBulbGold, Color.White, 0.5f),
        phaseOffset = phaseOffset,
        center = center,
        glintCenter = Offset(x - 0.32f * unit, center.y - 0.38f * unit),
        socketTopLeft = Offset(x - 1.05f * unit, cordY - 0.25f * unit),
        bulbPath = bulbPath,
        haloBrush = haloBrush,
    )
}

private fun buildTeardropBulbPath(
    x: Float,
    neckY: Float,
    bulbHeight: Float,
    neckHalf: Float,
    bulgeX: Float,
): Path {
    val bottomY = neckY + bulbHeight
    return Path().apply {
        moveTo(x - neckHalf, neckY)
        lineTo(x + neckHalf, neckY)
        cubicTo(
            x + bulgeX,
            neckY + bulbHeight * 0.35f,
            x + bulgeX,
            bottomY,
            x,
            bottomY,
        )
        cubicTo(
            x - bulgeX,
            bottomY,
            x - bulgeX,
            neckY + bulbHeight * 0.35f,
            x - neckHalf,
            neckY,
        )
        close()
    }
}
