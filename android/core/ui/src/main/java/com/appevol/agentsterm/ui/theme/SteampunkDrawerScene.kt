package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * The picture in the free space of the Steampunk theme's tab drawer: the automaton stands on a
 * landing stage above a brass town, by the boiler it looks after, as an airship comes in against
 * the evening sun. The town is a sepia print, so that only the stage has the theme's metal.
 */

private val TownLine = Color(0xFFA07A48)
private val TownFar = Color(0xFFE2C68F)
private val TownNear = Color(0xFFD6B076)
private val TownRoof = Color(0xFFC48F5C)
private val TownDome = Color(0xFFA9BC9A)
private val TownLamp = Color(0xFFFCE7AE)
private val Smoke = Color(0xFFFBEFD3)
private val SmokeLine = Color(0xFFC9A873)
private val AirshipInk = Color(0xFF6B4C2C)

private val StageInk = Color(0xFF4A321D)
private val StagePlanks = Color(0xFFC08D57)
/** Copper that is duller than the automaton's, which shines in front of it. */
private val BoilerCopper = listOf(Color(0xFFE5B38A), Color(0xFFCB8A5E), Color(0xFFA5694A))
private val StageSeam = StageInk.copy(alpha = 0.40f)

private val SunCenter = at(218f, 96f)
private const val SUN_RADIUS = 52f
private const val SUN_GLOW = 74f

private class TownHouse(
    val left: Float,
    val right: Float,
    val eaves: Float,
    val ridge: Float = 0f,
)

private val FarHouses =
    listOf(
        TownHouse(8f, 30f, 28f, 10f),
        TownHouse(28f, 48f, 60f),
        TownHouse(70f, 92f, 84f, 14f),
        TownHouse(112f, 134f, 92f),
        TownHouse(168f, 190f, 62f, 12f),
        TownHouse(188f, 208f, 47f),
        TownHouse(206f, 230f, 34f, 14f),
        TownHouse(228f, 250f, 46f),
        TownHouse(248f, 268f, 30f, 10f),
        TownHouse(266f, 284f, 22f),
    )

/** Factory chimneys: the middle of each, and its height. */
private val Stacks = listOf(36f to 92f, 122f to 112f, 238f to 66f)

private fun InkedSketch.addEvening() {
    val glow =
        Brush.radialGradient(
            0f to SunColor.copy(alpha = 0.9f),
            0.6f to SunColor.copy(alpha = 0.45f),
            1f to SunColor.copy(alpha = 0f),
            center = SunCenter,
            radius = SUN_GLOW,
        )
    fill(discOf(SunCenter, SUN_GLOW), glow)
    fill(discOf(SunCenter, SUN_RADIUS), SunColor)
}

/** Smoke that grows as it drifts from the top of a chimney. */
private fun InkedSketch.addSmoke(x: Float, up: Float, size: Float) {
    for ((dx, dy, radius) in
        listOf(
            Triple(1f, 5f, 3f),
            Triple(5f, 11f, 4.4f),
            Triple(12f, 17f, 6f),
        )) {
        inked(discOf(at(x + dx * size, up + dy * size), radius * size), Smoke)
    }
}

private fun InkedSketch.addTown() {
    for ((x, top) in Stacks) {
        fill(
            shapeOf(listOf(at(x - 5f, 4f), at(x - 3f, top), at(x + 3f, top), at(x + 5f, 4f))),
            TownFar,
        )
        fill(boxOf(x - 4.2f, x + 4.2f, top - 3f, top), TownRoof)
    }
    for (house in FarHouses) {
        fill(boxOf(house.left, house.right, 4f, house.eaves), TownFar)
        if (house.ridge > 0f) {
            val middle = (house.left + house.right) / 2
            fill(
                shapeOf(
                    listOf(
                        at(house.left - 1.5f, house.eaves),
                        at(middle, house.eaves + house.ridge),
                        at(house.right + 1.5f, house.eaves),
                    ),
                ),
                TownFar,
            )
        }
    }
    addDomedHall()
    addClockTower()
}

private fun InkedSketch.addWindows(xs: List<Float>, ups: List<Float>, width: Float) {
    val lamps = Path()
    for (up in ups) {
        for (x in xs) lamps.addPath(boxOf(x, x + width, up, up + width * 1.7f, width / 2))
    }
    fill(lamps, TownLamp)
}

private fun InkedSketch.addDomedHall() {
    inked(boxOf(74f, 118f, 4f, 58f), TownNear)
    val dome =
        Path().apply {
            moveTo(78f, -61f)
            cubicTo(78f, -88f, 114f, -88f, 114f, -61f)
            close()
        }
    inked(dome, TownDome)
    val ribs =
        Path().apply {
            moveTo(90f, -61f)
            quadraticTo(90f, -78f, 96f, -81f)
            moveTo(102f, -61f)
            quadraticTo(102f, -78f, 96f, -81f)
        }
    line(ribs, 0.8f)
    inked(boxOf(72f, 120f, 57f, 61f, 1f), TownRoof)
    inked(boxOf(93f, 99f, 81f, 88f, 1f), TownNear)
    line(shapeOf(listOf(at(96f, 88f), at(96f, 95f)), closed = false))
    addWindows(listOf(80f, 89f, 98f, 107f), listOf(47f), 4f)
}

private fun InkedSketch.addClockTower() {
    inked(boxOf(140f, 166f, 4f, 116f), TownNear)
    inked(boxOf(137f, 169f, 112f, 116f, 1f), TownRoof)
    inked(shapeOf(listOf(at(139f, 116f), at(153f, 146f), at(167f, 116f))), TownRoof)
    line(shapeOf(listOf(at(153f, 146f), at(153f, 155f)), closed = false))
    val clock = at(153f, 97f)
    inked(discOf(clock, 10f), TownLamp)
    line(shapeOf(listOf(at(153f, 104f), clock, at(158f, 95f)), closed = false), 1.4f)
    inked(boxOf(138f, 168f, 78f, 81f, 1f), TownRoof)
    addWindows(listOf(145f, 156f), listOf(48f, 64f), 4.5f)
}

/** The planks of the landing stage, on a riveted brass beam. */
private fun InkedSketch.addStage() {
    val top = shapeOf(listOf(at(14f, 17f), at(278f, 17f), at(287f, 5.5f), at(5f, 5.5f)))
    inked(top, StagePlanks)
    val seams = Path()
    for (plank in 1..10) {
        val x = plank / 11f
        seams.addPath(
            shapeOf(listOf(at(14f + 264f * x, 16.4f), at(5f + 282f * x, 6f)), closed = false),
        )
    }
    line(seams, 0.9f, StageSeam)
    val beam =
        Brush.verticalGradient(
            listOf(SteamBrassLight, SteamBrass),
            startY = -6f,
            endY = -0.6f,
        )
    inked(boxOf(5f, 287f, 0.8f, 6f, 1.2f), beam)
    val rivets = Path()
    for (rivet in 0..13) rivets.addPath(discOf(at(12f + rivet * 20.6f, 3.4f), 0.9f))
    fill(rivets, SteamBrassDeep)
}

private fun InkedSketch.addBoiler() {
    val copper = Brush.horizontalGradient(BoilerCopper, startX = 30f, endX = 68f)
    // The feed pipe to the gears, behind the boiler.
    val pipe =
        Path().apply {
            moveTo(60f, -46f)
            lineTo(82f, -46f)
            quadraticTo(90f, -46f, 90f, -38f)
            lineTo(90f, -13f)
        }
    line(pipe, 7.4f)
    line(pipe, 4.8f, BoilerCopper[1])
    inked(boxOf(85.5f, 94.5f, 30f, 34f, 1f), SteamBrassLight)
    inked(boxOf(44f, 54f, 66f, 86f), copper)
    inked(boxOf(41.5f, 56.5f, 84f, 88.5f, 1.2f), SteamBrass)
    val shell =
        Path().apply {
            moveTo(30f, -12f)
            lineTo(30f, -58f)
            cubicTo(30f, -76f, 68f, -76f, 68f, -58f)
            lineTo(68f, -12f)
            close()
        }
    inked(shell, copper)
    for (up in listOf(17f, 54f)) inked(boxOf(28.5f, 69.5f, up, up + 4.5f, 1f), SteamBrassLight)
    addGauge(at(49f, 38f), 10.5f)
}

private fun InkedSketch.addGauge(center: Offset, radius: Float) {
    inked(discOf(center, radius), SteamBrass)
    inked(discOf(center, radius * 0.74f), SteamCloud, 0.9f)
    val ticks = Path()
    for (tick in 0..6) {
        val angle = (150f + tick * 40f) * PI.toFloat() / 180f
        val way = Offset(cos(angle), sin(angle)) * radius
        ticks.addPath(shapeOf(listOf(center + way * 0.5f, center + way * 0.62f), closed = false))
    }
    line(ticks, 0.8f)
    line(shapeOf(listOf(center, center + Offset(3.4f, -4.6f)), closed = false), 1.4f, SteamRed)
}

private fun prepareTown(): DrawScope.() -> Unit {
    val sketch = InkedSketch(TownLine, inkWidth = 1f)
    val smoke = InkedSketch(SmokeLine, inkWidth = 0.9f)
    sketch.addEvening()
    smoke.addSmoke(122f, 112f, 0.8f)
    smoke.addSmoke(238f, 66f, 0.7f)
    for (cloud in listOf(cloudOf(at(30f, 122f), 20f), cloudOf(at(206f, 160f), 24f))) {
        smoke.inked(cloud, Smoke)
    }
    sketch.addTown()
    val townScene = sketch.build()
    val smokeScene = smoke.build()
    val airship = prepareAirship(at(24f, 214f), 104f)
    return {
        townScene.draw(this)
        smokeScene.draw(this)
        drawCachedAirship(airship, AirshipInk)
    }
}

private fun prepareStage(): DrawScope.() -> Unit {
    val stage = InkedSketch(StageInk, inkWidth = 1.4f)
    with(stage) {
        addStage()
        addBoiler()
        fill(mascotShade(), SteamInk.copy(alpha = 0.22f))
    }
    val stageScene = stage.build()
    val gears =
        arrayOf(
            prepareGear(SketchDensity, at(113f, 31f), 18f, 12, turn = 0.1f),
            prepareGear(
                SketchDensity,
                at(138.5f, 23.5f),
                11f,
                8,
                turn = 0.32f,
                light = CopperLight,
                dark = SteamCopper,
            ),
        )
    return {
        stageScene.draw(this)
        for (i in gears.indices) drawCachedGear(gears[i], StageInk)
    }
}

/** The Steampunk theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun SteampunkDrawerScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
) {
    InkedDrawerScene(availableTopOffsetPx, modifier, ::prepareTown, ::prepareStage)
}
