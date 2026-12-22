package com.appevol.agentsterm.markdown

import java.text.BreakIterator

/** U+2032, which TeX draws for an apostrophe in math mode. */
internal const val MATH_PRIME = "′"

internal const val MAX_MATH_ROWS = 16
internal const val MAX_MATH_COLUMNS = 256
internal const val MAX_MATH_DEPTH = 32
internal const val MAX_MATH_GRID_COLUMNS = 16

internal enum class MathMode {
    Inline,
    Display,
    NestedDisplay,
}

internal enum class MathAnnotationPosition {
    Above,
    Below,
}

internal enum class InlineMathStyle {
    Bold,
    Italic,
    Superscript,
    Subscript,
}

internal sealed interface InlineMathSpan {
    data class Text(val text: String) : InlineMathSpan

    data class Styled(
        val style: InlineMathStyle,
        val children: List<InlineMathSpan>,
    ) : InlineMathSpan
}

internal fun coalesceInlineSpans(spans: List<InlineMathSpan>): List<InlineMathSpan> {
    if (spans.size <= 1) return spans
    val out = ArrayList<InlineMathSpan>(spans.size)
    for (span in spans) {
        val prev = out.lastOrNull()
        if (prev is InlineMathSpan.Text && span is InlineMathSpan.Text) {
            out[out.lastIndex] = InlineMathSpan.Text(prev.text + span.text)
        } else if (span !is InlineMathSpan.Text || span.text.isNotEmpty()) {
            out.add(span)
        }
    }
    return out
}

internal fun inlineMathSpansPlainText(spans: List<InlineMathSpan>): String = buildString {
    appendInlineMathSpansPlainText(spans, this)
}

private fun appendInlineMathSpansPlainText(spans: List<InlineMathSpan>, out: StringBuilder) {
    for (span in spans) {
        when (span) {
            is InlineMathSpan.Text -> out.append(span.text)
            is InlineMathSpan.Styled -> appendInlineMathSpansPlainText(span.children, out)
        }
    }
}

internal data class RenderedMath(
    val text: String,
    val requiredWidth: Int?,
    val inlineSpans: List<InlineMathSpan>? = null,
) {
    val isSpatial: Boolean
        get() = requiredWidth != null
}

internal class UnicodeMathLayout(
    val rows: List<String>,
    val baseline: Int,
    val spans: List<InlineMathSpan>? = null,
    val allowsScript: Boolean = false,
) {
    fun width(): Int = rows.maxOfOrNull(::mathDisplayWidth) ?: 0

    fun single(): String? = if (rows.size == 1) rows[0] else null

    fun effectiveSpans(): List<InlineMathSpan> {
        spans?.let {
            return it
        }
        val text = rows.joinToString("\n")
        return if (text.isEmpty()) emptyList() else listOf(InlineMathSpan.Text(text))
    }

    fun join(right: UnicodeMathLayout): UnicodeMathLayout? {
        val newBaseline = maxOf(baseline, right.baseline)
        val height =
            maxOf(
                newBaseline + rows.size - baseline,
                newBaseline + right.rows.size - right.baseline,
            )
        // Separate neighboring fraction bars so their numerators cannot become one number.
        val leftWidth = width() + if (rows.size > 1 && right.rows.size > 1) 1 else 0
        if (height > MAX_MATH_ROWS || leftWidth + right.width() > MAX_MATH_COLUMNS) {
            return null
        }
        val out = ArrayList<String>(height)
        for (index in 0 until height) {
            val sb = StringBuilder(leftWidth + right.width())
            val leftIdx = index - (newBaseline - baseline)
            if (leftIdx in rows.indices) {
                sb.append(rows[leftIdx])
            }
            val pad = leftWidth - mathDisplayWidth(sb.toString())
            if (pad > 0) sb.append(" ".repeat(pad))
            val rightIdx = index - (newBaseline - right.baseline)
            if (rightIdx in right.rows.indices) {
                sb.append(right.rows[rightIdx])
            }
            out.add(sb.toString())
        }
        val mergedSpans =
            if (spans == null && right.spans == null) {
                null
            } else {
                coalesceInlineSpans(effectiveSpans() + right.effectiveSpans())
            }
        return UnicodeMathLayout(rows = out, baseline = newBaseline, spans = mergedSpans)
    }

    fun annotated(
        annotation: UnicodeMathLayout,
        position: MathAnnotationPosition,
    ): UnicodeMathLayout? {
        val totalWidth = maxOf(width(), annotation.width())
        if (rows.size + annotation.rows.size > MAX_MATH_ROWS || totalWidth > MAX_MATH_COLUMNS) {
            return null
        }
        val newBaseline =
            when (position) {
                MathAnnotationPosition.Above -> baseline + annotation.rows.size
                MathAnnotationPosition.Below -> baseline
            }
        val parts =
            when (position) {
                MathAnnotationPosition.Above -> listOf(annotation, this)
                MathAnnotationPosition.Below -> listOf(this, annotation)
            }
        val out = ArrayList<String>(rows.size + annotation.rows.size)
        for (part in parts) {
            val padding = " ".repeat((totalWidth - part.width()) / 2)
            for (row in part.rows) {
                out.add(padding + row)
            }
        }
        return UnicodeMathLayout(rows = out, baseline = newBaseline)
    }

    companion object {
        fun text(value: String, allowsScript: Boolean = false): UnicodeMathLayout =
            UnicodeMathLayout(rows = listOf(value), baseline = 0, allowsScript = allowsScript)

        fun styled(
            fallback: String,
            style: InlineMathStyle,
            children: List<InlineMathSpan>,
        ): UnicodeMathLayout {
            if (children.isEmpty()) return text(fallback)
            return UnicodeMathLayout(
                rows = listOf(fallback),
                baseline = 0,
                spans = listOf(InlineMathSpan.Styled(style, children)),
            )
        }
    }
}

internal fun isSingleGrapheme(text: String): Boolean {
    if (text.isEmpty()) return false
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    val firstEnd = iterator.next()
    return firstEnd != BreakIterator.DONE && firstEnd == text.length
}

internal fun mathDisplayWidth(text: String): Int {
    var width = 0
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        i += Character.charCount(cp)
        width += codePointDisplayWidth(cp)
    }
    return width
}

private fun codePointDisplayWidth(cp: Int): Int {
    if (cp == 0) return 0
    return when (Character.getType(cp).toByte()) {
        Character.NON_SPACING_MARK,
        Character.ENCLOSING_MARK,
        Character.FORMAT,
        Character.CONTROL -> 0
        else -> if (isEastAsianWide(cp)) 2 else 1
    }
}

private fun isEastAsianWide(cp: Int): Boolean =
    cp >= 0x1100 &&
        (cp <= 0x115F ||
            cp == 0x2329 ||
            cp == 0x232A ||
            cp in 0x2E80..0x303E ||
            cp in 0x3040..0xA4CF ||
            cp in 0xAC00..0xD7A3 ||
            cp in 0xF900..0xFAFF ||
            cp in 0xFE10..0xFE19 ||
            cp in 0xFE30..0xFE6F ||
            cp in 0xFF00..0xFF60 ||
            cp in 0xFFE0..0xFFE6 ||
            cp in 0x20000..0x3FFFD)
