package com.appevol.agentsterm.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Christmas theme's winter night: quiet snowfall and subtle evergreen glows behind screens,
 * draped fairy lights on title bars, and a snowy pine-and-tree night scene on the Connect hero.
 * Everything is drawn in code from fixed seeds so it looks crisp at every density and stays
 * deterministic in golden tests.
 */

private const val SNOW_SEED = 1225
private const val HERO_SNOW_SEED = 2025
private const val SNOW_CELL_DP = 62f
private const val CRYSTAL_CHANCE = 0.22f
private val SnowFieldHeight = 1000.dp

private const val HERO_FPS = 30f
private const val HERO_FLAKE_COUNT = 38
private const val HERO_STAR_COUNT = 16
private const val GARLAND_SWAG_DP = 88f
private const val BULBS_PER_SWAG = 3

private class SnowFlake(
    val x: Float,
    val y: Float,
    val radius: Float,
    val alpha: Float,
    val crystal: Boolean,
    val rotation: Float,
)

private class HeroFlake(
    val xFraction: Float,
    val yFraction: Float,
    val radiusDp: Float,
    val alpha: Float,
    val speed: Float,
    val swayAmplitudeDp: Float,
    val swayPhase: Float,
    val crystal: Boolean,
)

private class GarlandBulb(val anchor: Offset, val position: Offset, val color: Color)

/** Draws a delicate 6-pointed snowflake crystal centered at [center]. */
private fun DrawScope.drawSnowCrystal(
    center: Offset,
    radius: Float,
    color: Color,
    rotation: Float,
    strokeWidth: Float,
) {
    for (arm in 0 until 3) {
        val angle = rotation + arm * (PI / 3.0).toFloat()
        val dx = cos(angle) * radius
        val dy = sin(angle) * radius
        drawLine(
            color = color,
            start = Offset(center.x - dx, center.y - dy),
            end = Offset(center.x + dx, center.y + dy),
            strokeWidth = strokeWidth,
            cap = StrokeCap.Round,
        )
        if (radius >= 4.5f) {
            drawCrystalBranches(center, radius, angle, color, strokeWidth * 0.85f)
        }
    }
}

private fun DrawScope.drawCrystalBranches(
    center: Offset,
    radius: Float,
    angle: Float,
    color: Color,
    strokeWidth: Float,
) {
    val branchStart = radius * 0.56f
    val branchLen = radius * 0.34f
    val branchAngle = 0.58f
    for (sign in listOf(-1f, 1f)) {
        val stem =
            Offset(
                center.x + cos(angle) * branchStart * sign,
                center.y + sin(angle) * branchStart * sign,
            )
        val baseAngle = if (sign > 0f) angle else angle + PI.toFloat()
        for (side in listOf(-branchAngle, branchAngle)) {
            val tip =
                Offset(
                    stem.x + cos(baseAngle + side) * branchLen,
                    stem.y + sin(baseAngle + side) * branchLen,
                )
            drawLine(
                color = color,
                start = stem,
                end = tip,
                strokeWidth = strokeWidth,
                cap = StrokeCap.Round,
            )
        }
    }
}

/**
 * [background] under subtle winter lights and a quiet, still field of snowflakes. Placed over a
 * fixed height so opening the keyboard does not shift the flakes.
 */
internal fun Modifier.snowfallBackdrop(background: Color, texture: SnowfallTexture): Modifier =
    drawWithCache {
        val w = size.width
        val fieldHeight = SnowFieldHeight.toPx()
        val cell = SNOW_CELL_DP.dp.toPx()
        val random = Random(SNOW_SEED)
        val flakes = mutableListOf<SnowFlake>()
        val cols = (w / cell).toInt() + 1
        val rows = (fieldHeight / cell).toInt() + 1
        for (row in 0 until rows) {
            for (col in 0 until cols) {
                val x = (col + 0.15f + random.nextFloat() * 0.7f) * cell
                val y = (row + 0.15f + random.nextFloat() * 0.7f) * cell
                val isCrystal = random.nextFloat() < CRYSTAL_CHANCE
                val radius =
                    if (isCrystal) (2.8f + random.nextFloat() * 1.9f).dp.toPx()
                    else (0.85f + random.nextFloat() * 1.2f).dp.toPx()
                val alpha =
                    if (isCrystal) 0.08f + random.nextFloat() * 0.07f
                    else 0.06f + random.nextFloat() * 0.09f
                val rotation = random.nextFloat() * (PI / 3.0).toFloat()
                flakes += SnowFlake(x, y, radius, alpha, isCrystal, rotation)
            }
        }
        val warmCenter = Offset(w * 0.94f, w * 0.16f)
        val warmRadius = (w * 0.65f).coerceAtLeast(1f)
        val warmBrush =
            Brush.radialGradient(
                listOf(texture.warmGlow.copy(alpha = 0.065f), Color.Transparent),
                center = warmCenter,
                radius = warmRadius,
            )
        val coolCenter = Offset(w * 0.06f, w * 0.92f)
        val coolRadius = (w * 0.78f).coerceAtLeast(1f)
        val coolBrush =
            Brush.radialGradient(
                listOf(texture.coolGlow.copy(alpha = 0.14f), Color.Transparent),
                center = coolCenter,
                radius = coolRadius,
            )
        val crystalStroke = 0.8.dp.toPx()
        onDrawBehind {
            drawRect(background)
            clipRect {
                drawCircle(warmBrush, warmRadius, warmCenter)
                drawCircle(coolBrush, coolRadius, coolCenter)
                for (flake in flakes) {
                    if (flake.y > size.height + flake.radius) continue
                    val tint = texture.snow.copy(alpha = flake.alpha)
                    if (flake.crystal) {
                        drawSnowCrystal(
                            center = Offset(flake.x, flake.y),
                            radius = flake.radius,
                            color = tint,
                            rotation = flake.rotation,
                            strokeWidth = crystalStroke,
                        )
                    } else {
                        drawCircle(tint, flake.radius, Offset(flake.x, flake.y))
                    }
                }
            }
        }
    }

private class GarlandWireSpec(
    val horizontalInsetDp: Float,
    val minSwags: Int,
    val topYDp: Float,
    val sagYDp: Float,
    val dropDp: Float,
    val wireWidthDp: Float,
    val capWidthDp: Float,
)

private class GarlandBulbSpec(
    val glowRadiusDp: Float,
    val bulbRadiusDp: Float,
    val glowAlpha: Float,
    val bulbAlpha: Float,
)

private class GarlandStyle(val wire: GarlandWireSpec, val bulb: GarlandBulbSpec)

private val FullGarlandStyle =
    GarlandStyle(
        wire =
            GarlandWireSpec(
                horizontalInsetDp = 0f,
                minSwags = 3,
                topYDp = 1f,
                sagYDp = 6.8f,
                dropDp = 1.8f,
                wireWidthDp = 1.05f,
                capWidthDp = 1.4f,
            ),
        bulb =
            GarlandBulbSpec(
                glowRadiusDp = 5.2f,
                bulbRadiusDp = 1.75f,
                glowAlpha = 0.20f,
                bulbAlpha = 0.94f,
            ),
    )

private val SubtleGarlandStyle =
    GarlandStyle(
        wire =
            GarlandWireSpec(
                horizontalInsetDp = 12f,
                minSwags = 2,
                topYDp = 0.8f,
                sagYDp = 4.2f,
                dropDp = 1.4f,
                wireWidthDp = 0.85f,
                capWidthDp = 1.1f,
            ),
        bulb =
            GarlandBulbSpec(
                glowRadiusDp = 3.8f,
                bulbRadiusDp = 1.35f,
                glowAlpha = 0.14f,
                bulbAlpha = 0.78f,
            ),
    )

private class GarlandLayout(val wirePath: Path, val bulbs: List<GarlandBulb>)

private fun buildGarlandLayout(
    width: Float,
    inset: Float,
    swagWidth: Float,
    minSwags: Int,
    topY: Float,
    sagY: Float,
    drop: Float,
    colors: List<Color>,
): GarlandLayout {
    val span = (width - inset * 2f).coerceAtLeast(1f)
    val swags = (span / swagWidth).toInt().coerceAtLeast(minSwags)
    val step = span / swags
    val wirePath = Path().apply { moveTo(inset, topY) }
    val bulbs = mutableListOf<GarlandBulb>()
    var bulbIndex = 0
    for (i in 0 until swags) {
        val startX = inset + i * step
        wirePath.quadraticTo(startX + step * 0.5f, topY + sagY, startX + step, topY)
        for (b in 1..BULBS_PER_SWAG) {
            val t = b.toFloat() / (BULBS_PER_SWAG + 1)
            val x = startX + step * t
            val wireY = topY + 2f * t * (1f - t) * sagY
            val color = colors[bulbIndex % colors.size]
            bulbs += GarlandBulb(Offset(x, wireY), Offset(x, wireY + drop), color)
            bulbIndex++
        }
    }
    return GarlandLayout(wirePath, bulbs)
}

/**
 * Draped fairy lights along the top edge of a bar, with a thin warm accent edge at the bottom when
 * not [GarlandTrim.subtle].
 */
internal fun Modifier.garlandBar(trim: GarlandTrim): Modifier = drawWithCache {
    val spec = if (trim.subtle) SubtleGarlandStyle else FullGarlandStyle
    val wire = spec.wire
    val bulbSpec = spec.bulb
    val layout =
        buildGarlandLayout(
            width = size.width,
            inset = wire.horizontalInsetDp.dp.toPx(),
            swagWidth = GARLAND_SWAG_DP.dp.toPx(),
            minSwags = wire.minSwags,
            topY = wire.topYDp.dp.toPx(),
            sagY = wire.sagYDp.dp.toPx(),
            drop = wire.dropDp.dp.toPx(),
            colors = trim.bulbs,
        )
    val wireStroke = Stroke(wire.wireWidthDp.dp.toPx(), cap = StrokeCap.Round)
    val capWidth = wire.capWidthDp.dp.toPx()
    val glowRadius = bulbSpec.glowRadiusDp.dp.toPx()
    val bulbRadius = bulbSpec.bulbRadiusDp.dp.toPx()
    val glintRadius = bulbRadius * 0.36f
    val edgeHeight = 1.dp.toPx()
    onDrawBehind {
        clipRect {
            drawPath(layout.wirePath, trim.wire, style = wireStroke)
            for (bulb in layout.bulbs) {
                drawLine(
                    trim.wire,
                    bulb.anchor,
                    bulb.position,
                    strokeWidth = capWidth,
                    cap = StrokeCap.Round,
                )
                drawCircle(bulb.color.copy(alpha = bulbSpec.glowAlpha), glowRadius, bulb.position)
                drawCircle(bulb.color.copy(alpha = bulbSpec.bulbAlpha), bulbRadius, bulb.position)
                drawCircle(
                    color = Color.White.copy(alpha = 0.78f),
                    radius = glintRadius,
                    center = bulb.position - Offset(bulbRadius * 0.28f, bulbRadius * 0.28f),
                )
            }
            if (!trim.subtle) {
                val y = size.height - edgeHeight / 2f
                drawLine(
                    trim.accentEdge,
                    Offset(0f, y),
                    Offset(size.width, y),
                    strokeWidth = edgeHeight,
                )
            }
        }
    }
}

/** Draws a 4-point Bethlehem/North Star with a soft golden halo. */
private fun DrawScope.drawNorthStar(center: Offset, radius: Float, color: Color) {
    drawCircle(
        brush =
            Brush.radialGradient(
                listOf(color.copy(alpha = 0.32f), Color.Transparent),
                center = center,
                radius = radius * 2.5f,
            ),
        radius = radius * 2.5f,
        center = center,
    )
    val inner = radius * 0.22f
    val path =
        Path().apply {
            moveTo(center.x, center.y - radius)
            lineTo(center.x + inner, center.y - inner)
            lineTo(center.x + radius * 0.88f, center.y)
            lineTo(center.x + inner, center.y + inner)
            lineTo(center.x, center.y + radius)
            lineTo(center.x - inner, center.y + inner)
            lineTo(center.x - radius * 0.88f, center.y)
            lineTo(center.x - inner, center.y - inner)
            close()
        }
    drawPath(path, color)
    drawCircle(Color.White.copy(alpha = 0.9f), inner * 0.65f, center)
}

/** Draws a silhouette evergreen tree of three stacked bough triangles. */
private fun DrawScope.drawPineTree(
    baseCenterX: Float,
    baseY: Float,
    height: Float,
    width: Float,
    color: Color,
    snowColor: Color? = null,
) {
    val tiers = listOf(Triple(0f, 0.45f, 0.54f), Triple(0.28f, 0.74f, 0.77f), Triple(0.56f, 1f, 1f))
    for ((topFrac, bottomFrac, widthFrac) in tiers) {
        val topY = baseY - height * (1f - topFrac)
        val botY = baseY - height * (1f - bottomFrac)
        val halfW = width * 0.5f * widthFrac
        val path =
            Path().apply {
                moveTo(baseCenterX, topY)
                lineTo(baseCenterX + halfW, botY)
                lineTo(baseCenterX - halfW, botY)
                close()
            }
        drawPath(path, color)
        if (snowColor != null) {
            val snowPath =
                Path().apply {
                    moveTo(baseCenterX, topY)
                    lineTo(baseCenterX + halfW * 0.36f, topY + (botY - topY) * 0.34f)
                    lineTo(baseCenterX, topY + (botY - topY) * 0.24f)
                    lineTo(baseCenterX - halfW * 0.36f, topY + (botY - topY) * 0.34f)
                    close()
                }
            drawPath(snowPath, snowColor)
        }
    }
}

/** Draws a decorated Christmas tree with snow-dusted tips, tinsel swags, ornaments, and topper. */
private fun DrawScope.drawDecoratedTree(
    baseCenterX: Float,
    baseY: Float,
    height: Float,
    width: Float,
) {
    val trunkW = width * 0.14f
    val trunkH = height * 0.11f
    drawRect(
        color = ChristmasTreeTrunk,
        topLeft = Offset(baseCenterX - trunkW / 2f, baseY - trunkH),
        size = Size(trunkW, trunkH),
    )
    drawPineTree(
        baseCenterX = baseCenterX,
        baseY = baseY - trunkH * 0.55f,
        height = height * 0.92f,
        width = width,
        color = ChristmasTreeLight,
        snowColor = ChristmasSnow.copy(alpha = 0.20f),
    )
    // Delicate golden tinsel swags curving across the bough tiers
    val tinselStroke = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round)
    val tinselColor = ChristmasGold.copy(alpha = 0.42f)
    for ((yFrac, spanFrac) in listOf(0.66f to 0.20f, 0.44f to 0.31f, 0.23f to 0.41f)) {
        val y = baseY - height * yFrac
        val span = width * spanFrac
        val swag =
            Path().apply {
                moveTo(baseCenterX - span, y - height * 0.03f)
                quadraticTo(
                    baseCenterX,
                    y + height * 0.055f,
                    baseCenterX + span,
                    y - height * 0.01f,
                )
            }
        drawPath(swag, tinselColor, style = tinselStroke)
    }
    // Delicate glowing ornaments tucked across the tiers
    val ornaments =
        listOf(
            Triple(-0.08f, 0.69f, ChristmasBulbRed),
            Triple(0.10f, 0.63f, ChristmasBulbGold),
            Triple(-0.18f, 0.47f, ChristmasBulbGold),
            Triple(0.02f, 0.43f, ChristmasBulbIce),
            Triple(0.19f, 0.40f, ChristmasBulbRed),
            Triple(-0.24f, 0.25f, ChristmasBulbRed),
            Triple(-0.03f, 0.22f, ChristmasBulbGold),
            Triple(0.16f, 0.26f, ChristmasBulbGreen),
            Triple(0.28f, 0.18f, ChristmasBulbGold),
        )
    val orbR = (width * 0.031f).coerceAtLeast(1.7.dp.toPx())
    for ((dxFrac, hFrac, color) in ornaments) {
        val pos = Offset(baseCenterX + width * dxFrac, baseY - height * hFrac)
        drawCircle(color.copy(alpha = 0.26f), orbR * 2.2f, pos)
        drawCircle(color, orbR, pos)
        drawCircle(
            Color.White.copy(alpha = 0.7f),
            orbR * 0.34f,
            pos - Offset(orbR * 0.28f, orbR * 0.28f),
        )
    }
    val tip = Offset(baseCenterX, baseY - height * 0.97f)
    drawNorthStar(tip, radius = (width * 0.12f).coerceAtLeast(5.5.dp.toPx()), color = ChristmasGold)
}

/**
 * Festive winter night scene for the Connect hero card: evergreen pines, snowy hills, a decorated
 * Christmas tree with a glowing golden star, and gently drifting snowfall. Only the draw phase
 * reads the frame clock, so it never recomposes, and holds still when system animations are off.
 */
@Composable
internal fun ChristmasHeroScene(texture: SnowfallTexture, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val animate = remember {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) != 0f
    }
    val step = remember { mutableLongStateOf(0L) }
    if (animate) {
        LaunchedEffect(Unit) {
            val start = withInfiniteAnimationFrameNanos { it }
            while (true) {
                withInfiniteAnimationFrameNanos { now ->
                    step.longValue = ((now - start) * HERO_FPS / 1e9).toLong()
                }
            }
        }
    }
    Spacer(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val sky =
                Brush.verticalGradient(
                    listOf(ChristmasSkyTop, ChristmasSkyMid, ChristmasNight),
                    startY = 0f,
                    endY = h,
                )
            val random = Random(HERO_SNOW_SEED)
            val stars =
                List(HERO_STAR_COUNT) {
                    Triple(
                        Offset(
                            w * (0.34f + random.nextFloat() * 0.64f),
                            h * (0.06f + random.nextFloat() * 0.46f),
                        ),
                        (0.7f + random.nextFloat() * 1.1f).dp.toPx(),
                        0.28f + random.nextFloat() * 0.45f,
                    )
                }
            val flakes =
                List(HERO_FLAKE_COUNT) {
                    HeroFlake(
                        xFraction = random.nextFloat(),
                        yFraction = random.nextFloat(),
                        radiusDp = 0.9f + random.nextFloat() * 1.9f,
                        alpha = 0.22f + random.nextFloat() * 0.48f,
                        speed = 0.045f + random.nextFloat() * 0.075f,
                        swayAmplitudeDp = 3f + random.nextFloat() * 7f,
                        swayPhase = random.nextFloat() * (2 * PI).toFloat(),
                        crystal = random.nextFloat() < 0.16f,
                    )
                }
            val backHill =
                Path().apply {
                    moveTo(0f, h * 0.88f)
                    quadraticTo(w * 0.50f, h * 0.68f, w, h * 0.78f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val frontHill =
                Path().apply {
                    moveTo(w * 0.24f, h)
                    quadraticTo(w * 0.72f, h * 0.74f, w, h * 0.86f)
                    lineTo(w, h)
                    close()
                }
            val frontHillRim =
                Path().apply {
                    moveTo(w * 0.24f, h)
                    quadraticTo(w * 0.72f, h * 0.74f, w, h * 0.86f)
                }
            val rimStroke = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round)
            val crystalStroke = 0.85.dp.toPx()
            onDrawBehind {
                val time = step.longValue / HERO_FPS
                drawRect(sky)
                for ((pos, radius, alpha) in stars) {
                    drawCircle(ChristmasSnow.copy(alpha = alpha), radius, pos)
                }
                drawNorthStar(Offset(w * 0.66f, h * 0.20f), 8.5.dp.toPx(), ChristmasGold)
                drawPath(backHill, ChristmasHillBack)
                drawPineTree(w * 0.68f, h * 0.85f, h * 0.36f, w * 0.13f, ChristmasTreeDark)
                drawPineTree(w * 0.95f, h * 0.87f, h * 0.44f, w * 0.16f, ChristmasTreeMid)
                drawPath(frontHill, ChristmasHillFront)
                drawPath(frontHillRim, ChristmasSnow.copy(alpha = 0.14f), style = rimStroke)
                drawDecoratedTree(
                    baseCenterX = w * 0.83f,
                    baseY = h * 0.92f,
                    height = h * 0.60f,
                    width = w * 0.21f,
                )
                for (flake in flakes) {
                    val yFrac = (flake.yFraction + time * flake.speed) % 1f
                    val sway =
                        sin((time * 1.4f + flake.swayPhase).toDouble()).toFloat() *
                            flake.swayAmplitudeDp.dp.toPx()
                    val pos = Offset((flake.xFraction * w + sway + w) % w, yFrac * h)
                    val radius = flake.radiusDp.dp.toPx()
                    val tint = texture.snow.copy(alpha = flake.alpha)
                    if (flake.crystal) {
                        drawSnowCrystal(pos, radius * 1.5f, tint, flake.swayPhase, crystalStroke)
                    } else {
                        drawCircle(tint, radius, pos)
                    }
                }
            }
        },
    )
}
