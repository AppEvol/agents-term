package com.appevol.agentsterm.markdown

import com.appevol.agentsterm.markdown.MdBlock.ItemList
import com.appevol.agentsterm.markdown.MdBlock.MathBlock
import com.appevol.agentsterm.markdown.MdBlock.Paragraph
import com.appevol.agentsterm.markdown.MdBlock.Table
import com.appevol.agentsterm.markdown.MdInline.Code
import com.appevol.agentsterm.markdown.MdInline.LineBreak
import com.appevol.agentsterm.markdown.MdInline.Link
import com.appevol.agentsterm.markdown.MdInline.Styled
import com.appevol.agentsterm.markdown.MdInline.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownMathTest {
    private fun plain(markdown: String): String =
        MarkdownParser.parse(markdown).joinToString("\n\n") { blockPlain(it) }

    private fun blockPlain(block: MdBlock): String =
        when (block) {
            is Paragraph -> inlinesPlain(block.content)
            is MdBlock.Heading -> inlinesPlain(block.content)
            is MdBlock.CodeBlock -> block.code
            is MdBlock.Image -> block.alt.ifBlank { block.target }
            is MathBlock -> block.text
            is MdBlock.Quote -> block.blocks.joinToString("\n") { blockPlain(it) }
            is MdBlock.Details ->
                (listOf(inlinesPlain(block.summary)) + block.blocks.map { blockPlain(it) })
                    .joinToString("\n")
            is MdBlock.Footnotes ->
                block.items.joinToString("\n") { item ->
                    "[${item.index}] " + item.blocks.joinToString(" ") { blockPlain(it) }
                }
            is ItemList ->
                block.items.joinToString("\n") { item ->
                    item.blocks.joinToString("\n") { blockPlain(it) }
                }
            is Table ->
                (listOf(block.header) + block.rows).joinToString("\n") { row ->
                    row.cells.joinToString(" | ") { inlinesPlain(it) }
                }
            MdBlock.Rule -> "---"
        }

    private fun inlinesPlain(inlines: List<MdInline>): String =
        inlines.joinToString("") { inline ->
            when (inline) {
                is Text -> inline.text
                is Code -> inline.code
                is Styled -> inlinesPlain(inline.children)
                is Link -> "${inlinesPlain(inline.children)} (${inline.target})"
                is MdInline.Image -> "${inline.alt.ifBlank { inline.target }} (${inline.target})"
                is MdInline.FootnoteRef -> "[${inline.index}]"
                LineBreak -> "\n"
            }
        }

    @Test
    fun financialDisplayFormulaWithEscapedDollarsRendersCleanly() {
        val md =
            "- **Sweet-spot formula for 2026:** You only get **immediate 2026 cash savings** up to:\n" +
                """  $$\text{Target Loss to Harvest} = (\text{2026 Realized Gains}) - \$15,995 + \$3,000$$"""
        val list = MarkdownParser.parse(md).single() as ItemList
        val para = list.items.single().blocks.single() as Paragraph
        val rendered = inlinesPlain(para.content)
        assertTrue(
            rendered,
            rendered.endsWith(
                "Target Loss to Harvest = (2026 Realized Gains) - \$15,995 + \$3,000",
            ),
        )
        assertFalse(rendered.contains("""\text"""))
        assertFalse(rendered.contains("$$"))
    }

    @Test
    fun inlineMathSymbolsScriptsAndFractions() {
        assertEquals(
            "Inline α² + β₁₀ on ℝⁿ.",
            plain("""Inline $\alpha^2 + \beta_{10}$ on $\mathbb{R}^n$."""),
        )
        assertEquals(
            "Root √(x²+y²) and fraction a/b/c.",
            plain("""Root $\sqrt{x^2+y^2}$ and fraction ${'$'}a/\frac{b}{c}$."""),
        )
        assertEquals(
            "Percent: 3.8% and 100000 × 3.8% × 360/365 ≈ 3747.95.",
            plain(
                """Percent: $3.8\%$ and $100000 \times 3.8\% \times \frac{360}{365} \approx 3747.95$.""",
            ),
        )
        assertEquals(
            "Angles: <x>, <α>, and <$\\unknown{x}$>.",
            plain("""Angles: <${'$'}x$>, <\(\alpha\)>, and <$\unknown{x}$>."""),
        )
    }

    @Test
    fun accentsSymbolsAndNamedDelimiters() {
        assertEquals(
            "Operators: H\u0302² + ℏ², ℓ, A†, B‡.",
            plain(
                """Operators: $\hat H^2 + \hbar^2$, $\ell$, ${'$'}A\dagger$, ${'$'}B\ddagger$.""",
            ),
        )
        assertEquals(
            "Accents: x\u0304₁, x\u0303², v\u20D7ᵢ, x\u0307, x\u0308.",
            plain("""Accents: $\bar{x}_1$, $\tilde{x}^2$, $\vec{v}_i$, $\dot{x}$, $\ddot{x}$."""),
        )
        assertEquals(
            "Relations: a∝ b∼ c≃ d≪ e≫ f.",
            plain("""Relations: ${'$'}a\propto b\sim c\simeq d\ll e\gg f$."""),
        )
        assertEquals(
            "Logic: ¬ P∧ Q∨ R⇒ S⇔ T⇐ U, ∄ x.",
            plain("""Logic: $\neg P\land Q\lor R\implies S\iff T\impliedby U$, $\nexists x$."""),
        )
        assertEquals(
            "Inner product: ⟨H\u0302⟩. Rounding: ⌊ x⌋ + ⌈ y⌉. Norms: ‖ v‖, | x|, ‖w‖.",
            plain(
                """Inner product: $\left\langle\hat H\right\rangle$. """ +
                    """Rounding: $\lfloor x\rfloor + \left\lceil y\right\rceil$. """ +
                    """Norms: $\left\lVert v\right\rVert$, $\lvert x\rvert$, $\left\|w\right\|$.""",
            ),
        )
        assertEquals(
            "Sets: {x}, { y}, [ z]. Angles: ⟨x⟩.",
            plain(
                """Sets: $\left\{x\right\}$, $\lbrace y\rbrace$, $\lbrack z\rbrack$. Angles: $\left<x\right>$.""",
            ),
        )
    }

    @Test
    fun accentsRejectAmbiguousArguments() {
        for (source in
            listOf(
                """\hat{xy}""",
                """\bar{x+y}""",
                """\tilde{x^2}""",
                """\vec{\frac{x}{y}}""",
                """\dot{}""",
                """\ddot{ }""",
                """\hat""",
                "\\hat{\u0302}",
            )) {
            assertNull(source, UnicodeMathRenderer.render(source, MathMode.Inline))
            assertNull(source, UnicodeMathRenderer.render(source, MathMode.Display))
            assertEquals("""\($source\)""", plain("""\($source\)"""))
        }
    }

    @Test
    fun preservesMarkdownContextsCurrencyAndShellVariables() {
        val cases =
            listOf(
                """**$\alpha_1$** &amp; \$5.00 and $\beta^2$""" to "α₁ & \$5.00 and β²",
                """`$\alpha$` ${'$'}HOME ${'$'}{HOME} ${'$'}(echo x) ${'$'}5 and ${'$'}10""" to
                    """$\alpha$ ${'$'}HOME ${'$'}{HOME} ${'$'}(echo x) ${'$'}5 and ${'$'}10""",
                """[x](https://example.com/${'$'}HOME) and $\alpha$""" to
                    "x (https://example.com/\$HOME) and α",
                """$\left. x \right|$ $\text{x_y^z}$""" to " x | x_y^z",
                """\(\alpha^2\)""" to "α²",
                """Value: <${'$'}x$> and <\(\alpha\)>.""" to "Value: <x> and <α>.",
                """${'$'}USD${'$'}+$\alpha$""" to "\$USD\$+α",
                """Costs ${'$'}5; $\alpha$ and ${'$'}x^2$.""" to "Costs \$5; α and x².",
                """${'$'}HOME then $\alpha$""" to "\$HOME then α",
                """Run echo $$ to print PID. Then $\alpha$""" to "Run echo $$ to print PID. Then α",
            )
        for ((source, expected) in cases) {
            assertEquals(source, expected, plain(source))
        }
    }

    @Test
    fun spatialDisplayMathEmitsMathBlockAndSplitsParagraph() {
        val blocks = MarkdownParser.parse("Intro:\n$$\n\\frac{a+b}{c+d}\n$$\nOutro.")
        assertEquals(3, blocks.size)
        assertEquals(Paragraph(listOf(Text("Intro:"))), blocks[0])
        val math = blocks[1] as MathBlock
        assertTrue(math.node is MathNode.Frac)
        assertEquals("(a + b)/(c + d)", math.text)
        assertEquals(Paragraph(listOf(Text("Outro."))), blocks[2])
    }

    @Test
    fun quadraticFormulaMatrixBoxedAlignedAndUnderbrace() {
        val quad =
            MarkdownParser.parse("$$\nx=\\frac{-b\\pm\\sqrt{b^2-4ac}}{2a}\n$$").single()
                as MathBlock
        val quadRow = quad.node as MathNode.Row
        assertTrue(quadRow.children.any { it is MathNode.Frac })
        assertTrue(quad.text.contains("√(b²"))

        val matrix =
            MarkdownParser.parse("""${"$$"}A=\begin{pmatrix}1&2\\3&4\end{pmatrix}$$""").single()
                as MathBlock
        val matrixNode =
            (matrix.node as MathNode.Row).children.filterIsInstance<MathNode.Matrix>().single()
        assertEquals(MathDelimiterKind.Paren, matrixNode.left)
        assertEquals(MathDelimiterKind.Paren, matrixNode.right)
        assertEquals(2, matrixNode.rows.size)

        val boxed = MarkdownParser.parse("""\[\boxed{x^2 + y^2 = z^2}\]""").single() as MathBlock
        assertTrue(boxed.node is MathNode.Boxed)
        assertEquals("x² + y² = z²", boxed.text)

        val underbrace =
            MarkdownParser.parse("""$$\underbrace{a+bc}_{\text{total}}$$""").single() as MathBlock
        val braceNode = underbrace.node as MathNode.UnderOver
        assertEquals(MathUnderOverKind.Underbrace, braceNode.kind)
        assertTrue(underbrace.text.contains("total"))

        val aligned =
            MarkdownParser.parse(
                    """\[
\begin{aligned}
\frac{x}{z}&=\frac{1}{2} &&\text{first}\\
y_{gpt}&=3 &&\text{second}\\
\end{aligned}
\]""",
                )
                .single() as MathBlock
        val alignedNode = aligned.node as MathNode.Aligned
        assertEquals(2, alignedNode.rows.size)
        assertTrue(aligned.text.contains("first"))
        assertTrue(aligned.text.contains("second"))
        assertTrue(aligned.text.contains("y_{gpt}"))
    }

    @Test
    fun structuredAstSupportsNestedFractionsRootsMatricesCasesOverbraceAndBlockquotes() {
        val continuedFrac =
            MarkdownParser.parse("""$$\phi = 1 + \frac{1}{1 + \frac{1}{x}}$$""").single()
                as MathBlock
        assertTrue((continuedFrac.node as MathNode.Row).children.any { it is MathNode.Frac })

        val cubeRoot =
            MarkdownParser.parse("""${"$$"}r = \sqrt[3]{\frac{3V}{4\pi}}$$""").single() as MathBlock
        val sqrtNode =
            (cubeRoot.node as MathNode.Row).children.filterIsInstance<MathNode.Sqrt>().single()
        assertNotNull(sqrtNode.index)
        assertTrue(sqrtNode.radicand is MathNode.Frac)

        val cases =
            MarkdownParser.parse(
                    """\[|x| = \begin{cases} x & \text{if } x \ge 0 \\ -x & \text{if } x < 0 \end{cases}\]""",
                )
                .single() as MathBlock
        val casesMatrix =
            (cases.node as MathNode.Row).children.filterIsInstance<MathNode.Matrix>().single()
        assertEquals(MathDelimiterKind.Brace, casesMatrix.left)
        assertEquals(MathDelimiterKind.None, casesMatrix.right)
        assertEquals(2, casesMatrix.rows.size)

        val overbrace =
            MarkdownParser.parse("""$$\overbrace{x + \cdots + x}^{n \text{ times}} = nx$$""")
                .single() as MathBlock
        val overNode =
            (overbrace.node as MathNode.Row)
                .children
                .filterIsInstance<MathNode.UnderOver>()
                .single()
        assertEquals(MathUnderOverKind.Overbrace, overNode.kind)

        val quoted =
            MarkdownParser.parse(
                    "> Formula:\n>\n> $$\n> \\frac{a}{b} = 1\n> $$",
                )
                .single() as MdBlock.Quote
        assertEquals(2, quoted.blocks.size)
        assertTrue(quoted.blocks[1] is MathBlock)
    }

    @Test
    fun astParserRejectsMalformedAndOversizedExpressions() {
        for (bad in
            listOf(
                """\unknown{x}""",
                """\frac{a}""",
                "{x",
                "x}",
                "^2",
                "x^2^3",
                """\left( x""",
                """\right)""",
                """\begin{aligned}x&=1""",
                """\begin{pmatrix}1&2\\3\end{pmatrix}""",
                """\underbrace{x+y}""",
                """\overbrace{x+y}""",
                "{".repeat(30) + "x" + "}".repeat(30),
                (1..600).joinToString("+") { "x" },
            )) {
            assertNull(bad, TexMathAstParser.parse(bad))
        }
    }

    @Test
    fun optimizationModelWithBoxedAlignedAndSubstackRendersWithoutBackslashes() {
        val source =
            """Let \(X_{gpt}=x_{gpt}\), with \(X_{gp,-1}=I_{gp}\).

\[
\boxed{
\begin{aligned}
\underset{z,u,s,m\ge0}{\operatorname{minimize}}\quad
&\sum_{g,t}w_{\pi_{gt}}u_{gt}
+\lambda\sum_t\sum_{(g,p)\in\mathcal J_t}\kappa_{pt}m_{gpt}
\\[2mm]
\text{subject to}\quad
&\widehat F_{gt}+u_{gt}-s_{gt}=D_{gt}
&&\forall g,t
\\
&\sum_{\substack{g\in G_r\\p:\operatorname{region}(p)\in M_r}}x_{gpt}
\ge\sum_{g\in G_r,p}\alpha_{rg}x_{gpt}
&&\forall r,t
\end{aligned}}
\]

After the model: \(\alpha^2\)."""
        val blocks = MarkdownParser.parse(source)
        assertEquals(3, blocks.size)
        val mathBlock = blocks[1] as MathBlock
        assertFalse(mathBlock.text, mathBlock.text.contains('\\'))
        assertTrue(mathBlock.text.contains("minimize"))
        assertTrue(mathBlock.text.contains("subject to"))
        assertEquals("After the model: α².", blockPlain(blocks[2]))
    }

    @Test
    fun displayLimitsAndIntegralSymmetry() {
        assertEquals(
            TexMathAstParser.parse("""\sum_i^N x_i"""),
            TexMathAstParser.parse("""\sum^N_i x_i"""),
        )
        val integral =
            MarkdownParser.parse("""$$\int_{0}^{\infty} e^{-x}\,dx = 1$$""").single() as MathBlock
        val op =
            (integral.node as MathNode.Row).children.filterIsInstance<MathNode.LargeOp>().single()
        assertEquals("∫", op.symbol)
        assertNotNull(op.lower)
        assertNotNull(op.upper)
        assertTrue(integral.text.contains("∫"))

        // Standalone display inside a list emits a MathBlock with clean plain text.
        val nested = MarkdownParser.parse("- Integral:\n\n  $$\\int_0^1 x\\,dx$$")
        assertEquals("Integral:\n∫₀¹ x dx", nested.joinToString("\n") { blockPlain(it) })
    }

    @Test
    fun droppedTableCellDoesNotDesyncFollowingMath() {
        val md = "| A |\n| --- |\n| 1 | \$\\alpha\$ |\n\nAfter: \$\\beta^2\$."
        val blocks = MarkdownParser.parse(md)
        assertEquals(2, blocks.size)
        assertEquals("After: β².", blockPlain(blocks[1]))
    }

    @Test
    fun boundsAndUnsupportedExpressionsFallbackVerbatim() {
        for (source in
            listOf(
                """\unknown{x}""",
                """\frac{a}""",
                "{x",
                "x}",
                "^2",
                "x^2^3",
                "{a+b}^2",
                "{x^2}^3",
                """\frac{a}{b}^2""",
                """\sqrt[3{x}""",
                """\overline{}""",
                """\left x""",
                """\left\alpha x\right\rangle""",
                """\left\ """,
                """\text{\alpha}""",
                """\begin{matrix}a&b\end{matrix}""",
                """\begin{aligned}x&=1""",
                """\begin{pmatrix}1&2\\3\end{pmatrix}""",
                """\sum_i_j""",
                """\sum^i^j""",
                """\underbrace{x+y}""",
            )) {
            assertNull(source, UnicodeMathRenderer.render(source, MathMode.Inline))
            assertEquals("""\($source\)""", plain("""\($source\)"""))
        }
        for (oversized in
            listOf(
                "{".repeat(40) + "x" + "}".repeat(40),
                "x".repeat(300),
                """\sqrt""".repeat(100) + "x",
            )) {
            assertNull(UnicodeMathRenderer.render(oversized, MathMode.Inline))
        }
    }

    @Test
    fun inlineIndexedRootsOverlinesAndPrimes() {
        val cases =
            mapOf(
                """\sqrt[3]{x+1}""" to "∛(x+1)",
                """\sqrt [4]{x}""" to "∜(x)",
                """2\sqrt[n]{x}""" to "2\u2009ⁿ√(x)",
                """\frac{1}{\sqrt[3]{x}}""" to "1/∛(x)",
                """\overline{AB}""" to "A\u0305B\u0305",
                "f''(x)" to "f′′(x)",
            )
        for ((source, expected) in cases) {
            assertEquals(source, expected, plain("""\($source\)"""))
        }
    }

    @Test
    fun closedMathFenceRendersAsDisplayMathWhileOpenOrUnsupportedStaysCode() {
        val closed = "```math\n\\frac{a}{b}\n```"
        assertEquals("(a)/(b)", (MarkdownParser.parse(closed).single() as MathBlock).text)
        val stillCode =
            listOf("```math\n\\frac{a}{b}", "```math\n\\unknown{x}\n```", "```tex\nx\n```")
        for (source in stillCode) {
            assertTrue(source, MarkdownParser.parse(source).single() is MdBlock.CodeBlock)
        }

        val doc = "Before\n\n$closed\n\nAfter"
        val state = StreamingMarkdownState()
        for (end in 1..doc.length) {
            val prefix = doc.substring(0, end)
            assertEquals(MarkdownParser.parse(prefix), state.update(prefix, isStreaming = true))
        }
    }

    @Test
    fun oversizedDisplayDoesNotHideFollowingMathAndPendingTracksOffset() {
        val oversized = "$$\n" + "x".repeat(5000) + "\n$$\n\nAfter \$\\alpha\$."
        assertTrue(plain(oversized).endsWith("After α."))

        val pending = MarkdownParser.parseDocument("Prose\n\n$$\nx^2\n\n")
        assertEquals(7, pending.pendingMathStartOffset)

        assertEquals(-1, MarkdownParser.parseDocument("```\n$$\n").pendingMathStartOffset)
        assertEquals(-1, MarkdownParser.parseDocument("echo $$\n").pendingMathStartOffset)
    }

    @Test
    fun streamingChunkedDisplayAndInlineMathMatchesFullParse() {
        val doc =
            "Intro with \$\\alpha^2\$ and \$50.\n\n" +
                "$$\n\\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a}\n$$\n\n" +
                "echo $$\n\n" +
                "\\[\nx^2 + y^2 = z^2\n\\]\n\n" +
                "Final: \$\\beta_1\$."
        val expected = MarkdownParser.parse(doc)
        val state = StreamingMarkdownState()
        for (end in 1..doc.length step 3) {
            state.update(doc.substring(0, end), isStreaming = true)
        }
        val finalBlocks = state.update(doc, isStreaming = false)
        assertEquals(expected, finalBlocks)
        assertNotNull(finalBlocks.firstOrNull { it is MathBlock })
    }

    @Test
    fun sizedClosingDelimitersPreserveOrientation() {
        val cases =
            listOf(
                """\big(x\big)""" to "(x)",
                """\bigl(x\bigr)""" to "(x)",
                """\Bigl(x\Bigr)""" to "(x)",
                """\big[x\big]""" to "[x]",
                """\big\{x\big\}""" to "{x}",
                """\big\langle x\big\rangle""" to "⟨x⟩",
                """\big\lfloor x\big\rfloor""" to "⌊x⌋",
                """\big\rceil""" to "⌉",
            )
        for ((tex, expected) in cases) {
            val node = TexMathAstParser.parse(tex)
            assertNotNull(tex, node)
            assertEquals(tex, expected, mathNodeToPlainText(node!!))
        }
        val ackermann =
            MarkdownParser.parse(
                    """${"$$"}A(m, n) = \begin{cases} A\big(m - 1, A(m, n - 1)\big) & \text{if } m > 0 \text{ and } n > 0 \end{cases}$$""",
                )
                .single() as MathBlock
        assertTrue(ackermann.text, ackermann.text.contains("A(m − 1,A(m,n − 1))"))
        assertFalse(ackermann.text, ackermann.text.contains("n − 1)("))
    }

    @Test
    fun inlineDollarStartingWithParenOrBraceAllowsMathAndRejectsShell() {
        assertEquals(
            "Tuple (Ω, ℱ, ℙ) and cube (0, 1)ⁿ.",
            plain("""Tuple $(\Omega, \mathcal{F}, \mathbb{P})$ and cube $(0, 1)^n$."""),
        )
        assertEquals(
            "Set {x ∈ ℝ} and group a + b.",
            plain("""Set $\{x \in \mathbb{R}\}$ and group ${'$'}{a + b}$."""),
        )
        val table = "| Space |\n| --- |\n| $(0, 1)^n$ |"
        assertEquals("Space\n(0, 1)ⁿ", plain(table))

        val shellCases =
            listOf(
                """Run ${'$'}(echo x) and ${'$'}{HOME}""",
                """${'$'}(cmd1)${'$'}(cmd2)""",
                """${'$'}{HOME}:${'$'}{PATH}""",
                """${'$'}{A}-${'$'}{B}""",
                """^${'$'}{HOME}$""",
                """Run ${'$'}(echo x) and ${'$'}(echo y)""",
            )
        for (shell in shellCases) {
            assertEquals(shell, shell, plain(shell))
        }
        assertEquals(
            "Run $(echo x) and α",
            plain("""Run $(echo x) and $\alpha$"""),
        )
    }

    @Test
    fun inlineLimitWordOpsAllowScriptsAndMatchDisplayWordOps() {
        val lim =
            UnicodeMathRenderer.render(
                """\lim_{n \to \infty} \left(1 + \frac{1}{n}\right)^n = e""",
                MathMode.Inline,
            )
        assertNotNull(lim)
        assertEquals("lim_{n → ∞} (1 + 1/n)ⁿ = e", lim!!.text)
        assertEquals(
            listOf(
                InlineMathSpan.Text("lim"),
                InlineMathSpan.Styled(
                    InlineMathStyle.Subscript,
                    listOf(InlineMathSpan.Text("n → ∞")),
                ),
                InlineMathSpan.Text(" (1 + 1/n)ⁿ = e"),
            ),
            lim.inlineSpans,
        )

        for (op in listOf("lim", "max", "min", "sup", "inf")) {
            val rendered = UnicodeMathRenderer.render("\\${op}_{x} f(x)", MathMode.Inline)
            assertNotNull(op, rendered)
            assertEquals(op, "${op}ₓ f(x)", rendered!!.text)
        }
        assertNull(UnicodeMathRenderer.render("""\text{lim}_{n}""", MathMode.Inline))

        assertEquals(
            "det(AB) = det(A)det(B)",
            plain("""$\det(AB) = \det(A)\det(B)$"""),
        )
        for (op in
            listOf("sinh", "cosh", "tanh", "coth", "arg", "dim", "gcd", "cot", "sec", "csc")) {
            assertEquals(
                op,
                "${op}(x)",
                UnicodeMathRenderer.render("\\$op(x)", MathMode.Inline)?.text,
            )
            val ast = TexMathAstParser.parse("\\$op(x)") as? MathNode.Row
            assertNotNull(op, ast)
            assertEquals(op, MathNode.Text(op, MathTextStyle.Operator), ast!!.children[0])
        }
    }

    @Test
    fun blackboardBoldFullAlphabetCfracBinomAndExtensibleArrows() {
        val expectedBb = "𝔸𝔹ℂ𝔻𝔼𝔽𝔾ℍ𝕀𝕁𝕂𝕃𝕄ℕ𝕆ℙℚℝ𝕊𝕋𝕌𝕍𝕎𝕏𝕐ℤ"
        val letters = ('A'..'Z').joinToString("")
        assertEquals(expectedBb, texBlackboardBold(letters))
        assertEquals("μ = 𝔼[Xᵢ]", plain("""$\mu = \mathbb{E}[X_i]$"""))
        assertEquals("𝔽 ℍ 𝕂 𝕋", plain("""$\mathbb{F} \mathbb{H} \mathbb{K} \mathbb{T}$"""))
        assertNull(texBlackboardBold("a"))

        val gelu =
            TexMathAstParser.parse(
                """\operatorname{GELU}(x) \approx \frac{x}{2}\left(1 + \tanh!\left[\sqrt{\frac{2}{\pi}}\left(x + 0.044715\, x^3\right)\right]\right)""",
            )
        assertNotNull(gelu)

        val cfrac = TexMathAstParser.parse("""\pi = 3 + \cfrac{1^2}{6 + \cfrac{3^2}{6 + \ddots}}""")
        assertNotNull(cfrac)
        assertTrue((cfrac as MathNode.Row).children.any { it is MathNode.Frac })
        assertEquals("1/2", UnicodeMathRenderer.render("""\cfrac{1}{2}""", MathMode.Inline)?.text)

        for (cmd in listOf("binom", "dbinom", "tbinom")) {
            val node = TexMathAstParser.parse("\\$cmd{n}{k}")
            assertTrue(cmd, node is MathNode.Delimited)
            val delimited = node as MathNode.Delimited
            assertEquals(MathDelimiterKind.Paren, delimited.left)
            assertEquals(MathDelimiterKind.Paren, delimited.right)
            val frac = delimited.body as MathNode.Frac
            assertFalse(cmd, frac.showRule)
            assertEquals("(n choose k)", mathNodeToPlainText(node))
            assertEquals(
                "(n choose k)",
                UnicodeMathRenderer.render("\\$cmd{n}{k}", MathMode.Inline)?.text,
            )
        }

        val rArrow = TexMathAstParser.parse("""\xrightarrow[n\to\infty]{d}""")
        assertTrue(rArrow is MathNode.ExtensibleArrow)
        val arrowNode = rArrow as MathNode.ExtensibleArrow
        assertTrue(arrowNode.isRight)
        assertNotNull(arrowNode.below)
        assertEquals("d", mathNodeToPlainText(arrowNode.above))

        val lArrow = TexMathAstParser.parse("""\xleftarrow{f}""") as MathNode.ExtensibleArrow
        assertFalse(lArrow.isRight)
        assertNull(lArrow.below)
        assertEquals("←ᶠ", mathNodeToPlainText(lArrow))

        assertEquals(
            "√(n)(X\u0304ₙ - μ) →ᵈ 𝒩(0, σ²)",
            plain("""$\sqrt{n}(\bar{X}_n - \mu) \xrightarrow{d} \mathcal{N}(0, \sigma^2)$"""),
        )
        val labeled = UnicodeMathRenderer.render("""\xleftarrow[x \to 0]{f}""", MathMode.Inline)!!
        assertEquals(
            listOf(
                InlineMathSpan.Text("←"),
                InlineMathSpan.Styled(
                    InlineMathStyle.Subscript,
                    listOf(InlineMathSpan.Text("x → 0")),
                ),
                InlineMathSpan.Text("ᶠ"),
            ),
            labeled.inlineSpans,
        )
    }

    @Test
    fun displaySpacingInsertsThinSpaceBeforeWordOperatorAfterValue() {
        val kl =
            TexMathAstParser.parse(
                """\begin{aligned}
\operatorname{softmax}(z)_j &= \frac{\exp(z_j - m)}{\sum_{k=1}^{n} \exp(z_k - m)} \\
D_{\mathrm{KL}}(P \parallel Q) &= \sum_{x \in \mathcal{X}} P(x)\log \frac{P(x)}{Q(x)}
\end{aligned}""",
            ) as MathNode.Aligned
        val klRhs = kl.rows[1][1] as MathNode.Row
        val logIdx = klRhs.children.indexOf(MathNode.Text("log", MathTextStyle.Operator))
        assertTrue(logIdx > 0)
        assertEquals(MathNode.Space(MathSpacingKind.Thin), klRhs.children[logIdx - 1])
        assertEquals(MathNode.Space(MathSpacingKind.Thin), klRhs.children[logIdx + 1])

        // No double thin space between consecutive word operators or leading space after '('.
        val limSup = TexMathAstParser.parse("""\lim \sup x""") as MathNode.Row
        assertEquals(
            listOf(
                MathNode.Text("lim", MathTextStyle.Operator),
                MathNode.Space(MathSpacingKind.Thin),
                MathNode.Text("sup", MathTextStyle.Operator),
                MathNode.Space(MathSpacingKind.Thin),
                MathNode.Text("x", MathTextStyle.Variable),
            ),
            limSup.children,
        )
        val parenLog = TexMathAstParser.parse("""(\log x)""") as MathNode.Row
        assertEquals(MathNode.Text("(", MathTextStyle.Upright), parenLog.children[0])
        assertEquals(MathNode.Text("log", MathTextStyle.Operator), parenLog.children[1])
    }

    @Test
    fun inlineFractionsOmitRedundantParensAndEmitRichSpans() {
        assertEquals(
            "ρ/ε₀",
            UnicodeMathRenderer.render("""\frac{\rho}{\varepsilon_0}""", MathMode.Inline)?.text,
        )
        assertEquals("1/n", UnicodeMathRenderer.render("""\frac{1}{n}""", MathMode.Inline)?.text)
        assertEquals(
            "(1 + √(5))/2",
            UnicodeMathRenderer.render("""\frac{1 + \sqrt{5}}{2}""", MathMode.Inline)?.text,
        )
        assertEquals(
            "(a+b)/(c+d)",
            UnicodeMathRenderer.render("""\frac{a+b}{c+d}""", MathMode.Inline)?.text,
        )
        assertEquals(
            "1/(2n)",
            UnicodeMathRenderer.render("""\frac{1}{2n}""", MathMode.Inline)?.text,
        )
        assertEquals(
            "1/(a/b)",
            UnicodeMathRenderer.render("""\frac{1}{\frac{a}{b}}""", MathMode.Inline)?.text,
        )
        assertEquals(
            "e^{iπ}/2",
            UnicodeMathRenderer.render("""\frac{e^{i\pi}}{2}""", MathMode.Inline)?.text,
        )

        val euler = UnicodeMathRenderer.render("""e^{i\pi} + 1 = 0""", MathMode.Inline)!!
        assertEquals(
            listOf(
                InlineMathSpan.Text("e"),
                InlineMathSpan.Styled(
                    InlineMathStyle.Superscript,
                    listOf(InlineMathSpan.Text("iπ")),
                ),
                InlineMathSpan.Text(" + 1 = 0"),
            ),
            euler.inlineSpans,
        )

        val maxwell =
            MarkdownParser.parse(
                    """Maxwell: $\nabla \cdot \mathbf{E} = \frac{\rho}{\varepsilon_0}$.""",
                )
                .single() as Paragraph
        assertEquals(
            listOf(
                Text("Maxwell: ∇ · "),
                Styled(MdEmphasis.Bold, listOf(Text("E"))),
                Text(" = ρ/ε₀."),
            ),
            maxwell.content,
        )

        val italic = MarkdownParser.parse("""Var $\mathit{x}_1$.""").single() as Paragraph
        assertEquals(
            listOf(
                Text("Var "),
                Styled(MdEmphasis.Italic, listOf(Text("x"))),
                Text("₁."),
            ),
            italic.content,
        )

        val inTable = MarkdownParser.parse("| Eq |\n| --- |\n| $\\mathbf{E}$ |").single() as Table
        assertEquals(
            listOf(Styled(MdEmphasis.Bold, listOf(Text("E")))),
            inTable.rows[0].cells[0],
        )

        val eulerParagraph =
            MarkdownParser.parse("Euler: \$e^{i\\pi} + 1 = 0\$.").single() as Paragraph
        assertEquals(
            listOf(
                Text("Euler: e"),
                Styled(MdEmphasis.Superscript, listOf(Text("iπ"))),
                Text(" + 1 = 0."),
            ),
            eulerParagraph.content,
        )

        val limitParagraph =
            MarkdownParser.parse("Limit: \$\\lim_{n \\to \\infty} f(n)\$.").single() as Paragraph
        assertEquals(
            listOf(
                Text("Limit: lim"),
                Styled(MdEmphasis.Subscript, listOf(Text("n → ∞"))),
                Text(" f(n)."),
            ),
            limitParagraph.content,
        )
    }

    @Test
    fun mathRendersInsideDetailsAndFootnotes() {
        val md =
            """
            See proof[^m].

            <details open>
            <summary>Math inside details</summary>

            Inline $\det(AB) = \det(A)\det(B)$.

            $$\binom{n}{k} = \frac{n!}{k!(n - k)!}$$
            </details>

            [^m]: Expectation $\mathbb{E}[X^2]$ with ${'$'}e^{i\pi}$.
            """
                .trimIndent()
        val blocks = MarkdownParser.parse(md)
        assertEquals(3, blocks.size)
        val details = blocks[1] as MdBlock.Details
        assertEquals(
            listOf(Text("Inline det(AB) = det(A)det(B).")),
            (details.blocks[0] as Paragraph).content,
        )
        assertTrue(details.blocks[1] is MathBlock)

        val footnotes = blocks[2] as MdBlock.Footnotes
        val footnotePara = footnotes.items.single().blocks.single() as Paragraph
        assertEquals(
            listOf(
                Text("Expectation 𝔼[X²] with e"),
                Styled(MdEmphasis.Superscript, listOf(Text("iπ"))),
                Text("."),
            ),
            footnotePara.content,
        )
    }
}
