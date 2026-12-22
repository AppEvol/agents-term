package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.MessageAttachment
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageSkill
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.SendMessageResponse
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.WorkspaceStore
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.data.markPendingOutgoingItemFailed
import com.appevol.agentsterm.data.removePendingOutgoingItem
import com.appevol.agentsterm.data.upsertPendingOutgoingItem
import java.util.UUID

/**
 * Coordinates optimistic outgoing prompts (`sendMessage`, `interruptTab`, explicit user `retry`,
 * and `dismiss`). Failed prompts never auto-retry on reconnect or `tab_sync`; they wait for an
 * explicit user [retry] or reconcile automatically if the server confirms the `clientMutationId`.
 */
class OutgoingPromptController
internal constructor(
    private val api: AgentsTermApiClient,
    private val debugRecorder: DebugRecorder?,
    private val clockMs: () -> Long,
    private val store: WorkspaceStore,
    private val showBanner: (String) -> Unit,
    private val onOperationalError: ((String) -> Unit)?,
) {
    suspend fun sendMessage(
        tabId: String,
        text: String,
        overridePermissionMode: PermissionMode? = null,
        attachmentIds: List<String> = emptyList(),
        skills: List<MessageSkillInput> = emptyList(),
        attachments: List<MessageAttachment> = emptyList(),
        clientMutationId: String? = null,
        replyTo: MessageReplyRef? = null,
    ): Result<Unit> {
        val chrome = store.chromeState.value
        val resolvedAttachments = resolveAttachments(attachments, attachmentIds)
        val mutationId = normalizeOrCreateMutationId(clientMutationId)
        val existingPending = findPending(tabId, mutationId)
        val effectiveReplyTo = replyTo ?: existingPending?.replyTo
        val target =
            existingPending?.target
                ?: if (chrome.tabs.firstOrNull { it.id == tabId }?.status == TabStatus.WORKING) {
                    OutgoingTarget.QUEUE
                } else {
                    OutgoingTarget.MESSAGE
                }
        val pendingItem =
            PendingOutgoingMessage(
                clientMutationId = mutationId,
                tabId = tabId,
                text = text,
                overridePermissionMode = overridePermissionMode,
                attachments = resolvedAttachments,
                skills = skills.map { MessageSkill(id = it.id, name = it.name) },
                skillInputs = skills,
                replyTo = effectiveReplyTo,
                createdAt = existingPending?.createdAt ?: clockMs(),
                target = target,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        store.updateTabPendingOutgoing(tabId, createIfMissing = true) {
            upsertPendingOutgoingItem(it, pendingItem)
        }
        debugRecorder?.record(
            "ui",
            "send_message",
            "Sending message to tab=$tabId len=${text.length} mut=$mutationId overrideMode=${overridePermissionMode?.wireValue ?: "none"} skills=${skills.size} replyTo=${effectiveReplyTo?.messageId ?: "none"}",
            payload = sendMessageDebugPayload(chrome, tabId, text),
        )
        return runCatchingCancellable {
            val resp =
                api.sendMessage(
                    config = chrome.config,
                    tabId = tabId,
                    text = text,
                    overridePermissionMode = overridePermissionMode,
                    attachmentIds = resolvedAttachments.map { it.id },
                    skills = skills,
                    clientMutationId = mutationId,
                    replyToMessageId = effectiveReplyTo?.messageId,
                )
            applySendMessageResponse(store, tabId, mutationId, resp)
            Unit
        }
            .onFailure { err ->
                recordFailure(tabId, mutationId, err, fallbackMessage = "Failed to send message")
            }
    }

    suspend fun interruptTab(
        tabId: String,
        processQueue: Boolean,
        text: String?,
        overridePermissionMode: PermissionMode?,
        attachmentIds: List<String>,
        skills: List<MessageSkillInput>,
        attachments: List<MessageAttachment>,
        clientMutationId: String?,
        replyTo: MessageReplyRef? = null,
    ) {
        val chrome = store.chromeState.value
        val resolvedAttachments = resolveAttachments(attachments, attachmentIds)
        val trimmedText = text?.trim().orEmpty()
        val hasPrompt = trimmedText.isNotEmpty() || resolvedAttachments.isNotEmpty()
        val mutationId = if (hasPrompt) normalizeOrCreateMutationId(clientMutationId) else null
        val effectiveReplyTo =
            if (hasPrompt) replyTo ?: mutationId?.let { findPending(tabId, it)?.replyTo } else null
        if (mutationId != null) {
            upsertPendingInterrupt(
                tabId = tabId,
                mutationId = mutationId,
                trimmedText = trimmedText,
                overridePermissionMode = overridePermissionMode,
                resolvedAttachments = resolvedAttachments,
                skills = skills,
                processQueue = processQueue,
                replyTo = effectiveReplyTo,
            )
        }
        debugRecorder?.record(
            "ui",
            "interrupt_tab",
            "Interrupting tab=$tabId processQueue=$processQueue hasText=${trimmedText.isNotEmpty()} mut=${mutationId ?: "none"} skills=${skills.size} replyTo=${effectiveReplyTo?.messageId ?: "none"}",
        )
        runCatchingCancellable {
            val updated =
                api.interruptTab(
                    config = chrome.config,
                    tabId = tabId,
                    processQueue = processQueue,
                    text = trimmedText.takeIf { it.isNotEmpty() },
                    overridePermissionMode = overridePermissionMode,
                    attachmentIds = resolvedAttachments.map { it.id },
                    skills = skills,
                    clientMutationId = mutationId,
                    replyToMessageId = effectiveReplyTo?.messageId,
                )
            if (updated != null) {
                // Interrupt with prompt targets the queue tray; once the daemon accepts it,
                // the prompt is either already in updated.queuedMessages (processQueue=false)
                // or drained into a turn (processQueue=true), so clear the pending queue row.
                store.applyTabReplaced(updated, clearPendingMutationId = mutationId)
            } else if (mutationId != null) {
                store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, mutationId) }
            }
        }
            .onFailure { err ->
                if (mutationId != null) {
                    recordFailure(tabId, mutationId, err, fallbackMessage = "Failed to interrupt")
                } else {
                    showBanner(err.message ?: "Failed to interrupt")
                }
            }
    }

    suspend fun retry(tabId: String, clientMutationId: String) {
        val pending = findPending(tabId, clientMutationId) ?: return
        if (pending.deliveryState != OutgoingDeliveryState.FAILED) return
        if (pending.isInterruptWithPrompt) {
            interruptTab(
                tabId = pending.tabId,
                processQueue = pending.processQueue,
                text = pending.text.takeIf { it.isNotBlank() },
                overridePermissionMode = pending.overridePermissionMode,
                attachmentIds = emptyList(),
                skills = pending.skillInputs,
                attachments = pending.attachments,
                clientMutationId = pending.clientMutationId,
                replyTo = pending.replyTo,
            )
        } else {
            sendMessage(
                tabId = pending.tabId,
                text = pending.text,
                overridePermissionMode = pending.overridePermissionMode,
                attachmentIds = emptyList(),
                skills = pending.skillInputs,
                attachments = pending.attachments,
                clientMutationId = pending.clientMutationId,
                replyTo = pending.replyTo,
            )
        }
    }

    fun dismiss(tabId: String, clientMutationId: String) {
        store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, clientMutationId) }
    }

    private fun upsertPendingInterrupt(
        tabId: String,
        mutationId: String,
        trimmedText: String,
        overridePermissionMode: PermissionMode?,
        resolvedAttachments: List<MessageAttachment>,
        skills: List<MessageSkillInput>,
        processQueue: Boolean,
        replyTo: MessageReplyRef? = null,
    ) {
        val existingPending = findPending(tabId, mutationId)
        val pendingItem =
            PendingOutgoingMessage(
                clientMutationId = mutationId,
                tabId = tabId,
                text = trimmedText,
                overridePermissionMode = overridePermissionMode,
                attachments = resolvedAttachments,
                skills = skills.map { MessageSkill(id = it.id, name = it.name) },
                skillInputs = skills,
                replyTo = replyTo ?: existingPending?.replyTo,
                createdAt = existingPending?.createdAt ?: clockMs(),
                target = OutgoingTarget.QUEUE,
                isInterruptWithPrompt = true,
                processQueue = processQueue,
                deliveryState = OutgoingDeliveryState.SENDING,
            )
        store.updateTabPendingOutgoing(tabId, createIfMissing = true) {
            upsertPendingOutgoingItem(it, pendingItem)
        }
    }

    private fun recordFailure(
        tabId: String,
        mutationId: String,
        err: Throwable,
        fallbackMessage: String,
    ) {
        val message = err.message ?: fallbackMessage
        val retryable = isRetryableSendError(err)
        debugRecorder?.record(
            "error",
            "send_message_failed",
            "Prompt send failed tab=$tabId mut=$mutationId retryable=$retryable: $message",
        )
        val marked =
            store.updateTabPendingOutgoing(tabId) {
                markPendingOutgoingItemFailed(it, mutationId, message, retryable)
            }
        if (marked) {
            onOperationalError?.invoke(message)
        }
    }

    private fun resolveAttachments(
        attachments: List<MessageAttachment>,
        attachmentIds: List<String>,
    ): List<MessageAttachment> =
        if (attachments.isNotEmpty()) attachments
        else attachmentIds.map { MessageAttachment(id = it) }

    private fun normalizeOrCreateMutationId(clientMutationId: String?): String =
        clientMutationId?.trim()?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()

    private fun findPending(tabId: String, mutationId: String): PendingOutgoingMessage? =
        store.tabPendingOutgoing(tabId).firstOrNull { it.clientMutationId == mutationId }
}

private fun applySendMessageResponse(
    store: WorkspaceStore,
    tabId: String,
    mutationId: String,
    resp: SendMessageResponse,
) {
    resp.tab?.let { store.applyTabReplaced(it) }
    val userMessage = resp.userMessage
    when {
        userMessage != null ->
            store.confirmPendingOutgoing(
                tabId = tabId,
                clientMutationId = mutationId,
                serverMessageId = userMessage.id,
            )
        resp.queued == true && resp.queuedMessage != null ->
            store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, mutationId) }
        resp.queued == false ->
            store.updateTabPendingOutgoing(tabId) { removePendingOutgoingItem(it, mutationId) }
        else -> Unit
    }
}

private const val HTTP_REQUEST_TIMEOUT = 408
private const val HTTP_CONFLICT = 409
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_SERVER_ERROR_MIN = 500

private fun isRetryableSendError(err: Throwable): Boolean {
    if (err !is HttpStatusException) return true
    return err.statusCode >= HTTP_SERVER_ERROR_MIN ||
        err.statusCode == HTTP_REQUEST_TIMEOUT ||
        err.statusCode == HTTP_CONFLICT ||
        err.statusCode == HTTP_TOO_MANY_REQUESTS
}

/**
 * Omits raw user input for shell tabs (and unknown tabs, failing closed) so shell commands and
 * inline secrets are never written into the debug event buffer.
 */
internal fun sendMessageDebugPayload(
    chrome: WorkspaceChromeState,
    tabId: String,
    text: String,
): String? {
    val tab = chrome.tabs.firstOrNull { it.id == tabId }
    return if (tab == null || tab.agent.isShell) null else text.take(500)
}
