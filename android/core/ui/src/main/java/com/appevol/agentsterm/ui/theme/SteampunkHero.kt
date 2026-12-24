package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/*
 * The steampunk theme's pictures: the workshop on the connect screen, with a round window onto an
 * evening sky, and the brass automaton that works there. Drawn in code from fixed numbers, like the
 * comic theme's pictures in ComicArt.kt.
 */

// ---- The workshop ----

private val WorkshopWall =
    Brush.verticalGradient(listOf(SteamParchmentLight, SteamParchmentLight, SteamParchment))
private val WallGearColor = SteamBrass.copy(alpha = 0.16f)
private val FloorColor = Color(0xFF9C6535)
private val FloorSeam = SteamInk.copy(alpha = 0.45f)
internal val CopperLight = Color(0xFFE39A62)
private val CopperDark = Color(0xFF8C4520)
internal val SunColor = Color(0xFFFFF0C4)

private const val WINDOW_RIVETS = 20
private const val GAUGE_TICKS = 7

/** A length of copper pipe, with its light running along it. */
private class Pipe(val bounds: Rect, val copper: Brush)

private class RoundWindow(
    val center: Offset,
    val radius: Float,
    val pane: Path,
    val sky: Brush,
    val frame: Stroke,
    val brass: Brush,
    val rivets: List<Offset>,
)

private class Gauge(
    val center: Offset,
    val radius: Float,
    val ticks: List<Pair<Offset, Offset>>,
    val needle: Offset,
)

private class Workshop(
    val wallGears: List<Path>,
    val pipes: List<Pipe>,
    val couplings: List<Pipe>,
    val window: RoundWindow,
    val airship: CachedAirship,
    val gauge: Gauge,
    val gear: CachedGear,
)

private fun horizontalPipe(bounds: Rect) =
    Pipe(
        bounds,
        Brush.verticalGradient(
            0f to CopperLight,
            0.35f to SteamCopper,
            1f to CopperDark,
            startY = bounds.top,
            endY = bounds.bottom,
        ),
    )

private fun verticalPipe(bounds: Rect) =
    Pipe(
        bounds,
        Brush.horizontalGradient(
            0f to CopperLight,
            0.35f to SteamCopper,
            1f to CopperDark,
            startX = bounds.left,
            endX = bounds.right,
        ),
    )

private fun pointOn(center: Offset, radius: Float, degrees: Float): Offset {
    val angle = degrees * PI.toFloat() / 180f
    return center + Offset(cos(angle), sin(angle)) * radius
}

private fun buildWindow(center: Offset, radius: Float): RoundWindow {
    val frame = radius * 0.15f
    return RoundWindow(
        center = center,
        radius = radius,
        pane = Path().apply { addOval(Rect(center, radius)) },
        sky =
            Brush.verticalGradient(
                listOf(SteamSkyDeep, SteamSky, SunColor),
                startY = center.y - radius,
                endY = center.y + radius,
            ),
        frame = Stroke(frame),
        brass =
            Brush.linearGradient(
                listOf(SteamBrassLight, SteamBrass, SteamBrassDeep),
                center - Offset(radius, radius),
                center + Offset(radius, radius),
            ),
        rivets =
            List(WINDOW_RIVETS) {
                pointOn(center, radius - frame / 2, it * 360f / WINDOW_RIVETS + 9f)
            },
    )
}

private fun buildGauge(center: Offset, radius: Float): Gauge =
    Gauge(
        center = center,
        radius = radius,
        ticks =
            List(GAUGE_TICKS) {
                val degrees = 150f + it * 240f / (GAUGE_TICKS - 1)
                pointOn(center, radius * 0.52f, degrees) to pointOn(center, radius * 0.7f, degrees)
            },
        needle = pointOn(center, radius * 0.56f, 305f),
    )

/**
 * Lays the workshop out from its right edge, where the automaton stands, in units of the height
 * [h], so that a wider hero only gains wall on the left.
 */
private fun Density.buildWorkshop(w: Float, h: Float): Workshop {
    val pipe = h * 0.05f
    val top = h * 0.02f
    val gaugeCenter = Offset(w - h * 1.17f, h * 0.24f)
    val coupling = h * 0.018f
    return Workshop(
        wallGears =
            listOf(
                gearPath(Offset(h * 0.02f, h * 0.86f), h * 0.34f, 16, 0.1f),
                gearPath(Offset(h * 0.44f, h * 0.98f), h * 0.17f, 10, 0.36f),
            ),
        pipes =
            listOf(
                verticalPipe(
                    Rect(gaugeCenter.x - pipe / 3, top, gaugeCenter.x + pipe / 3, gaugeCenter.y),
                ),
                horizontalPipe(Rect(-pipe, top, w + pipe, top + pipe)),
            ),
        couplings =
            listOf(h * 0.2f, h * 0.72f, w - h * 0.92f, w - h * 0.2f).map { x ->
                horizontalPipe(
                    Rect(x, top - coupling, x + pipe * 0.8f, top + pipe + coupling),
                )
            },
        window = buildWindow(Offset(w - h * 0.47f, h * 0.44f), h * 0.52f),
        airship = prepareAirship(Offset(w - h * 0.83f, h * 0.13f), h * 0.23f),
        gauge = buildGauge(gaugeCenter, h * 0.1f),
        gear =
            prepareGear(
                this,
                Offset(w - h * 0.9f, h * 0.87f),
                h * 0.11f,
                9,
                turn = 0.3f,
                light = CopperLight,
                dark = SteamCopper,
            ),
    )
}

/**
 * The automaton's workshop: a parchment wall with the shadows of gears on it, copper pipes that
 * feed a pressure gauge, and a riveted porthole with an airship passing in the evening light. The
 * left side, where the title is read, stays plain.
 */
internal fun Modifier.steampunkWorkshop(): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    if (w <= 0f || h <= 0f) return@drawWithCache onDrawBehind {}
    val shop = buildWorkshop(w, h)
    val line = 1.25.dp.toPx()
    // On a narrow phone the text reaches the window, so nothing more stands between them.
    val roomy = w > h * 2.2f
    val floorTop = h * 0.915f
    val seams = List((w / (h * 0.42f)).toInt() + 1) { w - h * (0.2f + it * 0.42f) }
    onDrawBehind {
        drawRect(WorkshopWall)
        for (gear in shop.wallGears) drawPath(gear, WallGearColor)
        drawWindow(shop.window, shop.airship, line)
        for (pipe in shop.pipes) drawPipe(pipe, line)
        for (coupling in shop.couplings) drawPipe(coupling, line)
        if (roomy) drawGauge(shop.gauge, line)
        if (roomy) drawCachedGear(shop.gear, SteamInk)
        drawRect(FloorColor, Offset(0f, floorTop), Size(w, h - floorTop))
        drawLine(SteamInk, Offset(0f, floorTop), Offset(w, floorTop), line * 1.5f)
        for (x in seams) drawLine(FloorSeam, Offset(x, floorTop), Offset(x - h * 0.04f, h), line)
    }
}

private fun DrawScope.drawPipe(pipe: Pipe, line: Float) {
    val bounds = pipe.bounds
    drawRect(pipe.copper, bounds.topLeft, bounds.size)
    drawRect(SteamInk, bounds.topLeft, bounds.size, style = Stroke(line))
}

private fun DrawScope.drawWindow(window: RoundWindow, airship: CachedAirship, line: Float) {
    val center = window.center
    val r = window.radius
    clipPath(window.pane) {
        drawCircle(window.sky, r, center)
        drawCircle(SunColor, r * 0.3f, center + Offset(-r * 0.42f, r * 0.42f))
        drawCloud(center + Offset(-r * 0.62f, r * 0.62f), r * 0.32f, SteamCloud, SteamInk)
        drawCloud(center + Offset(r * 0.5f, -r * 0.3f), r * 0.3f, SteamCloud, SteamInk)
        drawCachedAirship(airship, SteamInk)
    }
    val inner = r - window.frame.width
    drawCircle(window.brass, r - window.frame.width / 2, center, style = window.frame)
    drawCircle(SteamInk, r, center, style = Stroke(line))
    drawCircle(SteamInk, inner, center, style = Stroke(line))
    for (rivet in window.rivets) drawRivet(rivet, line)
}

private fun DrawScope.drawGauge(gauge: Gauge, line: Float) {
    val rim = gauge.radius * 0.2f
    drawCircle(SteamCloud, gauge.radius, gauge.center)
    drawCircle(SteamBrass, gauge.radius - rim / 2, gauge.center, style = Stroke(rim))
    drawCircle(SteamInk, gauge.radius, gauge.center, style = Stroke(line))
    drawCircle(SteamInk, gauge.radius - rim, gauge.center, style = Stroke(line * 0.7f))
    for ((from, to) in gauge.ticks) drawLine(SteamInk, from, to, line * 0.8f)
    drawLine(SteamRed, gauge.center, gauge.needle, line * 1.4f, StrokeCap.Round)
    drawCircle(SteamInk, line * 1.4f, gauge.center)
}

// ---- The automaton ----

// It is drawn on the same sheet as the comic robot: 124 units wide and 130 tall.
private const val AUTOMATON_INK_WIDTH = 2.1f
private const val AUTOMATON_HEAD_TILT = -5f

private val AutomatonInk =
    Stroke(AUTOMATON_INK_WIDTH, cap = StrokeCap.Round, join = StrokeJoin.Round)
private val HatFelt = Color(0xFF4A3222)
private val Steel = Color(0xFFD9CDB0)
private val Glow = Color(0xFFFFC42E)
private val Ember = Color(0xFFF07A1E)
private val Soot = Color(0xFF2A1D14)
private val SteamPuff = Color(0xFFFFFAEC)
private val PuffLine = SteamInkMuted

private val AutomatonNeck = Offset(59f, 73f)
private val HeadBounds = Rect(34f, 35f, 84f, 71f)
private val BoilerBounds = Rect(33f, 74f, 85f, 114f)
private val DoorCenter = Offset(59f, 95f)
private val NearEye = Offset(48f, 50f)
private val Monocle = Offset(70f, 49f)
private val BadgeCenter = Offset(70f, 27f)
private val KeyUpper = Offset(107f, 74f)
private val KeyLower = Offset(107f, 91f)

/** A plain part of the automaton: a flat piece of metal inside an ink outline. */
private class Plate(val shape: Path, val fill: Brush) {
    constructor(shape: Path, fill: Color) : this(shape, SolidColor(fill))
}

private class Limb(val path: Path, val width: Float) {
    val outer =
        Stroke(width + AUTOMATON_INK_WIDTH * 2, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val inner = Stroke(width, cap = StrokeCap.Round, join = StrokeJoin.Round)
}

private fun rounded(left: Float, top: Float, right: Float, bottom: Float, corner: Float): Path =
    Path().apply {
        addRoundRect(RoundRect(left, top, right, bottom, CornerRadius(corner)))
    }

private fun polyline(points: List<Offset>): Path =
    Path().apply {
        points.forEachIndexed { index, point ->
            if (index == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
        }
    }

private fun brassOver(bounds: Rect): Brush =
    Brush.linearGradient(
        listOf(SteamBrassLight, Color(0xFFE6B24E), SteamBrass),
        bounds.topLeft,
        bounds.bottomRight,
    )

private fun copperOver(bounds: Rect): Brush =
    Brush.horizontalGradient(
        listOf(CopperLight, Color(0xFFC9743C), CopperDark),
        bounds.left,
        bounds.right,
    )

/** A top hat's crown: a little wider at the top than at the brim. */
private fun hatCrown(): Path =
    Path().apply {
        moveTo(41f, 34f)
        lineTo(38f, 13f)
        quadraticTo(59f, 8f, 80f, 13f)
        lineTo(77f, 34f)
        close()
    }

private fun hatBand(): Path =
    Path().apply {
        moveTo(39.9f, 26f)
        lineTo(78.1f, 26f)
        lineTo(77f, 34f)
        lineTo(41f, 34f)
        close()
    }

/** A handlebar moustache, cut from sheet metal. */
private fun moustache(): Path =
    Path().apply {
        moveTo(59f, 60f)
        cubicTo(53f, 56.5f, 47f, 60f, 45f, 63f)
        cubicTo(43f, 65f, 40f, 64f, 39f, 61f)
        cubicTo(38f, 68f, 48f, 71f, 59f, 65f)
        cubicTo(70f, 71f, 80f, 68f, 79f, 61f)
        cubicTo(78f, 64f, 75f, 65f, 73f, 63f)
        cubicTo(71f, 60f, 65f, 56.5f, 59f, 60f)
        close()
    }

/** An open-ended wrench standing on its handle. */
private fun wrench(): Path =
    Path().apply {
        moveTo(11f, 70f)
        lineTo(8.5f, 46f)
        cubicTo(1f, 43f, 0f, 34f, 5f, 29f)
        lineTo(7f, 37f)
        lineTo(13f, 36.5f)
        lineTo(13f, 28f)
        cubicTo(20f, 32f, 20f, 42f, 14.5f, 45.5f)
        lineTo(17f, 69.5f)
        close()
    }

/** Everything about the automaton that is worth building only once per size. */
internal class CachedAutomaton {
    private val behind =
        listOf(
            Plate(rounded(84f, 80f, 102f, 85f, 1f), SteamBrassDeep),
            Plate(wrench(), Steel),
        )
    private val legs =
        listOf(Limb(polyline(listOf(Offset(49f, 112f), Offset(48f, 121f))), 6f)) +
            Limb(polyline(listOf(Offset(69f, 112f), Offset(70f, 121f))), 6f)
    private val boots =
        listOf(
            Plate(rounded(36f, 119f, 55f, 128f, 4.5f), HatFelt),
            Plate(rounded(63f, 119f, 82f, 128f, 4.5f), HatFelt),
        )
    private val farArm =
        Limb(polyline(listOf(Offset(84f, 84f), Offset(94f, 94f), Offset(93f, 104f))), 6.5f)
    private val nearArm =
        Limb(polyline(listOf(Offset(34f, 86f), Offset(22f, 82f), Offset(15f, 66f))), 6.5f)
    private val boiler = Plate(rounded(33f, 74f, 85f, 114f, 13f), copperOver(BoilerBounds))
    private val bands =
        listOf(
            Plate(rounded(32f, 78f, 86f, 83f, 1.5f), SteamBrassLight),
            Plate(rounded(32f, 106f, 86f, 111f, 1.5f), SteamBrassLight),
        )
    private val bandRivets =
        listOf(38f, 48f, 70f, 80f).flatMap { listOf(Offset(it, 80.5f), Offset(it, 108.5f)) }
    private val fire = Brush.radialGradient(listOf(Glow, Ember, Color(0xFFB8401A)), DoorCenter, 9f)
    private val collar = Plate(rounded(46f, 69f, 72f, 76f, 3f), SteamBrassDeep)
    private val ears =
        listOf(
            Plate(rounded(29f, 46f, 36f, 59f, 2.5f), SteamCopper),
            Plate(rounded(82f, 46f, 89f, 59f, 2.5f), SteamCopper),
        )
    private val face = Plate(rounded(34f, 35f, 84f, 71f, 13f), brassOver(HeadBounds))
    private val whiskers = Plate(moustache(), HatFelt)
    private val hat =
        listOf(
            Plate(hatCrown(), HatFelt),
            Plate(hatBand(), SteamVerdigris),
            Plate(rounded(29f, 32f, 89f, 38f, 3f), HatFelt),
        )
    private val badge = gearPath(BadgeCenter, 7.5f, 8, 0.2f)
    private val nearEyeGlow =
        Brush.radialGradient(listOf(Color.White, Glow), NearEye - Offset(1.5f, 1.5f), 6f)
    private val monocleGlow =
        Brush.radialGradient(listOf(Color.White, Glow), Monocle - Offset(2f, 2f), 8f)
    private val chain =
        Path().apply {
            moveTo(79f, 53f)
            quadraticTo(88f, 66f, 80f, 74f)
        }

    /** Draws the automaton on its sheet, with its feet at the bottom. */
    fun draw(scope: DrawScope) {
        with(scope) {
            drawKeyRing(KeyUpper)
            drawKeyRing(KeyLower)
            for (plate in behind) drawPlate(plate)
            for (leg in legs) drawLimb(leg, Steel)
            for (boot in boots) drawPlate(boot)
            drawLimb(farArm, SteamBrass)
            drawInkedCircle(Offset(93f, 106f), 5.5f, SolidColor(SteamBrassLight))
            drawBoiler()
            drawLimb(nearArm, SteamBrass)
            drawInkedCircle(Offset(14f, 64f), 6f, SolidColor(SteamBrassLight))
            drawPlate(collar)
            rotate(AUTOMATON_HEAD_TILT, AutomatonNeck) { drawHead() }
        }
    }

    private fun DrawScope.drawBoiler() {
        drawPlate(boiler)
        for (band in bands) drawPlate(band)
        for (rivet in bandRivets) drawCircle(SteamBrassDeep, 1.2f, rivet)
        drawInkedCircle(DoorCenter, 11f, SolidColor(SteamBrass))
        drawInkedCircle(DoorCenter, 7.5f, fire)
        for (x in listOf(-3f, 0.5f, 4f)) {
            val bar = DoorCenter + Offset(x - 0.5f, 0f)
            drawLine(Soot, bar - Offset(0f, 6f), bar + Offset(0f, 6f), 1.5f)
        }
    }

    private fun DrawScope.drawHead() {
        drawPuffs()
        for (ear in ears) drawPlate(ear)
        drawPlate(face)
        drawInkedCircle(NearEye, 7f, SolidColor(Soot))
        drawCircle(nearEyeGlow, 4.8f, NearEye)
        drawPath(chain, SteamInk, style = Stroke(1.4f, cap = StrokeCap.Round))
        drawInkedCircle(Monocle, 10.5f, SolidColor(SteamBrassLight))
        drawInkedCircle(Monocle, 7.5f, SolidColor(Soot))
        drawCircle(monocleGlow, 5.6f, Monocle)
        drawPlate(whiskers)
        for (plate in hat) drawPlate(plate)
        drawPath(badge, SteamBrassLight)
        drawPath(badge, SteamInk, style = Stroke(1.2f))
        // Its ports would be specks at this size, so a hub covers them.
        drawCircle(SteamBrassLight, 4.8f, BadgeCenter)
        drawCircle(SteamInk, 1.7f, BadgeCenter)
    }

    /** Steam from the hat, which is also the boiler's chimney. */
    private fun DrawScope.drawPuffs() {
        drawInkedCircle(Offset(67f, 5f), 3.6f, SolidColor(SteamPuff), PuffLine)
        drawInkedCircle(Offset(76f, 0.5f), 5f, SolidColor(SteamPuff), PuffLine)
    }

    private fun DrawScope.drawKeyRing(center: Offset) {
        drawCircle(SteamInk, 7f, center, style = Stroke(5f + AUTOMATON_INK_WIDTH * 2))
        drawCircle(SteamBrass, 7f, center, style = Stroke(5f))
    }

    private fun DrawScope.drawPlate(plate: Plate) {
        drawPath(plate.shape, plate.fill)
        drawPath(plate.shape, SteamInk, style = AutomatonInk)
    }

    private fun DrawScope.drawLimb(limb: Limb, metal: Color) {
        drawPath(limb.path, SteamInk, style = limb.outer)
        drawPath(limb.path, metal, style = limb.inner)
    }

    private fun DrawScope.drawInkedCircle(
        center: Offset,
        radius: Float,
        fill: Brush,
        ink: Color = SteamInk,
    ) {
        drawCircle(fill, radius, center)
        drawCircle(ink, radius, center, style = AutomatonInk)
    }
}
