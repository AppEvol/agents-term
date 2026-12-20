package com.appevol.agentsterm.ui.chat

import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.VirtualizedCodeBlockChunkSpec
import com.appevol.agentsterm.ui.markdown.VirtualizedTableRowSpec
import com.appevol.agentsterm.ui.markdown.splitCodeBlockIntoChunks
import java.util.Locale

internal fun MutableList<ChatFeedItem>.addAllDirect(items: List<ChatFeedItem>) {
    for (i in items.indices) {
        add(items[i])
    }
}

/**
 * Deterministic `LazyColumn` key for a user message bubble. Uses `clientMutationId` when present so
 * an optimistic bubble and its reconciled server message share the exact same key (zero flicker).
 */
internal fun userMessageFeedKey(messageId: String, clientMutationId: String?): String =
    clientMutationId?.takeIf { it.isNotBlank() }?.let { "mut:$it:user" } ?: "$messageId:user"

internal fun buildChatFeedItems(
    tabContext: ChatFeedTabContext,
    messages: List<ChatMessage>,
    tabArtifacts: List<HtmlArtifact>,
    throughput: Map<String, String>,
    pipeline: ChatTabFeedPipeline,
    pendingFeedMessages: List<PendingOutgoingMessage> = emptyList(),
    syncBudgetOverride: Int? = null,
): List<ChatFeedItem> =
    appTrace(AppTrace.CHAT_FEED_BUILD_ITEMS) {
        if (messages.isEmpty() && pendingFeedMessages.isEmpty() && tabArtifacts.isEmpty()) {
            return@appTrace emptyList()
        }
        pipeline.prepareFrame(messages, syncBudgetOverride = syncBudgetOverride)
        val feedCache = pipeline.feedItemCache
        val items =
            ArrayList<ChatFeedItem>(
                messages.size * 4 + pendingFeedMessages.size + tabArtifacts.size,
            )
        val emittedArtifactIds = if (tabArtifacts.isEmpty()) null else HashSet<String>()
        messages.forEachIndexed { msgIndex, msg ->
            val addMessageGap = msgIndex > 0
            if (msg.role == MessageRole.USER) {
                items.appendCachedUserFeedItem(msg, addMessageGap, feedCache)
            } else {
                if (emittedArtifactIds != null) {
                    msg.artifacts.forEach { emittedArtifactIds.add(it.id) }
                }
                items.appendAssistantFeedItems(
                    tabContext = tabContext,
                    message = msg,
                    addMessageGap = addMessageGap,
                    isLatestMessage = msgIndex == messages.lastIndex,
                    throughput = throughput,
                    pipeline = pipeline,
                )
            }
        }
        if (pendingFeedMessages.isNotEmpty()) {
            appendPendingOutgoingFeedItems(
                items = items,
                messages = messages,
                pendingFeedMessages = pendingFeedMessages,
            )
        }
        appendRemainingTabArtifacts(items, tabArtifacts, emittedArtifactIds)
        items
    }

private fun appendRemainingTabArtifacts(
    items: MutableList<ChatFeedItem>,
    tabArtifacts: List<HtmlArtifact>,
    emittedArtifactIds: MutableSet<String>?,
) {
    if (emittedArtifactIds == null) return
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

private fun appendPendingOutgoingFeedItems(
    items: MutableList<ChatFeedItem>,
    messages: List<ChatMessage>,
    pendingFeedMessages: List<PendingOutgoingMessage>,
) {
    val seenMessageIds = HashSet<String>(messages.size)
    val seenMutationIds = HashSet<String>()
    for (msg in messages) {
        seenMessageIds.add(msg.id)
        msg.clientMutationId?.takeIf { it.isNotBlank() }?.let { seenMutationIds.add(it) }
        for (mergedId in msg.mergedClientMutationIds) {
            if (mergedId.isNotBlank()) seenMutationIds.add(mergedId)
        }
    }
    for (pending in pendingFeedMessages) {
        if (pending.clientMutationId in seenMutationIds) continue
        if (pending.serverMessageId != null && pending.serverMessageId in seenMessageIds) {
            continue
        }
        val optimisticMsg = pending.toOptimisticChatMessage()
        items.add(
            ChatFeedItem.UserMessage(
                key = userMessageFeedKey(optimisticMsg.id, pending.clientMutationId),
                addMessageGap = items.isNotEmpty(),
                message = optimisticMsg,
                messageId = optimisticMsg.id,
                deliveryState = pending.deliveryState,
                clientMutationId = pending.clientMutationId,
                errorMessage = pending.errorMessage,
                isRetryable = pending.isRetryable,
            ),
        )
    }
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
                key = userMessageFeedKey(msg.id, msg.clientMutationId),
                addMessageGap = addMessageGap,
                message = msg,
                messageId = msg.id,
            ),
        )
    feedCache.putUserItems(msg, addMessageGap, built)
    addAllDirect(built)
}

private fun MutableList<ChatFeedItem>.appendAssistantFeedItems(
    tabContext: ChatFeedTabContext,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    throughput: Map<String, String>,
    pipeline: ChatTabFeedPipeline,
) {
    val isStreaming = message.status == MessageStatus.STREAMING
    val rate = if (throughput.isEmpty()) null else message.model?.let { throughput[it] }
    val feedCache = pipeline.feedItemCache
    if (isStreaming) {
        appendStreamingAssistantFeedItems(
            tabContext = tabContext,
            message = message,
            addMessageGap = addMessageGap,
            isLatestMessage = isLatestMessage,
            rate = rate,
            pipeline = pipeline,
            streamingFeed = feedCache.streamingFeedFor(message.id),
        )
        return
    }
    appendStaticAssistantFeedItems(
        tabContext = tabContext,
        message = message,
        addMessageGap = addMessageGap,
        isLatestMessage = isLatestMessage,
        rate = rate,
        pipeline = pipeline,
    )
}

private fun MutableList<ChatFeedItem>.appendStaticAssistantFeedItems(
    tabContext: ChatFeedTabContext,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
    pipeline: ChatTabFeedPipeline,
) {
    val feedCache = pipeline.feedItemCache
    val hasActionableBanner =
        message.deniedActions.isNotEmpty() || !message.signInCommand.isNullOrBlank()
    val canAct = hasActionableBanner && isLatestMessage && tabContext.status != TabStatus.WORKING
    val effectivePermissionMode =
        if (message.deniedActions.isNotEmpty()) {
            message.permissionMode ?: tabContext.permissionMode
        } else {
            null
        }
    val parseVersion =
        if (pipeline.isMessagePreparedComplete(message)) {
            ChatFeedItemCache.SETTLED_PARSE_VERSION
        } else {
            pipeline.commitVersion
        }
    val cached =
        feedCache.getAssistantItems(
            message = message,
            agent = tabContext.agent,
            agentLabel = tabContext.agentLabel,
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
        tabContext = tabContext,
        message = message,
        addMessageGap = addMessageGap,
        isLatestMessage = isLatestMessage,
        rate = rate,
        pipeline = pipeline,
    )
    feedCache.putAssistantItems(
        message = message,
        agent = tabContext.agent,
        agentLabel = tabContext.agentLabel,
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
    tabContext: ChatFeedTabContext,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
    pipeline: ChatTabFeedPipeline,
    streamingFeed: StreamingMessageFeed,
) {
    add(
        streamingFeed.headerFor(
            messageId = message.id,
            addMessageGap = addMessageGap,
            agent = tabContext.agent,
            agentLabel = tabContext.agentLabel,
            rate = rate,
            pinned = message.pinned,
        ),
    )
    val thinking = message.thinking
    if (!thinking.isNullOrBlank()) {
        add(streamingFeed.thinkingFor(message.id, thinking))
    } else {
        streamingFeed.clearThinking()
    }
    val displayBlocks = pipeline.displayBlocksFor(message)
    if (displayBlocks.isNotEmpty()) {
        appendStreamingDisplayBlocks(this, message, displayBlocks, pipeline, streamingFeed)
    } else {
        streamingFeed.clearDisplayBlocks()
        if (thinking.isNullOrBlank() && message.artifacts.isEmpty()) {
            add(streamingFeed.streamingActivityFor(message.id, tabContext.fallbackStatusDetail))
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
        tabContext = tabContext,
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
    pipeline: ChatTabFeedPipeline,
    streamingFeed: StreamingMessageFeed,
) {
    streamingFeed.prepareDisplayBlockSlots(displayBlocks.size)
    displayBlocks.forEachIndexed { blockIndex, block ->
        val isLastBlock = blockIndex == displayBlocks.lastIndex
        when (block) {
            is AssistantDisplayBlock.TextBlock -> {
                val mdBlocks =
                    pipeline.textBlocksFor(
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
    tabContext: ChatFeedTabContext,
    message: ChatMessage,
    addMessageGap: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
    pipeline: ChatTabFeedPipeline,
) {
    add(
        ChatFeedItem.AssistantHeader(
            key = "${message.id}:header",
            addMessageGap = addMessageGap,
            isStreaming = false,
            agent = tabContext.agent,
            agentLabel = tabContext.agentLabel,
            rate = null,
            messageId = message.id,
            pinned = message.pinned,
        ),
    )
    val thinking = message.thinking
    if (!thinking.isNullOrBlank()) {
        add(
            ChatFeedItem.AssistantThinking(
                key = "${message.id}:thinking",
                thinking = thinking,
                isStreaming = false,
                messageId = message.id,
            ),
        )
    }
    val displayBlocks = pipeline.displayBlocksFor(message)
    if (displayBlocks.isNotEmpty()) {
        appendAssistantDisplayBlocks(this, message, displayBlocks, pipeline)
    } else if (
        thinking.isNullOrBlank() && message.artifacts.isEmpty() && isEmptyAssistantResponse(message)
    ) {
        add(
            ChatFeedItem.EmptyAssistantResponse(
                key = "${message.id}:empty",
                messageId = message.id,
            ),
        )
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
        tabContext = tabContext,
        message = message,
        isStreaming = false,
        isLatestMessage = isLatestMessage,
        rate = rate,
    )
}

private fun isEmptyAssistantResponse(message: ChatMessage): Boolean {
    if (message.status != MessageStatus.COMPLETE) return false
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
    tabContext: ChatFeedTabContext,
    message: ChatMessage,
    isStreaming: Boolean,
    isLatestMessage: Boolean,
) {
    val signInCommand = message.signInCommand?.trim()?.takeIf { it.isNotEmpty() }
    if (signInCommand != null) {
        items.add(
            ChatFeedItem.SignInRequired(
                key = "${message.id}:sign_in",
                agentLabel = tabContext.agentLabel,
                command = signInCommand,
                canAct = isLatestMessage && !isStreaming && tabContext.status != TabStatus.WORKING,
                messageId = message.id,
            ),
        )
    } else if (shouldShowAssistantErrorBanner(message)) {
        items.add(
            ChatFeedItem.AssistantError(
                key = "${message.id}:error",
                error = message.error!!,
                messageId = message.id,
            ),
        )
    } else if (message.status == MessageStatus.INTERRUPTED) {
        items.add(
            ChatFeedItem.AssistantInterrupted(
                key = "${message.id}:interrupted",
                messageId = message.id,
            ),
        )
    }
}

private fun appendAssistantStatusAndFooter(
    items: MutableList<ChatFeedItem>,
    tabContext: ChatFeedTabContext,
    message: ChatMessage,
    isStreaming: Boolean,
    isLatestMessage: Boolean,
    rate: String?,
) {
    if (message.deniedActions.isNotEmpty()) {
        val effectivePermissionMode = message.permissionMode ?: tabContext.permissionMode
        val deniedUnderFullAccess = effectivePermissionMode == PermissionMode.FULL_ACCESS
        val canRetryWithFullAccess =
            !deniedUnderFullAccess &&
                isLatestMessage &&
                !isStreaming &&
                tabContext.status != TabStatus.WORKING
        items.add(
            ChatFeedItem.BlockedPermissions(
                key = "${message.id}:denied",
                agent = tabContext.agent,
                deniedActions = message.deniedActions,
                deniedUnderFullAccess = deniedUnderFullAccess,
                canRetryWithFullAccess = canRetryWithFullAccess,
                messageId = message.id,
            ),
        )
    }
    appendAssistantOutcome(items, tabContext, message, isStreaming, isLatestMessage)
    if (!isStreaming) {
        val baseUsageSummary = formatUsage(message.usage)
        val timestampMs = resolveAssistantMessageTimestampMs(message)
        val hasContentOrUsage =
            message.text.isNotBlank() || baseUsageSummary != null || message.exitCode != null
        val hasFooterContent = hasContentOrUsage || timestampMs > 0L
        if (hasFooterContent) {
            val nonEmptyRate = if (hasContentOrUsage) rate?.ifEmpty { null } else null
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
                    timestampMs = timestampMs,
                ),
            )
        }
    }
}

private fun appendAssistantDisplayBlocks(
    items: MutableList<ChatFeedItem>,
    message: ChatMessage,
    displayBlocks: List<AssistantDisplayBlock>,
    pipeline: ChatTabFeedPipeline,
) {
    displayBlocks.forEachIndexed { blockIndex, block ->
        when (block) {
            is AssistantDisplayBlock.TextBlock -> {
                val mdBlocks =
                    pipeline.textBlocksFor(
                        message = message,
                        blockIndex = blockIndex,
                        markdown = block.text,
                        isStreaming = false,
                        maxSyncChars = 0,
                    )
                mdBlocks.forEachIndexed { mdIndex, mdBlock ->
                    appendMdBlockFeedItems(
                        items = items,
                        messageId = message.id,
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

internal fun buildMdBlockFeedItems(
    messageId: String,
    blockKeyPrefix: String,
    mdBlock: MdBlock,
    isFirstInSegment: Boolean,
): List<ChatFeedItem> {
    val out = ArrayList<ChatFeedItem>(4)
    appendMdBlockFeedItems(out, messageId, blockKeyPrefix, mdBlock, isFirstInSegment)
    return out
}

private fun appendMdBlockFeedItems(
    items: MutableList<ChatFeedItem>,
    messageId: String,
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
                        messageId = messageId,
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
            appendMarkdownTableItems(items, messageId, blockKeyPrefix, mdBlock)
        }

        mdBlock is MdBlock.CodeBlock -> {
            appendCodeBlockItems(items, messageId, blockKeyPrefix, mdBlock, isFirstInSegment)
        }

        else -> {
            items.add(
                ChatFeedItem.MarkdownBlock(
                    key = blockKeyPrefix,
                    messageId = messageId,
                    block = mdBlock,
                    isFirstInSegment = isFirstInSegment,
                ),
            )
        }
    }
}

private fun appendMarkdownTableItems(
    items: MutableList<ChatFeedItem>,
    messageId: String,
    blockKeyPrefix: String,
    table: MdBlock.Table,
) {
    val bodyRows = table.rows
    items.add(
        ChatFeedItem.MarkdownTableRow(
            key = "$blockKeyPrefix:tr:0",
            messageId = messageId,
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
                messageId = messageId,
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
    messageId: String,
    blockKeyPrefix: String,
    codeBlock: MdBlock.CodeBlock,
    isFirstInSegment: Boolean,
) {
    val split = splitCodeBlockIntoChunks(codeBlock.code)
    if (split == null) {
        items.add(
            ChatFeedItem.MarkdownBlock(
                key = blockKeyPrefix,
                messageId = messageId,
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
            messageId = messageId,
        ),
    )
    val chunks = split.chunks
    chunks.forEachIndexed { chunkIndex, chunkText ->
        items.add(
            ChatFeedItem.CodeBlockChunk(
                key = "$blockKeyPrefix:code:$chunkIndex",
                messageId = messageId,
                spec =
                    VirtualizedCodeBlockChunkSpec(
                        text = chunkText,
                        longestLine = split.longestLine,
                        blockScrollKey = blockKeyPrefix,
                        isFirstChunk = chunkIndex == 0,
                        isLastChunk = chunkIndex == chunks.lastIndex,
                        language = codeBlock.language,
                    ),
            ),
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
