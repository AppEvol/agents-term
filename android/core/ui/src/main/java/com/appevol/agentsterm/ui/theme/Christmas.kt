package com.appevol.agentsterm.ui.theme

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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Christmas theme's trimmings: frost crystals and a light snowfall behind screens, an evergreen
 * garland with holly and fairy lights on bars, and gilded card frames with snow settled on top. The
 * Connect hero is in ChristmasHero.kt. Everything is drawn in code from fixed seeds, so it is crisp
 * at every density and the same in every golden test.
 */

private const val SNOW_SEED = 1225
private const val GARLAND_SEED = 1224
private const val SNOW_CELL_DP = 74f
private val SnowFieldHeight = 1000.dp

private const val DEG = (PI / 180.0).toFloat()
private const val GARLAND_SWAG_DP = 104f
private const val BULBS_PER_SWAG = 4

/** How far a title bar's garland may hang over the page: short of a card docked under the bar. */
private val GarlandOverhang = 6.dp

private fun roundStroke(width: Float) =
    Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun polar(center: Offset, radius: Float, angle: Float) =
    Offset(center.x + cos(angle) * radius, center.y + sin(angle) * radius)

private fun Path.segment(from: Offset, to: Offset) {
    moveTo(from.x, from.y)
    lineTo(to.x, to.y)
}

/** A lacy six-armed frost crystal, with side branches that shorten towards each tip. */
private fun Path.addFrostCrystal(center: Offset, radius: Float, turn: Float) {
    for (arm in 0 until 6) {
        val angle = turn + arm * 60f * DEG
        segment(center, polar(center, radius, angle))
        for (branch in 0 until 3) {
            val joint = polar(center, radius * (0.42f + branch * 0.19f), angle)
            val length = radius * (0.30f - branch * 0.07f)
            segment(joint, polar(joint, length, angle - 58f * DEG))
            segment(joint, polar(joint, length, angle + 58f * DEG))
        }
        // A hexagonal heart joins the arms.
        segment(
            polar(center, radius * 0.24f, angle),
            polar(center, radius * 0.24f, angle + 60f * DEG),
        )
    }
}

/** A large crystal etched near the edge of the page: x is a share of the width, y is in dp. */
private class CrystalSpec(val x: Float, val yDp: Float, val radiusDp: Float, val turnDeg: Float)

private val PageCrystals =
    listOf(
        CrystalSpec(0.97f, 118f, 46f, 12f),
        CrystalSpec(0.02f, 268f, 34f, 4f),
        CrystalSpec(0.93f, 420f, 26f, 22f),
        CrystalSpec(0.0f, 560f, 42f, 16f),
        CrystalSpec(0.98f, 700f, 40f, 6f),
        CrystalSpec(0.02f, 850f, 28f, 25f),
        CrystalSpec(0.97f, 940f, 36f, 14f),
    )

private class PageCrystal(val top: Float, val path: Path)

private class SnowFlake(val center: Offset, val radius: Float, val color: Color)

private fun Density.buildSnowFlakes(width: Float, snow: Color): List<SnowFlake> {
    val cell = SNOW_CELL_DP.dp.toPx()
    val random = Random(SNOW_SEED)
    val cols = (width / cell).toInt() + 1
    val rows = (SnowFieldHeight.toPx() / cell).toInt() + 1
    return List(cols * rows) { i ->
        val x = (i % cols + 0.1f + random.nextFloat() * 0.8f) * cell
        val y = (i / cols + 0.1f + random.nextFloat() * 0.8f) * cell
        SnowFlake(
            center = Offset(x, y),
            radius = (0.6f + random.nextFloat() * 0.8f).dp.toPx(),
            color = snow.copy(alpha = 0.10f + random.nextFloat() * 0.16f),
        )
    }
}

/**
 * [background] under soft winter lights, with frost crystals etched along the page's edges and a
 * still, fine snowfall. Placed over a fixed height so opening the keyboard does not shift it.
 */
internal fun Modifier.snowfallBackdrop(background: Color, texture: SnowfallTexture): Modifier =
    drawWithCache {
        val w = size.width
        val flakes = buildSnowFlakes(w, texture.snow)
        val crystals = PageCrystals.map { spec ->
            val center = Offset(w * spec.x, spec.yDp.dp.toPx())
            val radius = spec.radiusDp.dp.toPx()
            val path = Path().apply { addFrostCrystal(center, radius, spec.turnDeg * DEG) }
            PageCrystal(center.y - radius, path)
        }
        val crystalStroke = roundStroke(1.1.dp.toPx())
        val crystalColor = lerp(texture.snow, ChristmasIceBlue, 0.35f).copy(alpha = 0.10f)
        val warmCenter = Offset(w * 0.94f, w * 0.16f)
        val warmRadius = (w * 0.7f).coerceAtLeast(1f)
        val warmBrush =
            Brush.radialGradient(
                listOf(texture.warmGlow.copy(alpha = 0.08f), Color.Transparent),
                center = warmCenter,
                radius = warmRadius,
            )
        val coolCenter = Offset(w * 0.06f, w * 0.92f)
        val coolRadius = (w * 0.95f).coerceAtLeast(1f)
        val coolBrush =
            Brush.radialGradient(
                listOf(texture.coolGlow.copy(alpha = 0.20f), Color.Transparent),
                center = coolCenter,
                radius = coolRadius,
            )
        onDrawBehind {
            drawRect(background)
            clipRect {
                drawCircle(warmBrush, warmRadius, warmCenter)
                drawCircle(coolBrush, coolRadius, coolCenter)
                for (i in crystals.indices) {
                    if (crystals[i].top < size.height) {
                        drawPath(crystals[i].path, crystalColor, style = crystalStroke)
                    }
                }
                for (i in flakes.indices) {
                    val flake = flakes[i]
                    if (flake.center.y < size.height + flake.radius) {
                        drawCircle(flake.color, flake.radius, flake.center)
                    }
                }
            }
        }
    }

/** A spiny holly leaf from [base] towards [angle], with its lobes scooped between the spines. */
private fun Path.addHollyLeaf(base: Offset, angle: Float, length: Float) {
    val along = floatArrayOf(0.26f, 0.54f, 0.80f)
    val reach = floatArrayOf(0.24f, 0.29f, 0.19f)
    fun at(x: Float, y: Float): Offset {
        val mid = polar(base, length * x, angle)
        return polar(mid, length * y, angle + 90f * DEG)
    }
    moveTo(base.x, base.y)
    for (side in intArrayOf(1, -1)) {
        val order = if (side == 1) along.indices else along.indices.reversed()
        var last = if (side == 1) 0f else 1f
        for (i in order) {
            val spine = at(along[i], reach[i] * side)
            val scoop = at((last + along[i]) / 2f, reach[i] * 0.45f * side)
            quadraticTo(scoop.x, scoop.y, spine.x, spine.y)
            last = along[i]
        }
        val end = if (side == 1) at(1f, 0f) else base
        val scoop = at((last + if (side == 1) 1f else 0f) / 2f, 0.07f * side)
        quadraticTo(scoop.x, scoop.y, end.x, end.y)
    }
    close()
}

private class Bulb(val center: Offset, val color: Color)

/** The parts of a garland, merged by color so that each one is a single path. */
private class Garland(val unit: Float) {
    val darkNeedles = Path()
    val midNeedles = Path()
    val lightNeedles = Path()
    val leaves = Path()
    val leafVeins = Path()
    val berries = mutableListOf<Offset>()
    val bulbs = mutableListOf<Bulb>()

    /** Needles bristling both ways from the rope at [at], which runs towards [heading]. */
    fun addNeedles(at: Offset, heading: Float, length: Float, random: Random) {
        for (side in intArrayOf(-1, 1)) {
            val angle = heading + side * (38f + random.nextFloat() * 34f) * DEG
            val reach = length * (0.7f + random.nextFloat() * 0.45f)
            val shade = random.nextFloat()
            val needles =
                when {
                    shade < 0.36f -> darkNeedles
                    shade < 0.76f -> midNeedles
                    else -> lightNeedles
                }
            needles.segment(at, polar(at, reach, angle))
        }
    }

    fun addHolly(at: Offset, size: Float) {
        for (degrees in floatArrayOf(-164f, -16f)) {
            val angle = degrees * DEG
            leaves.addHollyLeaf(at, angle, size)
            leafVeins.segment(at, polar(at, size * 0.8f, angle))
        }
        val spread = size * 0.17f
        berries += at + Offset(-spread, 0f)
        berries += at + Offset(spread, spread * 0.1f)
        berries += at + Offset(0f, spread * 1.5f)
    }
}

private class GarlandShape(
    val insetDp: Float,
    val sagDp: Float,
    val needleDp: Float,
    val hollyDp: Float,
    val berryDp: Float,
    val bulbDp: Float,
    val glowDp: Float,
)

private val TitleGarland =
    GarlandShape(
        insetDp = 0f,
        sagDp = 2.4f,
        needleDp = 3.3f,
        hollyDp = 7.5f,
        berryDp = 1.25f,
        bulbDp = 1.4f,
        glowDp = 4.4f,
    )

private val HeaderGarland =
    GarlandShape(
        insetDp = 15f,
        sagDp = 3.2f,
        needleDp = 3.2f,
        hollyDp = 8f,
        berryDp = 1.25f,
        bulbDp = 1.35f,
        glowDp = 4.4f,
    )

/** Swags of evergreen hung from [hangY], with holly at every joint and lights between them. */
private fun Density.buildGarland(
    width: Float,
    hangY: Float,
    shape: GarlandShape,
    colors: List<Color>,
): Garland {
    val unit = 1.dp.toPx()
    val garland = Garland(unit)
    val random = Random(GARLAND_SEED)
    val inset = shape.insetDp * unit
    val span = (width - inset * 2f).coerceAtLeast(unit)
    val swags = (span / (GARLAND_SWAG_DP * unit)).toInt().coerceAtLeast(2)
    val step = span / swags
    val sag = shape.sagDp * unit
    val sprigs = (step / (1.05f * unit)).toInt().coerceAtLeast(1)
    fun rope(t: Float) = hangY + 4f * t * (1f - t) * sag
    for (swag in 0 until swags) {
        val startX = inset + swag * step
        for (i in 0 until sprigs) {
            val t = i / sprigs.toFloat()
            val slope = 4f * (1f - 2f * t) * sag / step
            garland.addNeedles(
                Offset(startX + t * step, rope(t)),
                slope,
                shape.needleDp * unit,
                random,
            )
        }
        for (b in 0 until BULBS_PER_SWAG) {
            val t = (b + 1f) / (BULBS_PER_SWAG + 1f)
            val nudge = (if (b % 2 == 0) 0.9f else -0.5f) * unit
            val color = colors[(swag * BULBS_PER_SWAG + b) % colors.size]
            garland.bulbs += Bulb(Offset(startX + t * step, rope(t) + nudge), color)
        }
    }
    for (joint in 0..swags) {
        garland.addHolly(Offset(inset + joint * step, hangY), shape.hollyDp * unit)
    }
    return garland
}

private fun DrawScope.drawGarland(garland: Garland, shape: GarlandShape, needle: Stroke) {
    val unit = garland.unit
    drawPath(garland.darkNeedles, ChristmasTreeDark, style = needle)
    drawPath(garland.midNeedles, ChristmasGarlandGreen, style = needle)
    drawPath(garland.lightNeedles, ChristmasTreeNeedle, style = needle)
    for (i in garland.bulbs.indices) {
        val bulb = garland.bulbs[i]
        // Two flat halos read as a soft glow at this size, and need no brush per bulb.
        drawCircle(bulb.color, shape.glowDp * unit, bulb.center, alpha = 0.10f)
        drawCircle(bulb.color, shape.glowDp * 0.55f * unit, bulb.center, alpha = 0.24f)
        drawCircle(bulb.color, shape.bulbDp * unit, bulb.center)
        drawCircle(Color.White, shape.bulbDp * 0.42f * unit, bulb.center, alpha = 0.85f)
    }
    drawPath(garland.leaves, ChristmasHollyLeaf)
    drawPath(garland.leaves, ChristmasHollyEdge, style = Stroke(0.5f * unit))
    drawPath(garland.leafVeins, ChristmasHollyEdge, style = needle)
    val berry = shape.berryDp * unit
    for (i in garland.berries.indices) {
        val at = garland.berries[i]
        drawCircle(ChristmasRibbonDeep, berry * 1.18f, at)
        drawCircle(ChristmasBerry, berry, at)
        drawCircle(Color.White, berry * 0.3f, at - Offset(berry, berry) * 0.32f, alpha = 0.8f)
    }
}

/**
 * An evergreen garland with holly and fairy lights: along the bottom edge of a title bar, hanging
 * slightly over the page, or along the top of a panel header when [GarlandTrim.subtle].
 */
internal fun Modifier.garlandBar(trim: GarlandTrim): Modifier = drawWithCache {
    val shape = if (trim.subtle) HeaderGarland else TitleGarland
    val hangY = if (trim.subtle) 4.dp.toPx() else size.height - 0.8.dp.toPx()
    val garland = buildGarland(size.width, hangY, shape, trim.bulbs)
    val needle = roundStroke((if (trim.subtle) 0.7f else 0.75f).dp.toPx())
    val overhang = if (trim.subtle) 0f else GarlandOverhang.toPx()
    val edge = 1.dp.toPx()
    onDrawBehind {
        if (!trim.subtle) {
            drawRect(trim.accentEdge, Offset(0f, size.height - edge), Size(size.width, edge))
        }
        clipRect(bottom = size.height + overhang) { drawGarland(garland, shape, needle) }
    }
}

/** Snow settled along a card's top edge, tucked into its corners and hanging in uneven folds. */
private fun Density.buildSnowCap(width: Float, radius: Float): Path {
    val unit = 1.dp.toPx()
    val random = Random(SNOW_SEED)
    val start = radius * 0.4f
    val end = (width - start).coerceAtLeast(start + unit)
    val shoulder = minOf(radius, (end - start) / 3f)
    // Where the card's rounded corner is at start and end.
    val cornerY = radius * 0.2f
    val folds = ((end - start) / (26f * unit)).toInt().coerceAtLeast(3)
    val step = (end - start) / folds
    return Path().apply {
        moveTo(start, cornerY)
        quadraticTo(start + shoulder * 0.35f, -2.4f * unit, start + shoulder, -2.4f * unit)
        cubicTo(
            start + (end - start) * 0.4f,
            -2.8f * unit,
            start + (end - start) * 0.6f,
            -0.9f * unit,
            end - shoulder,
            -2.1f * unit,
        )
        quadraticTo(end - shoulder * 0.35f, -2.1f * unit, end, cornerY)
        for (i in folds downTo 1) {
            val from = start + i * step
            val to = start + (i - 1) * step
            val drop = (2.6f + random.nextFloat() * 3.6f) * unit
            val rest = if (i == 1) cornerY else (1.3f + random.nextFloat() * 0.6f) * unit
            cubicTo(from - step * 0.25f, drop, to + step * 0.25f, drop, to, rest)
        }
        close()
    }
}

/** The hero's trim: a burnished gold edge with a fresh fall of snow settled along the top. */
internal fun Modifier.gildedSnowFrame(cornerRadius: Dp): Modifier =
    christmasFrame(cornerRadius, 1.25.dp, snowCap = true) {
        Brush.linearGradient(
            0f to ChristmasGold,
            0.25f to ChristmasGiltDeep,
            0.5f to ChristmasGold.copy(alpha = 0.75f),
            0.75f to ChristmasGiltDeep,
            1f to ChristmasGold,
            start = Offset.Zero,
            end = Offset(it.width, it.height),
        )
    }

/**
 * Trim for the other framed cards: a fine pine edge that catches frost along its top, so gold stays
 * with the hero, the selection and the primary action. [snowCap] settles snow on it.
 */
internal fun Modifier.frostedPineFrame(cornerRadius: Dp, snowCap: Boolean = false): Modifier =
    christmasFrame(cornerRadius, 1.dp, snowCap) {
        Brush.verticalGradient(
            0f to lerp(ChristmasOutline, ChristmasSnowShade, 0.55f),
            0.3f to ChristmasOutline,
            1f to ChristmasOutlineVariant,
            endY = it.height,
        )
    }

private fun Modifier.christmasFrame(
    cornerRadius: Dp,
    lineWidth: Dp,
    snowCap: Boolean,
    edge: (Size) -> Brush,
): Modifier = drawWithCache {
    val radius = cornerRadius.toPx()
    val line = lineWidth.toPx()
    val edgeBrush = edge(size)
    val inset = line / 2f
    val frameSize =
        Size(
            (size.width - line).coerceAtLeast(0f),
            (size.height - line).coerceAtLeast(0f),
        )
    val corner = CornerRadius((radius - inset).coerceAtLeast(0f))
    val stroke = Stroke(line)
    val snow = if (snowCap) buildSnowCap(size.width, radius) else null
    val snowBrush =
        Brush.verticalGradient(
            listOf(Color.White, ChristmasSnowLit, ChristmasSnowShade),
            startY = -2.dp.toPx(),
            endY = 5.dp.toPx(),
        )
    onDrawWithContent {
        drawContent()
        drawRoundRect(edgeBrush, Offset(inset, inset), frameSize, corner, style = stroke)
        if (snow != null) drawPath(snow, snowBrush)
    }
}
