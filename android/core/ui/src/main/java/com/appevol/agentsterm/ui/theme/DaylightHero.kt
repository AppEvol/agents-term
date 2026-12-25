package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin

/*
 * Daylight's Connect hero: the hex core and circuit traces of the dark hero image, redrawn as pale
 * glass on a light ground. The scene is measured in hundredths of the card's height and anchored to
 * its right edge, so the title keeps the left side at any width. It is still and painted once per
 * card size into an offscreen bitmap, so cold-start GPU drawing uploads a single texture instead of
 * compiling extra Skia path and gradient shaders on the first frame.
 */

private const val CORE_FROM_RIGHT = 45f
private const val CORE_Y = 38f

/** How far the drawn hexagons of the plates are flattened to lie on the ground. */
private const val PLATE_TILT = 0.55f

/** One filled and outlined shape of the scene. */
private class HeroShape(val path: Path, val fill: Brush, val line: Color)

/** One circuit trace, and the pad it ends in. */
private class HeroTrace(val path: Path, val pad: Offset, val color: Color)

/**
 * A trace leaves the core at ([x], [y]), runs diagonally for [slant], then level for [rightRun] or,
 * on the core's left side, [leftRun].
 */
private class TraceSpec(
    val x: Float,
    val y: Float,
    val slant: Float,
    val rightRun: Float,
    val leftRun: Float,
    val emerald: Boolean = false,
)

// Offsets from the core for its right side, which the left side mirrors. A negative y climbs, a
// positive one falls. The left runs stop short of the badge and the title.
private val TraceSpecs =
    listOf(
        TraceSpec(12f, -17f, 18f, 30f, 21f),
        TraceSpec(14f, -12f, 20f, 22f, 13f, emerald = true),
        TraceSpec(16f, -7f, 16f, 34f, 20f),
        TraceSpec(18f, -2f, 10f, 14f, 26f, emerald = true),
        TraceSpec(18f, 6f, 12f, 26f, 30f, emerald = true),
        TraceSpec(20f, 12f, 14f, 18f, 8f),
        TraceSpec(20f, 19f, 16f, 32f, 4f, emerald = true),
    )

private class HeroCube(val x: Float, val y: Float, val radius: Float, val emerald: Boolean)

private val Satellites =
    listOf(
        HeroCube(-31f, 3f, 5f, emerald = true),
        HeroCube(31f, 3f, 5f, emerald = false),
        HeroCube(-19f, -21f, 3.6f, emerald = false),
        HeroCube(19f, -21f, 3.6f, emerald = true),
        HeroCube(0f, -28f, 3f, emerald = false),
    )

@Composable
internal fun DaylightHeroScene(modifier: Modifier = Modifier) {
    Spacer(modifier.drawWithCache { buildDaylightHero() })
}

private fun CacheDrawScope.buildDaylightHero(): DrawResult {
    if (size.width < 1f || size.height < 1f) return onDrawBehind {}
    val bitmap = ImageBitmap(ceil(size.width).toInt(), ceil(size.height).toInt())
    CanvasDrawScope().draw(this, layoutDirection, Canvas(bitmap), size) { paintDaylightHero() }
    return onDrawBehind { drawImage(bitmap) }
}

private fun DrawScope.paintDaylightHero() {
    val unit = size.height / 100f
    val core = Offset(size.width - CORE_FROM_RIGHT * unit, CORE_Y * unit)
    val ground =
        Brush.linearGradient(
            listOf(DaylightHeroGround, DaylightHeroGroundBlue, DaylightHeroGroundMint),
            start = Offset.Zero,
            end = Offset(size.width, size.height),
        )
    val halo =
        Brush.radialGradient(
            listOf(Color.White, Color.White.copy(alpha = 0f)),
            center = core,
            radius = 52f * unit,
        )
    val glow =
        Brush.radialGradient(
            listOf(DaylightHeroEmerald.copy(alpha = 0.34f), DaylightHeroEmerald.copy(alpha = 0f)),
            center = core + Offset(0f, 16f * unit),
            radius = 26f * unit,
        )
    // Clears the traces away behind the title and badge.
    val titleFade =
        Brush.horizontalGradient(
            0f to DaylightHeroGround,
            0.45f to DaylightHeroGround.copy(alpha = 0.86f),
            1f to DaylightHeroGround.copy(alpha = 0f),
            endX = core.x - 20f * unit,
        )
    val traces = TraceSpecs.flatMap { spec ->
        listOf(heroTrace(spec, core, unit, side = 1f), heroTrace(spec, core, unit, side = -1f))
    }
    val shapes = buildList {
        addPlate(core + Offset(0f, 17f * unit), 28f * unit, 3f * unit)
        addPlate(core + Offset(0f, 11.5f * unit), 20f * unit, 3f * unit)
        for (cube in Satellites) {
            val center = core + Offset(cube.x * unit, cube.y * unit)
            addCube(center, cube.radius * unit, if (cube.emerald) EmeraldGlass else BlueGlass)
        }
    }
    val coreShapes = buildList {
        addCube(core, 17f * unit, CoreGlass)
        addCube(core, 8f * unit, EmeraldCore)
    }
    val ring = Path().apply { addHexagon(core, 21f * unit) }
    val traceStroke = Stroke(0.55f * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val padStroke = Stroke(0.6f * unit)
    val edgeStroke = Stroke(0.45f * unit, join = StrokeJoin.Round)

    drawRect(ground)
    drawRect(halo)
    for (trace in traces) {
        drawPath(trace.path, trace.color, style = traceStroke)
        drawCircle(Color.White, 1.15f * unit, trace.pad)
        drawCircle(trace.color, 1.15f * unit, trace.pad, style = padStroke)
    }
    drawRect(titleFade)
    drawShapes(shapes, edgeStroke)
    drawRect(glow)
    drawPath(ring, DaylightHeroBlue.copy(alpha = 0.45f), style = edgeStroke)
    drawShapes(coreShapes, edgeStroke)
}

private fun DrawScope.drawShapes(shapes: List<HeroShape>, edge: Stroke) {
    for (shape in shapes) {
        drawPath(shape.path, shape.fill)
        drawPath(shape.path, shape.line, style = edge)
    }
}

private fun heroTrace(spec: TraceSpec, core: Offset, unit: Float, side: Float): HeroTrace {
    val climb = if (spec.y < 0f) -0.5f else 0.5f
    val start = core + Offset(side * spec.x * unit, spec.y * unit)
    val bend = start + Offset(side * spec.slant * unit, climb * spec.slant * unit)
    val run = if (side < 0f) spec.leftRun else spec.rightRun
    val end = bend + Offset(side * run * unit, 0f)
    val path =
        Path().apply {
            moveTo(start.x, start.y)
            lineTo(bend.x, bend.y)
            lineTo(end.x, end.y)
        }
    val color = if (spec.emerald) DaylightHeroEmerald else DaylightHeroBlue
    return HeroTrace(path, end, color.copy(alpha = 0.55f))
}

/** The three visible faces of a glass cube, and its edges. */
private class GlassPaint(val top: Color, val left: Color, val right: Color, val line: Color)

private val BlueGlass =
    GlassPaint(Color.White, Color(0xFFD3E3FE), Color(0xFFA9C6FB), DaylightHeroBlue)
private val EmeraldGlass =
    GlassPaint(Color.White, Color(0xFFCBF3E2), Color(0xFF98E2C6), DaylightHeroEmerald)
private val CoreGlass =
    GlassPaint(
        Color.White.copy(alpha = 0.92f),
        Color(0xFFCFE0FE).copy(alpha = 0.88f),
        Color(0xFF9DBEFB).copy(alpha = 0.88f),
        DaylightHeroBlue,
    )
private val EmeraldCore =
    GlassPaint(Color(0xFFA7F3D0), Color(0xFF34D399), Color(0xFF10B981), Color(0xFF047857))

/** A corner of the upright hexagon around [center], counted clockwise from the top. */
private fun hexCorner(center: Offset, radius: Float, index: Int): Offset {
    val angle = (index * 60 - 90) * PI / 180
    return center + Offset((radius * cos(angle)).toFloat(), (radius * sin(angle)).toFloat())
}

private fun Path.addHexagon(center: Offset, radius: Float) =
    addPolygon(List(6) { hexCorner(center, radius, it) })

private fun Path.addPolygon(points: List<Offset>) {
    points.forEachIndexed { index, point ->
        if (index == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
    }
    close()
}

private fun polygon(points: List<Offset>) = Path().apply { addPolygon(points) }

private fun MutableList<HeroShape>.addCube(center: Offset, radius: Float, paint: GlassPaint) {
    val corners = List(6) { hexCorner(center, radius, it) }
    val line = paint.line.copy(alpha = 0.75f)
    val top = polygon(listOf(corners[5], corners[0], corners[1], center))
    val left = polygon(listOf(corners[5], center, corners[3], corners[4]))
    val right = polygon(listOf(center, corners[1], corners[2], corners[3]))
    val floor = center.y + radius
    add(
        HeroShape(
            left,
            Brush.verticalGradient(listOf(paint.left, paint.right), center.y, floor),
            line,
        ),
    )
    add(
        HeroShape(
            right,
            Brush.verticalGradient(listOf(paint.right, paint.left), center.y, floor),
            line,
        ),
    )
    add(
        HeroShape(
            top,
            Brush.verticalGradient(listOf(paint.top, paint.left), center.y - radius, floor),
            line,
        ),
    )
}

/** A hexagonal slab lying on the ground: its lit top over the three sides that face the viewer. */
private fun MutableList<HeroShape>.addPlate(center: Offset, radius: Float, thickness: Float) {
    val corners =
        List(6) { index ->
            val angle = index * 60 * PI / 180
            center +
                Offset(
                    (radius * cos(angle)).toFloat(),
                    (radius * PLATE_TILT * sin(angle)).toFloat(),
                )
        }
    val drop = Offset(0f, thickness)
    val line = DaylightHeroBlue.copy(alpha = 0.5f)
    val sides = listOf(Color(0xFFA9C6FB), Color(0xFFC3D8FD), Color(0xFFB4E6D6))
    for ((index, color) in sides.withIndex()) {
        val from = corners[index]
        val to = corners[index + 1]
        val fill = Brush.verticalGradient(listOf(color, color))
        add(HeroShape(polygon(listOf(from, to, to + drop, from + drop)), fill, line))
    }
    val lit =
        Brush.linearGradient(
            listOf(Color.White, Color(0xFFDCE9FF)),
            start = corners[3],
            end = corners[0],
        )
    add(HeroShape(polygon(corners), lit, line))
}
