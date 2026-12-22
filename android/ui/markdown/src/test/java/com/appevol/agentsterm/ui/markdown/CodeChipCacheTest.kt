package com.appevol.agentsterm.ui.markdown

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color as AndroidColor
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Tests for [InlineTextCache]'s LRU code-chip cache, [inlineCodeChips] bounds accuracy, and
 * [MarkdownInlineText]'s non-snapshot-state chip holder across first-frame draws, streaming
 * updates, width/font-size invalidations, and LazyColumn-style dispose/recycle cycles.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h900dp-420dpi")
class CodeChipCacheTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val inlineStyle = InlineTextStyle(codeColor = Color.Blue, linkColor = Color.Blue)

    /**
     * Reference implementation using `getBoundingBox` to verify pixel-accurate fast-path parity.
     */
    private fun referenceInlineCodeChips(
        layout: TextLayoutResult,
        codeFontSizePx: Float,
    ): List<CodeChip> {
        val text = layout.layoutInput.text
        val chips = mutableListOf<CodeChip>()
        for (range in text.getStringAnnotations(INLINE_CODE_TAG, 0, text.length)) {
            if (range.end <= range.start) continue
            val firstLine = layout.getLineForOffset(range.start)
            val lastLine = layout.getLineForOffset(range.end - 1)
            for (line in firstLine..lastLine) {
                val from = maxOf(range.start, layout.getLineStart(line))
                val to = minOf(range.end, layout.getLineEnd(line, visibleEnd = true))
                if (to <= from) continue
                val first = layout.getBoundingBox(from)
                val last = layout.getBoundingBox(to - 1)
                val baseline = layout.getLineBaseline(line)
                chips.add(
                    CodeChip(
                        rect =
                            Rect(
                                left = minOf(first.left, last.left),
                                top = baseline - codeFontSizePx * 1.02f,
                                right = maxOf(first.right, last.right),
                                bottom = baseline + codeFontSizePx * 0.3f,
                            ),
                        openStart = from > range.start,
                        openEnd = to < range.end,
                    ),
                )
            }
        }
        return chips
    }

    private fun assertChipsMatch(expected: List<CodeChip>, actual: List<CodeChip>, label: String) {
        assertEquals("$label: chip count", expected.size, actual.size)
        for (i in expected.indices) {
            val e = expected[i]
            val a = actual[i]
            assertEquals("$label[$i].openStart", e.openStart, a.openStart)
            assertEquals("$label[$i].openEnd", e.openEnd, a.openEnd)
            assertEquals("$label[$i].left", e.rect.left, a.rect.left, 0.01f)
            assertEquals("$label[$i].top", e.rect.top, a.rect.top, 0.01f)
            assertEquals("$label[$i].right", e.rect.right, a.rect.right, 0.01f)
            assertEquals("$label[$i].bottom", e.rect.bottom, a.rect.bottom, 0.01f)
        }
    }

    private fun parseParagraph(markdown: String): List<MdInline> =
        (MarkdownParser.parse(markdown).single() as MdBlock.Paragraph).content

    private fun captureCodeBackgroundPixelCount(tag: String, codeBackgroundArgb: Int): Int {
        val bounds = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val view = compose.activity.window.decorView
        val full = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(full)) }
        val offset = IntArray(2)
        compose.runOnUiThread {
            compose.activity
                .findViewById<android.view.View>(android.R.id.content)
                .getLocationInWindow(offset)
        }
        val left = (offset[0] + bounds.left.toInt()).coerceAtLeast(0)
        val top = (offset[1] + bounds.top.toInt()).coerceAtLeast(0)
        val width = bounds.width.toInt().coerceAtMost(full.width - left).coerceAtLeast(1)
        val height = bounds.height.toInt().coerceAtMost(full.height - top).coerceAtLeast(1)
        val pixels = IntArray(width * height)
        full.getPixels(pixels, 0, width, left, top, width, height)
        return pixels.count { px ->
            abs(AndroidColor.red(px) - AndroidColor.red(codeBackgroundArgb)) <= 6 &&
                abs(AndroidColor.green(px) - AndroidColor.green(codeBackgroundArgb)) <= 6 &&
                abs(AndroidColor.blue(px) - AndroidColor.blue(codeBackgroundArgb)) <= 6
        }
    }

    @Test
    fun inlineCodeChipsMatchReferenceAcrossSingleLineWrappedHardBreakAlignedAndBidi() {
        lateinit var measurer: TextMeasurer
        lateinit var baseBody: TextStyle
        var codeFontSizePx = 0f
        compose.setContent {
            AgentsTermTheme {
                val mdStyle = rememberMarkdownStyle(Color.White)
                baseBody = mdStyle.body
                measurer = rememberTextMeasurer()
                codeFontSizePx =
                    with(LocalDensity.current) { baseBody.fontSize.toPx() * INLINE_CODE_EM }
            }
        }
        compose.waitForIdle()

        data class Case(
            val label: String,
            val markdown: String,
            val maxWidthPx: Int,
            val textAlign: TextAlign = TextAlign.Start,
            val layoutDirection: LayoutDirection = LayoutDirection.Ltr,
            val textDirection: TextDirection = TextDirection.Unspecified,
            val expectWrapped: Boolean = false,
        )

        val cases =
            listOf(
                Case("single-line-middle", "Run `ls -la` then `pwd` now.", maxWidthPx = 900),
                Case(
                    "multi-span-same-line",
                    "Flags: `-a`, `-b`, `--verbose`, `--json`, and `--dry-run`.",
                    maxWidthPx = 900,
                ),
                Case("pure-code-only", "`only_inline_code`", maxWidthPx = 900),
                Case(
                    "non-ascii-ltr-punctuation",
                    "Switch `Tab A` ↔ `Tab B` — `fast_path`… · `ok`",
                    maxWidthPx = 900,
                ),
                Case("single-line-end", "Check `inline_code_end`", maxWidthPx = 900),
                Case("single-line-start", "`start_code` followed by text", maxWidthPx = 900),
                Case(
                    label = "wrapped-long-identifier",
                    markdown =
                        "Inspect `app/src/main/java/com/appevol/agentsterm/RootViewWithoutFocusException.kt` carefully.",
                    maxWidthPx = 360,
                    expectWrapped = true,
                ),
                Case(
                    label = "wrapped-multi-word-code",
                    markdown = "Run `python3 app_state_cli/app_state_cli.py status --verbose` now.",
                    maxWidthPx = 320,
                    expectWrapped = true,
                ),
                Case(
                    label = "hard-line-break",
                    markdown = "First `chip_one`  \nSecond `chip_two`",
                    maxWidthPx = 900,
                ),
                Case(
                    label = "center-aligned",
                    markdown = "Centered `code_chip` line",
                    maxWidthPx = 700,
                    textAlign = TextAlign.Center,
                ),
                Case(
                    label = "end-aligned",
                    markdown = "Right `code_chip` line",
                    maxWidthPx = 700,
                    textAlign = TextAlign.End,
                ),
                Case(
                    label = "rtl-code-in-ltr-paragraph",
                    markdown = "See `שלום` and `abc שלום xyz` here.",
                    maxWidthPx = 900,
                ),
                Case(
                    label = "ltr-code-in-rtl-paragraph",
                    markdown = "שלום `inline_code` עולם",
                    maxWidthPx = 900,
                    layoutDirection = LayoutDirection.Rtl,
                ),
                Case(
                    label = "ascii-code-in-explicit-rtl-text-direction",
                    markdown = "Run `ascii_rtl_dir` now.",
                    maxWidthPx = 900,
                    textDirection = TextDirection.Rtl,
                ),
                Case(
                    label = "bidi-control-and-emoji-fallback",
                    markdown = "Status \u200F`bidi_mark` and 🚀 `emoji_chip` ok.",
                    maxWidthPx = 900,
                ),
            )

        for (case in cases) {
            val text = buildInlineText(parseParagraph(case.markdown), inlineStyle)
            val layout =
                measurer.measure(
                    text = text,
                    style =
                        baseBody.copy(
                            textAlign = case.textAlign,
                            textDirection = case.textDirection,
                        ),
                    constraints =
                        if (case.textAlign == TextAlign.Start) {
                            Constraints(maxWidth = case.maxWidthPx)
                        } else {
                            Constraints(minWidth = case.maxWidthPx, maxWidth = case.maxWidthPx)
                        },
                    layoutDirection = case.layoutDirection,
                )
            val actual = inlineCodeChips(layout, codeFontSizePx)
            val expected = referenceInlineCodeChips(layout, codeFontSizePx)
            assertTrue("${case.label}: expected non-empty chips", actual.isNotEmpty())
            assertChipsMatch(expected, actual, case.label)
            if (case.expectWrapped) {
                assertTrue(
                    "${case.label}: expected wrapped chip with openEnd=true, got $actual",
                    actual.any { it.openEnd } && actual.any { it.openStart },
                )
                assertTrue(
                    "${case.label}: every chip piece must have positive width, got $actual",
                    actual.all { it.rect.width > 0f && it.rect.height > 0f },
                )
            }
        }
    }

    @Test
    fun codeChipCacheReusesInvalidatesAndEvictsLru() {
        lateinit var measurer: TextMeasurer
        lateinit var baseBody: TextStyle
        var font16Px = 0f
        var font22Px = 0f
        compose.setContent {
            AgentsTermTheme {
                val mdStyle = rememberMarkdownStyle(Color.White)
                baseBody = mdStyle.body
                measurer = rememberTextMeasurer()
                with(LocalDensity.current) {
                    font16Px = 16.sp.toPx() * INLINE_CODE_EM
                    font22Px = 22.sp.toPx() * INLINE_CODE_EM
                }
            }
        }
        compose.waitForIdle()

        val cache = InlineTextCache(maxEntries = 10, maxChipEntries = 2)
        val contentA =
            parseParagraph(
                "Run `python3 script.py --flag value` and [docs](https://example.com) here.",
            )
        val contentB = parseParagraph("Check `another_code_span` too.")
        val textA1 = cache.getOrBuild(contentA, inlineStyle).text
        val textARecreated =
            buildInlineText(
                contentA,
                inlineStyle,
                linkHandler = MarkdownLinkHandler { _, _ -> },
            )
        val textAStrippedAnnotations =
            AnnotatedString(textA1.text, textA1.spanStyles, textA1.paragraphStyles)
        val textB = cache.getOrBuild(contentB, inlineStyle).text

        val style16 = baseBody.copy(fontSize = 16.sp)
        val style22 = baseBody.copy(fontSize = 22.sp)

        val layoutA1Wide =
            measurer.measure(textA1, style16, constraints = Constraints(maxWidth = 900))
        val layoutA1Narrow =
            measurer.measure(textA1, style16, constraints = Constraints(maxWidth = 300))
        val layoutA1LargeFont =
            measurer.measure(textA1, style22, constraints = Constraints(maxWidth = 900))
        val layoutARecreatedWide =
            measurer.measure(textARecreated, style16, constraints = Constraints(maxWidth = 900))
        val layoutAStrippedWide =
            measurer.measure(
                textAStrippedAnnotations,
                style16,
                constraints = Constraints(maxWidth = 900),
            )
        val layoutBWide =
            measurer.measure(textB, style16, constraints = Constraints(maxWidth = 900))

        // First call computes and caches.
        val chipsA1Wide = cache.getOrComputeCodeChips(layoutA1Wide, font16Px)
        assertEquals(1, cache.chipBuildCount)
        assertSame(chipsA1Wide, cache.getOrComputeCodeChips(layoutA1Wide, font16Px))
        assertEquals(1, cache.chipBuildCount)

        // Direct lookup hits without incrementing build count.
        val key16 = CodeChipLayoutKey.from(layoutA1Wide, font16Px)
        assertSame(chipsA1Wide, cache.getCodeChips(textA1, layoutA1Wide.size.width, key16))
        assertNull(cache.getCodeChips(textA1, layoutA1Wide.size.width + 1, key16))

        // Width change invalidates (even for the exact same AnnotatedString instance).
        val chipsA1Narrow = cache.getOrComputeCodeChips(layoutA1Narrow, font16Px)
        assertNotSame(chipsA1Wide, chipsA1Narrow)
        assertNotEquals(chipsA1Wide, chipsA1Narrow)
        assertEquals(2, cache.chipBuildCount)

        // Touch A1Wide so A1Narrow becomes LRU, then insert A1LargeFont to evict A1Narrow.
        assertSame(chipsA1Wide, cache.getOrComputeCodeChips(layoutA1Wide, font16Px))
        val chipsA1LargeFont = cache.getOrComputeCodeChips(layoutA1LargeFont, font22Px)
        assertNotSame(chipsA1Wide, chipsA1LargeFont)
        assertEquals(3, cache.chipBuildCount)

        // A1Wide survived LRU eviction; A1Narrow was evicted and recomputes.
        assertSame(chipsA1Wide, cache.getOrComputeCodeChips(layoutA1Wide, font16Px))
        assertEquals(3, cache.chipBuildCount)

        // Recreated structurally equal AnnotatedString (even with a different link listener) hits!
        assertNotSame(textA1, textARecreated)
        val chipsARecreated = cache.getOrComputeCodeChips(layoutARecreatedWide, font16Px)
        assertSame(chipsA1Wide, chipsARecreated)
        assertEquals(3, cache.chipBuildCount)

        cache.getOrComputeCodeChips(layoutA1Narrow, font16Px)
        assertEquals(4, cache.chipBuildCount)

        // AnnotatedString missing INLINE_CODE_TAG annotations misses (never returns stale chips).
        val chipsStripped = cache.getOrComputeCodeChips(layoutAStrippedWide, font16Px)
        assertTrue(chipsStripped.isEmpty())
        assertEquals(5, cache.chipBuildCount)

        // Different text caches cleanly, and clear() evicts everything.
        val chipsB = cache.getOrComputeCodeChips(layoutBWide, font16Px)
        assertEquals(6, cache.chipBuildCount)
        cache.clear()
        val chipsBRebuilt = cache.getOrComputeCodeChips(layoutBWide, font16Px)
        assertNotSame(chipsB, chipsBRebuilt)
        assertEquals(7, cache.chipBuildCount)
    }

    @Test
    fun markdownInlineTextCachesChipsAcrossRecyclesAndInvalidatesOnWidthAndFontSizeChange() {
        val cache = InlineTextCache()
        val paragraph =
            parseParagraph(
                "Check [PR #11](https://example.com/11) with `inline_code_chip_recycling_test` and `second_chip` here.",
            )
        var visible by mutableStateOf(true)
        var widthDp by mutableStateOf(360.dp)
        var fontSizeSp by mutableStateOf(16.sp)
        var tick by mutableIntStateOf(0)

        compose.setContent {
            CompositionLocalProvider(LocalInlineTextCache provides cache) {
                AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                    val mdStyle = rememberMarkdownStyle(Color.White)
                    // Read tick to force recomposition without changing text/width/font.
                    val activeTag = "host-$tick"
                    Box(Modifier.testTag(activeTag).width(widthDp)) {
                        if (visible) {
                            MarkdownInlineText(
                                content = paragraph,
                                textStyle = mdStyle.body.copy(fontSize = fontSizeSp),
                                style = mdStyle,
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        assertEquals(1, cache.buildCount)
        assertEquals(1, cache.chipBuildCount)

        // Unrelated recomposition does not recompute chips.
        tick++
        compose.waitForIdle()
        assertEquals(1, cache.chipBuildCount)

        // Simulating LazyColumn scroll-offscreen dispose and scroll-back recycle hits O(1) cache.
        visible = false
        compose.waitForIdle()
        visible = true
        compose.waitForIdle()
        assertEquals(1, cache.buildCount)
        assertEquals(1, cache.chipBuildCount)

        // Width change invalidates and recomputes chips; returning to original width hits cache.
        widthDp = 180.dp
        compose.waitForIdle()
        assertEquals(2, cache.chipBuildCount)
        widthDp = 360.dp
        compose.waitForIdle()
        assertEquals(2, cache.chipBuildCount)

        // Font size change invalidates and recomputes chips; returning to original font hits cache.
        fontSizeSp = 20.sp
        compose.waitForIdle()
        assertEquals(3, cache.chipBuildCount)
        fontSizeSp = 16.sp
        compose.waitForIdle()
        assertEquals(3, cache.chipBuildCount)
    }

    @Test
    fun markdownInlineTextDrawsChipsOnFirstFrameStreamingUpdatesAndRecycledCacheHit() {
        val cache = InlineTextCache()
        val initialContent = parseParagraph("Run `ls` now.")
        val streamedContent =
            parseParagraph("Run `ls -la --color=always` and `git status --short` now.")
        var content by mutableStateOf(initialContent)
        var visible by mutableStateOf(true)
        var codeBackgroundArgb = 0

        compose.setContent {
            CompositionLocalProvider(LocalInlineTextCache provides cache) {
                AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                    codeBackgroundArgb = MaterialTheme.colorScheme.surfaceContainerHighest.toArgb()
                    val mdStyle = rememberMarkdownStyle(MaterialTheme.colorScheme.onSurface)
                    Box(
                        Modifier.testTag("stream-host")
                            .width(360.dp)
                            .background(MaterialTheme.colorScheme.background)
                            .padding(16.dp),
                    ) {
                        if (visible) {
                            MarkdownInlineText(
                                content = content,
                                textStyle = mdStyle.body,
                                style = mdStyle,
                            )
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        // First frame draws chips immediately without needing a snapshot-state invalidation.
        val initialChipPixels = captureCodeBackgroundPixelCount("stream-host", codeBackgroundArgb)
        assertTrue(
            "Expected code chip background pixels on first frame, got $initialChipPixels",
            initialChipPixels > 50,
        )
        assertEquals(1, cache.chipBuildCount)

        // Streaming update draws the larger chip set immediately on the updated frame.
        content = streamedContent
        compose.waitForIdle()
        val streamedChipPixels = captureCodeBackgroundPixelCount("stream-host", codeBackgroundArgb)
        assertTrue(
            "Expected more chip pixels after streaming update ($streamedChipPixels vs $initialChipPixels)",
            streamedChipPixels > initialChipPixels * 2,
        )
        assertEquals(2, cache.chipBuildCount)

        // Dispose & re-enter (recycle): hits chip cache (no recompute) AND still paints chips!
        visible = false
        compose.waitForIdle()
        visible = true
        compose.waitForIdle()
        val recycledChipPixels = captureCodeBackgroundPixelCount("stream-host", codeBackgroundArgb)
        assertEquals(2, cache.chipBuildCount)
        assertEquals(
            "Recycled composable hitting cache must paint identical chip pixels",
            streamedChipPixels,
            recycledChipPixels,
        )
    }
}
