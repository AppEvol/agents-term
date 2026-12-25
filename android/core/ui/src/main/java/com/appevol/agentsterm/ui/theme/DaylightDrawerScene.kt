package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor

/*
 * Daylight's drawer picture: a small campus of glass servers on a bright floor. The hero's emerald
 * core floats over the tallest one, and circuit traces join it to its neighbors. See
 * IsometricScene.kt for the units.
 */

private const val SCENE_HEIGHT = 84f
private const val FLOOR_Y = 57f
private const val EDGE = 0.32f

private val BlueServer =
    IsoPaint(
        top = Color.White to Color(0xFFE3EDFF),
        left = Color(0xFFE6EFFF) to Color(0xFFCBDDFD),
        right = Color(0xFFC3D8FD) to Color(0xFFA9C6FB),
        line = DaylightHeroBlue.copy(alpha = 0.48f),
    )
private val MintServer =
    IsoPaint(
        top = Color.White to Color(0xFFE2F8EF),
        left = Color(0xFFE4F8F0) to Color(0xFFC9F0E1),
        right = Color(0xFFC0EDDC) to Color(0xFF9FE2C9),
        line = DaylightHeroEmerald.copy(alpha = 0.48f),
    )
private val WhitePlate =
    IsoPaint(
        top = Color.White to Color(0xFFEAF2FF),
        left = Color(0xFFD5E4FE) to Color(0xFFC3D8FD),
        right = Color(0xFFB9D0FC) to Color(0xFFB4E6D6),
        line = DaylightHeroBlue.copy(alpha = 0.40f),
    )
private val EmeraldGem =
    IsoPaint(
        top = Color(0xFFB9F6DA) to Color(0xFF86EBC2),
        left = Color(0xFF5FDFAE) to Color(0xFF34D399),
        right = Color(0xFF2CC48D) to Color(0xFF10B981),
        line = Color(0xFF0B9467).copy(alpha = 0.8f),
    )
private val ClearGlass =
    IsoPaint(
        top = Color.White.copy(alpha = 0.55f) to Color.White.copy(alpha = 0.25f),
        left = Color(0xFFDCE8FF).copy(alpha = 0.26f) to Color(0xFFC3D8FD).copy(alpha = 0.18f),
        right = Color(0xFFC3D8FD).copy(alpha = 0.28f) to Color(0xFFA9C6FB).copy(alpha = 0.22f),
        line = DaylightHeroBlue.copy(alpha = 0.45f),
    )

private fun IsoPainter.paintFloor() {
    pool(Color.White, 0f, 0f, 41f)
    line(
        floorGrid(step = 6f, reach = 6),
        floorFade(DaylightHeroBlue.copy(alpha = 0.20f), 0f, 0f, 38f),
        0.22f,
    )
}

private fun IsoPainter.paintTrace(color: Color, vararg points: Float) {
    val soft = SolidColor(color.copy(alpha = 0.60f))
    line(floorLine(points), soft, 0.42f)
    val pad = floorCircle(points[points.size - 2], points[points.size - 1], 1.15f)
    fill(pad, SolidColor(Color.White))
    line(pad, soft, 0.42f)
}

/** A rack of glass: seams between its units, and a lamp and a vent on each. */
private fun IsoPainter.paintServer(box: IsoBox, paint: IsoPaint, units: Int, lamp: Color) {
    pool(DaylightShadow.copy(alpha = 0.26f), box.centerX + 1f, box.centerY + 1f, box.width * 1.05f)
    box(box, paint, EDGE)
    val pitch = box.height / units
    val ink = SolidColor(paint.line.copy(alpha = 0.34f))
    val vent = SolidColor(paint.line.copy(alpha = 0.42f))
    for (i in 0 until units) {
        val foot = pitch * i
        if (i > 0) {
            for (side in IsoSide.entries) line(panel(box, side, 0f, 1f, foot, foot), ink, EDGE)
        }
        val low = foot + pitch * 0.38f
        val high = foot + pitch * 0.62f
        fill(panel(box, IsoSide.LEFT, 0.12f, 0.24f, low, high), SolidColor(lamp))
        fill(panel(box, IsoSide.LEFT, 0.36f, if (i % 2 == 0) 0.88f else 0.70f, low, high), vent)
    }
}

private fun IsoPainter.paintCampus() {
    val blue = DaylightHeroBlue
    val emerald = DaylightHeroEmerald
    paintTrace(blue, 0f, -4f, 0f, -24f, 8f, -32f)
    paintTrace(emerald, 4f, -4f, 4f, -18f, 14f, -28f, 14f, -34f)
    paintTrace(emerald, -4f, 0f, -26f, 0f, -34f, 8f)
    paintTrace(blue, -4f, 4f, -18f, 4f, -28f, 14f, -34f, 14f)
    paintTrace(blue, 4f, 0f, 24f, 0f, 32f, -8f)
    paintTrace(emerald, 4f, 4f, 20f, 4f, 24f, 8f, 24f, 14f)
    paintTrace(emerald, 0f, 4f, 0f, 24f, -8f, 32f)
    paintTrace(blue, 4f, 4f, 4f, 20f, 8f, 24f, 14f, 24f)

    paintServer(IsoBox(-27f, -5f, 0f, 9f, 9f, 17f), MintServer, units = 4, lamp = blue)
    paintServer(IsoBox(-5f, -27f, 0f, 9f, 9f, 24f), BlueServer, units = 5, lamp = emerald)

    pool(DaylightShadow.copy(alpha = 0.22f), 1f, 1f, 19f)
    box(IsoBox(-13f, -13f, 0f, 26f, 26f, 2f), WhitePlate, EDGE)
    paintServer(IsoBox(-8f, -8f, 2f, 16f, 16f, 27f), BlueServer, units = 5, lamp = emerald)
    pool(DaylightHeroEmerald.copy(alpha = 0.45f), 0f, 0f, 8f, z = 29f)
    glow(DaylightHeroEmerald.copy(alpha = 0.22f), at(0f, 0f, 39f), 14f)
    val shell = isoCube(0f, 0f, 33f, 12f)
    box(shell.inset(3f), EmeraldGem, EDGE)
    box(shell, ClearGlass, EDGE)

    paintServer(IsoBox(19f, -6f, 0f, 9f, 9f, 13f), MintServer, units = 3, lamp = blue)
    paintServer(IsoBox(-6f, 19f, 0f, 9f, 9f, 9f), BlueServer, units = 2, lamp = emerald)
    pool(DaylightShadow.copy(alpha = 0.22f), 22f, 22f, 6f)
    box(isoCube(21f, 21f, 0f, 5f), MintServer, EDGE)
}

internal fun buildDaylightCampus(scene: Size): RecordedScene {
    val painter = isoPainter(scene, SCENE_HEIGHT, FLOOR_Y)
    painter.paintFloor()
    painter.paintCampus()
    return painter.build()
}

/** The Daylight theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun DaylightDrawerScene(availableTopOffsetPx: () -> Float, modifier: Modifier = Modifier) {
    DrawerStillScene(availableTopOffsetPx, modifier, heightToWidth = SCENE_HEIGHT / 100f) { scene ->
        buildDaylightCampus(scene).asDrawLambda()
    }
}
