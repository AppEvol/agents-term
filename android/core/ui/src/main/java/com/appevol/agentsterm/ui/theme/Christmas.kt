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
import androidx.compose.ui.unit.Density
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

private class GarlandBulb(
    val anchor: Offset,
    val position: Offset,
    val glowColor: Color,
    val bulbColor: Color,
    val glintCenter: Offset,
)

/** Draws a delicate 6-pointed snowflake crystal centered at [center]. */
private fun DrawScope.drawSnowCrystal(
    center: Offset,
    radius: Float,
    color: Color,
    rotation: Float,
    strokeWidth: Float,
) {
    val drawBranches = radius >= 4.5f
    val branchStroke = strokeWidth * 0.85f
    drawCrystalArm(center, radius, rotation, color, strokeWidth, drawBranches, branchStroke)
    drawCrystalArm(
        center,
        radius,
        rotation + (PI / 3.0).toFloat(),
        color,
        strokeWidth,
        drawBranches,
        branchStroke,
    )
    drawCrystalArm(
        center,
        radius,
        rotation + (2.0 * PI / 3.0).toFloat(),
        color,
        strokeWidth,
        drawBranches,
        branchStroke,
    )
}

private fun DrawScope.drawCrystalArm(
    center: Offset,
    radius: Float,
    angle: Float,
    color: Color,
    strokeWidth: Float,
    drawBranches: Boolean,
    branchStroke: Float,
) {
    val cosA = cos(angle)
    val sinA = sin(angle)
    val dx = cosA * radius
    val dy = sinA * radius
    drawLine(
        color = color,
        start = Offset(center.x - dx, center.y - dy),
        end = Offset(center.x + dx, center.y + dy),
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round,
    )
    if (drawBranches) {
        val branchStart = radius * 0.56f
        val branchLen = radius * 0.34f
        drawCrystalBranchPair(
            center,
            cosA,
            sinA,
            angle,
            branchStart,
            branchLen,
            color,
            branchStroke,
        )
        drawCrystalBranchPair(
            center,
            -cosA,
            -sinA,
            angle + PI.toFloat(),
            branchStart,
            branchLen,
            color,
            branchStroke,
        )
    }
}

private const val CRYSTAL_BRANCH_ANGLE = 0.58f

private fun DrawScope.drawCrystalBranchPair(
    center: Offset,
    cosDir: Float,
    sinDir: Float,
    baseAngle: Float,
    branchStart: Float,
    branchLen: Float,
    color: Color,
    strokeWidth: Float,
) {
    val stem = Offset(center.x + cosDir * branchStart, center.y + sinDir * branchStart)
    val tipLeft =
        Offset(
            stem.x + cos(baseAngle - CRYSTAL_BRANCH_ANGLE) * branchLen,
            stem.y + sin(baseAngle - CRYSTAL_BRANCH_ANGLE) * branchLen,
        )
    val tipRight =
        Offset(
            stem.x + cos(baseAngle + CRYSTAL_BRANCH_ANGLE) * branchLen,
            stem.y + sin(baseAngle + CRYSTAL_BRANCH_ANGLE) * branchLen,
        )
    drawLine(
        color = color,
        start = stem,
        end = tipLeft,
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round,
    )
    drawLine(
        color = color,
        start = stem,
        end = tipRight,
        strokeWidth = strokeWidth,
        cap = StrokeCap.Round,
    )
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
                topYDp = 2.4f,
                sagYDp = 6.2f,
                dropDp = 1.7f,
                wireWidthDp = 1.05f,
                capWidthDp = 1.4f,
            ),
        bulb =
            GarlandBulbSpec(
                glowRadiusDp = 4.6f,
                bulbRadiusDp = 1.75f,
                glowAlpha = 0.18f,
                bulbAlpha = 0.94f,
            ),
    )

private val SubtleGarlandStyle =
    GarlandStyle(
        wire =
            GarlandWireSpec(
                horizontalInsetDp = 12f,
                minSwags = 2,
                topYDp = 1.4f,
                sagYDp = 4.2f,
                dropDp = 1.4f,
                wireWidthDp = 0.85f,
                capWidthDp = 1.1f,
            ),
        bulb =
            GarlandBulbSpec(
                glowRadiusDp = 3.2f,
                bulbRadiusDp = 1.35f,
                glowAlpha = 0.14f,
                bulbAlpha = 0.78f,
            ),
    )

private class GarlandLayout(val wirePath: Path, val bulbs: List<GarlandBulb>)

private fun Density.buildGarlandLayout(
    width: Float,
    spec: GarlandStyle,
    colors: List<Color>,
): GarlandLayout {
    val wire = spec.wire
    val bulbSpec = spec.bulb
    val inset = wire.horizontalInsetDp.dp.toPx()
    val swagWidth = GARLAND_SWAG_DP.dp.toPx()
    val topY = wire.topYDp.dp.toPx()
    val sagY = wire.sagYDp.dp.toPx()
    val drop = wire.dropDp.dp.toPx()
    val bulbRadius = bulbSpec.bulbRadiusDp.dp.toPx()
    val span = (width - inset * 2f).coerceAtLeast(1f)
    val swags = (span / swagWidth).toInt().coerceAtLeast(wire.minSwags)
    val step = span / swags
    val wirePath = Path().apply { moveTo(inset, topY) }
    val bulbs = mutableListOf<GarlandBulb>()
    val glintOffset = Offset(bulbRadius * 0.28f, bulbRadius * 0.28f)
    var bulbIndex = 0
    for (i in 0 until swags) {
        val startX = inset + i * step
        wirePath.quadraticTo(startX + step * 0.5f, topY + sagY, startX + step, topY)
        for (b in 1..BULBS_PER_SWAG) {
            val t = b.toFloat() / (BULBS_PER_SWAG + 1)
            val x = startX + step * t
            val wireY = topY + 2f * t * (1f - t) * sagY
            val pos = Offset(x, wireY + drop)
            val color = colors[bulbIndex % colors.size]
            bulbs +=
                GarlandBulb(
                    anchor = Offset(x, wireY),
                    position = pos,
                    glowColor = color.copy(alpha = bulbSpec.glowAlpha),
                    bulbColor = color.copy(alpha = bulbSpec.bulbAlpha),
                    glintCenter = pos - glintOffset,
                )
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
    val bulbRadius = bulbSpec.bulbRadiusDp.dp.toPx()
    val layout = buildGarlandLayout(width = size.width, spec = spec, colors = trim.bulbs)
    val wireStroke = Stroke(wire.wireWidthDp.dp.toPx(), cap = StrokeCap.Round)
    val capWidth = wire.capWidthDp.dp.toPx()
    val glowRadius = bulbSpec.glowRadiusDp.dp.toPx()
    val glintRadius = bulbRadius * 0.36f
    val glintColor = Color.White.copy(alpha = 0.78f)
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
                drawCircle(bulb.glowColor, glowRadius, bulb.position)
                drawCircle(bulb.bulbColor, bulbRadius, bulb.position)
                drawCircle(color = glintColor, radius = glintRadius, center = bulb.glintCenter)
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

private class CachedNorthStar(
    val center: Offset,
    val haloBrush: Brush,
    val haloRadius: Float,
    val path: Path,
    val coreRadius: Float,
)

private fun buildNorthStar(center: Offset, radius: Float, color: Color): CachedNorthStar {
    val haloRadius = (radius * 2.5f).coerceAtLeast(1f)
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
    return CachedNorthStar(
        center = center,
        haloBrush =
            Brush.radialGradient(
                listOf(color.copy(alpha = 0.32f), Color.Transparent),
                center = center,
                radius = haloRadius,
            ),
        haloRadius = haloRadius,
        path = path,
        coreRadius = inner * 0.65f,
    )
}

private val NorthStarCoreColor = Color.White.copy(alpha = 0.9f)

private fun DrawScope.drawCachedNorthStar(star: CachedNorthStar, color: Color) {
    drawCircle(brush = star.haloBrush, radius = star.haloRadius, center = star.center)
    drawPath(star.path, color)
    drawCircle(NorthStarCoreColor, star.coreRadius, star.center)
}

private class CachedPine(
    val boughs: Array<Path>,
    val color: Color,
    val snowCaps: Array<Path>?,
    val snowColor: Color?,
)

private fun buildPineTier(
    baseCenterX: Float,
    baseY: Float,
    height: Float,
    width: Float,
    topFrac: Float,
    bottomFrac: Float,
    widthFrac: Float,
): Pair<Path, Path> {
    val topY = baseY - height * (1f - topFrac)
    val botY = baseY - height * (1f - bottomFrac)
    val halfW = width * 0.5f * widthFrac
    val bough =
        Path().apply {
            moveTo(baseCenterX, topY)
            lineTo(baseCenterX + halfW, botY)
            lineTo(baseCenterX - halfW, botY)
            close()
        }
    val snow =
        Path().apply {
            moveTo(baseCenterX, topY)
            lineTo(baseCenterX + halfW * 0.36f, topY + (botY - topY) * 0.34f)
            lineTo(baseCenterX, topY + (botY - topY) * 0.24f)
            lineTo(baseCenterX - halfW * 0.36f, topY + (botY - topY) * 0.34f)
            close()
        }
    return bough to snow
}

private fun buildPineTree(
    baseCenterX: Float,
    baseY: Float,
    height: Float,
    width: Float,
    color: Color,
    snowColor: Color? = null,
): CachedPine {
    val t0 = buildPineTier(baseCenterX, baseY, height, width, 0f, 0.45f, 0.54f)
    val t1 = buildPineTier(baseCenterX, baseY, height, width, 0.28f, 0.74f, 0.77f)
    val t2 = buildPineTier(baseCenterX, baseY, height, width, 0.56f, 1f, 1f)
    return CachedPine(
        boughs = arrayOf(t0.first, t1.first, t2.first),
        color = color,
        snowCaps = if (snowColor != null) arrayOf(t0.second, t1.second, t2.second) else null,
        snowColor = snowColor,
    )
}

private fun DrawScope.drawCachedPineTree(pine: CachedPine) {
    val snowCaps = pine.snowCaps
    val snowColor = pine.snowColor
    for (index in pine.boughs.indices) {
        drawPath(pine.boughs[index], pine.color)
        if (snowCaps != null && snowColor != null) drawPath(snowCaps[index], snowColor)
    }
}

private class CachedOrnament(
    val position: Offset,
    val glowColor: Color,
    val color: Color,
    val glintCenter: Offset,
)

private class CachedOrnamentSet(
    val items: Array<CachedOrnament>,
    val orbR: Float,
    val glowR: Float,
    val glintR: Float,
)

private class CachedDecoratedTree(
    val trunkTopLeft: Offset,
    val trunkSize: Size,
    val pine: CachedPine,
    val tinselPaths: Array<Path>,
    val tinselStroke: Stroke,
    val ornaments: CachedOrnamentSet,
    val topper: CachedNorthStar,
)

private val TinselColor = ChristmasGold.copy(alpha = 0.42f)
private val OrnamentGlintColor = Color.White.copy(alpha = 0.7f)
private val HillRimColor = ChristmasSnow.copy(alpha = 0.14f)
private val TreeSnowColor = ChristmasSnow.copy(alpha = 0.20f)

private fun buildTinselPath(
    baseCenterX: Float,
    baseY: Float,
    height: Float,
    width: Float,
    yFrac: Float,
    spanFrac: Float,
): Path {
    val y = baseY - height * yFrac
    val span = width * spanFrac
    return Path().apply {
        moveTo(baseCenterX - span, y - height * 0.03f)
        quadraticTo(baseCenterX, y + height * 0.055f, baseCenterX + span, y - height * 0.01f)
    }
}

private fun buildOrnament(
    baseCenterX: Float,
    baseY: Float,
    width: Float,
    height: Float,
    dxFrac: Float,
    hFrac: Float,
    color: Color,
    orbR: Float,
): CachedOrnament {
    val pos = Offset(baseCenterX + width * dxFrac, baseY - height * hFrac)
    return CachedOrnament(
        position = pos,
        glowColor = color.copy(alpha = 0.26f),
        color = color,
        glintCenter = pos - Offset(orbR * 0.28f, orbR * 0.28f),
    )
}

private class OrnamentSpec(val dxFrac: Float, val hFrac: Float, val color: Color)

private val TreeOrnamentSpecs =
    arrayOf(
        OrnamentSpec(-0.08f, 0.69f, ChristmasBulbRed),
        OrnamentSpec(0.10f, 0.63f, ChristmasBulbGold),
        OrnamentSpec(-0.18f, 0.47f, ChristmasBulbGold),
        OrnamentSpec(0.02f, 0.43f, ChristmasBulbIce),
        OrnamentSpec(0.19f, 0.40f, ChristmasBulbRed),
        OrnamentSpec(-0.24f, 0.25f, ChristmasBulbRed),
        OrnamentSpec(-0.03f, 0.22f, ChristmasBulbGold),
        OrnamentSpec(0.16f, 0.26f, ChristmasBulbGreen),
        OrnamentSpec(0.28f, 0.18f, ChristmasBulbGold),
    )

private fun buildTreeOrnaments(
    baseCenterX: Float,
    baseY: Float,
    width: Float,
    height: Float,
    orbR: Float,
): CachedOrnamentSet {
    val items =
        Array(TreeOrnamentSpecs.size) { index ->
            val spec = TreeOrnamentSpecs[index]
            buildOrnament(
                baseCenterX,
                baseY,
                width,
                height,
                spec.dxFrac,
                spec.hFrac,
                spec.color,
                orbR,
            )
        }
    return CachedOrnamentSet(
        items = items,
        orbR = orbR,
        glowR = orbR * 2.2f,
        glintR = orbR * 0.34f,
    )
}

private fun Density.buildDecoratedTree(
    baseCenterX: Float,
    baseY: Float,
    height: Float,
    width: Float,
): CachedDecoratedTree {
    val trunkW = width * 0.14f
    val trunkH = height * 0.11f
    val orbR = (width * 0.031f).coerceAtLeast(1.7.dp.toPx())
    return CachedDecoratedTree(
        trunkTopLeft = Offset(baseCenterX - trunkW / 2f, baseY - trunkH),
        trunkSize = Size(trunkW, trunkH),
        pine =
            buildPineTree(
                baseCenterX = baseCenterX,
                baseY = baseY - trunkH * 0.55f,
                height = height * 0.92f,
                width = width,
                color = ChristmasTreeLight,
                snowColor = TreeSnowColor,
            ),
        tinselPaths =
            arrayOf(
                buildTinselPath(baseCenterX, baseY, height, width, 0.66f, 0.20f),
                buildTinselPath(baseCenterX, baseY, height, width, 0.44f, 0.31f),
                buildTinselPath(baseCenterX, baseY, height, width, 0.23f, 0.41f),
            ),
        tinselStroke = Stroke(1.1.dp.toPx(), cap = StrokeCap.Round),
        ornaments = buildTreeOrnaments(baseCenterX, baseY, width, height, orbR),
        topper =
            buildNorthStar(
                center = Offset(baseCenterX, baseY - height * 0.97f),
                radius = (width * 0.12f).coerceAtLeast(5.5.dp.toPx()),
                color = ChristmasGold,
            ),
    )
}

private fun DrawScope.drawCachedDecoratedTree(tree: CachedDecoratedTree) {
    drawRect(ChristmasTreeTrunk, tree.trunkTopLeft, tree.trunkSize)
    drawCachedPineTree(tree.pine)
    for (swag in tree.tinselPaths) drawPath(swag, TinselColor, style = tree.tinselStroke)
    val ornaments = tree.ornaments
    for (orb in ornaments.items) {
        drawCircle(orb.glowColor, ornaments.glowR, orb.position)
        drawCircle(orb.color, ornaments.orbR, orb.position)
        drawCircle(OrnamentGlintColor, ornaments.glintR, orb.glintCenter)
    }
    drawCachedNorthStar(tree.topper, ChristmasGold)
}

private class HeroStar(val position: Offset, val radius: Float, val color: Color)

private class CachedHeroFlake(
    val xPx: Float,
    val yFraction: Float,
    val radiusPx: Float,
    val crystalRadiusPx: Float,
    val color: Color,
    val speed: Float,
    val swayAmplitudePx: Float,
    val swayPhase: Float,
    val crystal: Boolean,
)

private class CachedWinterLandscape(
    val backHill: Path,
    val backPine: CachedPine,
    val midPine: CachedPine,
    val frontHill: Path,
    val frontHillRim: Path,
    val rimStroke: Stroke,
)

private class CachedChristmasScene(
    val sky: Brush,
    val stars: Array<HeroStar>,
    val northStar: CachedNorthStar,
    val landscape: CachedWinterLandscape,
    val decoratedTree: CachedDecoratedTree,
    val flakes: Array<CachedHeroFlake>,
    val crystalStroke: Float,
)

private fun Density.buildHeroStars(w: Float, h: Float, random: Random): Array<HeroStar> =
    Array(HERO_STAR_COUNT) {
        HeroStar(
            position =
                Offset(
                    w * (0.34f + random.nextFloat() * 0.64f),
                    h * (0.06f + random.nextFloat() * 0.46f),
                ),
            radius = (0.7f + random.nextFloat() * 1.1f).dp.toPx(),
            color = ChristmasSnow.copy(alpha = 0.28f + random.nextFloat() * 0.45f),
        )
    }

private fun Density.buildHeroFlakes(
    w: Float,
    texture: SnowfallTexture,
    random: Random,
): Array<CachedHeroFlake> =
    Array(HERO_FLAKE_COUNT) {
        val radiusPx = (0.9f + random.nextFloat() * 1.9f).dp.toPx()
        val alpha = 0.22f + random.nextFloat() * 0.48f
        CachedHeroFlake(
            xPx = random.nextFloat() * w,
            yFraction = random.nextFloat(),
            radiusPx = radiusPx,
            crystalRadiusPx = radiusPx * 1.5f,
            color = texture.snow.copy(alpha = alpha),
            speed = 0.045f + random.nextFloat() * 0.075f,
            swayAmplitudePx = (3f + random.nextFloat() * 7f).dp.toPx(),
            swayPhase = random.nextFloat() * (2 * PI).toFloat(),
            crystal = random.nextFloat() < 0.16f,
        )
    }

private fun Density.buildWinterLandscape(w: Float, h: Float): CachedWinterLandscape {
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
    return CachedWinterLandscape(
        backHill = backHill,
        backPine = buildPineTree(w * 0.68f, h * 0.85f, h * 0.36f, w * 0.13f, ChristmasTreeDark),
        midPine = buildPineTree(w * 0.95f, h * 0.87f, h * 0.44f, w * 0.16f, ChristmasTreeMid),
        frontHill = frontHill,
        frontHillRim = frontHillRim,
        rimStroke = Stroke(1.2.dp.toPx(), cap = StrokeCap.Round),
    )
}

private fun Density.buildChristmasScene(
    w: Float,
    h: Float,
    texture: SnowfallTexture,
): CachedChristmasScene {
    val random = Random(HERO_SNOW_SEED)
    return CachedChristmasScene(
        sky =
            Brush.verticalGradient(
                listOf(ChristmasSkyTop, ChristmasSkyMid, ChristmasNight),
                startY = 0f,
                endY = h,
            ),
        stars = buildHeroStars(w, h, random),
        northStar = buildNorthStar(Offset(w * 0.66f, h * 0.20f), 8.5.dp.toPx(), ChristmasGold),
        landscape = buildWinterLandscape(w, h),
        decoratedTree = buildDecoratedTree(w * 0.83f, h * 0.92f, h * 0.60f, w * 0.21f),
        flakes = buildHeroFlakes(w, texture, random),
        crystalStroke = 0.85.dp.toPx(),
    )
}

/**
 * Festive winter night scene for the Connect hero card: evergreen pines, snowy hills, a decorated
 * Christmas tree with a glowing golden star, and gently drifting snowfall. Static scenery, paths,
 * and brushes are cached per size; only the draw phase reads the frame clock, so it never
 * recomposes and holds still when system animations are off.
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
            if (w <= 0f || h <= 0f) return@drawWithCache onDrawBehind {}
            val scene = buildChristmasScene(w, h, texture)
            val landscape = scene.landscape
            onDrawBehind {
                val time = step.longValue / HERO_FPS
                drawRect(scene.sky)
                for (star in scene.stars) drawCircle(star.color, star.radius, star.position)
                drawCachedNorthStar(scene.northStar, ChristmasGold)
                drawPath(landscape.backHill, ChristmasHillBack)
                drawCachedPineTree(landscape.backPine)
                drawCachedPineTree(landscape.midPine)
                drawPath(landscape.frontHill, ChristmasHillFront)
                drawPath(landscape.frontHillRim, HillRimColor, style = landscape.rimStroke)
                drawCachedDecoratedTree(scene.decoratedTree)
                for (flake in scene.flakes) {
                    val y = ((flake.yFraction + time * flake.speed) % 1f) * h
                    val sway =
                        sin((time * 1.4f + flake.swayPhase).toDouble()).toFloat() *
                            flake.swayAmplitudePx
                    val pos = Offset((flake.xPx + sway + w) % w, y)
                    if (flake.crystal) {
                        drawSnowCrystal(
                            pos,
                            flake.crystalRadiusPx,
                            flake.color,
                            flake.swayPhase,
                            scene.crystalStroke,
                        )
                    } else {
                        drawCircle(flake.color, flake.radiusPx, pos)
                    }
                }
            }
        },
    )
}
