package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.LinkReferenceDefinition
import org.commonmark.node.ListBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak
import org.commonmark.parser.IncludeSourceSpans
import org.commonmark.parser.Parser

/**
 * Metadata for a trailing unclosed top-level [FencedCodeBlock] used by the O(1) append fast path.
 */
data class OpenFenceInfo(
    val fenceChar: Char,
    val openingLength: Int,
    val indent: Int,
    val language: String,
    /** Line-start offset within the parsed input string where the opening fence begins. */
    val blockStartOffset: Int,
    /**
     * Offset immediately after the opening fence line's `\n`, or `null` if the line is still
     * incomplete.
     */
    val bodyStartOffset: Int?,
)

/**
 * A top-level parsed [MdBlock] paired with its parser-provided line-start offset in the input
 * string.
 */
data class TopLevelBlock(
    val block: MdBlock,
    /**
     * Line-start char offset in the parsed input string, or `-1` if no source span was attached.
     */
    val startOffset: Int,
)

/** Result of parsing a Markdown document with top-level source spans and structural metadata. */
data class ParsedDocument(
    val blocks: List<TopLevelBlock>,
    val hasLinkReferenceDefinition: Boolean,
    val trailingOpenFence: OpenFenceInfo?,
)

/**
 * Parses chat Markdown into [MdBlock]s with commonmark-java, the JVM reference implementation of
 * the CommonMark spec, plus the GitHub extensions agents use: tables, strikethrough, task lists and
 * bare URLs.
 *
 * Deliberate differences from the spec, because this renders chat messages and not documents:
 * - A single newline is a line break (as in GitHub comments), not a space.
 * - Indented code blocks are off. Agents fence their code, while text that merely happens to be
 *   indented by four spaces is common and must not turn into a code block.
 * - Raw HTML is shown as text; nothing is interpreted except `<br>`.
 * - `•` starts a list item like `-` does, because agents print it.
 */
object MarkdownParser {
    // Thread-safe and reusable, per the commonmark-java docs.
    private val plainParser: Parser = buildParser(IncludeSourceSpans.NONE)
    private val documentParser: Parser = buildParser(IncludeSourceSpans.BLOCKS)

    private fun buildParser(sourceSpans: IncludeSourceSpans): Parser =
        Parser.builder()
            .includeSourceSpans(sourceSpans)
            .extensions(
                listOf(
                    TablesExtension.create(),
                    StrikethroughExtension.create(),
                    TaskListItemsExtension.create(),
                    AutolinkExtension.create(),
                ),
            )
            .enabledBlockTypes(
                setOf(
                    Heading::class.java,
                    FencedCodeBlock::class.java,
                    ThematicBreak::class.java,
                    ListBlock::class.java,
                    BlockQuote::class.java,
                ),
            )
            .build()

    fun parse(markdown: String): List<MdBlock> {
        if (markdown.isEmpty()) return emptyList()
        return appTrace(AppTrace.MARKDOWN_PARSE_DOCUMENT) {
            val normalized = normalizeBullets(markdown)
            val document = plainParser.parse(normalized)
            blocks(document, state = null)
        }
    }

    fun parseDocument(markdown: String): ParsedDocument {
        if (markdown.isEmpty()) {
            return EMPTY_PARSED_DOCUMENT
        }
        return appTrace(AppTrace.MARKDOWN_PARSE_DOCUMENT) {
            val normalized = normalizeBullets(markdown)
            val document = documentParser.parse(normalized)
            var child: Node? = document.firstChild ?: return@appTrace EMPTY_PARSED_DOCUMENT

            val state = ConversionState()
            var firstBlock: TopLevelBlock? = null
            var topLevel: ArrayList<TopLevelBlock>? = null
            var lastAstNode: Node? = null
            var lastConverted: MdBlock? = null
            var lastStartOffset = -1

            while (child != null) {
                lastAstNode = child
                val converted = block(child, state)
                lastConverted = converted
                if (converted != null) {
                    val startOffset = blockLineStartOffset(normalized, child)
                    lastStartOffset = startOffset
                    val entry = TopLevelBlock(block = converted, startOffset = startOffset)
                    if (firstBlock == null) {
                        firstBlock = entry
                    } else {
                        val out =
                            topLevel
                                ?: ArrayList<TopLevelBlock>(4).also {
                                    it.add(firstBlock)
                                    topLevel = it
                                }
                        out.add(entry)
                    }
                } else {
                    lastStartOffset = -1
                }
                child = child.next
            }

            val openFence =
                if (lastAstNode is FencedCodeBlock) {
                    val language =
                        (lastConverted as? MdBlock.CodeBlock)?.language
                            ?: extractLanguage(lastAstNode.info)
                    extractOpenFenceInfo(
                        source = normalized,
                        fence = lastAstNode,
                        startOffset = lastStartOffset,
                        language = language,
                    )
                } else {
                    null
                }

            val resultBlocks =
                topLevel ?: if (firstBlock != null) listOf(firstBlock) else emptyList()
            ParsedDocument(
                blocks = resultBlocks,
                hasLinkReferenceDefinition = state.hasLinkReferenceDefinition,
                trailingOpenFence = openFence,
            )
        }
    }

    private class ConversionState {
        var hasLinkReferenceDefinition: Boolean = false
    }

    private fun extractOpenFenceInfo(
        source: String,
        fence: FencedCodeBlock,
        startOffset: Int,
        language: String,
    ): OpenFenceInfo? {
        val closingLen = fence.closingFenceLength
        if (closingLen != null && closingLen > 0) return null
        if (startOffset < 0) return null
        val fenceCharStr = fence.fenceCharacter
        if (fenceCharStr.isNullOrEmpty()) return null
        val openingLen = fence.openingFenceLength ?: return null
        if (openingLen < MIN_FENCE_LEN) return null
        val firstNewline = source.indexOf('\n', startOffset)
        val bodyStart = if (firstNewline == -1) null else firstNewline + 1
        return OpenFenceInfo(
            fenceChar = fenceCharStr[0],
            openingLength = openingLen,
            indent = fence.fenceIndent,
            language = language,
            blockStartOffset = startOffset,
            bodyStartOffset = bodyStart,
        )
    }

    private fun blockLineStartOffset(source: String, node: Node): Int {
        val spans = node.sourceSpans
        if (spans.isEmpty()) return -1
        val idx = spans[0].inputIndex.coerceIn(0, source.length)
        if (idx == 0) return 0
        val prevNewline = source.lastIndexOf('\n', idx - 1)
        return if (prevNewline == -1) 0 else prevNewline + 1
    }

    /**
     * Rewrites leading `• ` to `- ` outside fenced code while preserving exact string length and
     * line endings (`\r\n` vs `\n`) so parser [org.commonmark.node.SourceSpan] input indices match
     * the original [markdown] string 1:1.
     */
    private fun normalizeBullets(markdown: String): String {
        if ('•' !in markdown) return markdown
        var out: StringBuilder? = null
        var inFence = false
        var pos = 0
        val len = markdown.length
        while (pos < len) {
            val nlIdx = markdown.indexOf('\n', pos)
            val lineEnd = if (nlIdx == -1) len else nlIdx
            val contentEnd = trimTrailingCr(markdown, pos, lineEnd)
            val contentStart = skipLeadingIndent(markdown, pos, contentEnd)
            if (isFenceToggleLine(markdown, contentStart, contentEnd)) {
                inFence = !inFence
            } else if (!inFence && isDotBullet(markdown, contentStart, contentEnd)) {
                val builder = out ?: StringBuilder(markdown).also { out = it }
                builder.setCharAt(contentStart, '-')
            }
            pos = if (nlIdx == -1) len else nlIdx + 1
        }
        return out?.toString() ?: markdown
    }

    private fun trimTrailingCr(text: String, start: Int, end: Int): Int =
        if (end > start && text[end - 1] == '\r') end - 1 else end

    private fun skipLeadingIndent(text: String, start: Int, end: Int): Int {
        var i = start
        while (i < end && (text[i] == ' ' || text[i] == '\t')) i++
        return i
    }

    private fun isDotBullet(text: String, start: Int, end: Int): Boolean =
        start + 1 < end && text[start] == '•' && text[start + 1] == ' '

    private fun isFenceToggleLine(text: String, start: Int, end: Int): Boolean {
        if (end - start < MIN_FENCE_LEN) return false
        val ch = text[start]
        return (ch == '`' || ch == '~') && text[start + 1] == ch && text[start + 2] == ch
    }

    private fun extractLanguage(info: String?): String {
        if (info.isNullOrEmpty()) return ""
        val len = info.length
        var start = 0
        while (start < len && info[start].isWhitespace()) start++
        if (start == len) return ""
        var end = len
        while (end > start && info[end - 1].isWhitespace()) end--
        var spaceIdx = start
        while (spaceIdx < end && info[spaceIdx] != ' ') spaceIdx++
        return if (start == 0 && spaceIdx == len) info else info.substring(start, spaceIdx)
    }

    private fun trimTrailingNewlines(text: String?): String {
        if (text.isNullOrEmpty()) return ""
        var end = text.length
        while (end > 0 && text[end - 1] == '\n') end--
        return when (end) {
            0 -> ""
            text.length -> text
            else -> text.substring(0, end)
        }
    }

    private fun blocks(parent: Node, state: ConversionState?): List<MdBlock> {
        var child: Node? = parent.firstChild ?: return emptyList()
        var first: MdBlock? = null
        var list: ArrayList<MdBlock>? = null
        while (child != null) {
            val converted = block(child, state)
            if (converted != null) {
                if (first == null) {
                    first = converted
                } else {
                    val out =
                        list
                            ?: ArrayList<MdBlock>(4).also {
                                it.add(first)
                                list = it
                            }
                    out.add(converted)
                }
            }
            child = child.next
        }
        return list ?: if (first != null) listOf(first) else emptyList()
    }

    private fun block(node: Node, state: ConversionState?): MdBlock? =
        when (node) {
            is Paragraph -> MdBlock.Paragraph(inlines(node))

            is Heading -> MdBlock.Heading(node.level, inlines(node))

            is FencedCodeBlock ->
                MdBlock.CodeBlock(
                    language = extractLanguage(node.info),
                    code = trimTrailingNewlines(node.literal),
                )

            is IndentedCodeBlock -> MdBlock.CodeBlock("", trimTrailingNewlines(node.literal))

            is BlockQuote -> MdBlock.Quote(blocks(node, state))

            is BulletList -> itemList(node, ordered = false, start = 1, state = state)

            is OrderedList ->
                itemList(node, ordered = true, start = node.markerStartNumber ?: 1, state = state)

            is ThematicBreak -> MdBlock.Rule

            is TableBlock -> table(node)

            is HtmlBlock ->
                MdBlock.Paragraph(listOf(MdInline.Text(trimTrailingNewlines(node.literal))))

            is LinkReferenceDefinition -> {
                state?.hasLinkReferenceDefinition = true
                null
            }

            // An extension block this renderer does not know: keep its text rather than drop it.
            else -> {
                val content = inlines(node)
                if (content.isNotEmpty()) MdBlock.Paragraph(content) else null
            }
        }

    private fun itemList(
        list: ListBlock,
        ordered: Boolean,
        start: Int,
        state: ConversionState?,
    ): MdBlock.ItemList {
        var child = list.firstChild
        var first: MdListItem? = null
        var items: ArrayList<MdListItem>? = null
        while (child != null) {
            if (child is ListItem) {
                val marker = child.firstChild as? TaskListItemMarker
                val item = MdListItem(task = marker?.isChecked, blocks = blocks(child, state))
                if (first == null) {
                    first = item
                } else {
                    val out =
                        items
                            ?: ArrayList<MdListItem>(4).also {
                                it.add(first)
                                items = it
                            }
                    out.add(item)
                }
            }
            child = child.next
        }
        val resultItems = items ?: if (first != null) listOf(first) else emptyList()
        return MdBlock.ItemList(ordered, start, list.isTight, resultItems)
    }

    private fun table(table: TableBlock): MdBlock.Table {
        // TableBlock > TableHead/TableBody > TableRow > TableCell
        var alignments: ArrayList<MdAlign>? = null
        var header: MdTableRow? = null
        var bodyRows: ArrayList<MdTableRow>? = null

        var section = table.firstChild
        while (section != null) {
            var rowNode = section.firstChild
            while (rowNode != null) {
                if (rowNode is TableRow && header == null) {
                    val cellCount = countTableCells(rowNode)
                    val rowAlignments = ArrayList<MdAlign>(cellCount)
                    header = convertTableRow(rowNode, cellCount, rowAlignments)
                    alignments = rowAlignments
                } else if (rowNode is TableRow) {
                    val out = bodyRows ?: ArrayList<MdTableRow>().also { bodyRows = it }
                    out.add(convertTableRow(rowNode, alignments?.size ?: 4, alignmentsOut = null))
                }
                rowNode = rowNode.next
            }
            section = section.next
        }

        return MdBlock.Table(
            alignments = alignments ?: emptyList(),
            header = header ?: EMPTY_TABLE_ROW,
            rows = bodyRows ?: emptyList(),
        )
    }

    private fun convertTableRow(
        row: TableRow,
        initialCapacity: Int,
        alignmentsOut: ArrayList<MdAlign>?,
    ): MdTableRow {
        val rowCells = ArrayList<List<MdInline>>(initialCapacity)
        collectTableCells(row, rowCells, alignmentsOut)
        return MdTableRow(rowCells)
    }

    private fun countTableCells(row: TableRow): Int {
        var count = 0
        var child = row.firstChild
        while (child != null) {
            if (child is TableCell) count++
            child = child.next
        }
        return count
    }

    private fun collectTableCells(
        row: TableRow,
        cellsOut: ArrayList<List<MdInline>>,
        alignmentsOut: ArrayList<MdAlign>?,
    ) {
        var cellNode = row.firstChild
        while (cellNode != null) {
            if (cellNode is TableCell) {
                alignmentsOut?.add(
                    when (cellNode.alignment) {
                        TableCell.Alignment.CENTER -> MdAlign.Center
                        TableCell.Alignment.RIGHT -> MdAlign.End
                        else -> MdAlign.Start
                    },
                )
                cellsOut.add(inlines(cellNode))
            }
            cellNode = cellNode.next
        }
    }

    private fun inlines(parent: Node): List<MdInline> {
        val first = parent.firstChild ?: return emptyList()
        if (first.next == null) {
            return singleInline(first)
        }
        return multipleInlines(first)
    }

    private fun singleInline(node: Node): List<MdInline> =
        when (node) {
            is Text -> {
                val text = node.literal
                if (text.isNullOrEmpty()) emptyList() else listOf(MdInline.Text(text))
            }

            is Code -> listOf(MdInline.Code(node.literal.orEmpty()))

            is Emphasis -> listOf(MdInline.Styled(MdEmphasis.Italic, inlines(node)))

            is StrongEmphasis -> listOf(MdInline.Styled(MdEmphasis.Bold, inlines(node)))

            is Strikethrough -> listOf(MdInline.Styled(MdEmphasis.Strikethrough, inlines(node)))

            is Link -> listOf(MdInline.Link(node.destination.orEmpty(), inlines(node)))

            is Image -> listOf(imageLink(node))

            is SoftLineBreak,
            is HardLineBreak -> SINGLE_LINE_BREAK

            is HtmlInline -> {
                val html = node.literal.orEmpty()
                when {
                    isHtmlBreak(html) -> SINGLE_LINE_BREAK
                    html.isEmpty() -> emptyList()
                    else -> listOf(MdInline.Text(html))
                }
            }

            is TaskListItemMarker -> emptyList()

            else -> inlines(node)
        }

    private fun multipleInlines(first: Node): List<MdInline> {
        var out: ArrayList<MdInline>? = null
        var pendingText: String? = null
        var pendingBuilder: StringBuilder? = null

        var child: Node? = first
        while (child != null) {
            val textPiece = inlineTextOrNull(child)
            if (textPiece != null && textPiece.isNotEmpty()) {
                pendingBuilder = appendPending(pendingBuilder, pendingText, textPiece)
                pendingText = if (pendingBuilder == null) textPiece else null
            } else if (textPiece == null && child !is TaskListItemMarker) {
                val list = out ?: ArrayList<MdInline>(4).also { out = it }
                val flushed = pendingBuilder?.toString() ?: pendingText
                if (flushed != null) {
                    list.add(MdInline.Text(flushed))
                    pendingText = null
                    pendingBuilder = null
                }
                pendingText = appendNonTextInline(child, list)
            }
            child = child.next
        }

        val finalText = pendingBuilder?.toString() ?: pendingText
        val list = out
        return when {
            list != null -> {
                if (finalText != null) list.add(MdInline.Text(finalText))
                list
            }

            finalText != null -> listOf(MdInline.Text(finalText))

            else -> emptyList()
        }
    }

    private fun appendNonTextInline(node: Node, out: MutableList<MdInline>): String? {
        val inline = convertNonTextInline(node)
        if (inline != null) {
            out.add(inline)
            return null
        }
        return appendUnknownAndPopTrailingText(node, out)
    }

    private fun inlineTextOrNull(node: Node): String? =
        when (node) {
            is Text -> node.literal.orEmpty()

            is HtmlInline -> {
                val html = node.literal.orEmpty()
                if (isHtmlBreak(html)) null else html
            }

            else -> null
        }

    private fun appendPending(
        builder: StringBuilder?,
        pendingText: String?,
        addition: String,
    ): StringBuilder? =
        when {
            builder != null -> builder.append(addition)

            pendingText != null ->
                StringBuilder(pendingText.length + addition.length)
                    .append(pendingText)
                    .append(addition)

            else -> null
        }

    private fun convertNonTextInline(node: Node): MdInline? =
        when (node) {
            is Code -> MdInline.Code(node.literal.orEmpty())

            is Emphasis -> MdInline.Styled(MdEmphasis.Italic, inlines(node))

            is StrongEmphasis -> MdInline.Styled(MdEmphasis.Bold, inlines(node))

            is Strikethrough -> MdInline.Styled(MdEmphasis.Strikethrough, inlines(node))

            is Link -> MdInline.Link(node.destination.orEmpty(), inlines(node))

            // No image loading in chat: an image is a link to itself, labelled with its alt text.
            is Image -> imageLink(node)

            is SoftLineBreak,
            is HardLineBreak,
            is HtmlInline -> MdInline.LineBreak

            else -> null
        }

    private fun appendUnknownAndPopTrailingText(node: Node, out: MutableList<MdInline>): String? {
        appendUnknownChildren(node, out)
        val lastIdx = out.lastIndex
        if (lastIdx >= 0) {
            val last = out[lastIdx]
            if (last is MdInline.Text) {
                out.removeAt(lastIdx)
                return last.text
            }
        }
        return null
    }

    private fun appendUnknownChildren(parent: Node, out: MutableList<MdInline>) {
        var child = parent.firstChild
        while (child != null) {
            val textPiece = inlineTextOrNull(child)
            if (textPiece != null) {
                out.addText(textPiece)
            } else if (child !is TaskListItemMarker) {
                val inline = convertNonTextInline(child)
                if (inline != null) {
                    out.add(inline)
                } else {
                    appendUnknownChildren(child, out)
                }
            }
            child = child.next
        }
    }

    private fun imageLink(node: Image): MdInline.Link {
        val destination = node.destination.orEmpty()
        val first = node.firstChild
        val rawAlt =
            when {
                first == null -> ""
                first is Text && first.next == null -> first.literal.orEmpty()
                else -> StringBuilder().also { appendPlainText(node, it) }.toString()
            }
        val alt = rawAlt.ifBlank { destination }
        return MdInline.Link(destination, listOf(MdInline.Text(alt)))
    }

    private fun appendPlainText(parent: Node, out: StringBuilder) {
        var child = parent.firstChild
        while (child != null) {
            when (child) {
                is Text -> out.append(child.literal.orEmpty())

                is Code -> out.append(child.literal.orEmpty())

                is SoftLineBreak,
                is HardLineBreak -> out.append(' ')

                is HtmlInline -> {
                    val html = child.literal.orEmpty()
                    if (isHtmlBreak(html)) out.append(' ') else out.append(html)
                }

                is Image -> {
                    val nested = StringBuilder().also { appendPlainText(child, it) }.toString()
                    out.append(nested.ifBlank { child.destination.orEmpty() })
                }

                is TaskListItemMarker -> Unit

                else -> appendPlainText(child, out)
            }
            child = child.next
        }
    }

    /** Matches HTML `<br>` and `<br />` tags case-insensitively without allocating a `Matcher`. */
    private fun isHtmlBreak(html: String): Boolean {
        val len = html.length
        if (len < MIN_HTML_BREAK_LEN || html[0] != '<' || html[len - 1] != '>') return false
        val c1 = html[1]
        if (c1 != 'b' && c1 != 'B') return false
        val c2 = html[2]
        if (c2 != 'r' && c2 != 'R') return false
        var end = len - 1
        if (end > 3 && html[end - 1] == '/') end--
        for (i in 3 until end) {
            if (!isAsciiRegexWhitespace(html[i])) return false
        }
        return true
    }

    private fun isAsciiRegexWhitespace(ch: Char): Boolean =
        ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u000B' || ch == '\u000C'

    private const val MIN_FENCE_LEN = 3
    private const val MIN_HTML_BREAK_LEN = 4
    private val SINGLE_LINE_BREAK: List<MdInline> = listOf(MdInline.LineBreak)
    private val EMPTY_TABLE_ROW: MdTableRow = MdTableRow(emptyList())
    private val EMPTY_PARSED_DOCUMENT: ParsedDocument =
        ParsedDocument(
            blocks = emptyList(),
            hasLinkReferenceDefinition = false,
            trailingOpenFence = null,
        )

    /** Adjacent text nodes (commonmark splits at every `[`, `_`, …) become one. */
    private fun MutableList<MdInline>.addText(text: String) {
        if (text.isEmpty()) return
        val last = lastOrNull()
        if (last is MdInline.Text) set(lastIndex, MdInline.Text(last.text + text))
        else add(MdInline.Text(text))
    }
}
