package com.appevol.agentsterm.ui.markdown

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace

/*
 * Inline code is drawn as a rounded "chip" behind the text, following the approach of Saket
 * Narayan's extended-spans (which mikepenz/multiplatform-markdown-renderer also uses): the span
 * carries an annotation instead of `SpanStyle.background`, and the background is painted from the
 * text layout, one piece per line.
 *
 * A background span would fill the full line height, so code on consecutive lines fuses into one
 * solid slab. A chip is as tall as the code's own font, whatever the line height.
 */

/**
 * One line's piece of an inline code chip, in the text's coordinates. A chip that wraps is cut flat
 * where the line breaks ([openStart], [openEnd]) and rounded only at its real ends, so the pieces
 * read as one span that continues on the next line.
 */
internal data class CodeChip(val rect: Rect, val openStart: Boolean, val openEnd: Boolean)

// JetBrains Mono's ascent and descent, as fractions of its font size.
private const val CODE_ASCENT = 1.02f
private const val CODE_DESCENT = 0.3f

// UTF-16 ranges that can introduce RTL runs or bidi embedding/override/isolate state.
// Any BMP string free of these code units in an LTR paragraph resolves exclusively to LTR runs.
private const val RTL_RANGE_START = 0x0590
private const val RTL_RANGE_END = 0x08FF
private const val LRM_CHAR = 0x200E
private const val RLM_CHAR = 0x200F
private const val BIDI_EMBED_START = 0x202A
private const val BIDI_EMBED_END = 0x202E
private const val BIDI_ISOLATE_START = 0x2066
private const val BIDI_ISOLATE_END = 0x2069
private const val SURROGATE_START = 0xD800
private const val SURROGATE_END = 0xDFFF
private const val PRESENTATION_RTL_START = 0xFB1D
private const val PRESENTATION_RTL_END = 0xFEFF

private fun isGuaranteedLtr(layout: TextLayoutResult, rawText: String): Boolean {
    val textDir = layout.layoutInput.style.textDirection
    val isLtrDirection =
        textDir == TextDirection.Ltr ||
            textDir == TextDirection.ContentOrLtr ||
            ((textDir == TextDirection.Unspecified || textDir == TextDirection.Content) &&
                layout.layoutInput.layoutDirection == LayoutDirection.Ltr)
    return isLtrDirection && hasNoRtlOrBidiChars(rawText)
}

private fun hasNoRtlOrBidiChars(text: String): Boolean {
    for (i in 0 until text.length) {
        val code = text[i].code
        if (code < RTL_RANGE_START) continue
        if (isPotentialRtlOrBidiCodeUnit(code)) return false
    }
    return true
}

private fun isPotentialRtlOrBidiCodeUnit(code: Int): Boolean =
    code <= RTL_RANGE_END ||
        code == LRM_CHAR ||
        code == RLM_CHAR ||
        code in BIDI_EMBED_START..BIDI_EMBED_END ||
        code in BIDI_ISOLATE_START..BIDI_ISOLATE_END ||
        code in SURROGATE_START..SURROGATE_END ||
        code in PRESENTATION_RTL_START..PRESENTATION_RTL_END

private class LineMetricsCache {
    var line: Int = -1
        private set

    var start: Int = 0
        private set

    var visibleEnd: Int = 0
        private set

    var baseline: Float = 0f
        private set

    private var rawEnd: Int = -1

    fun ensureLoaded(layout: TextLayoutResult, targetLine: Int) {
        if (line == targetLine) return
        line = targetLine
        start = layout.getLineStart(targetLine)
        visibleEnd = layout.getLineEnd(targetLine, visibleEnd = true)
        baseline = layout.getLineBaseline(targetLine)
        rawEnd = -1
    }

    fun containsOffset(offset: Int): Boolean = line >= 0 && offset >= start && offset < visibleEnd

    fun rawLineEnd(layout: TextLayoutResult): Int {
        if (rawEnd < 0) {
            rawEnd = layout.getLineEnd(line, visibleEnd = false)
        }
        return rawEnd
    }
}

/**
 * The chips for every inline code span in [layout]. [codeFontSizePx] is the code's font size.
 *
 * Ranges come from the layout's own text, so a layout that is one frame behind the latest streamed
 * text can never be indexed out of bounds.
 */
internal fun inlineCodeChips(layout: TextLayoutResult, codeFontSizePx: Float): List<CodeChip> =
    appTrace(AppTrace.MARKDOWN_CODE_CHIPS) {
        val text = layout.layoutInput.text
        val ranges = text.getStringAnnotations(INLINE_CODE_TAG, 0, text.length)
        if (ranges.isEmpty()) return@appTrace emptyList()
        val rawText = text.text
        val textLength = rawText.length
        val guaranteedLtr = isGuaranteedLtr(layout, rawText)
        val singleLine = layout.lineCount == 1
        val lineCache = LineMetricsCache()
        val chips = ArrayList<CodeChip>(ranges.size)
        val ascentPx = codeFontSizePx * CODE_ASCENT
        val descentPx = codeFontSizePx * CODE_DESCENT
        for (i in ranges.indices) {
            val range = ranges[i]
            if (range.end <= range.start) continue
            val firstLine =
                when {
                    singleLine -> 0
                    lineCache.containsOffset(range.start) -> lineCache.line
                    else -> layout.getLineForOffset(range.start)
                }
            lineCache.ensureLoaded(layout, firstLine)
            val lastLine =
                when {
                    singleLine -> 0
                    range.end - 1 < lineCache.visibleEnd -> firstLine
                    range.end - 1 == range.start -> firstLine
                    else -> layout.getLineForOffset(range.end - 1)
                }
            for (line in firstLine..lastLine) {
                lineCache.ensureLoaded(layout, line)
                lineCodeChip(
                        layout = layout,
                        range = range,
                        lineCache = lineCache,
                        textLength = textLength,
                        guaranteedLtr = guaranteedLtr,
                        ascentPx = ascentPx,
                        descentPx = descentPx,
                    )
                    ?.let(chips::add)
            }
        }
        chips
    }

private fun lineCodeChip(
    layout: TextLayoutResult,
    range: AnnotatedString.Range<String>,
    lineCache: LineMetricsCache,
    textLength: Int,
    guaranteedLtr: Boolean,
    ascentPx: Float,
    descentPx: Float,
): CodeChip? {
    val line = lineCache.line
    val lineStart = lineCache.start
    val visibleLineEnd = lineCache.visibleEnd
    val from = maxOf(range.start, lineStart)
    val to = minOf(range.end, visibleLineEnd)
    if (to <= from) return null
    val isLtrSegment =
        guaranteedLtr ||
            (layout.getParagraphDirection(from) == ResolvedTextDirection.Ltr &&
                layout.getBidiRunDirection(from) == ResolvedTextDirection.Ltr &&
                layout.getBidiRunDirection(to - 1) == ResolvedTextDirection.Ltr)
    val left: Float
    val right: Float
    if (isLtrSegment) {
        val startX = layout.getHorizontalPosition(from, usePrimaryDirection = true)
        val endX =
            if (to == visibleLineEnd && to < textLength && to == lineCache.rawLineEnd(layout)) {
                layout.getLineRight(line)
            } else {
                layout.getHorizontalPosition(to, usePrimaryDirection = true)
            }
        left = minOf(startX, endX)
        right = maxOf(startX, endX)
    } else {
        val first = layout.getBoundingBox(from)
        val last = layout.getBoundingBox(to - 1)
        left = minOf(first.left, last.left)
        right = maxOf(first.right, last.right)
    }
    val baseline = lineCache.baseline
    return CodeChip(
        rect =
            Rect(
                left = left,
                top = baseline - ascentPx,
                right = right,
                bottom = baseline + descentPx,
            ),
        openStart = from > range.start,
        openEnd = to < range.end,
    )
}

/**
 * Plain (non-snapshot-state) holder for a [MarkdownInlineText] composable's current [CodeChip]s.
 *
 * `TextAnnotatedStringNode` invokes `onTextLayout` synchronously during `measure` and calls
 * `invalidateLayer()` before the draw phase of the same frame, so updating a plain field avoids
 * redundant snapshot invalidations while still drawing updated chips on the first frame and every
 * streaming/resize update.
 */
private class CodeChipHolder {
    var chips: List<CodeChip> = emptyList()
        private set

    private var inlineCache: InlineTextCache? = null
    private var currentText: AnnotatedString? = null
    private var layoutKey: CodeChipLayoutKey? = null
    private var lastLayout: TextLayoutResult? = null
    private var lastText: AnnotatedString? = null
    private var lastWidthPx: Int = -1
    private var lastLayoutKey: CodeChipLayoutKey? = null

    fun prepare(
        text: AnnotatedString,
        layoutKey: CodeChipLayoutKey,
        inlineCache: InlineTextCache?,
    ) {
        this.inlineCache = inlineCache
        this.currentText = text
        this.layoutKey = layoutKey
        val widthPx = lastWidthPx
        if (inlineCache == null || widthPx < 0) return
        if (text === lastText && layoutKey == lastLayoutKey) return
        val cached = inlineCache.getCodeChips(text, widthPx, layoutKey) ?: return
        chips = cached
        lastLayout = null
        lastText = text
        lastLayoutKey = layoutKey
    }

    fun update(layout: TextLayoutResult) {
        val activeKey = layoutKey ?: return
        if (layout === lastLayout && activeKey == lastLayoutKey) return
        val expectedText = currentText
        val textKey =
            if (
                expectedText != null &&
                    (layout.layoutInput.text === expectedText ||
                        layout.layoutInput.text.text == expectedText.text)
            ) {
                expectedText
            } else {
                layout.layoutInput.text
            }
        val widthPx = layout.size.width
        if (textKey === lastText && widthPx == lastWidthPx && activeKey == lastLayoutKey) {
            lastLayout = layout
            return
        }
        val cache = inlineCache
        chips =
            cache?.getOrComputeCodeChips(
                layout = layout,
                codeFontSizePx = activeKey.codeFontSizePx,
                layoutKey = activeKey,
                textKey = textKey,
            ) ?: inlineCodeChips(layout, activeKey.codeFontSizePx)
        lastLayout = layout
        lastText = textKey
        lastWidthPx = widthPx
        lastLayoutKey = activeKey
    }
}

/** Markdown inline content as text, with chips behind inline code. */
@Composable
internal fun MarkdownInlineText(
    content: List<MdInline>,
    textStyle: TextStyle,
    style: MarkdownStyle,
    modifier: Modifier = Modifier,
    textAlign: TextAlign = TextAlign.Start,
    leafKey: String = "",
) {
    val inlineCache =
        LocalInlineTextCache.current ?: LocalMarkdownRenderCache.current?.inlineTextCache
    val fallbackLinkHandler = if (inlineCache == null) rememberMarkdownLinkHandler() else null
    val built =
        remember(inlineCache, content, style.inline, fallbackLinkHandler) {
            inlineCache?.getOrBuild(content, style.inline)
                ?: buildInlineTextWithMeta(
                    content = content,
                    style = style.inline,
                    linkHandler = fallbackLinkHandler,
                )
        }
    val searchHighlight = LocalMarkdownSearchHighlight.current
    val activeSearchIdx = searchHighlight?.activeMatchIndexFor(leafKey) ?: -1
    val displayText =
        if (searchHighlight == null) {
            built.text
        } else {
            remember(
                built.text,
                searchHighlight.matcher,
                activeSearchIdx,
                searchHighlight.matchBackground,
                searchHighlight.activeMatchBackground,
                searchHighlight.activeMatchContentColor,
                leafKey,
            ) {
                applyAnnotatedSearchHighlight(
                    text = built.text,
                    highlight = searchHighlight,
                    leafKey = leafKey,
                )
            }
        }
    if (!built.hasCode) {
        Text(
            text = displayText,
            style = textStyle,
            color = style.textColor,
            textAlign = textAlign,
            modifier = modifier,
        )
        return
    }
    val density = LocalDensity.current
    val layoutDirection = LocalLayoutDirection.current
    val codeFontSizePx = with(density) { textStyle.fontSize.toPx() * INLINE_CODE_EM }
    val chipLayoutKey =
        remember(codeFontSizePx, textStyle, textAlign, layoutDirection) {
            CodeChipLayoutKey.from(codeFontSizePx, textStyle, textAlign, layoutDirection)
        }
    val chipHolder = remember { CodeChipHolder() }
    chipHolder.prepare(built.text, chipLayoutKey, inlineCache)
    val onTextLayout =
        remember(chipHolder) { { result: TextLayoutResult -> chipHolder.update(result) } }
    val path = remember { Path() }
    val codeBackground = style.codeBackground
    Text(
        text = displayText,
        style = textStyle,
        color = style.textColor,
        textAlign = textAlign,
        onTextLayout = onTextLayout,
        modifier =
            modifier.drawBehind {
                val chips = chipHolder.chips
                if (chips.isEmpty()) return@drawBehind
                val radius = CornerRadius(3.dp.toPx())
                val flat = CornerRadius.Zero
                for (chip in chips) {
                    if (!chip.openStart && !chip.openEnd) {
                        drawRoundRect(
                            color = codeBackground,
                            topLeft = chip.rect.topLeft,
                            size = chip.rect.size,
                            cornerRadius = radius,
                        )
                    } else {
                        val start = if (chip.openStart) flat else radius
                        val end = if (chip.openEnd) flat else radius
                        path.rewind()
                        path.addRoundRect(
                            RoundRect(
                                rect = chip.rect,
                                topLeft = start,
                                bottomLeft = start,
                                topRight = end,
                                bottomRight = end,
                            ),
                        )
                        drawPath(path, codeBackground)
                    }
                }
            },
    )
}
