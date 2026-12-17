package com.appevol.agentsterm.ui.chat

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.appevol.agentsterm.data.formatToolCallSummary
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.ui.markdown.CompiledTextSearch
import com.appevol.agentsterm.ui.markdown.MarkdownSearchLeaf
import com.appevol.agentsterm.ui.markdown.TextSearchOptions
import com.appevol.agentsterm.ui.markdown.collectMdBlockSearchLeaves
import com.appevol.agentsterm.ui.markdown.collectMdListItemSearchLeaves
import com.appevol.agentsterm.ui.markdown.collectMdTableRowSearchLeaves
import com.appevol.agentsterm.ui.markdown.compileTextSearch

/** Global cap on matches indexed across a tab to keep pathological regexes responsive. */
internal const val MAX_CHAT_SEARCH_MATCHES = 5_000

/**
 * One located text match inside a virtualized chat feed, pointing at the exact `LazyColumn` item,
 * deterministic leaf path within that item, and 0-based occurrence within that leaf.
 */
@Immutable
internal data class ChatSearchMatch(
    val feedItemIndex: Int,
    val feedItemKey: String,
    val leafKey: String,
    val matchIndexInLeaf: Int,
) {
    fun sameLocationAs(other: ChatSearchMatch): Boolean =
        feedItemKey == other.feedItemKey &&
            leafKey == other.leafKey &&
            matchIndexInLeaf == other.matchIndexInLeaf
}

@Immutable
internal data class ChatSearchResults(
    val compiled: CompiledTextSearch = CompiledTextSearch.Empty,
    val matches: List<ChatSearchMatch> = emptyList(),
    val truncated: Boolean = false,
) {
    companion object {
        val Empty = ChatSearchResults()
    }
}

/** Deterministic leaf key helpers for [ChatFeedItem.ToolRun] fields. */
internal fun toolCallNameLeafKey(toolCallId: String): String = "tc:$toolCallId:name"

internal fun toolCallSummaryLeafKey(toolCallId: String): String = "tc:$toolCallId:summary"

internal fun toolCallInputLeafKey(toolCallId: String): String = "tc:$toolCallId:input"

internal fun toolCallOutputLeafKey(toolCallId: String): String = "tc:$toolCallId:output"

/**
 * Indexes all visible/loaded text leaves in [feedItems] against [query] and [options] in top-to-
 * bottom reading order so match indices map 1:1 to `LazyColumn` items and inline highlights.
 */
internal fun searchChatFeedItems(
    feedItems: List<ChatFeedItem>,
    query: String,
    options: TextSearchOptions = TextSearchOptions(),
    toolCallDetails: Map<ToolCallDetailKey, ToolCallDetailState> = emptyMap(),
    maxTotalMatches: Int = MAX_CHAT_SEARCH_MATCHES,
): ChatSearchResults {
    val compiled = compileTextSearch(query, options)
    if (compiled !is CompiledTextSearch.Valid || feedItems.isEmpty() || maxTotalMatches <= 0) {
        return ChatSearchResults(compiled = compiled)
    }

    val matches = ArrayList<ChatSearchMatch>()
    val leaves = ArrayList<MarkdownSearchLeaf>(4)
    var truncated = false

    for (feedIndex in feedItems.indices) {
        if (matches.size >= maxTotalMatches) {
            truncated = true
            break
        }
        val item = feedItems[feedIndex]
        leaves.clear()
        collectFeedItemSearchLeaves(item, toolCallDetails, leaves)
        for (leaf in leaves) {
            val remaining = maxTotalMatches - matches.size
            if (remaining <= 0) {
                truncated = true
                break
            }
            val found = compiled.findAll(leaf.text, maxMatches = remaining + 1)
            val takeCount = minOf(found.size, remaining)
            for (occ in 0 until takeCount) {
                matches.add(
                    ChatSearchMatch(
                        feedItemIndex = feedIndex,
                        feedItemKey = item.key,
                        leafKey = leaf.leafKey,
                        matchIndexInLeaf = occ,
                    ),
                )
            }
            if (found.size > remaining) {
                truncated = true
                break
            }
        }
    }

    return ChatSearchResults(
        compiled = compiled,
        matches = matches,
        truncated = truncated,
    )
}

private fun collectFeedItemSearchLeaves(
    item: ChatFeedItem,
    toolCallDetails: Map<ToolCallDetailKey, ToolCallDetailState>,
    out: MutableList<MarkdownSearchLeaf>,
) {
    when (item) {
        is ChatFeedItem.UserMessage -> {
            if (item.message.text.isNotEmpty()) {
                out.add(MarkdownSearchLeaf("", item.message.text))
            }
        }

        is ChatFeedItem.MarkdownBlock -> collectMdBlockSearchLeaves(item.block, "", out)

        is ChatFeedItem.MarkdownListItem -> collectMdListItemSearchLeaves(item.item, out)

        is ChatFeedItem.MarkdownTableRow ->
            collectMdTableRowSearchLeaves(
                row = item.spec.row,
                columnCount = item.spec.table.header.cells.size,
                out = out,
            )

        is ChatFeedItem.CodeBlockChunk -> {
            if (item.spec.text.isNotEmpty()) {
                out.add(MarkdownSearchLeaf("", item.spec.text))
            }
        }

        is ChatFeedItem.AssistantThinking -> {
            if (item.thinking.isNotEmpty()) {
                out.add(MarkdownSearchLeaf("", item.thinking))
            }
        }

        is ChatFeedItem.ToolRun -> collectToolRunSearchLeaves(item, toolCallDetails, out)

        is ChatFeedItem.AssistantError -> {
            if (item.error.isNotEmpty()) {
                out.add(MarkdownSearchLeaf("", item.error))
            }
        }

        is ChatFeedItem.AssistantHeader,
        is ChatFeedItem.CodeBlockHeader,
        is ChatFeedItem.StreamingActivity,
        is ChatFeedItem.EmptyAssistantResponse,
        is ChatFeedItem.BlockedPermissions,
        is ChatFeedItem.SignInRequired,
        is ChatFeedItem.AssistantInterrupted,
        is ChatFeedItem.AssistantFooter,
        is ChatFeedItem.ArtifactCard -> Unit
    }
}

private fun collectToolRunSearchLeaves(
    item: ChatFeedItem.ToolRun,
    toolCallDetails: Map<ToolCallDetailKey, ToolCallDetailState>,
    out: MutableList<MarkdownSearchLeaf>,
) {
    for (tc in item.toolCalls) {
        if (tc.name.isNotEmpty()) {
            out.add(MarkdownSearchLeaf(toolCallNameLeafKey(tc.id), tc.name))
        }
        val summary = formatToolCallSummary(tc)
        if (summary.isNotBlank()) {
            out.add(MarkdownSearchLeaf(toolCallSummaryLeafKey(tc.id), summary))
        }
        val detailKey =
            ToolCallDetailKey(
                tabId = item.tabId,
                messageId = item.messageId,
                toolCallId = tc.id,
            )
        val loaded = toolCallDetails[detailKey] as? ToolCallDetailState.Loaded
        val inputJson = tc.inputJson ?: loaded?.inputJson
        if (!inputJson.isNullOrBlank()) {
            out.add(MarkdownSearchLeaf(toolCallInputLeafKey(tc.id), inputJson))
        }
        val output = tc.output ?: loaded?.output
        if (!output.isNullOrBlank()) {
            out.add(MarkdownSearchLeaf(toolCallOutputLeafKey(tc.id), output))
        }
    }
}

/** Wraps [currentIndex] by [delta] across `0 until matchCount` (or `-1` when empty). */
internal fun stepSearchMatchIndex(currentIndex: Int, matchCount: Int, delta: Int): Int {
    if (matchCount <= 0) return -1
    if (currentIndex !in 0 until matchCount) {
        return if (delta >= 0) 0 else matchCount - 1
    }
    return Math.floorMod(currentIndex + delta, matchCount)
}

/**
 * Picks the active match index after a query or feed update:
 * - Preserves [previousMatch] by stable `(feedItemKey, leafKey, matchIndexInLeaf)` when still
 *   present (e.g. while messages stream or older pages prepend).
 * - Otherwise picks the first match at or after [firstVisibleFeedIndex], wrapping to `0`.
 */
internal fun resolveActiveSearchMatchIndex(
    matches: List<ChatSearchMatch>,
    previousMatch: ChatSearchMatch?,
    firstVisibleFeedIndex: Int,
): Int {
    if (matches.isEmpty()) return -1
    if (previousMatch != null) {
        val preserved = matches.indexOfFirst { it.sameLocationAs(previousMatch) }
        if (preserved >= 0) return preserved
    }
    val visible = matches.indexOfFirst { it.feedItemIndex >= firstVisibleFeedIndex }
    return if (visible >= 0) visible else 0
}

/** Per-tab UI state for IDE-style in-tab text search. */
@Stable
internal class ChatSearchUiState {
    var query by mutableStateOf("")
    var options by mutableStateOf(TextSearchOptions())
    var activeMatchIndex by mutableIntStateOf(-1)
    var activeMatchAnchor by mutableStateOf<ChatSearchMatch?>(null)
    var scrollRequestNonce by mutableIntStateOf(0)

    fun reset() {
        query = ""
        activeMatchIndex = -1
        activeMatchAnchor = null
    }

    fun updateQuery(newQuery: String) {
        if (query != newQuery) {
            query = newQuery
            activeMatchAnchor = null
        }
    }

    fun toggleCaseSensitive() {
        options = options.copy(caseSensitive = !options.caseSensitive)
        activeMatchAnchor = null
    }

    fun toggleWholeWord() {
        options = options.copy(wholeWord = !options.wholeWord)
        activeMatchAnchor = null
    }

    fun toggleRegex() {
        options = options.copy(useRegex = !options.useRegex)
        activeMatchAnchor = null
    }

    fun stepMatch(matchCount: Int, delta: Int, matches: List<ChatSearchMatch>) {
        if (matchCount <= 0) return
        val next = stepSearchMatchIndex(activeMatchIndex, matchCount, delta)
        activeMatchIndex = next
        activeMatchAnchor = matches.getOrNull(next)
        scrollRequestNonce++
    }
}
