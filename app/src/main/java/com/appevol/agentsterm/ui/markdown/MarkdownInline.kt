package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.LinkInteractionListener
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import java.net.URLDecoder
import java.util.LinkedHashMap

/** Marks an inline code span, padding included. [MarkdownInlineText] draws a chip behind it. */
internal const val INLINE_CODE_TAG = "md-inline-code"

/** Tag of the [LinkAnnotation.Clickable] on links that point at a VM path rather than the web. */
internal const val FILE_LINK_TAG = "file-link"

/** Inline code size relative to the surrounding text, so code in a heading scales with it. */
internal const val INLINE_CODE_EM = 0.84f
private const val FILE_LINK_EM = 0.9f

/*
 * Some characters in the text built here are not part of the message. They only steer layout:
 * chip padding, places where a line may break, places where it must not. All of them are
 * invisible, and [withoutLayoutOnlyChars] takes them out of copied text.
 */

/**
 * Word joiner: invisible, and forbids a line break where it stands. Android breaks lines after `/`
 * and `-` by itself, which strands the `/` of `/tmp/s.png` or the `--` of `--flag` at the end of a
 * line. In code, lines break only where [codeBreakPoints] says.
 */
private const val NO_BREAK = '\u2060'

/**
 * The chip's side padding is a real character, so the text around the chip makes room for it and
 * nothing overlaps. A no-break space keeps the padding attached to the code when lines wrap; the
 * small font size sets its width (0.6 of an em in a monospace font, so about 3sp in body text).
 *
 * The padding is written as a no-break space next to a word joiner. Nobody types that pair, so
 * copied text can be cleaned of the padding without touching a no-break space the author wrote.
 */
private const val CHIP_PAD = '\u00A0'
private const val CHIP_PAD_START = "$CHIP_PAD$NO_BREAK"
private const val CHIP_PAD_END = "$NO_BREAK$CHIP_PAD"
private const val CHIP_PAD_EM = 0.32f

/** Zero-width space: an invisible place where a line may break. */
private const val BREAK_HINT = '​'

/**
 * Code "words" at least this long get [BREAK_HINT]s. Shorter ones stay whole and move to the next
 * line instead, as a word would.
 */
private const val BREAKABLE_WORD_LENGTH = 20

/**
 * A hint is never this close to either end of a word, so no stub of 1-3 characters is split off.
 */
private const val MIN_BREAK_FRAGMENT = 4

private const val BREAK_AFTER = "/\\._-:,;=&?|@#"

/** Android would break a line after these; inside a code word [NO_BREAK] stops it. */
private const val NATIVE_BREAK_AFTER = "/-"

/** Called when a link is tapped: web links get the URL, file links get the VM path. */
internal fun interface MarkdownLinkHandler {
    fun onLink(target: String, isWeb: Boolean)
}

@Immutable
internal data class InlineTextStyle(
    val codeColor: Color,
    val linkColor: Color,
    val linkHandler: MarkdownLinkHandler?,
)

@Immutable
internal data class BuiltInlineText(
    val text: AnnotatedString,
    val hasCode: Boolean,
)

/**
 * Bounded LRU cache of built [BuiltInlineText] instances keyed by inline-list object
 * identity + [InlineTextStyle]. Because [ChatMarkdownCache] preserves [MdBlock] instances across
 * LazyColumn recycling and tab switches, scrolling back over already-seen paragraphs hits O(1)
 * without rebuilding [AnnotatedString] or scanning for inline code annotations.
 */
internal class InlineTextCache(private val maxEntries: Int = DEFAULT_MAX_ENTRIES) {
    private val map =
        object : LinkedHashMap<IdentityKey, BuiltInlineText>(64, 0.75f, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<IdentityKey, BuiltInlineText>?,
            ): Boolean = size > maxEntries
        }

    /** Number of cache misses (fresh [buildInlineText] calls); exposed for tests. */
    internal var buildCount: Int = 0
        private set

    fun getOrBuild(content: List<MdInline>, style: InlineTextStyle): BuiltInlineText {
        val key = IdentityKey(content, style)
        map[key]?.let {
            return it
        }
        buildCount++
        val built = buildInlineTextWithMeta(content, style)
        map[key] = built
        return built
    }

    fun clear() {
        map.clear()
    }

    private class IdentityKey(
        private val content: List<MdInline>,
        private val style: InlineTextStyle,
    ) {
        override fun equals(other: Any?): Boolean =
            other is IdentityKey && content === other.content && style == other.style

        override fun hashCode(): Int = System.identityHashCode(content) * 31 + style.hashCode()
    }

    companion object {
        private const val DEFAULT_MAX_ENTRIES = 512
    }
}

internal val LocalInlineTextCache = staticCompositionLocalOf<InlineTextCache?> { null }

private val webSchemes = listOf("https://", "http://", "mailto:")

private fun isWebUrl(url: String): Boolean = webSchemes.any {
    url.startsWith(it, ignoreCase = true)
}

/** `file:///abs/path#L10-L20` → `/abs/path`; other non-web targets are returned as-is. */
internal fun vmPathFromLink(url: String): String {
    var path = url
    if (path.startsWith("file://", ignoreCase = true)) {
        path = path.substring("file://".length)
        path =
            runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)
    }
    return path.substringBefore('#')
}

private fun isCodeBreakBoundary(prev: Char, cur: Char): Boolean {
    val afterSeparator = prev in BREAK_AFTER && cur.isLetterOrDigit()
    val camelHump = prev.isLowerCase() && cur.isUpperCase()
    return afterSeparator || camelHump
}

/**
 * Where a long code word may break: after a separator (`/`, `.`, `_`, …) and at camelCase humps.
 * Returns the indices a break may come before.
 */
internal fun codeBreakPoints(word: String): List<Int> {
    if (word.length < BREAKABLE_WORD_LENGTH) return emptyList()
    val end = word.length - MIN_BREAK_FRAGMENT
    var out: MutableList<Int>? = null
    for (i in MIN_BREAK_FRAGMENT..end) {
        if (isCodeBreakBoundary(word[i - 1], word[i])) {
            val list = out ?: ArrayList<Int>(4).also { out = it }
            list.add(i)
        }
    }
    return out ?: emptyList()
}

/**
 * Appends code so that a word too long for one line breaks at a sensible place instead of wherever
 * the line happens to end.
 */
private fun AnnotatedString.Builder.appendBreakableCode(code: String) {
    var i = 0
    while (i < code.length) {
        if (code[i].isWhitespace()) {
            append(code[i])
            i++
            continue
        }
        var end = i
        while (end < code.length && !code[end].isWhitespace()) end++
        val word = code.substring(i, end)
        val breakPoints = codeBreakPoints(word)
        var bpIdx = 0
        for (at in word.indices) {
            if (bpIdx < breakPoints.size && breakPoints[bpIdx] == at) {
                append(BREAK_HINT)
                bpIdx++
            } else if (at > 0 && word[at - 1] in NATIVE_BREAK_AFTER) {
                append(NO_BREAK)
            }
            append(word[at])
        }
        i = end
    }
}

private fun AnnotatedString.Builder.appendCode(code: String, style: InlineTextStyle) {
    if (code.isEmpty()) return
    val pad = SpanStyle(fontFamily = MarkdownMonoFont, fontSize = CHIP_PAD_EM.em)
    pushStringAnnotation(INLINE_CODE_TAG, "")
    withStyle(pad) { append(CHIP_PAD_START) }
    withStyle(
        SpanStyle(
            fontFamily = MarkdownMonoFont,
            color = style.codeColor,
            fontSize = INLINE_CODE_EM.em,
        ),
    ) {
        appendBreakableCode(code)
    }
    withStyle(pad) { append(CHIP_PAD_END) }
    pop()
}

private fun AnnotatedString.Builder.appendLink(
    link: MdInline.Link,
    style: InlineTextStyle,
): Boolean {
    val target = link.target
    val web = isWebUrl(target)
    val styles =
        TextLinkStyles(
            style =
                SpanStyle(
                    color = style.linkColor,
                    textDecoration = if (web) TextDecoration.Underline else null,
                    // A path is shown the way code is: monospace and slightly smaller.
                    fontFamily = if (web) null else MarkdownMonoFont,
                    fontSize = if (web) TextUnit.Unspecified else FILE_LINK_EM.em,
                ),
            pressedStyle = SpanStyle(background = style.linkColor.copy(alpha = 0.16f)),
        )
    val handler = style.linkHandler
    val annotation =
        if (web) {
            LinkAnnotation.Url(
                url = target,
                styles = styles,
                linkInteractionListener =
                    handler?.let { h -> LinkInteractionListener { h.onLink(target, true) } },
            )
        } else {
            // A path on the VM cannot be opened on the phone; the handler gets the path instead.
            val path = vmPathFromLink(target)
            LinkAnnotation.Clickable(
                tag = FILE_LINK_TAG,
                styles = styles,
                linkInteractionListener =
                    handler?.let { h -> LinkInteractionListener { h.onLink(path, false) } },
            )
        }
    var hasCode = false
    withLink(annotation) { hasCode = appendInlines(link.children, style) }
    return hasCode
}

private fun emphasisSpanStyle(emphasis: MdEmphasis): SpanStyle =
    when (emphasis) {
        MdEmphasis.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
        MdEmphasis.Bold -> SpanStyle(fontWeight = FontWeight.SemiBold)
        MdEmphasis.Strikethrough -> SpanStyle(textDecoration = TextDecoration.LineThrough)
    }

private fun AnnotatedString.Builder.appendInline(
    inline: MdInline,
    style: InlineTextStyle,
): Boolean =
    when (inline) {
        is MdInline.Text -> {
            append(inline.text)
            false
        }

        is MdInline.Code -> {
            if (inline.code.isEmpty()) {
                false
            } else {
                appendCode(inline.code, style)
                true
            }
        }

        is MdInline.Styled -> {
            var styledHasCode = false
            withStyle(emphasisSpanStyle(inline.emphasis)) {
                styledHasCode = appendInlines(inline.children, style)
            }
            styledHasCode
        }

        is MdInline.Link ->
            if (inline.target.isEmpty()) {
                appendInlines(inline.children, style)
            } else {
                appendLink(inline, style)
            }

        MdInline.LineBreak -> {
            append('\n')
            false
        }
    }

private fun AnnotatedString.Builder.appendInlines(
    content: List<MdInline>,
    style: InlineTextStyle,
): Boolean {
    var hasCode = false
    for (inline in content) {
        if (appendInline(inline, style)) {
            hasCode = true
        }
    }
    return hasCode
}

internal fun buildInlineText(
    content: List<MdInline>,
    style: InlineTextStyle,
): AnnotatedString = buildInlineTextWithMeta(content, style).text

internal fun buildInlineTextWithMeta(
    content: List<MdInline>,
    style: InlineTextStyle,
): BuiltInlineText =
    appTrace(AppTrace.MARKDOWN_INLINE_BUILD) {
        var hasCode = false
        val text = buildAnnotatedString {
            hasCode = appendInlines(content, style)
        }
        BuiltInlineText(text = text, hasCode = hasCode)
    }

/** What the user should get when copying [text]: the message without padding and break hints. */
internal fun withoutLayoutOnlyChars(text: String): String =
    text.replace(CHIP_PAD_START, "").replace(CHIP_PAD_END, "").filterNot {
        it == BREAK_HINT || it == NO_BREAK
    }
