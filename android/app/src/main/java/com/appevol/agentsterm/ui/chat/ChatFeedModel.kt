package com.appevol.agentsterm.ui.chat

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.MdListItem
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockChunkSpec
import com.appevol.agentsterm.ui.markdown.VirtualizedTableRowSpec
import com.appevol.agentsterm.ui.markdown.contentType

@Immutable
internal sealed interface ChatFeedItem {
    val key: String
    val contentType: String
    val addMessageGap: Boolean
    val selectableMessageId: String?
        get() = null

    val actionMessageId: String?
        get() = selectableMessageId

    @Immutable
    data class UserMessage(
        override val key: String,
        override val addMessageGap: Boolean,
        val message: ChatMessage,
        val messageId: String = message.id,
        val deliveryState: OutgoingDeliveryState? = null,
        val clientMutationId: String? = message.clientMutationId,
        val errorMessage: String? = null,
        val isRetryable: Boolean = false,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "user_message"

        override val selectableMessageId: String?
            get() = messageId.takeIf { message.text.isNotBlank() }

        override val actionMessageId: String
            get() = messageId
    }

    @Immutable
    data class AssistantHeader(
        override val key: String,
        override val addMessageGap: Boolean,
        val isStreaming: Boolean,
        val agent: AgentKind,
        val agentLabel: String,
        val rate: String?,
        val messageId: String = "",
        val pinned: Boolean = false,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_header"

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class AssistantThinking(
        override val key: String,
        val thinking: String,
        val isStreaming: Boolean,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_thinking"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class MarkdownBlock(
        override val key: String,
        val messageId: String,
        val block: MdBlock,
        val isFirstInSegment: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = block.contentType()

        override val addMessageGap: Boolean
            get() = false

        override val selectableMessageId: String?
            get() = if (block is MdBlock.Rule) null else messageId

        override val actionMessageId: String
            get() = messageId
    }

    @Immutable
    data class MarkdownListItem(
        override val key: String,
        val messageId: String,
        val item: MdListItem,
        val ordered: Boolean,
        val number: Int,
        val maxNumber: Int,
        val tight: Boolean,
        val isFirstInList: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "md_list_item"

        override val addMessageGap: Boolean
            get() = false

        override val selectableMessageId: String
            get() = messageId
    }

    @Immutable
    data class MarkdownTableRow(
        override val key: String,
        val messageId: String,
        val spec: VirtualizedTableRowSpec,
    ) : ChatFeedItem {
        override val contentType: String
            get() = if (spec.isHeader) "md_table_header" else "md_table_row"

        override val addMessageGap: Boolean
            get() = false

        override val selectableMessageId: String
            get() = messageId
    }

    @Immutable
    data class CodeBlockHeader(
        override val key: String,
        val language: String,
        val fullCode: String,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "md_code_header"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class CodeBlockChunk(
        override val key: String,
        val messageId: String,
        val spec: VirtualizedCodeBlockChunkSpec,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "md_code_chunk"

        override val addMessageGap: Boolean
            get() = false

        override val selectableMessageId: String
            get() = messageId
    }

    @Immutable
    data class ToolRun(
        override val key: String,
        val tabId: String,
        val messageId: String,
        val toolCalls: List<ToolCallItem>,
        val isLive: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "tool_run"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String
            get() = messageId
    }

    @Immutable
    data class StreamingActivity(
        override val key: String,
        val statusDetail: String?,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "streaming_activity"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class EmptyAssistantResponse(
        override val key: String,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_empty"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class BlockedPermissions(
        override val key: String,
        val agent: AgentKind,
        val deniedActions: List<DeniedAction>,
        val deniedUnderFullAccess: Boolean,
        val canRetryWithFullAccess: Boolean,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "blocked_permissions"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class SignInRequired(
        override val key: String,
        val agentLabel: String,
        val command: String,
        val canAct: Boolean,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "sign_in_required"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class AssistantError(
        override val key: String,
        val error: String,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_error"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class AssistantInterrupted(
        override val key: String,
        val messageId: String = "",
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_interrupted"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String?
            get() = messageId.takeIf { it.isNotBlank() }
    }

    @Immutable
    data class AssistantFooter(
        override val key: String,
        val messageId: String,
        val text: String,
        val usageSummary: String?,
        val exitCode: Int? = null,
        val timestampMs: Long = 0L,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_footer"

        override val addMessageGap: Boolean
            get() = false

        override val actionMessageId: String
            get() = messageId
    }

    @Immutable
    data class ArtifactCard(
        override val key: String,
        val artifact: HtmlArtifact,
        override val addMessageGap: Boolean = false,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "artifact_card"

        override val actionMessageId: String?
            get() = artifact.messageId?.takeIf { it.isNotBlank() }
    }
}

/**
 * Per-tab cache of immutable [ChatFeedItem] lists owned by [ChatTabFeedPipeline].
 *
 * Settled messages (user messages and non-streaming assistant messages) reuse their entire
 * `List<ChatFeedItem>` by reference across frames. Actively streaming assistant messages reuse
 * header/thinking/tool-run items and per-`MdBlock` `List<ChatFeedItem>` slices by `MdBlock`
 * reference identity (`===`), so only the single growing tail `MdBlock` allocates on each delta.
 */
internal class ChatFeedItemCache(
    private val onNewMessageCached: () -> Unit = {},
) {
    private val settledEntries = HashMap<String, CachedMessageFeed>()
    private val streamingEntries = HashMap<String, StreamingMessageFeed>()

    internal val cachedMessageCount: Int
        get() = settledEntries.size + streamingEntries.size

    internal fun containsMessage(messageId: String): Boolean =
        settledEntries.containsKey(messageId) || streamingEntries.containsKey(messageId)

    fun getUserItems(message: ChatMessage, addMessageGap: Boolean): List<ChatFeedItem>? {
        val cached = settledEntries[message.id] as? CachedMessageFeed.User ?: return null
        return if (cached.matches(message, addMessageGap)) cached.items else null
    }

    fun putUserItems(
        message: ChatMessage,
        addMessageGap: Boolean,
        items: List<ChatFeedItem>,
    ) {
        val existed =
            streamingEntries.remove(message.id) != null || settledEntries.containsKey(message.id)
        settledEntries[message.id] =
            CachedMessageFeed.User(
                message = message,
                addMessageGap = addMessageGap,
                items = items,
            )
        if (!existed) {
            onNewMessageCached()
        }
    }

    fun getAssistantItems(
        message: ChatMessage,
        agent: AgentKind,
        agentLabel: String,
        addMessageGap: Boolean,
        rate: String?,
        canAct: Boolean,
        effectivePermissionMode: PermissionMode?,
        parseVersion: Long,
    ): List<ChatFeedItem>? {
        val cached = settledEntries[message.id] as? CachedMessageFeed.Assistant ?: return null
        val matched =
            cached.matches(
                message = message,
                agent = agent,
                agentLabel = agentLabel,
                addMessageGap = addMessageGap,
                rate = rate,
                canAct = canAct,
                effectivePermissionMode = effectivePermissionMode,
                parseVersion = parseVersion,
            )
        return if (matched) cached.items else null
    }

    fun putAssistantItems(
        message: ChatMessage,
        agent: AgentKind,
        agentLabel: String,
        addMessageGap: Boolean,
        rate: String?,
        canAct: Boolean,
        effectivePermissionMode: PermissionMode?,
        parseVersion: Long,
        items: List<ChatFeedItem>,
    ) {
        val existed =
            streamingEntries.remove(message.id) != null || settledEntries.containsKey(message.id)
        settledEntries[message.id] =
            CachedMessageFeed.Assistant(
                message = message,
                agent = agent,
                agentLabel = agentLabel,
                addMessageGap = addMessageGap,
                rate = rate,
                canAct = canAct,
                effectivePermissionMode = effectivePermissionMode,
                parseVersion = parseVersion,
                items = items,
            )
        if (!existed) {
            onNewMessageCached()
        }
    }

    fun streamingFeedFor(messageId: String): StreamingMessageFeed {
        val hadSettled = settledEntries.remove(messageId) != null
        val existing = streamingEntries[messageId]
        if (existing != null) return existing
        val created = StreamingMessageFeed()
        streamingEntries[messageId] = created
        if (!hadSettled) {
            onNewMessageCached()
        }
        return created
    }

    fun retainMessages(activeMessageIds: Set<String>) {
        if (settledEntries.isNotEmpty()) {
            settledEntries.keys.retainAll(activeMessageIds)
        }
        if (streamingEntries.isNotEmpty()) {
            streamingEntries.keys.retainAll(activeMessageIds)
        }
    }

    fun clear() {
        settledEntries.clear()
        streamingEntries.clear()
    }

    private sealed interface CachedMessageFeed {
        val items: List<ChatFeedItem>

        class User(
            private val message: ChatMessage,
            private val addMessageGap: Boolean,
            override val items: List<ChatFeedItem>,
        ) : CachedMessageFeed {
            private var lastMessageRef: ChatMessage = message

            fun matches(message: ChatMessage, addMessageGap: Boolean): Boolean {
                if (this.addMessageGap != addMessageGap) return false
                if (lastMessageRef === message) return true
                if (this.message == message) {
                    lastMessageRef = message
                    return true
                }
                return false
            }
        }

        class Assistant(
            private val message: ChatMessage,
            private val agent: AgentKind,
            private val agentLabel: String,
            private val addMessageGap: Boolean,
            private val rate: String?,
            private val canAct: Boolean,
            private val effectivePermissionMode: PermissionMode?,
            private val parseVersion: Long,
            override val items: List<ChatFeedItem>,
        ) : CachedMessageFeed {
            private var lastMessageRef: ChatMessage = message

            fun matches(
                message: ChatMessage,
                agent: AgentKind,
                agentLabel: String,
                addMessageGap: Boolean,
                rate: String?,
                canAct: Boolean,
                effectivePermissionMode: PermissionMode?,
                parseVersion: Long,
            ): Boolean {
                if (
                    !matchesContext(
                        agent,
                        agentLabel,
                        addMessageGap,
                        rate,
                        canAct,
                        effectivePermissionMode,
                        parseVersion,
                    )
                ) {
                    return false
                }
                if (lastMessageRef === message) return true
                if (this.message == message) {
                    lastMessageRef = message
                    return true
                }
                return false
            }

            private fun matchesContext(
                agent: AgentKind,
                agentLabel: String,
                addMessageGap: Boolean,
                rate: String?,
                canAct: Boolean,
                effectivePermissionMode: PermissionMode?,
                parseVersion: Long,
            ): Boolean =
                this.parseVersion == parseVersion &&
                    this.addMessageGap == addMessageGap &&
                    this.canAct == canAct &&
                    this.rate == rate &&
                    this.effectivePermissionMode == effectivePermissionMode &&
                    this.agent == agent &&
                    this.agentLabel == agentLabel
        }
    }

    companion object {
        const val SETTLED_PARSE_VERSION = -1L
    }
}

internal class StreamingMessageFeed {
    private var cachedHeader: ChatFeedItem.AssistantHeader? = null
    private var cachedThinking: ChatFeedItem.AssistantThinking? = null
    private var cachedStreamingActivity: ChatFeedItem.StreamingActivity? = null
    private val textBlockCaches = ArrayList<StreamingTextBlockCache?>()
    private val toolRunCaches = ArrayList<ChatFeedItem.ToolRun?>()
    private var cachedArtifacts: List<HtmlArtifact> = emptyList()
    private var cachedArtifactItems: List<ChatFeedItem.ArtifactCard> = emptyList()

    fun headerFor(
        messageId: String,
        addMessageGap: Boolean,
        agent: AgentKind,
        agentLabel: String,
        rate: String?,
        pinned: Boolean = false,
    ): ChatFeedItem.AssistantHeader {
        val prev = cachedHeader
        if (prev != null) {
            val sameSlot = prev.messageId == messageId && prev.addMessageGap == addMessageGap
            val sameMeta = prev.rate == rate && prev.pinned == pinned
            val sameAgent = prev.agent == agent && prev.agentLabel == agentLabel
            if (sameSlot && sameMeta && sameAgent) return prev
        }
        return ChatFeedItem.AssistantHeader(
                key = "$messageId:header",
                addMessageGap = addMessageGap,
                isStreaming = true,
                agent = agent,
                agentLabel = agentLabel,
                rate = rate,
                messageId = messageId,
                pinned = pinned,
            )
            .also { cachedHeader = it }
    }

    fun thinkingFor(messageId: String, thinking: String): ChatFeedItem.AssistantThinking {
        val prev = cachedThinking
        if (prev != null && (prev.thinking === thinking || prev.thinking == thinking)) {
            return prev
        }
        return ChatFeedItem.AssistantThinking(
                key = "$messageId:thinking",
                thinking = thinking,
                isStreaming = true,
                messageId = messageId,
            )
            .also { cachedThinking = it }
    }

    fun clearThinking() {
        cachedThinking = null
    }

    fun streamingActivityFor(
        messageId: String,
        statusDetail: String?,
    ): ChatFeedItem.StreamingActivity {
        val prev = cachedStreamingActivity
        if (prev != null && prev.statusDetail == statusDetail) {
            return prev
        }
        return ChatFeedItem.StreamingActivity(
                key = "$messageId:activity",
                statusDetail = statusDetail,
                messageId = messageId,
            )
            .also { cachedStreamingActivity = it }
    }

    fun clearStreamingActivity() {
        cachedStreamingActivity = null
    }

    fun clearDisplayBlocks() {
        textBlockCaches.clear()
        toolRunCaches.clear()
    }

    fun prepareDisplayBlockSlots(blockCount: Int) {
        cachedStreamingActivity = null
        if (textBlockCaches.size > blockCount) {
            textBlockCaches.subList(blockCount, textBlockCaches.size).clear()
        }
        if (toolRunCaches.size > blockCount) {
            toolRunCaches.subList(blockCount, toolRunCaches.size).clear()
        }
        while (textBlockCaches.size < blockCount) {
            textBlockCaches.add(null)
        }
        while (toolRunCaches.size < blockCount) {
            toolRunCaches.add(null)
        }
    }

    fun textBlockCacheAt(blockIndex: Int): StreamingTextBlockCache {
        toolRunCaches[blockIndex] = null
        return textBlockCaches[blockIndex]
            ?: StreamingTextBlockCache().also { textBlockCaches[blockIndex] = it }
    }

    fun toolRunFor(
        tabId: String,
        messageId: String,
        blockIndex: Int,
        toolCalls: List<ToolCallItem>,
        isLive: Boolean,
    ): ChatFeedItem.ToolRun {
        textBlockCaches[blockIndex] = null
        val prev = toolRunCaches[blockIndex]
        if (prev != null && prev.isLive == isLive) {
            val sameMessage = prev.tabId == tabId && prev.messageId == messageId
            val sameTools = prev.toolCalls === toolCalls || prev.toolCalls == toolCalls
            if (sameMessage && sameTools) {
                return prev
            }
        }
        return ChatFeedItem.ToolRun(
                key = "$messageId:tool:${toolCalls.first().id}",
                tabId = tabId,
                messageId = messageId,
                toolCalls = toolCalls,
                isLive = isLive,
            )
            .also { toolRunCaches[blockIndex] = it }
    }

    fun artifactsFor(
        messageId: String,
        artifacts: List<HtmlArtifact>,
    ): List<ChatFeedItem.ArtifactCard> {
        if (artifacts.isEmpty()) {
            cachedArtifacts = emptyList()
            cachedArtifactItems = emptyList()
            return emptyList()
        }
        if (cachedArtifacts === artifacts || cachedArtifacts == artifacts) {
            return cachedArtifactItems
        }
        val built = artifacts.map { artifact ->
            ChatFeedItem.ArtifactCard(
                key = "$messageId:artifact:${artifact.id}",
                artifact = artifact,
            )
        }
        cachedArtifacts = artifacts
        cachedArtifactItems = built
        return built
    }
}

internal class StreamingTextBlockCache {
    private val cachedBlocks = ArrayList<MdBlock>()
    private val cachedItems = ArrayList<List<ChatFeedItem>>()

    fun appendFor(
        target: MutableList<ChatFeedItem>,
        messageId: String,
        blockIndex: Int,
        mdBlocks: List<MdBlock>,
    ) {
        if (cachedBlocks.size > mdBlocks.size) {
            cachedBlocks.subList(mdBlocks.size, cachedBlocks.size).clear()
            cachedItems.subList(mdBlocks.size, cachedItems.size).clear()
        }
        for (mdIndex in mdBlocks.indices) {
            val mdBlock = mdBlocks[mdIndex]
            if (mdIndex < cachedBlocks.size && cachedBlocks[mdIndex] === mdBlock) {
                target.addAllDirect(cachedItems[mdIndex])
            } else {
                val built =
                    buildMdBlockFeedItems(
                        messageId = messageId,
                        blockKeyPrefix = "$messageId:text:$blockIndex:md:$mdIndex",
                        mdBlock = mdBlock,
                        isFirstInSegment = mdIndex == 0,
                    )
                if (mdIndex < cachedBlocks.size) {
                    cachedBlocks[mdIndex] = mdBlock
                    cachedItems[mdIndex] = built
                } else {
                    cachedBlocks.add(mdBlock)
                    cachedItems.add(built)
                }
                target.addAllDirect(built)
            }
        }
    }
}
