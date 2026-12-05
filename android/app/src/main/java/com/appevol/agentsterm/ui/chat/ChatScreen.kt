package com.appevol.agentsterm.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AssistChip
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.artifacts.HtmlArtifactCard
import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.skills.MessageSkillsRow
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.ThinkingRobotIndicator
import com.appevol.agentsterm.ui.WorkingPulseDots
import com.appevol.agentsterm.ui.agentIcon
import com.appevol.agentsterm.ui.markdown.ChatMarkdownCache
import com.appevol.agentsterm.ui.markdown.LocalChatMarkdownCacheStore
import com.appevol.agentsterm.ui.markdown.LocalInlineTextCache
import com.appevol.agentsterm.ui.markdown.LocalMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.LocalMarkdownParseDispatcher
import com.appevol.agentsterm.ui.markdown.LocalMarkdownSyncParseThreshold
import com.appevol.agentsterm.ui.markdown.LocalMarkdownTextMeasurer
import com.appevol.agentsterm.ui.markdown.LocalSharedHorizontalScrollStore
import com.appevol.agentsterm.ui.markdown.MarkdownSelectionContainer
import com.appevol.agentsterm.ui.markdown.MarkdownStyle
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.MdListItem
import com.appevol.agentsterm.ui.markdown.SharedHorizontalScrollStore
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockChunk
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockChunkSpec
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockHeader
import com.appevol.agentsterm.ui.markdown.VirtualizedMarkdownBlock
import com.appevol.agentsterm.ui.markdown.VirtualizedMarkdownListItem
import com.appevol.agentsterm.ui.markdown.VirtualizedMarkdownTableRow
import com.appevol.agentsterm.ui.markdown.VirtualizedTableRowSpec
import com.appevol.agentsterm.ui.markdown.contentType
import com.appevol.agentsterm.ui.markdown.rememberMarkdownIconPainters
import com.appevol.agentsterm.ui.markdown.rememberMarkdownStyle
import com.appevol.agentsterm.ui.markdown.splitCodeBlockIntoChunks
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.MonoFontFamily
import com.appevol.agentsterm.ui.theme.solid
import com.appevol.agentsterm.ui.theme.themedCorner
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

private const val CHAT_BOTTOM_SENTINEL_KEY = "__chat_bottom_sentinel__"

/** Shared 15.dp vector [Painter]s for tool call status icons in chat cards. */
@Immutable
internal class ToolStatusIconPainters(
    val checkCircle: Painter,
    val errorOutline: Painter,
    val shield: Painter,
    val build: Painter,
)

/**
 * Shared pre-remembered vector [Painter]s for chat `LazyColumn` chrome so scroll recycling reuses
 * one offscreen vector bitmap per icon size instead of calling `rememberVectorPainter` per item.
 */
@Immutable
internal class ChatIconPainters(
    val agent: Painter,
    val psychology: Painter,
    val expandMore18: Painter,
    val expandLess18: Painter,
    val expandMore16: Painter,
    val expandLess16: Painter,
    val toolStatus: ToolStatusIconPainters,
    val errorBannerOutline: Painter,
    val permissionShield: Painter,
)

/**
 * Workspace-scoped [ChatIconPainters] provided by [ChatWorkspace]. Callers fall back to
 * `rememberVectorPainter` when `null` so standalone previews and tests render identically.
 */
internal val LocalChatIconPainters = staticCompositionLocalOf<ChatIconPainters?> { null }

@Composable
internal fun rememberChatIconPainters(agent: String): ChatIconPainters {
    val agentVector = agentIcon(agent)
    val agentPainter = key(agentVector) { rememberVectorPainter(agentVector) }
    val psychology = rememberVectorPainter(Icons.Rounded.Psychology)
    val expandMore18 = rememberVectorPainter(Icons.Rounded.ExpandMore)
    val expandLess18 = rememberVectorPainter(Icons.Rounded.ExpandLess)
    val expandMore16 = rememberVectorPainter(Icons.Rounded.ExpandMore)
    val expandLess16 = rememberVectorPainter(Icons.Rounded.ExpandLess)
    val checkCircle = rememberVectorPainter(Icons.Rounded.CheckCircle)
    val statusErrorOutline = rememberVectorPainter(Icons.Rounded.ErrorOutline)
    val statusShield = rememberVectorPainter(Icons.Rounded.Shield)
    val statusBuild = rememberVectorPainter(Icons.Rounded.Build)
    val errorBannerOutline = rememberVectorPainter(Icons.Rounded.ErrorOutline)
    val permissionShield = rememberVectorPainter(Icons.Rounded.Shield)
    val toolStatus =
        remember(checkCircle, statusErrorOutline, statusShield, statusBuild) {
            ToolStatusIconPainters(
                checkCircle = checkCircle,
                errorOutline = statusErrorOutline,
                shield = statusShield,
                build = statusBuild,
            )
        }
    return remember(
        agentPainter,
        psychology,
        expandMore18,
        expandLess18,
        expandMore16,
        expandLess16,
        toolStatus,
        errorBannerOutline,
        permissionShield,
    ) {
        ChatIconPainters(
            agent = agentPainter,
            psychology = psychology,
            expandMore18 = expandMore18,
            expandLess18 = expandLess18,
            expandMore16 = expandMore16,
            expandLess16 = expandLess16,
            toolStatus = toolStatus,
            errorBannerOutline = errorBannerOutline,
            permissionShield = permissionShield,
        )
    }
}

@Immutable
data class ChatWorkspaceActions(
    val onOpenModelPicker: (() -> Unit)? = null,
    val onSendMessage: (String) -> Unit = {},
    val onSendStdin: ((data: String?, eof: Boolean) -> Unit)? = null,
    val onInterrupt: () -> Unit = {},
    val onForceInterrupt: ((String?) -> Unit)? = null,
    val onRemoveQueuedMessage: (String) -> Unit = {},
    val onRetryFullAccess: () -> Unit = {},
    val onSignIn: () -> Unit = {},
    val onRetryLastPrompt: () -> Unit = {},
    val onOpenArtifact: (HtmlArtifact) -> Unit = {},
    val onShareArtifact: (HtmlArtifact) -> Unit = {},
    val onRetryHistory: () -> Unit = {},
    val onLoadOlderMessages: () -> Unit = {},
    val onLoadToolDetails:
        ((
            messageId: String,
            toolCallId: String,
            expectedStatus: String?,
            force: Boolean,
        ) -> Unit)? =
        null,
)

@Immutable
internal sealed interface ChatFeedItem {
    val key: String
    val contentType: String
    val addMessageGap: Boolean

    @Immutable
    data class UserMessage(
        override val key: String,
        override val addMessageGap: Boolean,
        val message: ChatMessage,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "user_message"
    }

    @Immutable
    data class AssistantHeader(
        override val key: String,
        override val addMessageGap: Boolean,
        val isStreaming: Boolean,
        val agent: String,
        val agentLabel: String,
        val rate: String?,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_header"
    }

    @Immutable
    data class AssistantThinking(
        override val key: String,
        val thinking: String,
        val isStreaming: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_thinking"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class MarkdownBlock(
        override val key: String,
        val block: MdBlock,
        val isFirstInSegment: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = block.contentType()

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class MarkdownListItem(
        override val key: String,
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
    }

    @Immutable
    data class MarkdownTableRow(
        override val key: String,
        val spec: VirtualizedTableRowSpec,
    ) : ChatFeedItem {
        override val contentType: String
            get() = if (spec.isHeader) "md_table_header" else "md_table_row"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class CodeBlockHeader(
        override val key: String,
        val language: String,
        val fullCode: String,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "md_code_header"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class CodeBlockChunk(
        override val key: String,
        val spec: VirtualizedCodeBlockChunkSpec,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "md_code_chunk"

        override val addMessageGap: Boolean
            get() = false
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
    }

    @Immutable
    data class StreamingActivity(
        override val key: String,
        val statusDetail: String?,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "streaming_activity"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class EmptyAssistantResponse(
        override val key: String,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_empty"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class BlockedPermissions(
        override val key: String,
        val agent: String,
        val deniedActions: List<DeniedAction>,
        val deniedUnderFullAccess: Boolean,
        val canRetryWithFullAccess: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "blocked_permissions"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class SignInRequired(
        override val key: String,
        val agentLabel: String,
        val command: String,
        val canAct: Boolean,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "sign_in_required"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class AssistantError(
        override val key: String,
        val error: String,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_error"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class AssistantInterrupted(
        override val key: String,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_interrupted"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class AssistantFooter(
        override val key: String,
        val messageId: String,
        val text: String,
        val usageSummary: String?,
        val exitCode: Int? = null,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "assistant_footer"

        override val addMessageGap: Boolean
            get() = false
    }

    @Immutable
    data class ArtifactCard(
        override val key: String,
        val artifact: HtmlArtifact,
        override val addMessageGap: Boolean = false,
    ) : ChatFeedItem {
        override val contentType: String
            get() = "artifact_card"
    }
}

/**
 * Per-tab cache of immutable [ChatFeedItem] lists owned by [ChatMarkdownCache].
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
        tab: TabRecord,
        addMessageGap: Boolean,
        rate: String?,
        canAct: Boolean,
        effectivePermissionMode: String?,
        parseVersion: Long,
    ): List<ChatFeedItem>? {
        val cached = settledEntries[message.id] as? CachedMessageFeed.Assistant ?: return null
        val matched =
            cached.matches(
                message = message,
                tab = tab,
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
        tab: TabRecord,
        addMessageGap: Boolean,
        rate: String?,
        canAct: Boolean,
        effectivePermissionMode: String?,
        parseVersion: Long,
        items: List<ChatFeedItem>,
    ) {
        val existed =
            streamingEntries.remove(message.id) != null || settledEntries.containsKey(message.id)
        settledEntries[message.id] =
            CachedMessageFeed.Assistant(
                message = message,
                tab = tab,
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
            tab: TabRecord,
            private val addMessageGap: Boolean,
            private val rate: String?,
            private val canAct: Boolean,
            private val effectivePermissionMode: String?,
            private val parseVersion: Long,
            override val items: List<ChatFeedItem>,
        ) : CachedMessageFeed {
            private val agent: String = tab.agent
            private val agentLabel: String = tab.agentLabel
            private var lastMessageRef: ChatMessage = message

            fun matches(
                message: ChatMessage,
                tab: TabRecord,
                addMessageGap: Boolean,
                rate: String?,
                canAct: Boolean,
                effectivePermissionMode: String?,
                parseVersion: Long,
            ): Boolean {
                if (
                    !matchesContext(
                        tab,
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
                tab: TabRecord,
                addMessageGap: Boolean,
                rate: String?,
                canAct: Boolean,
                effectivePermissionMode: String?,
                parseVersion: Long,
            ): Boolean =
                this.parseVersion == parseVersion &&
                    this.addMessageGap == addMessageGap &&
                    this.canAct == canAct &&
                    this.rate == rate &&
                    this.effectivePermissionMode == effectivePermissionMode &&
                    this.agent == tab.agent &&
                    this.agentLabel == tab.agentLabel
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
        tab: TabRecord,
        rate: String?,
    ): ChatFeedItem.AssistantHeader {
        val prev = cachedHeader
        if (prev != null && prev.addMessageGap == addMessageGap && prev.rate == rate) {
            if (prev.agent == tab.agent && prev.agentLabel == tab.agentLabel) {
                return prev
            }
        }
        return ChatFeedItem.AssistantHeader(
                key = "$messageId:header",
                addMessageGap = addMessageGap,
                isStreaming = true,
                agent = tab.agent,
                agentLabel = tab.agentLabel,
                rate = rate,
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

private fun MutableList<ChatFeedItem>.addAllDirect(items: List<ChatFeedItem>) {
    for (i in items.indices) {
        add(items[i])
    }
}

internal fun buildChatFeedItems(
    tab: TabRecord,
    messages: List<ChatMessage>,
    tabArtifacts: List<HtmlArtifact>,
    throughput: Map<String, String>,
    markdownCache: ChatMarkdownCache,
): List<ChatFeedItem> =
    appTrace(AppTrace.CHAT_FEED_BUILD_ITEMS) {
        if (messages.isEmpty() && tabArtifacts.isEmpty()) return@appTrace emptyList()
        markdownCache.prepareFrame(messages)
        val feedCache = markdownCache.feedItemCache
        val items = ArrayList<ChatFeedItem>(messages.size * 4 + tabArtifacts.size)
        val emittedArtifactIds = if (tabArtifacts.isEmpty()) null else HashSet<String>()
        messages.forEachIndexed { msgIndex, msg ->
            val addMessageGap = msgIndex > 0
            if (msg.role == "user") {
                items.appendCachedUserFeedItem(msg, addMessageGap, feedCache)
            } else {
                if (emittedArtifactIds != null) {
                    msg.artifacts.forEach { emittedArtifactIds.add(it.id) }
                }
                items.appendAssistantFeedItems(
                    tab = tab,
                    message = msg,
                    addMessageGap = addMessageGap,
                    isLatestMessage = msgIndex == messages.lastIndex,
                    throughput = throughput,
                    markdownCache = markdownCache,
                )
            }
        }
        if (emittedArtifactIds != null) {
            for (artifact in tabArtifacts) {
                if (emittedArtifactIds.add(artifact.id)) {
                    items.add(
                        ChatFeedItem.ArtifactCard(
                            key = "tab_artifact:${artifact.id}",
                            artifact = artifact,
                            addMessageGap = items.isNotEmpty(),
                        ),
                    )
                }
            }
        }
        items
    }

private fun MutableList<ChatFeedItem>.appendCachedUserFeedItem(
    msg: ChatMessage,
    addMessageGap: Boolean,
    feedCache: ChatFeedItemCache,
) {
    val cached = feedCache.getUserItems(msg, addMessageGap)
    if (cached != null) {
        addAllDirect(cached)
        return
    }
    val built =
        listOf(
            ChatFeedItem.UserMessage(
                key = "${msg.id}:user",
                addMessageGap = addMessageGap,
                message = msg,
            ),
        )
    feedCache.putUserItems(msg, addMessageGap, built)
    addAllDirect(built)
}

private fun MutableList<ChatFeedItem>.appendAssistantFeedItems(
    tab: TabRecord,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    throughput: Map<String, String>,
    markdownCache: ChatMarkdownCache,
) {
    val isStreaming = message.status == "streaming"
    val rate = if (throughput.isEmpty()) null else message.model?.let { throughput[it] }
    val feedCache = markdownCache.feedItemCache
    if (isStreaming) {
        appendStreamingAssistantFeedItems(
            tab = tab,
            message = message,
            addMessageGap = addMessageGap,
            isLatestMessage = isLatestMessage,
            rate = rate,
            markdownCache = markdownCache,
            streamingFeed = feedCache.streamingFeedFor(message.id),
        )
        return
    }
    val hasActionableBanner =
        message.deniedActions.isNotEmpty() || !message.signInCommand.isNullOrBlank()
    val canAct = hasActionableBanner && isLatestMessage && tab.status != "working"
    val effectivePermissionMode =
        if (message.deniedActions.isNotEmpty()) {
            message.permissionMode ?: tab.permissionMode
        } else {
            null
        }
    val parseVersion =
        if (markdownCache.isMessagePreparedComplete(message)) {
            ChatFeedItemCache.SETTLED_PARSE_VERSION
        } else {
            markdownCache.commitVersion
        }
    val cached =
        feedCache.getAssistantItems(
            message = message,
            tab = tab,
            addMessageGap = addMessageGap,
            rate = rate,
            canAct = canAct,
            effectivePermissionMode = effectivePermissionMode,
            parseVersion = parseVersion,
        )
    if (cached != null) {
        addAllDirect(cached)
        return
    }
    val built = ArrayList<ChatFeedItem>(4)
    built.buildStaticAssistantFeedItems(
        tab = tab,
        message = message,
        addMessageGap = addMessageGap,
        isLatestMessage = isLatestMessage,
        rate = rate,
        markdownCache = markdownCache,
    )
    feedCache.putAssistantItems(
        message = message,
        tab = tab,
        addMessageGap = addMessageGap,
        rate = rate,
        canAct = canAct,
        effectivePermissionMode = effectivePermissionMode,
        parseVersion = parseVersion,
        items = built,
    )
    addAllDirect(built)
}

private fun MutableList<ChatFeedItem>.appendStreamingAssistantFeedItems(
    tab: TabRecord,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
    markdownCache: ChatMarkdownCache,
    streamingFeed: StreamingMessageFeed,
) {
    add(streamingFeed.headerFor(message.id, addMessageGap, tab, rate))
    val thinking = message.thinking
    if (!thinking.isNullOrBlank()) {
        add(streamingFeed.thinkingFor(message.id, thinking))
    } else {
        streamingFeed.clearThinking()
    }
    val displayBlocks = markdownCache.displayBlocksFor(message)
    if (displayBlocks.isNotEmpty()) {
        appendStreamingDisplayBlocks(this, message, displayBlocks, markdownCache, streamingFeed)
    } else {
        streamingFeed.clearDisplayBlocks()
        if (thinking.isNullOrBlank() && message.artifacts.isEmpty()) {
            add(streamingFeed.streamingActivityFor(message.id, tab.statusDetail))
        } else {
            streamingFeed.clearStreamingActivity()
        }
    }
    val artifactItems = streamingFeed.artifactsFor(message.id, message.artifacts)
    if (artifactItems.isNotEmpty()) {
        addAllDirect(artifactItems)
    }
    appendAssistantStatusAndFooter(
        items = this,
        tab = tab,
        message = message,
        isStreaming = true,
        isLatestMessage = isLatestMessage,
        rate = rate,
    )
}

private fun appendStreamingDisplayBlocks(
    items: MutableList<ChatFeedItem>,
    message: ChatMessage,
    displayBlocks: List<AssistantDisplayBlock>,
    markdownCache: ChatMarkdownCache,
    streamingFeed: StreamingMessageFeed,
) {
    streamingFeed.prepareDisplayBlockSlots(displayBlocks.size)
    displayBlocks.forEachIndexed { blockIndex, block ->
        val isLastBlock = blockIndex == displayBlocks.lastIndex
        when (block) {
            is AssistantDisplayBlock.TextBlock -> {
                val mdBlocks =
                    markdownCache.textBlocksFor(
                        message = message,
                        blockIndex = blockIndex,
                        markdown = block.text,
                        isStreaming = isLastBlock,
                        maxSyncChars = 0,
                    )
                streamingFeed
                    .textBlockCacheAt(blockIndex)
                    .appendFor(items, message.id, blockIndex, mdBlocks)
            }

            is AssistantDisplayBlock.ToolRunBlock -> {
                items.add(
                    streamingFeed.toolRunFor(
                        tabId = message.tabId,
                        messageId = message.id,
                        blockIndex = blockIndex,
                        toolCalls = block.toolCalls,
                        isLive = isLastBlock,
                    ),
                )
            }
        }
    }
}

private fun MutableList<ChatFeedItem>.buildStaticAssistantFeedItems(
    tab: TabRecord,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
    markdownCache: ChatMarkdownCache,
) {
    add(
        ChatFeedItem.AssistantHeader(
            key = "${message.id}:header",
            addMessageGap = addMessageGap,
            isStreaming = false,
            agent = tab.agent,
            agentLabel = tab.agentLabel,
            rate = null,
        ),
    )
    val thinking = message.thinking
    if (!thinking.isNullOrBlank()) {
        add(
            ChatFeedItem.AssistantThinking(
                key = "${message.id}:thinking",
                thinking = thinking,
                isStreaming = false,
            ),
        )
    }
    val displayBlocks = markdownCache.displayBlocksFor(message)
    if (displayBlocks.isNotEmpty()) {
        appendAssistantDisplayBlocks(this, message, displayBlocks, markdownCache)
    } else if (
        thinking.isNullOrBlank() && message.artifacts.isEmpty() && isEmptyAssistantResponse(message)
    ) {
        add(ChatFeedItem.EmptyAssistantResponse(key = "${message.id}:empty"))
    }
    for (artifact in message.artifacts) {
        add(
            ChatFeedItem.ArtifactCard(
                key = "${message.id}:artifact:${artifact.id}",
                artifact = artifact,
            ),
        )
    }
    appendAssistantStatusAndFooter(
        items = this,
        tab = tab,
        message = message,
        isStreaming = false,
        isLatestMessage = isLatestMessage,
        rate = rate,
    )
}

private fun isEmptyAssistantResponse(message: ChatMessage): Boolean {
    if (message.status != "complete") return false
    return message.error.isNullOrBlank() &&
        message.deniedActions.isEmpty() &&
        message.artifacts.isEmpty() &&
        message.exitCode == null
}

internal fun shouldShowAssistantErrorBanner(message: ChatMessage): Boolean {
    val error = message.error?.trim().orEmpty()
    if (error.isEmpty()) return false
    val exitCode = message.exitCode
    if (exitCode != null && exitCode != 0 && error == "Exited with code $exitCode") {
        return false
    }
    return true
}

/** Adds how the turn ended, if not normally: a sign-in card, an error, or an interruption. */
private fun appendAssistantOutcome(
    items: MutableList<ChatFeedItem>,
    tab: TabRecord,
    message: ChatMessage,
    isStreaming: Boolean,
    isLatestMessage: Boolean,
) {
    val signInCommand = message.signInCommand?.trim()?.takeIf { it.isNotEmpty() }
    if (signInCommand != null) {
        items.add(
            ChatFeedItem.SignInRequired(
                key = "${message.id}:sign_in",
                agentLabel = tab.agentLabel,
                command = signInCommand,
                canAct = isLatestMessage && !isStreaming && tab.status != "working",
            ),
        )
    } else if (shouldShowAssistantErrorBanner(message)) {
        items.add(ChatFeedItem.AssistantError(key = "${message.id}:error", error = message.error!!))
    } else if (message.status == "interrupted") {
        items.add(ChatFeedItem.AssistantInterrupted(key = "${message.id}:interrupted"))
    }
}

private fun appendAssistantStatusAndFooter(
    items: MutableList<ChatFeedItem>,
    tab: TabRecord,
    message: ChatMessage,
    isStreaming: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
) {
    if (message.deniedActions.isNotEmpty()) {
        val effectivePermissionMode = message.permissionMode ?: tab.permissionMode
        val deniedUnderFullAccess = effectivePermissionMode == "full-access"
        val canRetryWithFullAccess =
            !deniedUnderFullAccess && isLatestMessage && !isStreaming && tab.status != "working"
        items.add(
            ChatFeedItem.BlockedPermissions(
                key = "${message.id}:denied",
                agent = tab.agent,
                deniedActions = message.deniedActions,
                deniedUnderFullAccess = deniedUnderFullAccess,
                canRetryWithFullAccess = canRetryWithFullAccess,
            ),
        )
    }
    appendAssistantOutcome(items, tab, message, isStreaming, isLatestMessage)
    if (!isStreaming) {
        val baseUsageSummary = formatUsage(message.usage)
        val hasFooterContent =
            message.text.isNotBlank() || baseUsageSummary != null || message.exitCode != null
        if (hasFooterContent) {
            val nonEmptyRate = rate?.ifEmpty { null }
            val usageSummary =
                when {
                    baseUsageSummary != null && nonEmptyRate != null ->
                        "$baseUsageSummary · $nonEmptyRate"
                    baseUsageSummary != null -> baseUsageSummary
                    else -> nonEmptyRate
                }
            items.add(
                ChatFeedItem.AssistantFooter(
                    key = "${message.id}:footer",
                    messageId = message.id,
                    text = message.text,
                    usageSummary = usageSummary,
                    exitCode = message.exitCode,
                ),
            )
        }
    }
}

private fun appendAssistantDisplayBlocks(
    items: MutableList<ChatFeedItem>,
    message: ChatMessage,
    displayBlocks: List<AssistantDisplayBlock>,
    markdownCache: ChatMarkdownCache,
) {
    displayBlocks.forEachIndexed { blockIndex, block ->
        when (block) {
            is AssistantDisplayBlock.TextBlock -> {
                val mdBlocks =
                    markdownCache.textBlocksFor(
                        message = message,
                        blockIndex = blockIndex,
                        markdown = block.text,
                        isStreaming = false,
                        maxSyncChars = 0,
                    )
                mdBlocks.forEachIndexed { mdIndex, mdBlock ->
                    appendMdBlockFeedItems(
                        items = items,
                        blockKeyPrefix = "${message.id}:text:$blockIndex:md:$mdIndex",
                        mdBlock = mdBlock,
                        isFirstInSegment = mdIndex == 0,
                    )
                }
            }

            is AssistantDisplayBlock.ToolRunBlock -> {
                // One item for a run of any length, keyed by its first call, so the card grows in
                // place when a second call joins instead of being swapped.
                items.add(
                    ChatFeedItem.ToolRun(
                        key = "${message.id}:tool:${block.toolCalls.first().id}",
                        tabId = message.tabId,
                        messageId = message.id,
                        toolCalls = block.toolCalls,
                        isLive = false,
                    ),
                )
            }
        }
    }
}

private fun buildMdBlockFeedItems(
    blockKeyPrefix: String,
    mdBlock: MdBlock,
    isFirstInSegment: Boolean,
): List<ChatFeedItem> {
    val out = ArrayList<ChatFeedItem>(4)
    appendMdBlockFeedItems(out, blockKeyPrefix, mdBlock, isFirstInSegment)
    return out
}

private fun appendMdBlockFeedItems(
    items: MutableList<ChatFeedItem>,
    blockKeyPrefix: String,
    mdBlock: MdBlock,
    isFirstInSegment: Boolean,
) {
    when {
        mdBlock is MdBlock.ItemList -> {
            val maxNumber = mdBlock.start + mdBlock.items.size - 1
            mdBlock.items.forEachIndexed { itemIndex, listItem ->
                items.add(
                    ChatFeedItem.MarkdownListItem(
                        key = "$blockKeyPrefix:li:$itemIndex",
                        item = listItem,
                        ordered = mdBlock.ordered,
                        number = mdBlock.start + itemIndex,
                        maxNumber = maxNumber,
                        tight = mdBlock.tight,
                        isFirstInList = itemIndex == 0,
                    ),
                )
            }
        }

        mdBlock is MdBlock.Table && mdBlock.header.cells.isNotEmpty() -> {
            appendMarkdownTableItems(items, blockKeyPrefix, mdBlock)
        }

        mdBlock is MdBlock.CodeBlock -> {
            appendCodeBlockItems(items, blockKeyPrefix, mdBlock, isFirstInSegment)
        }

        else -> {
            items.add(
                ChatFeedItem.MarkdownBlock(
                    key = blockKeyPrefix,
                    block = mdBlock,
                    isFirstInSegment = isFirstInSegment,
                ),
            )
        }
    }
}

private fun appendMarkdownTableItems(
    items: MutableList<ChatFeedItem>,
    blockKeyPrefix: String,
    table: MdBlock.Table,
) {
    val bodyRows = table.rows
    items.add(
        ChatFeedItem.MarkdownTableRow(
            key = "$blockKeyPrefix:tr:0",
            spec =
                VirtualizedTableRowSpec(
                    table = table,
                    row = table.header,
                    tableScrollKey = blockKeyPrefix,
                    isHeader = true,
                    isFirstRow = true,
                    isLastRow = bodyRows.isEmpty(),
                ),
        ),
    )
    bodyRows.forEachIndexed { rowIndex, row ->
        items.add(
            ChatFeedItem.MarkdownTableRow(
                key = "$blockKeyPrefix:tr:${rowIndex + 1}",
                spec =
                    VirtualizedTableRowSpec(
                        table = table,
                        row = row,
                        tableScrollKey = blockKeyPrefix,
                        isHeader = false,
                        isFirstRow = false,
                        isLastRow = rowIndex == bodyRows.lastIndex,
                    ),
            ),
        )
    }
}

private fun appendCodeBlockItems(
    items: MutableList<ChatFeedItem>,
    blockKeyPrefix: String,
    codeBlock: MdBlock.CodeBlock,
    isFirstInSegment: Boolean,
) {
    val split = splitCodeBlockIntoChunks(codeBlock.code)
    if (split == null) {
        items.add(
            ChatFeedItem.MarkdownBlock(
                key = blockKeyPrefix,
                block = codeBlock,
                isFirstInSegment = isFirstInSegment,
            ),
        )
        return
    }
    items.add(
        ChatFeedItem.CodeBlockHeader(
            key = "$blockKeyPrefix:code:hdr",
            language = codeBlock.language,
            fullCode = codeBlock.code,
        ),
    )
    val chunks = split.chunks
    chunks.forEachIndexed { chunkIndex, chunkText ->
        items.add(
            ChatFeedItem.CodeBlockChunk(
                key = "$blockKeyPrefix:code:$chunkIndex",
                spec =
                    VirtualizedCodeBlockChunkSpec(
                        text = chunkText,
                        longestLine = split.longestLine,
                        blockScrollKey = blockKeyPrefix,
                        isFirstChunk = chunkIndex == 0,
                        isLastChunk = chunkIndex == chunks.lastIndex,
                    ),
            ),
        )
    }
}

@Composable
fun ChatWorkspace(
    tab: TabRecord,
    messages: List<ChatMessage>,
    isLoading: Boolean,
    isConnected: Boolean,
    modifier: Modifier = Modifier,
    actions: ChatWorkspaceActions = ChatWorkspaceActions(),
    artifacts: List<HtmlArtifact> = emptyList(),
    activeStatusDetailFlow: StateFlow<String?>? = null,
    historyState: TabHistoryUiState = TabHistoryUiState(isLoading = isLoading),
    toolCallDetailsFlow: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>>? = null,
    modelLabel: String? = null,
    hasCustomModel: Boolean = false,
    attachments: ComposerAttachments? = null,
    skills: ComposerSkills? = null,
    draft: TextFieldState = key(tab.id) { rememberTextFieldState() },
    throughput: Map<String, String> = emptyMap(),
    keyboard: ComposerKeyboard = ComposerKeyboard.forAgent(tab.agent),
) {
    val listState =
        rememberSaveable(tab.id, saver = LazyListState.Saver) {
            LazyListState()
        }
    val cacheStore = LocalChatMarkdownCacheStore.current
    val scope = rememberCoroutineScope()
    val parseDispatcher = LocalMarkdownParseDispatcher.current
    val syncParseThreshold = LocalMarkdownSyncParseThreshold.current
    val ownedMarkdownCache =
        remember(cacheStore, tab.id, scope, parseDispatcher, syncParseThreshold) {
            if (cacheStore == null) {
                ChatMarkdownCache(
                    scope = scope,
                    parseDispatcher = parseDispatcher,
                    syncThresholdChars = syncParseThreshold,
                )
            } else {
                null
            }
        }
    DisposableEffect(ownedMarkdownCache) {
        onDispose { ownedMarkdownCache?.cancelAll() }
    }
    val markdownCache =
        remember(cacheStore, tab.id, ownedMarkdownCache) {
            cacheStore?.cacheFor(tab.id) ?: requireNotNull(ownedMarkdownCache)
        }
    val horizontalScrollStore = remember(tab.id) { SharedHorizontalScrollStore() }
    val textMeasurer = rememberTextMeasurer()
    val markdownIconPainters = LocalMarkdownIconPainters.current ?: rememberMarkdownIconPainters()
    val chatIconPainters = LocalChatIconPainters.current ?: rememberChatIconPainters(tab.agent)
    val markdownStyle =
        rememberMarkdownStyle(
            textColor = MaterialTheme.colorScheme.onSurface,
            measurer = textMeasurer,
        )
    val feedItems =
        remember(
            markdownCache,
            messages,
            artifacts,
            tab.agent,
            tab.agentLabel,
            tab.status,
            if (activeStatusDetailFlow == null) tab.statusDetail else null,
            tab.permissionMode,
            throughput,
            markdownCache.commitVersion,
        ) {
            buildChatFeedItems(
                tab = tab,
                messages = messages,
                tabArtifacts = artifacts,
                throughput = throughput,
                markdownCache = markdownCache,
            )
        }
    SideEffect {
        markdownCache.flushPending(messages)
    }
    val isWorking = tab.status == "working"
    val showShellStdinControls = tab.agent == "shell" && isWorking && actions.onSendStdin != null
    var shellComposerMode by remember(tab.id) { mutableStateOf(ShellComposerMode.QUEUE) }
    LaunchedEffect(tab.id, isWorking) {
        if (!isWorking) {
            shellComposerMode = ShellComposerMode.QUEUE
        }
    }
    val isShellStdinActive = showShellStdinControls && shellComposerMode == ShellComposerMode.STDIN
    val forceInterruptAction =
        remember(actions) { actions.onForceInterrupt ?: { actions.onInterrupt() } }

    val showHistoryBanner =
        messages.isNotEmpty() && (!historyState.isSynced || historyState.historyError != null)
    val showLoadEarlierHeader = historyState.isSynced && historyState.hasMoreBefore
    val headerItemCount = (if (showHistoryBanner) 1 else 0) + (if (showLoadEarlierHeader) 1 else 0)
    val effectiveIsLoading = isLoading || historyState.isLoading
    val showHistoryUnavailable =
        messages.isEmpty() &&
            artifacts.isEmpty() &&
            !effectiveIsLoading &&
            (historyState.historyError != null || (!historyState.isSynced && tab.hasServerHistory))

    val autoScroll =
        rememberChatAutoScrollState(
            tabId = tab.id,
            listState = listState,
            messages = messages,
            artifacts = artifacts,
            feedItemCount = headerItemCount + feedItems.size,
            markdownCommitVersion = markdownCache.commitVersion,
        )

    // Keep the viewport anchored to the previous top message when older pages are prepended.
    var previousFirstMessageId by remember(tab.id) { mutableStateOf(messages.firstOrNull()?.id) }
    LaunchedEffect(tab.id, messages.firstOrNull()?.id) {
        val prevId = previousFirstMessageId
        val curFirstId = messages.firstOrNull()?.id
        if (prevId != null && curFirstId != null && curFirstId != prevId) {
            val anchorIdx = feedItems.indexOfFirst { it.key.startsWith("$prevId:") }
            if (anchorIdx > 0) {
                val targetIndex = headerItemCount + anchorIdx
                val offset = listState.firstVisibleItemScrollOffset
                autoScroll.autoScrollPinned = false
                autoScroll.isProgrammaticScroll = true
                try {
                    listState.scrollToItem(targetIndex, offset)
                } finally {
                    autoScroll.isProgrammaticScroll = false
                }
            }
        }
        previousFirstMessageId = curFirstId
    }

    Column(
        modifier = modifier.fillMaxSize().imePadding(),
    ) {
        Box(
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            CompositionLocalProvider(
                LocalInlineTextCache provides markdownCache.inlineTextCache,
                LocalMarkdownTextMeasurer provides textMeasurer,
                LocalMarkdownIconPainters provides markdownIconPainters,
                LocalChatIconPainters provides chatIconPainters,
                LocalSharedHorizontalScrollStore provides horizontalScrollStore,
                LocalToolCallDetailsFlow provides toolCallDetailsFlow,
            ) {
                MarkdownSelectionContainer {
                    LazyColumn(
                        state = listState,
                        modifier =
                            Modifier.fillMaxSize()
                                .nestedScroll(autoScroll.nestedScrollConnection)
                                .testTag("chat_message_list"),
                        contentPadding =
                            PaddingValues(
                                start = 16.dp,
                                top = 14.dp,
                                end = 16.dp,
                                bottom =
                                    if (messages.isEmpty() && artifacts.isEmpty()) 14.dp else 0.dp,
                            ),
                        verticalArrangement = Arrangement.Top,
                    ) {
                        if (showHistoryBanner) {
                            item(
                                key = "history_sync_error_banner",
                                contentType = "history_banner",
                            ) {
                                DisableSelection {
                                    HistorySyncErrorBanner(
                                        isMissingEarlierHistory = !historyState.isSynced,
                                        errorDetail = historyState.historyError,
                                        onRetry = actions.onRetryHistory,
                                    )
                                }
                            }
                        }
                        if (showLoadEarlierHeader) {
                            item(key = "load_earlier_messages", contentType = "load_earlier") {
                                DisableSelection {
                                    LoadEarlierMessagesHeader(
                                        isLoadingOlder = historyState.isLoadingOlder,
                                        errorDetail = historyState.olderPageError,
                                        onLoadOlder = actions.onLoadOlderMessages,
                                    )
                                }
                            }
                        }
                        itemsIndexed(
                            items = feedItems,
                            key = { _, item -> item.key },
                            contentType = { _, item -> item.contentType },
                        ) { index, item ->
                            val topSpacing =
                                when {
                                    index == 0 -> 0.dp
                                    item.addMessageGap -> 16.dp
                                    item is ChatFeedItem.MarkdownListItem &&
                                        item.tight &&
                                        !item.isFirstInList -> 4.dp
                                    item is ChatFeedItem.MarkdownTableRow &&
                                        !item.spec.isFirstRow -> 0.dp
                                    item is ChatFeedItem.CodeBlockChunk -> 0.dp
                                    else -> 10.dp
                                }
                            Box(
                                modifier =
                                    Modifier.fillMaxWidth()
                                        .then(
                                            if (topSpacing > 0.dp)
                                                Modifier.padding(top = topSpacing)
                                            else Modifier,
                                        ),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier.fillMaxWidth().widthIn(max = 760.dp),
                                ) {
                                    ChatFeedItemContent(
                                        item = item,
                                        markdownStyle = markdownStyle,
                                        actions = actions,
                                        activeStatusDetailFlow = activeStatusDetailFlow,
                                    )
                                }
                            }
                        }
                        if (feedItems.isNotEmpty()) {
                            item(key = CHAT_BOTTOM_SENTINEL_KEY, contentType = "bottom_sentinel") {
                                Spacer(Modifier.height(17.dp))
                            }
                        }
                    }
                }
            }

            if (effectiveIsLoading && messages.isEmpty() && artifacts.isEmpty()) {
                CircularProgressIndicator(
                    modifier = Modifier.align(Alignment.Center).testTag("chat_loading_indicator"),
                )
            } else if (showHistoryUnavailable) {
                HistoryUnavailableState(
                    errorDetail = historyState.historyError,
                    onRetry = actions.onRetryHistory,
                )
            } else if (messages.isEmpty() && artifacts.isEmpty()) {
                EmptyChatState(
                    tab = tab,
                    onPickPrompt = { prompt ->
                        if (isConnected && !isWorking) {
                            actions.onSendMessage(prompt)
                        } else {
                            draft.setTextAndPlaceCursorAtEnd(prompt)
                        }
                    },
                )
            }

            ScrollToBottomFab(
                autoScroll = autoScroll,
                modifier = Modifier.align(Alignment.BottomEnd).padding(14.dp),
            )
        }

        val placeholder =
            when {
                isShellStdinActive -> stringResource(R.string.shell_stdin_placeholder)

                isWorking && tab.agent == "shell" ->
                    stringResource(R.string.composer_queue_shell_placeholder)

                isWorking -> stringResource(R.string.composer_queue_agent_placeholder)

                tab.agent == "shell" ->
                    stringResource(R.string.composer_shell_placeholder, tab.folderName)

                else -> stringResource(R.string.composer_agent_placeholder, tab.agentLabel)
            }
        val baseComposerState =
            ChatComposerState(
                tabId = tab.id,
                placeholder = placeholder,
                isWorking = isWorking,
                isConnected = isConnected,
                statusDetail =
                    if (isWorking && activeStatusDetailFlow == null) tab.statusDetail else null,
                queuedMessages = tab.queuedMessages,
                modelLabel = modelLabel,
                hasCustomModel = hasCustomModel,
                showShellStdinControls = showShellStdinControls,
                shellComposerMode = shellComposerMode,
            )
        val composerActions =
            remember(
                actions,
                autoScroll,
                isShellStdinActive,
                draft,
                attachments,
                forceInterruptAction,
            ) {
                ChatComposerActions(
                    onOpenModelPicker = actions.onOpenModelPicker,
                    onSelectShellMode = { shellComposerMode = it },
                    onSendEof = { actions.onSendStdin?.invoke(null, true) },
                    onSend = {
                        if (isShellStdinActive) {
                            val rawText = draft.text.toString()
                            draft.setTextAndPlaceCursorAtEnd("")
                            autoScroll.onUserSentMessage()
                            actions.onSendStdin("$rawText\n", false)
                        } else {
                            val text = draft.text.toString().trim()
                            if (text.isNotEmpty() || attachments?.hasReady == true) {
                                draft.setTextAndPlaceCursorAtEnd("")
                                autoScroll.onUserSentMessage()
                                actions.onSendMessage(text)
                            }
                        }
                    },
                    onForceInterrupt = { draftText ->
                        if (!draftText.isNullOrBlank()) {
                            draft.setTextAndPlaceCursorAtEnd("")
                        }
                        forceInterruptAction(draftText)
                    },
                    onRemoveQueuedMessage = actions.onRemoveQueuedMessage,
                )
            }

        ActiveChatComposer(
            baseState = baseComposerState,
            activeStatusDetailFlow = activeStatusDetailFlow,
            draft = draft,
            keyboard = keyboard,
            actions = composerActions,
            attachments = attachments,
            skills = skills,
        )
    }
}

@Composable
private fun ActiveChatComposer(
    baseState: ChatComposerState,
    activeStatusDetailFlow: StateFlow<String?>?,
    draft: TextFieldState,
    keyboard: ComposerKeyboard,
    actions: ChatComposerActions,
    attachments: ComposerAttachments?,
    skills: ComposerSkills?,
) {
    val liveStatusDetail =
        if (baseState.isWorking && activeStatusDetailFlow != null) {
            activeStatusDetailFlow.collectAsStateWithLifecycle().value
        } else {
            baseState.statusDetail
        }
    val composerState =
        if (liveStatusDetail == baseState.statusDetail) {
            baseState
        } else {
            baseState.copy(statusDetail = liveStatusDetail)
        }
    ChatComposer(
        state = composerState,
        draft = draft,
        keyboard = keyboard,
        actions = actions,
        attachments = attachments,
        skills = skills,
    )
}

@Composable
private fun ScrollToBottomFab(
    autoScroll: ChatAutoScrollState,
    modifier: Modifier = Modifier,
) {
    if (autoScroll.showScrollToBottom) {
        SmallFloatingActionButton(
            onClick = autoScroll::scrollToBottom,
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.solid(),
            contentColor = MaterialTheme.colorScheme.onSurface,
            modifier = modifier.testTag("scroll_to_bottom_fab"),
        ) {
            Icon(
                imageVector = Icons.Rounded.ArrowDownward,
                contentDescription = stringResource(R.string.scroll_to_bottom),
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyChatState(
    tab: TabRecord,
    onPickPrompt: (String) -> Unit,
) {
    val suggestions =
        remember(tab.agent) {
            if (tab.agent == "shell") {
                listOf("git status", "ls -la", "git log -n 5 --oneline")
            } else {
                listOf(
                    "Summarize git status and recent commits",
                    "Explain the architecture of this repo",
                    "Run the test suite and report any issues",
                )
            }
        }

    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.75f),
            modifier = Modifier.size(60.dp),
        ) {
            Icon(
                imageVector = agentIcon(tab.agent),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(16.dp).testTag("empty_chat_agent_icon"),
            )
        }
        Spacer(Modifier.height(14.dp))
        Text(
            text = tab.agentLabel,
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = tab.cwd,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = MonoFontFamily,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(22.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            for (prompt in suggestions) {
                AssistChip(
                    onClick = { onPickPrompt(prompt) },
                    label = {
                        Text(
                            text = prompt,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily =
                                if (tab.agent == "shell") MonoFontFamily
                                else MaterialTheme.typography.bodySmall.fontFamily,
                        )
                    },
                )
            }
        }
    }
}

@Composable
private fun UserMessageBubble(message: ChatMessage) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (message.skills.isNotEmpty()) {
            MessageSkillsRow(
                messageId = message.id,
                skills = message.skills,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        if (message.attachments.isNotEmpty()) {
            MessageAttachmentsRow(
                tabId = message.tabId,
                attachments = message.attachments,
                modifier = Modifier.widthIn(max = 320.dp),
            )
        }
        // A message can be images only, in which case there is no text bubble to draw.
        if (message.text.isNotBlank() || message.attachments.isEmpty()) {
            Surface(
                shape = themedCorner(20.dp, 20.dp, 6.dp, 20.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.widthIn(max = 320.dp),
            ) {
                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodyLarge.copy(lineHeight = 22.sp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(horizontal = 15.dp, vertical = 10.dp),
                )
            }
        }
        if (message.text.isNotBlank()) {
            MessageCopyButton(message.text, stringResource(R.string.action_copy_command))
        }
    }
}

@Composable
internal fun ChatFeedItemContent(
    item: ChatFeedItem,
    markdownStyle: MarkdownStyle,
    actions: ChatWorkspaceActions,
    activeStatusDetailFlow: StateFlow<String?>? = null,
) {
    when (item) {
        is ChatFeedItem.MarkdownBlock ->
            VirtualizedMarkdownBlock(
                block = item.block,
                isFirst = item.isFirstInSegment,
                style = markdownStyle,
                modifier = Modifier.fillMaxWidth(),
            )

        is ChatFeedItem.MarkdownListItem ->
            VirtualizedMarkdownListItem(
                item = item.item,
                ordered = item.ordered,
                number = item.number,
                maxNumber = item.maxNumber,
                tight = item.tight,
                style = markdownStyle,
                modifier = Modifier.fillMaxWidth(),
            )

        is ChatFeedItem.MarkdownTableRow ->
            VirtualizedMarkdownTableRow(
                spec = item.spec,
                style = markdownStyle,
            )

        is ChatFeedItem.CodeBlockHeader ->
            DisableSelection {
                VirtualizedCodeBlockHeader(
                    language = item.language,
                    fullCode = item.fullCode,
                )
            }

        is ChatFeedItem.CodeBlockChunk ->
            VirtualizedCodeBlockChunk(
                spec = item.spec,
            )

        is ChatFeedItem.UserMessage -> DisableSelection { UserMessageBubble(item.message) }

        is ChatFeedItem.AssistantHeader ->
            DisableSelection {
                AssistantMessageHeader(
                    agent = item.agent,
                    agentLabel = item.agentLabel,
                    rate = item.rate,
                    isStreaming = item.isStreaming,
                )
            }

        is ChatFeedItem.AssistantThinking ->
            DisableSelection {
                ThinkingAccordionCard(
                    thinking = item.thinking,
                    isStreaming = item.isStreaming,
                )
            }

        is ChatFeedItem.ToolRun ->
            DisableSelection {
                ToolCallRunCard(
                    tabId = item.tabId,
                    messageId = item.messageId,
                    toolCalls = item.toolCalls,
                    isLive = item.isLive,
                    onLoadToolDetails = actions.onLoadToolDetails,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

        is ChatFeedItem.StreamingActivity ->
            DisableSelection {
                AssistantStreamingActivity(
                    fallbackStatusDetail = item.statusDetail,
                    activeStatusDetailFlow = activeStatusDetailFlow,
                )
            }

        is ChatFeedItem.EmptyAssistantResponse ->
            DisableSelection {
                Text(
                    text = stringResource(R.string.assistant_empty_response),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

        is ChatFeedItem.BlockedPermissions ->
            DisableSelection {
                BlockedPermissionCard(
                    agent = item.agent,
                    deniedActions = item.deniedActions,
                    deniedUnderFullAccess = item.deniedUnderFullAccess,
                    canRetryWithFullAccess = item.canRetryWithFullAccess,
                    onRetryFullAccess = actions.onRetryFullAccess,
                )
            }

        is ChatFeedItem.SignInRequired ->
            DisableSelection {
                SignInRequiredCard(
                    agentName = item.agentLabel,
                    command = item.command,
                    canAct = item.canAct,
                    onSignIn = actions.onSignIn,
                    onRetry = actions.onRetryLastPrompt,
                )
            }

        is ChatFeedItem.AssistantError ->
            DisableSelection {
                AssistantErrorBanner(error = item.error)
            }

        is ChatFeedItem.AssistantInterrupted ->
            DisableSelection {
                Text(
                    text = stringResource(R.string.status_interrupted),
                    style = MaterialTheme.typography.labelSmall,
                    color = AppTheme.colors.warning,
                )
            }

        is ChatFeedItem.AssistantFooter ->
            DisableSelection {
                AssistantMessageFooter(
                    messageId = item.messageId,
                    text = item.text,
                    usageSummary = item.usageSummary,
                    exitCode = item.exitCode,
                )
            }

        is ChatFeedItem.ArtifactCard ->
            DisableSelection {
                HtmlArtifactCard(
                    artifact = item.artifact,
                    onOpen = { actions.onOpenArtifact(item.artifact) },
                    onShare = { actions.onShareArtifact(item.artifact) },
                )
            }
    }
}

@Composable
private fun AssistantMessageHeader(
    agent: String,
    agentLabel: String,
    rate: String?,
    isStreaming: Boolean,
) {
    val agentPainter =
        LocalChatIconPainters.current?.agent ?: rememberVectorPainter(agentIcon(agent))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
            modifier = Modifier.size(26.dp),
        ) {
            Icon(
                painter = agentPainter,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(5.dp).testTag("assistant_header_agent_icon"),
            )
        }
        Text(
            text = agentLabel,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (isStreaming) {
            Surface(
                shape = themedCorner(10.dp),
                color = AppTheme.colors.info.copy(alpha = 0.14f),
                modifier = Modifier.testTag("streaming_working_badge"),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    WorkingPulseDots(
                        color = AppTheme.colors.info,
                        dotSize = 4.dp,
                    )
                    Text(
                        text = stringResource(R.string.status_working_badge),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AppTheme.colors.info,
                    )
                }
            }
            if (rate != null) {
                Text(
                    text = rate,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun AssistantStreamingActivity(
    fallbackStatusDetail: String?,
    activeStatusDetailFlow: StateFlow<String?>? = null,
) {
    val statusDetail =
        if (activeStatusDetailFlow != null) {
            activeStatusDetailFlow.collectAsStateWithLifecycle().value
        } else {
            fallbackStatusDetail
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(vertical = 2.dp).testTag("streaming_activity_indicator"),
    ) {
        ThinkingRobotIndicator(
            color = AppTheme.colors.info,
            modifier = Modifier.size(width = 34.dp, height = 20.dp),
        )
        Text(
            text =
                statusDetail?.takeIf { it.isNotBlank() }
                    ?: stringResource(R.string.status_working_fallback),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AssistantErrorBanner(error: String) {
    Surface(
        shape = themedCorner(12.dp),
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(
                painter =
                    LocalChatIconPainters.current?.errorBannerOutline
                        ?: rememberVectorPainter(Icons.Rounded.ErrorOutline),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.size(18.dp),
            )
            Text(
                text = error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
    }
}

@Composable
private fun AssistantMessageFooter(
    messageId: String,
    text: String,
    usageSummary: String?,
    exitCode: Int? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (exitCode != null) {
                ShellExitCodeBadge(
                    messageId = messageId,
                    exitCode = exitCode,
                )
            }
            if (usageSummary != null) {
                Text(
                    text = usageSummary,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.78f),
                )
            } else if (exitCode == null) {
                Spacer(Modifier.width(1.dp))
            }
        }
        if (text.isNotBlank()) {
            MessageCopyButton(text, stringResource(R.string.action_copy_message))
        }
    }
}

@Composable
private fun MessageCopyButton(
    text: String,
    contentDescription: String,
) {
    val clipboard = LocalClipboardManager.current
    var copied by remember { mutableStateOf(false) }

    if (copied) {
        LaunchedEffect(Unit) {
            delay(1800)
            copied = false
        }
    }

    IconButton(
        onClick = {
            clipboard.setText(AnnotatedString(text))
            copied = true
        },
    ) {
        val iconPainters = LocalMarkdownIconPainters.current
        val painter =
            if (copied) {
                iconPainters?.check ?: rememberVectorPainter(Icons.Rounded.Check)
            } else {
                iconPainters?.contentCopy ?: rememberVectorPainter(Icons.Rounded.ContentCopy)
            }
        Icon(
            painter = painter,
            contentDescription = contentDescription,
            modifier = Modifier.size(16.dp),
            tint =
                if (copied) AppTheme.colors.success else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ShellExitCodeBadge(
    messageId: String,
    exitCode: Int,
) {
    val isSuccess = exitCode == 0
    val tint = if (isSuccess) AppTheme.colors.success else MaterialTheme.colorScheme.error
    val containerColor =
        if (isSuccess) {
            AppTheme.colors.success.copy(alpha = 0.14f)
        } else {
            MaterialTheme.colorScheme.errorContainer
        }
    Surface(
        shape = themedCorner(8.dp),
        color = containerColor,
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
        modifier =
            Modifier.semantics(mergeDescendants = true) {}.testTag("shell_exit_code_$messageId"),
    ) {
        Text(
            text = stringResource(R.string.shell_exit_code, exitCode),
            style = MaterialTheme.typography.labelSmall,
            fontFamily = MonoFontFamily,
            fontWeight = FontWeight.SemiBold,
            color = tint,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

internal fun formatCompactTokenCount(tokens: Long): String =
    when {
        tokens <= 0L -> "0"
        tokens < 1_000L -> tokens.toString()
        tokens < 10_000L -> {
            val tenths = (tokens + 50L) / 100L
            if (tenths >= 100L || tenths % 10L == 0L) {
                "${tenths / 10L}k"
            } else {
                "${tenths / 10L}.${tenths % 10L}k"
            }
        }
        tokens < 1_000_000L -> {
            val thousands = (tokens + 500L) / 1_000L
            if (thousands >= 1_000L) "1M" else "${thousands}k"
        }
        else -> {
            val tenthsM = (tokens + 50_000L) / 100_000L
            if (tenthsM % 10L == 0L) {
                "${tenthsM / 10L}M"
            } else {
                "${tenthsM / 10L}.${tenthsM % 10L}M"
            }
        }
    }

internal fun formatUsage(usage: UsageStats?): String? {
    if (usage == null) return null
    val parts = mutableListOf<String>()
    val cachedTok = usage.cachedInputTokens?.takeIf { it > 0L }
    if (usage.inputTokens != null || cachedTok != null || usage.outputTokens != null) {
        val inTok = usage.inputTokens ?: 0L
        val outTok = usage.outputTokens ?: 0L
        val inputPart =
            if (cachedTok != null) {
                "$inTok in + ${formatCompactTokenCount(cachedTok)} cached"
            } else {
                "$inTok in"
            }
        parts.add("$inputPart · $outTok out")
    }
    val costUsd = usage.costUsd
    val sessionCostUsd = usage.sessionCostUsd
    if (costUsd != null && costUsd > 0.0) {
        parts.add(String.format(Locale.US, "$%.4f", costUsd))
    } else if (sessionCostUsd != null && sessionCostUsd > 0.0) {
        parts.add(String.format(Locale.US, "$%.4f total", sessionCostUsd))
    }
    val durationMs = usage.durationMs
    if (durationMs != null && durationMs > 0L) {
        parts.add(formatDuration(durationMs))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}
