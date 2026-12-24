package com.appevol.agentsterm.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Christmas theme's Connect hero: a trimmed fir with presents under it, beside a snowed-in log
 * cabin on a moonlit night. The scene is painted in its own units (SCENE_W x SCENE_H, anchored to
 * the card's bottom right) into a bitmap, once per card size. Only the falling snow and the
 * twinkling tree lights are drawn each frame.
 */

private const val HERO_FPS = 30f
private const val HERO_FLAKE_COUNT = 34
private const val HERO_SNOW_SEED = 2025
private const val SCENE_W = 92f
private const val SCENE_H = 100f

/** The widest share of the card the scene may take, which leaves the title room on phones. */
private const val SCENE_MAX_WIDTH_FRAC = 0.372f

private const val TREE_X = 38f
private const val TREE_TOP = 19f
private const val TREE_BASE = 87f
private const val TREE_HALF_WIDTH = 22f
private const val TREE_TIERS = 6
private const val TWO_PI = (2.0 * PI).toFloat()

private fun ink(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** A soft round light, brightest at its heart. */
internal fun DrawScope.christmasGlow(center: Offset, radius: Float, color: Color, alpha: Float) {
    drawCircle(
        Brush.radialGradient(
            0f to color.copy(alpha = alpha),
            0.4f to color.copy(alpha = alpha * 0.38f),
            1f to color.copy(alpha = 0f),
            center = center,
            radius = radius,
        ),
        radius,
        center,
    )
}

/** Night sky across the whole card: [left] and [top] are its far corner in scene units. */
private fun DrawScope.paintSky(left: Float, top: Float) {
    val area = Size(SCENE_W - left, SCENE_H - top)
    drawRect(
        Brush.verticalGradient(
            0f to ChristmasSkyTop,
            0.5f to ChristmasSkyMid,
            0.85f to ChristmasSkyLow,
            startY = top,
            endY = SCENE_H,
        ),
        Offset(left, top),
        area,
    )
    val random = Random(HERO_SNOW_SEED)
    for (i in 0 until 60) {
        val at = Offset(left + random.nextFloat() * area.width, top + random.nextFloat() * 62f)
        val alpha = 0.25f + random.nextFloat() * 0.6f
        drawCircle(ChristmasSnow.copy(alpha = alpha), 0.18f + random.nextFloat() * 0.34f, at)
    }
    val moon = Offset(74f, 21f)
    christmasGlow(moon, 34f, ChristmasMoon, 0.42f)
    drawCircle(
        Brush.radialGradient(
            listOf(Color.White, ChristmasMoon),
            center = moon - Offset(2f, 2f),
            radius = 9f,
        ),
        7.6f,
        moon,
    )
    val crater = ChristmasMoonShade.copy(alpha = 0.4f)
    drawCircle(crater, 1.5f, moon + Offset(2.6f, -1.8f))
    drawCircle(crater, 1f, moon + Offset(-1.6f, 2.6f))
    drawCircle(crater, 0.7f, moon + Offset(2.2f, 3.4f))
}

/** A distant fir, drawn as one stepped silhouette. */
internal fun Path.addFir(x: Float, base: Float, height: Float) {
    val steps = 4
    val half = height * 0.24f
    fun width(i: Int) = half * (i + 1f) / steps
    fun level(i: Int) = base - height * (1f - (i + 1f) / steps)
    moveTo(x, base - height)
    for (i in 0 until steps) {
        lineTo(x + width(i), level(i))
        if (i < steps - 1) lineTo(x + width(i) * 0.55f, level(i) - height * 0.03f)
    }
    for (i in steps - 1 downTo 0) {
        lineTo(x - width(i), level(i))
        if (i > 0) lineTo(x - width(i - 1) * 0.55f, level(i - 1) - height * 0.03f)
    }
    close()
}

/** Two hazy ranks of forest and the first snowy rise behind the cabin. */
private fun DrawScope.paintForest(left: Float) {
    val random = Random(HERO_SNOW_SEED + 1)
    for (rank in 0 until 2) {
        val base = 74f + rank * 4f
        val firs = Path()
        var x = left
        while (x < SCENE_W + 6f) {
            firs.addFir(x, base + 3f, (if (rank == 0) 19f else 14f) + random.nextFloat() * 11f)
            x += 4.5f + random.nextFloat() * 4f
        }
        drawPath(
            firs,
            Brush.verticalGradient(
                if (rank == 0) listOf(ChristmasForestFar, ChristmasSkyLow)
                else listOf(ChristmasForestNear, ChristmasForestFar),
                startY = base - 22f,
                endY = base + 4f,
            ),
        )
    }
    val rise =
        Path().apply {
            moveTo(left, 80f)
            cubicTo(left + 60f, 72f, 20f, 80f, 48f, 76f)
            cubicTo(64f, 74f, 80f, 73f, SCENE_W, 75f)
            lineTo(SCENE_W, SCENE_H)
            lineTo(left, SCENE_H)
            close()
        }
    drawPath(rise, snowBrush(ChristmasSnowShade, ChristmasSnowDeep))
}

/** Snow in the moonlight on the right, sinking into the night where the card's text sits. */
private fun snowBrush(lit: Color, shade: Color): Brush =
    Brush.linearGradient(
        0f to ChristmasSnowNight,
        0.36f to lerp(ChristmasSnowNight, shade, 0.4f),
        0.66f to shade,
        1f to lit,
        start = Offset(-60f, 96f),
        end = Offset(66f, 78f),
    )

private fun DrawScope.paintLitWindow(topLeft: Offset, size: Size) {
    christmasGlow(topLeft + Offset(size.width / 2f, size.height / 2f), 9f, ChristmasGlowGold, 0.6f)
    drawRect(
        Brush.verticalGradient(
            listOf(ChristmasWindowLight, ChristmasGlowGold),
            startY = topLeft.y,
            endY = topLeft.y + size.height,
        ),
        topLeft,
        size,
    )
    val frame = ChristmasCabinDark
    drawRect(frame, topLeft, size, style = ink(0.7f))
    val midX = topLeft.x + size.width / 2f
    val midY = topLeft.y + size.height / 2f
    drawLine(frame, Offset(midX, topLeft.y), Offset(midX, topLeft.y + size.height), 0.5f)
    drawLine(frame, Offset(topLeft.x, midY), Offset(topLeft.x + size.width, midY), 0.5f)
    drawLine(
        ChristmasSnow,
        Offset(topLeft.x - 0.6f, topLeft.y + size.height + 0.6f),
        Offset(topLeft.x + size.width + 0.6f, topLeft.y + size.height + 0.6f),
        1.1f,
        StrokeCap.Round,
    )
}

private fun DrawScope.paintChimney() {
    val smoke =
        Path().apply {
            moveTo(83.5f, 47f)
            cubicTo(80f, 42f, 87f, 39f, 84f, 34f)
            cubicTo(82f, 30f, 87f, 28f, 86f, 23f)
        }
    drawPath(
        smoke,
        Brush.verticalGradient(
            listOf(ChristmasSnow.copy(alpha = 0f), ChristmasSnow.copy(alpha = 0.3f)),
            startY = 24f,
            endY = 47f,
        ),
        style = ink(2.4f),
    )
    drawRect(ChristmasBrick, Offset(81.4f, 49f), Size(4.4f, 9f))
    drawRect(ChristmasCabinDark.copy(alpha = 0.4f), Offset(81.4f, 49f), Size(1.4f, 9f))
    drawRoundRect(ChristmasSnow, Offset(80.8f, 47.6f), Size(5.6f, 2.2f), CornerRadius(1.1f))
}

/** A log cabin with lit windows, a wreath on its door and a deep fall of snow on the roof. */
private fun DrawScope.paintCabin() {
    paintChimney()
    val wall = Rect(64f, 65f, 96f, 84f)
    drawRect(
        Brush.verticalGradient(
            listOf(ChristmasCabinDark, ChristmasCabinLight),
            startY = wall.top,
            endY = wall.bottom,
        ),
        wall.topLeft,
        wall.size,
    )
    for (i in 1..6) {
        val y = wall.top + i * 2.8f
        drawLine(
            ChristmasCabinDark.copy(alpha = 0.7f),
            Offset(wall.left, y),
            Offset(wall.right, y),
            0.4f,
        )
    }
    paintLitWindow(Offset(67f, 70f), Size(6f, 6f))
    paintLitWindow(Offset(86f, 70f), Size(6f, 6f))
    drawRoundRect(ChristmasRibbonDeep, Offset(76f, 70f), Size(7f, 14f), CornerRadius(0.8f))
    drawRoundRect(
        ChristmasCabinDark,
        Offset(76f, 70f),
        Size(7f, 14f),
        CornerRadius(0.8f),
        ink(0.5f),
    )
    drawCircle(ChristmasTreeLight, 1.7f, Offset(79.5f, 74f), style = ink(1.1f))
    drawCircle(ChristmasBulbRed, 0.6f, Offset(79.5f, 75.8f))
    drawCircle(ChristmasGold, 0.4f, Offset(81.9f, 78.4f))
    val roof =
        Path().apply {
            moveTo(60.5f, 67f)
            cubicTo(63f, 62f, 66f, 56f, 69f, 54f)
            cubicTo(76f, 52.4f, 88f, 53f, 97f, 53f)
            lineTo(97f, 67f)
            // The snow hangs over the eaves in soft, uneven folds.
            quadraticTo(93f, 69.4f, 89f, 67.2f)
            quadraticTo(84f, 70f, 79f, 67.2f)
            quadraticTo(75.5f, 69f, 72f, 67.2f)
            quadraticTo(67f, 70.4f, 62f, 68.4f)
            quadraticTo(60f, 68.4f, 60.5f, 67f)
            close()
        }
    drawPath(
        roof,
        Brush.verticalGradient(
            0f to Color.White,
            0.5f to ChristmasSnowLit,
            1f to ChristmasSnowShade,
            startY = 53f,
            endY = 69f,
        ),
    )
}

private fun DrawScope.paintSnowfield(left: Float) {
    val field =
        Path().apply {
            moveTo(left, 98f)
            cubicTo(left + 70f, 88f, 4f, 86f, 30f, 84f)
            cubicTo(52f, 82f, 70f, 85f, SCENE_W, 82f)
            lineTo(SCENE_W, SCENE_H)
            lineTo(left, SCENE_H)
            close()
        }
    drawPath(field, snowBrush(ChristmasSnowLit, ChristmasSnowShade))
    // Lamplight spilled from the windows and the tree.
    withTransform({ scale(1f, 0.28f, Offset(0f, 88f)) }) {
        christmasGlow(Offset(70f, 88f), 15f, ChristmasGlowGold, 0.55f)
        christmasGlow(Offset(89f, 88f), 13f, ChristmasGlowGold, 0.5f)
        christmasGlow(Offset(TREE_X, 88f), 30f, ChristmasGlowGold, 0.4f)
        drawCircle(
            Brush.radialGradient(
                listOf(ChristmasSkyMid.copy(alpha = 0.6f), Color.Transparent),
                center = Offset(TREE_X, 92f),
                radius = 23f,
            ),
            23f,
            Offset(TREE_X, 92f),
        )
    }
}

/** One tier of boughs: where it starts and ends, and how far it reaches. */
private class Tier(index: Int) {
    private val height = TREE_BASE - 4f - TREE_TOP
    val top = TREE_TOP + height * 0.142f * index
    val bottom = TREE_TOP + height * (0.24f + 0.152f * index)
    val half = TREE_HALF_WIDTH * (0.29f + 0.142f * index)
    val tips = 5 + index

    /** The drooping lower edge, from -1 at the left tip to 1 at the right one. */
    fun edge(t: Float) = Offset(TREE_X + half * t, bottom + 2.4f * (1f - t * t))

    fun boughs(): Path =
        Path().apply {
            val right = edge(1f)
            moveTo(TREE_X, top)
            quadraticTo(TREE_X + half * 0.34f, bottom - (bottom - top) * 0.3f, right.x, right.y)
            for (i in 1..tips) {
                val tip = edge(1f - 2f * i / tips)
                val notch = edge(1f - 2f * (i - 0.5f) / tips)
                lineTo(notch.x, notch.y - 2.3f)
                lineTo(tip.x, tip.y)
            }
            quadraticTo(TREE_X - half * 0.34f, bottom - (bottom - top) * 0.3f, TREE_X, top)
            close()
        }
}

private fun DrawScope.paintBoughs(tier: Tier, random: Random) {
    drawPath(
        tier.boughs(),
        Brush.verticalGradient(
            0f to ChristmasTreeDark,
            0.45f to ChristmasTreeMid,
            1f to ChristmasTreeLight,
            startY = tier.top + 3f,
            endY = tier.bottom + 2f,
        ),
    )
    // Needles fan down and outwards from the trunk.
    val dark = Path()
    val light = Path()
    for (i in 0 until tier.tips * 16) {
        val t = random.nextFloat() * 2f - 1f
        val edge = tier.edge(t * 0.94f)
        val rise = random.nextFloat() * (tier.bottom - tier.top) * 0.62f * (1f - abs(t) * 0.85f)
        val from = Offset(edge.x - t * rise * 0.5f, edge.y - rise - 1.6f)
        val needles = if (random.nextFloat() < 0.45f) dark else light
        needles.moveTo(from.x, from.y)
        needles.lineTo(from.x + t * 1.7f, from.y + 2.1f)
    }
    drawPath(dark, ChristmasTreeDark.copy(alpha = 0.7f), style = ink(0.42f))
    drawPath(light, ChristmasTreeNeedle.copy(alpha = 0.75f), style = ink(0.36f))
    // Snow caught on the outer ends of the boughs.
    val snow = Path()
    for (i in 0..tier.tips) {
        val t = 1f - 2f * i / tier.tips
        val tip = tier.edge(t)
        val reach = 1.5f + random.nextFloat() * 1.3f
        val inward = -t * reach
        snow.moveTo(tip.x, tip.y - 0.1f)
        snow.quadraticTo(tip.x + inward - 1f, tip.y - 1.2f, tip.x + inward, tip.y - reach - 0.4f)
        snow.quadraticTo(tip.x + inward + 1.3f, tip.y - 1.5f, tip.x, tip.y - 0.1f)
        snow.close()
    }
    drawPath(snow, ChristmasSnowLit.copy(alpha = 0.92f))
}

private fun DrawScope.paintBauble(center: Offset, radius: Float, color: Color) {
    drawCircle(
        Brush.radialGradient(
            0f to lerp(color, Color.White, 0.55f),
            0.45f to color,
            1f to lerp(color, Color.Black, 0.45f),
            center = center - Offset(radius * 0.35f, radius * 0.4f),
            radius = radius * 1.6f,
        ),
        radius,
        center,
    )
    drawRect(
        ChristmasGold,
        center + Offset(-radius * 0.25f, -radius * 1.25f),
        Size(radius * 0.5f, radius * 0.4f),
    )
}

private class TreeLight(val at: Offset, val color: Color)

private val LightColors =
    listOf(ChristmasBulbGold, ChristmasBulbRed, ChristmasBulbGold, ChristmasBulbIce)

/** The string of lights looped across each tier but the topmost. */
private fun lightString(tierIndex: Int, t: Float): Offset {
    val tier = Tier(tierIndex)
    val slope = if (tierIndex % 2 == 0) 1.1f else -1.1f
    return Offset(
        TREE_X + tier.half * 0.72f * t,
        tier.bottom - 3.4f + 2.4f * (1f - t * t) + slope * t,
    )
}

private val TreeLights: List<TreeLight> = buildList {
    for (tier in 1 until TREE_TIERS) {
        val count = tier + 2
        for (i in 0 until count) {
            val t = 2f * i / (count - 1f) - 1f
            add(TreeLight(lightString(tier, t), LightColors[(i + tier) % LightColors.size]))
        }
    }
}

private fun starPath(center: Offset, radius: Float): Path =
    Path().apply {
        for (i in 0 until 10) {
            val r = if (i % 2 == 0) radius else radius * 0.45f
            val angle = -PI.toFloat() / 2f + i * TWO_PI / 10f
            val x = center.x + r * cos(angle)
            val y = center.y + r * sin(angle)
            if (i == 0) moveTo(x, y) else lineTo(x, y)
        }
        close()
    }

private fun DrawScope.paintTree() {
    christmasGlow(Offset(TREE_X, 56f), 42f, ChristmasGlowGold, 0.26f)
    drawRect(ChristmasTreeTrunk, Offset(TREE_X - 2.2f, TREE_BASE - 5f), Size(4.4f, 6f))
    val random = Random(HERO_SNOW_SEED + 2)
    for (i in TREE_TIERS - 1 downTo 0) paintBoughs(Tier(i), random)
    for (tier in 1 until TREE_TIERS) {
        val wire = Path()
        for (i in 0..12) {
            val p = lightString(tier, i / 6f - 1f)
            if (i == 0) wire.moveTo(p.x, p.y) else wire.lineTo(p.x, p.y)
        }
        drawPath(wire, ChristmasGold.copy(alpha = 0.55f), style = ink(0.35f))
    }
    val baubles = listOf(ChristmasRibbonRed, ChristmasGold, ChristmasIceBlue)
    for (i in 1 until TREE_TIERS) {
        val tier = Tier(i)
        for (side in 0..1) {
            val t = (if (side == 0) -0.52f else 0.3f) + (i % 3) * 0.11f
            val at = tier.edge(t) - Offset(0f, 0.2f)
            paintBauble(at, 1.35f + i * 0.09f, baubles[(i + side) % baubles.size])
        }
    }
    for (light in TreeLights) {
        christmasGlow(light.at, 3.4f, light.color, 0.6f)
        drawCircle(light.color, 0.72f, light.at)
        drawCircle(Color.White.copy(alpha = 0.85f), 0.3f, light.at)
    }
    val star = Offset(TREE_X, TREE_TOP - 2f)
    christmasGlow(star, 17f, ChristmasGold, 0.7f)
    val points = starPath(star, 5f)
    drawPath(
        points,
        Brush.radialGradient(
            listOf(ChristmasWindowLight, ChristmasGold),
            center = star,
            radius = 5f,
        ),
    )
    drawPath(points, ChristmasGlowGold, style = ink(0.4f))
}

private class Present(
    val x: Float,
    val width: Float,
    val height: Float,
    val paper: Color,
    val ribbon: Color,
)

private val Presents =
    listOf(
        Present(21f, 9f, 6.4f, ChristmasIceWrap, ChristmasSnow),
        Present(45.5f, 8f, 8.4f, ChristmasTreeLight, ChristmasGold),
        Present(28.5f, 8.4f, 8f, ChristmasRibbonRed, ChristmasGold),
        Present(52f, 9.4f, 5.8f, ChristmasRibbonRed, ChristmasSnow),
    )

private fun DrawScope.paintPresent(present: Present) {
    val bottom = 93f
    val top = bottom - present.height
    val mid = present.x + present.width / 2f
    drawRoundRect(
        Brush.horizontalGradient(
            listOf(lerp(present.paper, Color.White, 0.12f), lerp(present.paper, Color.Black, 0.3f)),
            startX = present.x,
            endX = present.x + present.width,
        ),
        Offset(present.x, top),
        Size(present.width, present.height),
        CornerRadius(0.5f),
    )
    drawRect(present.ribbon, Offset(mid - 0.7f, top), Size(1.4f, present.height))
    drawRect(
        lerp(present.paper, Color.Black, 0.12f),
        Offset(present.x - 0.4f, top),
        Size(present.width + 0.8f, 1.8f),
    )
    drawRect(present.ribbon, Offset(mid - 0.8f, top), Size(1.6f, 1.8f))
    val bow =
        Path().apply {
            moveTo(mid, top)
            cubicTo(mid - 4.4f, top - 3.6f, mid - 4f, top + 0.6f, mid, top)
            cubicTo(mid + 4.4f, top - 3.6f, mid + 4f, top + 0.6f, mid, top)
        }
    drawPath(bow, present.ribbon, style = ink(0.75f))
    drawCircle(present.ribbon, 0.75f, Offset(mid, top - 0.1f))
}

/** Drifts at the very front, which bed the presents into the snow. */
private fun DrawScope.paintForeground(left: Float) {
    val drift =
        Path().apply {
            moveTo(left, 101f)
            cubicTo(-30f, 99f, 2f, 94f, 20f, 92.6f)
            cubicTo(34f, 91.6f, 46f, 94f, 60f, 91.8f)
            cubicTo(72f, 89.6f, 82f, 91f, SCENE_W, 88.6f)
            lineTo(SCENE_W, SCENE_H)
            lineTo(left, SCENE_H)
            close()
        }
    drawPath(drift, snowBrush(Color.White, ChristmasSnowLit))
}

/** Where the scene sits on the card: its top-left corner, and the size of one scene unit. */
private class HeroPlacement(size: Size) {
    val unit =
        minOf(size.height / SCENE_H, size.width * SCENE_MAX_WIDTH_FRAC / SCENE_W)
            .coerceAtLeast(0.01f)
    val left = size.width - SCENE_W * unit
    val top = size.height - SCENE_H * unit

    fun toCard(p: Offset) = Offset(left + p.x * unit, top + p.y * unit)
}

private fun CacheDrawScope.paintSceneBitmap(place: HeroPlacement): ImageBitmap {
    val bitmap =
        ImageBitmap(
            ceil(size.width).toInt().coerceAtLeast(1),
            ceil(size.height).toInt().coerceAtLeast(1),
        )
    val left = -place.left / place.unit
    CanvasDrawScope().draw(this, layoutDirection, Canvas(bitmap), size) {
        withTransform({
            translate(place.left, place.top)
            scale(place.unit, place.unit, Offset.Zero)
        }) {
            paintSky(left, -place.top / place.unit)
            paintForest(left)
            paintCabin()
            paintSnowfield(left)
            paintTree()
            for (present in Presents) paintPresent(present)
            paintForeground(left)
        }
    }
    return bitmap
}

private class HeroFlake(
    val x: Float,
    val yFraction: Float,
    val radius: Float,
    val color: Color,
    val speed: Float,
    val sway: Float,
    val phase: Float,
)

/** Falling snow in depth: the larger a flake, the nearer, brighter and faster it is. */
private fun Density.buildFlakes(width: Float, snow: Color): List<HeroFlake> {
    val random = Random(HERO_SNOW_SEED)
    return List(HERO_FLAKE_COUNT) {
        val depth = random.nextFloat() * random.nextFloat()
        HeroFlake(
            x = random.nextFloat() * width,
            yFraction = random.nextFloat(),
            radius = (0.6f + depth * 1.7f).dp.toPx(),
            color = snow.copy(alpha = 0.45f + depth * 0.4f),
            speed = 0.04f + depth * 0.08f,
            sway = (3f + random.nextFloat() * 6f).dp.toPx(),
            phase = random.nextFloat() * TWO_PI,
        )
    }
}

/**
 * Moonlit Christmas scene for the Connect hero card: a trimmed fir with presents beside a snowed-in
 * log cabin. The scene is painted once per size; only the draw phase reads the frame clock, to move
 * the snow and twinkle the lights, and it holds still when the system's animations are off.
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
            val place = HeroPlacement(size)
            val scene = paintSceneBitmap(place)
            val flakes = buildFlakes(w, texture.snow)
            val lights = TreeLights.map { TreeLight(place.toCard(it.at), it.color) }
            val twinkleRadius = 1.9f * place.unit
            onDrawBehind {
                val time = step.longValue / HERO_FPS
                drawImage(scene)
                for (i in lights.indices) {
                    val pulse = sin(time * 1.8f + i * 2.4f).coerceAtLeast(0f)
                    drawCircle(lights[i].color, twinkleRadius, lights[i].at, alpha = 0.4f * pulse)
                }
                for (flake in flakes) {
                    val y = ((flake.yFraction + time * flake.speed) % 1f) * h
                    val x = flake.x + sin(time * 1.2f + flake.phase) * flake.sway
                    drawCircle(flake.color, flake.radius, Offset((x + w) % w, y))
                }
            }
        },
    )
}
