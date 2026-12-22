package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import java.util.Locale
import org.commonmark.ext.autolink.AutolinkExtension
import org.commonmark.ext.gfm.strikethrough.Strikethrough
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension
import org.commonmark.ext.gfm.tables.TableBlock
import org.commonmark.ext.gfm.tables.TableCell
import org.commonmark.ext.gfm.tables.TableRow
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.ext.task.list.items.TaskListItemMarker
import org.commonmark.ext.task.list.items.TaskListItemsExtension
import org.commonmark.node.Block
import org.commonmark.node.BlockQuote
import org.commonmark.node.BulletList
import org.commonmark.node.Code
import org.commonmark.node.CustomBlock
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
import org.commonmark.parser.SourceLine
import org.commonmark.parser.block.AbstractBlockParser
import org.commonmark.parser.block.AbstractBlockParserFactory
import org.commonmark.parser.block.BlockContinue
import org.commonmark.parser.block.BlockStart
import org.commonmark.parser.block.MatchedBlockParser
import org.commonmark.parser.block.ParserState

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
    val pendingMathStartOffset: Int = -1,
    val hasFootnoteDefinition: Boolean = false,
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
 * - Raw HTML is shown as text; nothing is interpreted except `<br>` and `<details>`/`<summary>`
 *   blocks (with inline `<strong>`, `<b>`, `<em>`, `<i>`, `<code>`, `<s>`, `<del>`, and `<br>`
 *   inside `<summary>`).
 * - GFM alerts (`> [!NOTE]`, `[!TIP]`, `[!IMPORTANT]`, `[!WARNING]`, `[!CAUTION]`) and footnotes
 *   (`[^id]` / `[^id]: ...`) are parsed into structured blocks and inlines.
 * - `•` starts a list item like `-` does, because agents print it.
 * - Strikethrough requires double tildes (`~~text~~`); single tildes stay literal so prose
 *   approximations (`~$100 ... ~$200`) and shell prompts (`user@host:~$`) are not crossed out.
 * - Inline (`$...$`, `\(...\)`) and display (`$$...$$`, `\[...\]`) TeX math is rendered to Unicode
 *   before Markdown consumes TeX escapes, falling back verbatim for unsupported expressions.
 */
object MarkdownParser {
    // Thread-safe and reusable, per the commonmark-java docs.
    private val plainParser: Parser = buildParser(IncludeSourceSpans.NONE)
    private val documentParser: Parser = buildParser(IncludeSourceSpans.BLOCKS)
    private val mathAstParser: Parser = buildParser(IncludeSourceSpans.BLOCKS_AND_INLINES)

    private fun buildParser(sourceSpans: IncludeSourceSpans): Parser =
        Parser.builder()
            .includeSourceSpans(sourceSpans)
            .extensions(
                listOf(
                    TablesExtension.create(),
                    StrikethroughExtension.builder().requireTwoTildes(true).build(),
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
            .customBlockParserFactory(DetailsBlockParser.Factory())
            .customBlockParserFactory(FootnoteDefinitionBlockParser.Factory())
            .build()

    fun parse(markdown: String): List<MdBlock> {
        if (markdown.isEmpty()) return emptyList()
        return appTrace(AppTrace.MARKDOWN_PARSE_DOCUMENT) {
            val normalized = normalizeDotBullets(markdown)
            val parsed = parseAstWithMath(normalized, plainParser, mathAstParser)
            val state = ConversionState()
            val rawBlocks = blocks(parsed.document, state = state)
            val withFootnotes = finalizeFootnotes(rawBlocks, state)
            expandSpatialMathBlocks(withFootnotes, parsed.spatialTokens)
        }
    }

    fun parseDocument(markdown: String): ParsedDocument {
        if (markdown.isEmpty()) {
            return EMPTY_PARSED_DOCUMENT
        }
        return appTrace(AppTrace.MARKDOWN_PARSE_DOCUMENT) {
            val normalized = normalizeDotBullets(markdown)
            val parsed = parseAstWithMath(normalized, documentParser, mathAstParser)
            convertTopLevelDocument(normalized, parsed)
        }
    }

    private fun convertTopLevelDocument(
        normalized: String,
        parsed: ParsedMathAst,
    ): ParsedDocument {
        var child: Node? = parsed.document.firstChild ?: return EMPTY_PARSED_DOCUMENT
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
            (lastAstNode as? FencedCodeBlock)?.let { fence ->
                val language =
                    (lastConverted as? MdBlock.CodeBlock)?.language ?: extractLanguage(fence.info)
                extractOpenFenceInfo(normalized, fence, lastStartOffset, language)
            }
        val rawBlocks = topLevel ?: if (firstBlock != null) listOf(firstBlock) else emptyList()
        val withFootnotes = finalizeTopLevelFootnotes(rawBlocks, state)
        return ParsedDocument(
            blocks = expandSpatialTopLevelBlocks(withFootnotes, parsed.spatialTokens),
            hasLinkReferenceDefinition = state.hasLinkReferenceDefinition,
            trailingOpenFence = openFence,
            pendingMathStartOffset = parsed.pendingMathStartOffset,
            hasFootnoteDefinition = state.footnoteDefs.isNotEmpty(),
        )
    }

    private class ConversionState(var detailsDepth: Int = 0) {
        var hasLinkReferenceDefinition: Boolean = false
        val footnoteDefs: LinkedHashMap<String, String> = LinkedHashMap()
    }

    /**
     * Converts a closed ` ```math ` fence into display math. An open (still streaming) fence or
     * unsupported TeX returns `null` and stays a code block.
     */
    private fun parseMathFence(fence: FencedCodeBlock): MdBlock.MathBlock? {
        if (fence.closingFenceLength == null) return null
        if (!extractLanguage(fence.info).equals("math", ignoreCase = true)) return null
        val node = TexMathAstParser.parse(fence.literal) ?: return null
        return MdBlock.MathBlock(node = node, text = mathNodeToPlainText(node))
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
            is Paragraph -> {
                val content = inlines(node)
                extractStandaloneImage(content) ?: MdBlock.Paragraph(content)
            }

            is Heading -> MdBlock.Heading(node.level, inlines(node))

            is FencedCodeBlock ->
                parseMathFence(node)
                    ?: MdBlock.CodeBlock(
                        language = extractLanguage(node.info),
                        code = trimTrailingNewlines(node.literal),
                    )

            is IndentedCodeBlock -> MdBlock.CodeBlock("", trimTrailingNewlines(node.literal))

            is BlockQuote -> parseBlockQuote(node, state)

            is DetailsBlock -> parseDetailsBlock(node, state)

            is FootnoteDefinitionBlock -> {
                if (state != null && !state.footnoteDefs.containsKey(node.label)) {
                    state.footnoteDefs[node.label] = node.bodyLines.joinToString("\n")
                }
                null
            }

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

    private fun parseBlockQuote(node: BlockQuote, state: ConversionState?): MdBlock.Quote =
        parseQuoteOrAlert(blocks(node, state))

    private fun parseDetailsBlock(node: DetailsBlock, state: ConversionState?): MdBlock {
        val currentDepth = state?.detailsDepth ?: 0
        if (currentDepth >= MAX_DETAILS_DEPTH) {
            return rawDetailsParagraph(node)
        }
        val childState = state ?: ConversionState()
        val prevDepth = childState.detailsDepth
        childState.detailsDepth = currentDepth + 1
        return try {
            buildDetailsBlock(
                node = node,
                parseBody = { body -> blocks(plainParser.parse(body), childState) },
                parseInlineSegment = { segment -> parseInlineParagraph(segment) },
                isBreak = ::isHtmlBreak,
            )
        } finally {
            childState.detailsDepth = prevDepth
        }
    }

    private fun parseInlineParagraph(segment: String): List<MdInline>? {
        val first = plainParser.parse(segment).firstChild
        return if (first is Paragraph) inlines(first) else null
    }

    private fun finalizeFootnotes(
        rawBlocks: List<MdBlock>,
        state: ConversionState,
    ): List<MdBlock> =
        finalizeDocumentFootnotes(rawBlocks, state.footnoteDefs) { body ->
            blocks(plainParser.parse(body), state = null)
        }

    private fun finalizeTopLevelFootnotes(
        rawBlocks: List<TopLevelBlock>,
        state: ConversionState,
    ): List<TopLevelBlock> =
        finalizeDocumentTopLevelFootnotes(rawBlocks, state.footnoteDefs) { body ->
            blocks(plainParser.parse(body), state = null)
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

            is Image -> listOf(imageInline(node))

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

            is Image -> imageInline(node)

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

    private fun extractStandaloneImage(content: List<MdInline>): MdBlock.Image? {
        var found: MdInline.Image? = null
        for (inline in content) {
            when (inline) {
                is MdInline.Image -> {
                    if (found != null) return null
                    found = inline
                }

                MdInline.LineBreak -> Unit

                is MdInline.Text -> if (inline.text.isNotBlank()) return null

                else -> return null
            }
        }
        return found?.let { MdBlock.Image(target = it.target, alt = it.alt) }
    }

    private fun imageInline(node: Image): MdInline.Image {
        val destination = node.destination.orEmpty()
        val first = node.firstChild
        val rawAlt =
            when {
                first == null -> ""
                first is Text && first.next == null -> first.literal.orEmpty()
                else -> StringBuilder().also { appendPlainText(node, it) }.toString()
            }
        return MdInline.Image(target = destination, alt = rawAlt.trim())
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

private const val DETAILS_MIN_FENCE_LEN = 3
private const val MAX_DETAILS_DEPTH = 16
private const val SUMMARY_MIN_HTML_BREAK_LEN = 4
private const val MAX_ENTITY_LENGTH = 10
private const val SUMMARY_CLOSE_TAG = "</summary>"
private const val DETAILS_CLOSE_TAG = "</details>"
private const val MAX_FOOTNOTE_LABEL_LEN = 64
private const val SUMMARY_MD_CHARS = "*`_~["
private val DEFAULT_DETAILS_SUMMARY: List<MdInline> = listOf(MdInline.Text("Details"))
private val SUMMARY_TAGS: List<Pair<String, MdEmphasis?>> =
    listOf(
        "strong" to MdEmphasis.Bold,
        "b" to MdEmphasis.Bold,
        "em" to MdEmphasis.Italic,
        "i" to MdEmphasis.Italic,
        "del" to MdEmphasis.Strikethrough,
        "s" to MdEmphasis.Strikethrough,
        "code" to null,
    )

private fun MutableList<MdInline>.appendMergedText(text: String) {
    if (text.isEmpty()) return
    val last = lastOrNull()
    if (last is MdInline.Text) set(lastIndex, MdInline.Text(last.text + text))
    else add(MdInline.Text(text))
}

private fun parseQuoteOrAlert(children: List<MdBlock>): MdBlock.Quote {
    val firstParagraph =
        children.firstOrNull() as? MdBlock.Paragraph ?: return MdBlock.Quote(children)
    val match = matchAlertMarker(firstParagraph.content) ?: return MdBlock.Quote(children)
    val restParagraph =
        if (match.remainingInlines.isEmpty()) null else MdBlock.Paragraph(match.remainingInlines)
    val alertBlocks =
        buildList(children.size) {
            if (restParagraph != null) add(restParagraph)
            for (i in 1 until children.size) add(children[i])
        }
    return MdBlock.Quote(blocks = alertBlocks, alert = match.kind)
}

private class AlertMatch(val kind: MdAlertKind, val remainingInlines: List<MdInline>)

private fun matchAlertMarker(content: List<MdInline>): AlertMatch? {
    val first = content.firstOrNull() as? MdInline.Text ?: return null
    val text = first.text
    if (!text.startsWith("[!")) return null
    val closeIdx = text.indexOf(']', startIndex = 2)
    if (closeIdx < 0) return null
    val kind =
        when (text.substring(2, closeIdx)) {
            "NOTE" -> MdAlertKind.Note
            "TIP" -> MdAlertKind.Tip
            "IMPORTANT" -> MdAlertKind.Important
            "WARNING" -> MdAlertKind.Warning
            "CAUTION" -> MdAlertKind.Caution
            else -> return null
        }
    val afterMarker = closeIdx + 1
    val remaining = ArrayList<MdInline>(content.size)
    when {
        afterMarker == text.length -> {
            val startIdx = if (content.size > 1 && content[1] === MdInline.LineBreak) 2 else 1
            for (i in startIdx until content.size) remaining.add(content[i])
        }

        text[afterMarker] == ' ' || text[afterMarker] == '\t' -> {
            val rest = text.substring(afterMarker).trimStart(' ', '\t')
            if (rest.isNotEmpty()) remaining.add(MdInline.Text(rest))
            for (i in 1 until content.size) remaining.add(content[i])
        }

        else -> return null
    }
    return AlertMatch(kind = kind, remainingInlines = remaining)
}

private fun rawDetailsParagraph(node: DetailsBlock): MdBlock.Paragraph {
    val sb = StringBuilder()
    sb.append(if (node.open) "<details open>" else "<details>")
    for (line in node.bodyLines) {
        sb.append('\n').append(line)
    }
    sb.append("\n</details>")
    return MdBlock.Paragraph(listOf(MdInline.Text(sb.toString())))
}

private fun buildDetailsBlock(
    node: DetailsBlock,
    parseBody: (String) -> List<MdBlock>,
    parseInlineSegment: (String) -> List<MdInline>?,
    isBreak: (String) -> Boolean,
): MdBlock.Details {
    val lines = node.bodyLines
    var startIdx = 0
    while (startIdx < lines.size && lines[startIdx].isBlank()) startIdx++
    val summaryExtraction = extractSummary(lines, startIdx)
    val summaryInlines =
        if (summaryExtraction.summaryRaw != null) {
            parseSummaryInlines(summaryExtraction.summaryRaw, parseInlineSegment, isBreak)
        } else {
            DEFAULT_DETAILS_SUMMARY
        }
    val bodyLines = ArrayList<String>()
    if (summaryExtraction.remainderAfterSummary.isNotBlank()) {
        bodyLines.add(summaryExtraction.remainderAfterSummary)
    }
    for (i in summaryExtraction.nextLineIndex until lines.size) {
        bodyLines.add(lines[i])
    }
    while (bodyLines.isNotEmpty() && bodyLines.first().isBlank()) bodyLines.removeAt(0)
    while (bodyLines.isNotEmpty() && bodyLines.last().isBlank()) {
        bodyLines.removeAt(bodyLines.lastIndex)
    }
    val bodyBlocks =
        if (bodyLines.isEmpty()) emptyList() else parseBody(bodyLines.joinToString("\n"))
    return MdBlock.Details(summary = summaryInlines, blocks = bodyBlocks, open = node.open)
}

private class SummaryExtraction(
    val summaryRaw: String?,
    val remainderAfterSummary: String,
    val nextLineIndex: Int,
)

private fun extractSummary(lines: List<String>, startIdx: Int): SummaryExtraction {
    if (startIdx >= lines.size) return SummaryExtraction(null, "", startIdx)
    val trimmedStart = lines[startIdx].trimStart()
    val openEnd = matchOpenTagEnd(trimmedStart, "summary")
    if (openEnd < 0) return SummaryExtraction(null, "", startIdx)
    val firstContent = trimmedStart.substring(openEnd)
    val closeOnFirst = indexOfCloseTag(firstContent, "summary")
    if (closeOnFirst >= 0) {
        return SummaryExtraction(
            summaryRaw = firstContent.substring(0, closeOnFirst),
            remainderAfterSummary = firstContent.substring(closeOnFirst + SUMMARY_CLOSE_TAG.length),
            nextLineIndex = startIdx + 1,
        )
    }
    val sb = StringBuilder(firstContent)
    var i = startIdx + 1
    while (i < lines.size) {
        val line = lines[i]
        val closeIdx = indexOfCloseTag(line, "summary")
        if (closeIdx >= 0) {
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(line, 0, closeIdx)
            return SummaryExtraction(
                summaryRaw = sb.toString(),
                remainderAfterSummary = line.substring(closeIdx + SUMMARY_CLOSE_TAG.length),
                nextLineIndex = i + 1,
            )
        }
        if (sb.isNotEmpty()) sb.append(' ')
        sb.append(line.trim())
        i++
    }
    return SummaryExtraction(
        summaryRaw = sb.toString(),
        remainderAfterSummary = "",
        nextLineIndex = lines.size,
    )
}

private fun parseSummaryInlines(
    raw: String,
    parseInlineSegment: (String) -> List<MdInline>?,
    isBreak: (String) -> Boolean,
): List<MdInline> {
    val result = ArrayList<MdInline>()
    parseSummarySegment(raw, 0, raw.length, result, parseInlineSegment, isBreak)
    return if (result.isEmpty()) DEFAULT_DETAILS_SUMMARY else result
}

private fun parseSummarySegment(
    raw: String,
    start: Int,
    end: Int,
    out: MutableList<MdInline>,
    parseInlineSegment: (String) -> List<MdInline>?,
    isBreak: (String) -> Boolean,
) {
    var i = start
    var textStart = start
    while (i < end) {
        val tag = if (raw[i] == '<') matchSummaryTag(raw, i, end, isBreak) else null
        val consumed =
            if (tag != null) {
                consumeSummaryTag(raw, textStart, i, end, tag, out, parseInlineSegment, isBreak)
            } else {
                -1
            }
        if (consumed < 0) {
            i++
        } else {
            i = consumed
            textStart = consumed
        }
    }
    if (textStart < end) {
        appendSummaryTextRun(raw.substring(textStart, end), out, parseInlineSegment)
    }
}

private fun consumeSummaryTag(
    raw: String,
    textStart: Int,
    tagStart: Int,
    end: Int,
    tag: SummaryTag,
    out: MutableList<MdInline>,
    parseInlineSegment: (String) -> List<MdInline>?,
    isBreak: (String) -> Boolean,
): Int {
    if (tag.isBreak) {
        appendSummaryTextRun(raw.substring(textStart, tagStart), out, parseInlineSegment)
        out.add(MdInline.LineBreak)
        return tag.endIndex
    }
    val closeStart = findMatchingCloseTag(raw, tag.endIndex, end, tag.name)
    if (closeStart < 0) return -1
    appendSummaryTextRun(raw.substring(textStart, tagStart), out, parseInlineSegment)
    val afterClose = raw.indexOf('>', closeStart) + 1
    if (tag.name == "code") {
        val decoded = decodeHtmlEntities(raw.substring(tag.endIndex, closeStart))
        if (decoded.isNotEmpty()) out.add(MdInline.Code(decoded))
    } else {
        val emphasis = tag.emphasis ?: return -1
        val children = ArrayList<MdInline>()
        parseSummarySegment(raw, tag.endIndex, closeStart, children, parseInlineSegment, isBreak)
        if (children.isNotEmpty()) {
            out.add(MdInline.Styled(emphasis, children))
        }
    }
    return afterClose
}

private class SummaryTag(
    val name: String,
    val endIndex: Int,
    val emphasis: MdEmphasis? = null,
    val isBreak: Boolean = false,
)

private fun matchSummaryTag(
    raw: String,
    start: Int,
    end: Int,
    isBreak: (String) -> Boolean,
): SummaryTag? {
    val slice = raw.substring(start, end)
    if (slice.length >= SUMMARY_MIN_HTML_BREAK_LEN) {
        val gt = slice.indexOf('>')
        if (gt > 0 && isBreak(slice.substring(0, gt + 1))) {
            return SummaryTag("br", start + gt + 1, isBreak = true)
        }
    }
    for ((name, emphasis) in SUMMARY_TAGS) {
        val tagEnd = matchOpenTagEnd(slice, name)
        if (tagEnd > 0) return SummaryTag(name, start + tagEnd, emphasis = emphasis)
    }
    return null
}

private fun findMatchingCloseTag(raw: String, from: Int, end: Int, name: String): Int {
    val needle = "</$name>"
    val idx = raw.indexOf(needle, from, ignoreCase = true)
    return if (idx in from until end) idx else -1
}

private fun appendSummaryTextRun(
    segment: String,
    out: MutableList<MdInline>,
    parseInlineSegment: (String) -> List<MdInline>?,
) {
    if (segment.isEmpty()) return
    val parsed = if (segment.any { it in SUMMARY_MD_CHARS }) parseInlineSegment(segment) else null
    if (parsed == null) {
        out.appendMergedText(decodeHtmlEntities(segment))
        return
    }
    for (inline in parsed) {
        if (inline is MdInline.Text) out.appendMergedText(inline.text) else out.add(inline)
    }
}

private fun decodeHtmlEntities(input: String): String {
    if (input.indexOf('&') < 0) return input
    val sb = StringBuilder(input.length)
    var i = 0
    val len = input.length
    while (i < len) {
        val semi = if (input[i] == '&') input.indexOf(';', i + 1) else -1
        val decoded =
            if (semi in (i + 2)..(i + MAX_ENTITY_LENGTH)) {
                decodeSingleEntity(input.substring(i + 1, semi))
            } else {
                null
            }
        if (decoded != null) {
            sb.append(decoded)
            i = semi + 1
        } else {
            sb.append(input[i])
            i++
        }
    }
    return sb.toString()
}

private fun decodeSingleEntity(entity: String): String? =
    when {
        entity == "lt" -> "<"
        entity == "gt" -> ">"
        entity == "amp" -> "&"
        entity == "quot" -> "\""
        entity == "apos" -> "'"
        entity == "nbsp" -> "\u00A0"
        entity.startsWith("#x") || entity.startsWith("#X") ->
            entity.substring(2).toIntOrNull(16)?.let(::codePointToString)
        entity.startsWith("#") -> entity.substring(1).toIntOrNull(10)?.let(::codePointToString)
        else -> null
    }

private fun codePointToString(codePoint: Int): String? =
    if (Character.isValidCodePoint(codePoint)) String(Character.toChars(codePoint)) else null

private fun finalizeDocumentFootnotes(
    rawBlocks: List<MdBlock>,
    defs: LinkedHashMap<String, String>,
    parseBody: (String) -> List<MdBlock>,
): List<MdBlock> {
    if (defs.isEmpty()) return rawBlocks
    val assigned = LinkedHashMap<String, Int>()
    val rewritten = rawBlocks.map { rewriteFootnoteRefsInBlock(it, defs.keys, assigned) }
    val items = buildFootnoteItems(defs, assigned, parseBody)
    return if (items.isEmpty()) rewritten else rewritten + MdBlock.Footnotes(items)
}

private fun finalizeDocumentTopLevelFootnotes(
    rawBlocks: List<TopLevelBlock>,
    defs: LinkedHashMap<String, String>,
    parseBody: (String) -> List<MdBlock>,
): List<TopLevelBlock> {
    if (defs.isEmpty()) return rawBlocks
    val assigned = LinkedHashMap<String, Int>()
    val rewritten = rawBlocks.map { entry ->
        entry.copy(block = rewriteFootnoteRefsInBlock(entry.block, defs.keys, assigned))
    }
    val items = buildFootnoteItems(defs, assigned, parseBody)
    if (items.isEmpty()) return rewritten
    return rewritten + TopLevelBlock(block = MdBlock.Footnotes(items), startOffset = -1)
}

private fun buildFootnoteItems(
    defs: LinkedHashMap<String, String>,
    assigned: LinkedHashMap<String, Int>,
    parseBody: (String) -> List<MdBlock>,
): List<MdFootnote> {
    val parsedBodies = LinkedHashMap<String, List<MdBlock>>(defs.size)
    for ((label, rawBody) in defs) {
        val bodyBlocks =
            if (rawBody.isBlank()) {
                emptyList()
            } else {
                parseBody(rawBody).map { rewriteFootnoteRefsInBlock(it, defs.keys, assigned) }
            }
        parsedBodies[label] = bodyBlocks
    }
    for (label in defs.keys) {
        if (!assigned.containsKey(label)) {
            assigned[label] = assigned.size + 1
        }
    }
    return assigned.entries
        .sortedBy { it.value }
        .map { (label, index) ->
            MdFootnote(label = label, index = index, blocks = parsedBodies[label].orEmpty())
        }
}

private fun rewriteFootnoteRefsInBlock(
    block: MdBlock,
    knownLabels: Set<String>,
    assigned: LinkedHashMap<String, Int>,
): MdBlock =
    when (block) {
        is MdBlock.Paragraph ->
            block.copy(
                content = rewriteFootnoteRefsInInlines(block.content, knownLabels, assigned),
            )

        is MdBlock.Heading ->
            block.copy(
                content = rewriteFootnoteRefsInInlines(block.content, knownLabels, assigned),
            )

        is MdBlock.Quote ->
            block.copy(
                blocks = block.blocks.map { rewriteFootnoteRefsInBlock(it, knownLabels, assigned) },
            )

        is MdBlock.Details ->
            block.copy(
                summary = rewriteFootnoteRefsInInlines(block.summary, knownLabels, assigned),
                blocks = block.blocks.map { rewriteFootnoteRefsInBlock(it, knownLabels, assigned) },
            )

        is MdBlock.ItemList ->
            block.copy(
                items =
                    block.items.map { item ->
                        item.copy(
                            blocks =
                                item.blocks.map {
                                    rewriteFootnoteRefsInBlock(it, knownLabels, assigned)
                                },
                        )
                    },
            )

        is MdBlock.Table ->
            block.copy(
                header = rewriteFootnoteRefsInRow(block.header, knownLabels, assigned),
                rows = block.rows.map { rewriteFootnoteRefsInRow(it, knownLabels, assigned) },
            )

        is MdBlock.CodeBlock,
        is MdBlock.Image,
        is MdBlock.MathBlock,
        is MdBlock.Footnotes,
        MdBlock.Rule -> block
    }

private fun rewriteFootnoteRefsInRow(
    row: MdTableRow,
    knownLabels: Set<String>,
    assigned: LinkedHashMap<String, Int>,
): MdTableRow =
    MdTableRow(row.cells.map { rewriteFootnoteRefsInInlines(it, knownLabels, assigned) })

private fun rewriteFootnoteRefsInInlines(
    inlines: List<MdInline>,
    knownLabels: Set<String>,
    assigned: LinkedHashMap<String, Int>,
): List<MdInline> {
    var changed = false
    val out = ArrayList<MdInline>(inlines.size)
    for (inline in inlines) {
        when (inline) {
            is MdInline.Text -> {
                val replaced = replaceFootnoteRefsInText(inline.text, knownLabels, assigned)
                if (replaced != null) {
                    changed = true
                    out.addAll(replaced)
                } else {
                    out.add(inline)
                }
            }

            is MdInline.Styled -> {
                val children = rewriteFootnoteRefsInInlines(inline.children, knownLabels, assigned)
                if (children !== inline.children) changed = true
                out.add(
                    if (children !== inline.children) inline.copy(children = children) else inline,
                )
            }

            is MdInline.Link -> {
                val children = rewriteFootnoteRefsInInlines(inline.children, knownLabels, assigned)
                if (children !== inline.children) changed = true
                out.add(
                    if (children !== inline.children) inline.copy(children = children) else inline,
                )
            }

            is MdInline.Code,
            is MdInline.Image,
            is MdInline.FootnoteRef,
            MdInline.LineBreak -> out.add(inline)
        }
    }
    return if (changed) out else inlines
}

private fun replaceFootnoteRefsInText(
    text: String,
    knownLabels: Set<String>,
    assigned: LinkedHashMap<String, Int>,
): List<MdInline>? {
    if (text.indexOf("[^") < 0) return null
    var out: ArrayList<MdInline>? = null
    var lastEnd = 0
    var i = 0
    while (i < text.length) {
        val open = text.indexOf("[^", i)
        if (open < 0) break
        val close = text.indexOf(']', open + 2)
        if (close < 0) break
        val label = text.substring(open + 2, close)
        if (label in knownLabels) {
            val list = out ?: ArrayList<MdInline>(4).also { out = it }
            if (open > lastEnd) list.add(MdInline.Text(text.substring(lastEnd, open)))
            val index = assigned.getOrPut(label) { assigned.size + 1 }
            list.add(MdInline.FootnoteRef(label = label, index = index))
            lastEnd = close + 1
            i = close + 1
        } else {
            i = open + 2
        }
    }
    val list = out ?: return null
    if (lastEnd < text.length) list.add(MdInline.Text(text.substring(lastEnd)))
    return list
}

private fun matchOpenTagEnd(text: String, tagName: String): Int {
    if (text.length < tagName.length + 2 || text[0] != '<') return -1
    if (!text.regionMatches(1, tagName, 0, tagName.length, ignoreCase = true)) return -1
    val afterName = 1 + tagName.length
    val next = text[afterName]
    if (next != '>' && !next.isWhitespace()) return -1
    val gt = text.indexOf('>', afterName)
    if (gt < 0 || text[gt - 1] == '/') return -1
    return gt + 1
}

private fun hasOpenAttribute(openTag: String): Boolean {
    val lower = openTag.lowercase(Locale.ROOT)
    val idx = lower.indexOf("open")
    if (idx < 0) return false
    val beforeOk = idx == 0 || lower[idx - 1].isWhitespace()
    val after = idx + 4
    val afterOk =
        after >= lower.length ||
            lower[after].isWhitespace() ||
            lower[after] == '>' ||
            lower[after] == '='
    return beforeOk && afterOk
}

private fun indexOfCloseTag(text: String, tagName: String): Int =
    text.indexOf("</$tagName>", ignoreCase = true)

private class DetailsBlock(val open: Boolean) : CustomBlock(), MathRestorableLines {
    override val bodyLines = ArrayList<String>()
}

private class DetailsBlockParser(open: Boolean) : AbstractBlockParser() {
    private val block = DetailsBlock(open = open)
    private var nestedDepth = 0
    private var closed = false
    private var fenceChar: Char? = null
    private var fenceLen = 0

    override fun getBlock(): Block = block

    override fun canHaveLazyContinuationLines(): Boolean = false

    override fun tryContinue(state: ParserState): BlockContinue {
        if (closed) return BlockContinue.finished()
        val line = state.line.content.toString()
        val nonSpace = state.nextNonSpaceIndex
        if (updateFenceState(line, nonSpace)) {
            return BlockContinue.atIndex(state.index)
        }
        val trimmedStart = if (nonSpace < line.length) line.substring(nonSpace) else ""
        if (matchOpenTagEnd(trimmedStart, "details") > 0) {
            nestedDepth++
            return BlockContinue.atIndex(state.index)
        }
        val trimmed = trimmedStart.trimEnd()
        if (trimmed.equals(DETAILS_CLOSE_TAG, ignoreCase = true)) {
            if (nestedDepth > 0) {
                nestedDepth--
                return BlockContinue.atIndex(state.index)
            }
            closed = true
            return BlockContinue.atIndex(line.length)
        }
        if (
            nestedDepth == 0 &&
                trimmed.length > DETAILS_CLOSE_TAG.length &&
                trimmed.endsWith(DETAILS_CLOSE_TAG, ignoreCase = true)
        ) {
            block.bodyLines.add(trimmed.substring(0, trimmed.length - DETAILS_CLOSE_TAG.length))
            closed = true
            return BlockContinue.atIndex(line.length)
        }
        return BlockContinue.atIndex(state.index)
    }

    private fun updateFenceState(line: String, start: Int): Boolean {
        if (start >= line.length) return fenceChar != null
        val ch = line[start]
        if (ch == '`' || ch == '~') {
            var end = start
            while (end < line.length && line[end] == ch) end++
            val runLen = end - start
            if (fenceChar == null && runLen >= DETAILS_MIN_FENCE_LEN) {
                fenceChar = ch
                fenceLen = runLen
                return true
            }
            if (fenceChar == ch && runLen >= fenceLen && line.substring(end).isBlank()) {
                fenceChar = null
                fenceLen = 0
                return true
            }
        }
        return fenceChar != null
    }

    override fun addLine(line: SourceLine) {
        if (!closed) {
            block.bodyLines.add(line.content.toString())
        }
    }

    class Factory : AbstractBlockParserFactory() {
        override fun tryStart(
            state: ParserState,
            matchedBlockParser: MatchedBlockParser,
        ): BlockStart? {
            if (state.indent >= 4) return BlockStart.none()
            val line = state.line.content.toString()
            val nonSpace = state.nextNonSpaceIndex
            if (nonSpace >= line.length || line[nonSpace] != '<') return BlockStart.none()
            val rest = line.substring(nonSpace)
            val openEnd = matchOpenTagEnd(rest, "details")
            if (openEnd < 0) return BlockStart.none()
            val parser = DetailsBlockParser(open = hasOpenAttribute(rest.substring(0, openEnd)))
            val trailing = rest.substring(openEnd)
            if (trailing.isNotBlank()) {
                val trimmedTrailing = trailing.trimEnd()
                if (trimmedTrailing.endsWith(DETAILS_CLOSE_TAG, ignoreCase = true)) {
                    val inner =
                        trimmedTrailing.substring(
                            0,
                            trimmedTrailing.length - DETAILS_CLOSE_TAG.length,
                        )
                    if (inner.isNotBlank()) parser.block.bodyLines.add(inner)
                    parser.closed = true
                } else {
                    parser.block.bodyLines.add(trailing)
                }
            }
            return BlockStart.of(parser).atIndex(line.length)
        }
    }
}

private class FootnoteDefinitionBlock(val label: String) : CustomBlock(), MathRestorableLines {
    override val bodyLines = ArrayList<String>()
}

private class FootnoteDefinitionBlockParser(label: String) : AbstractBlockParser() {
    private val block = FootnoteDefinitionBlock(label = label)

    override fun getBlock(): Block = block

    override fun canHaveLazyContinuationLines(): Boolean = false

    override fun tryContinue(state: ParserState): BlockContinue? =
        when {
            state.isBlank -> BlockContinue.none()
            state.indent >= 2 -> BlockContinue.atColumn(state.column + 2)
            else -> BlockContinue.none()
        }

    override fun addLine(line: SourceLine) {
        block.bodyLines.add(line.content.toString())
    }

    class Factory : AbstractBlockParserFactory() {
        override fun tryStart(
            state: ParserState,
            matchedBlockParser: MatchedBlockParser,
        ): BlockStart? {
            if (state.indent >= 4) return BlockStart.none()
            val line = state.line.content.toString()
            val nonSpace = state.nextNonSpaceIndex
            if (nonSpace + 4 >= line.length) return BlockStart.none()
            if (line[nonSpace] != '[' || line[nonSpace + 1] != '^') return BlockStart.none()
            val close = line.indexOf("]:", nonSpace + 2)
            if (close < 0) return BlockStart.none()
            val label = line.substring(nonSpace + 2, close)
            if (!isValidFootnoteLabel(label)) return BlockStart.none()
            val afterColon = close + 2
            if (afterColon < line.length && line[afterColon] != ' ' && line[afterColon] != '\t') {
                return BlockStart.none()
            }
            val contentStart = if (afterColon < line.length) afterColon + 1 else afterColon
            return BlockStart.of(FootnoteDefinitionBlockParser(label)).atIndex(contentStart)
        }

        private fun isValidFootnoteLabel(label: String): Boolean {
            if (label.isEmpty() || label.length > MAX_FOOTNOTE_LABEL_LEN) return false
            return label.none { it.isWhitespace() || it == '[' || it == ']' }
        }
    }
}
