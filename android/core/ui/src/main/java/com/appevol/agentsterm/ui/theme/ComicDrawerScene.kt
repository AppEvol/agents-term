package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.hypot
import kotlin.random.Random

/*
 * The picture in the free space of the Comic theme's tab drawer: the robot keeps watch on a roof,
 * in front of a full moon and a paper-pale city. The city is printed in light inks and thin lines,
 * so that the robot and the tab cards keep the boldest outlines.
 */

private val CityLine = Color(0xFF6F8C84)
private val CityFar = Color(0xFFD9E4CF)
private val CityNear = Color(0xFFBFDDD1)
private val CityShade = ComicTealDeep.copy(alpha = 0.20f)
private val CityWindow = Color(0xFF93BDB2)
private val CityLamp = Color(0xFFF8CC66)
private val MoonFill = Color(0xFFFBE3A8)
private val MoonDots = ComicMustard.copy(alpha = 0.55f)
private val SkyDots = ComicTeal.copy(alpha = 0.55f)

private val RoofInk = Color(0xFF3B362E)
private val RoofTop = Color(0xFFEBD9B4)
private val RoofFront = Color(0xFFD9BF8D)
private val TankWood = Color(0xFFE9B877)
private val TankRoof = Color(0xFFC9735A)
private val Brick = Color(0xFFD68C70)

private val MoonCenter = at(218f, 98f)
private const val MOON_RADIUS = 62f
private const val WINDOW_SEED = 1962

/** A building of the city: its sides, its height, and how many steps its top has. */
private class ComicBuilding(
    val left: Float,
    val right: Float,
    val height: Float,
    val steps: Int = 0,
)

private val FarBlocks =
    listOf(
        ComicBuilding(8f, 28f, 34f),
        ComicBuilding(26f, 48f, 74f),
        ComicBuilding(52f, 74f, 112f, steps = 1),
        ComicBuilding(84f, 106f, 142f),
        ComicBuilding(130f, 149f, 134f, steps = 1),
        ComicBuilding(164f, 186f, 60f),
        ComicBuilding(184f, 204f, 46f),
        ComicBuilding(202f, 228f, 42f),
        ComicBuilding(226f, 252f, 54f, steps = 1),
        ComicBuilding(250f, 270f, 38f),
        ComicBuilding(268f, 284f, 26f),
    )

private val NearBlocks =
    listOf(
        ComicBuilding(16f, 40f, 50f),
        ComicBuilding(66f, 92f, 102f),
        ComicBuilding(144f, 172f, 72f),
        ComicBuilding(98f, 136f, 148f, steps = 2),
    )

private const val STEP_IN = 5f
private const val STEP_UP = 9f

private fun blockOutline(block: ComicBuilding): Path {
    val shoulders = block.height - block.steps * STEP_UP
    val left = ArrayList<Offset>()
    val right = ArrayList<Offset>()
    left += at(block.left, 4f)
    right += at(block.right, 4f)
    for (step in 0..block.steps) {
        val up = shoulders + step * STEP_UP
        if (step > 0) {
            left += at(block.left + step * STEP_IN, up - STEP_UP)
            right += at(block.right - step * STEP_IN, up - STEP_UP)
        }
        left += at(block.left + step * STEP_IN, up)
        right += at(block.right - step * STEP_IN, up)
    }
    return shapeOf(left + right.reversed())
}

/** A halftone screen over the whole sheet; [shade] is asked at a point of the sheet. */
private fun sheetDots(shade: (Offset) -> Float): Path =
    halftonePath(SketchDensity, SKETCH_WIDTH, SKETCH_HEIGHT) { x, y ->
            shade(Offset(x, y - SKETCH_HEIGHT))
        }
        .apply { translate(Offset(0f, -SKETCH_HEIGHT)) }

private fun InkedSketch.addSky() {
    val middle = at(132f, 112f)
    fill(
        sheetDots { point ->
            val away = hypot((point.x - middle.x) / 142f, (point.y - middle.y) / 104f)
            if ((point - MoonCenter).getDistance() < MOON_RADIUS + 3f) 0f else 0.95f * (1f - away)
        },
        SkyDots,
    )
    fill(discOf(MoonCenter, MOON_RADIUS), MoonFill)
    fill(
        sheetDots { point ->
            val from = point - MoonCenter
            if (from.getDistance() > MOON_RADIUS - 3f) 0f
            else 0.12f + 0.75f * (from.x + from.y) / (MOON_RADIUS * 1.42f)
        },
        MoonDots,
    )
    line(discOf(MoonCenter, MOON_RADIUS), 1.2f, Color(0xFFE0AE55))
    for (cloud in listOf(cloudOf(at(50f, 156f), 27f), cloudOf(at(186f, 172f), 19f))) {
        inked(cloud, ComicCloud)
    }
}

private fun InkedSketch.addCity() {
    for (block in FarBlocks) fill(blockOutline(block), CityFar)
    val random = Random(WINDOW_SEED)
    for (block in NearBlocks) {
        inked(blockOutline(block), CityNear)
        val shoulders = block.height - block.steps * STEP_UP
        fill(boxOf(block.right - 6f, block.right - 0.6f, 4f, shoulders - 0.6f), CityShade)
        addWindows(block, shoulders - 8f, random)
    }
    // The tallest tower's spire.
    line(shapeOf(listOf(at(117f, 148f), at(117f, 170f)), closed = false), 1.6f)
    fill(discOf(at(117f, 171f), 2.2f), ComicOrange)
}

/** Rows of windows from [top] down to the roof in front: most of them dark, some lit. */
private fun InkedSketch.addWindows(block: ComicBuilding, top: Float, random: Random) {
    val dark = Path()
    val lit = Path()
    val columns = ((block.right - block.left - 12f) / 6f).toInt()
    val rows = ((top - 18f) / 9f).toInt() + 1
    for (window in 0 until rows * columns) {
        val x = block.left + 4.5f + window % columns * 6f
        val up = top - window / columns * 9f
        val pick = random.nextFloat()
        val target = if (pick < 0.22f) lit else dark
        if (pick < 0.80f) target.addRect(boxBounds(x, x + 3f, up - 4f, up))
    }
    fill(dark, CityWindow)
    fill(lit, CityLamp)
}

private fun InkedSketch.addRoof() {
    val top = shapeOf(listOf(at(14f, 17f), at(278f, 17f), at(287f, 5f), at(5f, 5f)))
    inked(top, RoofTop)
    val dots =
        halftonePath(SketchDensity, 272f, 12f) { x, _ -> 0.55f - 0.7f * x / 272f }
            .apply { translate(Offset(12f, -17f)) }
    fill(dots, ComicMustardDeep.copy(alpha = 0.30f))
    inked(boxOf(5f, 287f, 0.8f, 5.5f, 1f), RoofFront)
}

/** A water tank on legs, as on every roof of a comic city. */
private fun InkedSketch.addWaterTank() {
    val braces =
        Path().apply {
            addPath(shapeOf(listOf(at(36f, 14f), at(68f, 40f)), closed = false))
            addPath(shapeOf(listOf(at(68f, 14f), at(36f, 40f)), closed = false))
        }
    line(braces, 1f)
    for (x in listOf(35f, 69f)) line(shapeOf(listOf(at(x, 12f), at(x, 42f)), closed = false), 2.4f)
    inked(boxOf(30f, 74f, 39f, 43f, 1f), RoofFront)
    inked(boxOf(33f, 71f, 43f, 74f, 1.5f), TankWood)
    fill(boxOf(62f, 70.2f, 43.8f, 73.2f), Color(0xFFD1955A))
    val staves = Path()
    for (x in listOf(40f, 47f, 54f, 61f)) {
        staves.addPath(shapeOf(listOf(at(x, 45f), at(x, 72f)), closed = false))
    }
    line(staves, 0.8f, RoofInk.copy(alpha = 0.35f))
    for (up in listOf(51f, 65f)) line(
        shapeOf(listOf(at(33f, up), at(71f, up)), closed = false),
        1.1f,
    )
    inked(shapeOf(listOf(at(29f, 73f), at(52f, 90f), at(75f, 73f))), TankRoof)
}

/** A brick chimney with a cat on it, who looks up at the robot. */
private fun InkedSketch.addChimney() {
    inked(boxOf(112f, 136f, 12f, 34f), Brick)
    val courses = Path()
    for (row in 0..2) {
        val up = 17f + row * 6f
        courses.addPath(shapeOf(listOf(at(112f, up), at(136f, up)), closed = false))
        val shift = if (row % 2 == 0) 0f else 5f
        for (x in listOf(117f, 127f)) {
            courses.addPath(
                shapeOf(listOf(at(x + shift, up), at(x + shift, up + 6f)), closed = false),
            )
        }
    }
    line(courses, 0.8f, RoofInk.copy(alpha = 0.4f))
    inked(boxOf(109f, 139f, 33f, 38f, 1f), RoofFront)
    fill(catOutline(), RoofInk)
    line(
        Path().apply {
            moveTo(118f, -39.5f)
            cubicTo(110f, -39f, 108f, -34f, 111f, -29f)
        },
        2.2f,
    )
    fill(discOf(at(130.4f, 53.2f), 0.8f), CityLamp)
}

/** A sitting cat, seen from its side and looking right. */
private fun catOutline(): Path =
    Path().apply {
        moveTo(117f, -38f)
        cubicTo(115f, -46f, 120f, -49f, 124f, -51f)
        lineTo(124.6f, -59.5f)
        lineTo(127.4f, -56.6f)
        lineTo(129.6f, -56.6f)
        lineTo(132f, -59f)
        lineTo(132.4f, -54f)
        cubicTo(134f, -51.5f, 132f, -49.6f, 129.6f, -49.4f)
        cubicTo(130f, -46f, 130.4f, -42f, 131f, -38f)
        close()
    }

internal fun prepareComicCity(): DrawScope.() -> Unit {
    val sketch = InkedSketch(CityLine, inkWidth = 1.1f)
    with(sketch) {
        addSky()
        addCity()
    }
    return sketch.build().asDrawLambda()
}

internal fun prepareComicRoof(): DrawScope.() -> Unit {
    val sketch = InkedSketch(RoofInk, inkWidth = 1.4f)
    with(sketch) {
        addRoof()
        addWaterTank()
        addChimney()
        fill(mascotShade(), ComicInk.copy(alpha = 0.16f))
    }
    return sketch.build().asDrawLambda()
}

/** The Comic theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun ComicDrawerScene(availableTopOffsetPx: () -> Float, modifier: Modifier = Modifier) {
    InkedDrawerScene(availableTopOffsetPx, modifier, ::prepareComicCity, ::prepareComicRoof)
}
