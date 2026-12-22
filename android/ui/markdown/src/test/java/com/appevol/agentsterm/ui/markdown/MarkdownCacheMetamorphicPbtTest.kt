package com.appevol.agentsterm.ui.markdown

import android.graphics.RectF
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdAlign
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdEmphasis
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.markdown.MdTableRow
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Metamorphic property-based tests for `:ui-markdown` caches and virtualization primitives:
 * [InlineTextCache], [MarkdownLinkRouter], [CodeChip] cache, [MarkdownTableColumnWidthCache],
 * [MathLayoutCache], [splitCodeBlockIntoChunks], and [SharedHorizontalScrollState].
 *
 * Every test supports `-Dpbt.seed=<long>` and `-Dpbt.iterations=<int>` for deterministic replay.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h900dp-420dpi")
class MarkdownCacheMetamorphicPbtTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun resolveSeed(defaultSeed: Long = DEFAULT_SEED): Long =
        System.getProperty("pbt.seed")?.toLongOrNull() ?: defaultSeed

    private fun resolveIterations(defaultIterations: Int = DEFAULT_ITERATIONS): Int =
        System.getProperty("pbt.iterations")?.toIntOrNull()?.coerceAtLeast(1) ?: defaultIterations

    @Test
    fun inlineTextCacheAndLinkRouterMatchColdBuildAcrossMutations() {
        val baseSeed = resolveSeed(0x1A11_C4C4L)
        val iterations = resolveIterations(40)
        val master = Random(baseSeed)

        val styles =
            listOf(
                InlineTextStyle(codeColor = Color.Blue, linkColor = Color.Cyan),
                InlineTextStyle(codeColor = Color.Red, linkColor = Color.Green),
                InlineTextStyle(codeColor = Color.Magenta, linkColor = Color.Yellow),
            )

        for (iter in 0 until iterations) {
            runInlineCacheIteration(
                baseSeed = baseSeed,
                iter = iter,
                iterSeed = master.nextLong(),
                styles = styles,
            )
        }
    }

    private fun runInlineCacheIteration(
        baseSeed: Long,
        iter: Int,
        iterSeed: Long,
        styles: List<InlineTextStyle>,
    ) {
        val rng = Random(iterSeed)
        val cache = InlineTextCache(maxEntries = rng.nextInt(4, 12))
        val pool = List(14) { randomInlineList(rng) }

        val events = mutableListOf<String>()
        var attachedHandler: MarkdownLinkHandler? = null
        var attachedIndex = -1
        val handlers =
            List(3) { idx ->
                MarkdownLinkHandler { target, isWeb -> events += "h$idx:$target:$isWeb" }
            }

        val steps = 80
        for (step in 0 until steps) {
            val context = "baseSeed=$baseSeed iter=$iter iterSeed=$iterSeed step=$step"
            val content =
                if (rng.nextBoolean()) {
                    pool[rng.nextInt(pool.size)]
                } else {
                    deepCopyInlines(pool[rng.nextInt(pool.size)])
                }
            val style = styles[rng.nextInt(styles.size)]

            when (rng.nextInt(10)) {
                0 -> {
                    val nextIdx = rng.nextInt(handlers.size)
                    cache.linkRouter.attach(handlers[nextIdx])
                    attachedHandler = handlers[nextIdx]
                    attachedIndex = nextIdx
                }

                1 -> {
                    val detachIdx = rng.nextInt(handlers.size)
                    cache.linkRouter.detach(handlers[detachIdx])
                    if (detachIdx == attachedIndex) {
                        attachedHandler = null
                        attachedIndex = -1
                    }
                }

                2 -> cache.clear()

                else -> Unit
            }

            val cached = cache.getOrBuild(content, style)
            val cold = buildInlineTextWithMeta(content, style, attachedHandler)
            assertBuiltInlineTextEquals(cold, cached, context)

            // Verify link annotations dispatch through the router to the currently active
            // handler (even when cached entries were built under an earlier handler or none).
            verifyRandomLinkDispatch(
                cached = cached,
                rng = rng,
                events = events,
                attachedHandler = attachedHandler,
                attachedIndex = attachedIndex,
                context = context,
            )
        }
    }

    private fun verifyRandomLinkDispatch(
        cached: BuiltInlineText,
        rng: Random,
        events: MutableList<String>,
        attachedHandler: MarkdownLinkHandler?,
        attachedIndex: Int,
        context: String,
    ) {
        val links = cached.text.getLinkAnnotations(0, cached.text.length)
        if (links.isEmpty()) return
        val picked = links[rng.nextInt(links.size)].item
        val beforeCount = events.size
        when (picked) {
            is LinkAnnotation.Url -> {
                picked.linkInteractionListener?.onClick(picked)
                if (attachedHandler != null) {
                    assertEquals(
                        "$context: expected web link dispatch",
                        listOf("h$attachedIndex:${picked.url}:true"),
                        events.subList(beforeCount, events.size),
                    )
                } else {
                    assertEquals(beforeCount, events.size)
                }
            }

            is LinkAnnotation.Clickable -> {
                picked.linkInteractionListener?.onClick(picked)
                if (attachedHandler != null) {
                    assertEquals(
                        "$context: expected file link dispatch count=1",
                        1,
                        events.size - beforeCount,
                    )
                    assertTrue(events.last().startsWith("h$attachedIndex:"))
                    assertTrue(events.last().endsWith(":false"))
                } else {
                    assertEquals(beforeCount, events.size)
                }
            }
        }
    }

    @Test
    fun codeChipCacheMatchesColdComputationAcrossLayoutChanges() {
        lateinit var measurer: TextMeasurer
        lateinit var baseBody: TextStyle
        lateinit var density: Density
        compose.setContent {
            AgentsTermTheme {
                val mdStyle = rememberMarkdownStyle(Color.White)
                baseBody = mdStyle.body
                measurer = rememberTextMeasurer()
                density = LocalDensity.current
            }
        }
        compose.waitForIdle()

        val baseSeed = resolveSeed(0xC0DE_C41FL)
        val iterations = resolveIterations(25)
        val master = Random(baseSeed)

        val snippets =
            listOf(
                "Run `ls -la` then `pwd` now.",
                "Inspect `app/src/main/java/com/appevol/agentsterm/RootViewWithoutFocusException.kt` carefully.",
                "Flags: `-a`, `-b`, `--verbose`, `--json`, `--dry-run`, `env=prod`.",
                "See `שלום` and `abc שלום xyz` or \u200F`bidi_chip` here.",
                "Plain text with zero code spans.",
                "[`linked_code.kt`](file:///workspace/linked_code.kt) and **bold `inner_code`**.",
            )
        val widths = listOf(220, 340, 520, 880)
        val fontSizes = listOf(13f, 16f, 20f)
        val fontWeights = listOf(FontWeight.Normal, FontWeight.SemiBold)
        val lineHeights = listOf(TextUnit.Unspecified, 24.sp)
        val aligns = listOf(TextAlign.Start, TextAlign.Center, TextAlign.End)
        val layoutDirs = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)
        val textDirs = listOf(TextDirection.Unspecified, TextDirection.Ltr, TextDirection.Rtl)
        val inlineStyles =
            listOf(
                InlineTextStyle(Color.Blue, Color.Cyan),
                InlineTextStyle(Color.Green, Color.Yellow),
            )

        for (iter in 0 until iterations) {
            val iterSeed = master.nextLong()
            val rng = Random(iterSeed)
            val cache = InlineTextCache(maxEntries = 8, maxChipEntries = 6)

            for (step in 0 until 32) {
                val context = "baseSeed=$baseSeed iter=$iter iterSeed=$iterSeed step=$step"
                val md = snippets[rng.nextInt(snippets.size)]
                val inlines = (MarkdownParser.parse(md).single() as MdBlock.Paragraph).content
                val inlineStyle = inlineStyles[rng.nextInt(inlineStyles.size)]
                val built = cache.getOrBuild(inlines, inlineStyle)

                val fontSizeSp = fontSizes[rng.nextInt(fontSizes.size)]
                val codeFontSizePx = with(density) { fontSizeSp.sp.toPx() * INLINE_CODE_EM }
                val textAlign = aligns[rng.nextInt(aligns.size)]
                val layoutDir = layoutDirs[rng.nextInt(layoutDirs.size)]
                val textDir = textDirs[rng.nextInt(textDirs.size)]
                val maxWidthPx = widths[rng.nextInt(widths.size)]

                val style =
                    baseBody.copy(
                        fontSize = fontSizeSp.sp,
                        fontWeight = fontWeights[rng.nextInt(fontWeights.size)],
                        lineHeight = lineHeights[rng.nextInt(lineHeights.size)],
                        textAlign = textAlign,
                        textDirection = textDir,
                    )
                val constraints =
                    if (textAlign == TextAlign.Start) {
                        Constraints(maxWidth = maxWidthPx)
                    } else {
                        Constraints(minWidth = maxWidthPx, maxWidth = maxWidthPx)
                    }
                val textKey =
                    if (rng.nextBoolean()) {
                        built.text
                    } else {
                        buildInlineTextWithMeta(deepCopyInlines(inlines), inlineStyle).text
                    }
                val layout =
                    measurer.measure(
                        text = textKey,
                        style = style,
                        constraints = constraints,
                        layoutDirection = layoutDir,
                    )

                if (rng.nextInt(12) == 0) {
                    cache.clear()
                }

                val actual =
                    cache.getOrComputeCodeChips(
                        layout = layout,
                        codeFontSizePx = codeFontSizePx,
                    )
                val expected = inlineCodeChips(layout, codeFontSizePx)
                assertCodeChipsMatch(expected, actual, context)
            }
        }
    }

    @Test
    fun tableColumnWidthCacheMatchesColdMeasurementAcrossMutationsAndDirections() {
        lateinit var fontFamilyResolver: FontFamily.Resolver
        lateinit var baseBody: TextStyle
        compose.setContent {
            AgentsTermTheme {
                baseBody = rememberMarkdownStyle(Color.White).body
                fontFamilyResolver = LocalFontFamilyResolver.current
            }
        }
        compose.waitForIdle()

        val baseSeed = resolveSeed(0x7AB1_E001L)
        val iterations = resolveIterations(25)
        val master = Random(baseSeed)

        val densities = listOf(1.5f, 2.625f, 3.5f)
        val fontScales = listOf(0.85f, 1.0f, 1.3f)
        val widths = listOf(280, 540, 960, 1400)
        val layoutDirs = listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)
        val paddings =
            listOf(
                PaddingValues(horizontal = 10.dp, vertical = 7.dp),
                PaddingValues(start = 24.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            )
        val paintColors = listOf(Color.White, Color.Cyan, Color.Yellow)

        for (iter in 0 until iterations) {
            val iterSeed = master.nextLong()
            val rng = Random(iterSeed)
            val inlineCache = InlineTextCache(maxEntries = 16)
            val widthCache = MarkdownTableColumnWidthCache(maxEntries = 6, maxCellEntries = 24)
            var currentTable = randomTable(rng, rowCount = rng.nextInt(1, 5))

            for (step in 0 until 28) {
                val context = "baseSeed=$baseSeed iter=$iter iterSeed=$iterSeed step=$step"
                currentTable = mutateTable(rng, currentTable)
                val availableWidthPx = widths[rng.nextInt(widths.size)]
                val densityVal = densities[rng.nextInt(densities.size)]
                val fontScaleVal = fontScales[rng.nextInt(fontScales.size)]
                val layoutDir = layoutDirs[rng.nextInt(layoutDirs.size)]
                val bodySize = if (rng.nextBoolean()) 14.sp else 17.sp
                val headerColor = paintColors[rng.nextInt(paintColors.size)]
                val borderColor = paintColors[rng.nextInt(paintColors.size)]
                val tableStyle =
                    MarkdownTableStyle(
                        headerTextStyle =
                            baseBody.copy(
                                fontSize = bodySize,
                                fontWeight = FontWeight.SemiBold,
                                color = headerColor,
                            ),
                        bodyTextStyle = baseBody.copy(fontSize = bodySize, color = headerColor),
                        headerBackground = borderColor,
                        borderColor = borderColor,
                        cellPadding = paddings[rng.nextInt(paddings.size)],
                        layoutConfig =
                            MarkdownTableLayoutConfig(
                                minColumnWidth = if (rng.nextBoolean()) 56.dp else 44.dp,
                                maxColumnWidth = if (rng.nextBoolean()) 260.dp else 200.dp,
                                scrollColumnWidth = if (rng.nextBoolean()) 180.dp else 140.dp,
                            ),
                    )
                val mdStyle =
                    MarkdownStyle(
                        textColor = headerColor,
                        mutedColor = headerColor,
                        accentColor = borderColor,
                        codeBackground = borderColor,
                        outlineColor = borderColor,
                        headerBackground = borderColor,
                        body = baseBody,
                        headings = listOf(baseBody),
                        inline =
                            InlineTextStyle(
                                codeColor = headerColor,
                                linkColor = borderColor,
                            ),
                    )

                if (rng.nextInt(15) == 0) {
                    widthCache.clear()
                    inlineCache.clear()
                }

                val densityObj = Density(densityVal, fontScaleVal)
                val tableForLookup =
                    if (rng.nextBoolean()) currentTable else copyTable(currentTable)

                val cachedWidths =
                    with(densityObj) {
                        widthCache.getOrCompute(
                            table = tableForLookup,
                            availableWidthPx = availableWidthPx,
                            density = densityVal,
                            fontScale = fontScaleVal,
                            tableStyle = tableStyle,
                            layoutDirection = layoutDir,
                        ) {
                            computeTableColumnWidths(
                                table = tableForLookup,
                                availableWidthPx = availableWidthPx,
                                style = mdStyle,
                                tableStyle = tableStyle,
                                fontFamilyResolver = fontFamilyResolver,
                                layoutDirection = layoutDir,
                                inlineCache = inlineCache,
                                columnWidthCache = widthCache,
                            )
                        }
                    }

                val coldWidths =
                    with(densityObj) {
                        computeTableColumnWidths(
                            table = currentTable,
                            availableWidthPx = availableWidthPx,
                            style = mdStyle,
                            tableStyle = tableStyle,
                            fontFamilyResolver = fontFamilyResolver,
                            layoutDirection = layoutDir,
                            inlineCache = null,
                            columnWidthCache = null,
                        )
                    }

                assertArrayEquals(
                    "$context: cached table column widths drifted from cold compute",
                    coldWidths,
                    cachedWidths,
                )
            }
        }
    }

    @Test
    fun defaultTableAndVirtualizedTableProduceIdenticalColumnWidthsAcrossMutations() {
        val tables =
            listOf(
                    """
                    | Metric | Value | Notes |
                    | :--- | ---: | :--- |
                    | p50 | 12ms | fast path |
                    | p99 | 84ms | long_identifier_that_might_wrap |
                    """
                        .trimIndent(),
                    """
                    | Col A | Col B | Col C | Col D | Col E | Col F |
                    | :--- | :---: | ---: | :--- | :--- | ---: |
                    | Pixel 9a | `412dp` | 923dp | Tensor G4 | 2.625 | 5100mAh |
                    | Galaxy S25 | `360dp` | 780dp | Snapdragon 8 Elite | 3.0 | 4000mAh |
                    """
                        .trimIndent(),
                )
                .map { MarkdownParser.parse(it).single() as MdBlock.Table }

        var activeTable by mutableStateOf(tables[0])
        var widthDp by mutableStateOf(360.dp)
        var layoutDirection by mutableStateOf(LayoutDirection.Ltr)
        val defaultCache = MarkdownTableColumnWidthCache()
        val virtualCache = MarkdownTableColumnWidthCache()

        var capturedDensity = Density(1f, 1f)
        lateinit var capturedResolver: FontFamily.Resolver
        lateinit var capturedStyle: MarkdownStyle
        lateinit var capturedTableStyle: MarkdownTableStyle
        var defaultContainerPx = 0
        var virtualContainerPx = 0

        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides layoutDirection) {
                AgentsTermTheme {
                    capturedDensity = LocalDensity.current
                    capturedResolver = LocalFontFamilyResolver.current
                    capturedStyle = rememberMarkdownStyle(Color.White)
                    capturedTableStyle = rememberMarkdownTableStyle(capturedStyle)

                    Column {
                        Box(modifier = Modifier.width(widthDp)) {
                            CompositionLocalProvider(
                                LocalMarkdownTableColumnWidthCache provides defaultCache,
                            ) {
                                MarkdownTable(
                                    table = activeTable,
                                    style = capturedStyle,
                                    tableStyle = capturedTableStyle,
                                )
                            }
                        }
                        Box(modifier = Modifier.width(widthDp)) {
                            CompositionLocalProvider(
                                LocalMarkdownTableColumnWidthCache provides virtualCache,
                            ) {
                                val row = activeTable.rows.first()
                                VirtualizedMarkdownTableRow(
                                    spec =
                                        VirtualizedTableRowSpec(
                                            table = activeTable,
                                            row = row,
                                            tableScrollKey = "t0",
                                            isHeader = false,
                                            isFirstRow = false,
                                            isLastRow = true,
                                        ),
                                    style = capturedStyle,
                                    tableStyle = capturedTableStyle,
                                )
                            }
                        }
                    }
                    with(capturedDensity) {
                        defaultContainerPx = widthDp.roundToPx()
                        virtualContainerPx = widthDp.roundToPx()
                    }
                }
            }
        }

        val configs =
            listOf(
                Triple(tables[0], 360.dp, LayoutDirection.Ltr),
                Triple(tables[1], 360.dp, LayoutDirection.Ltr),
                Triple(tables[1], 220.dp, LayoutDirection.Rtl),
                Triple(tables[0], 400.dp, LayoutDirection.Rtl),
            )
        for ((table, width, dir) in configs) {
            activeTable = table
            widthDp = width
            layoutDirection = dir
            compose.waitForIdle()

            val expected =
                with(capturedDensity) {
                    computeTableColumnWidths(
                        table = table,
                        availableWidthPx = defaultContainerPx,
                        style = capturedStyle,
                        tableStyle = capturedTableStyle,
                        fontFamilyResolver = capturedResolver,
                        layoutDirection = dir,
                        inlineCache = null,
                        columnWidthCache = null,
                    )
                }
            val fromDefault =
                defaultCache.getOrCompute(
                    table = table,
                    availableWidthPx = defaultContainerPx,
                    density = capturedDensity.density,
                    fontScale = capturedDensity.fontScale,
                    tableStyle = capturedTableStyle,
                    layoutDirection = dir,
                ) {
                    error(
                        "DefaultMarkdownTable should have populated defaultCache " +
                            "(width=$width ($defaultContainerPx px), dir=$dir)",
                    )
                }
            val fromVirtual =
                virtualCache.getOrCompute(
                    table = table,
                    availableWidthPx = virtualContainerPx,
                    density = capturedDensity.density,
                    fontScale = capturedDensity.fontScale,
                    tableStyle = capturedTableStyle,
                    layoutDirection = dir,
                ) {
                    error(
                        "VirtualizedMarkdownTableRow should have populated virtualCache " +
                            "(width=$width ($virtualContainerPx px), dir=$dir)",
                    )
                }
            assertArrayEquals(expected, fromDefault)
            assertArrayEquals(expected, fromVirtual)
        }
    }

    @Test
    fun mathLayoutCacheMatchesColdEngineAcrossEquationsAndFontSizes() {
        val equations =
            listOf(
                    "\\[ x = \\frac{-b \\pm \\sqrt{b^2 - 4ac}}{2a} \\]",
                    "\\[ \\sum_{i=1}^{n} i^2 = \\frac{n(n+1)(2n+1)}{6} \\]",
                    "\\[ \\boxed{\\begin{aligned} i\\hbar \\frac{\\partial \\psi}{\\partial t} &= \\hat{H}\\psi \\\\ E &= mc^2 \\end{aligned}} \\]",
                    "\\[ \\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix} \\vec{x} = \\hat{y} \\]",
                    "\\[ \\sqrt[3]{\\tilde{x} + \\bar{y}} + \\underbrace{a + b}_{n\\text{ terms}} \\]",
                    "\\[ \\int_{0}^{\\infty} e^{-x^2}\\,dx = \\frac{\\sqrt{\\pi}}{2} \\]",
                )
                .map { MarkdownParser.parse(it).single() as MdBlock.MathBlock }

        val baseSeed = resolveSeed(0x4A74_C4C4L)
        val iterations = resolveIterations(25)
        val master = Random(baseSeed)
        val fontSizes = listOf(28f, 36f, 42f, 54f, 64f)

        for (iter in 0 until iterations) {
            val iterSeed = master.nextLong()
            val rng = Random(iterSeed)
            val cache = MathLayoutCache(maxEntries = rng.nextInt(2, 8))

            for (step in 0 until 30) {
                val context = "baseSeed=$baseSeed iter=$iter iterSeed=$iterSeed step=$step"
                val eq = equations[rng.nextInt(equations.size)]
                val block = if (rng.nextBoolean()) eq else eq.copy()
                val fontSize = fontSizes[rng.nextInt(fontSizes.size)]
                if (rng.nextInt(14) == 0) {
                    cache.clear()
                }
                val cached = cache.getOrMeasure(block, fontSize)
                val cold = MathLayoutEngine(fontSize).layout(block.node)
                assertMathBoxesEqual(cold, cached, context)
            }
        }
    }

    @Test
    fun virtualizedCodeBlockChunkingAndSharedScrollBoundsHoldInvariants() {
        val baseSeed = resolveSeed(0xC41C_7001L)
        val iterations = resolveIterations(60)
        val master = Random(baseSeed)

        for (iter in 0 until iterations) {
            val iterSeed = master.nextLong()
            val rng = Random(iterSeed)
            val context = "baseSeed=$baseSeed iter=$iter iterSeed=$iterSeed"

            val lineCount =
                when (rng.nextInt(6)) {
                    0 -> 0
                    1 -> VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES - 1
                    2 -> VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES
                    3 -> VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES + 1
                    else -> rng.nextInt(1, 120)
                }
            val trailingNewline = rng.nextBoolean()
            val lines =
                List(lineCount) { idx ->
                    val len = rng.nextInt(0, 120)
                    buildString(len + 8) {
                        append("L$idx:")
                        repeat(len) { append('a' + (idx + it) % 26) }
                    }
                }
            val code =
                if (lineCount == 0) {
                    ""
                } else {
                    lines.joinToString("\n") + if (trailingNewline) "\n" else ""
                }
            val totalLogicalLines =
                if (trailingNewline && code.isNotEmpty()) lineCount + 1 else lineCount
            val split = splitCodeBlockIntoChunks(code)
            if (totalLogicalLines <= VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES) {
                assertNull("$context: expected null for $totalLogicalLines lines", split)
            } else {
                assertNotNull("$context: expected chunks for $totalLogicalLines lines", split)
                split!!
                assertEquals(
                    "$context: chunks must rejoin to exact code",
                    code,
                    split.chunks.joinToString("\n"),
                )
                val expectedMaxLen = lines.maxOfOrNull { it.length } ?: 0
                assertEquals(
                    "$context: longestLine length mismatch",
                    expectedMaxLen,
                    split.longestLine.length,
                )
                for (i in 0 until split.chunks.lastIndex) {
                    assertEquals(
                        "$context: non-last chunk $i must have $CODE_BLOCK_CHUNK_LINES lines",
                        CODE_BLOCK_CHUNK_LINES,
                        split.chunks[i].count { it == '\n' } + 1,
                    )
                }
            }

            // Metamorphic bounds test for SharedHorizontalScrollState
            val scrollState = SharedHorizontalScrollState()
            for (step in 0 until 40) {
                when (rng.nextInt(4)) {
                    0 -> {
                        val content = rng.nextInt(0, 1600)
                        val viewport = rng.nextInt(100, 900)
                        scrollState.updateBounds(content, viewport)
                        assertEquals(
                            (content - viewport).coerceAtLeast(0).toFloat(),
                            scrollState.maxOffsetPx,
                            0.01f,
                        )
                    }

                    1 -> {
                        val content = rng.nextInt(0, 1600)
                        val viewport = rng.nextInt(100, 900)
                        val reset = rng.nextBoolean()
                        scrollState.syncChunkBounds(content, viewport, reset = reset)
                    }

                    2 -> scrollState.scrollToPx(rng.nextFloat() * 2000f - 200f)

                    3 -> scrollState.scrollableState.dispatchRawDelta(rng.nextFloat() * 800f - 400f)
                }
                assertTrue(
                    "$context step=$step: offsetPx=${scrollState.offsetPx} out of [0, ${scrollState.maxOffsetPx}]",
                    scrollState.offsetPx >= 0f &&
                        scrollState.offsetPx <= scrollState.maxOffsetPx + 0.01f,
                )
            }
        }
    }

    private fun randomInlineList(rng: Random): List<MdInline> {
        val count = rng.nextInt(1, 6)
        return List(count) { randomInline(rng, depth = 0) }
    }

    private fun randomInline(rng: Random, depth: Int): MdInline {
        val kind = if (depth >= 2) rng.nextInt(3) else rng.nextInt(6)
        return when (kind) {
            0 -> MdInline.Text(listOf("hello ", "world", "foo_bar", "שלום").random(rng))
            1 ->
                MdInline.Code(
                    listOf(
                            "ls -la",
                            "app/src/main/java/RootViewWithoutFocusException.kt",
                            "--flag=value",
                            "",
                        )
                        .random(rng),
                )
            2 -> MdInline.LineBreak
            3 ->
                MdInline.Styled(
                    emphasis = MdEmphasis.entries.random(rng),
                    children = List(rng.nextInt(1, 3)) { randomInline(rng, depth + 1) },
                )
            4 -> {
                val targets =
                    listOf(
                        "https://example.com/path",
                        "file:///workspace/Main.kt#L12",
                        "src/Main.kt:42",
                        "javascript:alert(1)",
                        "",
                    )
                MdInline.Link(
                    target = targets.random(rng),
                    children = List(rng.nextInt(1, 3)) { randomInline(rng, depth + 1) },
                )
            }
            else -> MdInline.Text("item_${rng.nextInt(100)}")
        }
    }

    private fun deepCopyInlines(items: List<MdInline>): List<MdInline> = items.map { item ->
        when (item) {
            is MdInline.Text -> MdInline.Text(item.text)
            is MdInline.Code -> MdInline.Code(item.code)
            is MdInline.Styled -> MdInline.Styled(item.emphasis, deepCopyInlines(item.children))
            is MdInline.Link -> MdInline.Link(item.target, deepCopyInlines(item.children))
            is MdInline.Image -> MdInline.Image(item.target, item.alt)
            is MdInline.FootnoteRef -> MdInline.FootnoteRef(item.label, item.index)
            MdInline.LineBreak -> MdInline.LineBreak
        }
    }

    private fun randomTable(rng: Random, rowCount: Int): MdBlock.Table {
        val cols = rng.nextInt(2, 6)
        val alignments = List(cols) { MdAlign.entries.random(rng) }
        val header = MdTableRow(List(cols) { col -> listOf(MdInline.Text("H_$col")) })
        val rows =
            List(rowCount) { row ->
                MdTableRow(
                    List(cols) { col ->
                        if (rng.nextBoolean()) {
                            listOf(MdInline.Text("cell_${row}_$col"))
                        } else {
                            listOf(MdInline.Code("code_${row}_$col"))
                        }
                    },
                )
            }
        return MdBlock.Table(alignments = alignments, header = header, rows = rows)
    }

    private fun mutateTable(rng: Random, table: MdBlock.Table): MdBlock.Table {
        return when (rng.nextInt(4)) {
            0 -> randomTable(rng, rowCount = rng.nextInt(1, 5))
            1 -> {
                val cols = table.header.cells.size
                val extraRow =
                    MdTableRow(
                        List(cols) { col ->
                            listOf(MdInline.Text("appended_${table.rows.size}_$col"))
                        },
                    )
                table.copy(rows = table.rows + extraRow)
            }
            2 -> {
                if (table.rows.isEmpty()) return table
                val idx = rng.nextInt(table.rows.size)
                val cols = table.header.cells.size
                val editedRow =
                    MdTableRow(
                        List(cols) { col ->
                            listOf(MdInline.Text("edited_${rng.nextInt(1000)}_$col"))
                        },
                    )
                val updated = table.rows.toMutableList().also { it[idx] = editedRow }
                table.copy(rows = updated)
            }
            else -> table
        }
    }

    private fun copyTable(table: MdBlock.Table): MdBlock.Table =
        MdBlock.Table(
            alignments = table.alignments.toList(),
            header = MdTableRow(table.header.cells.map(::deepCopyInlines)),
            rows = table.rows.map { row -> MdTableRow(row.cells.map(::deepCopyInlines)) },
        )

    private fun assertBuiltInlineTextEquals(
        expected: BuiltInlineText,
        actual: BuiltInlineText,
        context: String,
    ) {
        assertEquals("$context: hasCode", expected.hasCode, actual.hasCode)
        assertEquals("$context: text", expected.text.text, actual.text.text)
        assertEquals("$context: spanStyles", expected.text.spanStyles, actual.text.spanStyles)
        assertEquals(
            "$context: paragraphStyles",
            expected.text.paragraphStyles,
            actual.text.paragraphStyles,
        )
        assertEquals(
            "$context: INLINE_CODE_TAG",
            expected.text.getStringAnnotations(INLINE_CODE_TAG, 0, expected.text.length),
            actual.text.getStringAnnotations(INLINE_CODE_TAG, 0, actual.text.length),
        )
        val expLinks = expected.text.getLinkAnnotations(0, expected.text.length)
        val actLinks = actual.text.getLinkAnnotations(0, actual.text.length)
        assertEquals("$context: link count", expLinks.size, actLinks.size)
        for (i in expLinks.indices) {
            assertEquals("$context: link[$i].start", expLinks[i].start, actLinks[i].start)
            assertEquals("$context: link[$i].end", expLinks[i].end, actLinks[i].end)
            assertEquals(
                "$context: link[$i].styles",
                expLinks[i].item.styles,
                actLinks[i].item.styles,
            )
            assertEquals(
                "$context: link[$i].class",
                expLinks[i].item::class,
                actLinks[i].item::class,
            )
            if (expLinks[i].item is LinkAnnotation.Url) {
                assertEquals(
                    (expLinks[i].item as LinkAnnotation.Url).url,
                    (actLinks[i].item as LinkAnnotation.Url).url,
                )
            } else if (expLinks[i].item is LinkAnnotation.Clickable) {
                assertEquals(
                    (expLinks[i].item as LinkAnnotation.Clickable).tag,
                    (actLinks[i].item as LinkAnnotation.Clickable).tag,
                )
            }
        }
    }

    private fun assertCodeChipsMatch(
        expected: List<CodeChip>,
        actual: List<CodeChip>,
        context: String,
    ) {
        assertEquals("$context: chip count", expected.size, actual.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            assertEquals("$context: chip[$i].openStart", e.openStart, a.openStart)
            assertEquals("$context: chip[$i].openEnd", e.openEnd, a.openEnd)
            assertEquals("$context: chip[$i].left", e.rect.left, a.rect.left, 0.01f)
            assertEquals("$context: chip[$i].top", e.rect.top, a.rect.top, 0.01f)
            assertEquals("$context: chip[$i].right", e.rect.right, a.rect.right, 0.01f)
            assertEquals("$context: chip[$i].bottom", e.rect.bottom, a.rect.bottom, 0.01f)
        }
    }

    private fun assertMathBoxesEqual(expected: MathBox, actual: MathBox, context: String) {
        assertEquals("$context: class", expected::class, actual::class)
        assertEquals("$context: width", expected.width, actual.width, 0.01f)
        assertEquals("$context: ascent", expected.ascent, actual.ascent, 0.01f)
        assertEquals("$context: descent", expected.descent, actual.descent, 0.01f)
        assertEquals("$context: visualAscent", expected.visualAscent, actual.visualAscent, 0.01f)
        when {
            expected is MathBox.Glyph && actual is MathBox.Glyph -> {
                assertEquals("$context: glyph.text", expected.text, actual.text)
                assertEquals("$context: glyph.font", expected.font, actual.font)
                assertEquals(
                    "$context: glyph.textSizePx",
                    expected.textSizePx,
                    actual.textSizePx,
                    0.01f,
                )
                assertEquals(
                    "$context: glyph.drawOffsetX",
                    expected.drawOffsetX,
                    actual.drawOffsetX,
                    0.01f,
                )
            }

            expected is MathBox.HorizontalRule && actual is MathBox.HorizontalRule -> {
                assertEquals(expected.thickness, actual.thickness, 0.01f)
                assertEquals(expected.yOffsetFromBaseline, actual.yOffsetFromBaseline, 0.01f)
            }

            expected is MathBox.StrokedPath && actual is MathBox.StrokedPath -> {
                assertEquals(expected.strokeWidth, actual.strokeWidth, 0.01f)
                val eb = RectF()
                val ab = RectF()
                @Suppress("DEPRECATION") expected.path.computeBounds(eb, true)
                @Suppress("DEPRECATION") actual.path.computeBounds(ab, true)
                assertEquals(eb.left, ab.left, 0.01f)
                assertEquals(eb.top, ab.top, 0.01f)
                assertEquals(eb.right, ab.right, 0.01f)
                assertEquals(eb.bottom, ab.bottom, 0.01f)
            }

            expected is MathBox.FilledPath && actual is MathBox.FilledPath -> {
                val eb = RectF()
                val ab = RectF()
                @Suppress("DEPRECATION") expected.path.computeBounds(eb, true)
                @Suppress("DEPRECATION") actual.path.computeBounds(ab, true)
                assertEquals(eb.left, ab.left, 0.01f)
                assertEquals(eb.top, ab.top, 0.01f)
                assertEquals(eb.right, ab.right, 0.01f)
                assertEquals(eb.bottom, ab.bottom, 0.01f)
            }

            expected is MathBox.BorderRect && actual is MathBox.BorderRect ->
                assertEquals(expected.strokeWidth, actual.strokeWidth, 0.01f)

            expected is MathBox.Container && actual is MathBox.Container -> {
                assertEquals("$context: child count", expected.children.size, actual.children.size)
                for (i in expected.children.indices) {
                    val ec = expected.children[i]
                    val ac = actual.children[i]
                    assertEquals("$context: child[$i].dx", ec.dx, ac.dx, 0.01f)
                    assertEquals("$context: child[$i].dy", ec.dy, ac.dy, 0.01f)
                    assertMathBoxesEqual(ec.box, ac.box, "$context[$i]")
                }
            }
        }
    }

    private companion object {
        const val DEFAULT_SEED = 0x5EED_C4C4L
        const val DEFAULT_ITERATIONS = 30
    }
}
