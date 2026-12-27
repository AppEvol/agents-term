package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
import kotlin.math.min

private const val TWO_PI = (2.0 * PI).toFloat()

private const val GARDEN_BUD_COUNT = 3
private const val GARDEN_BUD_PHASE_STEP = 0.30f
private const val GARDEN_MIN_BLOOM_SCALE = 0.62f
private const val GARDEN_BLOOM_SCALE_SPAN = 0.42f
private const val GARDEN_MAX_ROTATION_DEG = 12f
private val GardenTeaRosewoodInner = GardenTeaRosewood.copy(alpha = 0.52f)

private const val HALFTONE_ROWS = 2
private const val HALFTONE_COLS = 6
private const val HALFTONE_MIN_SIDE_FRAC = 0.42f
private const val HALFTONE_MAX_SIDE_FRAC = 0.96f
private const val HALFTONE_ROW_PHASE_OFFSET = 0.08f
private const val HALFTONE_GLOW_THRESHOLD = 0.65f
private const val HALFTONE_GLOW_SCALE = 1.32f
private const val HALFTONE_GLOW_MAX_ALPHA = 0.85f
private const val HALFTONE_DARK_MIN_RAMP = 3
private const val HALFTONE_LIGHT_MIN_RAMP = 2

private class GardenVineStrokes(
    val stemEdge: Stroke,
    val stemHighlight: Stroke,
    val leaf: Stroke,
    val outerPetal: Stroke,
    val innerPetal: Stroke,
)

private class GardenVineCache(
    val stemPath: Path,
    val leafPath: Path,
    val outerPetalPath: Path,
    val innerPetalPath: Path,
    val strokes: GardenVineStrokes,
    val budX: FloatArray,
    val budY: FloatArray,
    val budBaseScale: FloatArray,
    val centerDotRadius: Float,
)

private class HalftoneMatrixCache(
    val texture: HalftoneJellyfishTexture,
    val colCentersX: FloatArray,
    val rowCentersY: FloatArray,
    val intensities: FloatArray,
    val minSide: Float,
    val sideSpan: Float,
    val tileCorner: CornerRadius,
    val auraCorner: CornerRadius,
    val minRampIndex: Int,
)

private fun indicatorRoundStroke(width: Float): Stroke =
    Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun buildGardenStemPath(width: Float, height: Float): Path =
    Path().apply {
        moveTo(width * 0.04f, height * 0.48f)
        quadraticTo(width * 0.11f, height * 0.62f, width * 0.20f, height * 0.56f)
        cubicTo(
            width * 0.31f,
            height * 0.49f,
            width * 0.39f,
            height * 0.46f,
            width * 0.50f,
            height * 0.46f,
        )
        cubicTo(
            width * 0.61f,
            height * 0.46f,
            width * 0.69f,
            height * 0.49f,
            width * 0.80f,
            height * 0.56f,
        )
        quadraticTo(width * 0.89f, height * 0.62f, width * 0.96f, height * 0.48f)
    }

private fun buildGardenLeafPath(width: Float, height: Float, unit: Float): Path {
    val leafLen = (3.4f * unit).coerceAtMost(height * 0.30f)
    val leafHalfW = leafLen * 0.35f
    return Path().apply {
        addLeaf(Offset(width * 0.34f, height * 0.50f), -1.95f, leafLen, leafHalfW)
        addLeaf(Offset(width * 0.36f, height * 0.50f), 1.15f, leafLen, leafHalfW)
        addLeaf(Offset(width * 0.66f, height * 0.50f), -1.19f, leafLen, leafHalfW)
        addLeaf(Offset(width * 0.64f, height * 0.50f), 1.99f, leafLen, leafHalfW)
    }
}

private fun Density.buildGardenVineCache(width: Float, height: Float): GardenVineCache {
    val unit = 1.dp.toPx()
    val baseRadius = (3.2f * unit).coerceAtMost(height * 0.27f)
    val topTurn = -PI.toFloat() / 2f
    val outerPetalPath = Path().apply { addPetalRing(Offset.Zero, baseRadius, 5, topTurn) }
    val innerPetalPath =
        Path().apply { addPetalRing(Offset.Zero, baseRadius * 0.68f, 5, topTurn + 0.63f) }
    return GardenVineCache(
        stemPath = buildGardenStemPath(width, height),
        leafPath = buildGardenLeafPath(width, height, unit),
        outerPetalPath = outerPetalPath,
        innerPetalPath = innerPetalPath,
        strokes =
            GardenVineStrokes(
                stemEdge = indicatorRoundStroke(1.dp.toPx()),
                stemHighlight = indicatorRoundStroke(0.45.dp.toPx()),
                leaf = indicatorRoundStroke(0.6.dp.toPx()),
                outerPetal = indicatorRoundStroke(0.65.dp.toPx()),
                innerPetal = indicatorRoundStroke(0.45.dp.toPx()),
            ),
        budX = floatArrayOf(width * 0.20f, width * 0.50f, width * 0.80f),
        budY = floatArrayOf(height * 0.56f, height * 0.46f, height * 0.56f),
        budBaseScale = floatArrayOf(0.92f, 1.06f, 0.92f),
        centerDotRadius = baseRadius * 0.30f,
    )
}

private fun DrawScope.drawGardenRosebud(
    cache: GardenVineCache,
    cx: Float,
    cy: Float,
    scale: Float,
    rotationDeg: Float,
    bloom: Float,
) {
    withTransform({
        translate(cx, cy)
        rotate(rotationDeg, Offset.Zero)
        scale(scale, scale, Offset.Zero)
    }) {
        drawPath(cache.outerPetalPath, GardenTeaRosebud)
        drawPath(cache.outerPetalPath, GardenTeaRosewood, style = cache.strokes.outerPetal)
        drawPath(cache.innerPetalPath, GardenTeaHeroRoseDeep)
        drawPath(cache.innerPetalPath, GardenTeaRosewoodInner, style = cache.strokes.innerPetal)
        drawCircle(
            color = GardenTeaRosebudCream,
            radius = cache.centerDotRadius * (0.72f + 0.28f * bloom),
            center = Offset.Zero,
        )
    }
}

private fun DrawScope.drawGardenVine(cache: GardenVineCache, phase: Float) {
    drawPath(cache.stemPath, GardenTeaGiltEdge, style = cache.strokes.stemEdge)
    drawPath(cache.stemPath, GardenTeaGilt, style = cache.strokes.stemHighlight)
    drawPath(cache.leafPath, GardenTeaVineLeaf)
    drawPath(cache.leafPath, GardenTeaSage, style = cache.strokes.leaf)
    for (i in 0 until GARDEN_BUD_COUNT) {
        val waveAngle = (phase - (i - 1) * GARDEN_BUD_PHASE_STEP) * TWO_PI
        val bloom = 0.5f + 0.5f * cos(waveAngle)
        val scale =
            cache.budBaseScale[i] * (GARDEN_MIN_BLOOM_SCALE + GARDEN_BLOOM_SCALE_SPAN * bloom)
        val rotationDeg = (bloom - 0.5f) * GARDEN_MAX_ROTATION_DEG
        drawGardenRosebud(cache, cache.budX[i], cache.budY[i], scale, rotationDeg, bloom)
    }
}

/**
 * Garden Tea busy indicator: a delicate gilded botanical vine with paired sage leaves and three
 * porcelain-rose buds blooming in a gentle wave. [phase] runs `0f..1f` and is read only during draw
 * so animation frames never trigger recomposition.
 */
@Composable
internal fun GardenTeaWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = 36.dp, height = 13.dp).drawWithCache {
            val cache = buildGardenVineCache(size.width, size.height)
            onDrawBehind { drawGardenVine(cache, phase()) }
        },
    )
}

private fun Density.buildHalftoneMatrixCache(
    width: Float,
    height: Float,
    texture: HalftoneJellyfishTexture,
): HalftoneMatrixCache {
    val verticalPad = 0.6.dp.toPx()
    val usableHeight = (height - verticalPad).coerceAtLeast(1f)
    val cellPitch = min(width / HALFTONE_COLS, usableHeight / HALFTONE_ROWS)
    val originX = (width - cellPitch * HALFTONE_COLS) * 0.5f
    val originY = (height - cellPitch * HALFTONE_ROWS) * 0.5f
    val minSide = cellPitch * HALFTONE_MIN_SIDE_FRAC
    val maxSide = cellPitch * HALFTONE_MAX_SIDE_FRAC
    val desiredMinRamp = if (texture.isDark) HALFTONE_DARK_MIN_RAMP else HALFTONE_LIGHT_MIN_RAMP
    val minRampIndex = desiredMinRamp.coerceIn(0, texture.tileRamp.lastIndex.coerceAtLeast(0))
    return HalftoneMatrixCache(
        texture = texture,
        colCentersX = FloatArray(HALFTONE_COLS) { col -> originX + (col + 0.5f) * cellPitch },
        rowCentersY = FloatArray(HALFTONE_ROWS) { row -> originY + (row + 0.5f) * cellPitch },
        intensities = FloatArray(HALFTONE_ROWS * HALFTONE_COLS),
        minSide = minSide,
        sideSpan = maxSide - minSide,
        tileCorner = CornerRadius(0.6.dp.toPx()),
        auraCorner = CornerRadius(1.1.dp.toPx()),
        minRampIndex = minRampIndex,
    )
}

private fun sampleTileRamp(ramp: List<Color>, minIndex: Int, intensity: Float): Color {
    if (ramp.isEmpty()) return Color.Transparent
    val last = ramp.lastIndex
    if (minIndex >= last) return ramp[last]
    val scaled = minIndex + intensity.coerceIn(0f, 1f) * (last - minIndex)
    val lo = scaled.toInt().coerceIn(minIndex, last)
    val hi = (lo + 1).coerceAtMost(last)
    return lerp(ramp[lo], ramp[hi], scaled - lo)
}

private fun DrawScope.drawHalftoneGlowAuras(cache: HalftoneMatrixCache) {
    val glowColor = cache.texture.glow
    val glowSpan = 1f - HALFTONE_GLOW_THRESHOLD
    for (row in 0 until HALFTONE_ROWS) {
        val cy = cache.rowCentersY[row]
        for (col in 0 until HALFTONE_COLS) {
            val t = cache.intensities[row * HALFTONE_COLS + col]
            if (t <= HALFTONE_GLOW_THRESHOLD) continue
            val glowStrength = ((t - HALFTONE_GLOW_THRESHOLD) / glowSpan).coerceIn(0f, 1f)
            val auraSide = (cache.minSide + cache.sideSpan * t) * HALFTONE_GLOW_SCALE
            val half = auraSide * 0.5f
            drawRoundRect(
                color = glowColor,
                topLeft = Offset(cache.colCentersX[col] - half, cy - half),
                size = Size(auraSide, auraSide),
                cornerRadius = cache.auraCorner,
                alpha = glowStrength * HALFTONE_GLOW_MAX_ALPHA,
            )
        }
    }
}

private fun DrawScope.drawHalftoneMatrix(cache: HalftoneMatrixCache, phase: Float) {
    val ramp = cache.texture.tileRamp
    if (ramp.isEmpty()) return
    for (row in 0 until HALFTONE_ROWS) {
        val rowShift = (row - 0.5f) * HALFTONE_ROW_PHASE_OFFSET
        for (col in 0 until HALFTONE_COLS) {
            val u = (col - 2.5f) / HALFTONE_COLS + rowShift
            cache.intensities[row * HALFTONE_COLS + col] = 0.5f + 0.5f * cos((phase - u) * TWO_PI)
        }
    }
    if (cache.texture.isDark) {
        drawHalftoneGlowAuras(cache)
    }
    for (row in 0 until HALFTONE_ROWS) {
        val cy = cache.rowCentersY[row]
        for (col in 0 until HALFTONE_COLS) {
            val t = cache.intensities[row * HALFTONE_COLS + col]
            val side = cache.minSide + cache.sideSpan * t
            val half = side * 0.5f
            val color = sampleTileRamp(ramp, cache.minRampIndex, t)
            drawRoundRect(
                color = color,
                topLeft = Offset(cache.colCentersX[col] - half, cy - half),
                size = Size(side, side),
                cornerRadius = cache.tileCorner,
            )
        }
    }
}

/**
 * Halftone Jellyfish busy indicator: a 2x6 matrix of square halftone tiles pulsing with a smooth
 * diagonal bioluminescent wave tuned for both dark and light [texture] ramps. [phase] runs `0f..1f`
 * and is read only during draw so animation frames never trigger recomposition.
 */
@Composable
internal fun HalftoneJellyfishWorkingIndicator(
    phase: () -> Float,
    texture: HalftoneJellyfishTexture,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = 36.dp, height = 11.dp).drawWithCache {
            val cache = buildHalftoneMatrixCache(size.width, size.height, texture)
            onDrawBehind { drawHalftoneMatrix(cache, phase()) }
        },
    )
}
