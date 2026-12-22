package com.appevol.agentsterm.ui.markdown

import androidx.compose.ui.graphics.Color
import com.appevol.agentsterm.markdown.MarkdownParser
import com.appevol.agentsterm.markdown.MdBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownSearchHighlightTest {

    private fun testHighlight(
        query: String,
        options: TextSearchOptions = TextSearchOptions(),
        activeLeafKey: String? = null,
        activeMatchIndexInLeaf: Int = -1,
    ): MarkdownSearchHighlight {
        val compiled = compileTextSearch(query, options) as CompiledTextSearch.Valid
        return MarkdownSearchHighlight(
            matcher = compiled,
            activeLeafKey = activeLeafKey,
            activeMatchIndexInLeaf = activeMatchIndexInLeaf,
            matchBackground = Color(0x44FFCC00),
            activeMatchBackground = Color(0xFFFF9900),
            activeMatchContentColor = Color.Black,
        )
    }

    @Test
    fun compileTextSearchHandlesEmptyLiteralAndInvalidRegex() {
        assertTrue(compileTextSearch("") is CompiledTextSearch.Empty)
        assertTrue(
            compileTextSearch("[unclosed", TextSearchOptions(useRegex = true))
                is CompiledTextSearch.InvalidRegex,
        )
        val valid = compileTextSearch("foo", TextSearchOptions(caseSensitive = true))
        assertTrue(valid is CompiledTextSearch.Valid)
        assertEquals(
            compileTextSearch("foo", TextSearchOptions(caseSensitive = true)),
            valid,
        )
    }

    @Test
    fun literalSearchSupportsCaseSensitivityAndWholeWordBoundaries() {
        val text = "Foo foo foobar _foo foo_bar (foo) foo-bar"

        val insensitive = (compileTextSearch("foo") as CompiledTextSearch.Valid).findAll(text)
        assertEquals(7, insensitive.size)

        val sensitive =
            (compileTextSearch("foo", TextSearchOptions(caseSensitive = true))
                    as CompiledTextSearch.Valid)
                .findAll(text)
        assertEquals(6, sensitive.size)

        val wholeWord =
            (compileTextSearch("foo", TextSearchOptions(wholeWord = true))
                    as CompiledTextSearch.Valid)
                .findAll(text)
        assertEquals(
            listOf("Foo", "foo", "foo", "foo"),
            wholeWord.map { text.substring(it) },
        )
    }

    @Test
    fun regexSearchSkipsZeroLengthMatchesAndRespectsCap() {
        val text = "line1\nline2\n12345"

        val zeroLen =
            (compileTextSearch("^", TextSearchOptions(useRegex = true)) as CompiledTextSearch.Valid)
                .findAll(text)
        assertTrue(zeroLen.isEmpty())

        val optionalEmpty =
            (compileTextSearch("a*", TextSearchOptions(useRegex = true))
                    as CompiledTextSearch.Valid)
                .findAll("bbb")
        assertTrue(optionalEmpty.isEmpty())

        val digits =
            (compileTextSearch("\\d+", TextSearchOptions(useRegex = true))
                    as CompiledTextSearch.Valid)
                .findAll(text)
        assertEquals(listOf("1", "2", "12345"), digits.map { text.substring(it) })

        val capped =
            (compileTextSearch(".", TextSearchOptions(useRegex = true)) as CompiledTextSearch.Valid)
                .findAll("abcdefghij", maxMatches = 3)
        assertEquals(3, capped.size)
    }

    @Test
    fun annotatedSearchHighlightMatchesAcrossInlineCodeLayoutCharsAndPreservesAnnotations() {
        val blocks =
            MarkdownParser.parse(
                "Check `/tmp/s.png` and `veryLongCamelCaseIdentifierName` plus [docs](https://example.com).",
            )
        val paragraph = blocks.single() as MdBlock.Paragraph
        val style = InlineTextStyle(codeColor = Color.Cyan, linkColor = Color.Blue)
        val built = buildInlineText(paragraph.content, style)

        val pathHighlight =
            testHighlight("/tmp/s.png", activeLeafKey = "", activeMatchIndexInLeaf = 0)
        val highlightedPath = applyAnnotatedSearchHighlight(built, pathHighlight, leafKey = "")
        val activeSpans =
            highlightedPath.spanStyles.filter {
                it.item.background == pathHighlight.activeMatchBackground
            }
        assertEquals(1, activeSpans.size)
        val matchedRaw =
            highlightedPath.text.substring(activeSpans.single().start, activeSpans.single().end)
        assertEquals("/tmp/s.png", withoutLayoutOnlyChars(matchedRaw))
        // Inline code chip annotations and links remain intact.
        assertEquals(
            built.getStringAnnotations(INLINE_CODE_TAG, 0, built.length),
            highlightedPath.getStringAnnotations(INLINE_CODE_TAG, 0, highlightedPath.length),
        )
        assertEquals(
            built.getLinkAnnotations(0, built.length).size,
            highlightedPath.getLinkAnnotations(0, highlightedPath.length).size,
        )

        val camelHighlight = testHighlight("CamelCaseIdentifier")
        val highlightedCamel = applyAnnotatedSearchHighlight(built, camelHighlight, leafKey = "")
        val camelSpans =
            highlightedCamel.spanStyles.filter {
                it.item.background == camelHighlight.matchBackground
            }
        assertEquals(1, camelSpans.size)
        assertEquals(
            "CamelCaseIdentifier",
            withoutLayoutOnlyChars(
                highlightedCamel.text.substring(camelSpans.single().start, camelSpans.single().end),
            ),
        )

        val noMatchHighlight = testHighlight("definitely_absent")
        assertSame(built, applyAnnotatedSearchHighlight(built, noMatchHighlight, leafKey = ""))
    }

    @Test
    fun collectMdBlockSearchLeavesProducesDeterministicKeysAcrossNestedStructures() {
        val md =
            """
            # Title

            > Quoted first
            >
            > Quoted second

            | H1 | H2 |
            | --- | --- |
            | A1 | B2 |
            """
                .trimIndent()
        val blocks = MarkdownParser.parse(md)
        val leaves = mutableListOf<MarkdownSearchLeaf>()
        for (block in blocks) {
            collectMdBlockSearchLeaves(block, "", leaves)
        }
        assertEquals(
            listOf(
                MarkdownSearchLeaf("", "Title"),
                MarkdownSearchLeaf("0", "Quoted first"),
                MarkdownSearchLeaf("1", "Quoted second"),
                MarkdownSearchLeaf("h0", "H1"),
                MarkdownSearchLeaf("h1", "H2"),
                MarkdownSearchLeaf("r0c0", "A1"),
                MarkdownSearchLeaf("r0c1", "B2"),
            ),
            leaves,
        )
    }
}
