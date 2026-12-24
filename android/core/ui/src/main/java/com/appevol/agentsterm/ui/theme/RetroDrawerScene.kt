package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope

/*
 * The picture in the free space of the Retro Desktop theme's tab drawer: a beige home computer of
 * the early 2000s, with the Connect hero's green hills on its picture tube. It stands on the
 * drawer itself, held there only by soft shadows, so the scene has no edges.
 */

// Plastic, a little lighter and yellower than the drawer where the light falls on it.
private val PlasticLight = Color(0xFFFBF8EC)
private val Plastic = Color(0xFFEDE7D3)
private val PlasticShade = Color(0xFFD8D0B7)
private val PlasticSide = Color(0xFFC3BA9E)
private val PlasticDeep = Color(0xFFA49A7D)
private val PlasticEdge = Color(0xFF938A70)
private val PlasticSlot = Color(0xFF5E5743)
private val DeskShadow = Color(0xFF4A4128)
private val TubeRim = Color(0xFF2B2A26)
private val NotePaper = Color(0xFFFFE98A)
private val NoteInk = Color(0xFF9A7F2C)
private val PadLight = Color(0xFF7FA6DE)
private val PadDeep = Color(0xFF4F7CC2)

private const val EDGE = 0.7f

/** Where the monitor, the tower and the speaker stand. */
private const val STAND_Y = 166f

/** A face of plastic between two heights, lit from above, with a thin edge. */
private fun DeskPainter.plastic(path: Path, top: Float, bottom: Float, from: Color, to: Color) {
    fill(path, down(top, bottom, from, to))
    line(path, SolidColor(PlasticEdge), EDGE, alpha = 0.75f)
}

private fun DeskPainter.paintShadows() {
    pool(DeskShadow, 0.20f, 139f, 178f, 139f, 38f)
    pool(DeskShadow, 0.42f, 116f, STAND_Y - 1f, 62f, 9f)
    pool(DeskShadow, 0.50f, 224f, STAND_Y, 42f, 8f)
    pool(DeskShadow, 0.42f, 28f, STAND_Y, 25f, 6f)
}

private fun DeskPainter.paintSpeaker() {
    plastic(shape(40f, 104f, 45f, 98f, 45f, 159f, 40f, 166f), 98f, 166f, PlasticSide, PlasticDeep)
    plastic(shape(14f, 104f, 40f, 104f, 45f, 98f, 21f, 98f), 98f, 104f, PlasticLight, Plastic)
    plastic(box(14f, 104f, 40f, STAND_Y, 2f), 104f, 166f, PlasticLight, PlasticShade)
    for ((y, radius) in listOf(115f to 5f, 137f to 9.5f)) {
        fill(oval(27f, y, radius + 1.2f), down(y - radius, y + radius, PlasticDeep, PlasticLight))
        fill(oval(27f, y, radius), down(y - radius, y + radius, PlasticSlot, PlasticEdge))
        fill(oval(27f, y, radius * 0.4f), down(y - radius, y + radius, PlasticShade, PlasticSlot))
    }
    fill(oval(21f, 157f, 2.6f), PlasticDeep)
    fill(oval(20.7f, 156.5f, 2f), PlasticLight)
    fill(oval(34f, 157f, 1.1f), RetroCheckMark)
}

private fun DeskPainter.paintTower() {
    plastic(
        shape(198f, 36f, 191f, 25f, 191f, 154f, 198f, 166f),
        25f,
        166f,
        PlasticSide,
        PlasticDeep,
    )
    plastic(shape(198f, 36f, 252f, 36f, 242f, 25f, 191f, 25f), 25f, 36f, PlasticLight, Plastic)
    plastic(box(198f, 36f, 252f, STAND_Y, 2.5f), 36f, 166f, PlasticLight, PlasticShade)
    // Two disc drives and a floppy drive.
    for (y in listOf(43f, 57f)) {
        fill(box(203f, y, 247f, y + 11.5f, 1f), PlasticDeep)
        fill(
            box(203.6f, y + 0.6f, 246.4f, y + 10.9f, 0.8f),
            down(y, y + 11f, PlasticLight, Plastic),
        )
        line(shape(205f, y + 6f, 245f, y + 6f, close = false), PlasticEdge, 0.6f)
        fill(box(238f, y + 7.6f, 243f, y + 9.4f, 0.5f), PlasticDeep)
        fill(oval(207.5f, y + 8.5f, 0.8f), PlasticSlot)
    }
    fill(box(208f, 73f, 242f, 82f, 1f), PlasticShade)
    fill(box(210f, 76f, 240f, 77.8f, 0.6f), PlasticSlot)
    fill(box(233f, 79f, 238f, 80.8f, 0.4f), PlasticDeep)
    // The power button in its dish, and the lamps.
    fill(oval(225f, 98f, 7.6f), down(90f, 106f, PlasticDeep, PlasticLight))
    fill(oval(225f, 98f, 6.2f), down(92f, 104f, PlasticLight, PlasticShade))
    fill(box(209f, 96.8f, 213f, 99.2f, 0.8f), RetroCheckMark)
    fill(box(237f, 96.8f, 241f, 99.2f, 0.8f), RetroTabCap)
    // Air vents.
    for (i in 0 until 5) {
        val y = 145f + i * 3.6f
        line(shape(207f, y, 243f, y, close = false), PlasticDeep, 1.3f)
        line(shape(207f, y + 1.1f, 243f, y + 1.1f, close = false), PlasticLight, 0.6f)
    }
}

/** A yellow note stuck to the tower, a corner lifting. */
private fun DeskPainter.paintNote() {
    fill(shape(206f, 113f, 226f, 112f, 229f, 133f, 208f, 134.5f), DeskShadow.copy(alpha = 0.22f))
    fill(
        shape(205f, 112f, 225f, 110.5f, 227f, 131f, 207f, 132.5f),
        down(111f, 132f, NotePaper, Color(0xFFFFDC63)),
    )
    val scribble =
        Path().apply {
            addPath(shape(208.5f, 117f, 221.5f, 116f, close = false))
            addPath(shape(209f, 121.4f, 219f, 120.6f, close = false))
            addPath(shape(209.4f, 125.8f, 222.4f, 124.8f, close = false))
        }
    line(scribble, NoteInk, 0.9f)
}

private fun DeskPainter.paintMonitor() {
    // The swivel foot.
    plastic(oval(116f, 160f, 40f, 6.5f), 153f, 167f, PlasticShade, PlasticDeep)
    plastic(oval(116f, 157.4f, 40f, 6.5f), 151f, 164f, PlasticLight, PlasticShade)
    pool(DeskShadow, 0.45f, 116f, 155f, 30f, 5f)
    plastic(
        shape(92f, 140f, 140f, 140f, 135f, 154f, 97f, 154f),
        140f,
        154f,
        PlasticDeep,
        PlasticShade,
    )
    // The case behind the front, then the front.
    plastic(shape(50f, 24f, 182f, 24f, 168f, 10f, 70f, 10f), 10f, 24f, Plastic, PlasticShade)
    for (i in 0 until 7) {
        val x = 95f + i * 7f
        line(shape(x + (x - 118f) * 0.10f, 20f, x, 14f, close = false), PlasticDeep, 1.2f)
    }
    plastic(box(44f, 22f, 188f, 146f, 7f), 22f, 146f, PlasticLight, PlasticShade)
    line(shape(51f, 23.6f, 181f, 23.6f, close = false), Color.White, 1f)
    // The bezel slopes in to the tube: dark above, light below.
    fill(box(53f, 30f, 179f, 128f, 6f), down(30f, 128f, PlasticSide, PlasticLight))
    fill(tube(58f, 35.5f, 174f, 122.5f, 1.8f), TubeRim)
    val screen = tube(59.5f, 37f, 172.5f, 121f, 1.8f)
    inside(screen) { paintWallpaper() }
    // Buttons and the power lamp on the chin.
    for (i in 0 until 4) {
        fill(box(128f + i * 8f, 135f, 133.5f + i * 8f, 138f, 1f), PlasticDeep)
        fill(box(128f + i * 8f, 134.6f, 133.5f + i * 8f, 137f, 1f), PlasticLight)
    }
    fill(oval(167f, 136.3f, 3.6f), down(132f, 140f, PlasticDeep, PlasticLight))
    fill(oval(167f, 136.3f, 2.6f), Plastic)
    fill(oval(175f, 136.3f, 1.3f), RetroCheckMark)
}

/** The hills of the Connect hero as a desktop, with a terminal window open on it. */
private fun DeskPainter.paintWallpaper() {
    fill(box(56f, 34f, 176f, 124f), down(35f, 92f, RetroSkyColors))
    val clouds =
        listOf(
            RetroCloud(x(147f), y(58f), 11f * unit, 1f),
            RetroCloud(x(76f), y(52f), 7f * unit, 0.9f),
            RetroCloud(x(166f), y(74f), 6f * unit, 0.7f),
        )
    for (cloud in clouds) step { cloud.draw(this) }
    val far = hill(from = 92f, control = 76f, to = 98f)
    fill(far, down(82f, 112f, RetroFarHillColors))
    val near = hill(from = 112f, control = 98f, to = 80f)
    fill(near, down(84f, 122f, RetroNearHillColors))
    inside(near) { pool(RetroHillSunlight, 0.7f, 166f, 84f, 48f, 22f) }
    paintWindow()
    // The taskbar.
    fill(box(56f, 113.5f, 176f, 124f), down(113.5f, 122f, Color(0xFF3F83F2), Color(0xFF1B4BC0)))
    fill(box(52f, 113.5f, 80f, 124f, 3f), down(113.5f, 122f, Color(0xFF5DB259), RetroStartGreen))
    fill(box(83f, 115.4f, 108f, 120f, 1f), Color(0xFF1C49B4))
    fill(box(155f, 113.5f, 176f, 124f), Color(0xFF38A0EE))
    paintGlass()
}

private fun DeskPainter.hill(from: Float, control: Float, to: Float): Path =
    Path().apply {
        moveTo(x(56f), y(from))
        cubicTo(x(90f), y(control), x(130f), y(control), x(176f), y(to))
        lineTo(x(176f), y(124f))
        lineTo(x(56f), y(124f))
        close()
    }

private fun DeskPainter.paintWindow() {
    pool(Color.Black, 0.35f, 101f, 84f, 40f, 26f)
    fill(box(72f, 62f, 128f, 102f, 2f), RetroWindowFrame)
    fill(box(72.6f, 62.6f, 127.4f, 68f, 1.6f), down(62f, 68f, Color(0xFF4C93FF), RetroWindowFrame))
    fill(box(121.6f, 63.4f, 125.8f, 67f, 0.8f), Color(0xFFE0583A))
    fill(box(75f, 64.4f, 93f, 66f, 0.6f), Color.White.copy(alpha = 0.85f))
    fill(box(73.4f, 68.6f, 126.6f, 100.6f), Color(0xFF14181F))
    val output = listOf(26f, 38f, 18f, 32f)
    output.forEachIndexed { row, length ->
        val y = 73f + row * 5.4f
        fill(box(76.5f, y, 79f, y + 1.7f, 0.4f), Color(0xFF7BE47D))
        fill(box(81f, y, 81f + length, y + 1.7f, 0.4f), Color(0xFFC9D3DE))
    }
    fill(box(76.5f, 94.6f, 79f, 96.3f, 0.4f), Color(0xFF7BE47D))
    fill(box(81f, 93.6f, 83.4f, 97f), Color.White)
}

/** The curve of the tube: a darker rim, and a pane of light across the upper corner. */
private fun DeskPainter.paintGlass() {
    val rim = tube(59.5f, 37f, 172.5f, 121f, 1.8f)
    line(rim, SolidColor(Color.Black), 5f, alpha = 0.10f)
    line(rim, SolidColor(Color.Black), 2.4f, alpha = 0.18f)
    fill(
        shape(56f, 34f, 122f, 34f, 78f, 124f, 56f, 124f),
        down(34f, 108f, Color.White.copy(alpha = 0.24f), Color.White.copy(alpha = 0.02f)),
    )
}

private fun DeskPainter.paintKeyboard() {
    pool(DeskShadow, 0.42f, 114f, 206f, 92f, 11f)
    plastic(
        shape(38f, 204f, 190f, 204f, 189f, 210f, 39f, 210f),
        204f,
        210f,
        PlasticShade,
        PlasticDeep,
    )
    plastic(shape(51f, 176f, 177f, 176f, 190f, 204f, 38f, 204f), 176f, 204f, Plastic, PlasticLight)
    fill(shape(54f, 178.4f, 174f, 178.4f, 185f, 201f, 43f, 201f), PlasticSide)
    val back = floatArrayOf(54.6f, 173.4f, 179f)
    val front = floatArrayOf(43.6f, 184.4f, 201f)
    fill(keys(back, front, rows = 5, columns = 15), down(179f, 201f, PlasticLight, Color.White))
}

private fun DeskPainter.paintMouse() {
    fill(shape(204f, 178f, 252f, 178f, 264f, 209f, 210f, 209f), DeskShadow.copy(alpha = 0.18f))
    fill(shape(204f, 176f, 252f, 176f, 264f, 207f, 210f, 207f), down(176f, 207f, PadDeep, PadLight))
    val cable =
        Path().apply {
            moveTo(x(232f), y(184f))
            cubicTo(x(230f), y(170f), x(262f), y(178f), x(264f), y(164f))
            cubicTo(x(265f), y(156f), x(258f), y(154f), x(250f), y(155f))
        }
    line(cable, PlasticEdge, 1.7f)
    line(cable, Plastic, 0.8f)
    pool(DeskShadow, 0.55f, 233f, 198f, 16f, 8f)
    val body = box(223f, 181f, 243f, 203f, 9.5f)
    plastic(body, 181f, 203f, Color.White, PlasticShade)
    line(shape(223.4f, 190f, 242.6f, 190f, close = false), PlasticEdge, 0.6f)
    line(shape(233f, 181.4f, 233f, 190f, close = false), PlasticEdge, 0.6f)
    fill(box(231.8f, 183.6f, 234.2f, 188f, 1.2f), PlasticSlot)
}

private fun buildRetroDesk(size: Size): DrawScope.() -> Unit {
    val painter = DeskPainter(size, shift = 7f)
    with(painter) {
        paintShadows()
        paintSpeaker()
        paintMouse()
        paintTower()
        paintNote()
        paintMonitor()
        paintKeyboard()
    }
    return painter.drawing()
}

/** The Retro Desktop theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun RetroDrawerScene(availableTopOffsetPx: () -> Float, modifier: Modifier = Modifier) {
    DrawerStillScene(availableTopOffsetPx, modifier) { scene -> buildRetroDesk(scene) }
}
