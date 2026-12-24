package com.appevol.agentsterm.ui.theme

import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.Shader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke

/*
 * The isometric drawing kit behind the drawer pictures of the two plain themes, Daylight and
 * Midnight. A scene is laid out on a floor: x runs down to the right, y down to the left and z up.
 * All lengths are in units of a hundredth of the scene's width, so that a cube has the outline of
 * the regular hexagon that both themes' Connect heroes are built around.
 */

private const val COS_30 = 0.8660254f

/** The half axes of a floor circle of radius 1. */
private const val FLOOR_CIRCLE_X = 1.2247449f
private const val FLOOR_CIRCLE_Y = 0.70710677f

// Light falls off along a bell curve in even steps, since a straight ramp shows a rim where it
// ends.
private val FadeStops = listOf(0f, 0.25f, 0.5f, 0.75f, 1f)
private val FadeStrengths = listOf(1f, 0.76f, 0.34f, 0.08f, 0f)

private fun fadeColors(color: Color) = FadeStrengths.map { color.copy(alpha = color.alpha * it) }

/** One prepared path of a scene: filled, or drawn as a line if it has a [stroke]. */
internal class IsoStep(
    private val path: Path,
    private val brush: Brush,
    private val stroke: Stroke?,
) {
    fun DrawScope.draw() {
        if (stroke == null) drawPath(path, brush) else drawPath(path, brush, style = stroke)
    }
}

/** A box on the floor from ([x], [y]), [width] along x, [depth] along y, and from [z] up. */
internal class IsoBox(
    val x: Float,
    val y: Float,
    val z: Float,
    val width: Float,
    val depth: Float,
    val height: Float,
) {
    val top = z + height
    val centerX = x + width / 2f
    val centerY = y + depth / 2f

    fun inset(by: Float) =
        IsoBox(x + by, y + by, z + by, width - 2 * by, depth - 2 * by, height - 2 * by)
}

/** A cube of [side] whose middle is over ([centerX], [centerY]). */
internal fun isoCube(centerX: Float, centerY: Float, z: Float, side: Float) =
    IsoBox(centerX - side / 2f, centerY - side / 2f, z, side, side, side)

/** The colors of a box: each visible side fades from its first color at the top to its second. */
internal class IsoPaint(
    val top: Pair<Color, Color>,
    val left: Pair<Color, Color>,
    val right: Pair<Color, Color>,
    val line: Color,
)

/** The two upright sides of a box that face the viewer. */
internal enum class IsoSide {
    LEFT,
    RIGHT,
}

/** Collects a scene's drawing steps, back to front, around the floor point [origin]. */
internal class IsoPainter(val unit: Float, private val origin: Offset) {
    private val steps = mutableListOf<IsoStep>()

    fun build(): Array<IsoStep> = steps.toTypedArray()

    fun at(x: Float, y: Float, z: Float = 0f): Offset =
        origin + Offset((x - y) * COS_30 * unit, ((x + y) * 0.5f - z) * unit)

    fun fill(path: Path, brush: Brush) {
        steps += IsoStep(path, brush, stroke = null)
    }

    fun line(path: Path, brush: Brush, width: Float) {
        val stroke = Stroke(width * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
        steps += IsoStep(path, brush, stroke)
    }

    /**
     * A brush that is [color] around the floor point ([x], [y]) and fades out in a circle of
     * [radius] on the floor, keeping its full strength up to the fraction [solid] of it.
     */
    fun floorFade(
        color: Color,
        x: Float,
        y: Float,
        radius: Float,
        solid: Float = 0f,
        z: Float = 0f,
    ): Brush {
        val center = at(x, y, z)
        val reach = radius * FLOOR_CIRCLE_X * unit
        val shader =
            RadialGradientShader(
                center,
                reach,
                listOf(color) + fadeColors(color),
                listOf(0f) + FadeStops.map { solid + (1f - solid) * it },
            )
        val flatten = Matrix()
        flatten.setScale(1f, FLOOR_CIRCLE_Y / FLOOR_CIRCLE_X, center.x, center.y)
        shader.setLocalMatrix(flatten)
        return object : ShaderBrush() {
            override fun createShader(size: Size): Shader = shader
        }
    }

    /** A pool of [color] on the floor, or on whatever is at the height [z]. */
    fun pool(color: Color, x: Float, y: Float, radius: Float, z: Float = 0f) =
        fill(floorCircle(x, y, radius, z), floorFade(color, x, y, radius, z = z))

    /** A ball of light in the air. */
    fun glow(color: Color, center: Offset, radius: Float) {
        val reach = radius * unit
        val brush =
            Brush.radialGradient(
                fadeColors(color),
                center = center,
                radius = reach,
            )
        fill(Path().apply { addOval(Rect(center, reach)) }, brush)
    }

    fun floorCircle(x: Float, y: Float, radius: Float, z: Float = 0f): Path {
        val center = at(x, y, z)
        val halfWidth = radius * FLOOR_CIRCLE_X * unit
        val halfHeight = radius * FLOOR_CIRCLE_Y * unit
        val area =
            Rect(
                center.x - halfWidth,
                center.y - halfHeight,
                center.x + halfWidth,
                center.y + halfHeight,
            )
        return Path().apply { addOval(area) }
    }

    /** Lines on the floor every [step], out to [reach] from the origin. */
    fun floorGrid(step: Float, reach: Int): Path =
        Path().apply {
            val end = step * reach
            for (i in -reach..reach) {
                addLine(at(i * step, -end), at(i * step, end))
                addLine(at(-end, i * step), at(end, i * step))
            }
        }

    /** A line on the floor through pairs of x and y. */
    fun floorLine(points: FloatArray): Path =
        Path().apply {
            for (i in points.indices step 2) {
                val point = at(points[i], points[i + 1])
                if (i == 0) moveTo(point.x, point.y) else lineTo(point.x, point.y)
            }
        }

    fun box(box: IsoBox, paint: IsoPaint, lineWidth: Float) {
        val line = SolidColor(paint.line)
        val left = side(box, IsoSide.LEFT)
        val right = side(box, IsoSide.RIGHT)
        val top = top(box)
        val front = box.x + box.width
        val near = box.y + box.depth
        val sideTop = at(front, near, box.top).y
        val sideFoot = at(front, near, box.z).y
        fill(left, Brush.verticalGradient(paint.left.toList(), sideTop, sideFoot))
        fill(right, Brush.verticalGradient(paint.right.toList(), sideTop, sideFoot))
        val back = at(box.x, box.y, box.top)
        fill(
            top,
            Brush.linearGradient(paint.top.toList(), start = back, end = at(front, near, box.top)),
        )
        line(left, line, lineWidth)
        line(right, line, lineWidth)
        line(top, line, lineWidth)
    }

    fun top(box: IsoBox): Path {
        val front = box.x + box.width
        val near = box.y + box.depth
        return isoPolygon(
            at(box.x, box.y, box.top),
            at(front, box.y, box.top),
            at(front, near, box.top),
            at(box.x, near, box.top),
        )
    }

    fun side(box: IsoBox, side: IsoSide): Path = panel(box, side, 0f, 1f, 0f, box.height)

    /**
     * A patch of a box's [side]: [from] and [to] are fractions of its width as seen from left to
     * right, [low] and [high] are heights above the box's foot.
     */
    fun panel(box: IsoBox, side: IsoSide, from: Float, to: Float, low: Float, high: Float): Path =
        isoPolygon(
            sidePoint(box, side, from, high),
            sidePoint(box, side, to, high),
            sidePoint(box, side, to, low),
            sidePoint(box, side, from, low),
        )

    private fun sidePoint(box: IsoBox, side: IsoSide, across: Float, up: Float): Offset =
        when (side) {
            IsoSide.LEFT -> at(box.x + box.width * across, box.y + box.depth, box.z + up)
            IsoSide.RIGHT -> at(box.x + box.width, box.y + box.depth * (1f - across), box.z + up)
        }
}

private fun Path.addLine(from: Offset, to: Offset) {
    moveTo(from.x, from.y)
    lineTo(to.x, to.y)
}

private fun isoPolygon(a: Offset, b: Offset, c: Offset, d: Offset): Path =
    Path().apply {
        moveTo(a.x, a.y)
        lineTo(b.x, b.y)
        lineTo(c.x, c.y)
        lineTo(d.x, d.y)
        close()
    }

/** The drawing of prepared [steps], for a [DrawerStillScene]. */
internal fun drawIsoSteps(steps: Array<IsoStep>): DrawScope.() -> Unit = {
    for (i in steps.indices) {
        with(steps[i]) { draw() }
    }
}

/** A painter for a [scene] of [height] units, with the floor's middle at [originY] units. */
internal fun isoPainter(scene: Size, height: Float, originY: Float): IsoPainter {
    val unit = minOf(scene.width / 100f, scene.height / height)
    return IsoPainter(unit, Offset(scene.width / 2f, scene.height - (height - originY) * unit))
}
