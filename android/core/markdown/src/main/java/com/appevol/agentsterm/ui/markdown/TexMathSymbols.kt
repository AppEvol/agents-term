package com.appevol.agentsterm.ui.markdown

import java.text.BreakIterator

private const val SUPERSCRIPT_PLAIN = "0123456789+-=()abcdefghijklmnoprstuvwxyz"
private const val SUPERSCRIPT_GLYPHS = "⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁼⁽⁾ᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖʳˢᵗᵘᵛʷˣʸᶻ"

private const val SUBSCRIPT_PLAIN = "0123456789+-=()aehijklmnoprstuvx"
private const val SUBSCRIPT_GLYPHS = "₀₁₂₃₄₅₆₇₈₉₊₋₌₍₎ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ"

internal val MATH_LIMIT_WORD_OPS = setOf("lim", "max", "min", "sup", "inf")

internal val MATH_PLAIN_WORD_OPS =
    setOf(
        "sin",
        "cos",
        "tan",
        "cot",
        "sec",
        "csc",
        "sinh",
        "cosh",
        "tanh",
        "coth",
        "log",
        "ln",
        "exp",
        "det",
        "arg",
        "dim",
        "gcd",
    )

private val BLACKBOARD_BOLD_UPPER =
    arrayOf(
        "𝔸",
        "𝔹",
        "ℂ",
        "𝔻",
        "𝔼",
        "𝔽",
        "𝔾",
        "ℍ",
        "𝕀",
        "𝕁",
        "𝕂",
        "𝕃",
        "𝕄",
        "ℕ",
        "𝕆",
        "ℙ",
        "ℚ",
        "ℝ",
        "𝕊",
        "𝕋",
        "𝕌",
        "𝕍",
        "𝕎",
        "𝕏",
        "𝕐",
        "ℤ",
    )

private val CALLIGRAPHIC_UPPER =
    arrayOf(
        "𝒜",
        "ℬ",
        "𝒞",
        "𝒟",
        "ℰ",
        "ℱ",
        "𝒢",
        "ℋ",
        "ℐ",
        "𝒥",
        "𝒦",
        "ℒ",
        "ℳ",
        "𝒩",
        "𝒪",
        "𝒫",
        "𝒬",
        "ℛ",
        "𝒮",
        "𝒯",
        "𝒰",
        "𝒱",
        "𝒲",
        "𝒳",
        "𝒴",
        "𝒵",
    )

private val TEX_DELIMITERS: Map<String, String> =
    mapOf(
        "langle" to "⟨",
        "rangle" to "⟩",
        "lbrace" to "{",
        "{" to "{",
        "rbrace" to "}",
        "}" to "}",
        "lbrack" to "[",
        "rbrack" to "]",
        "vert" to "|",
        "lvert" to "|",
        "rvert" to "|",
        "Vert" to "‖",
        "lVert" to "‖",
        "rVert" to "‖",
        "|" to "‖",
        "lfloor" to "⌊",
        "rfloor" to "⌋",
        "lceil" to "⌈",
        "rceil" to "⌉",
    )

private val TEX_SYMBOLS: Map<String, String> =
    mapOf(
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ϵ",
        "varepsilon" to "ε",
        "zeta" to "ζ",
        "eta" to "η",
        "theta" to "θ",
        "vartheta" to "ϑ",
        "iota" to "ι",
        "kappa" to "κ",
        "varkappa" to "ϰ",
        "lambda" to "λ",
        "mu" to "μ",
        "nu" to "ν",
        "xi" to "ξ",
        "pi" to "π",
        "varpi" to "ϖ",
        "rho" to "ρ",
        "varrho" to "ϱ",
        "sigma" to "σ",
        "varsigma" to "ς",
        "tau" to "τ",
        "upsilon" to "υ",
        "phi" to "ϕ",
        "varphi" to "φ",
        "chi" to "χ",
        "psi" to "ψ",
        "omega" to "ω",
        "Gamma" to "Γ",
        "Delta" to "Δ",
        "Theta" to "Θ",
        "Lambda" to "Λ",
        "Xi" to "Ξ",
        "Pi" to "Π",
        "Sigma" to "Σ",
        "Upsilon" to "Υ",
        "Phi" to "Φ",
        "Psi" to "Ψ",
        "Omega" to "Ω",
        "sum" to "∑",
        "prod" to "∏",
        "coprod" to "∐",
        "int" to "∫",
        "iint" to "∬",
        "iiint" to "∭",
        "oint" to "∮",
        "infty" to "∞",
        "partial" to "∂",
        "nabla" to "∇",
        "hbar" to "ℏ",
        "ell" to "ℓ",
        "Re" to "ℜ",
        "Im" to "ℑ",
        "aleph" to "ℵ",
        "imath" to "ı",
        "jmath" to "ȷ",
        "prime" to "′",
        "angle" to "∠",
        "dagger" to "†",
        "ddagger" to "‡",
        "pm" to "±",
        "mp" to "∓",
        "times" to "×",
        "cdot" to "·",
        "div" to "÷",
        "circ" to "∘",
        "bullet" to "∙",
        "oplus" to "⊕",
        "otimes" to "⊗",
        "odot" to "⊙",
        "le" to "≤",
        "leq" to "≤",
        "ge" to "≥",
        "geq" to "≥",
        "ne" to "≠",
        "neq" to "≠",
        "approx" to "≈",
        "propto" to "∝",
        "sim" to "∼",
        "simeq" to "≃",
        "cong" to "≅",
        "lesssim" to "≲",
        "gtrsim" to "≳",
        "ll" to "≪",
        "gg" to "≫",
        "perp" to "⊥",
        "parallel" to "∥",
        "mid" to "|",
        "colon" to ":",
        "star" to "⋆",
        "ast" to "∗",
        "equiv" to "≡",
        "in" to "∈",
        "notin" to "∉",
        "ni" to "∋",
        "subset" to "⊂",
        "subseteq" to "⊆",
        "supset" to "⊃",
        "supseteq" to "⊇",
        "cup" to "∪",
        "cap" to "∩",
        "bigcup" to "⋃",
        "bigcap" to "⋂",
        "bigwedge" to "⋀",
        "setminus" to "∖",
        "emptyset" to "∅",
        "varnothing" to "∅",
        "land" to "∧",
        "wedge" to "∧",
        "lor" to "∨",
        "vee" to "∨",
        "neg" to "¬",
        "lnot" to "¬",
        "top" to "⊤",
        "bot" to "⊥",
        "forall" to "∀",
        "exists" to "∃",
        "nexists" to "∄",
        "to" to "→",
        "rightarrow" to "→",
        "leftarrow" to "←",
        "leftrightarrow" to "↔",
        "mapsto" to "↦",
        "uparrow" to "↑",
        "downarrow" to "↓",
        "updownarrow" to "↕",
        "Leftarrow" to "⇐",
        "impliedby" to "⇐",
        "Rightarrow" to "⇒",
        "implies" to "⇒",
        "Leftrightarrow" to "⇔",
        "iff" to "⇔",
        "ldots" to "…",
        "dots" to "…",
        "cdots" to "⋯",
        "vdots" to "⋮",
        "ddots" to "⋱",
    )

internal fun texSymbol(name: String): String? = TEX_SYMBOLS[name] ?: TEX_DELIMITERS[name]

internal fun texDelimiter(name: String): String? = TEX_DELIMITERS[name]

internal fun texBlackboardBold(text: String): String? {
    if (text.isEmpty()) return ""
    val sb = StringBuilder(text.length * 2)
    for (ch in text) {
        if (ch !in 'A'..'Z') return null
        sb.append(BLACKBOARD_BOLD_UPPER[ch - 'A'])
    }
    return sb.toString()
}

internal fun texAccentChar(name: String): Char? =
    when (name) {
        "hat",
        "widehat" -> '\u0302'
        "bar" -> '\u0304'
        "tilde",
        "widetilde" -> '\u0303'
        "vec" -> '\u20D7'
        "dot" -> '\u0307'
        "ddot" -> '\u0308'
        else -> null
    }

internal const val COMBINING_OVERLINE = '\u0305'

/** Overlines every grapheme of [text] so the combining marks join into one continuous rule. */
internal fun texOverline(text: String): String {
    val iterator = BreakIterator.getCharacterInstance()
    iterator.setText(text)
    val sb = StringBuilder(text.length * 2)
    var start = iterator.first()
    var end = iterator.next()
    while (end != BreakIterator.DONE) {
        sb.append(text, start, end).append(COMBINING_OVERLINE)
        start = end
        end = iterator.next()
    }
    return sb.toString()
}

internal fun texCalligraphic(text: String): String? {
    if (text.isEmpty()) return ""
    val sb = StringBuilder(text.length * 2)
    for (ch in text) {
        if (ch !in 'A'..'Z') return null
        sb.append(CALLIGRAPHIC_UPPER[ch - 'A'])
    }
    return sb.toString()
}

internal fun isUnicodeScriptGlyph(ch: Char): Boolean =
    ch in SUPERSCRIPT_GLYPHS || ch in SUBSCRIPT_GLYPHS

internal fun texScript(text: String, superscript: Boolean): String? {
    val plain = if (superscript) SUPERSCRIPT_PLAIN else SUBSCRIPT_PLAIN
    val glyphs = if (superscript) SUPERSCRIPT_GLYPHS else SUBSCRIPT_GLYPHS
    val sb = StringBuilder(text.length)
    for (ch in text) {
        val index = plain.indexOf(ch)
        if (index == -1) return null
        sb.append(glyphs[index])
    }
    return sb.toString()
}
