package com.appevol.agentsterm.ui.markdown

import android.graphics.Paint
import android.graphics.Rect
import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class MathLayoutEngineTest {
    @Test
    fun stackedLimitsHugOperatorInkBoundsWithoutOverlap() {
        val fontSize = 40f
        val cases =
            listOf(
                """\[\sum_{k=1}^{n} x_k\]""",
                """\[\sum_{n=1}^{\infty} \frac{1}{n^s}\]""",
                """\[\prod_{p} p\]""",
                """\[\bigwedge_{i=1}^{n} x_i\]""",
                """\[\bigcup_{k=1}^{\infty} A_k\]""",
                """\[\lim_{x \to 0} x\]""",
            )
        for (tex in cases) {
            val block = MarkdownParser.parse(tex).single() as MdBlock.MathBlock
            val opBox =
                requireNotNull(findStackedOpBox(MathLayoutEngine(fontSize).layout(block.node))) {
                    "Expected stacked LargeOp container for $tex"
                }
            assertStackedLimitGaps(tex, opBox, fontSize)
        }
    }

    @Test
    fun softmaxDenominatorKeepsUpperLimitCloseToSigma() {
        val fontSize = 40f
        val block =
            MarkdownParser.parse(
                    """\[\operatorname{softmax}(z)_j = \frac{\exp(z_j - m)}{\sum_{k=1}^{n} \exp(z_k - m)}\]""",
                )
                .single() as MdBlock.MathBlock
        val root = MathLayoutEngine(fontSize).layout(block.node)
        val opBox =
            requireNotNull(findStackedOpBox(root)) {
                "Expected stacked sum box in softmax denominator"
            }
        assertStackedLimitGaps("softmax denominator", opBox, fontSize * 0.90f)
    }

    @Test
    fun adjacentMatricesAndDelimitedBlocksHaveHorizontalGap() {
        val fontSize = 40f
        val matrixBlock =
            MarkdownParser.parse(
                    """\[\begin{bmatrix} 1 & 0 \\ 0 & 1 \end{bmatrix}\begin{bmatrix} 2 & 0 \\ 0 & 2 \end{bmatrix}\begin{bmatrix} 3 & 0 \\ 0 & 3 \end{bmatrix}\]""",
                )
                .single() as MdBlock.MathBlock
        val matrixRow = MathLayoutEngine(fontSize).layout(matrixBlock.node) as MathBox.Container
        assertEquals(3, matrixRow.children.size)
        for (i in 0 until matrixRow.children.lastIndex) {
            val gap =
                delimiterInkGap(
                    leftPlaced = matrixRow.children[i],
                    rightPlaced = matrixRow.children[i + 1],
                )
            assertTrue(
                "Expected adjacent matrix gap >= ${0.28f * fontSize}px, was ${gap}px",
                gap >= 0.28f * fontSize,
            )
        }

        val delimBlock =
            MarkdownParser.parse("""\[\left(\frac{a}{b}\right)\left[\frac{c}{d}\right]\]""")
                .single() as MdBlock.MathBlock
        val delimRow = MathLayoutEngine(fontSize).layout(delimBlock.node) as MathBox.Container
        assertEquals(2, delimRow.children.size)
        val delimGap = delimiterInkGap(delimRow.children[0], delimRow.children[1])
        assertTrue(
            "Expected adjacent delimited gap >= ${0.20f * fontSize}px, was ${delimGap}px",
            delimGap >= 0.20f * fontSize,
        )
    }

    @Test
    fun binomOmitsFractionRuleAndKeepsVerticalSeparation() {
        val fontSize = 40f
        val block = MarkdownParser.parse("""\[\binom{n}{k}\]""").single() as MdBlock.MathBlock
        val engine = MathLayoutEngine(fontSize)
        val delimBox = engine.layout(block.node) as MathBox.Container
        val fracBox = delimBox.children[1].box as MathBox.Container
        assertEquals(2, fracBox.children.size)
        assertTrue(fracBox.children.none { it.box is MathBox.HorizontalRule })

        val num = fracBox.children[0]
        val den = fracBox.children[1]
        val numBounds = tightInkBounds(num.box)
        val denBounds = tightInkBounds(den.box)
        val gap = (den.dy + denBounds.top) - (num.dy + numBounds.bottom)
        assertTrue(
            "Expected binom vertical gap in [0.25em, 0.75em], got ${gap / fontSize}em",
            gap in (0.25f * fontSize)..(0.75f * fontSize),
        )
    }

    @Test
    fun extensibleArrowStretchesToFitWideLabelsAboveAndBelow() {
        val fontSize = 40f
        val shortBlock =
            MarkdownParser.parse("""\[X \xrightarrow{d} Y\]""").single() as MdBlock.MathBlock
        val longBlock =
            MarkdownParser.parse(
                    """\[X \xleftarrow[n \to \infty]{\text{in probability}} Y\]""",
                )
                .single() as MdBlock.MathBlock
        val engine = MathLayoutEngine(fontSize)
        val shortArrow = (engine.layout(shortBlock.node) as MathBox.Container).children[1].box
        val longArrow = (engine.layout(longBlock.node) as MathBox.Container).children[1].box
        val shortContainer = shortArrow as MathBox.Container
        val longContainer = longArrow as MathBox.Container

        assertEquals(2, shortContainer.children.size)
        assertEquals(3, longContainer.children.size)
        val longShaft = longContainer.children[0].box as MathBox.StrokedPath
        val longAbove = longContainer.children[1].box
        val longBelow = longContainer.children[2].box
        assertTrue(
            "Expected stretched arrow width > short arrow width",
            longArrow.width > shortArrow.width * 1.8f,
        )
        assertTrue(
            "Expected arrow shaft to exceed above/below label widths",
            longShaft.width > maxOf(longAbove.width, longBelow.width),
        )
    }

    private fun delimiterInkGap(
        leftPlaced: MathBox.Placed,
        rightPlaced: MathBox.Placed,
    ): Float {
        val leftBox = leftPlaced.box as MathBox.Container
        val rightBox = rightPlaced.box as MathBox.Container
        val leftClosingDelim = leftBox.children.last()
        val rightOpeningDelim = rightBox.children.first()
        val leftRightEdge = leftPlaced.dx + leftClosingDelim.dx + leftClosingDelim.box.width
        val rightLeftEdge = rightPlaced.dx + rightOpeningDelim.dx
        return rightLeftEdge - leftRightEdge
    }

    private fun findStackedOpBox(box: MathBox): MathBox.Container? {
        if (box is MathBox.Container) {
            val hasGlyphOp = box.children.firstOrNull()?.box is MathBox.Glyph
            if (hasGlyphOp && box.children.size in 2..3) {
                val op = box.children[0]
                val othersCentered =
                    box.children.drop(1).all { other ->
                        val opCenter = op.dx + op.box.width * 0.5f
                        val otherCenter = other.dx + other.box.width * 0.5f
                        kotlin.math.abs(opCenter - otherCenter) < 1f && other.dy != op.dy
                    }
                if (othersCentered) return box
            }
            for (child in box.children) {
                findStackedOpBox(child.box)?.let {
                    return it
                }
            }
        }
        return null
    }

    private fun assertStackedLimitGaps(
        label: String,
        opContainer: MathBox.Container,
        fontSize: Float,
    ) {
        val opPlaced = opContainer.children[0]
        val opBounds = tightInkBounds(opPlaced.box)
        val opInkTop = opPlaced.dy + opBounds.top
        val opInkBottom = opPlaced.dy + opBounds.bottom

        for (limit in opContainer.children.drop(1)) {
            val limitBounds = tightInkBounds(limit.box)
            if (limit.dy < opPlaced.dy) {
                val limitInkBottom = limit.dy + limitBounds.bottom
                val gap = opInkTop - limitInkBottom
                assertTrue(
                    "$label upper limit gap should stay tight [0.08em, 0.28em], " +
                        "got ${gap / fontSize}em (gap=${gap}px)",
                    gap in (0.08f * fontSize)..(0.28f * fontSize),
                )
            } else {
                val limitInkTop = limit.dy + limitBounds.top
                val gap = limitInkTop - opInkBottom
                assertTrue(
                    "$label lower limit gap should stay tight [0.08em, 0.28em], " +
                        "got ${gap / fontSize}em (gap=${gap}px)",
                    gap in (0.08f * fontSize)..(0.28f * fontSize),
                )
            }
        }
    }

    private fun tightInkBounds(box: MathBox): Rect {
        return when (box) {
            is MathBox.Glyph -> {
                val paint =
                    Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                        isLinearText = true
                        typeface = mathTypefaceFor(box.font)
                        textSize = box.textSizePx
                    }
                val r = Rect()
                paint.getTextBounds(box.text, 0, box.text.length, r)
                r
            }
            is MathBox.Container -> {
                var top = Int.MAX_VALUE
                var bottom = Int.MIN_VALUE
                for (child in box.children) {
                    val cr = tightInkBounds(child.box)
                    if (cr.top < cr.bottom) {
                        top = minOf(top, (child.dy + cr.top).toInt())
                        bottom = maxOf(bottom, (child.dy + cr.bottom).toInt())
                    }
                }
                if (top <= bottom) Rect(0, top, 0, bottom) else Rect(0, 0, 0, 0)
            }
            else -> Rect(0, (-box.visualAscent).toInt(), 0, box.visualDescent.toInt())
        }
    }
}
