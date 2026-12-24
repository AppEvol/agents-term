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
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The Garden Tea theme's Connect hero: an afternoon tea under a climbing-rose arch. The scene is
 * painted in its own units (SCENE_W x SCENE_H, anchored to the card's bottom right) into a bitmap,
 * once per card size. Only the steam is drawn each frame, so the art can be as detailed as it
 * likes without costing anything while it animates.
 */

private const val STEAM_FPS = 30f
private const val FOLIAGE_SEED = 1840
private const val SCENE_W = 92f
private const val SCENE_H = 100f

/**
 * The widest share of the card the scene may take, which leaves the title room on narrow phones.
 */
private const val SCENE_MAX_WIDTH_FRAC = 0.325f
private const val LEAF_COUNT = 340

private const val ARCH_CX = 45f
private const val ARCH_CY = 43f
private const val VINE_R = 33f
private const val RAIL_R = 25f
private const val TABLE_Y = 86f
private const val CUP_X = 29f
private const val STAND_X = 77f

internal class RosePaint(val soft: Color, val deep: Color, val line: Color)

internal val PinkRose =
    RosePaint(GardenTeaHeroRoseSoft, GardenTeaHeroRoseDeep, GardenTeaHeroRoseLine)
internal val CreamRose =
    RosePaint(GardenTeaHeroCreamSoft, GardenTeaHeroCreamDeep, GardenTeaHeroCreamLine)
internal val BlushRose =
    RosePaint(GardenTeaHeroBlushSoft, GardenTeaHeroBlushDeep, GardenTeaHeroRoseLine)

private class ArchRose(val x: Float, val y: Float, val radius: Float, val paint: RosePaint)

private val ArchRoses =
    listOf(
        ArchRose(9f, 78f, 5.6f, BlushRose),
        ArchRose(18f, 68f, 5.8f, CreamRose),
        ArchRose(9f, 57f, 6.4f, PinkRose),
        ArchRose(17f, 46f, 3.6f, BlushRose),
        ArchRose(9f, 35f, 6.4f, CreamRose),
        ArchRose(18f, 23f, 4.4f, PinkRose),
        ArchRose(17f, 12f, 5.8f, CreamRose),
        ArchRose(31f, 9f, 6.4f, BlushRose),
        ArchRose(45f, 6f, 5.4f, CreamRose),
        ArchRose(58f, 7f, 5.6f, PinkRose),
        ArchRose(70f, 13f, 6.4f, CreamRose),
        ArchRose(80f, 21f, 6.8f, PinkRose),
        ArchRose(73f, 31f, 4.2f, BlushRose),
        ArchRose(82f, 36f, 6.2f, CreamRose),
        ArchRose(75f, 46f, 4.4f, PinkRose),
        ArchRose(85f, 52f, 6.2f, PinkRose),
    )

private fun ink(width: Float) = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun DrawScope.paintShape(path: Path, fill: Brush, line: Color, width: Float = 0.45f) {
    drawPath(path, fill)
    drawPath(path, line, style = ink(width))
}

/** A full-blown garden rose: ruffled rings of petals, shaded towards a tightly furled heart. */
internal fun DrawScope.paintRose(center: Offset, radius: Float, paint: RosePaint, turn: Float) {
    val ringRadii = floatArrayOf(1f, 0.74f, 0.52f, 0.32f)
    val petals = intArrayOf(6, 5, 5, 3)
    for (ring in ringRadii.indices) {
        val r = radius * ringRadii[ring]
        val shade = 0.10f * ring
        val petalRing = Path().apply { addPetalRing(center, r, petals[ring], turn + ring * 0.7f) }
        val fill =
            Brush.radialGradient(
                0.45f to lerp(paint.soft, paint.deep, 0.75f),
                1f to lerp(paint.soft, paint.deep, shade),
                center = center,
                radius = r,
            )
        paintShape(petalRing, fill, paint.line.copy(alpha = 0.55f), radius * 0.05f)
    }
    val heart =
        Path().apply {
            moveTo(center.x - radius * 0.2f, center.y + radius * 0.04f)
            cubicTo(
                center.x - radius * 0.16f,
                center.y - radius * 0.24f,
                center.x + radius * 0.24f,
                center.y - radius * 0.2f,
                center.x + radius * 0.16f,
                center.y + radius * 0.06f,
            )
            quadraticTo(
                center.x + radius * 0.02f,
                center.y + radius * 0.18f,
                center.x - radius * 0.04f,
                center.y,
            )
        }
    drawPath(heart, paint.line.copy(alpha = 0.75f), style = ink(radius * 0.07f))
}

/** The sunlit lawn seen through the arch: warm haze, soft tree tops and slanting sunbeams. */
private fun DrawScope.paintGarden() {
    val sun = Offset(ARCH_CX, 40f)
    drawCircle(
        Brush.radialGradient(
            0f to GardenTeaHeroSky,
            0.55f to GardenTeaHeroSky.copy(alpha = 0.85f),
            1f to GardenTeaHeroSky.copy(alpha = 0f),
            center = sun,
            radius = 62f,
        ),
        radius = 62f,
        center = sun,
    )
    val random = Random(FOLIAGE_SEED + 1)
    val trees = Path()
    for (i in 0 until 46) {
        // Two banks of trees, tall at the arch's sides and low in the middle.
        val t = random.nextFloat()
        val x = 18f + 54f * t
        val rise = 27f * (2f * t - 1f) * (2f * t - 1f)
        val y = 83f - rise * random.nextFloat() - random.nextFloat() * 5f
        val r = 2.6f + random.nextFloat() * 2.6f
        trees.addOval(Rect(Offset(x, y), r))
    }
    drawPath(
        trees,
        Brush.verticalGradient(
            listOf(GardenTeaHeroTree.copy(alpha = 0.55f), GardenTeaHeroTree),
            startY = 52f,
            endY = 86f,
        ),
    )
    for (i in 0 until 3) {
        val beam =
            Path().apply {
                moveTo(26f + i * 6f, 18f)
                lineTo(29f + i * 7f, 18f)
                lineTo(50f + i * 15f, 84f)
                lineTo(40f + i * 14f, 84f)
                close()
            }
        drawPath(
            beam,
            Brush.verticalGradient(
                listOf(Color.White.copy(alpha = 0.5f), Color.Transparent),
                startY = 18f,
                endY = 80f,
            ),
        )
    }
}

private fun archPath(radius: Float): Path =
    Path().apply {
        moveTo(ARCH_CX - radius, SCENE_H)
        lineTo(ARCH_CX - radius, ARCH_CY)
        arcTo(Rect(Offset(ARCH_CX, ARCH_CY), radius), 180f, 180f, false)
        lineTo(ARCH_CX + radius, SCENE_H)
    }

/** The painted iron arch: two rails joined by rungs. */
private fun DrawScope.paintTrellis() {
    val rungs = Path()
    for (i in 0..5) {
        val y = ARCH_CY + 6f + i * 8f
        for (side in intArrayOf(-1, 1)) {
            rungs.moveTo(ARCH_CX + side * RAIL_R, y)
            rungs.lineTo(ARCH_CX + side * (RAIL_R + 6f), y)
        }
    }
    drawPath(rungs, GardenTeaHeroArchShade, style = ink(0.9f))
    for (radius in floatArrayOf(RAIL_R + 6f, RAIL_R)) {
        val rail = archPath(radius)
        drawPath(rail, GardenTeaHeroArchShade, style = ink(2.5f))
        drawPath(rail, GardenTeaHeroArchIron, style = ink(1.5f))
    }
}

/**
 * A point on the vine's center line for [t] in 0..1, and the direction pointing out of the arch.
 */
private fun vinePoint(t: Float): Pair<Offset, Float> {
    val straight = SCENE_H - ARCH_CY
    val arc = PI.toFloat() * VINE_R
    val d = t * (2f * straight + arc)
    return when {
        d < straight -> Offset(ARCH_CX - VINE_R, SCENE_H - d) to PI.toFloat()
        d < straight + arc -> {
            val a = PI.toFloat() + (d - straight) / VINE_R
            Offset(ARCH_CX + cos(a) * VINE_R, ARCH_CY + sin(a) * VINE_R) to a
        }
        else -> Offset(ARCH_CX + VINE_R, ARCH_CY + d - straight - arc) to 2f * PI.toFloat()
    }
}

/** Climbing-rose leaves, painted from the shaded depths of the vine out to its sunlit tips. */
private fun DrawScope.paintFoliage() {
    val random = Random(FOLIAGE_SEED)
    drawPath(
        archPath(VINE_R),
        GardenTeaHeroFoliageDark.copy(alpha = 0.8f),
        style = Stroke(8f, cap = StrokeCap.Round),
    )
    for (i in 0 until LEAF_COUNT) {
        val depth = i / LEAF_COUNT.toFloat()
        val (center, outward) = vinePoint(random.nextFloat())
        // Later leaves sit nearer the edges of the vine, where the light catches them.
        val across = (random.nextFloat() * 2f - 1f) * (4.5f + 4f * depth)
        val base = Offset(center.x + cos(outward) * across, center.y + sin(outward) * across)
        val facing = if (across >= 0f) outward else outward + PI.toFloat()
        val angle = facing + (random.nextFloat() - 0.5f) * 2.4f + 0.35f
        val length = 4.6f + random.nextFloat() * 3.2f
        val sunlit = if (across < 0f) GardenTeaHeroFoliageLight else GardenTeaHeroFoliageMid
        val fill = lerp(GardenTeaHeroFoliageDark, sunlit, (depth * 1.25f).coerceAtMost(1f))
        val leaf = Path().apply { addLeaf(base, angle, length, length * 0.27f) }
        val line = GardenTeaHeroFoliageLine.copy(alpha = 0.5f)
        drawPath(leaf, fill)
        drawPath(leaf, line, style = ink(0.28f))
        val veins = Path().apply { addLeafVeins(base, angle, length, length * 0.27f, pairs = 0) }
        drawPath(veins, line, style = ink(0.24f))
    }
}

private fun DrawScope.paintTable() {
    val cloth =
        Path().apply {
            moveTo(-14f, SCENE_H + 2f)
            cubicTo(4f, TABLE_Y + 2f, 24f, TABLE_Y, 46f, TABLE_Y)
            cubicTo(66f, TABLE_Y, 84f, TABLE_Y + 1f, 110f, TABLE_Y + 6f)
            lineTo(110f, SCENE_H + 2f)
            close()
        }
    val fill =
        Brush.verticalGradient(
            listOf(GardenTeaPorcelainLowest, GardenTeaPorcelainLow),
            startY = TABLE_Y,
            endY = SCENE_H,
        )
    paintShape(cloth, fill, GardenTeaHeroChinaTrim.copy(alpha = 0.35f), 0.4f)
}

private fun china(center: Offset, radius: Float): Brush =
    Brush.radialGradient(
        0.3f to Color.White,
        1f to GardenTeaHeroChinaShade,
        center = Offset(center.x - radius * 0.3f, center.y - radius * 0.35f),
        radius = radius * 1.5f,
    )

/** The rose posy painted on the china. */
private fun DrawScope.paintPosy(center: Offset, size: Float) {
    val leaves = Path()
    for (i in 0 until 7) {
        val a = i * 0.9f + 0.3f
        val base = Offset(center.x + cos(a) * size * 0.75f, center.y + sin(a) * size * 0.55f)
        leaves.addLeaf(base, a, size * 0.75f, size * 0.22f)
    }
    drawPath(leaves, GardenTeaHeroFoliageMid)
    paintRose(Offset(center.x - size * 0.7f, center.y + size * 0.1f), size * 0.55f, BlushRose, 0.4f)
    paintRose(Offset(center.x + size * 0.7f, center.y - size * 0.1f), size * 0.5f, BlushRose, 1.2f)
    paintRose(center, size * 0.78f, PinkRose, 0f)
}

internal fun DrawScope.paintTeacup() {
    val rim = Rect(CUP_X - 9f, 73.4f, CUP_X + 9f, 77.4f)
    val saucer = Rect(CUP_X - 14f, 87.2f, CUP_X + 14f, 93.6f)
    drawOval(
        GardenTeaHeroChinaTrim.copy(alpha = 0.18f),
        Offset(saucer.left + 2f, saucer.top + 1.6f),
        saucer.size,
    )
    drawOval(china(saucer.center, 13f), saucer.topLeft, saucer.size)
    drawOval(GardenTeaGiltEdge, saucer.topLeft, saucer.size, style = ink(0.6f))
    drawOval(
        GardenTeaHeroChinaTrim.copy(alpha = 0.3f),
        Offset(CUP_X - 7f, 88.4f),
        Size(14f, 3f),
    )
    val handle =
        Path().apply {
            moveTo(CUP_X + 8.2f, 77.6f)
            cubicTo(CUP_X + 14.5f, 74f, CUP_X + 15f, 83f, CUP_X + 6.4f, 84.4f)
        }
    drawPath(handle, GardenTeaHeroChinaTrim, style = ink(2f))
    drawPath(handle, GardenTeaGiltLight, style = ink(1.1f))
    val bowl =
        Path().apply {
            moveTo(rim.left, rim.center.y)
            cubicTo(CUP_X - 8.6f, 83f, CUP_X - 6f, 87f, CUP_X - 3.6f, 87.6f)
            lineTo(CUP_X - 4.2f, 90f)
            quadraticTo(CUP_X, 91.2f, CUP_X + 4.2f, 90f)
            lineTo(CUP_X + 3.6f, 87.6f)
            cubicTo(CUP_X + 6f, 87f, CUP_X + 8.6f, 83f, rim.right, rim.center.y)
            close()
        }
    paintShape(bowl, china(Offset(CUP_X, 81f), 9f), GardenTeaHeroChinaTrim)
    drawOval(GardenTeaPorcelainLowest, rim.topLeft, rim.size)
    drawOval(GardenTeaHeroTeaAmber, Offset(CUP_X - 7.8f, 74.3f), Size(15.6f, 2.8f))
    drawOval(GardenTeaGiltEdge, rim.topLeft, rim.size, style = ink(0.6f))
    paintPosy(Offset(CUP_X, 82.2f), 2.9f)
}

/** Paints the pot upright around the origin; the caller tilts it. */
private fun DrawScope.paintTeapot() {
    val line = GardenTeaHeroChinaTrim
    val handle =
        Path().apply {
            moveTo(8.6f, -6.4f)
            cubicTo(11f, -16f, 23f, -13f, 19.6f, -2f)
            cubicTo(18f, 3.4f, 15f, 5.6f, 11f, 5.6f)
        }
    drawPath(handle, line, style = ink(3f))
    drawPath(handle, GardenTeaPorcelainLowest, style = ink(2.1f))
    drawPath(handle, GardenTeaGilt, style = ink(0.7f))
    val spout =
        Path().apply {
            moveTo(-9.6f, 7f)
            cubicTo(-17.5f, 6.4f, -17f, -2.6f, -22.4f, -6.6f)
            quadraticTo(-22f, -8.4f, -19.8f, -8.8f)
            cubicTo(-14.6f, -7.4f, -15f, -2.6f, -10.6f, -3.6f)
            close()
        }
    paintShape(spout, china(Offset(-14f, 0f), 8f), line, 0.55f)
    drawLine(GardenTeaGiltEdge, Offset(-22.4f, -6.6f), Offset(-19.8f, -8.8f), 1.1f, StrokeCap.Round)
    val foot = Path().apply { addOval(Rect(-7.4f, 9f, 7.4f, 13f)) }
    paintShape(foot, china(Offset(0f, 11f), 8f), GardenTeaGiltEdge, 0.7f)
    val body =
        Path().apply {
            moveTo(-7f, -9f)
            cubicTo(-16.5f, -6.5f, -15f, 8f, -6.6f, 11f)
            quadraticTo(0f, 12.6f, 6.6f, 11f)
            cubicTo(15f, 8f, 16.5f, -6.5f, 7f, -9f)
            close()
        }
    paintShape(body, china(Offset(0f, 0f), 13f), line, 0.55f)
    val lid =
        Path().apply {
            moveTo(-7f, -9.4f)
            cubicTo(-6f, -15.6f, 6f, -15.6f, 7f, -9.4f)
            quadraticTo(0f, -7.4f, -7f, -9.4f)
            close()
        }
    paintShape(lid, china(Offset(0f, -12f), 7f), line, 0.55f)
    val collar =
        Path().apply {
            moveTo(-7.8f, -9.2f)
            quadraticTo(0f, -6.6f, 7.8f, -9.2f)
        }
    drawPath(collar, GardenTeaGiltEdge, style = ink(1.5f))
    drawPath(collar, GardenTeaGiltLight, style = ink(0.6f))
    val finial = Path().apply { addLeaf(Offset(0f, -13.6f), -PI.toFloat() / 2f, 4.2f, 1.7f) }
    paintShape(finial, Brush.verticalGradient(listOf(GardenTeaGiltLight, GardenTeaGilt)), line)
    paintPosy(Offset(0.4f, 1.6f), 4.4f)
    for (dot in
        arrayOf(Offset(-9f, -3f), Offset(9f, 6f), Offset(-3f, -11.4f), Offset(3.4f, -11.6f))) {
        paintRose(dot, 1.1f, PinkRose, 0f)
    }
}

private fun DrawScope.paintPouringTeapot() {
    val stream =
        Path().apply {
            moveTo(29.6f, 49f)
            cubicTo(27.6f, 53f, 28f, 64f, 27.8f, 75.6f)
        }
    drawPath(stream, GardenTeaHeroSconeLine, style = ink(2f))
    drawPath(stream, GardenTeaHeroTeaAmber, style = ink(1.5f))
    drawPath(stream, GardenTeaHeroSky, alpha = 0.7f, style = ink(0.4f))
    withTransform({
        translate(52f, 48.5f)
        rotate(-20f, Offset.Zero)
    }) {
        paintTeapot()
    }
}

private fun DrawScope.paintScone(x: Float, bottom: Float) {
    val body =
        Path().apply {
            moveTo(x - 4.8f, bottom - 4.6f)
            quadraticTo(x - 5.6f, bottom - 0.4f, x - 3.8f, bottom)
            quadraticTo(x, bottom + 0.9f, x + 3.8f, bottom)
            quadraticTo(x + 5.6f, bottom - 0.4f, x + 4.8f, bottom - 4.6f)
            close()
        }
    paintShape(
        body,
        Brush.verticalGradient(SconeCrumb, bottom - 5f, bottom),
        GardenTeaHeroSconeLine,
    )
    val crust =
        Path().apply {
            moveTo(x - 5f, bottom - 4f)
            cubicTo(x - 5.6f, bottom - 8.4f, x + 5.6f, bottom - 8.4f, x + 5f, bottom - 4f)
            quadraticTo(x + 2.4f, bottom - 3f, x, bottom - 3.8f)
            quadraticTo(x - 2.6f, bottom - 2.8f, x - 5f, bottom - 4f)
            close()
        }
    paintShape(
        crust,
        Brush.verticalGradient(SconeCrust, bottom - 8f, bottom - 3f),
        GardenTeaHeroSconeLine,
    )
}

private val SconeCrumb = listOf(GardenTeaHeroCreamSoft, GardenTeaHeroScone)
private val SconeCrust = listOf(GardenTeaHeroSconeCrust, GardenTeaHeroScone)

internal fun DrawScope.paintSconeStand() {
    drawCircle(GardenTeaGiltEdge, 3.4f, Offset(STAND_X, 56f), style = ink(1.3f))
    drawCircle(GardenTeaGiltLight, 3.4f, Offset(STAND_X, 56f), style = ink(0.5f))
    for ((plateY, halfWidth) in listOf(75f to 12f, 94f to 14f)) {
        val plate = Rect(STAND_X - halfWidth, plateY - 2.4f, STAND_X + halfWidth, plateY + 2.4f)
        drawOval(china(plate.center, halfWidth), plate.topLeft, plate.size)
        drawOval(GardenTeaGiltEdge, plate.topLeft, plate.size, style = ink(0.6f))
    }
    val pole = Size(1.4f, 35f)
    drawRoundRect(GardenTeaGiltEdge, Offset(STAND_X - 0.7f, 59.4f), pole, CornerRadius(0.7f))
    drawRoundRect(GardenTeaGiltLight, Offset(STAND_X - 0.4f, 59.4f), Size(0.5f, 35f))
    paintScone(STAND_X + 0.5f, 91f)
    paintScone(STAND_X - 6.4f, 75f)
    paintScone(STAND_X + 6.4f, 75f)
    drawOval(GardenTeaHeroJam, Offset(STAND_X + 1.6f, 73.6f), Size(7f, 2.6f))
    drawOval(Color.White, Offset(STAND_X + 2.6f, 74f), Size(2.2f, 0.7f), alpha = 0.5f)
    paintScone(STAND_X - 6.8f, 94.6f)
    paintScone(STAND_X + 6.8f, 94.6f)
}

private fun DrawScope.paintScene() {
    paintGarden()
    paintTrellis()
    paintFoliage()
    ArchRoses.forEachIndexed { i, rose ->
        paintRose(Offset(rose.x, rose.y), rose.radius, rose.paint, turn = i * 1.1f)
    }
    // Mist over the foot of the arch, where the card's subtitle ends.
    drawRect(
        Brush.linearGradient(
            listOf(GardenTeaPorcelain, GardenTeaPorcelain.copy(alpha = 0f)),
            start = Offset(8f, 84f),
            end = Offset(26f, 60f),
        ),
        topLeft = Offset(-20f, 40f),
        size = Size(60f, 62f),
    )
    paintTable()
    paintSconeStand()
    paintTeacup()
    paintPouringTeapot()
}

/** Where the scene sits on the card: its top-left corner, and the size of one scene unit. */
private class ScenePlacement(size: Size, frameInset: Float) {
    val unit =
        minOf(size.height / SCENE_H, size.width * SCENE_MAX_WIDTH_FRAC / SCENE_W)
            .coerceAtLeast(0.01f)
    val left = size.width - frameInset - SCENE_W * unit
    val top = size.height - frameInset - SCENE_H * unit
}

private fun CacheDrawScope.paintSceneBitmap(place: ScenePlacement): ImageBitmap {
    val bitmap =
        ImageBitmap(
            ceil(size.width).toInt().coerceAtLeast(1),
            ceil(size.height).toInt().coerceAtLeast(1),
        )
    CanvasDrawScope().draw(this, layoutDirection, Canvas(bitmap), size) {
        drawRect(GardenTeaPorcelain)
        withTransform({
            translate(place.left, place.top)
            scale(place.unit, place.unit, Offset.Zero)
        }) {
            paintScene()
        }
    }
    return bitmap
}

/** Two wisps of steam curling up from the teacup, rewound in place every frame. */
private class Steam(private val place: ScenePlacement, strokePx: Float) {
    private val stroke = ink(strokePx)
    private val wisp = Path()

    fun draw(scope: DrawScope, timeSec: Float) {
        val u = place.unit
        val startY = place.top + 72.5f * u
        for (i in 0 until 2) {
            val phase = (timeSec * 0.65f + i * 0.5f) % 1f
            val sway = sin(phase * 2f * PI.toFloat() + i) * 2.4f * u
            val x = place.left + (CUP_X + 3.6f + i * 4.2f) * u
            wisp.rewind()
            wisp.moveTo(x, startY)
            wisp.cubicTo(x + sway, startY - 4f * u, x - sway, startY - 8f * u, x, startY - 12f * u)
            scope.drawPath(wisp, Color.White, alpha = 0.7f * (1f - phase * 0.45f), style = stroke)
        }
    }
}

/**
 * Sunlit English garden afternoon tea scene for the Connect hero card: a climbing-rose arch over a
 * laid tea table, with a floral teapot pouring into a steaming cup beside a stand of scones. The
 * scene is painted once per size; only the draw phase reads the frame clock, to move the steam, and
 * the animation pauses when the system's animations are off.
 */
@Composable
internal fun GardenTeaHeroScene(modifier: Modifier = Modifier) {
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
                    step.longValue = ((now - start) * STEAM_FPS / 1e9).toLong()
                }
            }
        }
    }
    Spacer(
        modifier.drawWithCache {
            val place = ScenePlacement(size, frameInset = 2.5.dp.toPx())
            val scene = paintSceneBitmap(place)
            val steam = Steam(place, 1.3.dp.toPx())
            onDrawBehind {
                drawImage(scene)
                steam.draw(this, step.longValue / STEAM_FPS)
            }
        },
    )
}
