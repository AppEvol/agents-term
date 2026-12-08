package com.appevol.agentsterm.data

const val MESSAGE_PREVIEW_MAX_CHARS = 240

private val COLLAPSE_WHITESPACE_RE = Regex("\\s+")

private val PINNED_MESSAGE_COMPARATOR: Comparator<PinnedMessageSummary> =
    compareByDescending<PinnedMessageSummary> { it.pinnedAt }
        .thenByDescending { it.createdAt }
        .thenByDescending { it.id }

/**
 * False for optimistic local messages (`pending:<clientMutationId>`) that have not yet been
 * persisted by the daemon and therefore cannot be replied to or pinned server-side.
 */
val ChatMessage.isCommitted: Boolean
    get() = id.isNotBlank() && !id.startsWith("pending:")

fun truncateMessagePreview(raw: String, maxChars: Int = MESSAGE_PREVIEW_MAX_CHARS): String {
    val collapsed = COLLAPSE_WHITESPACE_RE.replace(raw.trim(), " ")
    if (collapsed.isEmpty() || maxChars <= 0) return ""
    if (collapsed.length <= maxChars) return collapsed
    if (maxChars == 1) return "…"
    return collapsed.take(maxChars - 1).trimEnd() + "…"
}

/**
 * Single-line bounded summary of [ChatMessage], mirroring the daemon's `message_preview_text`
 * fallback chain (`text` -> attachments -> artifacts -> error -> tool calls).
 */
fun ChatMessage.previewText(maxChars: Int = MESSAGE_PREVIEW_MAX_CHARS): String {
    if (text.isNotBlank()) {
        return truncateMessagePreview(text, maxChars)
    }
    if (attachments.isNotEmpty()) {
        return truncateMessagePreview("[${formatAttachmentCount(attachments.size)}]", maxChars)
    }
    if (artifacts.isNotEmpty()) {
        val title = artifacts.first().title.trim().ifEmpty { "HTML preview" }
        return truncateMessagePreview("Artifact: $title", maxChars)
    }
    if (!error.isNullOrBlank()) {
        return truncateMessagePreview(error, maxChars)
    }
    if (toolCalls.isNotEmpty()) {
        return truncateMessagePreview(formatToolRunSummary(toolCalls), maxChars)
    }
    return ""
}

/**
 * Full copyable/forwardable body of a message. Prefers the raw text (preserving newlines and
 * markdown), falling back to error, thinking, or a concise metadata preview.
 */
fun ChatMessage.copyableText(): String =
    when {
        text.isNotBlank() -> text
        !error.isNullOrBlank() -> error
        !thinking.isNullOrBlank() -> thinking
        else -> previewText()
    }

fun ChatMessage.toReplyRef(): MessageReplyRef =
    MessageReplyRef(
        messageId = id,
        role = role,
        preview = previewText(),
    )

fun ChatMessage.toPinnedSummary(): PinnedMessageSummary =
    PinnedMessageSummary(
        id = id,
        role = role,
        preview = previewText(),
        createdAt = createdAt,
        pinnedAt = pinnedAt ?: updatedAt,
    )

/**
 * Formats one or more selected messages for clipboard copy or forwarding to another tab/app. Single
 * messages keep their verbatim body; multi-message selections include sender headers so the
 * conversation structure stays readable.
 */
fun formatMessagesForForward(
    messages: List<ChatMessage>,
    agentLabel: String = "Assistant",
): String {
    val nonEmpty = messages.mapNotNull { msg ->
        val body = msg.copyableText().trim()
        if (body.isEmpty()) null else msg to body
    }
    if (nonEmpty.isEmpty()) return ""
    if (nonEmpty.size == 1) return nonEmpty[0].second
    val assistantName = agentLabel.trim().ifEmpty { "Assistant" }
    return nonEmpty.joinToString("\n\n") { (msg, body) ->
        val sender = if (msg.role == MessageRole.USER) "You" else assistantName
        "$sender:\n$body"
    }
}

/** Appends [forwarded] into an existing composer draft without overwriting unsent text. */
fun appendDraftText(existing: String, forwarded: String): String {
    val clean = forwarded.trim()
    if (clean.isEmpty()) return existing
    if (existing.isBlank()) return clean
    return existing.trimEnd() + "\n\n" + clean
}

fun sortPinnedMessages(items: List<PinnedMessageSummary>): List<PinnedMessageSummary> {
    if (items.size <= 1) return items
    return items.sortedWith(PINNED_MESSAGE_COMPARATOR)
}

fun derivePinnedMessages(messages: List<ChatMessage>): List<PinnedMessageSummary> {
    if (messages.none { it.pinned }) return emptyList()
    return sortPinnedMessages(messages.filter { it.pinned }.map { it.toPinnedSummary() })
}

/**
 * Resolves the authoritative tab-level pinned summary list from a sync/page response. Uses the
 * server's full tab-level list when present (so pinned messages on unloaded older pages stay
 * visible), falling back to deriving from loaded messages when omitted.
 */
fun resolveTabPinnedMessages(
    serverPinned: List<PinnedMessageSummary>,
    loadedMessages: List<ChatMessage>,
): List<PinnedMessageSummary> =
    if (serverPinned.isNotEmpty()) {
        sortPinnedMessages(serverPinned)
    } else {
        derivePinnedMessages(loadedMessages)
    }

/**
 * Incrementally updates a tab's pinned summary list after a single [ChatMessage] update (live WS
 * `message_updated` or `PATCH /api/tabs/:id/messages/:message` response). Returns [existing] by
 * reference when nothing changed so Compose/StateFlow skips unnecessary work.
 */
fun reconcilePinnedMessages(
    existing: List<PinnedMessageSummary>,
    updated: ChatMessage,
): List<PinnedMessageSummary> {
    val existingIdx = existing.indexOfFirst { it.id == updated.id }
    if (!updated.pinned) {
        if (existingIdx < 0) return existing
        return existing.filterNot { it.id == updated.id }
    }
    val summary = updated.toPinnedSummary()
    if (existingIdx >= 0 && existing[existingIdx] == summary) {
        return existing
    }
    val next = ArrayList<PinnedMessageSummary>(existing.size + if (existingIdx < 0) 1 else 0)
    for (i in existing.indices) {
        if (i != existingIdx) next.add(existing[i])
    }
    next.add(summary)
    return sortPinnedMessages(next)
}
