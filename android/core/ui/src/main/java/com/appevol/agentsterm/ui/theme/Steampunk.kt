package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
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
import androidx.compose.ui.unit.Density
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
internal val BrassFrameWidth = 3.dp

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

internal val PanelShadow = SteamInk.copy(alpha = 0.34f)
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
private fun DrawScope.drawCornerRivets(
    topLeft: Offset,
    size: Size,
    inset: Float = RivetInset.toPx(),
    radius: Float = RivetRadius.toPx(),
) {
    if (min(size.width, size.height) < RivetMinPanel.toPx()) return
    val left = topLeft.x + inset
    val right = topLeft.x + size.width - inset
    val top = topLeft.y + inset
    val bottom = topLeft.y + size.height - inset
    drawRivet(Offset(left, top), radius)
    drawRivet(Offset(right, top), radius)
    drawRivet(Offset(left, bottom), radius)
    drawRivet(Offset(right, bottom), radius)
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
        .drawWithCache {
            val outline = shape.createOutline(size, layoutDirection, this)
            val offset = (if (pressed) shadow / 3 else shadow).toPx()
            val sheen = if (fill.alpha > 0f) panelSheen(bottom = size.height) else null
            val showRivets = min(size.width, size.height) >= RivetMinPanel.toPx()
            val rivetInset = RivetInset.toPx()
            val rivetRadius = RivetRadius.toPx()
            onDrawWithContent {
                translate(offset / 2, offset) { drawOutline(outline, PanelShadow) }
                drawOutline(outline, fill)
                // A see-through panel is only a frame: whatever fills it brings its own face.
                if (sheen != null) drawOutline(outline, sheen)
                if (pressed) drawOutline(outline, PressedShade)
                drawContent()
                if (showRivets) drawCornerRivets(Offset.Zero, size, rivetInset, rivetRadius)
            }
        }
        // The dark line is drawn over the outer edge of the brass.
        .border(1.dp, SteamInk, shape)
        .border(BrassFrameWidth, BrassBrush, shape)

/**
 * A panel that cannot be pressed: the same size as a [brassPanel], but lying flat, in a tarnished
 * frame with no sheen, rivets or shadow.
 */
internal fun Modifier.tarnishedPanel(shape: Shape, fill: Color, shadow: Dp): Modifier =
    padding(end = shadow, bottom = shadow)
        .border(ComicInkWidth, SteamInkFaint.copy(alpha = 0.8f), shape)
        .background(fill, shape)

/** The riveted brass frame of a [brassPanel], over a card that has a face of its own. */
internal fun Modifier.rivetedFrame(shape: Shape): Modifier = drawWithCache {
    val inset = RivetInset.toPx()
    val radius = RivetRadius.toPx()
    onDrawWithContent {
        drawContent()
        drawCornerRivets(Offset.Zero, size, inset, radius)
    }
}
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
    for (tooth in 0 until teeth) {
        val baseAngle = turn + tooth * step
        val a0 = baseAngle
        val a1 = baseAngle + 0.14f * step
        val a2 = baseAngle + 0.42f * step
        val a3 = baseAngle + 0.56f * step
        val x0 = center.x + cos(a0) * root
        val y0 = center.y + sin(a0) * root
        if (tooth == 0) path.moveTo(x0, y0) else path.lineTo(x0, y0)
        path.lineTo(center.x + cos(a1) * radius, center.y + sin(a1) * radius)
        path.lineTo(center.x + cos(a2) * radius, center.y + sin(a2) * radius)
        path.lineTo(center.x + cos(a3) * root, center.y + sin(a3) * root)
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

/** Prebuilt path, gradient brush, and outline stroke for a brass gear. */
internal class CachedGear(val path: Path, val brass: Brush, val stroke: Stroke)

internal fun prepareGear(
    density: Density,
    center: Offset,
    radius: Float,
    teeth: Int,
    turn: Float = 0f,
    light: Color = SteamBrassLight,
    dark: Color = SteamBrass,
): CachedGear {
    val safeRadius = radius.coerceAtLeast(1f)
    return CachedGear(
        path = gearPath(center, safeRadius, teeth, turn),
        brass =
            Brush.radialGradient(
                listOf(light, dark),
                center - Offset(safeRadius, safeRadius) * 0.35f,
                safeRadius * 1.6f,
            ),
        stroke = Stroke(with(density) { 1.2.dp.toPx() }),
    )
}

internal fun DrawScope.drawCachedGear(gear: CachedGear, ink: Color) {
    drawPath(gear.path, gear.brass)
    drawPath(gear.path, ink, style = gear.stroke)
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
    drawCachedGear(prepareGear(this, center, radius, teeth, turn, light, dark), ink)
}

// The airship is drawn on a sheet this many units wide and tall, then scaled to fit.
private const val AIRSHIP_WIDTH = 100f
private const val AIRSHIP_HEIGHT = 56f
private val AirshipEnvelope = Rect(4f, 2f, 86f, 34f)
private val AirshipRibColor = SteamBrassDeep.copy(alpha = 0.55f)

/** Grouped geometry for the airship envelope and fins. */
internal class AirshipHull(val fins: Path, val envelope: Rect, val rib0: Rect, val rib1: Rect)

/** Grouped rigging coordinates for the four ropes hanging the gondola. */
internal class AirshipRopes(
    val start0: Offset,
    val end0: Offset,
    val start1: Offset,
    val end1: Offset,
    val start2: Offset,
    val end2: Offset,
    val start3: Offset,
    val end3: Offset,
)

/** Grouped geometry for the airship gondola, portholes, and rear propeller. */
internal class AirshipGondola(
    val bounds: Rect,
    val corner: CornerRadius,
    val porthole0: Offset,
    val porthole1: Offset,
    val porthole2: Offset,
    val portholeRadius: Float,
    val propShaftStart: Offset,
    val propShaftEnd: Offset,
    val propBlade: Rect,
)

/** Grouped stroke definitions for an airship silhouette. */
internal class AirshipStrokes(
    val line: Stroke,
    val rib: Stroke,
    val ropeWidth: Float,
    val propWidth: Float,
)

/** Prebuilt paths, strokes, and brush for an airship silhouette. */
internal class CachedAirship(
    val hull: AirshipHull,
    val canvas: Brush,
    val strokes: AirshipStrokes,
    val ropes: AirshipRopes,
    val gondola: AirshipGondola,
)

private fun buildAirshipHull(at: (Float, Float) -> Offset, unit: Float): AirshipHull {
    val fins =
        Path().apply {
            val a = at(74f, 18f)
            val b0 = at(98f, 4f)
            val c0 = at(92f, 12f)
            moveTo(a.x, a.y)
            lineTo(b0.x, b0.y)
            lineTo(c0.x, c0.y)
            close()
            val b1 = at(98f, 32f)
            val c1 = at(92f, 24f)
            moveTo(a.x, a.y)
            lineTo(b1.x, b1.y)
            lineTo(c1.x, c1.y)
            close()
        }
    val envelope = Rect(at(AirshipEnvelope.left, AirshipEnvelope.top), AirshipEnvelope.size * unit)
    val rib0W = envelope.width * 0.3f
    val rib1W = envelope.width * 0.62f
    return AirshipHull(
        fins = fins,
        envelope = envelope,
        rib0 =
            Rect(
                Offset(envelope.center.x - rib0W / 2, envelope.top),
                Size(rib0W, envelope.height),
            ),
        rib1 =
            Rect(
                Offset(envelope.center.x - rib1W / 2, envelope.top),
                Size(rib1W, envelope.height),
            ),
    )
}

private fun buildAirshipRopes(at: (Float, Float) -> Offset): AirshipRopes =
    AirshipRopes(
        start0 = at(32f, 33f),
        end0 = at(32f * 0.6f + 19f, 42f),
        start1 = at(42f, 33f),
        end1 = at(42f * 0.6f + 19f, 42f),
        start2 = at(52f, 33f),
        end2 = at(52f * 0.6f + 19f, 42f),
        start3 = at(62f, 33f),
        end3 = at(62f * 0.6f + 19f, 42f),
    )

private fun buildAirshipGondola(at: (Float, Float) -> Offset, unit: Float): AirshipGondola =
    AirshipGondola(
        bounds = Rect(at(34f, 41f), Size(26f, 10f) * unit),
        corner = CornerRadius(4f * unit),
        porthole0 = at(40f, 45.5f),
        porthole1 = at(47f, 45.5f),
        porthole2 = at(54f, 45.5f),
        portholeRadius = 1.6f * unit,
        propShaftStart = at(60f, 46f),
        propShaftEnd = at(66f, 46f),
        propBlade = Rect(at(65f, 40f), Size(2.4f, 12f) * unit),
    )

internal fun prepareAirship(topLeft: Offset, width: Float): CachedAirship {
    val unit = width / AIRSHIP_WIDTH
    val at: (Float, Float) -> Offset = { x, y -> topLeft + Offset(x, y) * unit }
    val hull = buildAirshipHull(at, unit)
    val envelope = hull.envelope
    return CachedAirship(
        hull = hull,
        canvas =
            Brush.verticalGradient(
                listOf(SteamCloud, SteamParchmentDeep, SteamBrass),
                startY = envelope.top,
                endY = envelope.bottom,
            ),
        strokes =
            AirshipStrokes(
                line = Stroke(1.1f * unit, cap = StrokeCap.Round),
                rib = Stroke(0.8f * unit),
                ropeWidth = 0.7f * unit,
                propWidth = 1.1f * unit,
            ),
        ropes = buildAirshipRopes(at),
        gondola = buildAirshipGondola(at, unit),
    )
}

internal fun DrawScope.drawCachedAirship(ship: CachedAirship, ink: Color) {
    val hull = ship.hull
    val strokes = ship.strokes
    val ropes = ship.ropes
    val gondola = ship.gondola
    drawPath(hull.fins, SteamCopper)
    drawPath(hull.fins, ink, style = strokes.line)
    drawOval(ship.canvas, hull.envelope.topLeft, hull.envelope.size)
    drawOval(AirshipRibColor, hull.rib0.topLeft, hull.rib0.size, style = strokes.rib)
    drawOval(AirshipRibColor, hull.rib1.topLeft, hull.rib1.size, style = strokes.rib)
    drawOval(ink, hull.envelope.topLeft, hull.envelope.size, style = strokes.line)
    drawLine(ink, ropes.start0, ropes.end0, strokes.ropeWidth)
    drawLine(ink, ropes.start1, ropes.end1, strokes.ropeWidth)
    drawLine(ink, ropes.start2, ropes.end2, strokes.ropeWidth)
    drawLine(ink, ropes.start3, ropes.end3, strokes.ropeWidth)
    drawRoundRect(SteamCopper, gondola.bounds.topLeft, gondola.bounds.size, gondola.corner)
    drawRoundRect(
        ink,
        gondola.bounds.topLeft,
        gondola.bounds.size,
        gondola.corner,
        style = strokes.line,
    )
    drawCircle(SteamBrassLight, gondola.portholeRadius, gondola.porthole0)
    drawCircle(SteamBrassLight, gondola.portholeRadius, gondola.porthole1)
    drawCircle(SteamBrassLight, gondola.portholeRadius, gondola.porthole2)
    drawLine(ink, gondola.propShaftStart, gondola.propShaftEnd, strokes.propWidth)
    drawOval(SteamBrassDeep, gondola.propBlade.topLeft, gondola.propBlade.size)
}

/**
 * An airship [width] pixels long with its top left corner at [topLeft], flying to the left: a
 * striped envelope with tail fins, and a gondola slung under it.
 */
internal fun DrawScope.drawAirship(topLeft: Offset, width: Float, ink: Color) {
    drawCachedAirship(prepareAirship(topLeft, width), ink)
}

/** How tall an airship [width] pixels long is. */
internal fun airshipHeight(width: Float): Float = width * AIRSHIP_HEIGHT / AIRSHIP_WIDTH

/** The default height of a top app bar: a sky bar's plate fills the bottom bar height. */
private val SkyPlateHeight = 64.dp
private val SkyPlateInset = 5.dp
private val CompactSkyPlateInset = 2.dp
private val CompactSkyPlateThreshold = 56.dp
private val SkyPlateCorner = 12.dp
private val SkyMinDecorRoom = 10.dp
private val SkyFullDecorRoom = 18.dp
private const val SKY_MIN_DECOR_SCALE = 0.45f
private val SkyFullAirshipWidth = 46.dp
private val SkySmallAirshipWidth = 30.dp

private class SkyBarDecor(
    val gear0: CachedGear,
    val gear1: CachedGear,
    val cloud0Center: Offset,
    val cloud0Unit: Float,
    val cloud1Center: Offset,
    val cloud1Unit: Float,
    val airship: CachedAirship?,
)

private fun Density.buildSkyBarDecor(w: Float, plateTop: Float): SkyBarDecor? {
    if (plateTop < SkyMinDecorRoom.toPx()) return null
    val scale = (plateTop / SkyFullDecorRoom.toPx()).coerceIn(SKY_MIN_DECOR_SCALE, 1f)
    val fullW = SkyFullAirshipWidth.toPx()
    val smallW = SkySmallAirshipWidth.toPx()
    val fullRoom = plateTop - airshipHeight(fullW)
    val smallRoom = plateTop - airshipHeight(smallW)
    val airship =
        when {
            fullRoom > 2.dp.toPx() -> prepareAirship(Offset(w * 0.3f, fullRoom * 0.6f), fullW)
            smallRoom > 2.dp.toPx() -> prepareAirship(Offset(w * 0.32f, smallRoom * 0.55f), smallW)
            else -> null
        }
    return SkyBarDecor(
        gear0 =
            prepareGear(
                this,
                Offset(w * 0.86f, plateTop + 6.dp.toPx() * scale),
                24.dp.toPx() * scale,
                12,
                turn = 0.2f,
            ),
        gear1 =
            prepareGear(
                this,
                Offset(w * 0.73f, plateTop + 4.dp.toPx() * scale),
                13.dp.toPx() * scale,
                9,
                turn = 0.5f,
            ),
        cloud0Center = Offset(w * 0.14f, plateTop + 10.dp.toPx() * scale),
        cloud0Unit = 28.dp.toPx() * scale,
        cloud1Center = Offset(w * 0.5f, plateTop + 5.dp.toPx() * scale),
        cloud1Unit = 18.dp.toPx() * scale,
        airship = airship,
    )
}

/**
 * Paints a steampunk sky over a bar: clouds, a small airship and gears behind the status bar, and a
 * brass-framed plate across the bottom [plateHeight] of the bar for its contents. The sky decor
 * scales down on compact bars (choosing a smaller airship when room allows) and hides when there is
 * no status-bar room so gears and clouds are never sliced off the top edge.
 */
internal fun Modifier.brassSkyBar(trim: SkyTrim, plateHeight: Dp = SkyPlateHeight): Modifier =
    drawWithCache {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@drawWithCache onDrawBehind {}
        val inset =
            (if (plateHeight < CompactSkyPlateThreshold) CompactSkyPlateInset else SkyPlateInset)
                .toPx()
        val shadow = ComicShadowOffset.toPx()
        val plateTop = (h - plateHeight.toPx()).coerceAtLeast(0f) + inset
        val topLeft = Offset(inset, plateTop)
        val plateSize =
            Size(
                (w - inset * 2 - shadow).coerceAtLeast(0f),
                (h - plateTop - inset - shadow).coerceAtLeast(0f),
            )
        val shadowTopLeft = topLeft + Offset(shadow / 2, shadow)
        val corner = SkyPlateCorner.toPx()
        val cornerRadius = CornerRadius(corner)
        val sheen = panelSheen(plateTop, plateTop + plateSize.height)
        val frame = BrassFrameWidth.toPx()
        val plateBrass =
            Brush.linearGradient(
                listOf(SteamBrassLight, SteamBrass, SteamBrassDeep, SteamBrass),
                start = topLeft,
                end = topLeft + Offset(plateSize.width, plateSize.height),
            )
        val frameTopLeft = topLeft + Offset(frame / 2, frame / 2)
        val frameSize =
            Size(
                (plateSize.width - frame).coerceAtLeast(0f),
                (plateSize.height - frame).coerceAtLeast(0f),
            )
        val frameCorner = CornerRadius((corner - frame / 2).coerceAtLeast(0f))
        val frameStroke = Stroke(frame)
        val line = 1.dp.toPx()
        val lineTopLeft = topLeft + Offset(line / 2, line / 2)
        val lineSize =
            Size(
                (plateSize.width - line).coerceAtLeast(0f),
                (plateSize.height - line).coerceAtLeast(0f),
            )
        val lineStroke = Stroke(line)
        val showRivets = min(plateSize.width, plateSize.height) >= RivetMinPanel.toPx()
        val rivetInset = RivetInset.toPx()
        val rivetRadius = RivetRadius.toPx()
        val decor = buildSkyBarDecor(w, plateTop)
        onDrawBehind {
            if (decor != null) {
                drawCachedGear(decor.gear0, trim.ink)
                drawCachedGear(decor.gear1, trim.ink)
                drawCloud(decor.cloud0Center, decor.cloud0Unit, trim.cloud, trim.ink)
                drawCloud(decor.cloud1Center, decor.cloud1Unit, trim.cloud, trim.ink)
                decor.airship?.let { drawCachedAirship(it, trim.ink) }
            }
            drawRoundRect(PanelShadow, shadowTopLeft, plateSize, cornerRadius)
            drawRoundRect(trim.panel, topLeft, plateSize, cornerRadius)
            drawRoundRect(sheen, topLeft, plateSize, cornerRadius)
            drawRoundRect(plateBrass, frameTopLeft, frameSize, frameCorner, style = frameStroke)
            drawRoundRect(SteamInk, lineTopLeft, lineSize, cornerRadius, style = lineStroke)
            if (showRivets) drawCornerRivets(topLeft, plateSize, rivetInset, rivetRadius)
        }
    }

private const val WALL_SEED = 1889
private const val WALL_STAINS = 5

private class WallStain(val center: Offset, val radius: Float, val brush: Brush)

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
            Array(WALL_STAINS) {
                val center = Offset(random.nextFloat() * w, random.nextFloat() * h)
                val radius = (80 + random.nextFloat() * 160).dp.toPx().coerceAtLeast(1f)
                WallStain(
                    center = center,
                    radius = radius,
                    brush =
                        Brush.radialGradient(listOf(wall.stain, Color.Transparent), center, radius),
                )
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
            for (stain in stains) drawCircle(stain.brush, stain.radius, stain.center)
            drawRect(sky)
            clipRect { for (gear in gears) drawPath(gear, wall.metal) }
        }
    }
