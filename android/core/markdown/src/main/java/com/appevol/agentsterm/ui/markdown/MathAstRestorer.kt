package com.appevol.agentsterm.ui.markdown

import org.commonmark.node.AbstractVisitor
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.parser.Parser

internal class SpatialMathTokens(
    val markerStart: Char,
    val markerBody: Char,
    val values: List<MdBlock.MathBlock>,
)

internal class ParsedMathAst(
    val document: Node,
    val spatialTokens: SpatialMathTokens?,
    val pendingMathStartOffset: Int,
)

internal fun parseAstWithMath(
    normalized: String,
    fallbackParser: Parser,
    mathAstParser: Parser,
): ParsedMathAst {
    val math = MathPreprocessor.preprocess(normalized, mathAstParser)
    if (math == null) {
        return ParsedMathAst(
            document = fallbackParser.parse(normalized),
            spatialTokens = null,
            pendingMathStartOffset = -1,
        )
    }
    val document = mathAstParser.parse(math.masked)
    val spatial = restoreMathInAst(document, math)
    return ParsedMathAst(
        document = document,
        spatialTokens = spatial,
        pendingMathStartOffset = math.pendingStart ?: -1,
    )
}

/**
 * Restores masked TeX math placeholders directly in CommonMark [Text] nodes using each node's
 * original [org.commonmark.node.SourceSpan] offsets so dropped GFM table cells cannot desync
 * subsequent replacements.
 */
internal fun restoreMathInAst(
    document: Node,
    math: MathPreprocessResult,
): SpatialMathTokens? {
    val replacements = math.replacements
    if (replacements.isEmpty()) return null
    val spatialValues = ArrayList<MdBlock.MathBlock>()
    var cursor = 0

    document.accept(
        object : AbstractVisitor() {
            override fun visit(text: Text) {
                val literal = text.literal ?: return
                if (literal.indexOf(math.markerStart) == -1) return
                val spans = text.sourceSpans
                if (spans.isNotEmpty()) {
                    val spanStart = spans.first().inputIndex
                    while (cursor < replacements.size && replacements[cursor].start < spanStart) {
                        cursor++
                    }
                }
                val restored =
                    replacePlaceholdersInLiteral(
                        literal = literal,
                        markerStart = math.markerStart,
                        markerBody = math.markerBody,
                        replacements = replacements,
                        startCursor = cursor,
                        spatialValues = spatialValues,
                    )
                text.literal = restored.text
                cursor = restored.nextCursor
            }
        },
    )

    return if (spatialValues.isEmpty()) {
        null
    } else {
        SpatialMathTokens(
            markerStart = math.markerStart,
            markerBody = math.markerBody,
            values = spatialValues,
        )
    }
}

private data class LiteralRestoreResult(val text: String, val nextCursor: Int)

private fun replacePlaceholdersInLiteral(
    literal: String,
    markerStart: Char,
    markerBody: Char,
    replacements: List<MathReplacement>,
    startCursor: Int,
    spatialValues: MutableList<MdBlock.MathBlock>,
): LiteralRestoreResult {
    val out = StringBuilder(literal.length)
    var i = 0
    var cursor = startCursor
    while (i < literal.length) {
        if (literal[i] == markerStart && cursor < replacements.size) {
            var end = i + 1
            while (end < literal.length && literal[end] == markerBody) {
                end++
            }
            val replacement = replacements[cursor++]
            val blockNode = replacement.blockNode
            if (blockNode != null) {
                val spatialIdx = spatialValues.size
                spatialValues.add(MdBlock.MathBlock(node = blockNode, text = replacement.rendered))
                out.append(markerStart).append(spatialIdx).append(markerBody)
            } else {
                out.append(replacement.rendered)
            }
            i = end
        } else {
            out.append(literal[i])
            i++
        }
    }
    return LiteralRestoreResult(text = out.toString(), nextCursor = cursor)
}

internal fun expandSpatialMathBlocks(
    blocks: List<MdBlock>,
    tokens: SpatialMathTokens?,
): List<MdBlock> {
    if (tokens == null) return blocks
    val out = ArrayList<MdBlock>(blocks.size)
    for (block in blocks) {
        appendExpandedBlock(block, tokens, out)
    }
    return out
}

internal fun expandSpatialTopLevelBlocks(
    blocks: List<TopLevelBlock>,
    tokens: SpatialMathTokens?,
): List<TopLevelBlock> {
    if (tokens == null) return blocks
    val out = ArrayList<TopLevelBlock>(blocks.size)
    for (entry in blocks) {
        val expanded = ArrayList<MdBlock>(1)
        appendExpandedBlock(entry.block, tokens, expanded)
        for (i in expanded.indices) {
            // Only the first block keeps the CommonMark block's startOffset so
            // StreamingMarkdownState
            // never freezes partway through a single split CommonMark paragraph.
            val offset = if (i == 0) entry.startOffset else -1
            out.add(TopLevelBlock(block = expanded[i], startOffset = offset))
        }
    }
    return out
}

private fun appendExpandedBlock(
    block: MdBlock,
    tokens: SpatialMathTokens,
    out: MutableList<MdBlock>,
) {
    when (block) {
        is MdBlock.Paragraph -> expandParagraph(block, tokens, out)

        is MdBlock.Quote ->
            out.add(block.copy(blocks = expandSpatialMathBlocks(block.blocks, tokens)))

        is MdBlock.Details ->
            out.add(
                block.copy(
                    summary = replaceTokensInInlines(block.summary, tokens),
                    blocks = expandSpatialMathBlocks(block.blocks, tokens),
                ),
            )

        is MdBlock.Footnotes ->
            out.add(
                block.copy(
                    items =
                        block.items.map { item ->
                            item.copy(blocks = expandSpatialMathBlocks(item.blocks, tokens))
                        },
                ),
            )

        is MdBlock.ItemList ->
            out.add(
                block.copy(
                    items =
                        block.items.map { item ->
                            item.copy(blocks = expandSpatialMathBlocks(item.blocks, tokens))
                        },
                ),
            )

        is MdBlock.Heading ->
            out.add(block.copy(content = replaceTokensInInlines(block.content, tokens)))

        is MdBlock.Table ->
            out.add(
                block.copy(
                    header = replaceTokensInRow(block.header, tokens),
                    rows = block.rows.map { replaceTokensInRow(it, tokens) },
                ),
            )

        is MdBlock.CodeBlock,
        is MdBlock.Image,
        is MdBlock.MathBlock,
        MdBlock.Rule -> out.add(block)
    }
}

private fun expandParagraph(
    paragraph: MdBlock.Paragraph,
    tokens: SpatialMathTokens,
    out: MutableList<MdBlock>,
) {
    if (!containsSpatialToken(paragraph.content, tokens.markerStart)) {
        out.add(paragraph)
        return
    }
    var pending = ArrayList<MdInline>()
    for (inline in paragraph.content) {
        if (inline is MdInline.Text && inline.text.indexOf(tokens.markerStart) != -1) {
            splitTextInline(inline.text, tokens, pending, out)
        } else {
            pending.add(replaceTokensInInline(inline, tokens))
        }
    }
    flushParagraph(pending, out)
}

private fun splitTextInline(
    text: String,
    tokens: SpatialMathTokens,
    pending: MutableList<MdInline>,
    out: MutableList<MdBlock>,
) {
    var i = 0
    while (i < text.length) {
        val markerIdx = text.indexOf(tokens.markerStart, i)
        if (markerIdx == -1) {
            if (i < text.length) pending.add(MdInline.Text(text.substring(i)))
            return
        }
        val bodyIdx = text.indexOf(tokens.markerBody, markerIdx + 1)
        val spatialIdx =
            if (bodyIdx != -1) text.substring(markerIdx + 1, bodyIdx).toIntOrNull() else null
        if (spatialIdx == null || spatialIdx !in tokens.values.indices) {
            pending.add(MdInline.Text(text.substring(i, markerIdx + 1)))
            i = markerIdx + 1
            continue
        }
        if (markerIdx > i) {
            pending.add(MdInline.Text(text.substring(i, markerIdx)))
        }
        flushParagraph(pending, out)
        out.add(tokens.values[spatialIdx])
        i = bodyIdx + 1
    }
}

private fun flushParagraph(pending: MutableList<MdInline>, out: MutableList<MdBlock>) {
    var start = 0
    while (start < pending.size && isBlankInline(pending[start])) start++
    var end = pending.size
    while (end > start && isBlankInline(pending[end - 1])) end--
    if (start < end) {
        out.add(MdBlock.Paragraph(pending.subList(start, end).toList()))
    }
    pending.clear()
}

private fun isBlankInline(inline: MdInline): Boolean =
    inline is MdInline.LineBreak || (inline is MdInline.Text && inline.text.isBlank())

private fun containsSpatialToken(inlines: List<MdInline>, markerStart: Char): Boolean =
    inlines.any { inline ->
        when (inline) {
            is MdInline.Text -> inline.text.indexOf(markerStart) != -1
            is MdInline.Styled -> containsSpatialToken(inline.children, markerStart)
            is MdInline.Link -> containsSpatialToken(inline.children, markerStart)
            is MdInline.Code,
            is MdInline.Image,
            is MdInline.FootnoteRef,
            MdInline.LineBreak -> false
        }
    }

private fun replaceTokensInRow(row: MdTableRow, tokens: SpatialMathTokens): MdTableRow =
    MdTableRow(row.cells.map { replaceTokensInInlines(it, tokens) })

private fun replaceTokensInInlines(
    inlines: List<MdInline>,
    tokens: SpatialMathTokens,
): List<MdInline> = inlines.map { replaceTokensInInline(it, tokens) }

private fun replaceTokensInInline(inline: MdInline, tokens: SpatialMathTokens): MdInline =
    when (inline) {
        is MdInline.Text ->
            if (inline.text.indexOf(tokens.markerStart) != -1) {
                MdInline.Text(flattenSpatialTokens(inline.text, tokens))
            } else {
                inline
            }

        is MdInline.Styled ->
            inline.copy(children = replaceTokensInInlines(inline.children, tokens))

        is MdInline.Link -> inline.copy(children = replaceTokensInInlines(inline.children, tokens))

        is MdInline.Code,
        is MdInline.Image,
        is MdInline.FootnoteRef,
        MdInline.LineBreak -> inline
    }

private fun flattenSpatialTokens(text: String, tokens: SpatialMathTokens): String {
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val markerIdx = text.indexOf(tokens.markerStart, i)
        if (markerIdx == -1) {
            sb.append(text, i, text.length)
            break
        }
        sb.append(text, i, markerIdx)
        val bodyIdx = text.indexOf(tokens.markerBody, markerIdx + 1)
        val spatialIdx =
            if (bodyIdx != -1) text.substring(markerIdx + 1, bodyIdx).toIntOrNull() else null
        if (spatialIdx != null && spatialIdx in tokens.values.indices) {
            sb.append(tokens.values[spatialIdx].text)
            i = bodyIdx + 1
        } else {
            sb.append(tokens.markerStart)
            i = markerIdx + 1
        }
    }
    return sb.toString()
}
