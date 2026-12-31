package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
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
 * Vacation theme busy indicator matching expected_golden_themes/vacation/04_controls.jpg: an
 * alabaster antique-gold-outlined capsule containing a deep peacock-emerald wave/shimmer bar on
 * the left and a tiny blooming antique-gold & creamy-ivory lotus blossom on the right.
 */

private const val TWO_PI = (2.0 * PI).toFloat()

private val VacationIndicatorPillBg = Color(0xFFFBF6EA)
private val VacationIndicatorGold = Color(0xFFBC8A33)
private val VacationIndicatorGoldRich = Color(0xFFA77826)
private val VacationIndicatorGoldLight = Color(0xFFD8AE58)
private val VacationIndicatorEmeraldDeep = Color(0xFF134B46)
private val VacationIndicatorEmerald = Color(0xFF1A5E57)
private val VacationIndicatorEmeraldGleam = Color(0xFF479589)

private class IndicatorPillSpec(
    val topLeft: Offset,
    val size: Size,
    val corner: CornerRadius,
    val border: Stroke,
)

private class IndicatorBarSpec(
    val topLeft: Offset,
    val size: Size,
    val corner: CornerRadius,
    val clipPath: Path,
    val brush: Brush,
    val shimmerBrush: Brush,
    val shimmerWidth: Float,
)

private class IndicatorLotusSpec(
    val base: Offset,
    val baseOffset: Float,
    val centerPetal: Path,
    val innerPetal: Path,
    val outerPetal: Path,
    val petalGapStroke: Stroke,
)

private class VacationIndicatorCache(
    val pill: IndicatorPillSpec,
    val bar: IndicatorBarSpec,
    val lotus: IndicatorLotusSpec,
)

private fun buildLotusPetal(length: Float, halfWidth: Float): Path =
    Path().apply {
        moveTo(0f, 0f)
        cubicTo(-halfWidth, -length * 0.28f, -halfWidth * 0.72f, -length * 0.74f, 0f, -length)
        cubicTo(halfWidth * 0.72f, -length * 0.74f, halfWidth, -length * 0.28f, 0f, 0f)
        close()
    }

private fun Density.buildShimmerBarSpec(
    width: Float,
    height: Float,
    padX: Float,
    padY: Float,
): IndicatorBarSpec {
    val barHeight = (height - padY * 2f).coerceAtLeast(2f)
    val barWidth = (width * 0.43f).coerceAtLeast(barHeight)
    val barTopLeft = Offset(padX, (height - barHeight) * 0.5f)
    val barSize = Size(barWidth, barHeight)
    val barCorner = CornerRadius(barHeight * 0.5f)
    val barClipPath =
        Path().apply {
            addRoundRect(
                RoundRect(
                    left = barTopLeft.x,
                    top = barTopLeft.y,
                    right = barTopLeft.x + barSize.width,
                    bottom = barTopLeft.y + barSize.height,
                    cornerRadius = barCorner,
                ),
            )
        }
    val shimmerWidth = barSize.width * 0.72f
    val barBrush =
        Brush.horizontalGradient(
            listOf(
                VacationIndicatorEmeraldDeep,
                VacationIndicatorEmerald,
                VacationIndicatorEmeraldDeep,
            ),
            startX = barTopLeft.x,
            endX = barTopLeft.x + barSize.width,
        )
    val shimmerBrush =
        Brush.horizontalGradient(
            0f to Color.Transparent,
            0.35f to VacationIndicatorEmeraldGleam.copy(alpha = 0.34f),
            0.50f to VacationIndicatorEmeraldGleam.copy(alpha = 0.72f),
            0.65f to VacationIndicatorEmeraldGleam.copy(alpha = 0.34f),
            1f to Color.Transparent,
            startX = 0f,
            endX = shimmerWidth,
        )
    return IndicatorBarSpec(
        topLeft = barTopLeft,
        size = barSize,
        corner = barCorner,
        clipPath = barClipPath,
        brush = barBrush,
        shimmerBrush = shimmerBrush,
        shimmerWidth = shimmerWidth,
    )
}

private fun Density.buildVacationIndicatorCache(
    width: Float,
    height: Float,
): VacationIndicatorCache {
    val borderWidth = 0.85.dp.toPx()
    val borderHalf = borderWidth * 0.5f
    val pillSize =
        Size((width - borderWidth).coerceAtLeast(1f), (height - borderWidth).coerceAtLeast(1f))
    val pill =
        IndicatorPillSpec(
            topLeft = Offset(borderHalf, borderHalf),
            size = pillSize,
            corner = CornerRadius(pillSize.height * 0.5f),
            border = Stroke(width = borderWidth, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    val padX = 2.0.dp.toPx()
    val padY = 2.4.dp.toPx()
    val bar = buildShimmerBarSpec(width, height, padX, padY)
    val lotusHeight = (height - padY * 1.9f).coerceAtLeast(4f)
    val lotus =
        IndicatorLotusSpec(
            base = Offset(width * 0.735f, height * 0.78f),
            baseOffset = lotusHeight * 0.04f,
            centerPetal =
                buildLotusPetal(length = lotusHeight * 0.90f, halfWidth = lotusHeight * 0.21f),
            innerPetal =
                buildLotusPetal(length = lotusHeight * 0.84f, halfWidth = lotusHeight * 0.19f),
            outerPetal =
                buildLotusPetal(length = lotusHeight * 0.72f, halfWidth = lotusHeight * 0.17f),
            petalGapStroke =
                Stroke(width = 0.45.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    return VacationIndicatorCache(pill = pill, bar = bar, lotus = lotus)
}

private fun DrawScope.drawVacationPetal(
    petal: Path,
    baseX: Float,
    baseY: Float,
    rotationDeg: Float,
    scale: Float,
    fill: Color,
    gapStroke: Stroke,
) {
    withTransform({
        translate(baseX, baseY)
        rotate(rotationDeg, Offset.Zero)
        scale(scale, scale, Offset.Zero)
    }) {
        drawPath(petal, VacationIndicatorPillBg, style = gapStroke)
        drawPath(petal, fill)
    }
}

private fun DrawScope.drawVacationPill(pill: IndicatorPillSpec) {
    drawRoundRect(
        color = VacationIndicatorPillBg,
        topLeft = pill.topLeft,
        size = pill.size,
        cornerRadius = pill.corner,
    )
    drawRoundRect(
        color = VacationIndicatorGold,
        topLeft = pill.topLeft,
        size = pill.size,
        cornerRadius = pill.corner,
        style = pill.border,
    )
}

private fun DrawScope.drawVacationBar(bar: IndicatorBarSpec, phase: Float) {
    drawRoundRect(
        brush = bar.brush,
        topLeft = bar.topLeft,
        size = bar.size,
        cornerRadius = bar.corner,
    )
    val travel = bar.size.width + bar.shimmerWidth
    val shimmerX = bar.topLeft.x - bar.shimmerWidth + ((phase + 0.42f) % 1f) * travel
    clipPath(bar.clipPath) {
        withTransform({ translate(left = shimmerX, top = bar.topLeft.y) }) {
            drawRect(
                brush = bar.shimmerBrush,
                topLeft = Offset.Zero,
                size = Size(bar.shimmerWidth, bar.size.height),
            )
        }
    }
}

private fun DrawScope.drawVacationLotus(lotus: IndicatorLotusSpec, phase: Float) {
    val wave = 0.5f + 0.5f * cos(phase * TWO_PI)
    val sway = sin(phase * TWO_PI)
    val outerDeg = 64f + sway * 4.5f
    val innerDeg = 32f + sway * 2.5f
    val outerFill = lerp(VacationIndicatorGoldRich, VacationIndicatorGold, 0.35f + 0.35f * wave)
    val innerFill = lerp(VacationIndicatorGold, VacationIndicatorGoldLight, 0.15f + 0.28f * wave)
    val centerFill = lerp(VacationIndicatorGold, VacationIndicatorGoldLight, 0.32f + 0.36f * wave)
    val centerScale = 0.94f + 0.08f * wave
    val bx = lotus.base.x
    val by = lotus.base.y
    val off = lotus.baseOffset

    drawVacationPetal(
        lotus.outerPetal,
        bx - off * 1.4f,
        by,
        -outerDeg,
        1f,
        outerFill,
        lotus.petalGapStroke,
    )
    drawVacationPetal(
        lotus.outerPetal,
        bx + off * 1.4f,
        by,
        outerDeg,
        1f,
        outerFill,
        lotus.petalGapStroke,
    )
    drawVacationPetal(
        lotus.innerPetal,
        bx - off * 0.7f,
        by,
        -innerDeg,
        1f,
        innerFill,
        lotus.petalGapStroke,
    )
    drawVacationPetal(
        lotus.innerPetal,
        bx + off * 0.7f,
        by,
        innerDeg,
        1f,
        innerFill,
        lotus.petalGapStroke,
    )
    drawVacationPetal(lotus.centerPetal, bx, by, 0f, centerScale, centerFill, lotus.petalGapStroke)
}

private fun DrawScope.drawVacationIndicator(cache: VacationIndicatorCache, phase: Float) {
    drawVacationPill(cache.pill)
    drawVacationBar(cache.bar, phase)
    drawVacationLotus(cache.lotus, phase)
}

/**
 * Vacation busy indicator: an alabaster antique-gold-outlined capsule pairing a deep
 * peacock-emerald shimmer bar with a blooming antique-gold & creamy-ivory lotus blossom. [phase]
 * runs `0f..1f` and is read only during draw so animation frames never trigger recomposition.
 */
@Composable
internal fun VacationWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = 38.dp, height = 13.dp).drawWithCache {
            val cache = buildVacationIndicatorCache(size.width, size.height)
            onDrawBehind { drawVacationIndicator(cache, phase()) }
        },
    )
}
