package com.appevol.agentsterm.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/*
 * The picture in the free space of the 90s Hacking theme's tab drawer: an old terminal alone in the
 * dark, on a wireframe floor. Its tube shows a wireframe globe, and its light is the only light:
 * it catches the edges of the case, the keys and the floor. Code rains faintly behind it. All of
 * it is one phosphor green.
 */

private const val TERMINAL_SEED = 1995

private val CaseTop = Color(0xFF17402A)
private val CaseFront = Color(0xFF102B1B)
private val CaseFoot = Color(0xFF07130B)
private val TubeCenter = Color(0xFF115029)
private val TubeEdge = Color(0xFF04140A)

private const val HORIZON_Y = 150f
private const val MIDDLE = 146f

/** The wireframe floor, brightest under the terminal and gone before the scene's edges. */
private fun DeskPainter.paintFloor() {
    val lines = Path()
    for (i in -9..9) {
        lines.addPath(
            shape(MIDDLE + i * 13f, HORIZON_Y, MIDDLE + i * 34f, DESK_HEIGHT, close = false),
        )
    }
    for (i in 0..6) {
        val y = HORIZON_Y + (DESK_HEIGHT - HORIZON_Y) * (i / 6.5f) * (i / 6.5f)
        lines.addPath(shape(0f, y, DESK_WIDTH, y, close = false))
    }
    val light = ovalLight(Hacking90sGreen, 0.55f, at(MIDDLE, 178f), 144f, 48f)
    line(lines, light, 0.8f)
}

/** One hanging trail of code: glyphs in a column, brightest at the lowest. */
private fun DeskPainter.paintRain(measurer: TextMeasurer, style: TextStyle, density: Density) {
    val random = Random(TERMINAL_SEED)
    val pitch = 14f
    val lineHeight = with(density) { style.lineHeight.toPx() }
    val columns = (DESK_WIDTH / pitch).toInt()
    for (column in 0 until columns) {
        val length = random.nextInt(5, 11)
        val text =
            (1..length).map { RAIN_GLYPHS[random.nextInt(RAIN_GLYPHS.length)] }.joinToString("\n")
        val centerX = pitch * (column + 0.5f) + 2f
        val fromMiddle = abs(centerX - MIDDLE) / MIDDLE
        val foot = 30f + random.nextFloat() * 110f
        val alpha = (0.42f - 0.34f * fromMiddle) * (0.6f + 0.4f * random.nextFloat())
        val layout = measurer.measure(text, style)
        val left = x(centerX) - layout.size.width / 2f
        val top = (y(foot) - length * lineHeight).coerceAtLeast(y(0f))
        val fade =
            Brush.verticalGradient(
                listOf(Hacking90sGreen.copy(alpha = 0f), Hacking90sGreen),
                startY = 0f,
                endY = layout.size.height.toFloat(),
            )
        val corner = Offset(left, top)
        step { drawText(layout, fade, corner, alpha = alpha) }
    }
}

/** A dark face of the case whose edge catches the light. */
private fun DeskPainter.face(path: Path, brush: Brush, edge: Float) {
    fill(path, brush)
    line(path, SolidColor(Hacking90sGreen), 0.9f, alpha = edge)
}

private fun DeskPainter.paintTerminal() {
    pool(Color.Black, 0.85f, MIDDLE, 178f, 104f, 16f)
    // The plinth, the hood behind the front, and the front.
    face(
        shape(98f, 160f, 194f, 160f, 202f, 176f, 90f, 176f),
        down(160f, 176f, CaseFoot, CaseFront),
        0.35f,
    )
    face(shape(76f, 38f, 216f, 38f, 198f, 22f, 94f, 22f), down(22f, 38f, CaseFront, CaseTop), 0.35f)
    for (i in 0 until 8) {
        val x = 118f + i * 8f
        val slot = shape(x + (x - MIDDLE) * 0.10f, 34f, x, 27f, close = false)
        line(slot, Hacking90sBackground, 1.6f)
    }
    face(box(68f, 36f, 224f, 162f, 11f), down(36f, 162f, CaseTop, CaseFoot), 0.62f)
    // The bezel, lit by the tube.
    fill(box(78f, 45f, 214f, 146f, 10f), down(45f, 146f, CaseFoot, Hacking90sGreenContainer))
    val tube = tube(85f, 52f, 207f, 139f, 2.6f)
    line(tube, SolidColor(Hacking90sGreen), 7f, alpha = 0.10f)
    line(tube, SolidColor(Hacking90sGreen), 3.5f, alpha = 0.18f)
    fill(tube, TubeEdge)
    inside(tube) { paintTubePicture() }
    line(tube, SolidColor(Hacking90sGreen), 0.8f, alpha = 0.55f)
    // A name plate, a lamp and two knobs on the chin.
    fill(box(80f, 151.6f, 100f, 154.6f, 0.8f), Hacking90sOutline)
    fill(oval(184f, 153f, 1.5f), Hacking90sGreen)
    for (x in listOf(194f, 205f)) {
        face(oval(x, 153f, 3.4f), down(149f, 157f, CaseTop, CaseFoot), 0.6f)
    }
}

private fun DeskPainter.paintTubePicture() {
    val whole = box(78f, 46f, 214f, 146f)
    fill(
        whole,
        Brush.radialGradient(
            listOf(TubeCenter, TubeEdge),
            at(MIDDLE, 92f),
            82f * unit,
        ),
    )
    paintGlobe(centerX = 168f, centerY = 94f, radius = 30f)
    paintListing()
    val scanlines = Path()
    var y = 48f
    while (y < 144f) {
        scanlines.addPath(shape(78f, y, 214f, y, close = false))
        y += 2.4f
    }
    line(scanlines, SolidColor(Color.Black), 0.9f, alpha = 0.26f)
    fill(
        shape(78f, 46f, 150f, 46f, 104f, 146f, 78f, 146f),
        down(46f, 122f, Hacking90sGlint.copy(alpha = 0.09f), Hacking90sGlint.copy(alpha = 0f)),
    )
}

/** A globe of meridians and parallels, tipped towards the viewer, with a route across it. */
private fun DeskPainter.paintGlobe(centerX: Float, centerY: Float, radius: Float) {
    val tilt = 0.42f
    val near = Path()
    val far = Path()
    fun trace(points: Int, position: (Float) -> Triple<Float, Float, Float>) {
        var wasNear: Boolean? = null
        for (i in 0..points) {
            val (px, py, pz) = position(i / points.toFloat())
            val sy = py * cos(tilt) - pz * sin(tilt)
            val depth = py * sin(tilt) + pz * cos(tilt)
            val spot = at(centerX + px * radius, centerY - sy * radius)
            val isNear = depth >= 0f
            val path = if (isNear) near else far
            if (wasNear == isNear) path.lineTo(spot.x, spot.y) else path.moveTo(spot.x, spot.y)
            wasNear = isNear
        }
    }
    val pi = PI.toFloat()
    for (i in 0 until 6) {
        val longitude = pi * i / 6f + 0.2f
        trace(72) { t ->
            val a = 2f * pi * t
            Triple(cos(a) * cos(longitude), sin(a), cos(a) * sin(longitude))
        }
    }
    for (i in -2..2) {
        val latitude = i * pi / 6f
        trace(72) { t ->
            val a = 2f * pi * t
            Triple(cos(latitude) * cos(a), sin(latitude), cos(latitude) * sin(a))
        }
    }
    pool(Hacking90sGreen, 0.30f, centerX, centerY, radius * 1.45f, radius * 1.45f)
    line(far, SolidColor(Hacking90sGreen), 0.6f, alpha = 0.22f)
    line(near, SolidColor(Hacking90sGreen), 0.8f, alpha = 0.75f)
    line(oval(centerX, centerY, radius), SolidColor(Hacking90sGreen), 2.6f, alpha = 0.18f)
    line(oval(centerX, centerY, radius), Hacking90sGreenLight, 1f)
    val route =
        Path().apply {
            moveTo(x(centerX - 15f), y(centerY + 7f))
            quadraticTo(x(centerX - 2f), y(centerY - 24f), x(centerX + 15f), y(centerY - 9f))
        }
    line(route, SolidColor(Hacking90sGreen), 3f, alpha = 0.3f)
    line(route, Hacking90sGlint, 1.1f)
    for ((dx, dy) in listOf(-15f to 7f, 15f to -9f)) {
        pool(Hacking90sGlint, 0.6f, centerX + dx, centerY + dy, 6f, 6f)
        fill(oval(centerX + dx, centerY + dy, 1.7f), Hacking90sGlint)
    }
}

/** Lines of output as bars, too small to be read, and a prompt with its block cursor. */
private fun DeskPainter.paintListing() {
    val random = Random(TERMINAL_SEED)
    val bars = Path()
    for (row in 0 until 9) {
        val y = 62f + row * 6.4f
        var x = 93f
        val end = 110f + random.nextFloat() * 18f
        while (x < end) {
            val word = minOf(3f + random.nextFloat() * 8f, end - x)
            if (word > 1.5f) bars.addPath(box(x, y, x + word, y + 2f, 0.4f))
            x += word + 2f
        }
    }
    line(bars, SolidColor(Hacking90sGreen), 1.4f, alpha = 0.12f)
    fill(bars, SolidColor(Hacking90sGreen), alpha = 0.62f)
    line(shape(93.5f, 123f, 97f, 125.6f, 93.5f, 128.2f, close = false), Hacking90sGreenLight, 1.3f)
    pool(Hacking90sGreen, 0.5f, 103f, 125.6f, 9f, 9f)
    fill(box(100.4f, 122f, 105f, 129f), Hacking90sGlint)
}

private fun DeskPainter.paintTerminalKeyboard() {
    pool(Color.Black, 0.8f, MIDDLE, 207f, 104f, 12f)
    face(
        shape(70f, 204f, 222f, 204f, 220f, 210f, 72f, 210f),
        down(204f, 210f, CaseFront, CaseFoot),
        0.4f,
    )
    face(
        shape(82f, 180f, 210f, 180f, 222f, 204f, 70f, 204f),
        down(180f, 204f, CaseTop, CaseFront),
        0.55f,
    )
    val caps =
        keys(
            back = floatArrayOf(86f, 206f, 183f),
            front = floatArrayOf(76f, 216f, 201.6f),
            rows = 5,
            columns = 14,
        )
    fill(caps, down(182f, 203f, Hacking90sGreenDeep, Hacking90sGreenContainer))
    line(caps, SolidColor(Hacking90sGreen), 0.4f, alpha = 0.35f)
}

private fun buildTerminal(
    size: Size,
    measurer: TextMeasurer,
    fontFamily: FontFamily,
    density: Density,
): DrawScope.() -> Unit {
    val painter = DeskPainter(size)
    with(painter) {
        paintRain(
            measurer,
            TextStyle(fontFamily = fontFamily, fontSize = 11.sp, lineHeight = 13.sp),
            density,
        )
        pool(Hacking90sGreen, 0.24f, MIDDLE, 98f, 146f, 98f)
        paintFloor()
        paintTerminal()
        paintTerminalKeyboard()
    }
    return painter.drawing()
}

/** The 90s Hacking theme's picture in the tab drawer's free space. See [DrawerStillScene]. */
@Composable
internal fun CodeRainDrawerScene(availableTopOffsetPx: () -> Float, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val fontFamily = MaterialTheme.typography.bodySmall.fontFamily ?: FontFamily.Monospace
    DrawerStillScene(availableTopOffsetPx, modifier) { scene ->
        buildTerminal(scene, measurer, fontFamily, this)
    }
}
