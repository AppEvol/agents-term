package com.appevol.agentsterm.ui.chat

import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.ui.markdown.CompiledTextSearch
import com.appevol.agentsterm.ui.markdown.MarkdownParser
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.TextSearchOptions
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockChunkSpec
import com.appevol.agentsterm.ui.markdown.VirtualizedTableRowSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSearchTest {

    @Test
    fun searchChatFeedItemsIndexesAllSupportedFeedItemTypesInOrder() {
        val mdTable =
            MarkdownParser.parse(
                    """
                    | Key | Value |
                    | --- | --- |
                    | alpha | target one |
                    """
                        .trimIndent(),
                )
                .single() as MdBlock.Table
        val mdList = MarkdownParser.parse("- target list item").single() as MdBlock.ItemList
        val mdParagraph =
            MarkdownParser.parse("Check `/tmp/target_path` and target inline").single()
        val feedItems =
            listOf(
                ChatFeedItem.UserMessage(
                    key = "m1:user",
                    addMessageGap = false,
                    message =
                        ChatMessage(
                            id = "m1",
                            tabId = "t1",
                            role = MessageRole.USER,
                            text = "Please find target in logs",
                        ),
                ),
                ChatFeedItem.AssistantThinking(
                    key = "m2:thinking",
                    thinking = "Thinking about target",
                    isStreaming = false,
                    messageId = "m2",
                ),
                ChatFeedItem.ToolRun(
                    key = "m2:tool:tc1",
                    tabId = "t1",
                    messageId = "m2",
                    toolCalls =
                        listOf(
                            ToolCallItem(
                                id = "tc1",
                                name = "grep_target",
                                inputSummary = "search target",
                                status = ToolCallStatus.DONE,
                                hasDetails = true,
                            ),
                        ),
                    isLive = false,
                ),
                ChatFeedItem.MarkdownBlock(
                    key = "m2:text:0:md:0",
                    messageId = "m2",
                    block = mdParagraph,
                    isFirstInSegment = true,
                ),
                ChatFeedItem.MarkdownListItem(
                    key = "m2:text:0:md:1:li:0",
                    messageId = "m2",
                    item = mdList.items.single(),
                    ordered = false,
                    number = 1,
                    maxNumber = 1,
                    tight = true,
                    isFirstInList = true,
                ),
                ChatFeedItem.MarkdownTableRow(
                    key = "m2:text:0:md:2:tr:1",
                    messageId = "m2",
                    spec =
                        VirtualizedTableRowSpec(
                            table = mdTable,
                            row = mdTable.rows.single(),
                            tableScrollKey = "m2:text:0:md:2",
                            isHeader = false,
                            isFirstRow = false,
                            isLastRow = true,
                        ),
                ),
                ChatFeedItem.CodeBlockChunk(
                    key = "m2:text:0:md:3:code:0",
                    messageId = "m2",
                    spec =
                        VirtualizedCodeBlockChunkSpec(
                            text = "val target = 42",
                            longestLine = "val target = 42",
                            blockScrollKey = "m2:text:0:md:3",
                            isFirstChunk = true,
                            isLastChunk = true,
                        ),
                ),
                ChatFeedItem.AssistantError(
                    key = "m2:error",
                    error = "Failed near target",
                    messageId = "m2",
                ),
            )
        val lazyDetails =
            mapOf(
                ToolCallDetailKey("t1", "m2", "tc1") to
                    ToolCallDetailState.Loaded(
                        inputJson = "{\"pattern\":\"target\"}",
                        output = "matched target output",
                        status = ToolCallStatus.DONE,
                    ),
            )

        val results =
            searchChatFeedItems(
                feedItems = feedItems,
                query = "target",
                toolCallDetails = lazyDetails,
            )

        assertTrue(results.compiled is CompiledTextSearch.Valid)
        assertFalse(results.truncated)
        assertEquals(
            listOf(
                ChatSearchMatch(0, "m1:user", "", 0),
                ChatSearchMatch(1, "m2:thinking", "", 0),
                ChatSearchMatch(2, "m2:tool:tc1", toolCallNameLeafKey("tc1"), 0),
                ChatSearchMatch(2, "m2:tool:tc1", toolCallSummaryLeafKey("tc1"), 0),
                ChatSearchMatch(2, "m2:tool:tc1", toolCallInputLeafKey("tc1"), 0),
                ChatSearchMatch(2, "m2:tool:tc1", toolCallOutputLeafKey("tc1"), 0),
                ChatSearchMatch(3, "m2:text:0:md:0", "", 0),
                ChatSearchMatch(3, "m2:text:0:md:0", "", 1),
                ChatSearchMatch(4, "m2:text:0:md:1:li:0", "0", 0),
                ChatSearchMatch(5, "m2:text:0:md:2:tr:1", "c1", 0),
                ChatSearchMatch(6, "m2:text:0:md:3:code:0", "", 0),
                ChatSearchMatch(7, "m2:error", "", 0),
            ),
            results.matches,
        )
    }

    @Test
    fun stepSearchMatchIndexWrapsAroundForwardAndBackward() {
        assertEquals(-1, stepSearchMatchIndex(0, 0, 1))
        assertEquals(0, stepSearchMatchIndex(-1, 3, 1))
        assertEquals(2, stepSearchMatchIndex(-1, 3, -1))
        assertEquals(1, stepSearchMatchIndex(0, 3, 1))
        assertEquals(0, stepSearchMatchIndex(2, 3, 1))
        assertEquals(2, stepSearchMatchIndex(0, 3, -1))
        assertEquals(1, stepSearchMatchIndex(2, 3, -1))
    }

    @Test
    fun resolveActiveSearchMatchIndexPreservesAnchoredMatchAcrossPrepends() {
        val anchor =
            ChatSearchMatch(
                feedItemIndex = 1,
                feedItemKey = "m2:user",
                leafKey = "",
                matchIndexInLeaf = 0,
            )
        val afterPrepend =
            listOf(
                ChatSearchMatch(
                    feedItemIndex = 0,
                    feedItemKey = "m0:user",
                    leafKey = "",
                    matchIndexInLeaf = 0,
                ),
                ChatSearchMatch(
                    feedItemIndex = 1,
                    feedItemKey = "m1:user",
                    leafKey = "",
                    matchIndexInLeaf = 0,
                ),
                ChatSearchMatch(
                    feedItemIndex = 5,
                    feedItemKey = "m2:user",
                    leafKey = "",
                    matchIndexInLeaf = 0,
                ),
            )
        assertEquals(
            2,
            resolveActiveSearchMatchIndex(
                matches = afterPrepend,
                previousMatch = anchor,
                firstVisibleFeedIndex = 0,
            ),
        )
    }

    @Test
    fun resolveActiveSearchMatchIndexPicksFirstVisibleOrWrapsToZero() {
        val matches =
            listOf(
                ChatSearchMatch(2, "a", "", 0),
                ChatSearchMatch(8, "b", "", 0),
                ChatSearchMatch(15, "c", "", 0),
            )
        assertEquals(
            1,
            resolveActiveSearchMatchIndex(matches, previousMatch = null, firstVisibleFeedIndex = 5),
        )
        assertEquals(
            0,
            resolveActiveSearchMatchIndex(
                matches,
                previousMatch = null,
                firstVisibleFeedIndex = 20,
            ),
        )
        assertEquals(
            -1,
            resolveActiveSearchMatchIndex(
                emptyList(),
                previousMatch = null,
                firstVisibleFeedIndex = 0,
            ),
        )
    }

    @Test
    fun searchChatFeedItemsReportsTruncationWhenExceedingGlobalCap() {
        val feedItems =
            listOf(
                ChatFeedItem.UserMessage(
                    key = "m1:user",
                    addMessageGap = false,
                    message =
                        ChatMessage(
                            id = "m1",
                            tabId = "t1",
                            role = MessageRole.USER,
                            text = "a a a a a a",
                        ),
                ),
            )
        val results =
            searchChatFeedItems(
                feedItems = feedItems,
                query = "a",
                options = TextSearchOptions(),
                maxTotalMatches = 3,
            )
        assertEquals(3, results.matches.size)
        assertTrue(results.truncated)
    }
}
