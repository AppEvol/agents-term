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
 * Fever Museum theme busy indicator: a gilded surreal Renaissance all-seeing eye medallion
 * flanked by symmetrical antique-gold baroque filigree scrolls and shimmering gold-leaf sparks
 * over a warm candlelit chiaroscuro aura.
 *
 * Across the phase cycle (0f..1f), the layered verdigris-emerald and burnished-gold iris glances
 * smoothly left and right, the tarnished-gold eyelids perform a crisp blink around 0.72..0.88
 * (leaving phase = 0f wide open and centered for golden snapshots), and flanking baroque scrolls
 * and star sparks twinkle in alternating waves.
 *
 * Every Path, Brush, Stroke, and coordinate array is pre-built inside drawWithCache so per-frame
 * redraws allocate nothing and never trigger recomposition.
 */

private val IndicatorWidth = 42.dp
private val IndicatorHeight = 16.dp
private const val TWO_PI = (2.0 * PI).toFloat()
private const val BLINK_START = 0.72f
private const val BLINK_END = 0.88f
private const val MIN_APERTURE = 0.06f
private const val IRIS_SKIP_THRESHOLD = 0.09f
private const val IRIS_SPOKE_COUNT = 8

private val AuraGoldWarm = Color(0xFFFFD98A)
private val AuraAmberDeep = Color(0xFFC47A2C)
private val SocketUmberDeep = Color(0xFF1A100C)

private val ScleraIvory = Color(0xFFFAF0DA)
private val ScleraParchment = Color(0xFFE7D3B0)
private val ScleraCornerUmber = Color(0xFFB39472)
private val EyelidCastShadow = Color(0xFF3E2316)
private val ClosedLidGoldDark = Color(0xFF6B4A23)
private val ClosedLidGoldMid = Color(0xFFA87D3C)

private val IrisLimbalDark = Color(0xFF122620)
private val IrisVerdigrisDeep = Color(0xFF245C4B)
private val IrisVerdigrisBright = Color(0xFF4FA284)
private val IrisGoldCollarette = Color(0xFFE2B75B)
private val PupilObsidian = Color(0xFF0E0908)
private val SpecularPearl = Color(0xFFFFF8E8)

private val GoldShadowUmber = Color(0xFF4A3114)
private val GoldTarnished = Color(0xFFA97C36)
private val GoldBurnished = Color(0xFFDAB058)
private val GoldLeafBright = Color(0xFFF7DC94)
private val LashSepiaGold = Color(0xFF8C6429)

private val FlankSigns = floatArrayOf(-1f, 1f)
private val FlankGlintPhases = floatArrayOf(0.12f, 0.62f)
private val SparkXFracs = floatArrayOf(0.24f, 0.76f, 0.20f, 0.80f)
private val SparkYFracs = floatArrayOf(0.19f, 0.21f, 0.81f, 0.79f)
private val SparkPhases = floatArrayOf(0.00f, 0.28f, 0.52f, 0.76f)

private class AuraSpec(
    val outerTopLeft: Offset,
    val outerSize: Size,
    val outerBrush: Brush,
    val innerTopLeft: Offset,
    val innerSize: Size,
    val innerBrush: Brush,
)

private class IrisSpec(
    val irisRadius: Float,
    val limbalRadius: Float,
    val collaretteRadius: Float,
    val pupilRadius: Float,
    val specularOffset: Offset,
    val specularRadius: Float,
    val secondaryGlintOffset: Offset,
    val secondaryGlintRadius: Float,
    val irisBrush: Brush,
)

private class IrisStrokeSpec(
    val spokesPath: Path,
    val spokeStroke: Stroke,
    val collaretteStroke: Stroke,
    val maxGazeX: Float,
    val maxGazeY: Float,
)

private class EyeGeometrySpec(
    val scleraPath: Path,
    val socketPath: Path,
    val upperLidBand: Path,
    val lowerLidBand: Path,
    val upperLidHighlight: Path,
    val upperCreasePath: Path,
    val upperLashesPath: Path,
    val lowerLashesPath: Path,
    val closedSeamHalfW: Float,
)

private class EyeBrushesSpec(
    val scleraBrush: Brush,
    val closedLidBrush: Brush,
    val upperShadowBrush: Brush,
    val upperShadowTopLeft: Offset,
    val upperShadowSize: Size,
    val rimOutlineStroke: Stroke,
    val creaseStroke: Stroke,
    val lashStroke: Stroke,
    val closedSeamStrokeWidth: Float,
)

private class FiligreeSpec(
    val primaryScroll: Path,
    val secondaryScroll: Path,
    val canthusFinial: Path,
    val tipPearlCenter: Offset,
    val tipPearlRadius: Float,
    val shadowStroke: Stroke,
    val goldStroke: Stroke,
    val glintStroke: Stroke,
)

private class SparksSpec(
    val starPath: Path,
    val x: FloatArray,
    val y: FloatArray,
    val haloRadius: Float,
)

private class FeverMuseumEyeCache(
    val centerX: Float,
    val centerY: Float,
    val aura: AuraSpec,
    val eye: EyeGeometrySpec,
    val eyeBrushes: EyeBrushesSpec,
    val iris: IrisSpec,
    val irisStrokes: IrisStrokeSpec,
    val filigree: FiligreeSpec,
    val sparks: SparksSpec,
)

private fun buildAlmondPath(halfW: Float, halfH: Float): Path =
    Path().apply {
        moveTo(-halfW, 0f)
        cubicTo(
            -halfW * 0.52f,
            -halfH * 1.32f,
            halfW * 0.52f,
            -halfH * 1.32f,
            halfW,
            0f,
        )
        cubicTo(
            halfW * 0.52f,
            halfH * 1.32f,
            -halfW * 0.52f,
            halfH * 1.32f,
            -halfW,
            0f,
        )
        close()
    }

private fun buildTaperedLidBand(
    halfW: Float,
    innerHalfH: Float,
    outerHalfH: Float,
    signY: Float,
): Path =
    Path().apply {
        moveTo(-halfW * 1.04f, 0f)
        cubicTo(
            -halfW * 0.52f,
            signY * outerHalfH * 1.32f,
            halfW * 0.52f,
            signY * outerHalfH * 1.32f,
            halfW * 1.04f,
            0f,
        )
        cubicTo(
            halfW * 0.50f,
            signY * innerHalfH * 1.30f,
            -halfW * 0.50f,
            signY * innerHalfH * 1.30f,
            -halfW * 1.04f,
            0f,
        )
        close()
    }

private fun buildUpperCreasePath(halfW: Float, halfH: Float): Path =
    Path().apply {
        moveTo(-halfW * 0.88f, -halfH * 0.42f)
        cubicTo(
            -halfW * 0.42f,
            -halfH * 1.72f,
            halfW * 0.42f,
            -halfH * 1.72f,
            halfW * 0.88f,
            -halfH * 0.42f,
        )
    }

private fun buildUpperLidHighlightPath(halfW: Float, midHalfH: Float): Path =
    Path().apply {
        moveTo(-halfW * 0.72f, -midHalfH * 0.46f)
        cubicTo(
            -halfW * 0.34f,
            -midHalfH * 1.30f,
            halfW * 0.34f,
            -midHalfH * 1.30f,
            halfW * 0.72f,
            -midHalfH * 0.46f,
        )
    }

private fun buildEyelashesPath(
    halfW: Float,
    rimHalfH: Float,
    lashLength: Float,
    count: Int,
    signY: Float,
): Path {
    val path = Path()
    val startT = 0.16f
    val endT = 0.84f
    for (i in 0 until count) {
        val frac = if (count > 1) i.toFloat() / (count - 1) else 0.5f
        val t = startT + (endT - startT) * frac
        val u = 1f - t
        val rootX =
            u * u * u * (-halfW) +
                3f * u * u * t * (-halfW * 0.52f) +
                3f * u * t * t * (halfW * 0.52f) +
                t * t * t * halfW
        val rootY = 3f * u * t * signY * rimHalfH * 1.32f
        val spread = (frac - 0.5f) * 2f
        val len = lashLength * (1.0f - 0.20f * spread * spread)
        val ctrlX = rootX + spread * len * 0.38f
        val ctrlY = rootY + signY * len * 0.68f
        val tipX = rootX + spread * len * 0.88f
        val tipY = rootY + signY * len * (0.96f - 0.18f * spread * spread)
        path.moveTo(rootX, rootY)
        path.quadraticTo(ctrlX, ctrlY, tipX, tipY)
    }
    return path
}

private fun buildIrisSpokesPath(innerR: Float, outerR: Float): Path {
    val path = Path()
    for (i in 0 until IRIS_SPOKE_COUNT) {
        val angle = (i.toFloat() / IRIS_SPOKE_COUNT) * TWO_PI + 0.22f
        val c = cos(angle)
        val s = sin(angle)
        path.moveTo(c * innerR, s * innerR)
        path.lineTo(c * outerR, s * outerR)
    }
    return path
}

private fun buildFourPointStarPath(outerR: Float, innerR: Float): Path =
    Path().apply {
        moveTo(0f, -outerR)
        lineTo(innerR, -innerR)
        lineTo(outerR, 0f)
        lineTo(innerR, innerR)
        lineTo(0f, outerR)
        lineTo(-innerR, innerR)
        lineTo(-outerR, 0f)
        lineTo(-innerR, -innerR)
        close()
    }

private fun Density.buildAuraSpec(
    cx: Float,
    cy: Float,
    width: Float,
    height: Float,
    eyeHalfW: Float,
    eyeHalfH: Float,
): AuraSpec {
    val outerRx = width * 0.45f
    val outerRy = height * 0.50f
    val innerRx = eyeHalfW * 1.32f
    val innerRy = eyeHalfH * 1.54f
    val center = Offset(cx, cy)
    return AuraSpec(
        outerTopLeft = Offset(cx - outerRx, cy - outerRy),
        outerSize = Size(outerRx * 2f, outerRy * 2f),
        outerBrush =
            Brush.radialGradient(
                0f to AuraGoldWarm.copy(alpha = 0.34f),
                0.50f to AuraAmberDeep.copy(alpha = 0.16f),
                1f to Color.Transparent,
                center = center,
                radius = outerRx.coerceAtLeast(1f),
            ),
        innerTopLeft = Offset(cx - innerRx, cy - innerRy),
        innerSize = Size(innerRx * 2f, innerRy * 2f),
        innerBrush =
            Brush.radialGradient(
                0f to AuraGoldWarm.copy(alpha = 0.46f),
                0.62f to AuraAmberDeep.copy(alpha = 0.18f),
                1f to Color.Transparent,
                center = center,
                radius = innerRx.coerceAtLeast(1f),
            ),
    )
}

private fun Density.buildEyeGeometry(eyeHalfW: Float, eyeHalfH: Float): EyeGeometrySpec {
    val upperOuterH = eyeHalfH + 1.05.dp.toPx()
    val lowerOuterH = eyeHalfH + 0.72.dp.toPx()
    return EyeGeometrySpec(
        scleraPath = buildAlmondPath(eyeHalfW, eyeHalfH),
        socketPath = buildAlmondPath(eyeHalfW * 1.12f, eyeHalfH + 1.35.dp.toPx()),
        upperLidBand = buildTaperedLidBand(eyeHalfW, eyeHalfH * 0.94f, upperOuterH, signY = -1f),
        lowerLidBand = buildTaperedLidBand(eyeHalfW, eyeHalfH * 0.95f, lowerOuterH, signY = 1f),
        upperLidHighlight = buildUpperLidHighlightPath(eyeHalfW, (eyeHalfH + upperOuterH) * 0.5f),
        upperCreasePath = buildUpperCreasePath(eyeHalfW, eyeHalfH),
        upperLashesPath =
            buildEyelashesPath(
                halfW = eyeHalfW,
                rimHalfH = upperOuterH * 0.96f,
                lashLength = 1.60.dp.toPx(),
                count = 7,
                signY = -1f,
            ),
        lowerLashesPath =
            buildEyelashesPath(
                halfW = eyeHalfW * 0.92f,
                rimHalfH = lowerOuterH * 0.96f,
                lashLength = 0.95.dp.toPx(),
                count = 5,
                signY = 1f,
            ),
        closedSeamHalfW = eyeHalfW * 0.98f,
    )
}

private fun Density.buildEyeBrushes(eyeHalfW: Float, eyeHalfH: Float): EyeBrushesSpec =
    EyeBrushesSpec(
        scleraBrush =
            Brush.radialGradient(
                0f to ScleraIvory,
                0.62f to ScleraParchment,
                1f to ScleraCornerUmber,
                center = Offset(0f, -eyeHalfH * 0.12f),
                radius = eyeHalfW.coerceAtLeast(1f),
            ),
        closedLidBrush =
            Brush.verticalGradient(
                0f to ClosedLidGoldDark,
                0.5f to ClosedLidGoldMid,
                1f to ClosedLidGoldDark,
                startY = -eyeHalfH,
                endY = eyeHalfH,
            ),
        upperShadowBrush =
            Brush.verticalGradient(
                0f to EyelidCastShadow.copy(alpha = 0.44f),
                0.48f to EyelidCastShadow.copy(alpha = 0.12f),
                1f to Color.Transparent,
                startY = -eyeHalfH,
                endY = eyeHalfH * 0.10f,
            ),
        upperShadowTopLeft = Offset(-eyeHalfW, -eyeHalfH),
        upperShadowSize = Size(eyeHalfW * 2f, eyeHalfH * 1.10f),
        rimOutlineStroke =
            Stroke(width = 0.48.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        creaseStroke =
            Stroke(width = 0.55.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        lashStroke = Stroke(width = 0.52.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        closedSeamStrokeWidth = 0.85.dp.toPx(),
    )

private fun Density.buildIrisSpec(
    eyeHalfW: Float,
    eyeHalfH: Float,
): Pair<IrisSpec, IrisStrokeSpec> {
    val limbalR = (eyeHalfH * 0.82f).coerceAtMost(eyeHalfW * 0.44f)
    val irisR = limbalR * 0.88f
    val collaretteR = limbalR * 0.56f
    val pupilR = limbalR * 0.36f
    val spec =
        IrisSpec(
            irisRadius = irisR,
            limbalRadius = limbalR,
            collaretteRadius = collaretteR,
            pupilRadius = pupilR,
            specularOffset = Offset(-limbalR * 0.30f, -limbalR * 0.30f),
            specularRadius = (limbalR * 0.21f).coerceAtLeast(0.65.dp.toPx()),
            secondaryGlintOffset = Offset(limbalR * 0.28f, limbalR * 0.24f),
            secondaryGlintRadius = (limbalR * 0.10f).coerceAtLeast(0.35.dp.toPx()),
            irisBrush =
                Brush.radialGradient(
                    0f to IrisGoldCollarette,
                    0.46f to IrisVerdigrisBright,
                    0.82f to IrisVerdigrisDeep,
                    1f to IrisLimbalDark,
                    center = Offset(-irisR * 0.12f, -irisR * 0.10f),
                    radius = irisR.coerceAtLeast(1f),
                ),
        )
    val strokes =
        IrisStrokeSpec(
            spokesPath = buildIrisSpokesPath(pupilR * 1.05f, irisR * 0.84f),
            spokeStroke = Stroke(width = 0.42.dp.toPx(), cap = StrokeCap.Round),
            collaretteStroke = Stroke(width = 0.52.dp.toPx(), cap = StrokeCap.Round),
            maxGazeX = eyeHalfW * 0.26f,
            maxGazeY = eyeHalfH * 0.06f,
        )
    return spec to strokes
}

private fun Density.buildFiligreeSpec(
    width: Float,
    height: Float,
    eyeHalfW: Float,
): FiligreeSpec {
    val startX = eyeHalfW * 1.01f
    val endX = width * 0.465f
    val span = (endX - startX).coerceAtLeast(2.dp.toPx())
    val primary =
        Path().apply {
            moveTo(startX, 0f)
            cubicTo(
                startX + span * 0.26f,
                -height * 0.26f,
                startX + span * 0.62f,
                -height * 0.28f,
                startX + span * 0.84f,
                -height * 0.06f,
            )
            cubicTo(
                startX + span * 0.98f,
                height * 0.08f,
                startX + span * 0.78f,
                height * 0.22f,
                startX + span * 0.66f,
                height * 0.06f,
            )
        }
    val secondary =
        Path().apply {
            moveTo(startX + span * 0.18f, height * 0.03f)
            cubicTo(
                startX + span * 0.36f,
                height * 0.24f,
                startX + span * 0.60f,
                height * 0.30f,
                startX + span * 0.78f,
                height * 0.20f,
            )
        }
    val finR = 0.95.dp.toPx()
    val finX = startX + span * 0.06f
    val finial =
        Path().apply {
            moveTo(finX - finR, 0f)
            lineTo(finX, -finR * 0.78f)
            lineTo(finX + finR, 0f)
            lineTo(finX, finR * 0.78f)
            close()
        }
    return FiligreeSpec(
        primaryScroll = primary,
        secondaryScroll = secondary,
        canthusFinial = finial,
        tipPearlCenter = Offset(startX + span * 0.95f, -height * 0.03f),
        tipPearlRadius = 0.70.dp.toPx(),
        shadowStroke =
            Stroke(width = 1.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        goldStroke = Stroke(width = 0.85.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        glintStroke =
            Stroke(width = 0.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
    )
}

private fun Density.buildFeverMuseumEyeCache(width: Float, height: Float): FeverMuseumEyeCache {
    val cx = width * 0.5f
    val cy = height * 0.5f
    val eyeHalfW = (width * 0.225f).coerceAtMost(height * 0.62f)
    val eyeHalfH = (height * 0.305f).coerceAtMost(eyeHalfW * 0.54f)
    val (iris, irisStrokes) = buildIrisSpec(eyeHalfW, eyeHalfH)
    val starOuter = 1.45.dp.toPx()
    return FeverMuseumEyeCache(
        centerX = cx,
        centerY = cy,
        aura = buildAuraSpec(cx, cy, width, height, eyeHalfW, eyeHalfH),
        eye = buildEyeGeometry(eyeHalfW, eyeHalfH),
        eyeBrushes = buildEyeBrushes(eyeHalfW, eyeHalfH),
        iris = iris,
        irisStrokes = irisStrokes,
        filigree = buildFiligreeSpec(width, height, eyeHalfW),
        sparks =
            SparksSpec(
                starPath = buildFourPointStarPath(starOuter, starOuter * 0.26f),
                x = FloatArray(SparkXFracs.size) { i -> width * SparkXFracs[i] },
                y = FloatArray(SparkYFracs.size) { i -> height * SparkYFracs[i] },
                haloRadius = 1.65.dp.toPx(),
            ),
    )
}

private fun computeEyeOpenness(phase: Float): Float {
    if (phase <= BLINK_START || phase >= BLINK_END) return 1f
    val u = (phase - BLINK_START) / (BLINK_END - BLINK_START)
    val blinkWave = 0.5f - 0.5f * cos(u * TWO_PI)
    return (1f - (1f - MIN_APERTURE) * blinkWave).coerceIn(MIN_APERTURE, 1f)
}

private fun DrawScope.drawChiaroscuroAura(aura: AuraSpec, phase: Float) {
    val pulse = 0.78f + 0.22f * cos(phase * TWO_PI)
    drawOval(
        brush = aura.outerBrush,
        topLeft = aura.outerTopLeft,
        size = aura.outerSize,
        alpha = pulse,
    )
    drawOval(
        brush = aura.innerBrush,
        topLeft = aura.innerTopLeft,
        size = aura.innerSize,
        alpha = 0.84f + 0.16f * pulse,
    )
}

private fun DrawScope.drawFlankingFiligree(cache: FeverMuseumEyeCache, phase: Float) {
    val filigree = cache.filigree
    for (i in FlankSigns.indices) {
        val glint = 0.5f + 0.5f * cos((phase - FlankGlintPhases[i]) * TWO_PI)
        val scrollGold = lerp(GoldTarnished, GoldBurnished, 0.45f + 0.55f * glint)
        val pearlColor = lerp(GoldBurnished, GoldLeafBright, 0.35f + 0.65f * glint)
        withTransform({
            translate(left = cache.centerX, top = cache.centerY)
            scale(scaleX = FlankSigns[i], scaleY = 1f, pivot = Offset.Zero)
        }) {
            drawPath(
                filigree.primaryScroll,
                GoldShadowUmber.copy(alpha = 0.72f),
                style = filigree.shadowStroke,
            )
            drawPath(
                filigree.secondaryScroll,
                GoldShadowUmber.copy(alpha = 0.62f),
                style = filigree.shadowStroke,
            )
            drawPath(filigree.primaryScroll, scrollGold, style = filigree.goldStroke)
            drawPath(
                filigree.secondaryScroll,
                scrollGold.copy(alpha = 0.88f),
                style = filigree.goldStroke,
            )
            drawPath(
                filigree.primaryScroll,
                GoldLeafBright.copy(alpha = 0.22f + 0.58f * glint),
                style = filigree.glintStroke,
            )
            drawPath(filigree.canthusFinial, pearlColor)
            drawCircle(
                color = pearlColor,
                radius = filigree.tipPearlRadius * (0.82f + 0.26f * glint),
                center = filigree.tipPearlCenter,
                alpha = 0.65f + 0.35f * glint,
            )
        }
    }
}

private fun DrawScope.drawRenaissanceIris(
    iris: IrisSpec,
    strokes: IrisStrokeSpec,
    gazeX: Float,
    gazeY: Float,
    aperture: Float,
) {
    // Counter-scale vertically inside the clipped eyelid aperture so closing eyelids occlude
    // the circular iris naturally instead of squashing it.
    withTransform({
        scale(scaleX = 1f, scaleY = 1f / aperture, pivot = Offset.Zero)
        translate(left = gazeX, top = gazeY)
    }) {
        drawCircle(color = IrisLimbalDark, radius = iris.limbalRadius, center = Offset.Zero)
        drawCircle(brush = iris.irisBrush, radius = iris.irisRadius, center = Offset.Zero)
        drawPath(
            strokes.spokesPath,
            IrisGoldCollarette.copy(alpha = 0.52f),
            style = strokes.spokeStroke,
        )
        drawCircle(
            color = IrisGoldCollarette.copy(alpha = 0.88f),
            radius = iris.collaretteRadius,
            center = Offset.Zero,
            style = strokes.collaretteStroke,
        )
        drawCircle(color = PupilObsidian, radius = iris.pupilRadius, center = Offset.Zero)
        drawCircle(
            color = SpecularPearl,
            radius = iris.specularRadius,
            center = iris.specularOffset,
        )
        drawCircle(
            color = GoldLeafBright.copy(alpha = 0.72f),
            radius = iris.secondaryGlintRadius,
            center = iris.secondaryGlintOffset,
        )
    }
}

private fun DrawScope.drawEyelidsAndLashes(eye: EyeGeometrySpec, brushes: EyeBrushesSpec) {
    drawPath(eye.upperLashesPath, LashSepiaGold, style = brushes.lashStroke)
    drawPath(eye.lowerLashesPath, LashSepiaGold.copy(alpha = 0.82f), style = brushes.lashStroke)
    drawPath(eye.upperLidBand, GoldBurnished)
    drawPath(
        eye.upperLidHighlight,
        GoldLeafBright.copy(alpha = 0.72f),
        style = brushes.rimOutlineStroke,
    )
    drawPath(
        eye.upperLidBand,
        GoldShadowUmber.copy(alpha = 0.72f),
        style = brushes.rimOutlineStroke,
    )
    drawPath(eye.lowerLidBand, GoldTarnished)
    drawPath(
        eye.lowerLidBand,
        GoldShadowUmber.copy(alpha = 0.62f),
        style = brushes.rimOutlineStroke,
    )
}

private fun DrawScope.drawAllSeeingEye(cache: FeverMuseumEyeCache, phase: Float) {
    val eye = cache.eye
    val brushes = cache.eyeBrushes
    val aperture = computeEyeOpenness(phase)
    val sinGaze = sin(phase * TWO_PI)
    val gazeNorm = sinGaze * (1.28f - 0.28f * sinGaze * sinGaze)
    val gazeX = gazeNorm * cache.irisStrokes.maxGazeX
    val gazeY = -cache.irisStrokes.maxGazeY * (1f - cos(phase * TWO_PI * 2f)) * 0.5f

    withTransform({ translate(left = cache.centerX, top = cache.centerY) }) {
        // Recessed baroque socket and tarnished-gold eyelid backdrop revealed during blinks.
        drawPath(eye.socketPath, SocketUmberDeep.copy(alpha = 0.86f))
        drawPath(eye.scleraPath, brushes.closedLidBrush)
        drawPath(
            eye.upperCreasePath,
            GoldTarnished.copy(alpha = 0.58f),
            style = brushes.creaseStroke,
        )

        // Open sclera, moving verdigris-and-gold iris, and upper-lid cast shadow inside aperture.
        withTransform({ scale(scaleX = 1f, scaleY = aperture, pivot = Offset.Zero) }) {
            clipPath(eye.scleraPath) {
                drawPath(eye.scleraPath, brushes.scleraBrush)
                if (aperture > IRIS_SKIP_THRESHOLD) {
                    drawRenaissanceIris(cache.iris, cache.irisStrokes, gazeX, gazeY, aperture)
                }
                drawRect(
                    brush = brushes.upperShadowBrush,
                    topLeft = brushes.upperShadowTopLeft,
                    size = brushes.upperShadowSize,
                )
            }
            drawEyelidsAndLashes(eye, brushes)
        }

        // Crisp antique-gold lash seam fades in smoothly as the eyelids meet.
        val closedness = (1f - aperture) / (1f - MIN_APERTURE)
        if (closedness > 0.35f) {
            val seamAlpha = ((closedness - 0.35f) / 0.65f).coerceIn(0f, 1f)
            drawLine(
                color = GoldBurnished.copy(alpha = seamAlpha),
                start = Offset(-eye.closedSeamHalfW, 0f),
                end = Offset(eye.closedSeamHalfW, 0f),
                strokeWidth = brushes.closedSeamStrokeWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}

private fun DrawScope.drawGoldLeafSparks(sparks: SparksSpec, phase: Float) {
    for (i in sparks.x.indices) {
        val twinkle = 0.5f + 0.5f * cos((phase - SparkPhases[i]) * TWO_PI)
        val starScale = 0.52f + 0.56f * twinkle
        val alpha = 0.24f + 0.76f * twinkle
        val center = Offset(sparks.x[i], sparks.y[i])
        drawCircle(
            color = AuraGoldWarm,
            radius = sparks.haloRadius * (0.65f + 0.45f * twinkle),
            center = center,
            alpha = 0.14f + 0.26f * twinkle,
        )
        withTransform({
            translate(left = center.x, top = center.y)
            scale(scaleX = starScale, scaleY = starScale, pivot = Offset.Zero)
        }) {
            drawPath(sparks.starPath, lerp(GoldBurnished, GoldLeafBright, twinkle), alpha = alpha)
        }
    }
}

private fun DrawScope.drawFeverMuseumEye(cache: FeverMuseumEyeCache, rawPhase: Float) {
    val phase = ((rawPhase % 1f) + 1f) % 1f
    drawChiaroscuroAura(cache.aura, phase)
    drawFlankingFiligree(cache, phase)
    drawAllSeeingEye(cache, phase)
    drawGoldLeafSparks(cache.sparks, phase)
}

/**
 * Fever Museum busy indicator: a miniature gilded surreal Renaissance all-seeing eye flanked by
 * baroque antique-gold filigree scrolls and twinkling gold-leaf sparks. [phase] runs `0f..1f` and
 * is read only during draw so animation frames never trigger recomposition.
 */
@Composable
internal fun FeverMuseumWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = IndicatorWidth, height = IndicatorHeight).drawWithCache {
            val cache = buildFeverMuseumEyeCache(size.width, size.height)
            onDrawBehind { drawFeverMuseumEye(cache, phase()) }
        },
    )
}
