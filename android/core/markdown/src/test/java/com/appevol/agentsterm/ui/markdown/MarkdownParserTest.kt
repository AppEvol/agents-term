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

    @Test
    fun gfmAlertsParseAllKindsAndPreserveRegularBlockQuotes() {
        val md =
            """
            > [!NOTE]
            > Useful info.
            >
            > Second paragraph.

            > [!TIP]
            > Helpful shortcut.

            > [!IMPORTANT]
            > Key requirement.

            > [!WARNING] Single-line caution.

            > [!CAUTION]
            > Dangerous action.

            > [!UNKNOWN]
            > Regular quote.

            > Plain quote.
            """
                .trimIndent()
        val quotes = parse(md).map { it as Quote }
        assertEquals(
            listOf(
                MdAlertKind.Note,
                MdAlertKind.Tip,
                MdAlertKind.Important,
                MdAlertKind.Warning,
                MdAlertKind.Caution,
                null,
                null,
            ),
            quotes.map { it.alert },
        )
        assertEquals(
            listOf(Paragraph(text("Useful info.")), Paragraph(text("Second paragraph."))),
            quotes[0].blocks,
        )
        assertEquals(listOf(Paragraph(text("Single-line caution."))), quotes[3].blocks)
    }

    @Test
    fun gfmAlertEmptyBodyWhileStreaming() {
        val quote = parse("> [!TIP]").single() as Quote
        assertEquals(MdAlertKind.Tip, quote.alert)
        assertEquals(emptyList<MdBlock>(), quote.blocks)
    }

    @Test
    fun gfmFootnotesNumberByFirstReferenceAndDoNotCollideWithLinksOrCode() {
        val md =
            """
            First ref[^note], code `[^1]`, regex [^a-z], and url ref[^1].

            ```
            literal [^note]
            ```

            [^1]: https://example.com/ref
            [^note]: Details with **bold**
              continuation line.
            [^unused]: Appended last.
            """
                .trimIndent()
        val blocks = parse(md)
        assertEquals(3, blocks.size)
        val paragraph = blocks[0] as Paragraph
        assertEquals(
            listOf(
                Text("First ref"),
                MdInline.FootnoteRef(label = "note", index = 1),
                Text(", code "),
                Code("[^1]"),
                Text(", regex [^a-z], and url ref"),
                MdInline.FootnoteRef(label = "1", index = 2),
                Text("."),
            ),
            paragraph.content,
        )
        val footnotes = blocks[2] as MdBlock.Footnotes
        assertEquals(listOf("note", "1", "unused"), footnotes.items.map { it.label })
        assertEquals(listOf(1, 2, 3), footnotes.items.map { it.index })
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Text("Details with "),
                        Styled(MdEmphasis.Bold, text("bold")),
                        LineBreak,
                        Text("continuation line."),
                    ),
                ),
            ),
            footnotes.items[0].blocks,
        )
        assertEquals(
            listOf(
                Paragraph(
                    listOf(
                        Link("https://example.com/ref", text("https://example.com/ref")),
                    ),
                ),
            ),
            footnotes.items[1].blocks,
        )
    }

    @Test
    fun detailsAndSummaryParseNestedMarkdownAndInlineHtml() {
        val md =
            """
            <details>
            <summary>Inspect <strong>HTML</strong> (<code>&lt;details&gt;</code>)</summary>

            Inside with **bold** and a fence:

            ```html
            </details>
            ```
            </details>

            <details open>
            <summary>Open by default</summary>
            - Item one
            </details>

            <details>
            No summary tag
            </details>

            <details><summary>Inline</summary>Body</details>
            """
                .trimIndent()
        val blocks = parse(md).map { it as MdBlock.Details }
        assertEquals(4, blocks.size)

        val first = blocks[0]
        assertEquals(false, first.open)
        assertEquals(
            listOf(
                Text("Inspect "),
                Styled(MdEmphasis.Bold, text("HTML")),
                Text(" ("),
                Code("<details>"),
                Text(")"),
            ),
            first.summary,
        )
        assertEquals(2, first.blocks.size)
        assertEquals(CodeBlock("html", "</details>"), first.blocks[1])

        assertTrue(blocks[1].open)
        assertEquals(1, (blocks[1].blocks.single() as ItemList).items.size)

        assertEquals(text("Details"), blocks[2].summary)
        assertEquals(listOf(Paragraph(text("No summary tag"))), blocks[2].blocks)

        assertEquals(text("Inline"), blocks[3].summary)
        assertEquals(listOf(Paragraph(text("Body"))), blocks[3].blocks)
    }

    @Test
    fun streamingMarkdownStateMatchesFullParseForNewGfmFeatures() {
        val doc =
            """
            Intro citing[^a].

            > [!NOTE]
            > Alert body.

            <details open>
            <summary>More <code>&lt;info&gt;</code></summary>

            Hidden **text**.
            </details>

            [^a]: Footnote body.
            """
                .trimIndent()
        val streaming = StreamingMarkdownState()
        for (len in 1..doc.length) {
            val prefix = doc.substring(0, len)
            assertEquals(
                "Mismatch at length $len",
                MarkdownParser.parse(prefix),
                streaming.update(prefix, isStreaming = true),
            )
        }
        assertEquals(MarkdownParser.parse(doc), streaming.update(doc, isStreaming = false))
    }

    @Test
    fun deeplyNestedDetailsStopRecursingAtDepthCap() {
        val depth = 500
        val md = buildString {
            repeat(depth) { append("<details>\n<summary>L").append(it).append("</summary>\n") }
            append("leaf\n")
            repeat(depth) { append("</details>\n") }
        }
        val parsed = parse(md)
        var current: MdBlock = parsed.single()
        var detailsCount = 0
        while (current is MdBlock.Details) {
            detailsCount++
            current = current.blocks.single()
        }
        assertEquals(16, detailsCount)
        assertTrue(current is Paragraph)
        val leafText = ((current as Paragraph).content.single() as Text).text
        assertTrue(leafText.startsWith("<details>"))
        assertTrue(leafText.contains("leaf"))

        // Also ensure deeply nested <details> inside a footnote (where state starts null) stays
        // bounded without overflowing the stack.
        val footnoteMd =
            "ref[^f]\n\n[^f]: " +
                buildString {
                    repeat(depth) { append("<details>\n  ") }
                    append("deep\n  ")
                    repeat(depth) { append("</details>\n  ") }
                }
        val footnoteBlocks = parse(footnoteMd)
        val footnotes = footnoteBlocks.last() as MdBlock.Footnotes
        assertTrue(footnotes.items.single().blocks.isNotEmpty())
    }
}
