package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.MeasurePolicy
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.markdown.ui.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.themedCornerRadius
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Code blocks longer than this many lines are virtualized into chunked `LazyColumn` items. */
const val VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES = 24

/** Number of lines per virtualized code block chunk. */
internal const val CODE_BLOCK_CHUNK_LINES = 20

private val CodeBlockCornerRadius = 12.dp
private val CodeBlockBorderWidth = 1.dp
private val CodeBlockContentPadding = 12.dp
private val CodeBlockFontSize = 12.5.sp
private val CodeBlockLineHeight = 18.sp

/**
 * Pre-split line chunks of a long fenced code block plus its longest line for horizontal scroll.
 */
@Immutable
data class CodeBlockChunks(
    val chunks: List<String>,
    val longestLine: String,
)

/**
 * Splits [code] into fixed-line chunks when it exceeds [thresholdLines], returning `null` for short
 * snippets that should render as a single [CodeBlockCard].
 */
fun splitCodeBlockIntoChunks(
    code: String,
    thresholdLines: Int = VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES,
    chunkLines: Int = CODE_BLOCK_CHUNK_LINES,
): CodeBlockChunks? {
    require(chunkLines > 0) { "chunkLines must be positive" }
    if (code.isEmpty()) return null

    var lineCount = 1
    var longestStart = 0
    var longestLen = 0
    var lineStart = 0
    val len = code.length
    for (i in 0 until len) {
        if (code[i] == '\n') {
            val lineLen = i - lineStart
            if (lineLen > longestLen) {
                longestLen = lineLen
                longestStart = lineStart
            }
            lineCount++
            lineStart = i + 1
        }
    }
    val tailLen = len - lineStart
    if (tailLen > longestLen) {
        longestLen = tailLen
        longestStart = lineStart
    }
    if (lineCount <= thresholdLines) return null

    val chunks = ArrayList<String>((lineCount + chunkLines - 1) / chunkLines)
    var chunkStart = 0
    var linesInChunk = 0
    for (i in 0 until len) {
        if (code[i] == '\n') {
            linesInChunk++
            if (linesInChunk == chunkLines) {
                chunks.add(code.substring(chunkStart, i))
                chunkStart = i + 1
                linesInChunk = 0
            }
        }
    }
    val hasRemainingTail = linesInChunk > 0 || chunkStart < len || code.endsWith('\n')
    if (hasRemainingTail) {
        chunks.add(code.substring(chunkStart, len))
    }

    val longestLine = code.substring(longestStart, longestStart + longestLen)
    return CodeBlockChunks(chunks = chunks, longestLine = longestLine)
}

/** Positional and content spec for one virtualized chunk of a long fenced code block. */
@Immutable
data class VirtualizedCodeBlockChunkSpec(
    val text: String,
    val longestLine: String,
    val blockScrollKey: String,
    val isFirstChunk: Boolean,
    val isLastChunk: Boolean,
    val language: String = "",
)

/**
 * Header row for a virtualized fenced code block: language label and Copy button that copies the
 * complete [fullCode] across all chunks.
 */
@Composable
fun VirtualizedCodeBlockHeader(
    language: String,
    fullCode: String,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1800)
            copied = false
        }
    }

    val effectiveCorner = themedCornerRadius(CodeBlockCornerRadius)
    val headerShape =
        remember(effectiveCorner) {
            slicedRowShape(effectiveCorner, isFirst = true, isLast = false)
        }
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val baseSurfaceColor = MaterialTheme.colorScheme.surfaceContainerLowest
    val headerOverlayColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.7f)

    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(headerShape)
                .background(baseSurfaceColor)
                .background(headerOverlayColor)
                .drawWithContent {
                    drawContent()
                    drawSlicedCardBorder(
                        isFirst = true,
                        isLast = false,
                        borderColor = borderColor,
                        borderWidthPx = CodeBlockBorderWidth.toPx(),
                        cornerRadiusPx = effectiveCorner.toPx(),
                    )
                }
                .padding(start = 12.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = language.ifBlank { "code" },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontFamily = MarkdownMonoFont,
        )
        IconButton(
            onClick = {
                clipboard.setText(AnnotatedString(fullCode))
                copied = true
            },
        ) {
            val iconPainters = LocalMarkdownIconPainters.current
            val painter =
                if (copied) {
                    iconPainters?.check ?: rememberVectorPainter(Icons.Rounded.Check)
                } else {
                    iconPainters?.contentCopy ?: rememberVectorPainter(AppIcons.ContentCopy)
                }
            Icon(
                painter = painter,
                contentDescription = stringResource(R.string.action_copy_code),
                modifier = Modifier.size(16.dp),
                tint =
                    if (copied) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        }
    }
}

/**
 * One virtualized chunk of lines from a long fenced code block, sharing horizontal scroll state
 * with its sibling chunks so dragging sideways scrolls the entire code block in lockstep.
 */
@Composable
fun VirtualizedCodeBlockChunk(
    spec: VirtualizedCodeBlockChunkSpec,
    modifier: Modifier = Modifier,
    scrollStateOverride: SharedHorizontalScrollState? = null,
) {
    val scrollStore =
        LocalSharedHorizontalScrollStore.current
            ?: LocalMarkdownRenderCache.current?.horizontalScrollStore
    val scrollState =
        scrollStateOverride
            ?: remember(scrollStore, spec.blockScrollKey) {
                scrollStore?.stateFor(spec.blockScrollKey) ?: SharedHorizontalScrollState()
            }
    val textMeasurer = LocalMarkdownTextMeasurer.current ?: rememberTextMeasurer()
    val effectiveCorner = themedCornerRadius(CodeBlockCornerRadius)
    val chunkShape =
        remember(effectiveCorner, spec.isLastChunk) {
            slicedRowShape(effectiveCorner, isFirst = false, isLast = spec.isLastChunk)
        }
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainerLowest
    val borderColor = MaterialTheme.colorScheme.outlineVariant
    val textColor = MaterialTheme.colorScheme.onSurface
    val codeTextStyle =
        remember(textColor) {
            TextStyle(
                fontFamily = MarkdownMonoFont,
                fontSize = CodeBlockFontSize,
                lineHeight = CodeBlockLineHeight,
                color = textColor,
            )
        }
    val longestLineWidthPx =
        remember(textMeasurer, spec.longestLine, codeTextStyle) {
            if (spec.longestLine.isEmpty()) {
                0
            } else {
                textMeasurer
                    .measure(
                        text = spec.longestLine,
                        style = codeTextStyle,
                        maxLines = 1,
                        softWrap = false,
                    )
                    .size
                    .width
            }
        }

    val measurePolicy =
        remember(scrollState, longestLineWidthPx, spec.isFirstChunk, spec.isLastChunk) {
            MeasurePolicy { measurables, constraints ->
                val padPx = CodeBlockContentPadding.roundToPx()
                val topPadPx = if (spec.isFirstChunk) padPx else 0
                val bottomPadPx = if (spec.isLastChunk) padPx else 0
                val textPlaceable =
                    measurables[0].measure(
                        Constraints(
                            minWidth = 0,
                            maxWidth = Constraints.Infinity,
                            minHeight = 0,
                            maxHeight = Constraints.Infinity,
                        ),
                    )
                val estimatedWidth = maxOf(textPlaceable.width, longestLineWidthPx) + padPx * 2
                val viewportWidth =
                    if (constraints.hasBoundedWidth) {
                        constraints.maxWidth
                    } else {
                        estimatedWidth
                    }
                scrollState.syncChunkBounds(
                    contentWidthPx = estimatedWidth,
                    viewportWidthPx = viewportWidth,
                    reset = spec.isFirstChunk,
                )
                val chunkHeight = topPadPx + textPlaceable.height + bottomPadPx
                layout(viewportWidth, chunkHeight) {
                    val scrollX = scrollState.offsetPx.roundToInt()
                    textPlaceable.place(padPx - scrollX, topPadPx)
                }
            }
        }

    val syntaxPalette = rememberCodeSyntaxPalette()
    val highlightCache = LocalMarkdownRenderCache.current?.codeHighlightCache
    val syntaxHighlighted =
        remember(spec.text, spec.language, syntaxPalette, highlightCache) {
            highlightCache?.getOrHighlight(spec.text, spec.language, syntaxPalette)
                ?: highlightCode(spec.text, spec.language, syntaxPalette)
        }
    val diffBands = syntaxHighlighted.diffBands
    var chunkLayout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val searchHighlight = LocalMarkdownSearchHighlight.current
    val activeSearchIdx = searchHighlight?.activeMatchIndexFor("") ?: -1
    val displayText =
        if (searchHighlight == null) {
            syntaxHighlighted.text
        } else {
            remember(
                syntaxHighlighted.text,
                searchHighlight.matcher,
                activeSearchIdx,
                searchHighlight.matchBackground,
                searchHighlight.activeMatchBackground,
                searchHighlight.activeMatchContentColor,
            ) {
                applyAnnotatedSearchHighlight(
                    syntaxHighlighted.text,
                    searchHighlight,
                    leafKey = "",
                )
            }
        }

    Layout(
        modifier =
            modifier
                .fillMaxWidth()
                .clip(chunkShape)
                .background(surfaceColor)
                .sharedHorizontalScrollable(scrollState)
                .drawWithContent {
                    drawContent()
                    drawSlicedCardBorder(
                        isFirst = false,
                        isLast = spec.isLastChunk,
                        borderColor = borderColor,
                        borderWidthPx = CodeBlockBorderWidth.toPx(),
                        cornerRadiusPx = effectiveCorner.toPx(),
                    )
                }
                .sharedHorizontalFadingEdges(scrollState),
        content = {
            Text(
                text = displayText,
                style = codeTextStyle,
                softWrap = false,
                onTextLayout = { layout -> if (diffBands.isNotEmpty()) chunkLayout = layout },
                modifier =
                    if (diffBands.isEmpty()) {
                        Modifier
                    } else {
                        Modifier.drawBehind {
                            val layout = chunkLayout ?: return@drawBehind
                            val padPx = CodeBlockContentPadding.toPx()
                            val bandWidth =
                                maxOf(size.width, longestLineWidthPx.toFloat()) + padPx * 2f
                            val textLen = layout.layoutInput.text.length
                            for (band in diffBands) {
                                if (band.startOffset >= textLen) continue
                                val line = layout.getLineForOffset(band.startOffset)
                                val top = layout.getLineTop(line)
                                val bottom = layout.getLineBottom(line)
                                drawRect(
                                    color = band.color,
                                    topLeft = Offset(-padPx, top),
                                    size = Size(bandWidth, bottom - top),
                                )
                            }
                        }
                    },
            )
        },
        measurePolicy = measurePolicy,
    )
}
