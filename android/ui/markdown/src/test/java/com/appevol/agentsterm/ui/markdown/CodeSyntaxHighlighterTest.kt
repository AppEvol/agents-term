package com.appevol.agentsterm.ui.markdown

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeSyntaxHighlighterTest {
    private val palette =
        CodeSyntaxPalette(
            keyword = Color(0xFF9E7BFF),
            string = Color(0xFF34D399),
            comment = Color(0xFF9AA8C2),
            number = Color(0xFFF5A623),
            type = Color(0xFF4F8CFF),
            keyOrMeta = Color(0xFF60A5FA),
            diffAddedText = Color(0xFF34D399),
            diffAddedBg = Color(0x2234D399),
            diffRemovedText = Color(0xFFEF5350),
            diffRemovedBg = Color(0x22EF5350),
            diffHunkText = Color(0xFF4F8CFF),
            diffHunkBg = Color(0x224F8CFF),
            diffMetaText = Color(0xFF9AA8C2),
        )

    @Test
    fun resolvesLanguageAliases() {
        assertEquals(CodeLanguageKind.DIFF, resolveCodeLanguage("patch"))
        assertEquals(CodeLanguageKind.DIFF, resolveCodeLanguage("DIFF"))
        assertEquals(CodeLanguageKind.PYTHON, resolveCodeLanguage("py"))
        assertEquals(CodeLanguageKind.KOTLIN_JAVA, resolveCodeLanguage("kt"))
        assertEquals(CodeLanguageKind.KOTLIN_JAVA, resolveCodeLanguage("java"))
        assertEquals(CodeLanguageKind.JS_TS, resolveCodeLanguage("tsx"))
        assertEquals(CodeLanguageKind.RUST, resolveCodeLanguage("rs"))
        assertEquals(CodeLanguageKind.JSON, resolveCodeLanguage("jsonc"))
        assertEquals(CodeLanguageKind.BASH, resolveCodeLanguage("sh"))
        assertEquals(CodeLanguageKind.MARKDOWN, resolveCodeLanguage("md"))
        assertEquals(CodeLanguageKind.SQL, resolveCodeLanguage("SQL"))
        assertEquals(CodeLanguageKind.NONE, resolveCodeLanguage("unknown"))
        assertEquals(CodeLanguageKind.NONE, resolveCodeLanguage(""))
    }

    @Test
    fun highlightsDiffLinesAndBuildsFullWidthBands() {
        val diff =
            """
            diff --git a/Main.kt b/Main.kt
            --- a/Main.kt
            +++ b/Main.kt
            @@ -1,2 +1,2 @@
            -val old = 1
            +val new = 2
             context
            """
                .trimIndent()
        val highlighted = highlightCode(diff, "diff", palette)
        assertEquals(diff, highlighted.text.text)
        assertEquals(
            listOf(palette.diffHunkBg, palette.diffRemovedBg, palette.diffAddedBg),
            highlighted.diffBands.map { it.color },
        )
        assertTrue(
            highlighted.text.spanStyles.any {
                it.item.color == palette.diffAddedText &&
                    diff.substring(it.start, it.end) == "+val new = 2"
            },
        )
        assertTrue(
            highlighted.text.spanStyles.any {
                it.item.color == palette.diffRemovedText &&
                    diff.substring(it.start, it.end) == "-val old = 1"
            },
        )
    }

    @Test
    fun highlightsCommonLanguagesAndJsonKeys() {
        val py = "@cache\ndef greet(name: str) -> str:\n    # hi\n    return \"ok\""
        val pyText = highlightCode(py, "python", palette).text
        assertTrue(hasColoredToken(pyText, "@cache", palette.keyOrMeta))
        assertTrue(hasColoredToken(pyText, "def", palette.keyword))
        assertTrue(hasColoredToken(pyText, "# hi", palette.comment))
        assertTrue(hasColoredToken(pyText, "\"ok\"", palette.string))

        val json = """{"enabled": true, "count": 42, "name": "demo"}"""
        val jsonText = highlightCode(json, "json", palette).text
        assertTrue(hasColoredToken(jsonText, "\"enabled\"", palette.keyOrMeta))
        assertTrue(hasColoredToken(jsonText, "true", palette.keyword))
        assertTrue(hasColoredToken(jsonText, "42", palette.number))
        assertTrue(hasColoredToken(jsonText, "\"demo\"", palette.string))

        val bash = "export PATH=\"\$HOME/bin\"\n# comment"
        val bashText = highlightCode(bash, "bash", palette).text
        assertTrue(hasColoredToken(bashText, "export", palette.keyword))
        assertTrue(hasColoredToken(bashText, "# comment", palette.comment))

        val sql = "select id from users where age >= 21 -- filter"
        val sqlText = highlightCode(sql, "sql", palette).text
        assertTrue(hasColoredToken(sqlText, "select", palette.keyword))
        assertTrue(hasColoredToken(sqlText, "21", palette.number))
        assertTrue(hasColoredToken(sqlText, "-- filter", palette.comment))
    }

    @Test
    fun searchHighlightComposesOverSyntaxHighlightSpans() {
        val code = "val greeting = \"hello\""
        val syntax = highlightCode(code, "kotlin", palette)
        val search =
            MarkdownSearchHighlight(
                matcher = compileTextSearch("hello") as CompiledTextSearch.Valid,
                matchBackground = Color(0x44FFCC00),
                activeMatchBackground = Color(0xFFFF9900),
                activeMatchContentColor = Color.Black,
            )
        val composed = applyAnnotatedSearchHighlight(syntax.text, search)
        assertTrue(hasColoredToken(composed, "val", palette.keyword))
        assertTrue(hasColoredToken(composed, "\"hello\"", palette.string))
        assertTrue(
            composed.spanStyles.any {
                it.item.background == search.matchBackground &&
                    code.substring(it.start, it.end) == "hello"
            },
        )
    }

    @Test
    fun blankAndUnknownLanguagesStayUnstyled() {
        val code = "# literal\n- not a list"
        val result = highlightCode(code, "", palette)
        assertTrue(result.text.spanStyles.isEmpty())
        assertTrue(result.diffBands.isEmpty())
    }

    @Test
    fun cacheReusesAliasHitsAndInvalidatesOnPaletteChange() {
        val cache = CodeHighlightCache()
        val code = "val answer = 42"
        val first = cache.getOrHighlight(code, "kotlin", palette)
        val second = cache.getOrHighlight(code, "kt", palette)
        assertSame(first, second)
        assertEquals(1, cache.size)
        assertEquals(code.length, cache.cachedChars)

        val altPalette = palette.copy(keyword = Color(0xFFFF00FF))
        val recolored = cache.getOrHighlight(code, "kotlin", altPalette)
        assertNotSame(first, recolored)
        assertTrue(hasColoredToken(recolored.text, "val", altPalette.keyword))
        assertEquals(2, cache.size)
        assertEquals(code.length * 2, cache.cachedChars)
    }

    @Test
    fun cacheSkipsBlankUnknownAndOversizedInputs() {
        val cache = CodeHighlightCache(maxEntries = 4, maxTotalChars = 20)
        cache.getOrHighlight("", "kotlin", palette)
        cache.getOrHighlight("plain text", "", palette)
        cache.getOrHighlight("plain text", "unknown-lang", palette)
        cache.getOrHighlight("val longName = 1234567890", "kotlin", palette)
        assertEquals(0, cache.size)
        assertEquals(0, cache.cachedChars)
    }

    @Test
    fun cacheEnforcesLruEntryAndCharBoundsAndClears() {
        val cache = CodeHighlightCache(maxEntries = 3, maxTotalChars = 20)
        val a = cache.getOrHighlight("val a = 1", "kt", palette) // 9 chars
        val b = cache.getOrHighlight("val b = 2", "kt", palette) // 9 chars (18 total)
        // Promote `a` so `b` is eldest.
        assertSame(a, cache.getOrHighlight("val a = 1", "kt", palette))
        // Inserting 10 chars forces eviction of `b` (18 + 10 = 28 > 20).
        val c = cache.getOrHighlight("val cc = 3", "kt", palette)
        assertEquals(2, cache.size)
        assertEquals(19, cache.cachedChars)
        assertSame(a, cache.getOrHighlight("val a = 1", "kt", palette))
        assertSame(c, cache.getOrHighlight("val cc = 3", "kt", palette))
        assertNotSame(b, cache.getOrHighlight("val b = 2", "kt", palette))

        cache.clear()
        assertEquals(0, cache.size)
        assertEquals(0, cache.cachedChars)

        // Entry-count bound also evicts eldest entry.
        val entryCache = CodeHighlightCache(maxEntries = 2, maxTotalChars = 100)
        val e1 = entryCache.getOrHighlight("val x = 1", "kt", palette)
        val e2 = entryCache.getOrHighlight("val y = 2", "kt", palette)
        assertSame(e1, entryCache.getOrHighlight("val x = 1", "kt", palette))
        entryCache.getOrHighlight("val z = 3", "kt", palette)
        assertEquals(2, entryCache.size)
        assertNotSame(e2, entryCache.getOrHighlight("val y = 2", "kt", palette))
    }

    @Test
    fun markdownRenderCacheClearsCodeHighlightCache() {
        val renderCache = MarkdownRenderCache()
        val first = renderCache.codeHighlightCache.getOrHighlight("val x = 1", "kt", palette)
        assertEquals(1, renderCache.codeHighlightCache.size)
        renderCache.clear()
        assertEquals(0, renderCache.codeHighlightCache.size)
        assertNotSame(
            first,
            renderCache.codeHighlightCache.getOrHighlight("val x = 1", "kt", palette),
        )
    }

    private fun hasColoredToken(
        text: androidx.compose.ui.text.AnnotatedString,
        token: String,
        color: Color,
    ): Boolean =
        text.spanStyles.any {
            it.item.color == color && text.text.substring(it.start, it.end) == token
        }
}
