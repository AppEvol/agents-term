package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/*
 * The Cyberpunk theme's Connect hero: a rain-slicked avenue that runs between neon towers to a
 * glowing horizon. The street, its walls and its signs share one vanishing point, buildings get
 * darker and sharper towards the viewer, and every sign has a reflection on the wet road.
 *
 * The scene is worked out once per size as a list of ready-made drawing steps (see CityPainter), so
 * a redraw only replays them and allocates nothing. The city stands on the right; it fades out to
 * the left, where the title is.
 */

private const val CITY_SEED = 2099

/** Where the street meets the sky, and where its lines meet, as fractions of the card. */
private const val HORIZON = 0.72f
private const val VANISHING_X = 0.805f

internal val FarTowerTop = Color(0xFF241F5C)
internal val FarTowerBase = Color(0xFF43206A)
internal val MidTowerTop = Color(0xFF11133A)
internal val MidTowerBase = Color(0xFF2C1950)
private val NearTowerTop = Color(0xFF0A0B20)
private val NearTowerBase = Color(0xFF15102E)
private val NearSideTop = Color(0xFF10112E)
private val NearSideBase = Color(0xFF301A50)
private val StreetFar = Color(0xFF35185A)
internal val WindowWarm = Color(0xFFFFD08A)
internal val WindowCool = Color(0xFF8FEBFF)

/** One prepared drawing step of the city. */
internal sealed interface CityStep {
    /** Draws the step, with its own opacity multiplied by [fade]. */
    fun DrawScope.draw(fade: Float = 1f)
}

private class RectStep(val brush: Brush, val area: Rect, val alpha: Float) : CityStep {
    private val areaSize = area.size

    override fun DrawScope.draw(fade: Float) = drawRect(brush, area.topLeft, areaSize, alpha * fade)
}

private class PathStep(val path: Path, val brush: Brush, val alpha: Float) : CityStep {
    override fun DrawScope.draw(fade: Float) = drawPath(path, brush, alpha * fade)
}

private class StrokeStep(
    val path: Path,
    val brush: Brush,
    val alpha: Float,
    val stroke: Stroke,
) : CityStep {
    override fun DrawScope.draw(fade: Float) = drawPath(path, brush, alpha * fade, stroke)
}

private class GlowStep(val glow: CyberGlow) : CityStep {
    override fun DrawScope.draw(fade: Float) =
        drawCircle(glow.brush, glow.radius, glow.center, alpha = fade)
}

/** A tower seen from the front: its left edge, width and height as fractions of the card. */
internal class Tower(
    val x: Float,
    val width: Float,
    val height: Float,
    val roof: Roof = Roof.FLAT,
    val windows: Color = WindowCool,
)

internal enum class Roof {
    FLAT,
    SLANTED,
    STEPPED,
    MAST,
}

private val FarTowers =
    listOf(
        Tower(0.47f, 0.045f, 0.34f),
        Tower(0.52f, 0.040f, 0.46f, Roof.STEPPED),
        Tower(0.575f, 0.050f, 0.38f),
        Tower(0.635f, 0.034f, 0.52f, Roof.MAST),
        Tower(0.672f, 0.046f, 0.40f, Roof.SLANTED),
        Tower(0.722f, 0.030f, 0.30f),
        Tower(0.755f, 0.024f, 0.22f),
        Tower(0.785f, 0.030f, 0.32f, Roof.STEPPED),
        Tower(0.822f, 0.030f, 0.41f, Roof.MAST),
        Tower(0.850f, 0.050f, 0.36f),
    )

private val MidTowers =
    listOf(
        Tower(0.500f, 0.070f, 0.33f, Roof.SLANTED, WindowWarm),
        Tower(0.650f, 0.050f, 0.52f, Roof.FLAT, WindowWarm),
        Tower(0.712f, 0.056f, 0.60f, Roof.STEPPED),
        Tower(0.846f, 0.046f, 0.50f, Roof.SLANTED, WindowWarm),
        Tower(0.876f, 0.056f, 0.65f, Roof.MAST),
    )

/** Collects the scene's drawing steps, back to front, in a card of [w] by [h] pixels. */
internal class CityPainter(
    val w: Float,
    val h: Float,
    private val density: Density,
    horizon: Float = HORIZON,
    vanishingX: Float = VANISHING_X,
) {
    val steps = mutableListOf<CityStep>()
    val random = Random(CITY_SEED)
    val streetY = h * horizon
    val vanishing = Offset(w * vanishingX, streetY)

    fun dp(value: Float): Float = value * density.density

    fun rect(brush: Brush, area: Rect, alpha: Float = 1f) {
        steps += RectStep(brush, area, alpha)
    }

    fun rect(color: Color, area: Rect, alpha: Float = 1f) = rect(SolidColor(color), area, alpha)

    fun fill(path: Path, brush: Brush, alpha: Float = 1f) {
        steps += PathStep(path, brush, alpha)
    }

    fun line(path: Path, brush: Brush, widthDp: Float, alpha: Float = 1f) {
        steps += StrokeStep(path, brush, alpha, Stroke(dp(widthDp), cap = StrokeCap.Butt))
    }

    /** A neon tube: a [color] line in two rings of its own light. */
    fun neon(path: Path, color: Color, widthDp: Float = 1f, alpha: Float = 1f) {
        val brush = SolidColor(color)
        line(path, brush, widthDp + 5f, alpha * 0.12f)
        line(path, brush, widthDp + 2f, alpha * 0.28f)
        line(path, brush, widthDp, alpha)
    }

    fun glow(color: Color, alpha: Float, x: Float, y: Float, radius: Float) {
        steps += GlowStep(buildRadialGlow(color, alpha, Offset(w * x, h * y), w * radius))
    }

    /** The height at [x] of a line that starts at ([fromX], [fromY]) and runs to the horizon. */
    fun receding(x: Float, fromX: Float, fromY: Float): Float =
        vanishing.y + (fromY - vanishing.y) * (x - vanishing.x) / (fromX - vanishing.x)
}

internal fun cityFade(from: Color, to: Color, top: Float, bottom: Float): Brush =
    Brush.verticalGradient(listOf(from, to), startY = top, endY = bottom.coerceAtLeast(top + 1f))

internal fun cityLine(points: List<Offset>): Path =
    Path().apply {
        moveTo(points[0].x, points[0].y)
        for (i in 1 until points.size) lineTo(points[i].x, points[i].y)
    }

private fun polygon(points: List<Offset>): Path = cityLine(points).apply { close() }

private fun rectOutline(area: Rect): Path = Path().apply { addRect(area) }

private fun CityPainter.paintSky() {
    rect(
        Brush.verticalGradient(
            listOf(CyberpunkSkyTop, CyberpunkSkyMid, CyberpunkSkyHorizon),
            startY = 0f,
            endY = streetY,
        ),
        Rect(0f, 0f, w, streetY),
    )
    glow(CyberpunkNeonMagenta, 0.42f, VANISHING_X + 0.03f, HORIZON, 0.30f)
    glow(CyberpunkNeonCyan, 0.20f, VANISHING_X - 0.10f, 0.42f, 0.22f)
}

internal fun CityPainter.towerOutline(tower: Tower): Path {
    val left = w * tower.x
    val right = left + w * tower.width
    val top = streetY - h * tower.height
    val step = w * tower.width * 0.24f
    return when (tower.roof) {
        Roof.SLANTED ->
            polygon(
                listOf(
                    Offset(left, streetY),
                    Offset(left, top + step * 1.6f),
                    Offset(right, top),
                    Offset(right, streetY),
                ),
            )
        Roof.STEPPED ->
            polygon(
                listOf(
                    Offset(left, streetY),
                    Offset(left, top + step * 1.7f),
                    Offset(left + step, top + step * 1.7f),
                    Offset(left + step, top),
                    Offset(right - step, top),
                    Offset(right - step, top + step * 1.7f),
                    Offset(right, top + step * 1.7f),
                    Offset(right, streetY),
                ),
            )
        Roof.FLAT,
        Roof.MAST ->
            polygon(
                listOf(
                    Offset(left, streetY),
                    Offset(left, top),
                    Offset(right, top),
                    Offset(right, streetY),
                ),
            )
    }
}

internal fun CityPainter.paintMast(tower: Tower, color: Color) {
    if (tower.roof != Roof.MAST) return
    val x = w * (tower.x + tower.width * 0.6f)
    val top = streetY - h * tower.height
    val tip = (top - h * 0.12f).coerceAtLeast(h * 0.05f)
    line(cityLine(listOf(Offset(x, top), Offset(x, tip))), SolidColor(color), 1f)
    val lamp = dp(1f)
    rect(
        CyberpunkNeonMagenta,
        Rect(x - lamp * 2f, tip - lamp * 2f, x + lamp * 2f, tip + lamp * 2f),
        0.3f,
    )
    rect(CyberpunkNeonMagenta, Rect(x - lamp, tip - lamp, x + lamp, tip + lamp))
}

/**
 * Lights up some of the windows in [area]. A floor is mostly lit or mostly dark, as in a real
 * office block, which reads as a building where evenly scattered dots read as noise.
 */
internal fun CityPainter.paintWindows(area: Rect, color: Color, lit: Float, alpha: Float) {
    val windowW = dp(1.6f)
    val windowH = dp(1.8f)
    val pitch = dp(3.4f)
    val floor = dp(4.6f)
    val bright = Path()
    val dim = Path()
    val columns = ((area.width + pitch - windowW) / pitch).toInt()
    val startX = area.left + (area.width - (columns - 1) * pitch - windowW) * 0.5f
    var y = area.top
    while (y + windowH <= area.bottom) {
        val floorLit = if (random.nextFloat() < 0.35f) lit * 0.3f else lit
        for (column in 0 until columns) {
            if (random.nextFloat() > floorLit) continue
            val x = startX + column * pitch
            val target = if (random.nextFloat() < 0.4f) bright else dim
            target.addRect(Rect(x, y, x + windowW, y + windowH))
        }
        y += floor
    }
    val brush = SolidColor(color)
    fill(bright, brush, alpha)
    fill(dim, brush, alpha * 0.45f)
}

private fun CityPainter.paintTowers() {
    for (tower in FarTowers) {
        val top = streetY - h * tower.height
        fill(towerOutline(tower), cityFade(FarTowerTop, FarTowerBase, top, streetY))
        paintMast(tower, FarTowerBase)
        val left = w * tower.x + dp(2f)
        val right = w * (tower.x + tower.width) - dp(2f)
        paintWindows(Rect(left, top + dp(7f), right, streetY - h * 0.1f), WindowCool, 0.22f, 0.4f)
    }
    // Haze between the far and the middle rows, which sets the silhouettes apart.
    rect(
        cityFade(Color.Transparent, CyberpunkNeonMagenta, h * 0.38f, streetY),
        Rect(w * 0.4f, h * 0.38f, w, streetY),
        alpha = 0.22f,
    )
    for (tower in MidTowers) {
        val left = w * tower.x
        val right = left + w * tower.width
        val top = streetY - h * tower.height
        fill(towerOutline(tower), cityFade(MidTowerTop, MidTowerBase, top, streetY))
        paintMast(tower, MidTowerBase)
        val inset = dp(3f)
        paintWindows(
            Rect(left + inset, top + dp(10f), right - inset, streetY - dp(6f)),
            tower.windows,
            0.55f,
            0.85f,
        )
    }
    paintLandmark(MidTowers[2])
}

/** Neon tubes along the crown and corners of [tower], which end [foot] above the street. */
internal fun CityPainter.paintLandmark(tower: Tower, foot: Float = 0.16f) {
    val left = w * tower.x
    val right = left + w * tower.width
    val top = streetY - h * tower.height
    val step = w * tower.width * 0.24f
    val shoulder = top + step * 1.7f
    neon(
        cityLine(
            listOf(
                Offset(left, streetY - h * foot),
                Offset(left, shoulder),
                Offset(left + step, shoulder),
                Offset(left + step, top),
                Offset(right - step, top),
                Offset(right - step, shoulder),
                Offset(right, shoulder),
                Offset(right, streetY - h * foot),
            ),
        ),
        CyberpunkNeonCyan,
        alpha = 0.85f,
    )
}

/** An elevated line that crosses the avenue behind the near walls, with the light of a train. */
private fun CityPainter.paintSkyway() {
    fun curve(offset: Float) =
        Path().apply {
            moveTo(w * 0.52f, h * 0.60f + offset)
            quadraticTo(w * 0.74f, h * 0.44f + offset, w * 1.02f, h * 0.53f + offset)
        }
    line(curve(dp(2.5f)), SolidColor(NearTowerTop), 4f)
    neon(curve(0f), CyberpunkNeonMagenta, alpha = 0.9f)
    line(curve(dp(4.5f)), SolidColor(CyberpunkNeonCyan), 0.6f, alpha = 0.5f)
}

/**
 * A wall of the avenue that runs from [nearX], where its roof is at [roofY], back to [farX]: lit
 * floors that converge on the horizon and a strip of shop fronts at the foot.
 */
private fun CityPainter.paintAvenueWall(nearX: Float, farX: Float, roofY: Float, shop: Color) {
    val near = w * nearX
    val far = w * farX
    val top = h * roofY
    val foot = h * 0.86f
    fun at(x: Float, y: Float) = Offset(x, receding(x, near, y))
    fill(
        polygon(listOf(at(near, top), at(far, top), at(far, foot), at(near, foot))),
        cityFade(NearSideTop, NearSideBase, top, foot),
    )
    val floors = 9
    for (floor in 1..floors) {
        val y = top + (h * 0.60f - top) * floor / (floors + 1)
        val height = dp(2f)
        var x = 0.08f
        while (x < 0.9f) {
            val length = 0.10f + random.nextFloat() * 0.12f
            if (random.nextFloat() < 0.6f) {
                val from = near + (far - near) * x
                val to = near + (far - near) * (x + length).coerceAtMost(0.94f)
                val pane =
                    polygon(
                        listOf(at(from, y), at(to, y), at(to, y + height), at(from, y + height)),
                    )
                fill(pane, SolidColor(WindowWarm), 0.35f + random.nextFloat() * 0.5f)
            }
            x += length + 0.05f
        }
    }
    val shopTop = h * 0.70f
    val shopFoot = h * 0.80f
    // Shop windows, split by dark door frames.
    for (i in 0 until 3) {
        val from = near + (far - near) * (i / 3f + 0.04f)
        val to = near + (far - near) * ((i + 1) / 3f - 0.03f)
        val window =
            polygon(
                listOf(at(from, shopTop), at(to, shopTop), at(to, shopFoot), at(from, shopFoot)),
            )
        fill(window, cityFade(shop, NearSideBase, h * 0.68f, h * 0.86f), 0.9f)
    }
    neon(cityLine(listOf(at(near, shopTop - dp(3f)), at(far, shopTop - dp(3f)))), CyberpunkNeonCyan)
    neon(cityLine(listOf(at(near, top), at(far, top))), CyberpunkNeonMagenta, alpha = 0.55f)
}

/** The two blocks at the front, on either side of the avenue. */
private fun CityPainter.paintNearBlocks() {
    paintAvenueWall(nearX = 0.665f, farX = 0.738f, roofY = 0.30f, shop = WindowWarm)
    paintAvenueWall(nearX = 0.935f, farX = 0.868f, roofY = 0.10f, shop = CyberpunkNeonMagenta)
    val left = Rect(w * 0.38f, h * 0.30f, w * 0.665f, h * 0.86f)
    rect(cityFade(NearTowerTop, NearTowerBase, left.top, left.bottom), left)
    val right = Rect(w * 0.935f, h * 0.10f, w, h * 0.86f)
    rect(cityFade(NearTowerTop, NearTowerBase, right.top, right.bottom), right)
    paintWindows(
        Rect(right.left + dp(5f), right.top + dp(8f), right.right - dp(6f), h * 0.66f),
        WindowCool,
        0.5f,
        0.8f,
    )
    val pane = dp(4f)
    for (i in 0 until 4) {
        val x = right.left + dp(3f) + i * (pane + dp(1.2f))
        rect(CyberpunkSignAmber, Rect(x, h * 0.73f, x + pane, h * 0.81f), 0.85f - i % 2 * 0.3f)
    }
}

/**
 * An upright sign in a [color] tube frame, with strokes in it that look like lettering from across
 * the street. [x] is its center.
 */
internal fun CityPainter.paintSign(
    x: Float,
    top: Float,
    bottom: Float,
    widthDp: Float,
    color: Color,
) {
    val half = dp(widthDp) * 0.5f
    val area = Rect(w * x - half, h * top, w * x + half, h * bottom)
    glow(color, 0.38f, x, (top + bottom) * 0.5f, 0.075f)
    rect(color.copy(alpha = 0.22f).compositeOverNight(), area)
    neon(rectOutline(area), color)
    val glyphs = Path()
    val inset = dp(2.2f)
    val pitch = area.width
    val count = ((area.height - inset) / pitch).toInt()
    val startY = area.top + (area.height - count * pitch) * 0.5f
    for (i in 0 until count) {
        val glyphTop = startY + i * pitch + pitch * 0.18f
        val glyphBottom = startY + (i + 1) * pitch - pitch * 0.18f
        val middle = (glyphTop + glyphBottom) * 0.5f
        val l = area.left + inset
        val r = area.right - inset
        glyphs.moveTo(l, if (i % 2 == 0) glyphTop else middle)
        glyphs.lineTo(r, if (i % 2 == 0) glyphTop else middle)
        glyphs.moveTo(area.center.x, glyphTop)
        glyphs.lineTo(area.center.x, glyphBottom)
        glyphs.moveTo(l, glyphBottom)
        glyphs.lineTo(if (i % 3 == 1) area.center.x else r, glyphBottom)
    }
    line(glyphs, SolidColor(Color.White), 1f, alpha = 0.9f)
}

private fun Color.compositeOverNight(): Color =
    Color(
        red = red * alpha + CyberpunkObsidian.red * (1f - alpha),
        green = green * alpha + CyberpunkObsidian.green * (1f - alpha),
        blue = blue * alpha + CyberpunkObsidian.blue * (1f - alpha),
    )

private fun CityPainter.paintStreet() {
    rect(
        cityFade(StreetFar, CyberpunkObsidian, streetY, h),
        Rect(0f, streetY, w, h),
    )
    // The horizon's light on the wet road, spreading towards the viewer.
    val spread = w * 0.10f
    fill(
        polygon(
            listOf(
                vanishing,
                Offset(vanishing.x + spread, h),
                Offset(vanishing.x - spread, h),
            ),
        ),
        cityFade(CyberpunkNeonMagenta, Color.Transparent, streetY, h),
        0.55f,
    )
    for (kerb in floatArrayOf(0.50f, 1.10f)) {
        line(
            cityLine(listOf(vanishing, Offset(w * kerb, h))),
            cityFade(CyberpunkNeonMagenta, CyberpunkNeonCyan, streetY, h),
            1f,
            alpha = 0.7f,
        )
    }
    for (lane in floatArrayOf(0.68f, 0.93f)) {
        line(
            cityLine(listOf(vanishing, Offset(w * lane, h))),
            SolidColor(CyberpunkNeonCyan),
            0.8f,
            0.35f,
        )
    }
}

/** The reflection of a light at [x]: a streak that breaks up into ripples as it gets nearer. */
internal fun CityPainter.paintReflection(
    x: Float,
    widthDp: Float,
    color: Color,
    from: Float = 0.80f,
    until: Float = 1.02f,
) {
    val top = h * from
    val brush = cityFade(color, Color.Transparent, top, h * until)
    val streak = Path()
    var y = top
    var ripple = 0
    while (y < h) {
        val height = dp(1.1f + ripple * 0.2f)
        val half = dp(widthDp) * (0.25f + random.nextFloat() * 0.4f)
        val shift = dp(random.nextFloat() - 0.5f) * 1.6f
        streak.addRect(Rect(w * x + shift - half, y, w * x + shift + half, y + height))
        y += height + dp(0.7f)
        ripple++
    }
    fill(streak, brush, 0.6f)
}

private fun CityPainter.paintReflections() {
    paintReflection(0.688f, 5f, CyberpunkNeonCyan)
    paintReflection(0.722f, 6f, WindowWarm, from = 0.77f)
    paintReflection(0.752f, 3f, CyberpunkNeonCyan, from = 0.74f)
    paintReflection(0.862f, 4f, CyberpunkSignAmber, from = 0.76f)
    paintReflection(0.905f, 7f, CyberpunkNeonMagenta, from = 0.82f)
    paintReflection(0.968f, 9f, CyberpunkSignAmber, from = 0.87f)
}

private fun CityPainter.paintRain() {
    val drops = Path()
    for (i in 0 until 34) {
        val x = w * (0.46f + random.nextFloat() * 0.56f)
        val y = h * random.nextFloat() * 0.8f
        val length = dp(6f + random.nextFloat() * 8f)
        drops.moveTo(x, y)
        drops.lineTo(x - length * 0.2f, y + length)
    }
    line(drops, SolidColor(WindowCool), 0.6f, alpha = 0.26f)
}

/** Sinks the left of the card, where the title is, into the night. Two-color bands only. */
private fun CityPainter.paintTitleShade() {
    val night = CyberpunkObsidian
    // The street starts at about 0.65, so the night has to be near solid there to hide its edge.
    val solidEnd = w * 0.63f
    val end = w * 0.80f
    rect(night, Rect(0f, 0f, solidEnd, h))
    fun band(from: Float, to: Float, fromAlpha: Float, toAlpha: Float) =
        rect(
            Brush.horizontalGradient(
                listOf(night.copy(alpha = fromAlpha), night.copy(alpha = toAlpha)),
                startX = from,
                endX = to,
            ),
            Rect(from, 0f, to, h),
        )
    band(solidEnd, end, 1f, 0f)
}

private fun buildCity(size: Size, density: Density): Array<CityStep> {
    val painter = CityPainter(size.width, size.height, density)
    with(painter) {
        paintSky()
        paintTowers()
        paintSkyway()
        paintStreet()
        paintNearBlocks()
        paintSign(x = 0.690f, top = 0.27f, bottom = 0.56f, widthDp = 8f, color = CyberpunkNeonCyan)
        paintSign(
            x = 0.905f,
            top = 0.20f,
            bottom = 0.58f,
            widthDp = 8.5f,
            color = CyberpunkNeonMagenta,
        )
        paintSign(x = 0.858f, top = 0.45f, bottom = 0.61f, widthDp = 6f, color = CyberpunkSignAmber)
        paintReflections()
        paintRain()
        paintTitleShade()
    }
    return painter.steps.toTypedArray()
}

/**
 * The night city on the Connect hero card: a wet avenue between neon towers on the right, and calm
 * darkness for the title on the left.
 */
@Composable
internal fun CyberpunkHeroScene(modifier: Modifier = Modifier) {
    Spacer(
        modifier.drawWithCache {
            val city = buildCity(size, this)
            onDrawBehind {
                clipRect {
                    for (i in city.indices) {
                        with(city[i]) { draw() }
                    }
                }
            }
        },
    )
}
