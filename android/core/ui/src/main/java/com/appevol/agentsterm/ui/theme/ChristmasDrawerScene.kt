package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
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
import kotlin.random.Random

/*
 * The Christmas theme's drawer picture: the village down the lane from the Connect hero's cabin. A
 * church and a few snowed-in houses with lit windows stand between firs, a lamp lights the lane, and
 * far off a sleigh crosses the sky.
 */

private const val VILLAGE_SEED = 1224
private const val FIR_TIERS = 5

private fun ink(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun polygon(vararg points: Float): Path =
    Path().apply {
        moveTo(points[0], points[1])
        for (i in 2 until points.size step 2) lineTo(points[i], points[i + 1])
        close()
    }

private fun fade(top: Float, bottom: Float, from: Color, to: Color): Brush =
    Brush.verticalGradient(listOf(from, to), startY = top, endY = bottom)

private fun fade(top: Float, bottom: Float, from: Color, middle: Color, to: Color): Brush =
    Brush.verticalGradient(listOf(from, middle, to), startY = top, endY = bottom)

private fun DrawScope.paintNightSky() {
    withTransform({ scale(1f, 0.72f, Offset(146f, 140f)) }) {
        christmasGlow(Offset(146f, 140f), 146f, ChristmasSkyLow, 0.75f)
    }
    val random = Random(VILLAGE_SEED)
    for (i in 0 until 46) {
        val at = Offset(14f + random.nextFloat() * 264f, 12f + random.nextFloat() * 104f)
        val alpha = 0.25f + random.nextFloat() * 0.5f
        drawCircle(ChristmasSnow, 0.4f + random.nextFloat() * 0.5f, at, alpha)
    }
}

/** One reindeer in full leap, with its nose at the right. */
private fun Path.addReindeer(x: Float, y: Float) {
    moveTo(x, y)
    lineTo(x + 6f, y - 0.6f)
    lineTo(x + 8.4f, y - 3.6f)
    lineTo(x + 10.4f, y - 3.2f)
    moveTo(x + 8.4f, y - 3.8f)
    lineTo(x + 7.4f, y - 6.6f)
    moveTo(x + 8f, y - 5f)
    lineTo(x + 9.2f, y - 6.4f)
    moveTo(x + 6f, y)
    lineTo(x + 8.6f, y + 2.2f)
    moveTo(x + 5.4f, y)
    lineTo(x + 7f, y + 3f)
    moveTo(x + 0.4f, y)
    lineTo(x - 2f, y + 2.4f)
    moveTo(x + 0.8f, y)
    lineTo(x - 0.4f, y + 3.4f)
}

/** The sleigh climbs to the right over the roofs, trailing a wake of gold dust. */
private fun DrawScope.paintSleigh() {
    val random = Random(VILLAGE_SEED + 1)
    for (i in 0 until 44) {
        val t = random.nextFloat()
        val x = 192f - 92f * t
        val y = 47f + 30f * t * t + (random.nextFloat() - 0.5f) * (2f + 9f * t)
        val alpha = (1f - t) * (0.35f + random.nextFloat() * 0.5f)
        drawCircle(ChristmasGold, 0.4f + random.nextFloat() * 0.6f, Offset(x, y), alpha)
    }
    christmasGlow(Offset(214f, 41f), 34f, ChristmasGold, 0.16f)
    withTransform({
        translate(196f, 44f)
        rotate(-14f, Offset.Zero)
    }) {
        val team = Path()
        for (i in 0 until 3) team.addReindeer(17f + i * 11.5f, -1.4f)
        drawPath(team, ChristmasMoonShade, style = ink(1.05f))
        val reins =
            Path().apply {
                moveTo(9f, -3f)
                quadraticTo(22f, -1f, 47f, -3.4f)
            }
        drawPath(reins, ChristmasGold, 0.6f, ink(0.35f))
        val body =
            Path().apply {
                moveTo(-3f, -6f)
                quadraticTo(-2.4f, 2f, 1f, 2f)
                lineTo(8f, 2f)
                quadraticTo(11f, 1f, 11f, -3f)
                quadraticTo(8f, -0.6f, 4.4f, -2.2f)
                quadraticTo(0f, -3f, -3f, -6f)
                close()
            }
        drawCircle(ChristmasTreeLight, 2.6f, Offset(0.6f, -4.4f))
        drawCircle(ChristmasRibbonRed, 2f, Offset(5f, -4f))
        drawCircle(ChristmasSnow, 1f, Offset(5.4f, -6.4f))
        drawPath(body, ChristmasRibbonRed)
        val runner =
            Path().apply {
                moveTo(-3f, 4f)
                lineTo(9f, 4f)
                quadraticTo(12.6f, 4f, 12f, 1.4f)
            }
        drawPath(runner, ChristmasGold, style = ink(0.8f))
    }
}

private fun hill(from: Float, crest: Float, dip: Float, to: Float): Path =
    Path().apply {
        moveTo(0f, from)
        cubicTo(50f, crest, 90f, crest, 140f, dip)
        cubicTo(190f, dip + dip - crest, 240f, crest, DRAWER_SCENE_W, to)
        lineTo(DRAWER_SCENE_W, DRAWER_SCENE_H)
        lineTo(0f, DRAWER_SCENE_H)
        close()
    }

private fun DrawScope.paintFarHills() {
    val random = Random(VILLAGE_SEED + 2)
    drawPath(
        hill(142f, 112f, 126f, 136f),
        fade(114f, 190f, lerp(ChristmasSnowNight, ChristmasSnowDeep, 0.45f), ChristmasSnowNight),
    )
    for (rank in 0 until 2) {
        val firs = Path()
        var x = 4f
        while (x < DRAWER_SCENE_W) {
            firs.addFir(x, 142f + rank * 12f, 20f + rank * 5f + random.nextFloat() * 13f)
            x += 6f + random.nextFloat() * 7f
        }
        val color = if (rank == 0) ChristmasForestFar else ChristmasForestNear
        drawPath(firs, color, 0.85f)
    }
}

private fun DrawScope.paintGlowingWindow(area: Rect, arched: Boolean = false) {
    christmasGlow(area.center, area.height * 1.5f, ChristmasGlowGold, 0.42f)
    val pane =
        Path().apply {
            moveTo(area.left, area.bottom)
            if (arched) {
                lineTo(area.left, area.top + area.width * 0.6f)
                quadraticTo(area.left, area.top, area.center.x, area.top - area.width * 0.2f)
                quadraticTo(area.right, area.top, area.right, area.top + area.width * 0.6f)
            } else {
                lineTo(area.left, area.top)
                lineTo(area.right, area.top)
            }
            lineTo(area.right, area.bottom)
            close()
        }
    drawPath(pane, fade(area.top, area.bottom, ChristmasWindowLight, ChristmasGlowGold))
    drawPath(pane, ChristmasCabinDark, style = ink(0.8f))
    val middle = area.center
    drawLine(ChristmasCabinDark, Offset(middle.x, area.top), Offset(middle.x, area.bottom), 0.6f)
    drawLine(ChristmasCabinDark, Offset(area.left, middle.y), Offset(area.right, middle.y), 0.6f)
    drawLine(
        ChristmasSnowLit,
        Offset(area.left - 0.8f, area.bottom + 0.8f),
        Offset(area.right + 0.8f, area.bottom + 0.8f),
        1.4f,
        StrokeCap.Round,
    )
}

private fun DrawScope.paintSmoke(x: Float, y: Float) {
    val smoke =
        Path().apply {
            moveTo(x, y)
            cubicTo(x - 6f, y - 8f, x + 7f, y - 13f, x + 2f, y - 22f)
            cubicTo(x - 2f, y - 29f, x + 7f, y - 33f, x + 5f, y - 41f)
        }
    val snow = ChristmasSnow
    drawPath(
        smoke,
        fade(y - 40f, y, snow.copy(alpha = 0f), snow.copy(alpha = 0.22f)),
        style = ink(3.6f),
    )
}

/**
 * A house seen from its corner: a gable of [gable] width faces the lane and the long side runs off
 * to the right, or to the left when [mirrored].
 */
private class House(
    val x: Float,
    val base: Float,
    val gable: Float,
    val side: Float,
    val wall: Float,
    val roof: Float,
    val paint: Color,
    val mirrored: Boolean = false,
    val chimney: Boolean = true,
)

private val Houses =
    listOf(
        House(46f, 163f, 18f, 20f, 15f, 14f, ChristmasForestFar, chimney = false),
        House(231f, 162f, 18f, 22f, 15f, 14f, ChristmasRibbonDeep, mirrored = true),
        House(68f, 180f, 27f, 29f, 22f, 21f, ChristmasRibbonDeep),
        House(190f, 180f, 27f, 31f, 22f, 21f, ChristmasCabinLight, mirrored = true),
    )

private fun DrawScope.paintHouse(house: House) {
    val left = house.x
    val corner = left + house.gable
    val right = corner + house.side
    val eave = house.base - house.wall
    val ridge = eave - house.roof
    val peak = left + house.gable / 2f
    val unit = house.wall / 22f
    withTransform({
        if (house.mirrored) scale(-1f, 1f, Offset((left + right) / 2f, 0f))
    }) {
        if (house.chimney) {
            val stack = peak + house.side * 0.62f
            paintSmoke(stack + 2.6f * unit, ridge - 6f * unit)
            drawRect(
                ChristmasBrick,
                Offset(stack, ridge - 5f * unit),
                Size(5.4f * unit, 12f * unit),
            )
            drawRoundRect(
                ChristmasSnowLit,
                Offset(stack - 0.8f * unit, ridge - 6.6f * unit),
                Size(7f * unit, 2.8f * unit),
                CornerRadius(1.4f * unit),
            )
        }
        val dim = lerp(house.paint, ChristmasSkyTop, 0.45f)
        drawRect(
            fade(eave, house.base, dim, lerp(dim, house.paint, 0.5f)),
            Offset(corner - 0.3f, eave - 1f),
            Size(house.side, house.wall + 1f),
        )
        drawPath(
            polygon(left, house.base, left, eave, peak, ridge, corner, eave, corner, house.base),
            fade(ridge, house.base, dim, house.paint),
        )
        paintHouseFront(house, peak, eave, unit)
        for (i in 0 until 2) {
            val x = corner + house.side * (0.16f + 0.4f * i)
            val top = eave + 7f * unit
            paintGlowingWindow(Rect(x, top, x + 6.4f * unit, top + 7.6f * unit))
        }
        paintSnowRoof(house, peak, eave, ridge)
    }
}

/** The gable: a door with a wreath, a window beside it and a round one under the roof. */
private fun DrawScope.paintHouseFront(house: House, peak: Float, eave: Float, unit: Float) {
    val door = Offset(house.x + 3.6f * unit, house.base - 14f * unit)
    val doorSize = Size(7.4f * unit, 14f * unit)
    drawRoundRect(ChristmasTreeMid, door, doorSize, CornerRadius(unit))
    drawRoundRect(ChristmasCabinDark, door, doorSize, CornerRadius(unit), ink(0.7f))
    val wreath = door + Offset(3.7f * unit, 4.6f * unit)
    drawCircle(ChristmasTreeNeedle, 1.8f * unit, wreath, style = ink(1.1f * unit))
    drawCircle(ChristmasBerry, 0.7f * unit, wreath + Offset(0f, 1.8f * unit))
    val x = house.x + 15f * unit
    paintGlowingWindow(Rect(x, house.base - 13f * unit, x + 7.4f * unit, house.base - 5f * unit))
    val attic = Offset(peak, eave - 5f * unit)
    christmasGlow(attic, 8f * unit, ChristmasGlowGold, 0.4f)
    drawCircle(ChristmasGold, 2.6f * unit, attic)
    drawCircle(ChristmasCabinDark, 2.6f * unit, attic, style = ink(0.7f))
}

/** Deep snow on the long slope, rolled over the eaves and the edges of the gable. */
private fun DrawScope.paintSnowRoof(house: House, peak: Float, eave: Float, ridge: Float) {
    val corner = house.x + house.gable
    val right = corner + house.side
    val drop = house.wall * 0.12f
    val slope =
        Path().apply {
            moveTo(peak, ridge - 1.4f)
            lineTo(right - house.gable * 0.42f, ridge - 1.4f)
            quadraticTo(right - house.gable * 0.3f, ridge - 1f, right - 1f, eave - 2f)
            quadraticTo(right + 3.4f, eave + drop, right + 1f, eave + drop)
            val folds = 4
            val step = (right + 1f - corner) / folds
            for (i in 1..folds) {
                val end = right + 1f - step * i
                quadraticTo(end + step / 2f, eave + drop * (1.6f + i % 2), end, eave + drop)
            }
            close()
        }
    drawPath(
        slope,
        fade(
            ridge,
            eave + drop * 2f,
            ChristmasSnowLit,
            ChristmasSnowShade,
            lerp(ChristmasSnowShade, ChristmasSnowDeep, 0.7f),
        ),
    )
    val verge =
        Path().apply {
            moveTo(house.x - 2.4f, eave + 2.4f)
            lineTo(peak, ridge)
            lineTo(corner + 1.6f, eave + 1.6f)
        }
    drawPath(verge, ChristmasSnowDeep, style = ink(house.wall * 0.19f))
    withTransform({ translate(0f, -0.7f) }) {
        drawPath(verge, ChristmasSnowLit, style = ink(house.wall * 0.14f))
    }
}

/** The church: a nave with tall windows, and a tower whose spire carries a gold star. */
private fun DrawScope.paintChurch() {
    val base = 172f
    val stone = lerp(ChristmasSnowDeep, ChristmasSkyMid, 0.45f)
    val shade = lerp(ChristmasSnowDeep, ChristmasSkyMid, 0.75f)
    drawRect(fade(132f, base, shade, stone), Offset(150f, 134f), Size(42f, base - 134f))
    for (i in 0 until 3) {
        val x = 157f + i * 11.6f
        paintGlowingWindow(Rect(x, 145f, x + 5f, 159f), arched = true)
    }
    val nave =
        Path().apply {
            moveTo(148f, 113f)
            lineTo(180f, 113f)
            quadraticTo(183f, 113f, 185f, 117f)
            lineTo(195f, 135f)
            quadraticTo(195f, 139f, 190f, 138f)
            quadraticTo(184f, 141f, 176f, 138f)
            quadraticTo(168f, 141f, 160f, 138f)
            quadraticTo(154f, 140f, 148f, 138f)
            close()
        }
    drawPath(nave, fade(113f, 140f, ChristmasSnowLit, ChristmasSnowShade, ChristmasSnowDeep))
    drawRect(
        Brush.horizontalGradient(
            listOf(lerp(stone, ChristmasSnowDeep, 0.5f), shade),
            startX = 128f,
            endX = 152f,
        ),
        Offset(128f, 104f),
        Size(24f, base - 104f),
    )
    // The spire, white with snow on the side the wind comes from.
    drawPath(polygon(126f, 105f, 140f, 60f, 154f, 105f), shade)
    drawPath(
        polygon(126f, 105f, 140f, 60f, 144f, 105f),
        fade(60f, 106f, ChristmasSnowLit, ChristmasSnowShade),
    )
    drawLine(ChristmasSnowLit, Offset(125.6f, 105f), Offset(154.4f, 105f), 3f, StrokeCap.Round)
    paintGlowingWindow(Rect(136.6f, 113f, 143.4f, 125f), arched = true)
    christmasGlow(Offset(140f, 138f), 9f, ChristmasGlowGold, 0.4f)
    drawCircle(ChristmasGold, 4f, Offset(140f, 138f))
    drawCircle(ChristmasCabinDark, 4f, Offset(140f, 138f), style = ink(0.9f))
    drawCircle(ChristmasCabinDark, 1.4f, Offset(140f, 138f), style = ink(0.6f))
    val door = Rect(134.6f, 154f, 145.4f, base)
    paintGlowingWindow(door, arched = true)
    val star = Offset(140f, 57f)
    christmasGlow(star, 16f, ChristmasGold, 0.55f)
    val rays =
        polygon(140f, 49f, 141.4f, 55.6f, 146f, 57f, 141.4f, 58.4f, 140f, 65f, 138.6f, 58.4f)
            .apply {
                moveTo(138.6f, 58.4f)
                lineTo(134f, 57f)
                lineTo(138.6f, 55.6f)
                lineTo(140f, 49f)
                close()
            }
    drawPath(rays, ChristmasWindowLight)
}

/** One tier of a snowy fir, [index] counting down from the tip of a tree of [height]. */
private class FirTier(val x: Float, base: Float, val height: Float, index: Int) {
    val top = base - height * (1f - 0.155f * index)
    val foot = base - height * (0.72f - 0.16f * index)
    val half = height * (0.12f + 0.052f * index)
    private val points = 4 + index

    /** The drooping lower edge, from -1 at the left tip to 1 at the right one. */
    private fun edge(t: Float) = Offset(x + half * t, foot - half * 0.16f * t * t)

    fun boughs(): Path =
        Path().apply {
            val right = edge(1f)
            moveTo(x, top)
            quadraticTo(x + half * 0.3f, foot - (foot - top) * 0.35f, right.x, right.y)
            for (k in 1..points) {
                val notch = edge(1f - 2f * (k - 0.5f) / points)
                val tip = edge(1f - 2f * k / points)
                lineTo(notch.x, notch.y - height * 0.03f)
                lineTo(tip.x, tip.y)
            }
            quadraticTo(x - half * 0.3f, foot - (foot - top) * 0.35f, x, top)
            close()
        }

    /** The snow lying on the boughs, which leaves their tips bare. */
    fun snow(random: Random): Path =
        Path().apply {
            val right = edge(1f)
            moveTo(x, top - 0.6f)
            quadraticTo(x + half * 0.3f, foot - (foot - top) * 0.4f, right.x, right.y)
            for (k in 1..points) {
                val dip = edge(1f - 2f * (k - 0.5f) / points)
                val end = edge(1f - 2f * k / points)
                val sink = height * (0.05f + random.nextFloat() * 0.035f)
                val rise = if (k == points) 0f else sink * 0.9f
                quadraticTo(dip.x, dip.y - sink * 1.7f, end.x, end.y - rise)
            }
            quadraticTo(x - half * 0.3f, foot - (foot - top) * 0.4f, x, top - 0.6f)
            close()
        }
}

/** A fir close by, its tiers weighed down with snow. */
private fun DrawScope.paintSnowyFir(x: Float, base: Float, height: Float, random: Random) {
    withTransform({ scale(1f, 0.24f, Offset(x, base)) }) {
        christmasGlow(Offset(x, base), height * 0.4f, ChristmasSnowDeep, 0.9f)
    }
    drawRect(
        ChristmasTreeTrunk,
        Offset(x - height * 0.03f, base - height * 0.1f),
        Size(height * 0.06f, height * 0.12f),
    )
    for (i in FIR_TIERS - 1 downTo 0) {
        val tier = FirTier(x, base, height, i)
        drawPath(tier.boughs(), fade(tier.top, tier.foot, ChristmasTreeDark, ChristmasTreeMid))
        drawPath(
            tier.snow(random),
            Brush.horizontalGradient(
                listOf(ChristmasSnowLit, ChristmasSnowShade, ChristmasSnowDeep),
                startX = x - tier.half,
                endX = x + tier.half,
            ),
            0.88f,
        )
    }
}

private fun DrawScope.paintVillageGround() {
    drawPath(
        hill(172f, 156f, 168f, 170f),
        fade(158f, 214f, ChristmasSnowDeep, lerp(ChristmasSnowDeep, ChristmasSnowNight, 0.6f)),
    )
}

/** The lane from the church door, trodden into the snow and lit by the windows along it. */
private fun DrawScope.paintLane() {
    val front =
        Path().apply {
            moveTo(0f, 190f)
            cubicTo(50f, 176f, 100f, 182f, 146f, 177f)
            cubicTo(200f, 182f, 250f, 176f, DRAWER_SCENE_W, 188f)
            lineTo(DRAWER_SCENE_W, DRAWER_SCENE_H)
            lineTo(0f, DRAWER_SCENE_H)
            close()
        }
    drawPath(
        front,
        fade(
            177f,
            226f,
            lerp(ChristmasSnowShade, ChristmasSnowDeep, 0.25f),
            ChristmasSnowDeep,
            ChristmasSnowNight,
        ),
    )
    val lane =
        Path().apply {
            moveTo(136f, 172f)
            cubicTo(134f, 184f, 156f, 188f, 150f, 200f)
            cubicTo(146f, 210f, 122f, 216f, 110f, 230f)
            lineTo(166f, 230f)
            cubicTo(172f, 216f, 180f, 206f, 172f, 196f)
            cubicTo(166f, 188f, 146f, 184f, 145f, 172f)
            close()
        }
    drawPath(lane, fade(172f, 222f, ChristmasWindowLight, ChristmasSnowLit), 0.42f)
    withTransform({ scale(1f, 0.26f, Offset(0f, 184f)) }) {
        christmasGlow(Offset(140f, 178f), 24f, ChristmasGlowGold, 0.75f)
        christmasGlow(Offset(90f, 190f), 38f, ChristmasGlowGold, 0.6f)
        christmasGlow(Offset(222f, 190f), 38f, ChristmasGlowGold, 0.6f)
        christmasGlow(Offset(181f, 292f), 44f, ChristmasGold, 0.6f)
    }
}

/** A cast-iron street lamp, with a bow and a cap of snow. */
private fun DrawScope.paintLamp(x: Float, base: Float) {
    val iron = ChristmasSurfaceLowest
    val head = base - 47f
    christmasGlow(Offset(x, head), 34f, ChristmasGlowGold, 0.55f)
    drawLine(iron, Offset(x, base), Offset(x, head + 5f), 1.9f, StrokeCap.Round)
    drawLine(iron, Offset(x, base), Offset(x, base - 9f), 3.4f, StrokeCap.Round)
    drawLine(iron, Offset(x - 5f, head + 10f), Offset(x + 5f, head + 10f), 1.2f, StrokeCap.Round)
    val glass =
        polygon(x - 3f, head + 6f, x - 4.6f, head - 5f, x + 4.6f, head - 5f, x + 3f, head + 6f)
    drawPath(glass, fade(head - 5f, head + 6f, ChristmasWindowLight, ChristmasGold))
    drawPath(glass, iron, style = ink(1f))
    drawPath(polygon(x - 5.6f, head - 5f, x, head - 10.4f, x + 5.6f, head - 5f), iron)
    drawArc(
        ChristmasSnowLit,
        180f,
        180f,
        useCenter = true,
        topLeft = Offset(x - 5.4f, head - 11f),
        size = Size(10.8f, 9f),
    )
    val bow = Offset(x, head + 14f)
    drawCircle(ChristmasTreeLight, 3.2f, bow, style = ink(2f))
    drawCircle(ChristmasBerry, 1f, bow + Offset(-2.6f, 1.8f))
    drawCircle(ChristmasBerry, 1f, bow + Offset(2.6f, 1.8f))
    drawCircle(ChristmasRibbonRed, 1.3f, bow + Offset(0f, 3.2f))
    drawOval(ChristmasSnowShade, Offset(x - 6f, base - 2f), Size(12f, 4f))
}

private fun DrawScope.paintSnowman(x: Float, base: Float) {
    fun ball(y: Float, radius: Float) =
        drawCircle(
            Brush.radialGradient(
                listOf(ChristmasSnowLit, ChristmasSnowShade, ChristmasSnowDeep),
                center = Offset(x + radius * 0.4f, y - radius * 0.4f),
                radius = radius * 1.7f,
            ),
            radius,
            Offset(x, y),
        )
    drawOval(ChristmasSnowNight, Offset(x - 9f, base - 2f), Size(18f, 4f), 0.4f)
    drawLine(ChristmasTreeTrunk, Offset(x - 4f, base - 13f), Offset(x - 11f, base - 18f), 0.9f)
    drawLine(ChristmasTreeTrunk, Offset(x + 4f, base - 13f), Offset(x + 11f, base - 17f), 0.9f)
    ball(base - 5f, 6.4f)
    ball(base - 13f, 4.8f)
    ball(base - 20f, 3.7f)
    val coal = ChristmasSurfaceLowest
    drawCircle(coal, 0.5f, Offset(x - 0.6f, base - 21f))
    drawCircle(coal, 0.5f, Offset(x + 1.8f, base - 21f))
    drawCircle(coal, 0.5f, Offset(x + 0.8f, base - 12f))
    drawPath(
        polygon(x + 0.6f, base - 20.2f, x + 5f, base - 19f, x + 0.6f, base - 18.8f),
        CarrotOrange,
    )
    val scarf =
        Path().apply {
            moveTo(x - 3.4f, base - 17.2f)
            quadraticTo(x, base - 15.6f, x + 3.4f, base - 17.2f)
            moveTo(x - 1.8f, base - 16.4f)
            lineTo(x - 2.8f, base - 11f)
        }
    drawPath(scarf, ChristmasRibbonRed, style = ink(1.8f))
    drawRect(coal, Offset(x - 2.4f, base - 28f), Size(4.8f, 5f))
    drawLine(coal, Offset(x - 4.2f, base - 23.2f), Offset(x + 4.2f, base - 23.2f), 1.1f)
    drawLine(
        ChristmasRibbonRed,
        Offset(x - 2.4f, base - 24.2f),
        Offset(x + 2.4f, base - 24.2f),
        1f,
    )
}

private val CarrotOrange = Color(0xFFF08A3C)

private fun DrawScope.paintSnowfall() {
    val random = Random(VILLAGE_SEED + 4)
    for (i in 0 until 60) {
        val at = Offset(random.nextFloat() * DRAWER_SCENE_W, 20f + random.nextFloat() * 196f)
        val depth = random.nextFloat() * random.nextFloat()
        drawCircle(ChristmasSnow, 0.5f + depth * 1.3f, at, 0.3f + depth * 0.4f)
    }
}

internal fun DrawScope.paintChristmasVillage() {
    val random = Random(VILLAGE_SEED + 3)
    paintNightSky()
    paintSleigh()
    paintFarHills()
    paintVillageGround()
    paintHouse(Houses[0])
    paintHouse(Houses[1])
    paintSnowyFir(112f, 170f, 36f, random)
    paintSnowyFir(203f, 168f, 34f, random)
    paintChurch()
    paintLane()
    vignette(Offset(146f, 96f), Size(182f, 134f), solid = 0.7f)
    paintHouse(Houses[2])
    paintHouse(Houses[3])
    paintSnowyFir(56f, 188f, 48f, random)
    paintSnowyFir(260f, 191f, 57f, random)
    paintSnowyFir(35f, 196f, 72f, random)
    paintSnowyFir(276f, 194f, 36f, random)
    paintLamp(181f, 208f)
    paintSnowman(101f, 205f)
    paintSnowfall()
}

/**
 * A snowed-in village at night in the tab drawer's free space, painted once per size. See
 * [DrawerStillScene].
 */
@Composable
internal fun ChristmasDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    DrawerStillScene(availableTopOffsetPx, modifier) { scene ->
        paintedDrawerScene(scene, SceneFade(sides = 20f, top = 26f, foot = 12f)) {
            paintChristmasVillage()
        }
    }
}
