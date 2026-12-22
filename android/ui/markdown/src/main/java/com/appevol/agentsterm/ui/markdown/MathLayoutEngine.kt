package com.appevol.agentsterm.ui.markdown

import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import com.appevol.agentsterm.markdown.MathNode
import com.appevol.agentsterm.markdown.MathSpacingKind
import com.appevol.agentsterm.markdown.MathTextStyle
import com.appevol.agentsterm.markdown.MdBlock
import java.util.LinkedHashMap
import kotlin.math.max

/**
 * Per-tab bounded LRU cache of pre-measured [MathBox] trees, keyed by equation structure and font
 * size. Uses pure-Java [LinkedHashMap] (matching [InlineTextCache] and
 * [MarkdownTableColumnWidthCache]) so it works identically in both JVM unit tests and Android.
 */
internal class MathLayoutCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val cache =
        object : LinkedHashMap<Key, MathBox>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Key, MathBox>?,
            ): Boolean = size > maxEntries
        }

    data class Key(
        val block: MdBlock.MathBlock,
        val baseFontSizePxBits: Int,
    )

    fun getOrMeasure(block: MdBlock.MathBlock, baseFontSizePx: Float): MathBox {
        val key = Key(block = block, baseFontSizePxBits = baseFontSizePx.toBits())
        cache[key]?.let {
            return it
        }
        val measured = MathLayoutEngine(baseFontSizePx).layout(block.node)
        cache[key] = measured
        return measured
    }

    fun clear() {
        cache.clear()
    }

    private companion object {
        const val DEFAULT_MAX_ENTRIES = 64
        const val INITIAL_CAPACITY = 16
        const val LOAD_FACTOR = 0.75f
    }
}

/**
 * Pure-Kotlin TeX box layout engine.
 *
 * Uses Android's [Paint] for exact glyph measurement and builds a pre-positioned [MathBox] tree
 * with vector paths for fractions, roots, boxes, delimiters, curly braces, and accents.
 */
internal class MathLayoutEngine(private val baseFontSizePx: Float) {
    private val measurePaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            isLinearText = true
        }
    private val boundsScratch = Rect()

    fun layout(node: MathNode): MathBox = layoutNode(node, level = 0)

    internal fun fontSizeFor(level: Int): Float =
        when {
            level <= 0 -> baseFontSizePx
            level == 1 -> baseFontSizePx * SCRIPT_SCALE_1
            else -> baseFontSizePx * SCRIPT_SCALE_2
        }

    internal fun ruleThickness(fontSize: Float): Float =
        (fontSize * RULE_THICKNESS_RATIO).coerceAtLeast(MIN_RULE_PX)

    internal fun axisHeight(fontSize: Float): Float {
        measurePaint.typeface = mathTypefaceFor(MathPaintFont.SerifRegular)
        measurePaint.textSize = fontSize
        val fm = measurePaint.fontMetrics
        return (-fm.ascent) * AXIS_ASCENT_RATIO
    }

    internal fun layoutNode(node: MathNode, level: Int): MathBox =
        when (node) {
            is MathNode.Row -> layoutRow(node, level)
            is MathNode.Text -> layoutText(node.text, node.style, level)
            is MathNode.Operator -> layoutOperator(node, level)
            is MathNode.Space -> layoutSpace(node, level)
            is MathNode.Frac -> layoutFrac(node, level)
            is MathNode.Sqrt -> layoutSqrt(node, level)
            is MathNode.Script -> layoutScript(node, level)
            is MathNode.LargeOp -> layoutLargeOp(node, level)
            is MathNode.Accent -> layoutAccent(node, level)
            is MathNode.Delimited ->
                layoutDelimited(node.left, node.right, layoutNode(node.body, level), level)
            is MathNode.Matrix -> layoutMatrix(node, level)
            is MathNode.Aligned -> layoutAligned(node, level)
            is MathNode.Boxed -> layoutBoxed(node, level)
            is MathNode.UnderOver -> layoutUnderOver(node, level)
            is MathNode.ExtensibleArrow -> layoutExtensibleArrow(node, level)
            is MathNode.Substack -> layoutSubstack(node, level)
        }

    private fun layoutRow(node: MathNode.Row, level: Int): MathBox {
        if (node.children.isEmpty()) return MathBox.Empty(0f)
        val placed = ArrayList<MathBox.Placed>(node.children.size)
        var x = 0f
        var maxAscent = 0f
        var maxDescent = 0f
        var maxVisualAscent = 0f
        var maxVisualDescent = 0f
        for (child in node.children) {
            val box = layoutNode(child, level)
            placed.add(MathBox.Placed(box, dx = x, dy = 0f))
            x = (x + box.width).coerceAtLeast(0f)
            maxAscent = max(maxAscent, box.ascent)
            maxDescent = max(maxDescent, box.descent)
            maxVisualAscent = max(maxVisualAscent, box.visualAscent)
            maxVisualDescent = max(maxVisualDescent, box.visualDescent)
        }
        return MathBox.Container(
            children = placed,
            width = x,
            ascent = maxAscent,
            descent = maxDescent,
            visualAscent = maxVisualAscent,
            visualDescent = maxVisualDescent,
        )
    }

    private fun layoutText(text: String, style: MathTextStyle, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        if (text.isEmpty()) return MathBox.Empty(0f)
        val font =
            when (style) {
                MathTextStyle.Variable -> MathPaintFont.SerifItalic
                MathTextStyle.Bold -> MathPaintFont.SerifBold
                MathTextStyle.Upright,
                MathTextStyle.Operator,
                MathTextStyle.Blackboard,
                MathTextStyle.Calligraphic -> MathPaintFont.SerifRegular
            }
        return measureGlyphBox(text = text, font = font, textSizePx = fontSize)
    }

    private fun measureGlyphBox(
        text: String,
        font: MathPaintFont,
        textSizePx: Float,
        extraPadX: Float = 0f,
    ): MathBox.Glyph {
        measurePaint.typeface = mathTypefaceFor(font)
        measurePaint.textSize = textSizePx
        val advance = measurePaint.measureText(text)
        val fm = measurePaint.fontMetrics
        measurePaint.getTextBounds(text, 0, text.length, boundsScratch)
        val italicCorrection =
            if (font == MathPaintFont.SerifItalic && text.isNotEmpty()) {
                // Slanted glyphs such as `f` can lean well past their advance width.
                max(textSizePx * ITALIC_CORRECTION_RATIO, boundsScratch.right - advance)
            } else {
                0f
            }
        val ascent = max(-fm.ascent, -boundsScratch.top.toFloat())
        val descent = max(fm.descent, boundsScratch.bottom.toFloat())
        val visualAscent = (-boundsScratch.top.toFloat()).coerceIn(textSizePx * 0.35f, ascent)
        val visualDescent = boundsScratch.bottom.toFloat().coerceIn(0f, descent)
        val leftPad = extraPadX + (-boundsScratch.left.toFloat()).coerceAtLeast(0f) * 0.3f
        val width = leftPad + advance + italicCorrection + extraPadX
        return MathBox.Glyph(
            text = text,
            font = font,
            textSizePx = textSizePx,
            drawOffsetX = leftPad,
            width = width,
            ascent = ascent,
            descent = descent,
            visualAscent = visualAscent,
            visualDescent = visualDescent,
        )
    }

    private fun layoutOperator(node: MathNode.Operator, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        val pad = fontSize * if (node.isRelation) RELATION_OP_PAD else BINARY_OP_PAD
        return measureGlyphBox(
            text = node.symbol,
            font = MathPaintFont.SerifRegular,
            textSizePx = fontSize,
            extraPadX = pad,
        )
    }

    private fun layoutSpace(node: MathNode.Space, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        val width =
            fontSize *
                when (node.kind) {
                    MathSpacingKind.Negative -> -0.12f
                    MathSpacingKind.Thin -> 0.18f
                    MathSpacingKind.Medium -> 0.28f
                    MathSpacingKind.Quad -> 0.90f
                    MathSpacingKind.QQuad -> 1.65f
                }
        return MathBox.Empty(width = width)
    }

    private fun layoutFrac(node: MathNode.Frac, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        val childLevel = if (level == 0) 0 else minOf(level + 1, 2)
        val childEngineScale = if (level == 0) DISPLAY_FRAC_SCALE else 1f
        val numBox = layoutScaled(node.numerator, childLevel, childEngineScale)
        val denBox = layoutScaled(node.denominator, childLevel, childEngineScale)

        val axis = axisHeight(fontSize)
        val thickness = ruleThickness(fontSize)
        val overhang = if (node.showRule) fontSize * FRAC_OVERHANG_RATIO else 0f
        val outerPad = if (node.showRule) fontSize * FRAC_OUTER_PAD_RATIO else 0f
        val numGap = fontSize * if (node.showRule) FRAC_NUM_GAP_RATIO else BINOM_HALF_GAP_RATIO
        val denGap = fontSize * if (node.showRule) FRAC_DEN_GAP_RATIO else BINOM_HALF_GAP_RATIO

        val barWidth = max(numBox.width, denBox.width) + overhang * 2f
        val totalWidth = barWidth + outerPad * 2f

        val ruleY = -axis
        val numClearance = if (node.showRule) numBox.descent else numBox.visualDescent
        val denClearance = if (node.showRule) denBox.ascent else denBox.visualAscent
        val numBaselineY = ruleY - thickness * 0.5f - numGap - numClearance
        val denBaselineY = ruleY + thickness * 0.5f + denGap + denClearance

        val numX = (totalWidth - numBox.width) * 0.5f
        val denX = (totalWidth - denBox.width) * 0.5f

        val children = ArrayList<MathBox.Placed>(if (node.showRule) 3 else 2)
        children.add(MathBox.Placed(numBox, dx = numX, dy = numBaselineY))
        if (node.showRule) {
            val ruleBox = MathBox.HorizontalRule(barWidth, thickness, yOffsetFromBaseline = ruleY)
            children.add(MathBox.Placed(ruleBox, dx = outerPad, dy = 0f))
        }
        children.add(MathBox.Placed(denBox, dx = denX, dy = denBaselineY))

        val ascent = max(-(numBaselineY - numBox.ascent), axis + thickness * 0.5f)
        val descent = max(denBaselineY + denBox.descent, thickness * 0.5f)
        return MathBox.Container(
            children = children,
            width = totalWidth,
            ascent = ascent,
            descent = descent,
        )
    }

    private fun layoutScaled(node: MathNode, level: Int, scale: Float): MathBox =
        if (scale == 1f) {
            layoutNode(node, level)
        } else {
            MathLayoutEngine(baseFontSizePx * scale).layoutNode(node, level)
        }

    private fun layoutSqrt(node: MathNode.Sqrt, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        val radicand = layoutNode(node.radicand, level)
        val stroke = ruleThickness(fontSize)
        val topGap = fontSize * SQRT_TOP_GAP_RATIO
        val rightOverhang = fontSize * SQRT_RIGHT_PAD_RATIO
        val barY = -(radicand.ascent + topGap)
        val bottomY = radicand.descent + fontSize * 0.06f
        val totalHeight = bottomY - barY
        val hookWidth =
            (fontSize * 0.62f).coerceAtLeast(totalHeight * 0.24f).coerceAtMost(fontSize * 0.95f)
        val midY = barY + totalHeight * 0.56f

        val indexBox = node.index?.let { layoutNode(it, minOf(level + 2, 2)) }
        val indexOffsetX =
            if (indexBox != null) {
                (indexBox.width - hookWidth * 0.35f).coerceAtLeast(fontSize * 0.08f)
            } else {
                0f
            }

        val radicalStartX = indexOffsetX
        val radicandX = radicalStartX + hookWidth + fontSize * 0.08f
        val barEndX = radicandX + radicand.width + rightOverhang

        val path =
            Path().apply {
                moveTo(radicalStartX, midY + totalHeight * 0.05f)
                lineTo(radicalStartX + hookWidth * 0.22f, midY - totalHeight * 0.04f)
                lineTo(radicalStartX + hookWidth * 0.48f, bottomY)
                lineTo(radicalStartX + hookWidth, barY)
                lineTo(barEndX, barY)
            }
        val radicalAscent = -barY + stroke
        val radicalDescent = bottomY + stroke * 0.5f
        val radicalBox =
            MathBox.StrokedPath(
                path = path,
                strokeWidth = stroke,
                width = barEndX,
                ascent = radicalAscent,
                descent = radicalDescent,
            )

        val children = ArrayList<MathBox.Placed>(3)
        var finalAscent = radicalAscent
        if (indexBox != null) {
            val idxX = (radicalStartX + hookWidth * 0.36f - indexBox.width).coerceAtLeast(0f)
            val idxBaselineY = midY - totalHeight * 0.14f - indexBox.descent
            children.add(MathBox.Placed(indexBox, dx = idxX, dy = idxBaselineY))
            finalAscent = max(finalAscent, -(idxBaselineY - indexBox.ascent))
        }
        children.add(MathBox.Placed(radicalBox, dx = 0f, dy = 0f))
        children.add(MathBox.Placed(radicand, dx = radicandX, dy = 0f))

        return MathBox.Container(
            children = children,
            width = barEndX + fontSize * 0.06f,
            ascent = finalAscent,
            descent = max(radicand.descent, radicalDescent),
        )
    }

    private fun layoutScript(node: MathNode.Script, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        val base = layoutNode(node.base, level)
        val scriptLevel = minOf(level + 1, 2)
        val sup = node.sup?.let { layoutNode(it, scriptLevel) }
        val sub = node.sub?.let { layoutNode(it, scriptLevel) }

        val kern = fontSize * 0.04f
        val scriptX = base.width + kern
        var supBaselineY = 0f
        var subBaselineY = 0f

        if (sup != null) {
            // Ink bounds, not font line metrics, so scripts hug single glyphs as in TeX.
            val tallBaseTop = base.visualAscent - fontSize * 0.25f
            val normalShift = fontSize * 0.44f
            supBaselineY = -max(normalShift, tallBaseTop - sup.descent * 0.4f)
        }
        if (sub != null) {
            val tallBaseBottom = base.visualDescent + fontSize * 0.05f
            val normalShift = fontSize * 0.24f
            subBaselineY = max(normalShift, tallBaseBottom)
        }
        if (sup != null && sub != null) {
            val supBottom = supBaselineY + sup.visualDescent
            val subTop = subBaselineY - sub.visualAscent
            val minGap = fontSize * 0.12f
            if (subTop - supBottom < minGap) {
                val delta = (minGap - (subTop - supBottom)) * 0.5f
                supBaselineY -= delta
                subBaselineY += delta
            }
        }

        val children = ArrayList<MathBox.Placed>(3)
        children.add(MathBox.Placed(base, dx = 0f, dy = 0f))
        var maxAscent = base.ascent
        var maxDescent = base.descent
        var scriptWidth = 0f
        if (sup != null) {
            children.add(MathBox.Placed(sup, dx = scriptX, dy = supBaselineY))
            maxAscent = max(maxAscent, -(supBaselineY - sup.ascent))
            maxDescent = max(maxDescent, supBaselineY + sup.descent)
            scriptWidth = max(scriptWidth, sup.width)
        }
        if (sub != null) {
            children.add(MathBox.Placed(sub, dx = scriptX, dy = subBaselineY))
            maxAscent = max(maxAscent, -(subBaselineY - sub.ascent))
            maxDescent = max(maxDescent, subBaselineY + sub.descent)
            scriptWidth = max(scriptWidth, sub.width)
        }
        return MathBox.Container(
            children = children,
            width = scriptX + scriptWidth + fontSize * 0.04f,
            ascent = maxAscent,
            descent = maxDescent,
        )
    }

    private fun layoutLargeOp(node: MathNode.LargeOp, level: Int): MathBox {
        val fontSize = fontSizeFor(level)
        val axis = axisHeight(fontSize)
        val opScale =
            when {
                node.isWordOp -> 1.0f
                node.limitsAboveBelow -> 1.52f
                else -> 1.65f
            }
        val rawOp = measureGlyphBox(node.symbol, MathPaintFont.SerifRegular, fontSize * opScale)
        val opDy =
            if (node.isWordOp) {
                0f
            } else {
                val glyphCenterY = (-rawOp.visualAscent + rawOp.visualDescent) * 0.5f
                -axis - glyphCenterY
            }
        val opVisualTop = opDy - rawOp.visualAscent
        val opVisualBottom = opDy + rawOp.visualDescent

        val scriptLevel = minOf(level + 1, 2)
        val lower = node.lower?.let { layoutNode(it, scriptLevel) }
        val upper = node.upper?.let { layoutNode(it, scriptLevel) }

        return if (node.limitsAboveBelow) {
            layoutStackedLimitsOp(rawOp, opDy, opVisualTop, opVisualBottom, lower, upper, fontSize)
        } else {
            layoutSideLimitsOp(rawOp, opDy, opVisualTop, opVisualBottom, lower, upper, fontSize)
        }
    }

    private fun layoutStackedLimitsOp(
        opBox: MathBox,
        opDy: Float,
        opTop: Float,
        opBottom: Float,
        lower: MathBox?,
        upper: MathBox?,
        fontSize: Float,
    ): MathBox {
        val coreWidth = max(opBox.width, max(lower?.width ?: 0f, upper?.width ?: 0f))
        val gap = fontSize * STACKED_LIMIT_GAP_RATIO
        val children = ArrayList<MathBox.Placed>(3)
        children.add(MathBox.Placed(opBox, dx = (coreWidth - opBox.width) * 0.5f, dy = opDy))

        var top = opTop
        var bottom = opBottom
        if (upper != null) {
            val upperBaselineY = opTop - gap - upper.visualDescent
            children.add(
                MathBox.Placed(upper, dx = (coreWidth - upper.width) * 0.5f, dy = upperBaselineY),
            )
            top = minOf(top, upperBaselineY - upper.visualAscent)
        }
        if (lower != null) {
            val lowerBaselineY = opBottom + gap + lower.visualAscent
            children.add(
                MathBox.Placed(lower, dx = (coreWidth - lower.width) * 0.5f, dy = lowerBaselineY),
            )
            bottom = max(bottom, lowerBaselineY + lower.visualDescent)
        }
        return MathBox.Container(
            children = children,
            width = coreWidth + fontSize * 0.16f,
            ascent = -top,
            descent = bottom,
        )
    }

    private fun layoutSideLimitsOp(
        opBox: MathBox,
        opDy: Float,
        opTop: Float,
        opBottom: Float,
        lower: MathBox?,
        upper: MathBox?,
        fontSize: Float,
    ): MathBox {
        val children = ArrayList<MathBox.Placed>(3)
        children.add(MathBox.Placed(opBox, dx = 0f, dy = opDy))
        var top = opTop
        var bottom = opBottom
        var rightExtent = opBox.width

        if (upper != null) {
            val ux = opBox.width + fontSize * 0.04f
            val uBaselineY = opTop + upper.visualAscent * 0.55f
            children.add(MathBox.Placed(upper, dx = ux, dy = uBaselineY))
            top = minOf(top, uBaselineY - upper.visualAscent)
            rightExtent = max(rightExtent, ux + upper.width)
        }
        if (lower != null) {
            val lx = opBox.width + fontSize * 0.02f
            val lBaselineY = opBottom - lower.visualDescent * 0.25f + fontSize * 0.10f
            children.add(MathBox.Placed(lower, dx = lx, dy = lBaselineY))
            bottom = max(bottom, lBaselineY + lower.visualDescent)
            rightExtent = max(rightExtent, lx + lower.width)
        }
        val hasLimits = lower != null || upper != null
        val trailingPad = fontSize * if (hasLimits) 0.24f else 0.16f
        return MathBox.Container(
            children = children,
            width = rightExtent + trailingPad,
            ascent = -top,
            descent = bottom,
        )
    }

    private companion object {
        const val SCRIPT_SCALE_1 = 0.72f
        const val SCRIPT_SCALE_2 = 0.56f
        const val DISPLAY_FRAC_SCALE = 0.90f
        const val AXIS_ASCENT_RATIO = 0.34f
        const val RULE_THICKNESS_RATIO = 0.062f
        const val MIN_RULE_PX = 1.25f
        const val ITALIC_CORRECTION_RATIO = 0.045f
        const val BINARY_OP_PAD = 0.20f
        const val RELATION_OP_PAD = 0.26f
        const val FRAC_OVERHANG_RATIO = 0.14f
        const val FRAC_OUTER_PAD_RATIO = 0.10f
        const val FRAC_NUM_GAP_RATIO = 0.18f
        const val FRAC_DEN_GAP_RATIO = 0.24f
        const val BINOM_HALF_GAP_RATIO = 0.18f
        const val SQRT_TOP_GAP_RATIO = 0.15f
        const val SQRT_RIGHT_PAD_RATIO = 0.12f
        const val STACKED_LIMIT_GAP_RATIO = 0.14f
    }
}
