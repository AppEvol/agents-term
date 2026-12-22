package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Immutable

/** Visual typography style for a leaf [MathNode.Text] run. */
enum class MathTextStyle {
    /** Italicized math identifiers (ASCII letters). */
    Variable,

    /** Upright digits, punctuation, and `\text` / `\mathrm` prose. */
    Upright,

    /** Bold upright math (`\mathbf`). */
    Bold,

    /** Named Roman operators (`sin`, `cos`, `lim`, `det`, `\operatorname{...}`). */
    Operator,

    /** Blackboard bold (`\mathbb{R}`, `\mathbb{C}`, ...). */
    Blackboard,

    /** Calligraphic (`\mathcal{J}`, ...). */
    Calligraphic,
}

enum class MathAccentKind {
    Hat,
    WideHat,
    Bar,

    /** Rule spanning the whole base (`\overline{AB}`). */
    Overline,
    Tilde,
    WideTilde,
    Vec,
    Dot,
    DDot,
}

enum class MathDelimiterKind {
    None,
    Paren,
    Bracket,
    Brace,
    Pipe,
    DoublePipe,
    Angle,
    Floor,
    Ceil,
}

enum class MathUnderOverKind {
    Underbrace,
    Overbrace,
    Underset,
    Overset,
}

enum class MathSpacingKind {
    Negative,
    Thin,
    Medium,
    Quad,
    QQuad,
}

enum class MathAlignment {
    Left,
    Center,
    Right,
}

/**
 * Immutable structured TeX math AST for display equations.
 *
 * Parsed off the UI thread by [TexMathAstParser] and measured/drawn on a single Compose `Canvas` in
 * `ui/markdown` so complex equations never create nested Compose layout trees.
 */
@Immutable
sealed interface MathNode {
    data class Row(val children: List<MathNode>) : MathNode

    data class Text(val text: String, val style: MathTextStyle) : MathNode

    /**
     * Binary (`+`, `-`, `·`, `×`) or relational (`=`, `≤`, `∈`, `→`) operator with math spacing.
     */
    data class Operator(val symbol: String, val isRelation: Boolean) : MathNode

    data class Space(val kind: MathSpacingKind) : MathNode

    data class Frac(
        val numerator: MathNode,
        val denominator: MathNode,
        val showRule: Boolean = true,
    ) : MathNode

    data class Sqrt(val radicand: MathNode, val index: MathNode? = null) : MathNode

    data class Script(
        val base: MathNode,
        val sub: MathNode? = null,
        val sup: MathNode? = null,
    ) : MathNode

    /**
     * Large display operator (`∑`, `∏`, `∫`, `∬`, `∮`, `lim`, etc.) with optional limits.
     *
     * [limitsAboveBelow] stacks limits vertically above/below the operator (standard for sums,
     * products, and word limits like `lim`), while `false` places limits neatly at the side
     * (standard for integrals).
     */
    data class LargeOp(
        val symbol: String,
        val isWordOp: Boolean = false,
        val lower: MathNode? = null,
        val upper: MathNode? = null,
        val limitsAboveBelow: Boolean = true,
    ) : MathNode

    data class Accent(val base: MathNode, val kind: MathAccentKind) : MathNode

    data class Delimited(
        val left: MathDelimiterKind,
        val right: MathDelimiterKind,
        val body: MathNode,
    ) : MathNode

    data class Matrix(
        val rows: List<List<MathNode>>,
        val left: MathDelimiterKind,
        val right: MathDelimiterKind,
        val alignments: List<MathAlignment> = emptyList(),
    ) : MathNode

    /** Multi-row aligned equation group (`aligned`), alternating right/left column alignment. */
    data class Aligned(
        val rows: List<List<MathNode>>,
        val extraRowGaps: List<Boolean> = emptyList(),
    ) : MathNode

    data class Boxed(val body: MathNode) : MathNode

    data class UnderOver(
        val body: MathNode,
        val annotation: MathNode,
        val kind: MathUnderOverKind,
    ) : MathNode

    /** Extensible arrow (`\xrightarrow[below]{above}` / `\xleftarrow[below]{above}`). */
    data class ExtensibleArrow(
        val isRight: Boolean,
        val above: MathNode,
        val below: MathNode? = null,
    ) : MathNode

    data class Substack(val rows: List<MathNode>) : MathNode
}

/** Builds a clean single/multi-line Unicode text fallback for accessibility and copy/debug use. */
fun mathNodeToPlainText(node: MathNode): String {
    val sb = StringBuilder()
    appendPlainText(node, sb)
    return sb.toString().trim()
}

private fun appendPlainText(node: MathNode, sb: StringBuilder) {
    when (node) {
        is MathNode.Row -> node.children.forEach { appendPlainText(it, sb) }
        is MathNode.Text -> sb.append(node.text)
        is MathNode.Operator -> sb.append(' ').append(node.symbol).append(' ')
        is MathNode.Space -> if (node.kind != MathSpacingKind.Negative) sb.append(' ')
        is MathNode.Frac -> appendFracPlainText(node, sb)
        is MathNode.Sqrt -> appendSqrtPlainText(node, sb)
        is MathNode.Script -> appendScriptPlainText(node, sb)
        is MathNode.LargeOp -> appendLargeOpPlainText(node, sb)
        is MathNode.Accent -> appendAccentPlainText(node, sb)
        is MathNode.Delimited -> {
            sb.append(delimiterOpenChar(node.left))
            appendPlainText(node.body, sb)
            sb.append(delimiterCloseChar(node.right))
        }
        is MathNode.Matrix -> appendMatrixPlainText(node, sb)
        is MathNode.Aligned -> appendAlignedPlainText(node, sb)
        is MathNode.Boxed -> appendPlainText(node.body, sb)
        is MathNode.UnderOver -> appendUnderOverPlainText(node, sb)
        is MathNode.ExtensibleArrow -> appendExtensibleArrowPlainText(node, sb)
        is MathNode.Substack -> appendSubstackPlainText(node, sb)
    }
}

private fun appendFracPlainText(node: MathNode.Frac, sb: StringBuilder) {
    if (!node.showRule) {
        appendPlainText(node.numerator, sb)
        sb.append(" choose ")
        appendPlainText(node.denominator, sb)
        return
    }
    sb.append('(')
    appendPlainText(node.numerator, sb)
    sb.append(")/(")
    appendPlainText(node.denominator, sb)
    sb.append(')')
}

private fun appendSqrtPlainText(node: MathNode.Sqrt, sb: StringBuilder) {
    node.index?.let { appendPlainText(it, sb) }
    sb.append("√(")
    appendPlainText(node.radicand, sb)
    sb.append(')')
}

private fun appendScriptPlainText(node: MathNode.Script, sb: StringBuilder) {
    appendPlainText(node.base, sb)
    node.sub?.let { appendScriptPart(it, superscript = false, sb) }
    node.sup?.let { appendScriptPart(it, superscript = true, sb) }
}

private fun appendLargeOpPlainText(node: MathNode.LargeOp, sb: StringBuilder) {
    sb.append(node.symbol)
    node.lower?.let { appendScriptPart(it, superscript = false, sb) }
    node.upper?.let { appendScriptPart(it, superscript = true, sb) }
    sb.append(' ')
}

private fun appendScriptPart(part: MathNode, superscript: Boolean, sb: StringBuilder) {
    val raw = mathNodeToPlainText(part)
    val marker = if (superscript) '^' else '_'
    sb.append(texScript(raw, superscript = superscript) ?: "$marker{$raw}")
}

private fun appendAccentPlainText(node: MathNode.Accent, sb: StringBuilder) {
    val baseText = mathNodeToPlainText(node.base)
    if (node.kind == MathAccentKind.Overline) {
        sb.append(texOverline(baseText))
        return
    }
    val combining =
        when (node.kind) {
            MathAccentKind.Hat,
            MathAccentKind.WideHat -> '\u0302'
            MathAccentKind.Bar -> '\u0304'
            MathAccentKind.Overline -> COMBINING_OVERLINE
            MathAccentKind.Tilde,
            MathAccentKind.WideTilde -> '\u0303'
            MathAccentKind.Vec -> '\u20D7'
            MathAccentKind.Dot -> '\u0307'
            MathAccentKind.DDot -> '\u0308'
        }
    sb.append(baseText)
    if (isSingleGrapheme(baseText)) sb.append(combining)
}

private fun appendMatrixPlainText(node: MathNode.Matrix, sb: StringBuilder) {
    sb.append(delimiterOpenChar(node.left))
    node.rows.forEachIndexed { r, row ->
        if (r > 0) sb.append("; ")
        row.forEachIndexed { c, cell ->
            if (c > 0) sb.append(", ")
            appendPlainText(cell, sb)
        }
    }
    sb.append(delimiterCloseChar(node.right))
}

private fun appendAlignedPlainText(node: MathNode.Aligned, sb: StringBuilder) {
    node.rows.forEachIndexed { r, row ->
        if (r > 0) sb.append('\n')
        row.forEachIndexed { c, cell ->
            if (c > 0) sb.append(' ')
            appendPlainText(cell, sb)
        }
    }
}

private fun appendUnderOverPlainText(node: MathNode.UnderOver, sb: StringBuilder) {
    appendPlainText(node.body, sb)
    sb.append(" [")
    appendPlainText(node.annotation, sb)
    sb.append(']')
}

private fun appendExtensibleArrowPlainText(node: MathNode.ExtensibleArrow, sb: StringBuilder) {
    sb.append(if (node.isRight) '→' else '←')
    node.below?.let { appendScriptPart(it, superscript = false, sb) }
    if (mathNodeToPlainText(node.above).isNotEmpty()) {
        appendScriptPart(node.above, superscript = true, sb)
    }
}

private fun appendSubstackPlainText(node: MathNode.Substack, sb: StringBuilder) {
    node.rows.forEachIndexed { i, row ->
        if (i > 0) sb.append("; ")
        appendPlainText(row, sb)
    }
}

internal fun delimiterOpenChar(kind: MathDelimiterKind): String =
    when (kind) {
        MathDelimiterKind.None -> ""
        MathDelimiterKind.Paren -> "("
        MathDelimiterKind.Bracket -> "["
        MathDelimiterKind.Brace -> "{"
        MathDelimiterKind.Pipe -> "|"
        MathDelimiterKind.DoublePipe -> "‖"
        MathDelimiterKind.Angle -> "⟨"
        MathDelimiterKind.Floor -> "⌊"
        MathDelimiterKind.Ceil -> "⌈"
    }

internal fun delimiterCloseChar(kind: MathDelimiterKind): String =
    when (kind) {
        MathDelimiterKind.None -> ""
        MathDelimiterKind.Paren -> ")"
        MathDelimiterKind.Bracket -> "]"
        MathDelimiterKind.Brace -> "}"
        MathDelimiterKind.Pipe -> "|"
        MathDelimiterKind.DoublePipe -> "‖"
        MathDelimiterKind.Angle -> "⟩"
        MathDelimiterKind.Floor -> "⌋"
        MathDelimiterKind.Ceil -> "⌉"
    }
