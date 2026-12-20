package com.appevol.agentsterm.ui.markdown

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import com.appevol.agentsterm.ui.theme.AppTheme
import java.util.LinkedHashMap
import java.util.Locale

private const val MAX_HIGHLIGHT_CHARS = 64_000

internal enum class CodeLanguageKind {
    NONE,
    DIFF,
    PYTHON,
    KOTLIN_JAVA,
    JS_TS,
    RUST,
    JSON,
    BASH,
    MARKDOWN,
    SQL,
}

@Immutable
internal data class CodeSyntaxPalette(
    val keyword: Color,
    val string: Color,
    val comment: Color,
    val number: Color,
    val type: Color,
    val keyOrMeta: Color,
    val diffAddedText: Color,
    val diffAddedBg: Color,
    val diffRemovedText: Color,
    val diffRemovedBg: Color,
    val diffHunkText: Color,
    val diffHunkBg: Color,
    val diffMetaText: Color,
)

@Immutable
internal data class DiffLineBand(
    val startOffset: Int,
    val color: Color,
)

@Immutable
internal data class HighlightedCode(
    val text: AnnotatedString,
    val diffBands: List<DiffLineBand> = emptyList(),
)

@Composable
internal fun rememberCodeSyntaxPalette(): CodeSyntaxPalette {
    val semantic = AppTheme.colors
    val scheme = MaterialTheme.colorScheme
    val isDark = AppTheme.isDark
    return remember(semantic, scheme, isDark) {
        val diffAlpha = if (isDark) 0.16f else 0.11f
        val hunkAlpha = if (isDark) 0.13f else 0.09f
        CodeSyntaxPalette(
            keyword = semantic.accent,
            string = semantic.success,
            comment = scheme.onSurfaceVariant.copy(alpha = 0.78f),
            number = semantic.warning,
            type = semantic.info,
            keyOrMeta = scheme.primary,
            diffAddedText = semantic.success,
            diffAddedBg = semantic.success.copy(alpha = diffAlpha),
            diffRemovedText = semantic.danger,
            diffRemovedBg = semantic.danger.copy(alpha = diffAlpha),
            diffHunkText = semantic.info,
            diffHunkBg = semantic.info.copy(alpha = hunkAlpha),
            diffMetaText = scheme.onSurfaceVariant,
        )
    }
}

internal fun resolveCodeLanguage(language: String): CodeLanguageKind {
    val normalized = language.trim().lowercase(Locale.ROOT)
    return when (normalized) {
        "diff",
        "patch",
        "udiff" -> CodeLanguageKind.DIFF

        "python",
        "py" -> CodeLanguageKind.PYTHON

        "kotlin",
        "kt",
        "kts",
        "java" -> CodeLanguageKind.KOTLIN_JAVA

        "typescript",
        "ts",
        "tsx",
        "javascript",
        "js",
        "jsx",
        "mjs",
        "cjs" -> CodeLanguageKind.JS_TS

        "rust",
        "rs" -> CodeLanguageKind.RUST

        "json",
        "jsonc" -> CodeLanguageKind.JSON

        "bash",
        "sh",
        "shell",
        "zsh",
        "console" -> CodeLanguageKind.BASH

        "markdown",
        "md" -> CodeLanguageKind.MARKDOWN

        "sql" -> CodeLanguageKind.SQL

        else -> CodeLanguageKind.NONE
    }
}

/**
 * Per-tab bounded LRU cache of syntax-highlighted code blocks and virtualized code chunks.
 *
 * Keyed by source text, normalized [CodeLanguageKind] (so aliases like `kt`/`kotlin` share an
 * entry), and [CodeSyntaxPalette] (so theme switches invalidate cleanly). Uses pure-Java
 * [LinkedHashMap] (matching [MathLayoutCache] and [InlineTextCache]) and bounds both entry count
 * and total cached characters so large blocks cannot grow tab memory unboundedly.
 */
internal class CodeHighlightCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxTotalChars: Int = DEFAULT_MAX_TOTAL_CHARS,
) {
    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxTotalChars > 0) { "maxTotalChars must be positive" }
    }

    private val cache = LinkedHashMap<Key, HighlightedCode>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var totalChars: Int = 0

    internal val size: Int
        get() = cache.size

    internal val cachedChars: Int
        get() = totalChars

    data class Key(
        val code: String,
        val language: CodeLanguageKind,
        val palette: CodeSyntaxPalette,
    )

    fun getOrHighlight(
        code: String,
        language: String,
        palette: CodeSyntaxPalette,
    ): HighlightedCode {
        if (code.isEmpty() || code.length > MAX_HIGHLIGHT_CHARS) {
            return HighlightedCode(AnnotatedString(code))
        }
        val kind = resolveCodeLanguage(language)
        if (kind == CodeLanguageKind.NONE) {
            return HighlightedCode(AnnotatedString(code))
        }
        val key = Key(code = code, language = kind, palette = palette)
        cache[key]?.let {
            return it
        }
        val highlighted = highlightCode(code, kind, palette)
        if (code.length <= maxTotalChars) {
            cache[key] = highlighted
            totalChars += code.length
            trimToBounds()
        }
        return highlighted
    }

    fun clear() {
        cache.clear()
        totalChars = 0
    }

    private fun trimToBounds() {
        val iterator = cache.entries.iterator()
        while ((cache.size > maxEntries || totalChars > maxTotalChars) && iterator.hasNext()) {
            val eldest = iterator.next()
            totalChars -= eldest.key.code.length
            iterator.remove()
        }
    }

    companion object {
        const val DEFAULT_MAX_ENTRIES = 128
        const val DEFAULT_MAX_TOTAL_CHARS = 256_000
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}

internal fun highlightCode(
    code: String,
    language: String,
    palette: CodeSyntaxPalette,
): HighlightedCode {
    if (code.isEmpty() || code.length > MAX_HIGHLIGHT_CHARS) {
        return HighlightedCode(AnnotatedString(code))
    }
    val kind = resolveCodeLanguage(language)
    if (kind == CodeLanguageKind.NONE) {
        return HighlightedCode(AnnotatedString(code))
    }
    return highlightCode(code, kind, palette)
}

private fun highlightCode(
    code: String,
    kind: CodeLanguageKind,
    palette: CodeSyntaxPalette,
): HighlightedCode =
    when (kind) {
        CodeLanguageKind.DIFF -> highlightDiff(code, palette)
        CodeLanguageKind.JSON -> HighlightedCode(highlightJson(code, palette))
        CodeLanguageKind.MARKDOWN -> HighlightedCode(highlightMarkdown(code, palette))
        CodeLanguageKind.BASH -> HighlightedCode(highlightGeneric(code, BASH_SPEC, palette))
        CodeLanguageKind.PYTHON -> HighlightedCode(highlightGeneric(code, PYTHON_SPEC, palette))
        CodeLanguageKind.KOTLIN_JAVA ->
            HighlightedCode(highlightGeneric(code, KOTLIN_JAVA_SPEC, palette))
        CodeLanguageKind.JS_TS -> HighlightedCode(highlightGeneric(code, JS_TS_SPEC, palette))
        CodeLanguageKind.RUST -> HighlightedCode(highlightGeneric(code, RUST_SPEC, palette))
        CodeLanguageKind.SQL -> HighlightedCode(highlightGeneric(code, SQL_SPEC, palette))
        CodeLanguageKind.NONE -> HighlightedCode(AnnotatedString(code))
    }

private fun highlightDiff(code: String, palette: CodeSyntaxPalette): HighlightedCode {
    val builder = AnnotatedString.Builder(code)
    val bands = ArrayList<DiffLineBand>()
    val addedStyle = SpanStyle(color = palette.diffAddedText)
    val removedStyle = SpanStyle(color = palette.diffRemovedText)
    val hunkStyle = SpanStyle(color = palette.diffHunkText, fontWeight = FontWeight.SemiBold)
    val metaStyle = SpanStyle(color = palette.diffMetaText, fontWeight = FontWeight.SemiBold)

    var lineStart = 0
    val len = code.length
    while (lineStart < len) {
        val nl = code.indexOf('\n', lineStart)
        val lineEnd = if (nl == -1) len else nl
        if (lineEnd > lineStart) {
            val first = code[lineStart]
            when {
                code.startsWith("@@", lineStart) -> {
                    builder.addStyle(hunkStyle, lineStart, lineEnd)
                    bands.add(DiffLineBand(lineStart, palette.diffHunkBg))
                }

                isDiffMetaLine(code, lineStart) -> {
                    builder.addStyle(metaStyle, lineStart, lineEnd)
                }

                first == '+' -> {
                    builder.addStyle(addedStyle, lineStart, lineEnd)
                    bands.add(DiffLineBand(lineStart, palette.diffAddedBg))
                }

                first == '-' -> {
                    builder.addStyle(removedStyle, lineStart, lineEnd)
                    bands.add(DiffLineBand(lineStart, palette.diffRemovedBg))
                }
            }
        }
        if (nl == -1) break
        lineStart = nl + 1
    }
    return HighlightedCode(text = builder.toAnnotatedString(), diffBands = bands)
}

private fun isDiffMetaLine(code: String, lineStart: Int): Boolean =
    code.startsWith("+++ ", lineStart) ||
        code.startsWith("--- ", lineStart) ||
        code.startsWith("diff ", lineStart) ||
        code.startsWith("index ", lineStart) ||
        code.startsWith("new file mode ", lineStart) ||
        code.startsWith("deleted file mode ", lineStart)

private class TokenStyles(palette: CodeSyntaxPalette) {
    val keyword = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
    val string = SpanStyle(color = palette.string)
    val comment = SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
    val number = SpanStyle(color = palette.number)
    val type = SpanStyle(color = palette.type)
    val keyOrMeta = SpanStyle(color = palette.keyOrMeta)
}

private fun highlightJson(code: String, palette: CodeSyntaxPalette): AnnotatedString {
    val builder = AnnotatedString.Builder(code)
    val styles = TokenStyles(palette)
    var i = 0
    while (i < code.length) {
        i = scanJsonToken(code, i, builder, styles)
    }
    return builder.toAnnotatedString()
}

private fun scanJsonToken(
    code: String,
    index: Int,
    builder: AnnotatedString.Builder,
    styles: TokenStyles,
): Int {
    val ch = code[index]
    val commentEnd = scanCStyleComment(code, index)
    if (commentEnd > index) {
        builder.addStyle(styles.comment, index, commentEnd)
        return commentEnd
    }
    return when {
        ch == '"' -> {
            val end = scanQuoted(code, index, '"')
            val style = if (isJsonObjectKey(code, end)) styles.keyOrMeta else styles.string
            builder.addStyle(style, index, end)
            end
        }

        isSignedNumberStart(code, index) -> {
            val end = scanNumber(code, if (ch == '-') index + 1 else index)
            builder.addStyle(styles.number, index, end)
            end
        }

        ch.isLetter() -> {
            val end = scanIdentEnd(code, index)
            val word = code.substring(index, end)
            if (word == "true" || word == "false" || word == "null") {
                builder.addStyle(styles.keyword, index, end)
            }
            end
        }

        else -> index + 1
    }
}

private fun scanCStyleComment(code: String, index: Int): Int {
    if (code[index] != '/' || index + 1 >= code.length) return index
    return when (code[index + 1]) {
        '/' -> scanLineEnd(code, index)
        '*' -> scanBlockComment(code, index)
        else -> index
    }
}

private fun isSignedNumberStart(code: String, index: Int): Boolean {
    val ch = code[index]
    if (ch.isDigit()) return true
    return ch == '-' && index + 1 < code.length && code[index + 1].isDigit()
}

private fun isJsonObjectKey(code: String, afterQuote: Int): Boolean {
    var i = afterQuote
    val len = code.length
    while (i < len && (code[i] == ' ' || code[i] == '\t')) i++
    return i < len && code[i] == ':'
}

private fun highlightMarkdown(code: String, palette: CodeSyntaxPalette): AnnotatedString {
    val builder = AnnotatedString.Builder(code)
    val headingStyle = SpanStyle(color = palette.keyOrMeta, fontWeight = FontWeight.SemiBold)
    val markerStyle = SpanStyle(color = palette.keyword, fontWeight = FontWeight.Medium)
    val codeSpanStyle = SpanStyle(color = palette.string)
    val metaStyle = SpanStyle(color = palette.comment, fontStyle = FontStyle.Italic)
    val len = code.length
    var lineStart = 0
    while (lineStart < len) {
        val nl = code.indexOf('\n', lineStart)
        val lineEnd = if (nl == -1) len else nl
        var i = lineStart
        while (i < lineEnd && code[i] == ' ') i++
        when {
            i < lineEnd && code[i] == '#' -> {
                builder.addStyle(headingStyle, i, lineEnd)
            }

            i < lineEnd && (code.startsWith("```", i) || code.startsWith("~~~", i)) -> {
                builder.addStyle(metaStyle, i, lineEnd)
            }

            else ->
                highlightMarkdownLineInlines(code, i, lineEnd, builder, markerStyle, codeSpanStyle)
        }
        if (nl == -1) break
        lineStart = nl + 1
    }
    return builder.toAnnotatedString()
}

private fun isMarkdownListOrQuoteMarker(code: String, index: Int, end: Int): Boolean {
    if (index + 1 >= end || code[index + 1] != ' ') return false
    val ch = code[index]
    return ch == '-' || ch == '*' || ch == '>'
}

private fun highlightMarkdownLineInlines(
    code: String,
    start: Int,
    end: Int,
    builder: AnnotatedString.Builder,
    markerStyle: SpanStyle,
    codeSpanStyle: SpanStyle,
) {
    var i = start
    if (isMarkdownListOrQuoteMarker(code, i, end)) {
        builder.addStyle(markerStyle, i, i + 1)
        i += 2
    }
    while (i < end) {
        if (code[i] == '`') {
            val close = code.indexOf('`', i + 1)
            if (close in (i + 1) until end) {
                builder.addStyle(codeSpanStyle, i, close + 1)
                i = close + 1
                continue
            }
        }
        i++
    }
}

private class CodeLangSpec(
    val keywords: Set<String>,
    val lineComment: String? = null,
    val hashComment: Boolean = false,
    val blockComment: Boolean = false,
    val tripleQuotes: Boolean = false,
    val backtickStrings: Boolean = false,
    val singleQuoteStrings: Boolean = true,
    val annotations: Boolean = false,
    val shellVars: Boolean = false,
    val caseInsensitiveKeywords: Boolean = false,
    val highlightTypes: Boolean = true,
)

private fun highlightGeneric(
    code: String,
    spec: CodeLangSpec,
    palette: CodeSyntaxPalette,
): AnnotatedString {
    val builder = AnnotatedString.Builder(code)
    val styles = TokenStyles(palette)
    var i = 0
    while (i < code.length) {
        i = scanGenericToken(code, i, spec, builder, styles)
    }
    return builder.toAnnotatedString()
}

private fun scanGenericToken(
    code: String,
    index: Int,
    spec: CodeLangSpec,
    builder: AnnotatedString.Builder,
    styles: TokenStyles,
): Int {
    val commentEnd = matchCommentEnd(code, index, spec)
    if (commentEnd > index) {
        builder.addStyle(styles.comment, index, commentEnd)
        return commentEnd
    }
    val stringEnd = matchStringEnd(code, index, spec)
    if (stringEnd > index) {
        builder.addStyle(styles.string, index, stringEnd)
        return stringEnd
    }
    return scanGenericWordOrLiteral(code, index, spec, builder, styles)
}

private fun scanGenericWordOrLiteral(
    code: String,
    index: Int,
    spec: CodeLangSpec,
    builder: AnnotatedString.Builder,
    styles: TokenStyles,
): Int {
    val ch = code[index]
    return when {
        isAnnotationStart(code, index, spec) -> {
            val end = scanIdentEnd(code, index + 1)
            builder.addStyle(styles.keyOrMeta, index, end)
            end
        }

        spec.shellVars && ch == '$' -> {
            val end = scanShellVarEnd(code, index)
            if (end > index + 1) {
                builder.addStyle(styles.type, index, end)
                end
            } else {
                index + 1
            }
        }

        ch.isDigit() -> {
            val end = scanNumber(code, index)
            builder.addStyle(styles.number, index, end)
            end
        }

        isIdentStart(ch) -> {
            val end = scanIdentEnd(code, index)
            applyWordStyle(code, index, end, spec, builder, styles)
            end
        }

        else -> index + 1
    }
}

private fun isAnnotationStart(code: String, index: Int, spec: CodeLangSpec): Boolean =
    spec.annotations &&
        code[index] == '@' &&
        index + 1 < code.length &&
        isIdentStart(code[index + 1])

private fun applyWordStyle(
    code: String,
    start: Int,
    end: Int,
    spec: CodeLangSpec,
    builder: AnnotatedString.Builder,
    styles: TokenStyles,
) {
    val word = code.substring(start, end)
    val lookup = if (spec.caseInsensitiveKeywords) word.lowercase(Locale.ROOT) else word
    when {
        lookup in spec.keywords -> builder.addStyle(styles.keyword, start, end)
        spec.highlightTypes && isTypeName(word) -> builder.addStyle(styles.type, start, end)
    }
}

private fun matchCommentEnd(code: String, start: Int, spec: CodeLangSpec): Int {
    val ch = code[start]
    val lineComment = spec.lineComment
    if (lineComment != null && code.startsWith(lineComment, start)) {
        return scanLineEnd(code, start)
    }
    if (spec.hashComment && ch == '#') {
        return scanLineEnd(code, start)
    }
    if (spec.blockComment && isBlockCommentStart(code, start)) {
        return scanBlockComment(code, start)
    }
    return start
}

private fun isBlockCommentStart(code: String, index: Int): Boolean =
    code[index] == '/' && index + 1 < code.length && code[index + 1] == '*'

private fun matchStringEnd(code: String, start: Int, spec: CodeLangSpec): Int {
    val ch = code[start]
    if (spec.tripleQuotes && (ch == '"' || ch == '\'')) {
        val triple = if (ch == '"') "\"\"\"" else "'''"
        if (code.startsWith(triple, start)) {
            val close = code.indexOf(triple, start + 3)
            return if (close == -1) code.length else close + 3
        }
    }
    if (ch == '"') return scanQuoted(code, start, '"')
    if (spec.singleQuoteStrings && ch == '\'') return scanQuoted(code, start, '\'')
    if (spec.backtickStrings && ch == '`') return scanQuoted(code, start, '`')
    return start
}

private fun scanQuoted(code: String, start: Int, quote: Char): Int {
    val len = code.length
    var i = start + 1
    while (i < len) {
        val ch = code[i]
        if (ch == '\\' && quote != '`') {
            i += 2
            continue
        }
        if (ch == quote) return i + 1
        i++
    }
    return len
}

private fun scanLineEnd(code: String, start: Int): Int {
    val nl = code.indexOf('\n', start)
    return if (nl == -1) code.length else nl
}

private fun scanBlockComment(code: String, start: Int): Int {
    val close = code.indexOf("*/", start + 2)
    return if (close == -1) code.length else close + 2
}

private fun isNumberContinuation(code: String, index: Int): Boolean {
    val ch = code[index]
    if (ch.isLetterOrDigit() || ch == '_') return true
    return ch == '.' && index + 1 < code.length && code[index + 1].isDigit()
}

private fun scanNumber(code: String, start: Int): Int {
    var i = start
    while (i < code.length && isNumberContinuation(code, i)) i++
    return i
}

private fun scanShellVarEnd(code: String, start: Int): Int {
    val len = code.length
    if (start + 1 >= len) return start + 1
    if (code[start + 1] == '{') {
        val close = code.indexOf('}', start + 2)
        return if (close == -1) len else close + 1
    }
    if (!isIdentStart(code[start + 1])) return start + 1
    return scanIdentEnd(code, start + 1)
}

private fun scanIdentEnd(code: String, start: Int): Int {
    val len = code.length
    var i = start
    while (i < len && (code[i].isLetterOrDigit() || code[i] == '_')) i++
    return i
}

private fun isIdentStart(ch: Char): Boolean = ch.isLetter() || ch == '_'

private fun isTypeName(word: String): Boolean {
    if (word.length < 2 || !word[0].isUpperCase()) return false
    for (i in 1 until word.length) {
        if (word[i].isLowerCase()) return true
    }
    return false
}

private val PYTHON_SPEC =
    CodeLangSpec(
        keywords =
            setOf(
                "and",
                "as",
                "assert",
                "async",
                "await",
                "break",
                "class",
                "continue",
                "def",
                "del",
                "elif",
                "else",
                "except",
                "False",
                "finally",
                "for",
                "from",
                "global",
                "if",
                "import",
                "in",
                "is",
                "lambda",
                "None",
                "nonlocal",
                "not",
                "or",
                "pass",
                "raise",
                "return",
                "True",
                "try",
                "while",
                "with",
                "yield",
            ),
        hashComment = true,
        tripleQuotes = true,
        annotations = true,
    )

private val KOTLIN_JAVA_SPEC =
    CodeLangSpec(
        keywords =
            setOf(
                "abstract",
                "as",
                "boolean",
                "break",
                "by",
                "case",
                "catch",
                "class",
                "companion",
                "const",
                "continue",
                "data",
                "default",
                "do",
                "else",
                "enum",
                "extends",
                "false",
                "final",
                "finally",
                "for",
                "fun",
                "if",
                "implements",
                "import",
                "in",
                "init",
                "inline",
                "interface",
                "internal",
                "is",
                "lateinit",
                "new",
                "null",
                "object",
                "open",
                "override",
                "package",
                "private",
                "protected",
                "public",
                "reified",
                "return",
                "sealed",
                "static",
                "super",
                "suspend",
                "this",
                "throw",
                "true",
                "try",
                "val",
                "var",
                "void",
                "when",
                "while",
            ),
        lineComment = "//",
        blockComment = true,
        tripleQuotes = true,
        annotations = true,
    )

private val JS_TS_SPEC =
    CodeLangSpec(
        keywords =
            setOf(
                "as",
                "async",
                "await",
                "break",
                "case",
                "catch",
                "class",
                "const",
                "continue",
                "default",
                "delete",
                "do",
                "else",
                "enum",
                "export",
                "extends",
                "false",
                "finally",
                "for",
                "from",
                "function",
                "if",
                "implements",
                "import",
                "in",
                "instanceof",
                "interface",
                "let",
                "new",
                "null",
                "of",
                "private",
                "protected",
                "public",
                "readonly",
                "return",
                "static",
                "super",
                "switch",
                "this",
                "throw",
                "true",
                "try",
                "type",
                "typeof",
                "undefined",
                "var",
                "void",
                "while",
                "yield",
            ),
        lineComment = "//",
        blockComment = true,
        backtickStrings = true,
        annotations = true,
    )

private val RUST_SPEC =
    CodeLangSpec(
        keywords =
            setOf(
                "as",
                "async",
                "await",
                "break",
                "const",
                "continue",
                "crate",
                "else",
                "enum",
                "extern",
                "false",
                "fn",
                "for",
                "if",
                "impl",
                "in",
                "let",
                "loop",
                "match",
                "mod",
                "move",
                "mut",
                "pub",
                "ref",
                "return",
                "self",
                "Self",
                "static",
                "struct",
                "super",
                "trait",
                "true",
                "type",
                "unsafe",
                "use",
                "where",
                "while",
            ),
        lineComment = "//",
        blockComment = true,
        singleQuoteStrings = false,
    )

private val BASH_SPEC =
    CodeLangSpec(
        keywords =
            setOf(
                "case",
                "do",
                "done",
                "elif",
                "else",
                "esac",
                "exit",
                "export",
                "false",
                "fi",
                "for",
                "function",
                "if",
                "in",
                "local",
                "readonly",
                "return",
                "set",
                "then",
                "true",
                "unset",
                "while",
            ),
        hashComment = true,
        shellVars = true,
        highlightTypes = false,
    )

private val SQL_SPEC =
    CodeLangSpec(
        keywords =
            setOf(
                "all",
                "alter",
                "and",
                "as",
                "asc",
                "between",
                "by",
                "case",
                "create",
                "delete",
                "desc",
                "distinct",
                "drop",
                "else",
                "end",
                "exists",
                "from",
                "group",
                "having",
                "in",
                "inner",
                "insert",
                "into",
                "is",
                "join",
                "left",
                "like",
                "limit",
                "not",
                "null",
                "offset",
                "on",
                "or",
                "order",
                "outer",
                "primary",
                "right",
                "select",
                "set",
                "table",
                "then",
                "union",
                "update",
                "values",
                "when",
                "where",
            ),
        lineComment = "--",
        blockComment = true,
        caseInsensitiveKeywords = true,
        highlightTypes = false,
    )
