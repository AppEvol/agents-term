package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Garden Tea theme's drawer picture: the cottage the Connect hero's rose arch might lead to. It
 * has a thatched roof and roses round the door; in front are a picket fence, foxgloves and lavender,
 * and an iron table laid for two.
 */

private const val GARDEN_SEED = 1862
private const val UP = -(PI / 2.0).toFloat()

private fun ink(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun wash(top: Float, bottom: Float, from: Color, to: Color): Brush =
    Brush.verticalGradient(listOf(from, to), startY = top, endY = bottom)

private fun DrawScope.fillAndLine(path: Path, fill: Brush, line: Color, width: Float = 0.5f) {
    drawPath(path, fill)
    drawPath(path, line, style = ink(width))
}

/** Afternoon light, and round watercolor trees behind the cottage. */
private fun DrawScope.paintOrchard() {
    val sun = Offset(146f, 112f)
    drawCircle(
        Brush.radialGradient(
            0f to GardenTeaHeroSky,
            0.5f to GardenTeaHeroSky.copy(alpha = 0.7f),
            1f to GardenTeaHeroSky.copy(alpha = 0f),
            center = sun,
            radius = 128f,
        ),
        128f,
        sun,
    )
    val random = Random(GARDEN_SEED)
    val crowns =
        listOf(
            Rect(Offset(52f, 116f), 32f),
            Rect(Offset(214f, 112f), 36f),
            Rect(Offset(80f, 98f), 24f),
            Rect(Offset(248f, 140f), 25f),
            Rect(Offset(38f, 146f), 22f),
        )
    for (crown in crowns) {
        for (layer in 0 until 3) {
            val leaves = Path()
            leaves.addOval(Rect(crown.center - Offset(0f, layer * 4f), crown.width * 0.36f))
            for (i in 0 until 26) {
                val a = random.nextFloat() * 2f * PI.toFloat()
                val reach = crown.width / 2f * (0.35f + 0.6f * random.nextFloat())
                val at = crown.center + Offset(cos(a) * reach, sin(a) * reach * 0.9f - layer * 4f)
                leaves.addOval(Rect(at, 4f + random.nextFloat() * 6f))
            }
            val color = lerp(GardenTeaHeroFoliageMid, GardenTeaHeroTree, 0.35f + layer * 0.3f)
            drawPath(leaves, color, 0.34f)
        }
    }
}

private fun DrawScope.paintLawn() {
    val lawn =
        Path().apply {
            moveTo(0f, 176f)
            cubicTo(60f, 164f, 110f, 170f, 150f, 169f)
            cubicTo(200f, 168f, 250f, 164f, DRAWER_SCENE_W, 174f)
            lineTo(DRAWER_SCENE_W, DRAWER_SCENE_H)
            lineTo(0f, DRAWER_SCENE_H)
            close()
        }
    val near = lerp(GardenTeaHeroTree, GardenTeaHeroFoliageLight, 0.5f)
    drawPath(lawn, wash(166f, 224f, lerp(GardenTeaHeroTree, GardenTeaHeroSky, 0.3f), near))
    val random = Random(GARDEN_SEED + 1)
    val blades = Path()
    for (i in 0 until 170) {
        val x = random.nextFloat() * DRAWER_SCENE_W
        val y = 178f + random.nextFloat() * 46f
        blades.moveTo(x, y)
        blades.lineTo(x + random.nextFloat() * 2f - 1f, y - 2f - random.nextFloat() * 2.4f)
    }
    drawPath(blades, GardenTeaHeroFoliageMid, 0.6f, ink(0.5f))
}

/** Flagstones from the door to the gate and on towards the viewer. */
private fun DrawScope.paintPath() {
    val path =
        Path().apply {
            moveTo(119f, 173f)
            cubicTo(119f, 188f, 122f, 200f, 104f, 230f)
            lineTo(160f, 230f)
            cubicTo(146f, 204f, 136f, 188f, 134f, 173f)
            close()
        }
    drawPath(path, wash(173f, 226f, GardenTeaHeroCreamSoft, GardenTeaBiscuit))
    val joints = Path()
    var y = 177f
    var row = 0
    while (y < 226f) {
        val t = (y - 173f) / 55f
        val left = 119f - 13f * t * t
        val right = 134f + 23f * t
        joints.moveTo(left, y)
        joints.quadraticTo((left + right) / 2f, y + 1.4f, right, y)
        val gap = 4.4f + t * 6f
        val split = left + (right - left) * (if (row % 2 == 0) 0.38f else 0.64f)
        joints.moveTo(split, y + 0.8f)
        joints.lineTo(split + 0.4f, y + gap + 0.6f)
        y += gap
        row++
    }
    drawPath(joints, GardenTeaGilt, 0.6f, ink(0.6f))
}

private fun DrawScope.paintCottageWindow(area: Rect) {
    drawRect(
        Brush.linearGradient(
            listOf(GardenTeaSageMist, GardenTeaHeroSky),
            start = area.topLeft,
            end = area.bottomRight,
        ),
        area.topLeft,
        area.size,
    )
    val lattice = Path()
    for (i in 1..3) {
        val x = area.left + area.width * i / 4f
        lattice.moveTo(x, area.top)
        lattice.lineTo(x, area.bottom)
    }
    for (i in 1..2) {
        val y = area.top + area.height * i / 3f
        lattice.moveTo(area.left, y)
        lattice.lineTo(area.right, y)
    }
    drawPath(lattice, GardenTeaPorcelainLowest, style = ink(0.7f))
    drawRect(GardenTeaHeroChinaTrim, area.topLeft, area.size, style = ink(2f))
    drawRect(GardenTeaPorcelainLowest, area.topLeft, area.size, style = ink(1.2f))
}

private fun DrawScope.paintShutter(left: Float, top: Float, width: Float, height: Float) {
    drawRect(GardenTeaHeroArchIron, Offset(left, top), Size(width, height))
    val slats = Path()
    for (i in 1..5) {
        slats.moveTo(left + 1f, top + height * i / 6f)
        slats.lineTo(left + width - 1f, top + height * i / 6f)
    }
    drawPath(slats, GardenTeaHeroArchShade, 0.7f, ink(0.5f))
    drawRect(GardenTeaHeroArchShade, Offset(left, top), Size(width, height), style = ink(0.6f))
}

/** A trough of roses under a window. */
private fun DrawScope.paintWindowBox(left: Float, right: Float, top: Float, random: Random) {
    drawRect(GardenTeaHeroSconeCrust, Offset(left, top), Size(right - left, 4f), 0.75f)
    paintLeafCluster(Offset((left + right) / 2f, top), Size(right - left, 4f), 22, 3.6f, random)
    val paints = listOf(PinkRose, CreamRose, BlushRose)
    for (i in 0 until 5) {
        val x = left + (right - left) * (0.1f + 0.2f * i)
        paintRose(Offset(x, top - 0.6f - i % 2 * 1.4f), 2.1f, paints[i % 3], i * 0.8f)
    }
}

/** Loose leaves over [spread] around [center], from the shaded ones to those in the light. */
private fun DrawScope.paintLeafCluster(
    center: Offset,
    spread: Size,
    count: Int,
    length: Float,
    random: Random,
) {
    for (i in 0 until count) {
        val at =
            center +
                Offset(
                    (random.nextFloat() - 0.5f) * spread.width,
                    (random.nextFloat() - 0.5f) * spread.height,
                )
        val leaf = Path()
        val size = length * (0.75f + random.nextFloat() * 0.5f)
        leaf.addLeaf(at, random.nextFloat() * 2f * PI.toFloat(), size, size * 0.28f)
        val light = i / count.toFloat()
        drawPath(leaf, lerp(GardenTeaHeroFoliageDark, GardenTeaHeroFoliageLight, light))
        drawPath(leaf, GardenTeaHeroFoliageLine, 0.35f, ink(0.25f))
    }
}

private fun DrawScope.paintWalls() {
    drawRect(
        Brush.horizontalGradient(
            listOf(GardenTeaPorcelainLowest, GardenTeaHeroCreamSoft, GardenTeaLinenDeep),
            startX = 72f,
            endX = 182f,
        ),
        Offset(72f, 116f),
        Size(110f, 57f),
    )
    // The thatch shades the top of the wall.
    drawRect(
        wash(
            127f,
            142f,
            GardenTeaHeroChinaTrim.copy(alpha = 0.35f),
            GardenTeaHeroChinaTrim.copy(alpha = 0f),
        ),
        Offset(72f, 127f),
        Size(110f, 15f),
    )
    val random = Random(GARDEN_SEED + 2)
    for (i in 0 until 34) {
        val x = 72f + random.nextFloat() * 106f
        val y = 166f + random.nextFloat() * 5f
        drawOval(GardenTeaGilt, Offset(x, y), Size(4.4f, 2.4f), 0.4f)
    }
    drawRect(GardenTeaHeroChinaTrim, Offset(72f, 116f), Size(110f, 57f), 0.5f, ink(0.6f))
}

private fun DrawScope.paintDoor() {
    val door =
        Path().apply {
            moveTo(118f, 174f)
            lineTo(118f, 147f)
            cubicTo(118f, 136f, 135f, 136f, 135f, 147f)
            lineTo(135f, 174f)
            close()
        }
    fillAndLine(
        door,
        wash(138f, 174f, GardenTeaHeroArchShade, GardenTeaHeroFoliageDark),
        GardenTeaSage,
    )
    val boards = Path()
    for (i in 1..3) {
        boards.moveTo(118f + i * 4.25f, 141f)
        boards.lineTo(118f + i * 4.25f, 173f)
    }
    drawPath(boards, GardenTeaSage, 0.6f, ink(0.5f))
    drawCircle(GardenTeaHeroSky, 2.6f, Offset(126.5f, 147f))
    drawCircle(GardenTeaSage, 2.6f, Offset(126.5f, 147f), style = ink(0.6f))
    drawCircle(GardenTeaGiltLight, 0.9f, Offset(131.6f, 159f))
    drawRect(GardenTeaLinenDeep, Offset(115f, 172.6f), Size(23f, 2.6f))
}

private fun DrawScope.paintChimneyStack() {
    val smoke =
        Path().apply {
            moveTo(156f, 52f)
            cubicTo(150f, 45f, 163f, 40f, 157f, 32f)
            cubicTo(153f, 26f, 162f, 22f, 160f, 15f)
        }
    drawPath(
        smoke,
        wash(16f, 52f, GardenTeaSageMist.copy(alpha = 0f), GardenTeaSageMist.copy(alpha = 0.4f)),
        style = ink(3.4f),
    )
    val brick = lerp(GardenTeaRosebud, GardenTeaHeroSconeCrust, 0.45f)
    drawRect(
        Brush.horizontalGradient(
            listOf(lerp(brick, Color.White, 0.35f), brick),
            startX = 149f,
            endX = 163f,
        ),
        Offset(149f, 58f),
        Size(14f, 28f),
    )
    val courses = Path()
    for (i in 1..5) {
        courses.moveTo(149f, 58f + i * 4f)
        courses.lineTo(163f, 58f + i * 4f)
        val x = if (i % 2 == 0) 153.6f else 158.4f
        courses.moveTo(x, 58f + i * 4f)
        courses.lineTo(x, 62f + i * 4f)
    }
    drawPath(courses, GardenTeaHeroCreamSoft, 0.8f, ink(0.5f))
    drawRect(brick, Offset(147.4f, 56f), Size(17.2f, 3f))
    drawRect(GardenTeaHeroSconeCrust, Offset(153f, 51f), Size(6f, 5f))
}

/** The roof's outline: hipped ends, and eaves that lift like an eyebrow over the attic window. */
private fun thatch(): Path =
    Path().apply {
        moveTo(90f, 75f)
        quadraticTo(127f, 71f, 164f, 75f)
        cubicTo(174f, 88f, 184f, 108f, 192f, 124f)
        quadraticTo(190f, 129f, 184f, 128.6f)
        quadraticTo(164f, 131f, 147f, 128f)
        cubicTo(141f, 124f, 141f, 102f, 127f, 102f)
        cubicTo(113f, 102f, 113f, 124f, 107f, 128f)
        quadraticTo(88f, 131f, 70f, 128.6f)
        quadraticTo(64f, 129f, 62f, 124f)
        cubicTo(70f, 108f, 80f, 88f, 90f, 75f)
        close()
    }

private fun DrawScope.paintThatch() {
    val straw = lerp(GardenTeaGiltLight, GardenTeaHeroScone, 0.4f)
    val roof = thatch()
    drawPath(roof, wash(73f, 130f, straw, lerp(GardenTeaGilt, straw, 0.25f)))
    val random = Random(GARDEN_SEED + 3)
    val dark = Path()
    val light = Path()
    for (i in 0 until 420) {
        val t = random.nextFloat()
        val across = random.nextFloat() * 2f - 1f
        val y = 79f + 44f * t
        val x = 127f + across * (36f + 26f * t)
        // Straw parts round the attic window.
        if (abs(x - 127f) < 17f && y > 95f) continue
        val strands = if (random.nextFloat() < 0.6f) dark else light
        val length = 3f + random.nextFloat() * 4f
        strands.moveTo(x, y)
        strands.lineTo(x + across * length * 0.55f, y + length)
    }
    drawPath(dark, GardenTeaGold, 0.32f, ink(0.45f))
    drawPath(light, GardenTeaPorcelainLowest, 0.6f, ink(0.45f))
    drawPath(roof, GardenTeaGold, 0.6f, ink(0.7f))
    // A block-cut ridge, pinned down with hazel.
    val ridge =
        Path().apply {
            moveTo(88f, 75f)
            quadraticTo(127f, 69f, 166f, 75f)
            lineTo(170f, 84f)
            for (i in 0 until 7) {
                val x = 170f - i * 12.3f
                quadraticTo(x - 3f, 89f, x - 6.1f, 88f)
                quadraticTo(x - 9f, 87.6f, x - 12.3f, 83.6f)
            }
            close()
        }
    fillAndLine(
        ridge,
        wash(72f, 89f, GardenTeaHeroCreamSoft, straw),
        GardenTeaGold.copy(alpha = 0.6f),
    )
    val pins = Path()
    for (i in 0 until 12) {
        val x = 91f + i * 6f
        pins.moveTo(x, 77f)
        pins.lineTo(x + 6f, 81.4f)
        pins.moveTo(x + 6f, 77f)
        pins.lineTo(x, 81.4f)
    }
    drawPath(pins, GardenTeaGold, 0.5f, ink(0.5f))
}

private fun DrawScope.paintCottage() {
    val random = Random(GARDEN_SEED + 4)
    paintChimneyStack()
    paintWalls()
    drawRect(GardenTeaHeroCreamSoft, Offset(114f, 104f), Size(26f, 23f))
    paintCottageWindow(Rect(119.5f, 108f, 134.5f, 121f))
    paintThatch()
    paintDoor()
    for (left in floatArrayOf(84f, 150f)) {
        paintCottageWindow(Rect(left, 138f, left + 18f, 154f))
        paintShutter(left - 7.4f, 137f, 5.6f, 18f)
        paintShutter(left + 19.8f, 137f, 5.6f, 18f)
        paintWindowBox(left - 2f, left + 20f, 156.6f, random)
    }
    paintDoorRoses(random)
}

/** A rose trained up one side of the door, over its arch and along under the eaves. */
private fun DrawScope.paintDoorRoses(random: Random) {
    val steps = 26
    for (i in 0..steps) {
        val a = PI.toFloat() * (1f + i / steps.toFloat())
        val at = Offset(126.5f + cos(a) * 12.6f, 144f + sin(a) * 11f)
        paintLeafCluster(at, Size(5f, 5f), 4, 4f, random)
    }
    for (i in 0..8) {
        for (x in floatArrayOf(113.6f, 139.4f)) {
            paintLeafCluster(Offset(x, 145f + i * 3.4f), Size(5f, 5f), 4, 4f, random)
        }
    }
    val paints = listOf(PinkRose, BlushRose, CreamRose)
    for (i in 0 until 9) {
        val a = PI.toFloat() * (1f + i / 8f)
        val at = Offset(126.5f + cos(a) * 13f, 145f + sin(a) * 12f)
        paintRose(at, 2.5f + i % 3 * 0.5f, paints[i % 3], i * 1.1f)
    }
    for (i in 0 until 6) {
        val x = if (i % 2 == 0) 113.4f else 139.6f
        paintRose(Offset(x + i % 3 - 1f, 151f + i * 3.7f), 2.6f, paints[(i + 1) % 3], i * 0.7f)
    }
}

private fun DrawScope.paintFence(from: Float, to: Float) {
    val rails = Path()
    for (y in floatArrayOf(187f, 197f)) rails.addRect(Rect(from, y, to, y + 2.6f))
    val line = GardenTeaHeroChinaTrim.copy(alpha = 0.6f)
    fillAndLine(rails, wash(186f, 200f, GardenTeaPorcelainLowest, GardenTeaLinenDeep), line)
    val pickets = Path()
    var x = from + 1f
    while (x + 5f <= to) {
        pickets.moveTo(x, 204f)
        pickets.lineTo(x, 183f)
        pickets.quadraticTo(x + 0.4f, 181f, x + 2.5f, 178.6f)
        pickets.quadraticTo(x + 4.6f, 181f, x + 5f, 183f)
        pickets.lineTo(x + 5f, 204f)
        pickets.close()
        x += 8.6f
    }
    fillAndLine(pickets, wash(178f, 204f, Color.White, GardenTeaPorcelainLow), line)
}

/** A spire of bells, large at its foot and in bud at its tip. */
private fun DrawScope.paintFoxglove(
    x: Float,
    base: Float,
    height: Float,
    lean: Float,
    paint: RosePaint,
) {
    fun stem(t: Float) = Offset(x + lean * t * t, base - height * t)
    val leaves = Path()
    for (i in 0 until 7) {
        val angle = UP + (i - 3) * 0.42f
        leaves.addLeaf(Offset(x, base), angle, height * (0.3f - 0.02f * (i % 3)), height * 0.05f)
    }
    fillAndLine(
        leaves,
        wash(base - height * 0.3f, base, GardenTeaHeroFoliageMid, GardenTeaHeroFoliageDark),
        GardenTeaHeroFoliageLine.copy(alpha = 0.5f),
        0.35f,
    )
    val stalk = Path().apply { moveTo(x, base) }
    for (i in 1..10) stem(i / 10f).let { stalk.lineTo(it.x, it.y) }
    drawPath(stalk, GardenTeaHeroFoliageDark, style = ink(1.3f))
    val rows = (height / 6.8f).toInt()
    for (row in rows downTo 0) {
        val t = 0.34f + 0.64f * row / rows
        val size = 10.4f * (1f - 0.76f * row / rows)
        for (side in intArrayOf(-1, 1, 0)) {
            if (side == 0 && row % 2 == 1) continue
            paintBell(stem(t) + Offset(side * size * 0.12f, side * 0.7f), size, side, paint)
        }
    }
}

/** One foxglove bell hanging from [at], to the left or right, or facing the viewer. */
private fun DrawScope.paintBell(at: Offset, size: Float, side: Int, paint: RosePaint) {
    withTransform({
        translate(at.x, at.y)
        rotate(side * -44f, Offset.Zero)
    }) {
        val w = size * 0.34f
        val bell =
            Path().apply {
                moveTo(-w * 0.35f, 0f)
                cubicTo(-w * 1.1f, size * 0.3f, -w * 0.7f, size * 0.7f, -w * 1.25f, size * 0.95f)
                quadraticTo(0f, size * 1.2f, w * 1.25f, size * 0.95f)
                cubicTo(w * 0.7f, size * 0.7f, w * 1.1f, size * 0.3f, w * 0.35f, 0f)
                close()
            }
        fillAndLine(
            bell,
            wash(0f, size, lerp(paint.soft, paint.deep, 0.75f), paint.soft),
            paint.line.copy(alpha = 0.5f),
            0.35f,
        )
        val mouth = Rect(-w * 0.95f, size * 0.82f, w * 0.95f, size * 1.08f)
        drawOval(lerp(paint.deep, paint.line, 0.35f), mouth.topLeft, mouth.size, 0.75f)
    }
}

private fun DrawScope.paintLavender(x: Float, base: Float, height: Float, random: Random) {
    val stems = Path()
    val dark = Path()
    val light = Path()
    for (i in 0 until 11) {
        val lean = (i - 5) / 5f
        val reach = height * (1f - 0.22f * lean * lean) * (0.8f + random.nextFloat() * 0.26f)
        val tip = Offset(x + lean * height * 0.56f, base - reach)
        stems.moveTo(x + lean * 3f, base)
        stems.quadraticTo(x + lean * height * 0.2f, base - reach * 0.6f, tip.x, tip.y)
        for (k in 0 until 7) {
            val y = tip.y + k * 1.7f
            val center = tip.x - lean * k * 0.55f
            val r = 0.75f + 0.12f * minOf(k, 4)
            val florets = if ((k + i) % 2 == 0) dark else light
            florets.addOval(Rect(center - r * 1.25f, y - r, center + 0.2f, y + r))
            florets.addOval(Rect(center - 0.2f, y - r - 0.5f, center + r * 1.25f, y + r - 0.5f))
        }
    }
    drawPath(stems, GardenTeaHeroFoliageMid, style = ink(0.7f))
    drawPath(dark, lerp(GardenTeaLavenderPlum, Color.White, 0.28f))
    drawPath(light, lerp(GardenTeaLavenderPlum, GardenTeaBarAccent, 0.68f))
}

private const val TABLE_X = 236f
private const val TABLE_TOP = 168f

/** A round wrought-iron table with a cake stand between two cups of tea. */
private fun DrawScope.paintTeaTable() {
    drawOval(
        GardenTeaHeroFoliageDark,
        Offset(TABLE_X - 30f, 207f),
        Size(60f, 9f),
        alpha = 0.28f,
    )
    val iron = Path()
    for (side in intArrayOf(-1, 1)) {
        iron.moveTo(TABLE_X + side * 26f, TABLE_TOP + 5f)
        iron.cubicTo(
            TABLE_X + side * 24f,
            TABLE_TOP + 20f,
            TABLE_X + side * 2f,
            TABLE_TOP + 20f,
            TABLE_X + side * 6f,
            TABLE_TOP + 30f,
        )
        iron.cubicTo(
            TABLE_X + side * 10f,
            TABLE_TOP + 38f,
            TABLE_X + side * 20f,
            TABLE_TOP + 36f,
            TABLE_X + side * 24f,
            TABLE_TOP + 43f,
        )
        // A scroll fills the corner between the leg and the top.
        iron.moveTo(TABLE_X + side * 3f, TABLE_TOP + 7f)
        iron.cubicTo(
            TABLE_X + side * 4f,
            TABLE_TOP + 18f,
            TABLE_X + side * 17f,
            TABLE_TOP + 16f,
            TABLE_X + side * 14f,
            TABLE_TOP + 10f,
        )
        iron.quadraticTo(
            TABLE_X + side * 11f,
            TABLE_TOP + 7f,
            TABLE_X + side * 9.6f,
            TABLE_TOP + 11f,
        )
    }
    iron.moveTo(TABLE_X, TABLE_TOP + 6f)
    iron.lineTo(TABLE_X, TABLE_TOP + 44f)
    drawPath(iron, GardenTeaHeroFoliageDark, style = ink(2.6f))
    drawPath(iron, GardenTeaHeroArchIron, style = ink(1.3f))
    val top = Rect(TABLE_X - 35f, TABLE_TOP - 8f, TABLE_X + 35f, TABLE_TOP + 8f)
    paintLace(top)
    withTransform({
        translate(TABLE_X - 77f * 0.86f, TABLE_TOP - 96f * 0.86f)
        scale(0.86f, 0.86f, Offset.Zero)
    }) {
        paintSconeStand()
    }
    for (x in floatArrayOf(-23f, 23f)) {
        withTransform({
            translate(TABLE_X + x, TABLE_TOP + 2.6f)
            scale(if (x < 0f) -0.56f else 0.56f, 0.56f, Offset.Zero)
            translate(-29f, -93f)
        }) {
            paintTeacup()
        }
    }
}

/** The lace cloth on the table: its top, and a scalloped edge that hangs over the rim. */
private fun DrawScope.paintLace(top: Rect) {
    val scallops = 9
    fun rim(t: Float): Offset {
        val a = PI.toFloat() * t
        return Offset(
            top.center.x + cos(a) * top.width / 2f,
            top.center.y + sin(a) * top.height / 2f,
        )
    }
    val fall =
        Path().apply {
            moveTo(top.right, top.center.y)
            for (i in 0 until scallops) {
                val mid = rim((i + 0.5f) / scallops)
                val end = rim((i + 1f) / scallops)
                val drop = if (i == scallops - 1) 0f else 5f
                quadraticTo(mid.x, mid.y + 11f, end.x, end.y + drop)
            }
            close()
        }
    val line = GardenTeaHeroChinaTrim.copy(alpha = 0.55f)
    fillAndLine(
        fall,
        wash(top.center.y, top.bottom + 9f, GardenTeaPorcelainLowest, GardenTeaHeroChinaShade),
        line,
    )
    for (i in 0 until scallops) {
        val eyelet = rim((i + 0.5f) / scallops) + Offset(0f, 3.6f)
        drawCircle(GardenTeaRosebud, 0.8f, eyelet, 0.8f)
    }
    drawOval(GardenTeaPorcelainLowest, top.topLeft, top.size)
    drawOval(line, top.topLeft, top.size, style = ink(0.5f))
}

private fun DrawScope.paintButterfly(x: Float, y: Float, turn: Float, color: Color) {
    withTransform({
        translate(x, y)
        rotate(turn, Offset.Zero)
    }) {
        val wings = Path()
        for (side in intArrayOf(-1, 1)) {
            wings.addLeaf(Offset.Zero, UP + side * 0.85f, 6.4f, 2.4f)
            wings.addLeaf(Offset.Zero, UP + side * 1.9f, 4.4f, 1.8f)
        }
        fillAndLine(wings, wash(-6f, 3f, lerp(color, Color.White, 0.5f), color), color, 0.4f)
        drawLine(GardenTeaInkMuted, Offset(0f, -2f), Offset(0f, 2.4f), 0.8f, StrokeCap.Round)
    }
}

private val BlueBell =
    RosePaint(
        lerp(GardenTeaDelphinium, Color.White, 0.72f),
        lerp(GardenTeaDelphinium, Color.White, 0.52f),
        GardenTeaDelphinium,
    )

private fun DrawScope.paintBorders() {
    val random = Random(GARDEN_SEED + 5)
    paintFoxglove(58f, 208f, 62f, 2f, CreamRose)
    paintFoxglove(26f, 208f, 78f, -4f, BlushRose)
    paintFoxglove(42f, 212f, 98f, 3f, PinkRose)
    paintLavender(74f, 213f, 30f, random)
    paintLavender(98f, 217f, 27f, random)
    paintLavender(162f, 216f, 28f, random)
    paintLavender(186f, 214f, 31f, random)
    paintLeafCluster(Offset(28f, 210f), Size(46f, 12f), 70, 6.4f, random)
    paintLeafCluster(Offset(272f, 210f), Size(30f, 14f), 60, 6.4f, random)
    paintRose(Offset(20f, 206f), 5f, CreamRose, 0.4f)
    paintRose(Offset(34f, 212f), 4.4f, PinkRose, 1.1f)
    paintRose(Offset(270f, 208f), 5f, PinkRose, 0.2f)
    paintRose(Offset(260f, 213f), 3.8f, BlushRose, 1.4f)
}

internal fun DrawScope.paintGardenTeaCottage() {
    paintOrchard()
    paintLawn()
    paintPath()
    vignette(Offset(146f, 104f), Size(168f, 126f), solid = 0.7f)
    paintCottage()
    paintFoxglove(272f, 200f, 76f, 3f, BlueBell)
    paintFoxglove(258f, 198f, 58f, -2f, BlushRose)
    paintFence(16f, 111f)
    paintFence(145f, 278f)
    paintTeaTable()
    paintBorders()
    paintButterfly(206f, 92f, 24f, GardenTeaRosebud)
    paintButterfly(72f, 62f, -28f, lerp(GardenTeaDelphinium, Color.White, 0.45f))
}

/**
 * A thatched cottage and its tea garden in the tab drawer's free space, painted once per size. See
 * [DrawerStillScene].
 */
@Composable
internal fun GardenTeaDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    DrawerStillScene(availableTopOffsetPx, modifier) { scene ->
        paintedDrawerScene(scene, SceneFade(sides = 14f, top = 20f, foot = 12f)) {
            paintGardenTeaCottage()
        }
    }
}
