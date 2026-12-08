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
 * Kept strictly outside [TabStore.messages] so server-authoritative sequenced history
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
    val replyTo: MessageReplyRef? = null,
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
            replyTo = replyTo,
        )

    fun toOptimisticQueuedMessage(): QueuedMessage =
        QueuedMessage(
            id = "pending:$clientMutationId",
            text = text,
            overridePermissionMode = overridePermissionMode,
            createdAt = createdAt,
            attachments = attachments,
            skills = skills,
            replyTo = replyTo,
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

fun reconcilePendingOutgoingForMessage(
    existing: List<PendingOutgoingMessage>,
    message: ChatMessage,
): List<PendingOutgoingMessage> {
    if (existing.isEmpty()) return existing
    val mutId = message.clientMutationId?.takeIf { it.isNotBlank() }
    val mergedMutIds = message.mergedClientMutationIds
    val msgId = message.id
    val hasMatch = existing.any { pending ->
        (mutId != null && pending.clientMutationId == mutId) ||
            (mergedMutIds.isNotEmpty() && pending.clientMutationId in mergedMutIds) ||
            pending.serverMessageId == msgId
    }
    if (!hasMatch) return existing
    return existing.filterNot { pending ->
        (mutId != null && pending.clientMutationId == mutId) ||
            (mergedMutIds.isNotEmpty() && pending.clientMutationId in mergedMutIds) ||
            pending.serverMessageId == msgId
    }
}

fun upsertPendingOutgoingItem(
    existing: List<PendingOutgoingMessage>,
    item: PendingOutgoingMessage,
): List<PendingOutgoingMessage> {
    val idx = existing.indexOfFirst { it.clientMutationId == item.clientMutationId }
    return if (idx >= 0) {
        ArrayList(existing).apply { set(idx, item) }
    } else {
        existing + item
    }
}

fun removePendingOutgoingItem(
    existing: List<PendingOutgoingMessage>,
    clientMutationId: String,
): List<PendingOutgoingMessage> {
    if (existing.none { it.clientMutationId == clientMutationId }) return existing
    return existing.filterNot { it.clientMutationId == clientMutationId }
}

fun markPendingOutgoingConfirmedOrRemove(
    existing: List<PendingOutgoingMessage>,
    serverMessages: List<ChatMessage>,
    serverQueued: List<QueuedMessage>,
    clientMutationId: String,
    serverMessageId: String? = null,
): List<PendingOutgoingMessage> {
    val idx = existing.indexOfFirst { it.clientMutationId == clientMutationId }
    if (idx < 0) return existing
    val alreadyInServer =
        serverMessages.any {
            it.clientMutationId == clientMutationId ||
                clientMutationId in it.mergedClientMutationIds ||
                (serverMessageId != null && it.id == serverMessageId)
        } || serverQueued.any { it.clientMutationId == clientMutationId }
    if (alreadyInServer) {
        return removePendingOutgoingItem(existing, clientMutationId)
    }
    val updated =
        existing[idx].copy(
            deliveryState = OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC,
            serverMessageId = serverMessageId ?: existing[idx].serverMessageId,
            errorMessage = null,
        )
    return ArrayList(existing).apply { set(idx, updated) }
}

fun markPendingOutgoingItemFailed(
    existing: List<PendingOutgoingMessage>,
    clientMutationId: String,
    errorMessage: String,
    isRetryable: Boolean,
): List<PendingOutgoingMessage> {
    val idx = existing.indexOfFirst { it.clientMutationId == clientMutationId }
    if (idx < 0) return existing
    val cur = existing[idx]
    if (cur.deliveryState == OutgoingDeliveryState.CONFIRMED_AWAITING_SYNC) return existing
    val updated =
        cur.copy(
            deliveryState = OutgoingDeliveryState.FAILED,
            errorMessage = errorMessage,
            isRetryable = isRetryable,
        )
    return ArrayList(existing).apply { set(idx, updated) }
}
