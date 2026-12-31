package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * Vacation theme busy indicator: a miniature sunlit resort lotus pond with three white lotus
 * blossoms resting on notched peacock-emerald lily pads above undulating teal-and-gold water
 * ripples. A warm sunlit wave glides left-to-right across the pond, bobbing each pad, unfurling
 * the creamy-ivory petals, and brightening each lotus's burnished terracotta-gold heart.
 *
 * All paths, brushes, and strokes are pre-built inside drawWithCache so per-frame phase redraws
 * allocate nothing and never trigger recomposition.
 */

private val IndicatorWidth = 42.dp
private val IndicatorHeight = 14.dp
private const val TWO_PI = (2.0 * PI).toFloat()
private const val LOTUS_COUNT = 3
private const val LOTUS_PHASE_STEP = 1f / LOTUS_COUNT

// Tuned so frame 0f shows the center lotus in lush bloom while the flanking blooms are buds.
private const val LOTUS_INITIAL_PHASE = 1f / LOTUS_COUNT
private const val RIPPLE_GLINT_HALF_WIDTH_FRAC = 0.24f
private const val BLOOM_HALO_THRESHOLD = 0.35f

private val PondEmeraldDeep = Color(0xFF114440)
private val PondEmeraldMid = Color(0xFF1B5E58)
private val PondJadeHighlight = Color(0xFF34847A)
private val PondRippleTeal = Color(0xFF216D66)
private val LotusPetalIvory = Color(0xFFFFFDF7)
private val LotusPetalCream = Color(0xFFF3E4C6)
private val LotusOutlineBronze = Color(0xFF9A6D22)
private val LotusGoldSoft = Color(0xFFE0B864)
private val LotusGoldRich = Color(0xFFC6923A)
private val LotusHeartTerracotta = Color(0xFFC85432)
private val LotusHeartSunlit = Color(0xFFF2BC57)

private val LotusXFracs = floatArrayOf(0.185f, 0.50f, 0.815f)
private val LotusYFracs = floatArrayOf(0.73f, 0.75f, 0.73f)
private val LotusScales = floatArrayOf(0.86f, 1.02f, 0.86f)
private val LotusNotchSigns = floatArrayOf(1f, -1f, -1f)
private val LotusDrawOrder = intArrayOf(0, 2, 1)

private class LotusGlintSpec(
    val arc: Path,
    val brush: Brush,
    val stroke: Stroke,
    val startX: Float,
    val spanX: Float,
    val baseY: Float,
    val ampY: Float,
    val dotX: FloatArray,
    val dotY: FloatArray,
)

private class LotusWaterSpec(
    val primaryRipple: Path,
    val secondaryRipple: Path,
    val washTopLeft: Offset,
    val washSize: Size,
    val washBrush: Brush,
    val rippleStroke: Stroke,
    val rippleBobAmp: Float,
    val glint: LotusGlintSpec,
    val dotRadius: Float,
)

private class LotusPadSpec(
    val padPath: Path,
    val padHighlightPath: Path,
    val rimStroke: Stroke,
)

private class LotusBlossomSpec(
    val centerPetal: Path,
    val innerPetal: Path,
    val outerPetal: Path,
    val petalOutline: Stroke,
    val bloomAuraBrush: Brush,
    val bloomAuraRadius: Float,
    val heartRadius: Float,
    val heartHaloRadius: Float,
    val petalSpreadOffset: Float,
)

private class LotusPondCache(
    val water: LotusWaterSpec,
    val pad: LotusPadSpec,
    val blossom: LotusBlossomSpec,
    val bobAmplitude: Float,
    val lotusX: FloatArray,
    val lotusY: FloatArray,
    val lotusScale: FloatArray,
)

private fun buildPointedLotusPetal(length: Float, halfWidth: Float): Path =
    Path().apply {
        moveTo(0f, 0f)
        cubicTo(
            -halfWidth * 1.06f,
            -length * 0.30f,
            -halfWidth * 0.74f,
            -length * 0.76f,
            0f,
            -length,
        )
        cubicTo(
            halfWidth * 0.74f,
            -length * 0.76f,
            halfWidth * 1.06f,
            -length * 0.30f,
            0f,
            0f,
        )
        close()
    }

private fun buildNotchedLilyPad(rx: Float, ry: Float, notchSign: Float): Path {
    // Elliptical lily pad centered at origin with a crisp resort-pond V-notch on one front edge.
    val path = Path()
    val notchCenter = if (notchSign >= 0f) 0.32f else PI.toFloat() - 0.32f
    val notchHalf = 0.24f
    val startAngle = notchCenter + notchHalf
    val sweep = TWO_PI - notchHalf * 2f
    val steps = 20
    path.moveTo(0f, 0f)
    for (i in 0..steps) {
        val a = startAngle + sweep * (i.toFloat() / steps)
        path.lineTo(cos(a) * rx, sin(a) * ry)
    }
    path.close()
    return path
}

private fun buildWaterRipplePath(
    width: Float,
    baseY: Float,
    amp: Float,
    insetFrac: Float,
): Path {
    val startX = width * insetFrac
    val endX = width * (1f - insetFrac)
    val span = endX - startX
    return Path().apply {
        moveTo(startX, baseY)
        cubicTo(
            startX + span * 0.17f,
            baseY - amp,
            startX + span * 0.33f,
            baseY + amp,
            startX + span * 0.50f,
            baseY,
        )
        cubicTo(
            startX + span * 0.67f,
            baseY - amp,
            startX + span * 0.83f,
            baseY + amp,
            endX,
            baseY,
        )
    }
}

private fun Density.buildLotusWaterSpec(width: Float, height: Float): LotusWaterSpec {
    val washCenter = Offset(width * 0.5f, height * 0.82f)
    val washRadiusX = width * 0.48f
    val washRadiusY = height * 0.24f
    val shimmerHalfW = width * RIPPLE_GLINT_HALF_WIDTH_FRAC
    val glintArc =
        Path().apply {
            moveTo(-shimmerHalfW, 0f)
            quadraticTo(0f, -height * 0.03f, shimmerHalfW, 0f)
        }
    val glintBrush =
        Brush.horizontalGradient(
            0f to Color.Transparent,
            0.5f to LotusGoldSoft.copy(alpha = 0.88f),
            1f to Color.Transparent,
            startX = -shimmerHalfW,
            endX = shimmerHalfW,
        )
    return LotusWaterSpec(
        primaryRipple = buildWaterRipplePath(width, height * 0.86f, height * 0.055f, 0.04f),
        secondaryRipple = buildWaterRipplePath(width, height * 0.94f, -height * 0.04f, 0.16f),
        washTopLeft = Offset(washCenter.x - washRadiusX, washCenter.y - washRadiusY),
        washSize = Size(washRadiusX * 2f, washRadiusY * 2f),
        washBrush =
            Brush.radialGradient(
                0f to PondEmeraldMid.copy(alpha = 0.26f),
                0.65f to PondRippleTeal.copy(alpha = 0.12f),
                1f to Color.Transparent,
                center = washCenter,
                radius = washRadiusX.coerceAtLeast(1f),
            ),
        rippleStroke =
            Stroke(width = 0.85.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        rippleBobAmp = 0.42.dp.toPx(),
        glint =
            LotusGlintSpec(
                arc = glintArc,
                brush = glintBrush,
                stroke =
                    Stroke(width = 0.80.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                startX = width * 0.14f,
                spanX = width * 0.72f,
                baseY = height * 0.86f,
                ampY = height * 0.035f,
                dotX = floatArrayOf(width * 0.34f, width * 0.66f),
                dotY = floatArrayOf(height * 0.88f, height * 0.87f),
            ),
        dotRadius = 0.85.dp.toPx(),
    )
}

private fun Density.buildLotusPondCache(width: Float, height: Float): LotusPondCache {
    val padRx = 5.2.dp.toPx().coerceAtMost(width * 0.14f)
    val padRy = 2.0.dp.toPx().coerceAtMost(height * 0.165f)
    val padHighlight =
        Path().apply {
            addOval(
                Rect(
                    left = -padRx * 0.65f,
                    top = -padRy * 0.72f,
                    right = padRx * 0.55f,
                    bottom = padRy * 0.18f,
                ),
            )
        }
    val petalHeight = 6.3.dp.toPx().coerceAtMost(height * 0.51f)
    val auraRadius = petalHeight * 0.95f
    val auraCenter = Offset(0f, -petalHeight * 0.42f)
    return LotusPondCache(
        water = buildLotusWaterSpec(width, height),
        pad =
            LotusPadSpec(
                padPath = buildNotchedLilyPad(padRx, padRy, notchSign = 1f),
                padHighlightPath = padHighlight,
                rimStroke =
                    Stroke(width = 0.55.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
            ),
        blossom =
            LotusBlossomSpec(
                centerPetal = buildPointedLotusPetal(petalHeight * 1.06f, petalHeight * 0.30f),
                innerPetal = buildPointedLotusPetal(petalHeight * 0.94f, petalHeight * 0.27f),
                outerPetal = buildPointedLotusPetal(petalHeight * 0.80f, petalHeight * 0.24f),
                petalOutline =
                    Stroke(width = 0.65.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                bloomAuraBrush =
                    Brush.radialGradient(
                        0f to LotusHeartSunlit.copy(alpha = 0.46f),
                        0.55f to LotusGoldSoft.copy(alpha = 0.18f),
                        1f to Color.Transparent,
                        center = auraCenter,
                        radius = auraRadius.coerceAtLeast(1f),
                    ),
                bloomAuraRadius = auraRadius,
                heartRadius = (petalHeight * 0.18f).coerceAtLeast(1.dp.toPx()),
                heartHaloRadius = (petalHeight * 0.34f).coerceAtLeast(1.6.dp.toPx()),
                petalSpreadOffset = petalHeight * 0.06f,
            ),
        bobAmplitude = 1.10.dp.toPx(),
        lotusX = FloatArray(LOTUS_COUNT) { i -> width * LotusXFracs[i] },
        lotusY = FloatArray(LOTUS_COUNT) { i -> height * LotusYFracs[i] },
        lotusScale = LotusScales,
    )
}

private fun DrawScope.drawWaterRipples(cache: LotusPondCache, phase: Float) {
    val water = cache.water
    val glint = water.glint
    val waveY = sin(phase * TWO_PI) * water.rippleBobAmp
    drawOval(brush = water.washBrush, topLeft = water.washTopLeft, size = water.washSize)
    withTransform({ translate(top = waveY) }) {
        drawPath(
            water.primaryRipple,
            PondRippleTeal.copy(alpha = 0.72f),
            style = water.rippleStroke,
        )
    }
    withTransform({ translate(top = -waveY * 0.8f) }) {
        drawPath(
            water.secondaryRipple,
            PondEmeraldMid.copy(alpha = 0.45f),
            style = water.rippleStroke,
        )
    }

    // Sunlit antique-gold ripple gleam with a smooth sine fade so wrap-around never pops.
    val sweepT = (phase + 0.18f) % 1f
    val glintEnvelope = sin(sweepT * PI.toFloat()).coerceIn(0f, 1f)
    if (glintEnvelope > 0.02f) {
        val glintCenterX = glint.startX + sweepT * glint.spanX
        val glintCenterY = glint.baseY + waveY + sin(sweepT * TWO_PI) * glint.ampY
        withTransform({ translate(left = glintCenterX, top = glintCenterY) }) {
            drawPath(glint.arc, glint.brush, alpha = glintEnvelope, style = glint.stroke)
        }
    }

    for (i in glint.dotX.indices) {
        val shimmer = 0.5f + 0.5f * cos((phase - 0.16f - i * 0.45f) * TWO_PI)
        drawCircle(
            color = LotusGoldSoft,
            radius = water.dotRadius * (0.45f + 0.75f * shimmer),
            center = Offset(glint.dotX[i], glint.dotY[i] + waveY * 0.6f),
            alpha = 0.15f + 0.80f * shimmer,
        )
    }
}

private fun DrawScope.drawLotusPetal(
    path: Path,
    offsetX: Float,
    rotationDeg: Float,
    scaleY: Float,
    fill: Color,
    outline: Stroke,
) {
    withTransform({
        translate(left = offsetX, top = 0f)
        rotate(degrees = rotationDeg, pivot = Offset.Zero)
        scale(scaleX = 1f, scaleY = scaleY, pivot = Offset.Zero)
    }) {
        drawPath(path, fill)
        drawPath(path, LotusOutlineBronze, style = outline)
    }
}

private fun DrawScope.drawLotusBlossom(blossom: LotusBlossomSpec, bloom: Float) {
    if (bloom > BLOOM_HALO_THRESHOLD) {
        val auraAlpha = (bloom - BLOOM_HALO_THRESHOLD) / (1f - BLOOM_HALO_THRESHOLD)
        drawCircle(
            brush = blossom.bloomAuraBrush,
            radius = blossom.bloomAuraRadius,
            center = Offset(0f, -blossom.bloomAuraRadius * 0.44f),
            alpha = auraAlpha,
        )
    }
    val outerAngle = 28f + 42f * bloom
    val innerAngle = 14f + 22f * bloom
    val petalLiftScale = 0.84f + 0.22f * bloom
    val outerFill = lerp(LotusPetalCream, LotusPetalIvory, 0.25f + 0.70f * bloom)
    val innerFill = lerp(LotusPetalCream, LotusPetalIvory, 0.55f + 0.45f * bloom)
    val off = blossom.petalSpreadOffset * (0.65f + 0.45f * bloom)
    val outline = blossom.petalOutline

    drawLotusPetal(blossom.outerPetal, -off * 1.4f, -outerAngle, 0.94f, outerFill, outline)
    drawLotusPetal(blossom.outerPetal, off * 1.4f, outerAngle, 0.94f, outerFill, outline)
    drawLotusPetal(blossom.innerPetal, -off * 0.7f, -innerAngle, petalLiftScale, innerFill, outline)
    drawLotusPetal(blossom.innerPetal, off * 0.7f, innerAngle, petalLiftScale, innerFill, outline)
    drawLotusPetal(blossom.centerPetal, 0f, 0f, petalLiftScale, LotusPetalIvory, outline)

    val heartCenter = Offset(0f, -blossom.heartRadius * 1.45f)
    drawCircle(
        color = LotusHeartSunlit,
        radius = blossom.heartHaloRadius * (0.62f + 0.56f * bloom),
        center = heartCenter,
        alpha = 0.16f + 0.68f * bloom,
    )
    drawCircle(
        color = lerp(LotusHeartTerracotta, LotusHeartSunlit, 0.18f + 0.58f * bloom),
        radius = blossom.heartRadius * (0.72f + 0.40f * bloom),
        center = heartCenter,
    )
}

private fun DrawScope.drawSingleLotus(
    cache: LotusPondCache,
    index: Int,
    bloom: Float,
    bobY: Float,
) {
    val cx = cache.lotusX[index]
    val cy = cache.lotusY[index] + bobY
    val baseScale = cache.lotusScale[index]
    val padScale = baseScale * (0.94f + 0.10f * bloom)
    val blossomScale = baseScale * (0.64f + 0.44f * bloom)
    val pad = cache.pad

    // Lily pad beneath the blossom.
    withTransform({
        translate(cx, cy)
        scale(scaleX = padScale * LotusNotchSigns[index], scaleY = padScale, pivot = Offset.Zero)
    }) {
        drawPath(pad.padPath, PondEmeraldDeep)
        drawPath(pad.padHighlightPath, PondJadeHighlight.copy(alpha = 0.42f + 0.30f * bloom))
        drawPath(
            pad.padPath,
            LotusGoldRich.copy(alpha = 0.48f + 0.32f * bloom),
            style = pad.rimStroke,
        )
    }

    // Blooming white lotus petals unfurling smoothly from a compact bud into full sunlit bloom.
    withTransform({
        translate(cx, cy - 0.35f * baseScale)
        scale(blossomScale, blossomScale, Offset.Zero)
    }) {
        drawLotusBlossom(cache.blossom, bloom)
    }
}

private fun DrawScope.drawLotusPond(cache: LotusPondCache, rawPhase: Float) {
    val phase = ((rawPhase % 1f) + 1f) % 1f
    drawWaterRipples(cache, phase)
    // Draw flanking blossoms first, then the center hero lotus cleanly in front.
    for (idx in LotusDrawOrder) {
        val waveAngle = (phase + LOTUS_INITIAL_PHASE - idx * LOTUS_PHASE_STEP) * TWO_PI
        val bloom = 0.5f + 0.5f * cos(waveAngle)
        val bobY = -(bloom - 0.5f) * 2f * cache.bobAmplitude
        drawSingleLotus(cache, idx, bloom, bobY)
    }
}

/**
 * Vacation busy indicator: a miniature resort lotus pond with three white lotus blossoms resting on
 * notched peacock-emerald lily pads over shimmering turquoise-and-gold water ripples. [phase] runs
 * `0f..1f` and is read only during draw so animation frames never trigger recomposition.
 */
@Composable
internal fun VacationWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = IndicatorWidth, height = IndicatorHeight).drawWithCache {
            val cache = buildLotusPondCache(size.width, size.height)
            onDrawBehind { drawLotusPond(cache, phase()) }
        },
    )
}
