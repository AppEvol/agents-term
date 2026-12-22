package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.MdInline
import com.appevol.agentsterm.markdown.MdListItem
import com.appevol.agentsterm.markdown.MdTableRow
import java.util.regex.PatternSyntaxException

/**
 * Maximum matches indexed or highlighted in a single text leaf to guard against huge regex hits.
 */
const val DEFAULT_MAX_MATCHES_PER_TEXT = 500

@Immutable
data class TextSearchOptions(
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = false,
    val useRegex: Boolean = false,
)

@Immutable
sealed interface CompiledTextSearch {
    data object Empty : CompiledTextSearch

    @Immutable data class InvalidRegex(val message: String) : CompiledTextSearch

    @Immutable
    class Valid
    internal constructor(
        val query: String,
        val options: TextSearchOptions,
        private val regex: Regex?,
    ) : CompiledTextSearch {
        /**
         * Returns non-overlapping inclusive character ranges (`start..endInclusive`) matching this
         * query within [text], capped at [maxMatches]. Zero-length regex matches are skipped.
         */
        fun findAll(text: String, maxMatches: Int = DEFAULT_MAX_MATCHES_PER_TEXT): List<IntRange> {
            if (text.isEmpty() || maxMatches <= 0) return emptyList()
            return if (regex == null) {
                findLiteralMatches(text, maxMatches)
            } else {
                findRegexMatches(text, regex, maxMatches)
            }
        }

        private fun findLiteralMatches(text: String, maxMatches: Int): List<IntRange> {
            val ignoreCase = !options.caseSensitive
            val qLen = query.length
            var pos = 0
            var results: MutableList<IntRange>? = null
            while (pos <= text.length - qLen) {
                val idx = text.indexOf(query, startIndex = pos, ignoreCase = ignoreCase)
                if (idx < 0) break
                val endExclusive = idx + qLen
                if (!options.wholeWord || isWholeWordMatch(text, idx, endExclusive)) {
                    val out = results ?: ArrayList<IntRange>(4).also { results = it }
                    out.add(idx until endExclusive)
                    if (out.size >= maxMatches) break
                    pos = endExclusive
                } else {
                    pos = idx + 1
                }
            }
            return results ?: emptyList()
        }

        private fun findRegexMatches(
            text: String,
            compiled: Regex,
            maxMatches: Int,
        ): List<IntRange> {
            var pos = 0
            var results: MutableList<IntRange>? = null
            while (pos < text.length) {
                val match = compiled.find(text, startIndex = pos) ?: break
                val range = match.range
                if (range.isEmpty()) {
                    pos = range.first + 1
                } else if (
                    !options.wholeWord || isWholeWordMatch(text, range.first, range.last + 1)
                ) {
                    val out = results ?: ArrayList<IntRange>(4).also { results = it }
                    out.add(range)
                    if (out.size >= maxMatches) break
                    pos = range.last + 1
                } else {
                    pos = range.first + 1
                }
            }
            return results ?: emptyList()
        }

        override fun equals(other: Any?): Boolean =
            this === other || (other is Valid && query == other.query && options == other.options)

        override fun hashCode(): Int = query.hashCode() * 31 + options.hashCode()
    }
}

fun compileTextSearch(
    query: String,
    options: TextSearchOptions = TextSearchOptions(),
): CompiledTextSearch {
    if (query.isEmpty()) return CompiledTextSearch.Empty
    if (!options.useRegex) {
        return CompiledTextSearch.Valid(query = query, options = options, regex = null)
    }
    val regexOptions =
        if (options.caseSensitive) {
            setOf(RegexOption.MULTILINE)
        } else {
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE)
        }
    return try {
        CompiledTextSearch.Valid(
            query = query,
            options = options,
            regex = Regex(query, regexOptions),
        )
    } catch (err: PatternSyntaxException) {
        CompiledTextSearch.InvalidRegex(err.description ?: err.message ?: "Invalid regex")
    }
}

private fun Char.isSearchWordChar(): Boolean = isLetterOrDigit() || this == '_'

private fun isWholeWordMatch(text: String, start: Int, endExclusive: Int): Boolean {
    if (start >= endExclusive) return false
    val startOk =
        start == 0 || !text[start].isSearchWordChar() || !text[start - 1].isSearchWordChar()
    if (!startOk) return false
    return endExclusive == text.length ||
        !text[endExclusive - 1].isSearchWordChar() ||
        !text[endExclusive].isSearchWordChar()
}

/**
 * Active in-tab search highlight specification propagated to Markdown and chat text leaves via
 * [LocalMarkdownSearchHighlight]. `null` when search is closed so normal scrolling has zero
 * highlight overhead.
 */
@Immutable
data class MarkdownSearchHighlight(
    val matcher: CompiledTextSearch.Valid,
    val activeLeafKey: String? = null,
    val activeMatchIndexInLeaf: Int = -1,
    val matchBackground: Color,
    val activeMatchBackground: Color,
    val activeMatchContentColor: Color,
) {
    fun activeMatchIndexFor(leafKey: String): Int =
        if (activeLeafKey == leafKey) activeMatchIndexInLeaf else -1
}

val LocalMarkdownSearchHighlight = compositionLocalOf<MarkdownSearchHighlight?> { null }

/**
 * Applies search highlights to plain [text], returning a highlighted [AnnotatedString] (or an
 * unstyled `AnnotatedString(text)` when there are no matches).
 */
fun applyPlainTextSearchHighlight(
    text: String,
    highlight: MarkdownSearchHighlight,
    leafKey: String = "",
): AnnotatedString {
    val matches = highlight.matcher.findAll(text)
    if (matches.isEmpty()) return AnnotatedString(text)
    val activeIdx = highlight.activeMatchIndexFor(leafKey)
    val passiveStyle = SpanStyle(background = highlight.matchBackground)
    val activeStyle =
        SpanStyle(
            background = highlight.activeMatchBackground,
            color = highlight.activeMatchContentColor,
        )
    return buildAnnotatedString {
        append(text)
        for (i in matches.indices) {
            val range = matches[i]
            addStyle(
                style = if (i == activeIdx) activeStyle else passiveStyle,
                start = range.first,
                end = range.last + 1,
            )
        }
    }
}

/**
 * Applies search highlights to a built Markdown [AnnotatedString], mapping matches seamlessly
 * across invisible inline-code padding and break-hint characters while preserving all existing
 * styles, code-chip annotations, and links.
 */
fun applyAnnotatedSearchHighlight(
    text: AnnotatedString,
    highlight: MarkdownSearchHighlight,
    leafKey: String = "",
): AnnotatedString {
    val raw = text.text
    if (raw.isEmpty()) return text
    val indexMap = extractLayoutFreeTextWithMap(raw)
    val cleanText = indexMap?.cleanText ?: raw
    val matches = highlight.matcher.findAll(cleanText)
    if (matches.isEmpty()) return text
    val activeIdx = highlight.activeMatchIndexFor(leafKey)
    val passiveStyle = SpanStyle(background = highlight.matchBackground)
    val activeStyle =
        SpanStyle(
            background = highlight.activeMatchBackground,
            color = highlight.activeMatchContentColor,
        )
    val map = indexMap?.cleanToRawIndex
    return buildAnnotatedString {
        append(text)
        for (i in matches.indices) {
            val range = matches[i]
            val rawStart = if (map != null) map[range.first] else range.first
            val rawEnd = (if (map != null) map[range.last] else range.last) + 1
            addStyle(
                style = if (i == activeIdx) activeStyle else passiveStyle,
                start = rawStart,
                end = rawEnd,
            )
        }
    }
}

/**
 * One searchable text leaf inside a rendered Markdown feed item, in deterministic traversal order.
 */
@Immutable
data class MarkdownSearchLeaf(
    val leafKey: String,
    val text: String,
)

fun childMarkdownLeafPath(parent: String, segment: String): String =
    if (parent.isEmpty()) segment else "$parent/$segment"

/** Extracts visible plain text from [content], matching [withoutLayoutOnlyChars] of built text. */
fun inlinePlainText(content: List<MdInline>): String {
    if (content.isEmpty()) return ""
    val sb = StringBuilder()
    appendInlinePlainText(sb, content)
    val raw = sb.toString()
    return if (extractLayoutFreeTextWithMap(raw) == null) raw else withoutLayoutOnlyChars(raw)
}

private fun appendInlinePlainText(sb: StringBuilder, content: List<MdInline>) {
    for (inline in content) {
        when (inline) {
            is MdInline.Text -> sb.append(inline.text)
            is MdInline.Code -> sb.append(inline.code)
            is MdInline.Styled -> appendInlinePlainText(sb, inline.children)
            is MdInline.Link -> appendInlinePlainText(sb, inline.children)
            is MdInline.Image -> sb.append(inline.alt.ifBlank { inline.target })
            is MdInline.FootnoteRef -> sb.append('[').append(inline.index).append(']')
            MdInline.LineBreak -> sb.append('\n')
        }
    }
}

/** Collects searchable text leaves from a [MdBlock] using the exact leaf paths rendered by UI. */
fun collectMdBlockSearchLeaves(
    block: MdBlock,
    pathPrefix: String = "",
    out: MutableList<MarkdownSearchLeaf>,
) {
    when (block) {
        is MdBlock.Paragraph -> {
            val text = inlinePlainText(block.content)
            if (text.isNotEmpty()) out.add(MarkdownSearchLeaf(pathPrefix, text))
        }

        is MdBlock.Heading -> {
            val text = inlinePlainText(block.content)
            if (text.isNotEmpty()) out.add(MarkdownSearchLeaf(pathPrefix, text))
        }

        is MdBlock.CodeBlock -> {
            if (block.code.isNotEmpty()) out.add(MarkdownSearchLeaf(pathPrefix, block.code))
        }

        is MdBlock.Image -> {
            val label = block.alt.ifBlank { block.target }
            if (label.isNotEmpty()) out.add(MarkdownSearchLeaf(pathPrefix, label))
        }

        is MdBlock.MathBlock -> {
            if (block.text.isNotEmpty()) out.add(MarkdownSearchLeaf(pathPrefix, block.text))
        }

        is MdBlock.Quote -> collectMdBlockListSearchLeaves(block.blocks, pathPrefix, out)

        is MdBlock.Details -> collectMdDetailsSearchLeaves(block, pathPrefix, out)

        is MdBlock.Footnotes -> collectMdFootnotesSearchLeaves(block, pathPrefix, out)

        is MdBlock.ItemList -> collectMdItemListSearchLeaves(block, pathPrefix, out)

        is MdBlock.Table -> collectMdTableSearchLeaves(block, pathPrefix, out)

        MdBlock.Rule -> Unit
    }
}

private fun collectMdBlockListSearchLeaves(
    blocks: List<MdBlock>,
    pathPrefix: String,
    out: MutableList<MarkdownSearchLeaf>,
) {
    blocks.forEachIndexed { index, child ->
        collectMdBlockSearchLeaves(
            block = child,
            pathPrefix = childMarkdownLeafPath(pathPrefix, index.toString()),
            out = out,
        )
    }
}

private fun collectMdDetailsSearchLeaves(
    details: MdBlock.Details,
    pathPrefix: String,
    out: MutableList<MarkdownSearchLeaf>,
) {
    val summaryText = inlinePlainText(details.summary)
    if (summaryText.isNotEmpty()) {
        out.add(MarkdownSearchLeaf(childMarkdownLeafPath(pathPrefix, "s"), summaryText))
    }
    collectMdBlockListSearchLeaves(details.blocks, pathPrefix, out)
}

private fun collectMdFootnotesSearchLeaves(
    footnotes: MdBlock.Footnotes,
    pathPrefix: String,
    out: MutableList<MarkdownSearchLeaf>,
) {
    footnotes.items.forEachIndexed { itemIdx, footnote ->
        collectMdBlockListSearchLeaves(
            footnote.blocks,
            childMarkdownLeafPath(pathPrefix, "f$itemIdx"),
            out,
        )
    }
}

private fun collectMdItemListSearchLeaves(
    list: MdBlock.ItemList,
    pathPrefix: String,
    out: MutableList<MarkdownSearchLeaf>,
) {
    list.items.forEachIndexed { itemIdx, listItem ->
        val itemPrefix = childMarkdownLeafPath(pathPrefix, itemIdx.toString())
        listItem.blocks.forEachIndexed { blockIdx, child ->
            collectMdBlockSearchLeaves(
                block = child,
                pathPrefix = childMarkdownLeafPath(itemPrefix, blockIdx.toString()),
                out = out,
            )
        }
    }
}

private fun collectMdTableSearchLeaves(
    table: MdBlock.Table,
    pathPrefix: String,
    out: MutableList<MarkdownSearchLeaf>,
) {
    val colCount = table.header.cells.size
    for (c in 0 until colCount) {
        val text = inlinePlainText(table.header.cells[c])
        if (text.isNotEmpty()) {
            out.add(MarkdownSearchLeaf(childMarkdownLeafPath(pathPrefix, "h$c"), text))
        }
    }
    table.rows.forEachIndexed { r, row ->
        for (c in 0 until colCount) {
            val text = inlinePlainText(row.cells.getOrNull(c).orEmpty())
            if (text.isNotEmpty()) {
                out.add(
                    MarkdownSearchLeaf(childMarkdownLeafPath(pathPrefix, "r${r}c$c"), text),
                )
            }
        }
    }
}

/** Collects searchable leaves for a top-level virtualized [MdListItem]. */
fun collectMdListItemSearchLeaves(
    item: MdListItem,
    out: MutableList<MarkdownSearchLeaf>,
) {
    item.blocks.forEachIndexed { index, child ->
        collectMdBlockSearchLeaves(
            block = child,
            pathPrefix = index.toString(),
            out = out,
        )
    }
}

/** Collects searchable leaves for a top-level virtualized [MdTableRow]. */
fun collectMdTableRowSearchLeaves(
    row: MdTableRow,
    columnCount: Int,
    out: MutableList<MarkdownSearchLeaf>,
) {
    for (c in 0 until columnCount) {
        val text = inlinePlainText(row.cells.getOrNull(c).orEmpty())
        if (text.isNotEmpty()) {
            out.add(MarkdownSearchLeaf("c$c", text))
        }
    }
}
