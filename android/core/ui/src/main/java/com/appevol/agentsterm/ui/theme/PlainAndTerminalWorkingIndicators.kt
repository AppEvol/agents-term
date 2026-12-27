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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * Theme-specific working indicators for the plain themes (Midnight and Daylight) and the 90s
 * Hacking phosphor terminal theme. Each indicator reads [phase] exclusively inside `onDrawBehind`
 * and caches all geometry, strokes, corner radii, and brushes inside `drawWithCache` so animation
 * frames incur neither recomposition nor per-frame allocations.
 */

private const val TWO_PI = (2.0 * PI).toFloat()

private const val MIDNIGHT_ORB_COUNT = 3
private const val MIDNIGHT_ORB_PHASE_STEP = 1f / MIDNIGHT_ORB_COUNT
private const val MIDNIGHT_SPECULAR_THRESHOLD = 0.5f

private const val DAYLIGHT_PHASE_OFFSET = 0.18f

private const val HACKING_CELL_COUNT = 6
private const val HACKING_INITIAL_HEAD_INDEX = 3f
private const val HACKING_BLOOM_TRAIL = 3.5f

/**
 * Midnight's working indicator: three sleek glowing orbs linked by a slender horizontal bridge. A
 * smooth sinusoidal wave travels across the orbs as [phase] advances from 0 to 1; at phase 0 the
 * center orb sits at its luminous peak, flanked by two softer orbs.
 */
@Composable
internal fun MidnightWorkingIndicator(
    phase: () -> Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = 30.dp, height = 12.dp).drawWithCache {
            val centerX = size.width * 0.5f
            val centerY = size.height * 0.5f
            val spacing = 9.dp.toPx()
            val bridgeStart = Offset(centerX - spacing, centerY)
            val bridgeEnd = Offset(centerX + spacing, centerY)
            val bridgeWidth = 1.2.dp.toPx()
            val bridgeColor = color.copy(alpha = 0.22f)
            val minCoreRadius = 1.55.dp.toPx()
            val maxCoreRadius = 2.65.dp.toPx()
            val coreRadiusSpan = maxCoreRadius - minCoreRadius

            onDrawBehind {
                drawLine(
                    color = bridgeColor,
                    start = bridgeStart,
                    end = bridgeEnd,
                    strokeWidth = bridgeWidth,
                    cap = StrokeCap.Round,
                )
                val currentPhase = phase()
                for (index in 0 until MIDNIGHT_ORB_COUNT) {
                    val slot = index - 1
                    val angle = TWO_PI * (currentPhase - slot * MIDNIGHT_ORB_PHASE_STEP)
                    val wave = 0.5f * (1f + cos(angle))
                    val orbX = centerX + slot * spacing
                    val orbCenter = Offset(orbX, centerY)
                    val coreRadius = minCoreRadius + coreRadiusSpan * wave

                    drawCircle(
                        color = color.copy(alpha = 0.04f + 0.14f * wave),
                        radius = coreRadius * 1.95f,
                        center = orbCenter,
                    )
                    drawCircle(
                        color = color.copy(alpha = 0.10f + 0.24f * wave),
                        radius = coreRadius * 1.42f,
                        center = orbCenter,
                    )
                    drawCircle(
                        color = color.copy(alpha = 0.45f + 0.55f * wave),
                        radius = coreRadius,
                        center = orbCenter,
                    )
                    if (wave > MIDNIGHT_SPECULAR_THRESHOLD) {
                        val strength =
                            (wave - MIDNIGHT_SPECULAR_THRESHOLD) /
                                (1f - MIDNIGHT_SPECULAR_THRESHOLD)
                        val glintOffset = coreRadius * 0.28f
                        drawCircle(
                            color = Color.White.copy(alpha = 0.85f * strength),
                            radius = coreRadius * 0.34f,
                            center = Offset(orbX - glintOffset, centerY - glintOffset),
                        )
                    }
                }
            }
        },
    )
}

/**
 * Daylight's working indicator: a minimal sliding capsule inside a cool blue-grey pill track. The
 * capsule glides back and forth with cosine easing and subtle elastic mid-travel stretch; at phase
 * 0 it rests cleanly off-center-left inside the track.
 */
@Composable
internal fun DaylightWorkingIndicator(
    phase: () -> Float,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Spacer(
        modifier.size(width = 34.dp, height = 10.dp).drawWithCache {
            val borderWidth = 1.dp.toPx()
            val halfBorder = borderWidth * 0.5f
            val trackCornerRadius = CornerRadius(size.height * 0.5f, size.height * 0.5f)
            val borderTopLeft = Offset(halfBorder, halfBorder)
            val borderSize =
                Size(
                    (size.width - borderWidth).coerceAtLeast(0f),
                    (size.height - borderWidth).coerceAtLeast(0f),
                )
            val borderCornerRadius =
                CornerRadius(borderSize.height * 0.5f, borderSize.height * 0.5f)
            val borderStroke = Stroke(width = borderWidth)

            val inset = 2.dp.toPx()
            val capsuleHeight = (size.height - 2f * inset).coerceAtLeast(0f)
            val capsuleCornerRadius = CornerRadius(capsuleHeight * 0.5f, capsuleHeight * 0.5f)
            val innerWidth = (size.width - 2f * inset).coerceAtLeast(0f)
            val baseCapsuleWidth = 10.dp.toPx().coerceAtMost(innerWidth)
            val maxStretch =
                3.5.dp.toPx().coerceAtMost((innerWidth - baseCapsuleWidth).coerceAtLeast(0f))
            val capsuleBrush =
                Brush.verticalGradient(
                    colors = listOf(lerp(color, Color.White, 0.16f), color),
                    startY = inset,
                    endY = inset + capsuleHeight,
                )
            val highlightColor = Color.White.copy(alpha = 0.45f)
            val highlightStrokeWidth = 1.dp.toPx()
            val highlightY = inset + highlightStrokeWidth * 0.9f
            val highlightCapInset = capsuleHeight * 0.5f

            onDrawBehind {
                drawRoundRect(
                    color = LightSurfaceContainerHigh,
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = trackCornerRadius,
                )
                drawRoundRect(
                    color = DaylightHeaderEdge,
                    topLeft = borderTopLeft,
                    size = borderSize,
                    cornerRadius = borderCornerRadius,
                    style = borderStroke,
                )

                val angle = TWO_PI * (phase() + DAYLIGHT_PHASE_OFFSET)
                val sinAngle = sin(angle)
                val travelFraction = 0.5f * (1f - cos(angle))
                val capsuleWidth = baseCapsuleWidth + maxStretch * sinAngle * sinAngle
                val travelSpan = (innerWidth - capsuleWidth).coerceAtLeast(0f)
                val capsuleLeft = inset + travelSpan * travelFraction

                drawRoundRect(
                    brush = capsuleBrush,
                    topLeft = Offset(capsuleLeft, inset),
                    size = Size(capsuleWidth, capsuleHeight),
                    cornerRadius = capsuleCornerRadius,
                )
                if (capsuleWidth > capsuleHeight) {
                    drawLine(
                        color = highlightColor,
                        start = Offset(capsuleLeft + highlightCapInset, highlightY),
                        end = Offset(capsuleLeft + capsuleWidth - highlightCapInset, highlightY),
                        strokeWidth = highlightStrokeWidth,
                        cap = StrokeCap.Round,
                    )
                }
            }
        },
    )
}

/**
 * 90s Hacking's working indicator: a CRT green-phosphor segmented cursor bar with six discrete
 * pixel cells. A white-hot leading block sweeps across the housing leaving a decaying phosphor
 * trail and soft green bloom; at phase 0 the fourth cell (index 3) leads with cells 1-2 trailing.
 */
@Composable
internal fun Hacking90sWorkingIndicator(phase: () -> Float, modifier: Modifier = Modifier) {
    Spacer(
        modifier.size(width = 40.dp, height = 11.dp).drawWithCache {
            val borderWidth = 1.dp.toPx()
            val halfBorder = borderWidth * 0.5f
            val housingCornerPx = 2.dp.toPx()
            val housingCornerRadius = CornerRadius(housingCornerPx, housingCornerPx)
            val borderTopLeft = Offset(halfBorder, halfBorder)
            val borderSize =
                Size(
                    (size.width - borderWidth).coerceAtLeast(0f),
                    (size.height - borderWidth).coerceAtLeast(0f),
                )
            val borderCornerPx = (housingCornerPx - halfBorder).coerceAtLeast(0f)
            val borderCornerRadius = CornerRadius(borderCornerPx, borderCornerPx)
            val borderStroke = Stroke(width = borderWidth)

            val padX = 2.5.dp.toPx()
            val padY = 2.5.dp.toPx()
            val cellGap = 1.5.dp.toPx()
            val innerWidth = (size.width - 2f * padX).coerceAtLeast(0f)
            val cellWidth =
                ((innerWidth - (HACKING_CELL_COUNT - 1) * cellGap) / HACKING_CELL_COUNT)
                    .coerceAtLeast(0f)
            val cellHeight = (size.height - 2f * padY).coerceAtLeast(0f)
            val cellSize = Size(cellWidth, cellHeight)
            val cellCornerRadius = CornerRadius(0.75.dp.toPx(), 0.75.dp.toPx())
            val cellStride = cellWidth + cellGap

            val bloomPad = 1.25.dp.toPx()
            val bloomSize = Size(cellWidth + 2f * bloomPad, cellHeight + 2f * bloomPad)
            val bloomCornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())

            onDrawBehind {
                drawRoundRect(
                    color = Hacking90sBackground,
                    topLeft = Offset.Zero,
                    size = size,
                    cornerRadius = housingCornerRadius,
                )

                val headPos =
                    (normalizePhase(phase()) * HACKING_CELL_COUNT + HACKING_INITIAL_HEAD_INDEX) %
                        HACKING_CELL_COUNT

                for (index in 0 until HACKING_CELL_COUNT) {
                    val distance = cyclicDistanceBehind(headPos, index, HACKING_CELL_COUNT)
                    if (distance < HACKING_BLOOM_TRAIL) {
                        val strength = 1f - distance / HACKING_BLOOM_TRAIL
                        val cellLeft = padX + index * cellStride
                        drawRoundRect(
                            color = Hacking90sGreen.copy(alpha = 0.30f * strength),
                            topLeft = Offset(cellLeft - bloomPad, padY - bloomPad),
                            size = bloomSize,
                            cornerRadius = bloomCornerRadius,
                        )
                    }
                }

                for (index in 0 until HACKING_CELL_COUNT) {
                    val distance = cyclicDistanceBehind(headPos, index, HACKING_CELL_COUNT)
                    val cellLeft = padX + index * cellStride
                    drawRoundRect(
                        color = phosphorCellColor(distance),
                        topLeft = Offset(cellLeft, padY),
                        size = cellSize,
                        cornerRadius = cellCornerRadius,
                    )
                }

                drawRoundRect(
                    color = Hacking90sOutline,
                    topLeft = borderTopLeft,
                    size = borderSize,
                    cornerRadius = borderCornerRadius,
                    style = borderStroke,
                )
            }
        },
    )
}

private fun normalizePhase(raw: Float): Float {
    val wrapped = raw % 1f
    return if (wrapped < 0f) wrapped + 1f else wrapped
}

private fun cyclicDistanceBehind(headPos: Float, cellIndex: Int, cellCount: Int): Float {
    val delta = headPos - cellIndex
    return if (delta < 0f) delta + cellCount else delta
}

private fun phosphorCellColor(distance: Float): Color =
    when {
        distance < 1f -> lerp(Hacking90sGlint, Hacking90sGreenLight, distance)
        distance < 2f -> lerp(Hacking90sGreenLight, Hacking90sGreen, distance - 1f)
        distance < 3f -> lerp(Hacking90sGreen, Hacking90sGreenDeep, distance - 2f)
        distance < 4f -> lerp(Hacking90sGreenDeep, Hacking90sGreenContainerDim, distance - 3f)
        else -> Hacking90sGreenContainerDim
    }
