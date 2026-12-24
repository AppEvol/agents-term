package com.appevol.agentsterm.ui.theme

import android.graphics.Matrix
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale

/** The sheet the old computers of the drawer scenes are designed on, in units of about 1 dp. */
internal const val DESK_WIDTH = 292f
internal const val DESK_HEIGHT = 228f

/**
 * Collects the drawing steps, back to front, of a drawer scene that shows an old computer on a desk
 * (Retro Desktop and 90s Hacking). Coordinates are units of a [DESK_WIDTH] by [DESK_HEIGHT] sheet
 * that stands centered at the foot of a scene of [size] pixels, moved right by [shift] units. Paths
 * and brushes are made here, once, so replaying the steps allocates nothing.
 */
internal class DeskPainter(size: Size, shift: Float = 0f) {
    val unit = minOf(size.width / DESK_WIDTH, size.height / DESK_HEIGHT)
    private val left = (size.width - DESK_WIDTH * unit) / 2f + shift * unit
    private val top = size.height - DESK_HEIGHT * unit
    private var steps = mutableListOf<DrawScope.() -> Unit>()

    fun x(value: Float): Float = left + value * unit

    fun y(value: Float): Float = top + value * unit

    fun at(x: Float, y: Float) = Offset(x(x), y(y))

    fun step(draw: DrawScope.() -> Unit) {
        steps += draw
    }

    fun fill(path: Path, brush: Brush, alpha: Float = 1f) = step { drawPath(path, brush, alpha) }

    fun fill(path: Path, color: Color) = fill(path, SolidColor(color))

    fun line(path: Path, brush: Brush, width: Float, alpha: Float = 1f) {
        val stroke = Stroke(width * unit, cap = StrokeCap.Round, join = StrokeJoin.Round)
        step { drawPath(path, brush, alpha, stroke) }
    }

    fun line(path: Path, color: Color, width: Float) = line(path, SolidColor(color), width)

    /** What [paint] adds is only seen inside [outline]. */
    fun inside(outline: Path, paint: DeskPainter.() -> Unit) {
        val outer = steps
        steps = mutableListOf()
        paint()
        val inner = steps.toTypedArray()
        steps = outer
        step { clipPath(outline) { for (i in inner.indices) inner[i]() } }
    }

    /** A soft oval of [color], for shadows and pools of light, that fades out to nothing. */
    fun pool(
        color: Color,
        alpha: Float,
        centerX: Float,
        centerY: Float,
        radiusX: Float,
        ry: Float,
    ) {
        val center = at(centerX, centerY)
        val radius = radiusX * unit
        val squash = ry / radiusX
        val brush =
            Brush.radialGradient(
                listOf(
                    color.copy(alpha = alpha),
                    color.copy(alpha = alpha * 0.34f),
                    color.copy(alpha = 0f),
                ),
                center,
                radius,
            )
        step { scale(1f, squash, center) { drawCircle(brush, radius, center) } }
    }

    fun down(top: Float, bottom: Float, colors: List<Color>): Brush =
        Brush.verticalGradient(colors, startY = y(top), endY = y(bottom))

    fun down(top: Float, bottom: Float, from: Color, to: Color): Brush =
        down(top, bottom, listOf(from, to))

    /** Light of [color] for painting lines with: an oval that fades out to nothing. */
    fun ovalLight(color: Color, alpha: Float, center: Offset, radiusX: Float, ry: Float): Brush {
        val shader =
            RadialGradientShader(
                center,
                radiusX * unit,
                listOf(
                    color.copy(alpha = alpha),
                    color.copy(alpha = alpha * 0.4f),
                    color.copy(alpha = 0f),
                ),
            )
        shader.setLocalMatrix(
            Matrix().apply { setScale(1f, ry / radiusX, center.x, center.y) },
        )
        return ShaderBrush(shader)
    }

    fun box(left: Float, top: Float, right: Float, bottom: Float, radius: Float = 0f): Path =
        Path().apply {
            val area = Rect(at(left, top), at(right, bottom))
            addRoundRect(RoundRect(area, CornerRadius(radius * unit)))
        }

    fun oval(centerX: Float, centerY: Float, radiusX: Float, radiusY: Float = radiusX): Path =
        Path().apply {
            addOval(
                Rect(
                    at(centerX - radiusX, centerY - radiusY),
                    at(centerX + radiusX, centerY + radiusY),
                ),
            )
        }

    /** The outline through the points given as x, y, x, y and so on. */
    fun shape(vararg points: Float, close: Boolean = true): Path =
        Path().apply {
            for (i in points.indices step 2) {
                val px = x(points[i])
                val py = y(points[i + 1])
                if (i == 0) moveTo(px, py) else lineTo(px, py)
            }
            if (close) close()
        }

    /** A picture tube's face: a rectangle whose sides swell by [bulge]. */
    fun tube(left: Float, top: Float, right: Float, bottom: Float, bulge: Float): Path {
        val r = 5f
        val midX = (left + right) / 2f
        val midY = (top + bottom) / 2f
        return Path().apply {
            moveTo(x(left + r), y(top))
            quadraticTo(x(midX), y(top - bulge), x(right - r), y(top))
            quadraticTo(x(right), y(top), x(right), y(top + r))
            quadraticTo(x(right + bulge), y(midY), x(right), y(bottom - r))
            quadraticTo(x(right), y(bottom), x(right - r), y(bottom))
            quadraticTo(x(midX), y(bottom + bulge), x(left + r), y(bottom))
            quadraticTo(x(left), y(bottom), x(left), y(bottom - r))
            quadraticTo(x(left - bulge), y(midY), x(left), y(top + r))
            quadraticTo(x(left), y(top), x(left + r), y(top))
            close()
        }
    }

    /**
     * The key caps of a keyboard that lies on the desk: rows of quads between the back edge at
     * [back] and the front edge at [front], each given as left, right and y. The last row has a
     * space bar.
     */
    fun keys(back: FloatArray, front: FloatArray, rows: Int, columns: Int): Path =
        Path().apply {
            fun point(across: Float, depth: Float): Offset {
                val l = back[0] + (front[0] - back[0]) * depth
                val r = back[1] + (front[1] - back[1]) * depth
                return at(l + (r - l) * across, back[2] + (front[2] - back[2]) * depth)
            }
            fun key(from: Float, to: Float, row: Int) {
                val near = (row + 0.80f) / rows
                val far = (row + 0.08f) / rows
                val gap = 0.10f / columns
                val corners =
                    listOf(
                        point(from + gap, far),
                        point(to - gap, far),
                        point(to - gap, near),
                        point(from + gap, near),
                    )
                corners.forEachIndexed { i, c ->
                    if (i == 0) moveTo(c.x, c.y) else lineTo(c.x, c.y)
                }
                close()
            }
            for (row in 0 until rows) {
                val ends = if (row == rows - 1) SpaceBarRow else keyEnds(row, columns)
                for (i in 1 until ends.size) key(ends[i - 1], ends[i], row)
            }
        }

    /** The finished drawing. */
    fun drawing(): DrawScope.() -> Unit {
        val all = steps.toTypedArray()
        return { for (i in all.indices) all[i]() }
    }
}

/** Where the keys of the row with the space bar meet, as fractions of its width. */
private val SpaceBarRow = listOf(0f, 0.12f, 0.22f, 0.66f, 0.76f, 0.88f, 1f)

/**
 * Where the keys of another [row] meet. The rows are staggered as on a real keyboard: the first key
 * grows row by row, and the last one takes what is left, so that no sliver of a key remains.
 */
private fun keyEnds(row: Int, columns: Int): List<Float> = buildList {
    val stagger = 0.35f * row / columns
    add(0f)
    for (column in 1..columns) {
        val end = column.toFloat() / columns + stagger
        if (1f - end < 0.6f / columns) break
        add(end)
    }
    add(1f)
}
