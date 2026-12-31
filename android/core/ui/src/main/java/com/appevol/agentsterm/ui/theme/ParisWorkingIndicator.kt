package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * Paris theme busy indicator: a miniature deep Parisian enamel-navy Plaque-de-Rue pill trimmed
 * with a brushed champagne-brass rim, framing a gilded Eiffel Tower with a softly sweeping
 * lighthouse beacon (phare) and four staggered twinkling champagne-gold & ivory 4-point star
 * sparkles (scintillement).
 *
 * All paths, brushes, strokes, and coordinates are pre-built inside drawWithCache so per-frame
 * phase redraws allocate nothing and never trigger recomposition.
 */

private val IndicatorWidth = 40.dp
private val IndicatorHeight = 15.dp
private const val TWO_PI = (2.0 * PI).toFloat()
private const val SPARKLE_INITIAL_OFFSET = 0.125f
private const val SPARKLE_SKIP_THRESHOLD = 0.01f

private val TowerGoldTop = Color(0xFFFBE3A3)
private val TowerGoldMid = Color(0xFFDFB664)
private val TowerGoldBase = Color(0xFFA67E3A)
private val TowerWarmGlow = Color(0xFFC99B4E)
private val BeaconIvory = Color(0xFFFFF7DE)
private val SparkleGold = Color(0xFFE0B866)
private val SparkleIvory = Color(0xFFFFF9E6)

private val SparkleXFracs = floatArrayOf(0.29f, 0.21f, 0.78f, 0.70f)
private val SparkleYFracs = floatArrayOf(0.66f, 0.35f, 0.34f, 0.67f)
private val SparkleScales = floatArrayOf(0.86f, 1.04f, 1.10f, 0.88f)
private val SparklePhaseOffsets = floatArrayOf(0.00f, 0.25f, 0.50f, 0.75f)

private class PillShellSpec(
    val topLeft: Offset,
    val size: Size,
    val cornerRadius: CornerRadius,
    val clipPath: Path,
    val enamelBrush: Brush,
    val sheenTopLeft: Offset,
    val sheenSize: Size,
    val brassRimBrush: Brush,
    val brassRimStroke: Stroke,
)

private class EiffelTowerSpec(
    val bodyPath: Path,
    val baseArchPath: Path,
    val midOpeningPath: Path,
    val decksPath: Path,
    val goldBrush: Brush,
    val deckStroke: Stroke,
    val horizonCenter: Offset,
    val horizonRadius: Float,
    val horizonBrush: Brush,
)

private class BeaconSpec(
    val spireTip: Offset,
    val beamPath: Path,
    val beamBrush: Brush,
    val auraRadius: Float,
    val auraBrush: Brush,
    val jewelRadius: Float,
)

private class ScintillementSpec(
    val starPath: Path,
    val x: FloatArray,
    val y: FloatArray,
    val haloRadius: Float,
)

private class ParisIndicatorCache(
    val shell: PillShellSpec,
    val tower: EiffelTowerSpec,
    val beacon: BeaconSpec,
    val sparkles: ScintillementSpec,
)

private fun buildSparkleStarPath(outerR: Float, waistR: Float): Path =
    Path().apply {
        moveTo(0f, -outerR)
        quadraticTo(waistR, -waistR, outerR, 0f)
        quadraticTo(waistR, waistR, 0f, outerR)
        quadraticTo(-waistR, waistR, -outerR, 0f)
        quadraticTo(-waistR, -waistR, 0f, -outerR)
        close()
    }

private fun buildBeaconBeamPath(length: Float, tipHalfH: Float, endHalfH: Float): Path =
    Path().apply {
        moveTo(0f, -tipHalfH)
        lineTo(length, -endHalfH)
        lineTo(length, endHalfH)
        lineTo(0f, tipHalfH)
        close()
    }

private fun Density.buildPillShellSpec(width: Float, height: Float): PillShellSpec {
    val rimWidth = 1.05.dp.toPx()
    val rimHalf = rimWidth * 0.5f
    val innerW = (width - rimWidth).coerceAtLeast(1f)
    val innerH = (height - rimWidth).coerceAtLeast(1f)
    val radius = CornerRadius(innerH * 0.5f)
    val clipPath =
        Path().apply {
            addRoundRect(
                RoundRect(
                    rect = Rect(rimHalf, rimHalf, rimHalf + innerW, rimHalf + innerH),
                    cornerRadius = radius,
                ),
            )
        }
    val enamelBrush =
        Brush.verticalGradient(
            listOf(ParisEnamelTop, ParisEnamelBottom, ParisEnamelDeep),
            startY = 0f,
            endY = height,
        )
    val brassRimBrush =
        Brush.linearGradient(
            listOf(ParisBrassLight, ParisBrass, ParisBrassDeep),
            start = Offset.Zero,
            end = Offset(width, height),
        )
    return PillShellSpec(
        topLeft = Offset(rimHalf, rimHalf),
        size = Size(innerW, innerH),
        cornerRadius = radius,
        clipPath = clipPath,
        enamelBrush = enamelBrush,
        sheenTopLeft = Offset(width * 0.08f, -height * 0.42f),
        sheenSize = Size(width * 0.62f, height * 0.92f),
        brassRimBrush = brassRimBrush,
        brassRimStroke = Stroke(width = rimWidth),
    )
}

private fun buildEiffelBodyPath(
    cx: Float,
    baseY: Float,
    spireTipY: Float,
    baseHalfW: Float,
): Path {
    val towerH = (baseY - spireTipY).coerceAtLeast(1f)
    val deck1Y = baseY - towerH * 0.27f
    val deck2Y = baseY - towerH * 0.51f
    val topDeckY = spireTipY + towerH * 0.14f
    val midUpperY = (deck2Y + topDeckY) * 0.5f
    return Path().apply {
        moveTo(cx - baseHalfW, baseY)
        quadraticTo(cx - baseHalfW * 0.52f, deck1Y, cx - baseHalfW * 0.26f, deck2Y)
        quadraticTo(cx - baseHalfW * 0.14f, midUpperY, cx - baseHalfW * 0.10f, topDeckY)
        lineTo(cx, spireTipY)
        lineTo(cx + baseHalfW * 0.10f, topDeckY)
        quadraticTo(cx + baseHalfW * 0.14f, midUpperY, cx + baseHalfW * 0.26f, deck2Y)
        quadraticTo(cx + baseHalfW * 0.52f, deck1Y, cx + baseHalfW, baseY)
        close()
    }
}

private fun buildEiffelDecksPath(
    cx: Float,
    baseY: Float,
    spireTipY: Float,
    baseHalfW: Float,
): Path {
    val towerH = (baseY - spireTipY).coerceAtLeast(1f)
    val deck1Y = baseY - towerH * 0.27f
    val deck2Y = baseY - towerH * 0.51f
    val topDeckY = spireTipY + towerH * 0.14f
    return Path().apply {
        moveTo(cx - baseHalfW * 0.68f, deck1Y)
        lineTo(cx + baseHalfW * 0.68f, deck1Y)
        moveTo(cx - baseHalfW * 0.42f, deck2Y)
        lineTo(cx + baseHalfW * 0.42f, deck2Y)
        moveTo(cx - baseHalfW * 0.18f, topDeckY)
        lineTo(cx + baseHalfW * 0.18f, topDeckY)
    }
}

private fun Density.buildEiffelTowerSpec(
    width: Float,
    height: Float,
    spireTipY: Float,
): EiffelTowerSpec {
    val dp = 1.dp.toPx()
    val cx = width * 0.50f
    val baseY = (height - 1.40f * dp).coerceAtLeast(spireTipY + 1f)
    val towerH = (baseY - spireTipY).coerceAtLeast(1f)
    val baseHalfW = (towerH * 0.33f).coerceAtMost(width * 0.115f)
    val deck1Y = baseY - towerH * 0.27f
    val deck2Y = baseY - towerH * 0.51f

    val archHalfW = baseHalfW * 0.54f
    val archApexY = baseY - towerH * 0.21f
    val baseArchPath =
        Path().apply {
            moveTo(cx - archHalfW, baseY + 0.2f * dp)
            cubicTo(
                cx - archHalfW * 0.90f,
                archApexY,
                cx + archHalfW * 0.90f,
                archApexY,
                cx + archHalfW,
                baseY + 0.2f * dp,
            )
            close()
        }

    val midBottomY = deck1Y - 0.50f * dp
    val midTopY = deck2Y + 0.55f * dp
    val midOpeningPath =
        Path().apply {
            moveTo(cx - baseHalfW * 0.21f, midBottomY)
            lineTo(cx - baseHalfW * 0.10f, midTopY)
            lineTo(cx + baseHalfW * 0.10f, midTopY)
            lineTo(cx + baseHalfW * 0.21f, midBottomY)
            close()
        }

    val horizonCenter = Offset(cx, baseY - towerH * 0.14f)
    val horizonRadius = (towerH * 0.85f).coerceAtLeast(1f)
    return EiffelTowerSpec(
        bodyPath = buildEiffelBodyPath(cx, baseY, spireTipY, baseHalfW),
        baseArchPath = baseArchPath,
        midOpeningPath = midOpeningPath,
        decksPath = buildEiffelDecksPath(cx, baseY, spireTipY, baseHalfW),
        goldBrush =
            Brush.verticalGradient(
                listOf(TowerGoldTop, TowerGoldMid, TowerGoldBase),
                startY = spireTipY,
                endY = baseY,
            ),
        deckStroke = Stroke(width = 0.72.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        horizonCenter = horizonCenter,
        horizonRadius = horizonRadius,
        horizonBrush =
            Brush.radialGradient(
                listOf(TowerWarmGlow.copy(alpha = 0.24f), Color.Transparent),
                center = horizonCenter,
                radius = horizonRadius,
            ),
    )
}

private fun Density.buildBeaconSpec(width: Float, height: Float, spireTipY: Float): BeaconSpec {
    val dp = 1.dp.toPx()
    val spireTip = Offset(width * 0.50f, spireTipY + 0.35f * dp)
    val beamLength = (width * 0.44f).coerceAtLeast(1f)
    val auraRadius = (height * 0.26f).coerceAtLeast(1f)
    return BeaconSpec(
        spireTip = spireTip,
        beamPath = buildBeaconBeamPath(beamLength, tipHalfH = 0.28f * dp, endHalfH = 2.65f * dp),
        beamBrush =
            Brush.horizontalGradient(
                0f to BeaconIvory.copy(alpha = 0.60f),
                0.45f to TowerGoldMid.copy(alpha = 0.20f),
                1f to Color.Transparent,
                startX = 0f,
                endX = beamLength,
            ),
        auraRadius = auraRadius,
        auraBrush =
            Brush.radialGradient(
                0f to BeaconIvory.copy(alpha = 0.82f),
                0.48f to TowerGoldTop.copy(alpha = 0.28f),
                1f to Color.Transparent,
                center = spireTip,
                radius = auraRadius,
            ),
        jewelRadius = 0.68.dp.toPx(),
    )
}

private fun Density.buildParisIndicatorCache(width: Float, height: Float): ParisIndicatorCache {
    val spireTipY = (2.15.dp.toPx()).coerceAtMost(height * 0.24f)
    val starOuter = 2.10.dp.toPx().coerceAtMost(height * 0.16f)
    return ParisIndicatorCache(
        shell = buildPillShellSpec(width, height),
        tower = buildEiffelTowerSpec(width, height, spireTipY),
        beacon = buildBeaconSpec(width, height, spireTipY),
        sparkles =
            ScintillementSpec(
                starPath = buildSparkleStarPath(starOuter, starOuter * 0.22f),
                x = FloatArray(SparkleXFracs.size) { i -> width * SparkleXFracs[i] },
                y = FloatArray(SparkleYFracs.size) { i -> height * SparkleYFracs[i] },
                haloRadius = 1.95.dp.toPx(),
            ),
    )
}

private fun DrawScope.drawBeaconBeam(
    beacon: BeaconSpec,
    angleDeg: Float,
    scaleX: Float,
    alpha: Float,
) {
    withTransform({
        translate(left = beacon.spireTip.x, top = beacon.spireTip.y)
        rotate(degrees = angleDeg, pivot = Offset.Zero)
        scale(scaleX = scaleX, scaleY = 1f, pivot = Offset.Zero)
    }) {
        drawPath(beacon.beamPath, beacon.beamBrush, alpha = alpha)
    }
}

private fun DrawScope.drawLighthouseBeacon(beacon: BeaconSpec, phase: Float) {
    val waveSin = sin(phase * TWO_PI)
    val waveCos = cos(phase * TWO_PI)
    val rightStrength = 0.5f + 0.5f * waveSin
    val leftStrength = 0.5f - 0.5f * waveSin
    val tiltDeg = 10f + 7f * waveCos

    drawBeaconBeam(
        beacon = beacon,
        angleDeg = tiltDeg,
        scaleX = 0.58f + 0.42f * rightStrength,
        alpha = 0.26f + 0.54f * rightStrength,
    )
    drawBeaconBeam(
        beacon = beacon,
        angleDeg = 180f - tiltDeg,
        scaleX = 0.58f + 0.42f * leftStrength,
        alpha = 0.26f + 0.54f * leftStrength,
    )
}

private fun DrawScope.drawEiffelTower(
    tower: EiffelTowerSpec,
    beacon: BeaconSpec,
    phase: Float,
) {
    val pulse = 0.78f + 0.22f * cos(phase * TWO_PI)
    drawCircle(tower.horizonBrush, tower.horizonRadius, tower.horizonCenter, alpha = pulse)
    drawCircle(beacon.auraBrush, beacon.auraRadius, beacon.spireTip, alpha = pulse)
    drawPath(tower.bodyPath, tower.goldBrush)
    drawPath(tower.baseArchPath, ParisEnamelDeep)
    drawPath(tower.midOpeningPath, ParisEnamelBottom)
    drawPath(
        tower.decksPath,
        lerp(TowerGoldMid, TowerGoldTop, 0.45f + 0.55f * pulse),
        style = tower.deckStroke,
    )
    drawCircle(
        color = BeaconIvory,
        radius = beacon.jewelRadius * (0.85f + 0.22f * pulse),
        center = beacon.spireTip,
        alpha = 0.72f + 0.28f * pulse,
    )
}

private fun DrawScope.drawScintillementSparkles(sparkles: ScintillementSpec, phase: Float) {
    for (i in sparkles.x.indices) {
        val cycle = (phase + SparklePhaseOffsets[i] + SPARKLE_INITIAL_OFFSET) % 1f
        val intensity = 0.5f - 0.5f * cos(cycle * TWO_PI)
        if (intensity <= SPARKLE_SKIP_THRESHOLD) continue

        val cx = sparkles.x[i]
        val cy = sparkles.y[i]
        val starScale = SparkleScales[i] * (0.35f + 0.72f * intensity)
        drawCircle(
            color = SparkleGold,
            radius = sparkles.haloRadius * (0.55f + 0.60f * intensity),
            center = Offset(cx, cy),
            alpha = 0.34f * intensity,
        )
        withTransform({
            translate(left = cx, top = cy)
            scale(scaleX = starScale, scaleY = starScale, pivot = Offset.Zero)
        }) {
            drawPath(
                sparkles.starPath,
                lerp(SparkleGold, SparkleIvory, intensity),
                alpha = intensity,
            )
        }
    }
}

private fun DrawScope.drawParisIndicator(cache: ParisIndicatorCache, rawPhase: Float) {
    val phase = ((rawPhase % 1f) + 1f) % 1f
    val shell = cache.shell

    clipPath(shell.clipPath) {
        drawRoundRect(
            brush = shell.enamelBrush,
            topLeft = shell.topLeft,
            size = shell.size,
            cornerRadius = shell.cornerRadius,
        )
        drawOval(
            color = ParisEnamelLift.copy(alpha = 0.24f),
            topLeft = shell.sheenTopLeft,
            size = shell.sheenSize,
        )
        drawLighthouseBeacon(cache.beacon, phase)
        drawEiffelTower(cache.tower, cache.beacon, phase)
        drawScintillementSparkles(cache.sparkles, phase)
    }

    drawRoundRect(
        brush = shell.brassRimBrush,
        topLeft = shell.topLeft,
        size = shell.size,
        cornerRadius = shell.cornerRadius,
        style = shell.brassRimStroke,
    )
}

/**
 * Paris busy indicator: a miniature deep Parisian enamel-navy pill trimmed with brushed
 * champagne-brass, displaying a gilded Eiffel Tower with a smoothly sweeping lighthouse beacon and
 * staggered twinkling 4-point star sparkles. [phase] runs `0f..1f` and is read only during draw so
 * animation frames never trigger recomposition.
 */
@Composable
internal fun ParisWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = IndicatorWidth, height = IndicatorHeight).drawWithCache {
            val cache = buildParisIndicatorCache(size.width, size.height)
            onDrawBehind { drawParisIndicator(cache, phase()) }
        },
    )
}
