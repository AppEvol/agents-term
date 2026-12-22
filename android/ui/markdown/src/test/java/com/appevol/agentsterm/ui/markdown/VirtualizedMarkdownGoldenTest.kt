package com.appevol.agentsterm.ui.markdown

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ActivityScenario
import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.testing.RepoTestInput
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.markdown.MarkdownGoldenTest.Viewport
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Golden image tests for virtualized Markdown table rows and chunked code blocks.
 *
 * Captures both complete un-scrolled documents (matching the monolithic `tables.md` layout and
 * multi-chunk code block card appearance across themes and widths) and horizontally scrolled states
 * to verify lockstep scrolling, divider alignment, and sliced card border rendering.
 *
 * To record new golden images after an intentional visual change:
 *
 *     gradle :ui-markdown:testDebugUnitTest --tests '*VirtualizedMarkdownGoldenTest*' -Pgoldens=record
 */
@RunWith(ParameterizedRobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class VirtualizedMarkdownGoldenTest(
    private val scenario: Scenario,
    private val viewport: Viewport,
) {
    enum class Scenario(val filePrefix: String, val scrollFraction: Float = 0f) {
        VIRTUALIZED_TABLES("virtualized_tables"),
        VIRTUALIZED_TABLES_SCROLLED("virtualized_tables_scrolled", scrollFraction = 0.6f),
        VIRTUALIZED_CODE_BLOCK("virtualized_code_block"),
        VIRTUALIZED_CODE_BLOCK_SCROLLED("virtualized_code_block_scrolled", scrollFraction = 0.5f),
        VIRTUALIZED_DIFF_BLOCK("virtualized_diff_block"),
    }

    @get:Rule val compose = createEmptyComposeRule()

    @Test
    fun matchesGolden() {
        RuntimeEnvironment.setQualifiers(
            "w${viewport.widthDp}dp-h${WINDOW_HEIGHT_DP}dp-${viewport.dpi}dpi",
        )
        RuntimeEnvironment.setFontScale(viewport.fontScale)
        val scrollState = SharedHorizontalScrollState()

        ActivityScenario.launch(ComponentActivity::class.java).use { activityScenario ->
            activityScenario.onActivity { activity ->
                activity.setContent {
                    AgentsTermTheme(theme = viewport.theme) {
                        val scrollStore = remember { SharedHorizontalScrollStore() }
                        CompositionLocalProvider(
                            LocalSharedHorizontalScrollStore provides scrollStore,
                        ) {
                            Box(
                                Modifier.testTag(ROOT_TAG)
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.background)
                                    .padding(16.dp),
                            ) {
                                when (scenario) {
                                    Scenario.VIRTUALIZED_TABLES ->
                                        VirtualizedTablesDocument(
                                            markdown = loadTablesSample(),
                                            scrollStateOverride = null,
                                        )

                                    Scenario.VIRTUALIZED_TABLES_SCROLLED ->
                                        VirtualizedWideTableOnly(
                                            markdown = loadTablesSample(),
                                            scrollState = scrollState,
                                        )

                                    Scenario.VIRTUALIZED_CODE_BLOCK,
                                    Scenario.VIRTUALIZED_CODE_BLOCK_SCROLLED ->
                                        VirtualizedSampleCodeBlock(
                                            language = "kotlin",
                                            code = SAMPLE_LONG_CODE,
                                            scrollState = scrollState,
                                        )

                                    Scenario.VIRTUALIZED_DIFF_BLOCK ->
                                        VirtualizedSampleCodeBlock(
                                            language = "diff",
                                            code = SAMPLE_LONG_DIFF,
                                            scrollState = scrollState,
                                        )
                                }
                            }
                        }
                    }
                }
            }
            compose.waitForIdle()
            if (scenario.scrollFraction > 0f) {
                assertTrue(
                    "Expected positive horizontal scroll range for $scenario",
                    scrollState.maxOffsetPx > 0f,
                )
                compose.runOnUiThread {
                    scrollState.scrollToPx(scrollState.maxOffsetPx * scenario.scrollFraction)
                }
                compose.waitForIdle()
            }
            compose
                .onNodeWithTag(ROOT_TAG)
                .captureRoboImage(
                    TestIo.repoFile(
                        RepoTestInput.UI_MARKDOWN_SNAPSHOTS,
                        "markdown/${scenario.filePrefix}__${viewport.name.lowercase()}.png",
                    ),
                )
        }
    }

    private fun loadTablesSample(): String =
        checkNotNull(javaClass.getResource("/markdown-samples/tables.md")) {
                "no sample tables.md"
            }
            .readText()

    companion object {
        private const val ROOT_TAG = "virtualized-markdown-golden-root"
        private const val WINDOW_HEIGHT_DP = 3000

        private val tableViewports =
            listOf(
                Viewport.COMPACT_320,
                Viewport.PIXEL_412,
                Viewport.PIXEL_412_LIGHT,
                Viewport.PIXEL_412_HACKING_90S,
                Viewport.PIXEL_412_COMIC,
                Viewport.PIXEL_412_LARGE_FONT,
            )

        private val codeBlockViewports =
            listOf(
                Viewport.PIXEL_412,
                Viewport.PIXEL_412_LIGHT,
                Viewport.PIXEL_412_HACKING_90S,
                Viewport.PIXEL_412_COMIC,
                Viewport.PIXEL_412_LARGE_FONT,
            )

        private val scrolledViewports =
            listOf(
                Viewport.PIXEL_412,
                Viewport.PIXEL_412_LIGHT,
            )

        @JvmStatic
        @ParameterizedRobolectricTestRunner.Parameters(name = "{0} on {1}")
        fun parameters(): List<Array<Any>> = buildList {
            tableViewports.forEach { add(arrayOf(Scenario.VIRTUALIZED_TABLES, it)) }
            scrolledViewports.forEach { add(arrayOf(Scenario.VIRTUALIZED_TABLES_SCROLLED, it)) }
            codeBlockViewports.forEach { add(arrayOf(Scenario.VIRTUALIZED_CODE_BLOCK, it)) }
            scrolledViewports.forEach { add(arrayOf(Scenario.VIRTUALIZED_CODE_BLOCK_SCROLLED, it)) }
            scrolledViewports.forEach { add(arrayOf(Scenario.VIRTUALIZED_DIFF_BLOCK, it)) }
        }
    }
}

@Composable
private fun VirtualizedTablesDocument(
    markdown: String,
    scrollStateOverride: SharedHorizontalScrollState?,
) {
    val style = rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
    val blocks = remember(markdown) { MarkdownParser.parse(markdown) }
    Column(modifier = Modifier.fillMaxWidth()) {
        blocks.forEachIndexed { index, block ->
            if (index > 0) Spacer(Modifier.height(10.dp))
            if (block is MdBlock.Table && block.header.cells.isNotEmpty()) {
                val scrollKey = "golden_table_$index"
                val totalRows = 1 + block.rows.size
                VirtualizedMarkdownTableRow(
                    spec =
                        VirtualizedTableRowSpec(
                            table = block,
                            row = block.header,
                            tableScrollKey = scrollKey,
                            isHeader = true,
                            isFirstRow = true,
                            isLastRow = totalRows == 1,
                        ),
                    style = style,
                    scrollStateOverride = scrollStateOverride,
                )
                block.rows.forEachIndexed { rowIdx, row ->
                    VirtualizedMarkdownTableRow(
                        spec =
                            VirtualizedTableRowSpec(
                                table = block,
                                row = row,
                                tableScrollKey = scrollKey,
                                isHeader = false,
                                isFirstRow = false,
                                isLastRow = rowIdx == block.rows.lastIndex,
                            ),
                        style = style,
                        scrollStateOverride = scrollStateOverride,
                    )
                }
            } else {
                VirtualizedMarkdownBlock(
                    block = block,
                    isFirst = index == 0,
                    style = style,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun VirtualizedWideTableOnly(
    markdown: String,
    scrollState: SharedHorizontalScrollState,
) {
    val style = rememberMarkdownStyle(textColor = MaterialTheme.colorScheme.onSurface)
    val wideTable =
        remember(markdown) {
            MarkdownParser.parse(markdown).filterIsInstance<MdBlock.Table>().last()
        }
    Column(modifier = Modifier.fillMaxWidth()) {
        VirtualizedMarkdownTableRow(
            spec =
                VirtualizedTableRowSpec(
                    table = wideTable,
                    row = wideTable.header,
                    tableScrollKey = "wide_scrolled",
                    isHeader = true,
                    isFirstRow = true,
                    isLastRow = wideTable.rows.isEmpty(),
                ),
            style = style,
            scrollStateOverride = scrollState,
        )
        wideTable.rows.forEachIndexed { rowIdx, row ->
            VirtualizedMarkdownTableRow(
                spec =
                    VirtualizedTableRowSpec(
                        table = wideTable,
                        row = row,
                        tableScrollKey = "wide_scrolled",
                        isHeader = false,
                        isFirstRow = false,
                        isLastRow = rowIdx == wideTable.rows.lastIndex,
                    ),
                style = style,
                scrollStateOverride = scrollState,
            )
        }
    }
}

@Composable
private fun VirtualizedSampleCodeBlock(
    language: String,
    code: String,
    scrollState: SharedHorizontalScrollState,
) {
    val chunks =
        remember(code) {
            checkNotNull(splitCodeBlockIntoChunks(code)) {
                "Expected sample code block to exceed virtualization threshold"
            }
        }
    Column(modifier = Modifier.fillMaxWidth()) {
        VirtualizedCodeBlockHeader(language = language, fullCode = code)
        chunks.chunks.forEachIndexed { chunkIndex, chunkText ->
            VirtualizedCodeBlockChunk(
                spec =
                    VirtualizedCodeBlockChunkSpec(
                        text = chunkText,
                        longestLine = chunks.longestLine,
                        blockScrollKey = "golden_code_block_$language",
                        isFirstChunk = chunkIndex == 0,
                        isLastChunk = chunkIndex == chunks.chunks.lastIndex,
                        language = language,
                    ),
                scrollStateOverride = scrollState,
            )
        }
    }
}

private val SAMPLE_LONG_DIFF =
    """
    diff --git a/android/ui/markdown/CodeBlockCard.kt b/android/ui/markdown/CodeBlockCard.kt
    --- a/android/ui/markdown/CodeBlockCard.kt
    +++ b/android/ui/markdown/CodeBlockCard.kt
    @@ -40,12 +40,15 @@ fun CodeBlockCard(language: String, code: String) {
     val clipboard = LocalClipboardManager.current
     var copied by remember { mutableStateOf(false) }
    -val highlighted = applyPlainTextSearchHighlight(code, searchHighlight, leafKey)
    +val syntaxPalette = rememberCodeSyntaxPalette()
    +val syntax = highlightCode(code, language, syntaxPalette)
    +val highlighted = applyAnnotatedSearchHighlight(syntax.text, searchHighlight, leafKey)
     // Preserve existing copy action
     IconButton(onClick = { clipboard.setText(AnnotatedString(code)) }) {
         Icon(painter = painter, contentDescription = null)
     }
     val scrollState = rememberScrollState()
    -Text(text = code, fontFamily = MarkdownMonoFont)
    +Text(text = highlighted, fontFamily = MarkdownMonoFont)
     // Chunk boundary verification lines
     val line16 = "keep context visible"
     val line17 = "keep context visible"
     val line18 = "keep context visible"
     val line19 = "keep context visible"
     val line20 = "keep context visible"
    @@ -80,4 +83,5 @@ fun helper() {
    -    return false
    +    val enabled = true
    +    return enabled
     }
    """
        .trimIndent()

private val SAMPLE_LONG_CODE =
    """
    package com.appevol.agentsterm.example

    // Lines 1..20 live in chunk 0; lines 21..30 live in chunk 1.
    class VirtualizedFeedController(
        private val maxCachedTables: Int = 128,
        private val chunkLineCount: Int = 20,
    ) {
        private val activeKeys = LinkedHashMap<String, Int>(maxCachedTables)

        fun registerBlock(key: String, lineCount: Int): Int {
            val chunks = if (lineCount > 24) (lineCount + chunkLineCount - 1) / chunkLineCount else 1
            activeKeys[key] = chunks
            return chunks
        }

        fun formatSummary(key: String, widthPx: Int, viewportPx: Int): String {
            val overflowPx = (widthPx - viewportPx).coerceAtLeast(0)
            return "block=${'$'}key chunks=${'$'}{activeKeys[key] ?: 0} width=${'$'}widthPx viewport=${'$'}viewportPx overflow=${'$'}overflowPx"
        }

        // Chunk boundary sits directly above this comment (line 21).
        fun verifySeamlessChunkRhythm(lines: List<String>): Boolean {
            if (lines.isEmpty()) return false
            val longest = lines.maxBy { it.length }
            val hasOverflow = longest.length > 64
            return lines.size > 24 && hasOverflow
        }

        fun clear() = activeKeys.clear()
    }
    """
        .trimIndent()
