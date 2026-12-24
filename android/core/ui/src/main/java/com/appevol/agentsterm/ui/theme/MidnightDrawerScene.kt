package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor

/*
 * Midnight's drawer picture: the hex core of the hero image at rest at night. A dark glass cube
 * holds the lit core on a stepped base, traces carry its light over the floor to four small nodes,
 * and a quiet constellation hangs above. See IsometricScene.kt for the units.
 */

private const val SCENE_HEIGHT = 84f
private const val FLOOR_Y = 56f
private const val EDGE = 0.32f

private val Cobalt = AgentsTermBlue
private val Emerald = AgentsTermEmerald

private fun nightGlass(line: Color) =
    IsoPaint(
        top = Color(0xFF263B63) to Color(0xFF1C2C4C),
        left = Color(0xFF1A2947) to Color(0xFF131D31),
        right = Color(0xFF15213A) to Color(0xFF101828),
        line = line,
    )

private val CobaltNight = nightGlass(Cobalt.copy(alpha = 0.75f))
private val EmeraldNight = nightGlass(Emerald.copy(alpha = 0.70f))
private val BaseNight = nightGlass(Cobalt.copy(alpha = 0.50f))
private val LitCore =
    IsoPaint(
        top = Color(0xFFD1FAE5) to Color(0xFF8CF0C8),
        left = Color(0xFF5BE3B0) to Color(0xFF2CC48D),
        right = Color(0xFF2CC48D) to Color(0xFF12966A),
        line = Color(0xFFB6F7DB).copy(alpha = 0.8f),
    )
private val CoreShell =
    IsoPaint(
        top = Color(0xFF8AB4F8).copy(alpha = 0.26f) to Cobalt.copy(alpha = 0.10f),
        left = Cobalt.copy(alpha = 0.20f) to Cobalt.copy(alpha = 0.08f),
        right = Cobalt.copy(alpha = 0.14f) to Cobalt.copy(alpha = 0.05f),
        line = AgentsTermBlueSoft.copy(alpha = 0.90f),
    )

/** A line that gives off light: [color] in two rings of its own glow. */
private fun IsoPainter.lit(path: Path, color: Color, width: Float = EDGE) {
    line(path, SolidColor(color.copy(alpha = color.alpha * 0.10f)), width + 2.0f)
    line(path, SolidColor(color.copy(alpha = color.alpha * 0.22f)), width + 0.8f)
    line(path, SolidColor(color), width)
}

/**
 * A trace over the floor through pairs of x and y, and its three mirror images around the core. It
 * fades out before the edge of the scene.
 */
private fun IsoPainter.paintTraces(color: Color, alpha: Float, vararg points: Float) {
    val brush = floorFade(color.copy(alpha = alpha), 0f, 0f, 41f, solid = 0.45f)
    val halo = floorFade(color.copy(alpha = alpha * 0.16f), 0f, 0f, 41f, solid = 0.45f)
    for (turn in 0 until 4) {
        // Turns 0 and 1 run along x, 2 and 3 along y; the odd ones run backwards.
        val along = if (turn % 2 == 0) 1f else -1f
        val mirrored =
            FloatArray(points.size) { i ->
                val isX = i % 2 == 0
                if (turn < 2) points[i] * (if (isX) along else 1f)
                else if (isX) points[i + 1] else points[i - 1] * along
            }
        val path = floorLine(mirrored)
        line(path, halo, 1.9f)
        line(path, brush, 0.36f)
    }
}

private fun IsoPainter.paintNode(x: Float, y: Float, side: Float, paint: IsoPaint, light: Color) {
    pool(light.copy(alpha = 0.34f), x, y, side * 1.7f)
    val cube = isoCube(x, y, 0f, side)
    box(cube, paint, EDGE)
    val lamp = IsoBox(cube.x, cube.y, 0f, side, side, side).inset(side * 0.28f)
    fill(floorSquare(lamp, cube.top), SolidColor(light.copy(alpha = 0.85f)))
}

private fun IsoPainter.floorSquare(box: IsoBox, z: Float) =
    top(IsoBox(box.x, box.y, z, box.width, box.depth, 0f))

private class Star(val x: Float, val y: Float, val size: Float, val color: Color)

// The constellation, in units from the floor's middle; a negative y is up.
private val Stars =
    listOf(
        Star(-43f, -23f, 0.7f, Cobalt),
        Star(-34f, -35f, 1.0f, Emerald),
        Star(-22f, -31f, 0.7f, Cobalt),
        Star(-15f, -45f, 0.9f, AgentsTermBlueSoft),
        Star(12f, -48f, 0.7f, Emerald),
        Star(22f, -36f, 1.0f, Cobalt),
        Star(33f, -41f, 0.7f, AgentsTermBlueSoft),
        Star(42f, -27f, 0.9f, Emerald),
    )

private val StarLinks =
    listOf(0 to 1, 1 to 2, 2 to 3, 1 to 3, 3 to 4, 4 to 5, 5 to 6, 6 to 7, 5 to 7)

private fun IsoPainter.paintConstellation() {
    val middle = at(0f, 0f)
    val points = Stars.map { middle + Offset(it.x * unit, it.y * unit) }
    val links = Path()
    for ((from, to) in StarLinks) {
        links.moveTo(points[from].x, points[from].y)
        links.lineTo(points[to].x, points[to].y)
    }
    line(links, SolidColor(AgentsTermBlueSoft.copy(alpha = 0.20f)), 0.24f)
    for ((i, star) in Stars.withIndex()) {
        glow(star.color.copy(alpha = 0.40f), points[i], star.size * 3.6f)
        glow(star.color, points[i], star.size)
    }
}

private fun IsoPainter.paintCore() {
    pool(Emerald.copy(alpha = 0.30f), 0f, 0f, 27f)
    val base = IsoBox(-13f, -13f, 0f, 26f, 26f, 2f)
    box(base, BaseNight, EDGE)
    val step = IsoBox(-9.5f, -9.5f, 2f, 19f, 19f, 2f)
    pool(Cobalt.copy(alpha = 0.45f), 0f, 0f, 13f, z = 2f)
    box(step, BaseNight, EDGE)
    lit(top(step), Emerald.copy(alpha = 0.85f))
    pool(Emerald.copy(alpha = 0.55f), 0f, 0f, 9f, z = 4f)

    val shell = isoCube(0f, 0f, 9f, 17f)
    val heart = at(0f, 0f, 17.5f)
    glow(Cobalt.copy(alpha = 0.34f), heart, 27f)
    glow(Emerald.copy(alpha = 0.50f), heart, 14f)
    // The far edges of the glass, seen through it.
    val far = Path()
    for (corner in listOf(at(-8.5f, -8.5f, 26f), at(8.5f, -8.5f, 9f), at(-8.5f, 8.5f, 9f))) {
        val hidden = at(-8.5f, -8.5f, 9f)
        far.moveTo(hidden.x, hidden.y)
        far.lineTo(corner.x, corner.y)
    }
    line(far, SolidColor(Cobalt.copy(alpha = 0.40f)), 0.24f)
    box(isoCube(0f, 0f, 13.75f, 7.5f), LitCore, EDGE)
    box(shell, CoreShell, EDGE)
}

private fun buildNightCore(scene: Size): Array<IsoStep> {
    val painter = isoPainter(scene, SCENE_HEIGHT, FLOOR_Y)
    with(painter) {
        paintConstellation()
        pool(Cobalt.copy(alpha = 0.16f), 0f, 0f, 41f)
        line(
            floorGrid(step = 6f, reach = 6),
            floorFade(Cobalt.copy(alpha = 0.26f), 0f, 0f, 38f),
            0.22f,
        )
        paintTraces(Emerald, 0.85f, 12f, 0f, 36f, 0f)
        paintTraces(Cobalt, 0.75f, 12f, 4f, 20f, 4f, 26f, 10f, 40f, 10f)
        paintTraces(Cobalt, 0.75f, 12f, -4f, 20f, -4f, 26f, -10f, 40f, -10f)
        paintNode(-25f, 0f, 6f, CobaltNight, Cobalt)
        paintNode(0f, -25f, 6f, EmeraldNight, Emerald)
        paintCore()
        paintNode(25f, 0f, 6f, CobaltNight, Cobalt)
        paintNode(0f, 25f, 6f, EmeraldNight, Emerald)
    }
    return painter.build()
}

/** The Midnight theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun MidnightDrawerScene(availableTopOffsetPx: () -> Float, modifier: Modifier = Modifier) {
    DrawerStillScene(availableTopOffsetPx, modifier, heightToWidth = SCENE_HEIGHT / 100f) { scene ->
        drawIsoSteps(buildNightCore(scene))
    }
}
