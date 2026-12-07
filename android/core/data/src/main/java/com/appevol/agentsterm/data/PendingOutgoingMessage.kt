package com.appevol.agentsterm.data

enum class OutgoingDeliveryState {
    SENDING,
    CONFIRMED_AWAITING_SYNC,
    FAILED,
}

enum class OutgoingTarget {
    MESSAGE,
    QUEUE,
}

/**
 * Local optimistic record for an in-flight or failed prompt send / interrupt-with-prompt.
 *
 * Kept strictly outside [WorkspaceState.messagesByTab] so server-authoritative sequenced history
 * (`TabMessageSyncTracker`, `?before=` pagination, `PendingDeltaBuffer`) stays unpolluted.
 */
data class PendingOutgoingMessage(
    val clientMutationId: String,
    val tabId: String,
    val text: String,
    val overridePermissionMode: PermissionMode? = null,
    val attachments: List<MessageAttachment> = emptyList(),
    val skills: List<MessageSkill> = emptyList(),
    val skillInputs: List<MessageSkillInput> = emptyList(),
    val createdAt: Long = 0L,
    val target: OutgoingTarget = OutgoingTarget.MESSAGE,
    val isInterruptWithPrompt: Boolean = false,
    val processQueue: Boolean = false,
    val deliveryState: OutgoingDeliveryState = OutgoingDeliveryState.SENDING,
    val serverMessageId: String? = null,
    val errorMessage: String? = null,
    val isRetryable: Boolean = true,
) {
    fun toOptimisticChatMessage(): ChatMessage =
        ChatMessage(
            id = serverMessageId ?: "pending:$clientMutationId",
            tabId = tabId,
            role = MessageRole.USER,
            text = text,
            permissionMode = overridePermissionMode,
            status =
                when (deliveryState) {
                    OutgoingDeliveryState.SENDING,
                    OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC -> MessageStatus.COMPLETE
                    OutgoingDeliveryState.FAILED -> MessageStatus.ERROR
                },
            error = errorMessage,
            createdAt = createdAt,
            updatedAt = createdAt,
            attachments = attachments,
            skills = skills,
            clientMutationId = clientMutationId,
        )

    fun toOptimisticQueuedMessage(): QueuedMessage =
        QueuedMessage(
            id = "pending:$clientMutationId",
            text = text,
            overridePermissionMode = overridePermissionMode,
            createdAt = createdAt,
            attachments = attachments,
            skills = skills,
            clientMutationId = clientMutationId,
        )
}

private fun collectConfirmedMutationIds(
    serverMessages: List<ChatMessage>,
    serverQueued: List<QueuedMessage>,
): Set<String> {
    val confirmed = HashSet<String>(serverQueued.size + 4)
    for (q in serverQueued) {
        q.clientMutationId?.takeIf { it.isNotBlank() }?.let(confirmed::add)
    }
    for (msg in serverMessages) {
        msg.clientMutationId?.takeIf { it.isNotBlank() }?.let(confirmed::add)
        for (mergedId in msg.mergedClientMutationIds) {
            if (mergedId.isNotBlank()) confirmed.add(mergedId)
        }
    }
    return confirmed
}

fun reconcilePendingOutgoingForTab(
    pending: List<PendingOutgoingMessage>,
    serverMessages: List<ChatMessage>,
    serverQueued: List<QueuedMessage>,
): List<PendingOutgoingMessage> {
    if (pending.isEmpty()) return pending
    val confirmedMutationIds = collectConfirmedMutationIds(serverMessages, serverQueued)
    val confirmedMessageIds =
        if (pending.any { it.serverMessageId != null }) {
            serverMessages.mapTo(HashSet(serverMessages.size)) { it.id }
        } else {
            null
        }
    var changed = false
    val remaining = ArrayList<PendingOutgoingMessage>(pending.size)
    for (item in pending) {
        val matched =
            item.clientMutationId in confirmedMutationIds ||
                (item.serverMessageId != null &&
                    confirmedMessageIds != null &&
                    item.serverMessageId in confirmedMessageIds)
        if (matched) {
            changed = true
        } else {
            remaining.add(item)
        }
    }
    return if (changed) remaining else pending
}

fun reconcilePendingOutgoingMap(
    pendingByTab: Map<String, List<PendingOutgoingMessage>>,
    tabId: String,
    serverMessages: List<ChatMessage>,
    serverQueued: List<QueuedMessage>,
): Map<String, List<PendingOutgoingMessage>> {
    val existing = pendingByTab[tabId] ?: return pendingByTab
    val next = reconcilePendingOutgoingForTab(existing, serverMessages, serverQueued)
    if (next === existing) return pendingByTab
    return if (next.isEmpty()) pendingByTab - tabId else pendingByTab + (tabId to next)
}

fun reconcilePendingOutgoingOnMessage(
    pendingByTab: Map<String, List<PendingOutgoingMessage>>,
    tabId: String,
    message: ChatMessage,
): Map<String, List<PendingOutgoingMessage>> {
    val existing = pendingByTab[tabId] ?: return pendingByTab
    val mutId = message.clientMutationId?.takeIf { it.isNotBlank() }
    val mergedMutIds = message.mergedClientMutationIds
    val msgId = message.id
    val hasMatch = existing.any { pending ->
        (mutId != null && pending.clientMutationId == mutId) ||
            (mergedMutIds.isNotEmpty() && pending.clientMutationId in mergedMutIds) ||
            pending.serverMessageId == msgId
    }
    if (!hasMatch) return pendingByTab
    val remaining = existing.filterNot { pending ->
        (mutId != null && pending.clientMutationId == mutId) ||
            (mergedMutIds.isNotEmpty() && pending.clientMutationId in mergedMutIds) ||
            pending.serverMessageId == msgId
    }
    return if (remaining.isEmpty()) pendingByTab - tabId else pendingByTab + (tabId to remaining)
}

fun reconcilePendingOutgoingOnSnapshot(
    pendingByTab: Map<String, List<PendingOutgoingMessage>>,
    incomingTabs: List<TabRecord>,
    messagesByTab: Map<String, List<ChatMessage>>,
): Map<String, List<PendingOutgoingMessage>> {
    if (pendingByTab.isEmpty()) return pendingByTab
    val incomingById = incomingTabs.associateBy { it.id }
    var changed = false
    val result = LinkedHashMap<String, List<PendingOutgoingMessage>>(pendingByTab.size)
    for ((tabId, list) in pendingByTab) {
        val tab = incomingById[tabId]
        if (tab == null) {
            changed = true
            continue
        }
        val next =
            reconcilePendingOutgoingForTab(
                pending = list,
                serverMessages = messagesByTab[tabId].orEmpty(),
                serverQueued = tab.queuedMessages,
            )
        if (next !== list) changed = true
        if (next.isNotEmpty()) {
            result[tabId] = next
        }
    }
    return if (changed) result else pendingByTab
}

fun upsertPendingOutgoing(
    state: WorkspaceState,
    item: PendingOutgoingMessage,
): WorkspaceState {
    val existing = state.pendingOutgoingByTab[item.tabId].orEmpty()
    val idx = existing.indexOfFirst { it.clientMutationId == item.clientMutationId }
    val nextList =
        if (idx >= 0) {
            ArrayList(existing).apply { set(idx, item) }
        } else {
            existing + item
        }
    return state.copy(pendingOutgoingByTab = state.pendingOutgoingByTab + (item.tabId to nextList))
}

fun removePendingOutgoing(
    state: WorkspaceState,
    tabId: String,
    clientMutationId: String,
): WorkspaceState {
    val existing = state.pendingOutgoingByTab[tabId] ?: return state
    if (existing.none { it.clientMutationId == clientMutationId }) return state
    val nextList = existing.filterNot { it.clientMutationId == clientMutationId }
    val nextMap =
        if (nextList.isEmpty()) state.pendingOutgoingByTab - tabId
        else state.pendingOutgoingByTab + (tabId to nextList)
    return state.copy(pendingOutgoingByTab = nextMap)
}

fun markPendingOutgoingConfirmedOrReconcile(
    state: WorkspaceState,
    tabId: String,
    clientMutationId: String,
    serverMessageId: String? = null,
): WorkspaceState {
    val existing = state.pendingOutgoingByTab[tabId] ?: return state
    val idx = existing.indexOfFirst { it.clientMutationId == clientMutationId }
    if (idx < 0) return state
    val serverMsgs = state.messagesByTab[tabId].orEmpty()
    val serverQueued = state.tabs.firstOrNull { it.id == tabId }?.queuedMessages.orEmpty()
    val alreadyInServer =
        serverMsgs.any {
            it.clientMutationId == clientMutationId ||
                clientMutationId in it.mergedClientMutationIds ||
                (serverMessageId != null && it.id == serverMessageId)
        } || serverQueued.any { it.clientMutationId == clientMutationId }
    if (alreadyInServer) {
        return removePendingOutgoing(state, tabId, clientMutationId)
    }
    val updated =
        existing[idx].copy(
            deliveryState = OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC,
            serverMessageId = serverMessageId ?: existing[idx].serverMessageId,
            errorMessage = null,
        )
    val nextList = ArrayList(existing).apply { set(idx, updated) }
    return state.copy(pendingOutgoingByTab = state.pendingOutgoingByTab + (tabId to nextList))
}

fun markPendingOutgoingFailed(
    state: WorkspaceState,
    tabId: String,
    clientMutationId: String,
    errorMessage: String,
    isRetryable: Boolean,
): WorkspaceState {
    val existing = state.pendingOutgoingByTab[tabId] ?: return state
    val idx = existing.indexOfFirst { it.clientMutationId == clientMutationId }
    if (idx < 0) return state
    val cur = existing[idx]
    if (cur.deliveryState == OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC) return state
    val updated =
        cur.copy(
            deliveryState = OutgoingDeliveryState.FAILED,
            errorMessage = errorMessage,
            isRetryable = isRetryable,
        )
    val nextList = ArrayList(existing).apply { set(idx, updated) }
    return state.copy(pendingOutgoingByTab = state.pendingOutgoingByTab + (tabId to nextList))
}
