package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/*
 * The steampunk theme's metalwork: brass frames with a rivet in each corner, gears, an airship, and
 * the workshop wall that screens are painted on. Everything is drawn in code from fixed numbers,
 * like the comic theme's printing in Comic.kt, so it looks the same every time and scales to any
 * screen. The theme shares the comic theme's layout: see `PanelInks`.
 */

/** The width of the brass frame around steampunk panels and controls. */
private val BrassFrameWidth = 3.dp

/** Polished brass, lit from the top left. */
internal val BrassBrush =
    Brush.linearGradient(listOf(SteamBrassLight, SteamBrass, SteamBrassDeep, SteamBrass))

/** A soft sheen down the face of a panel: lit at the top, a little darker at the bottom. */
private fun panelSheen(top: Float = 0f, bottom: Float = Float.POSITIVE_INFINITY) =
    Brush.verticalGradient(
        0f to Color.White.copy(alpha = 0.22f),
        0.45f to Color.Transparent,
        1f to SteamBrassDeep.copy(alpha = 0.12f),
        startY = top,
        endY = bottom,
    )

private val PanelShadow = SteamInk.copy(alpha = 0.34f)
private val PressedShade = SteamInk.copy(alpha = 0.14f)

/** Panels shorter or narrower than this are too small for rivets. */
private val RivetMinPanel = 44.dp
private val RivetInset = 7.dp
private val RivetRadius = 1.9.dp

/** A rivet: a dome of brass with a dark rim and a glint on it. */
internal fun DrawScope.drawRivet(center: Offset, radius: Float) {
    drawCircle(SteamBrassDeep, radius * 1.35f, center)
    drawCircle(SteamBrassLight, radius, center)
    drawCircle(
        Color.White.copy(alpha = 0.8f),
        radius * 0.35f,
        center - Offset(radius, radius) * 0.3f,
    )
}

/** A rivet in each corner of a [size] area that starts at [topLeft]. */
private fun DrawScope.drawCornerRivets(topLeft: Offset, size: Size) {
    if (min(size.width, size.height) < RivetMinPanel.toPx()) return
    val inset = RivetInset.toPx()
    val radius = RivetRadius.toPx()
    for (x in listOf(topLeft.x + inset, topLeft.x + size.width - inset)) {
        for (y in listOf(topLeft.y + inset, topLeft.y + size.height - inset)) {
            drawRivet(Offset(x, y), radius)
        }
    }
}

/**
 * A steampunk panel: [fill] with a sheen on it, in a riveted brass frame over a soft shadow. Like
 * the comic `inkPanel` it stands in for, the shadow falls into padding this adds on the right and
 * bottom, and shrinks while [pressed].
 */
internal fun Modifier.brassPanel(
    shape: Shape,
    fill: Color,
    pressed: Boolean,
    shadow: Dp,
): Modifier =
    padding(end = shadow, bottom = shadow)
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            val offset = (if (pressed) shadow / 3 else shadow).toPx()
            translate(offset / 2, offset) { drawOutline(outline, PanelShadow) }
            drawOutline(outline, fill)
            // A see-through panel is only a frame: whatever fills it brings its own face.
            if (fill.alpha > 0f) drawOutline(outline, panelSheen())
            if (pressed) drawOutline(outline, PressedShade)
        }
        .drawWithContent {
            drawContent()
            drawCornerRivets(Offset.Zero, size)
        }
        // The dark line is drawn over the outer edge of the brass.
        .border(1.dp, SteamInk, shape)
        .border(BrassFrameWidth, BrassBrush, shape)

/** The same panel as [brassPanel], painted straight onto a canvas as a rounded rectangle. */
internal fun DrawScope.drawBrassPanel(topLeft: Offset, size: Size, corner: Float, fill: Color) {
    val radius = CornerRadius(corner)
    val shadow = ComicShadowOffset.toPx()
    drawRoundRect(PanelShadow, topLeft + Offset(shadow / 2, shadow), size, radius)
    drawRoundRect(fill, topLeft, size, radius)
    drawRoundRect(panelSheen(topLeft.y, topLeft.y + size.height), topLeft, size, radius)
    val frame = BrassFrameWidth.toPx()
    val brass =
        Brush.linearGradient(
            listOf(SteamBrassLight, SteamBrass, SteamBrassDeep, SteamBrass),
            start = topLeft,
            end = topLeft + Offset(size.width, size.height),
        )
    drawRoundRect(
        brass,
        topLeft + Offset(frame / 2, frame / 2),
        Size(size.width - frame, size.height - frame),
        CornerRadius((corner - frame / 2).coerceAtLeast(0f)),
        style = Stroke(frame),
    )
    val line = 1.dp.toPx()
    drawRoundRect(
        SteamInk,
        topLeft + Offset(line / 2, line / 2),
        Size(size.width - line, size.height - line),
        radius,
        style = Stroke(line),
    )
    drawCornerRivets(topLeft, size)
}

/**
 * The edges of a parchment card, toasted in [color]: darkest along the left and right sides, with a
 * lighter band along the top and bottom.
 */
internal fun Modifier.burnishedEdges(color: Color): Modifier = drawWithCache {
    val reach = min(size.width * 0.3f, 30.dp.toPx()) / size.width
    val sides =
        Brush.horizontalGradient(
            0f to color,
            reach to Color.Transparent,
            1f - reach to Color.Transparent,
            1f to color,
        )
    val ends =
        Brush.verticalGradient(
            0f to color.copy(alpha = color.alpha * 0.5f),
            0.3f to Color.Transparent,
            0.7f to Color.Transparent,
            1f to color.copy(alpha = color.alpha * 0.6f),
        )
    onDrawBehind {
        drawRect(sides)
        drawRect(ends)
    }
}

private const val TOOTH_DEPTH = 0.2f
private const val GEAR_HUB = 0.24f
private const val GEAR_PORT_RING = 0.56f
private const val GEAR_PORT = 0.15f
private const val GEAR_PORTS = 5

/**
 * A gear [radius] pixels to the tips of its [teeth], around [center], as one path: an axle hole in
 * the middle and a ring of round ports in its web. [turn] rotates it, in radians.
 */
internal fun gearPath(center: Offset, radius: Float, teeth: Int, turn: Float = 0f): Path {
    val path = Path().apply { fillType = PathFillType.EvenOdd }
    val root = radius * (1f - TOOTH_DEPTH)
    val step = (2 * PI / teeth).toFloat()
    // Each tooth rises from the root circle, runs flat along the tip circle and drops back.
    val corners = listOf(0f to root, 0.14f to radius, 0.42f to radius, 0.56f to root)
    for (tooth in 0 until teeth) {
        for ((fraction, distance) in corners) {
            val angle = turn + (tooth + fraction) * step
            val x = center.x + cos(angle) * distance
            val y = center.y + sin(angle) * distance
            if (tooth == 0 && fraction == 0f) path.moveTo(x, y) else path.lineTo(x, y)
        }
    }
    path.close()
    path.addOval(Rect(center, radius * GEAR_HUB))
    for (port in 0 until GEAR_PORTS) {
        val angle = turn + port * (2 * PI / GEAR_PORTS).toFloat()
        val at = center + Offset(cos(angle), sin(angle)) * (radius * GEAR_PORT_RING)
        path.addOval(Rect(at, radius * GEAR_PORT))
    }
    return path
}

/** A brass gear outlined in [ink]. See [gearPath]. */
internal fun DrawScope.drawGear(
    center: Offset,
    radius: Float,
    teeth: Int,
    ink: Color,
    turn: Float = 0f,
    light: Color = SteamBrassLight,
    dark: Color = SteamBrass,
) {
    val path = gearPath(center, radius, teeth, turn)
    val brass =
        Brush.radialGradient(
            listOf(light, dark),
            center - Offset(radius, radius) * 0.35f,
            radius * 1.6f,
        )
    drawPath(path, brass)
    drawPath(path, ink, style = Stroke(1.2.dp.toPx()))
}

// The airship is drawn on a sheet this many units wide and tall, then scaled to fit.
private const val AIRSHIP_WIDTH = 100f
private const val AIRSHIP_HEIGHT = 56f
private val AirshipEnvelope = Rect(4f, 2f, 86f, 34f)

/**
 * An airship [width] pixels long with its top left corner at [topLeft], flying to the left: a
 * striped envelope with tail fins, and a gondola slung under it.
 */
internal fun DrawScope.drawAirship(topLeft: Offset, width: Float, ink: Color) {
    val unit = width / AIRSHIP_WIDTH
    fun at(x: Float, y: Float) = topLeft + Offset(x, y) * unit
    val line = Stroke(1.1f * unit, cap = StrokeCap.Round)
    // The tail fins go on first, behind the envelope.
    val fins =
        Path().apply {
            for ((tip, back) in listOf(4f to 12f, 32f to 24f)) {
                val a = at(74f, 18f)
                val b = at(98f, tip)
                val c = at(92f, back)
                moveTo(a.x, a.y)
                lineTo(b.x, b.y)
                lineTo(c.x, c.y)
                close()
            }
        }
    drawPath(fins, SteamCopper)
    drawPath(fins, ink, style = line)
    val envelope = Rect(at(AirshipEnvelope.left, AirshipEnvelope.top), AirshipEnvelope.size * unit)
    val canvas =
        Brush.verticalGradient(
            listOf(SteamCloud, SteamParchmentDeep, SteamBrass),
            startY = envelope.top,
            endY = envelope.bottom,
        )
    drawOval(canvas, envelope.topLeft, envelope.size)
    // The ribs of the envelope: ovals of the same height, each narrower than the last.
    for (squeeze in listOf(0.3f, 0.62f)) {
        val rib = Size(envelope.width * squeeze, envelope.height)
        drawOval(
            SteamBrassDeep.copy(alpha = 0.55f),
            Offset(envelope.center.x - rib.width / 2, envelope.top),
            rib,
            style = Stroke(0.8f * unit),
        )
    }
    drawOval(ink, envelope.topLeft, envelope.size, style = line)
    // The gondola hangs on four ropes.
    for (x in listOf(32f, 42f, 52f, 62f)) {
        drawLine(ink, at(x, 33f), at(x * 0.6f + 19f, 42f), 0.7f * unit)
    }
    val gondola = Rect(at(34f, 41f), Size(26f, 10f) * unit)
    val corner = CornerRadius(4f * unit)
    drawRoundRect(SteamCopper, gondola.topLeft, gondola.size, corner)
    drawRoundRect(ink, gondola.topLeft, gondola.size, corner, style = line)
    for (x in listOf(40f, 47f, 54f)) drawCircle(SteamBrassLight, 1.6f * unit, at(x, 45.5f))
    // The propeller, at the back of the gondola.
    drawLine(ink, at(60f, 46f), at(66f, 46f), 1.1f * unit)
    drawOval(SteamBrassDeep, at(65f, 40f), Size(2.4f, 12f) * unit)
}

/** How tall an airship [width] pixels long is. */
internal fun airshipHeight(width: Float): Float = width * AIRSHIP_HEIGHT / AIRSHIP_WIDTH

/** The default height of a top app bar: a sky bar's plate fills the bottom bar height. */
private val SkyPlateHeight = 64.dp
private val SkyPlateInset = 5.dp
private val CompactSkyPlateInset = 2.dp
private val CompactSkyPlateThreshold = 56.dp
private val SkyPlateCorner = 12.dp

/**
 * Paints a steampunk sky over a bar: clouds, a small airship and a gear behind the status bar, and
 * a brass-framed plate across the bottom [plateHeight] of the bar for its contents.
 */
internal fun Modifier.brassSkyBar(trim: SkyTrim, plateHeight: Dp = SkyPlateHeight): Modifier =
    drawBehind {
        val w = size.width
        val h = size.height
        val inset =
            (if (plateHeight < CompactSkyPlateThreshold) CompactSkyPlateInset else SkyPlateInset)
                .toPx()
        val shadow = ComicShadowOffset.toPx()
        val plateTop = (h - plateHeight.toPx()).coerceAtLeast(0f) + inset
        val plateSize = Size(w - inset * 2 - shadow, h - plateTop - inset - shadow)
        // The gear turns behind the plate, at the right; only its top shows over it.
        drawGear(Offset(w * 0.86f, plateTop + 6.dp.toPx()), 24.dp.toPx(), 12, trim.ink, turn = 0.2f)
        drawGear(Offset(w * 0.73f, plateTop + 4.dp.toPx()), 13.dp.toPx(), 9, trim.ink, turn = 0.5f)
        drawCloud(Offset(w * 0.14f, plateTop + 10.dp.toPx()), 28.dp.toPx(), trim.cloud, trim.ink)
        drawCloud(Offset(w * 0.5f, plateTop + 5.dp.toPx()), 18.dp.toPx(), trim.cloud, trim.ink)
        val airship = 46.dp.toPx()
        val room = plateTop - airshipHeight(airship)
        if (room > 2.dp.toPx()) drawAirship(Offset(w * 0.3f, room * 0.6f), airship, trim.ink)
        drawBrassPanel(Offset(inset, plateTop), plateSize, SkyPlateCorner.toPx(), trim.panel)
    }

private const val WALL_SEED = 1889
private const val WALL_STAINS = 5

/** A gear on the workshop wall: where its axle is, measured from a bottom corner, and its size. */
private class WallGear(
    val fromEnd: Boolean,
    val x: Dp,
    val up: Dp,
    val radius: Dp,
    val teeth: Int,
    val turn: Float,
)

private val WallGears =
    listOf(
        WallGear(fromEnd = false, x = 8.dp, up = 26.dp, radius = 78.dp, teeth = 16, turn = 0.1f),
        WallGear(fromEnd = false, x = 104.dp, up = 4.dp, radius = 40.dp, teeth = 11, turn = 0.42f),
        WallGear(fromEnd = true, x = 22.dp, up = 10.dp, radius = 64.dp, teeth = 14, turn = 0.3f),
        WallGear(fromEnd = true, x = 100.dp, up = 58.dp, radius = 30.dp, teeth = 9, turn = 0.05f),
    )

/**
 * Paints the workshop wall over the whole drawing area: [background] parchment with faint stains, a
 * wash of sky down from the top, and the silhouettes of gears meshing in the bottom corners. Text
 * is read on top of it, so the gears are faint.
 */
internal fun Modifier.gearworkBackdrop(background: Color, wall: GearworkTexture): Modifier =
    drawWithCache {
        val w = size.width
        val h = size.height
        val random = Random(WALL_SEED)
        val stains =
            List(WALL_STAINS) {
                Offset(random.nextFloat() * w, random.nextFloat() * h) to
                    (80 + random.nextFloat() * 160).dp.toPx()
            }
        val sky =
            Brush.verticalGradient(
                listOf(wall.sky, Color.Transparent),
                endY = min(h * 0.35f, 220.dp.toPx()),
            )
        val gears = WallGears.map { gear ->
            val x = if (gear.fromEnd) w - gear.x.toPx() else gear.x.toPx()
            val center = Offset(x, h - gear.up.toPx())
            gearPath(center, gear.radius.toPx(), gear.teeth, gear.turn)
        }
        onDrawBehind {
            drawRect(background)
            for ((center, radius) in stains) {
                drawCircle(
                    Brush.radialGradient(listOf(wall.stain, Color.Transparent), center, radius),
                    radius,
                    center,
                )
            }
            drawRect(sky)
            clipRect { for (gear in gears) drawPath(gear, wall.metal) }
        }
    }
