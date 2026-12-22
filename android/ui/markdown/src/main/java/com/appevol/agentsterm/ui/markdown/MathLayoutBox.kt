package com.appevol.agentsterm.ui.markdown

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import com.appevol.agentsterm.markdown.MathDelimiterKind

/**
 * Reusable Android [Paint] pool passed to [MathBox.draw] so painting a cached equation performs
 * zero heap allocations per frame.
 */
internal class MathDrawPaints {
    val textPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            style = Paint.Style.FILL
            isLinearText = true
        }

    val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    val fillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

    fun setColor(argb: Int) {
        textPaint.color = argb
        strokePaint.color = argb
        fillPaint.color = argb
    }
}

internal enum class MathPaintFont {
    SerifRegular,
    SerifItalic,
    SerifBold,
}

internal fun mathTypefaceFor(font: MathPaintFont): Typeface =
    when (font) {
        MathPaintFont.SerifRegular -> MATH_SERIF_REGULAR
        MathPaintFont.SerifItalic -> MATH_SERIF_ITALIC
        MathPaintFont.SerifBold -> MATH_SERIF_BOLD
    }

private val MATH_SERIF_REGULAR: Typeface = Typeface.SERIF
private val MATH_SERIF_ITALIC: Typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
private val MATH_SERIF_BOLD: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)

/**
 * A pre-measured, immutable draw box positioned relative to a mathematical baseline.
 *
 * All coordinates are in pixels: [ascent] extends upward from the baseline (`y - ascent`) and
 * [descent] extends downward (`y + descent`). [visualAscent] tracks the tight ink top above the
 * baseline so accents sit cleanly over lowercase vs uppercase letters. [visualDescent] tracks the
 * tight ink bottom below the baseline so stacked lower/upper limits hug the operator glyph.
 */
internal sealed class MathBox(
    val width: Float,
    val ascent: Float,
    val descent: Float,
    val visualAscent: Float = ascent,
    val visualDescent: Float = descent,
) {
    val height: Float
        get() = ascent + descent

    abstract fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints)

    class Empty(width: Float, ascent: Float = 0f, descent: Float = 0f) :
        MathBox(width = width, ascent = ascent, descent = descent) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) = Unit
    }

    class Glyph(
        val text: String,
        val font: MathPaintFont,
        val textSizePx: Float,
        val drawOffsetX: Float = 0f,
        width: Float,
        ascent: Float,
        descent: Float,
        visualAscent: Float,
        visualDescent: Float,
    ) :
        MathBox(
            width = width,
            ascent = ascent,
            descent = descent,
            visualAscent = visualAscent,
            visualDescent = visualDescent,
        ) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) {
            if (text.isEmpty()) return
            val paint = paints.textPaint
            paint.typeface = mathTypefaceFor(font)
            paint.textSize = textSizePx
            canvas.drawText(text, x + drawOffsetX, baselineY, paint)
        }
    }

    class HorizontalRule(
        width: Float,
        val thickness: Float,
        val yOffsetFromBaseline: Float,
    ) :
        MathBox(
            width = width,
            ascent = (-yOffsetFromBaseline + thickness * 0.5f).coerceAtLeast(0f),
            descent = (yOffsetFromBaseline + thickness * 0.5f).coerceAtLeast(0f),
        ) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) {
            val y = baselineY + yOffsetFromBaseline
            val half = thickness * 0.5f
            canvas.drawRect(x, y - half, x + width, y + half, paints.fillPaint)
        }
    }

    class StrokedPath(
        val path: Path,
        val strokeWidth: Float,
        width: Float,
        ascent: Float,
        descent: Float,
    ) : MathBox(width = width, ascent = ascent, descent = descent) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) {
            val paint = paints.strokePaint
            paint.strokeWidth = strokeWidth
            canvas.save()
            canvas.translate(x, baselineY)
            canvas.drawPath(path, paint)
            canvas.restore()
        }
    }

    class FilledPath(
        val path: Path,
        width: Float,
        ascent: Float,
        descent: Float,
    ) : MathBox(width = width, ascent = ascent, descent = descent) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) {
            canvas.save()
            canvas.translate(x, baselineY)
            canvas.drawPath(path, paints.fillPaint)
            canvas.restore()
        }
    }

    class BorderRect(
        val strokeWidth: Float,
        width: Float,
        ascent: Float,
        descent: Float,
    ) : MathBox(width = width, ascent = ascent, descent = descent) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) {
            val paint = paints.strokePaint
            paint.strokeWidth = strokeWidth
            val half = strokeWidth * 0.5f
            canvas.drawRect(
                x + half,
                baselineY - ascent + half,
                x + width - half,
                baselineY + descent - half,
                paint,
            )
        }
    }

    class Placed(
        val box: MathBox,
        val dx: Float,
        val dy: Float,
    )

    class Container(
        val children: List<Placed>,
        width: Float,
        ascent: Float,
        descent: Float,
        visualAscent: Float = ascent,
        visualDescent: Float = descent,
    ) :
        MathBox(
            width = width,
            ascent = ascent,
            descent = descent,
            visualAscent = visualAscent,
            visualDescent = visualDescent,
        ) {
        override fun draw(canvas: Canvas, x: Float, baselineY: Float, paints: MathDrawPaints) {
            for (i in children.indices) {
                val child = children[i]
                child.box.draw(canvas, x + child.dx, baselineY + child.dy, paints)
            }
        }
    }
}

private class DelimiterFrame(
    val leftX: Float,
    val rightX: Float,
    val midX: Float,
    val top: Float,
    val bottom: Float,
    val midY: Float,
    val height: Float,
    val width: Float,
    val strokeWidth: Float,
)

/** Builds a vector path for a scalable left or right math delimiter spanning `[topY, bottomY]`. */
internal fun buildDelimiterPath(
    kind: MathDelimiterKind,
    isLeft: Boolean,
    width: Float,
    topY: Float,
    bottomY: Float,
    strokeWidth: Float,
): Path {
    val path = Path()
    val inset = strokeWidth * 0.6f
    val top = topY + inset
    val bottom = bottomY - inset
    val leftX = inset
    val rightX = (width - inset).coerceAtLeast(inset + 1f)
    val frame =
        DelimiterFrame(
            leftX = leftX,
            rightX = rightX,
            midX = (leftX + rightX) * 0.5f,
            top = top,
            bottom = bottom,
            midY = (top + bottom) * 0.5f,
            height = (bottom - top).coerceAtLeast(1f),
            width = width,
            strokeWidth = strokeWidth,
        )
    when (kind) {
        MathDelimiterKind.None -> Unit
        MathDelimiterKind.Paren -> appendParenPath(path, frame, isLeft)
        MathDelimiterKind.Bracket -> appendBracketPath(path, frame, isLeft)
        MathDelimiterKind.Brace -> appendBracePath(path, frame, isLeft)
        MathDelimiterKind.Pipe -> {
            path.moveTo(frame.midX, frame.top)
            path.lineTo(frame.midX, frame.bottom)
        }
        MathDelimiterKind.DoublePipe -> appendDoublePipePath(path, frame)
        MathDelimiterKind.Angle -> appendAnglePath(path, frame, isLeft)
        MathDelimiterKind.Floor -> appendFloorPath(path, frame, isLeft)
        MathDelimiterKind.Ceil -> appendCeilPath(path, frame, isLeft)
    }
    return path
}

private fun appendParenPath(path: Path, f: DelimiterFrame, isLeft: Boolean) {
    val startX = if (isLeft) f.rightX else f.leftX
    val ctrlX = if (isLeft) f.leftX else f.rightX
    path.moveTo(startX, f.top)
    path.cubicTo(
        ctrlX,
        f.top + f.height * 0.22f,
        ctrlX,
        f.bottom - f.height * 0.22f,
        startX,
        f.bottom,
    )
}

private fun appendBracketPath(path: Path, f: DelimiterFrame, isLeft: Boolean) {
    val outerX = if (isLeft) f.leftX else f.rightX
    val tipX = if (isLeft) f.rightX else f.leftX
    path.moveTo(tipX, f.top)
    path.lineTo(outerX, f.top)
    path.lineTo(outerX, f.bottom)
    path.lineTo(tipX, f.bottom)
}

private fun appendBracePath(path: Path, f: DelimiterFrame, isLeft: Boolean) {
    val tipX = if (isLeft) f.leftX else f.rightX
    val tailX = if (isLeft) f.rightX else f.leftX
    val spineX = f.midX
    val cornerH = (f.height * 0.16f).coerceAtMost(f.width * 1.15f)
    path.moveTo(tailX, f.top)
    path.cubicTo(spineX, f.top, spineX, f.top + cornerH * 0.55f, spineX, f.top + cornerH)
    path.lineTo(spineX, f.midY - cornerH)
    path.cubicTo(spineX, f.midY - cornerH * 0.35f, spineX, f.midY, tipX, f.midY)
    path.cubicTo(spineX, f.midY, spineX, f.midY + cornerH * 0.35f, spineX, f.midY + cornerH)
    path.lineTo(spineX, f.bottom - cornerH)
    path.cubicTo(spineX, f.bottom - cornerH * 0.55f, spineX, f.bottom, tailX, f.bottom)
}

private fun appendDoublePipePath(path: Path, f: DelimiterFrame) {
    val gap = ((f.rightX - f.leftX) * 0.38f).coerceAtLeast(f.strokeWidth * 1.6f)
    path.moveTo(f.midX - gap * 0.5f, f.top)
    path.lineTo(f.midX - gap * 0.5f, f.bottom)
    path.moveTo(f.midX + gap * 0.5f, f.top)
    path.lineTo(f.midX + gap * 0.5f, f.bottom)
}

private fun appendAnglePath(path: Path, f: DelimiterFrame, isLeft: Boolean) {
    val openX = if (isLeft) f.rightX else f.leftX
    val tipX = if (isLeft) f.leftX else f.rightX
    path.moveTo(openX, f.top)
    path.lineTo(tipX, f.midY)
    path.lineTo(openX, f.bottom)
}

private fun appendFloorPath(path: Path, f: DelimiterFrame, isLeft: Boolean) {
    val stemX = if (isLeft) f.leftX else f.rightX
    val footX = if (isLeft) f.rightX else f.leftX
    path.moveTo(stemX, f.top)
    path.lineTo(stemX, f.bottom)
    path.lineTo(footX, f.bottom)
}

private fun appendCeilPath(path: Path, f: DelimiterFrame, isLeft: Boolean) {
    val stemX = if (isLeft) f.leftX else f.rightX
    val capX = if (isLeft) f.rightX else f.leftX
    path.moveTo(capX, f.top)
    path.lineTo(stemX, f.top)
    path.lineTo(stemX, f.bottom)
}

/** Builds a smooth horizontal curly brace for `\underbrace` (`isOver = false`) or `\overbrace`. */
internal fun buildHorizontalBracePath(
    width: Float,
    braceHeight: Float,
    isOver: Boolean,
    strokeWidth: Float,
): Path {
    val path = Path()
    val inset = strokeWidth * 0.5f
    val leftX = inset
    val rightX = (width - inset).coerceAtLeast(inset + 2f)
    val midX = (leftX + rightX) * 0.5f
    val halfW = (rightX - leftX) * 0.5f
    val cornerW = (halfW * 0.25f).coerceAtMost(braceHeight * 1.4f)

    // Coordinates are centered around y = 0: [-braceHeight/2, +braceHeight/2].
    val edgeY = if (isOver) braceHeight * 0.45f else -braceHeight * 0.45f
    val tipY = if (isOver) -braceHeight * 0.45f else braceHeight * 0.45f
    val spineY = 0f

    path.moveTo(leftX, edgeY)
    path.cubicTo(leftX, spineY, leftX + cornerW * 0.55f, spineY, leftX + cornerW, spineY)
    path.lineTo(midX - cornerW, spineY)
    path.cubicTo(midX - cornerW * 0.35f, spineY, midX, spineY, midX, tipY)
    path.cubicTo(midX, spineY, midX + cornerW * 0.35f, spineY, midX + cornerW, spineY)
    path.lineTo(rightX - cornerW, spineY)
    path.cubicTo(rightX - cornerW * 0.55f, spineY, rightX, spineY, rightX, edgeY)
    return path
}
