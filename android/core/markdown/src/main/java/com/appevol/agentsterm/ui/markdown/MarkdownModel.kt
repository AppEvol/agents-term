package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Immutable

/*
 * The parsed document. Everything here is an immutable value with structural equality, so while a
 * reply streams in Compose skips every block whose content did not change and only lays out the
 * last one again.
 */

enum class MdEmphasis {
    Italic,
    Bold,
    Strikethrough,
    Superscript,
    Subscript,
}

enum class MdAlertKind {
    Note,
    Tip,
    Important,
    Warning,
    Caution,
}

enum class MdAlign {
    Start,
    Center,
    End,
}

@Immutable
sealed interface MdInline {
    data class Text(val text: String) : MdInline

    data class Code(val code: String) : MdInline

    data class Styled(val emphasis: MdEmphasis, val children: List<MdInline>) : MdInline

    /** [target] is the raw link destination: a web URL, or a path on the VM. */
    data class Link(val target: String, val children: List<MdInline>) : MdInline

    /** An inline image `![alt](target)`; [alt] is plain text (or empty when omitted). */
    data class Image(val target: String, val alt: String) : MdInline

    /** A resolved GFM footnote marker (`[^label]`), numbered in first-reference order. */
    data class FootnoteRef(val label: String, val index: Int) : MdInline

    data object LineBreak : MdInline
}

/** One resolved GFM footnote definition rendered in [MdBlock.Footnotes]. */
@Immutable data class MdFootnote(val label: String, val index: Int, val blocks: List<MdBlock>)

/** [task] is null for a plain item, otherwise whether the task checkbox is ticked. */
@Immutable data class MdListItem(val task: Boolean?, val blocks: List<MdBlock>)

@Immutable data class MdTableRow(val cells: List<List<MdInline>>)

@Immutable
sealed interface MdBlock {
    data class Paragraph(val content: List<MdInline>) : MdBlock

    data class Heading(val level: Int, val content: List<MdInline>) : MdBlock

    data class CodeBlock(val language: String, val code: String) : MdBlock

    /** A standalone image paragraph (`![alt](target)`). */
    data class Image(val target: String, val alt: String) : MdBlock

    /** Structured TeX display math block rendered on a single pre-measured Canvas. */
    @Immutable
    data class MathBlock(val node: MathNode, val text: String) : MdBlock {
        private var cachedHashCode: Int = 0

        override fun hashCode(): Int {
            var h = cachedHashCode
            if (h == 0) {
                var result = node.hashCode()
                result = 31 * result + text.hashCode()
                h = if (result == 0) 1 else result
                cachedHashCode = h
            }
            return h
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is MathBlock) return false
            val h1 = cachedHashCode
            val h2 = other.cachedHashCode
            if (h1 != 0 && h2 != 0 && h1 != h2) return false
            return node == other.node && text == other.text
        }
    }

    data class Quote(val blocks: List<MdBlock>, val alert: MdAlertKind? = null) : MdBlock

    /** Collapsible HTML `<details>` block with an optional `<summary>` header. */
    data class Details(
        val summary: List<MdInline>,
        val blocks: List<MdBlock>,
        val open: Boolean = false,
    ) : MdBlock

    /** Resolved GFM footnote definitions appended at the bottom of the document. */
    data class Footnotes(val items: List<MdFootnote>) : MdBlock

    /** [tight] lists have no blank lines between items and render without paragraph gaps. */
    data class ItemList(
        val ordered: Boolean,
        val start: Int,
        val tight: Boolean,
        val items: List<MdListItem>,
    ) : MdBlock

    @Immutable
    data class Table(
        val alignments: List<MdAlign>,
        val header: MdTableRow,
        val rows: List<MdTableRow>,
    ) : MdBlock {
        // Memoized structural hash (0 = uncomputed sentinel, matching java.lang.String.hashCode)
        // so value-keyed table width caches stay O(1) on every scroll/measure frame.
        private var cachedHashCode: Int = 0

        override fun hashCode(): Int {
            var h = cachedHashCode
            if (h == 0) {
                var result = alignments.hashCode()
                result = 31 * result + header.hashCode()
                result = 31 * result + rows.hashCode()
                h = if (result == 0) 1 else result
                cachedHashCode = h
            }
            return h
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Table) return false
            val h1 = cachedHashCode
            val h2 = other.cachedHashCode
            if (h1 != 0 && h2 != 0 && h1 != h2) return false
            return alignments == other.alignments && header == other.header && rows == other.rows
        }
    }

    data object Rule : MdBlock
}
