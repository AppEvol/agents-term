package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.ui.markdown.MdBlock.CodeBlock
import com.appevol.agentsterm.ui.markdown.MdBlock.Heading
import com.appevol.agentsterm.ui.markdown.MdBlock.ItemList
import com.appevol.agentsterm.ui.markdown.MdBlock.Paragraph
import com.appevol.agentsterm.ui.markdown.MdBlock.Quote
import com.appevol.agentsterm.ui.markdown.MdBlock.Rule
import com.appevol.agentsterm.ui.markdown.MdBlock.Table
import com.appevol.agentsterm.ui.markdown.MdInline.Code
import com.appevol.agentsterm.ui.markdown.MdInline.LineBreak
import com.appevol.agentsterm.ui.markdown.MdInline.Link
import com.appevol.agentsterm.ui.markdown.MdInline.Styled
import com.appevol.agentsterm.ui.markdown.MdInline.Text
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownParserTest {
    private fun parse(markdown: String) = MarkdownParser.parse(markdown)

    private fun text(vararg parts: String) = parts.map { Text(it) }

    @Test
    fun blocksOfEveryKind() {
        val blocks =
            parse(
                """
                # Title

                Intro **bold** text.

                ---

                > quoted

                ```kotlin
                val x = 1
                ```
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf(
                Heading(1, text("Title")),
                Paragraph(
                    listOf(Text("Intro "), Styled(MdEmphasis.Bold, text("bold")), Text(" text.")),
                ),
                Rule,
                Quote(listOf(Paragraph(text("quoted")))),
                CodeBlock("kotlin", "val x = 1"),
            ),
            blocks,
        )
    }

    /** #39: `---` and tables used to show as raw text. */
    @Test
    fun tableWithAlignmentAndInlineContent() {
        val table =
            parse(
                    """
                    | Exit | Meaning | Count |
                    | :--- | :---: | ---: |
                    | `0` | Success | 1 |
                    | `3` | short row |
                    """
                        .trimIndent(),
                )
                .single() as Table
        assertEquals(listOf(MdAlign.Start, MdAlign.Center, MdAlign.End), table.alignments)
        assertEquals(MdTableRow(listOf(text("Exit"), text("Meaning"), text("Count"))), table.header)
        assertEquals(listOf(Code("0")), table.rows[0].cells[0])
        assertEquals(2, table.rows.size)
    }

    @Test
    fun nestedOrderedAndTaskLists() {
        val blocks =
            parse(
                """
                8. eight
                9. nine
                   - nested

                - [x] done
                - [ ] open
                """
                    .trimIndent(),
            )
        val ordered = blocks[0] as ItemList
        assertTrue(ordered.ordered)
        assertEquals(8, ordered.start)
        assertEquals(2, ordered.items.size)
        val nested = ordered.items[1].blocks[1] as ItemList
        assertEquals(listOf(Paragraph(text("nested"))), nested.items.single().blocks)

        val tasks = blocks[1] as ItemList
        assertEquals(listOf(true, false), tasks.items.map { it.task })
        assertEquals(listOf(Paragraph(text("done"))), tasks.items[0].blocks)
    }

    @Test
    fun looseListsAreNotTight() {
        assertTrue((parse("- a\n- b").single() as ItemList).tight)
        assertTrue(!(parse("- a\n\n- b").single() as ItemList).tight)
    }

    @Test
    fun dotBulletsAreListItemsExceptInCode() {
        val blocks = parse("• one\n• two\n\n```\n• literal\n```")
        assertEquals(2, (blocks[0] as ItemList).items.size)
        assertEquals(CodeBlock("", "• literal"), blocks[1])
    }

    @Test
    fun singleNewlineIsALineBreak() {
        assertEquals(
            listOf(
                Paragraph(listOf(Text("one"), LineBreak, Text("two"), LineBreak, Text("three"))),
            ),
            parse("one\ntwo<br>three"),
        )
    }

    @Test
    fun indentedTextAndHtmlStayText() {
        assertEquals(listOf(Paragraph(text("indented by four"))), parse("    indented by four"))
        assertEquals(listOf(Paragraph(text("<div>raw</div>"))), parse("<div>raw</div>"))
        assertEquals(listOf(Paragraph(text("a <b>b</b> c"))), parse("a <b>b</b> c"))
    }

    /** While a reply streams in, the closing fence has not arrived yet. */
    @Test
    fun unclosedFenceIsACodeBlockToTheEnd() {
        assertEquals(
            listOf(Paragraph(text("Run:")), CodeBlock("bash", "ls -la\ncd /tmp")),
            parse("Run:\n```bash\nls -la\ncd /tmp"),
        )
    }

    @Test
    fun strikethroughAutolinkAndImage() {
        val inlines =
            (parse("~~old~~ https://example.com/a. ![alt text](https://e.com/i.png)").single()
                    as Paragraph)
                .content
        assertEquals(
            listOf(
                Styled(MdEmphasis.Strikethrough, text("old")),
                Text(" "),
                Link("https://example.com/a", text("https://example.com/a")),
                Text(". "),
                MdInline.Image("https://e.com/i.png", "alt text"),
            ),
            inlines,
        )
    }

    @Test
    fun standaloneImageParagraphPromotesToImageBlock() {
        assertEquals(
            listOf(MdBlock.Image("/tmp/garden.jpg", "Garden Tea Connect")),
            parse("![Garden Tea Connect](/tmp/garden.jpg)"),
        )
        assertEquals(
            listOf(MdBlock.Image("file:///home/ned/shot.png", "")),
            parse("![](file:///home/ned/shot.png)"),
        )
    }

    @Test
    fun singleTildeStaysLiteralWhileDoubleTildeStrikesThrough() {
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Text("on ~"),
                        Code("\$28.8k"),
                        Text(" of principal (~"),
                        Code("\$1,267"),
                        Text(" lost)."),
                    ),
                ),
            ),
            parse("on ~`\$28.8k` of principal (~`\$1,267` lost)."),
        )
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Text("user@host:~\$ echo hello"),
                        LineBreak,
                        Text("hello"),
                        LineBreak,
                        Text("user@host:~\$"),
                    ),
                ),
            ),
            parse("user@host:~\$ echo hello\nhello\nuser@host:~\$"),
        )
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Styled(MdEmphasis.Strikethrough, text("old")),
                        Text(" (~100 to ~200)"),
                    ),
                ),
            ),
            parse("~~old~~ (~100 to ~200)"),
        )
    }

    /** Text that only looks like Markdown must come through unchanged. */
    @Test
    fun literalCharactersSurvive() {
        for (literal in
            listOf(
                "2 * 3 * 4",
                "snake_case_name",
                "array[0] (x)",
                "a < b && c > d",
                "50% of \$5",
                "~100 to ~200",
            )) {
            assertEquals(literal, listOf(Paragraph(text(literal))), parse(literal))
        }
    }

    @Test
    fun emptyAndBlankInput() {
        assertEquals(emptyList<MdBlock>(), parse(""))
        assertEquals(emptyList<MdBlock>(), parse("  \n\n"))
        assertEquals(emptyList<TopLevelBlock>(), MarkdownParser.parseDocument("").blocks)
        assertEquals(emptyList<TopLevelBlock>(), MarkdownParser.parseDocument("  \n\n").blocks)
    }

    @Test
    fun htmlBreakVariantsAndRawHtmlMerging() {
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Text("a"),
                        LineBreak,
                        Text("b"),
                        LineBreak,
                        Text("c"),
                        LineBreak,
                        Text("d"),
                        LineBreak,
                        Text("e"),
                    ),
                ),
            ),
            parse("a<br>b<BR/>c<Br />d<br  \t />e"),
        )
        assertEquals(
            listOf(Paragraph(text("x <br//> y <br/ > z <br x> <span>ok</span>"))),
            parse("x <br//> y <br/ > z <br x> <span>ok</span>"),
        )
    }

    @Test
    fun adjacentTextNodesMergeAcrossSpecialCharactersAndInlineStyles() {
        val doc = "foo_bar_baz[0] **bold_text** middle_part `code` tail_1_2_3"
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Text("foo_bar_baz[0] "),
                        Styled(MdEmphasis.Bold, text("bold_text")),
                        Text(" middle_part "),
                        Code("code"),
                        Text(" tail_1_2_3"),
                    ),
                ),
            ),
            parse(doc),
        )
    }

    @Test
    fun imageAltTextFormattingAndFallbacks() {
        val doc =
            "![plain](https://e.com/1.png) " +
                "![**bold** and `code`<br>end](https://e.com/2.png) " +
                "![](https://e.com/3.png) " +
                "![   ](https://e.com/4.png) " +
                "![outer ![inner](https://e.com/a.png)](https://e.com/5.png)"
        val inlines = (parse(doc).single() as Paragraph).content
        assertEquals(
            listOf(
                MdInline.Image("https://e.com/1.png", "plain"),
                Text(" "),
                MdInline.Image("https://e.com/2.png", "bold and code end"),
                Text(" "),
                MdInline.Image("https://e.com/3.png", ""),
                Text(" "),
                MdInline.Image("https://e.com/4.png", ""),
                Text(" "),
                MdInline.Image("https://e.com/5.png", "outer inner"),
            ),
            inlines,
        )
    }

    @Test
    fun fencedCodeInfoTrimmingTrailingNewlinesAndParseDocumentParity() {
        val closed =
            """
            ```  kotlin extra-arg  
            val a = 1


            ```

            ```   
            ```
            """
                .trimIndent()
        val blocks = parse(closed)
        assertEquals(listOf(CodeBlock("kotlin", "val a = 1"), CodeBlock("", "")), blocks)
        assertEquals(blocks, MarkdownParser.parseDocument(closed).blocks.map { it.block })

        val open = "Intro\n\n```  python title=demo  \nx = 1\n"
        val parsedDoc = MarkdownParser.parseDocument(open)
        assertEquals(parse(open), parsedDoc.blocks.map { it.block })
        val openFence = requireNotNull(parsedDoc.trailingOpenFence)
        assertEquals("python", openFence.language)
        assertEquals('`', openFence.fenceChar)
        assertEquals(3, openFence.openingLength)
        assertEquals(open.indexOf("```"), openFence.blockStartOffset)
        assertEquals(open.indexOf("x = 1"), openFence.bodyStartOffset)
    }

    @Test
    fun tableHeaderOnlyAndDefaultAlignments() {
        val headerOnly =
            parse(
                    """
                    | A | B |
                    | --- | :---: |
                    """
                        .trimIndent(),
                )
                .single() as Table
        assertEquals(listOf(MdAlign.Start, MdAlign.Center), headerOnly.alignments)
        assertEquals(MdTableRow(listOf(text("A"), text("B"))), headerOnly.header)
        assertEquals(emptyList<MdTableRow>(), headerOnly.rows)
    }

    @Test
    fun tableMemoizesHashCodeAndPreservesStructuralEquality() {
        val md =
            """
            | Key | Value |
            | :--- | ---: |
            | alpha | `123` |
            | beta | **456** |
            """
                .trimIndent()
        val first = parse(md).single() as Table
        val second = parse(md).single() as Table
        val differentRow =
            first.copy(rows = listOf(MdTableRow(listOf(text("alpha"), text("changed")))))
        val differentAlign = first.copy(alignments = listOf(MdAlign.Center, MdAlign.End))

        assertEquals(first, second)
        val firstHash = first.hashCode()
        assertEquals(firstHash, first.hashCode())
        assertEquals(firstHash, second.hashCode())
        assertTrue(first != differentRow)
        assertTrue(first != differentAlign)
    }
}
