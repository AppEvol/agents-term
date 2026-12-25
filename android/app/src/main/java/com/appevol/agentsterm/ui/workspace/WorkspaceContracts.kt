package com.appevol.agentsterm.ui.workspace

import android.content.Context
import android.view.View
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import com.appevol.agentsterm.connect.SshProfile
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.appendDraftText
import com.appevol.agentsterm.sync.ToolCallDetailKey
import com.appevol.agentsterm.sync.ToolCallDetailState
import com.appevol.agentsterm.terminal.PtyTabSession
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import com.appevol.agentsterm.ui.chat.ActiveChatFeedState
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.desktop.DesktopUiSource
import com.appevol.agentsterm.updates.AppUpdateUiState
import com.appevol.agentsterm.updates.DaemonUpdateUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Bundles the active tab's focused [StateFlow] slices so [WorkspaceScaffold] does not accept dual
 * live-flow + static-list parameters.
 *
 * Always default to [Empty] (never construct `TabContentSource()` inline as a default parameter) so
 * Compose skipping stays stable across recompositions.
 */
@Immutable
internal data class TabContentSource(
    val messages: StateFlow<List<ChatMessage>> = EMPTY_MESSAGES,
    val pendingOutgoing: StateFlow<List<PendingOutgoingMessage>> = EMPTY_PENDING_OUTGOING,
    val artifacts: StateFlow<List<HtmlArtifact>> = EMPTY_ARTIFACTS,
    val pinnedMessages: StateFlow<List<PinnedMessageSummary>> = EMPTY_PINNED_MESSAGES,
    val replyTargetsByTab: StateFlow<Map<String, MessageReplyRef>> = EMPTY_REPLY_TARGETS,
    val statusDetail: StateFlow<String?> = EMPTY_STATUS_DETAIL,
    val history: StateFlow<TabHistoryUiState> = EMPTY_HISTORY,
    val toolCallDetails: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> =
        EMPTY_TOOL_CALL_DETAILS,
    val activeChatFeed: StateFlow<ActiveChatFeedState>? = null,
) {
    /**
     * Non-null when [statusDetail] represents a live or explicitly supplied status-detail source;
     * null for [Empty] / default [static] so UI leaves fall back to `tab.statusDetail`.
     */
    internal val liveStatusDetailFlow: StateFlow<String?>?
        get() = statusDetail.takeUnless { it === EMPTY_STATUS_DETAIL }

    companion object {
        private val EMPTY_MESSAGES: StateFlow<List<ChatMessage>> = MutableStateFlow(emptyList())
        private val EMPTY_PENDING_OUTGOING: StateFlow<List<PendingOutgoingMessage>> =
            MutableStateFlow(emptyList())
        private val EMPTY_ARTIFACTS: StateFlow<List<HtmlArtifact>> = MutableStateFlow(emptyList())
        private val EMPTY_PINNED_MESSAGES: StateFlow<List<PinnedMessageSummary>> =
            MutableStateFlow(emptyList())
        private val EMPTY_REPLY_TARGETS: StateFlow<Map<String, MessageReplyRef>> =
            MutableStateFlow(emptyMap())
        private val EMPTY_STATUS_DETAIL: StateFlow<String?> = MutableStateFlow(null)
        private val EMPTY_HISTORY: StateFlow<TabHistoryUiState> =
            MutableStateFlow(TabHistoryUiState())
        private val EMPTY_TOOL_CALL_DETAILS:
            StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> =
            MutableStateFlow(emptyMap())

        val Empty: TabContentSource = TabContentSource()

        fun static(
            messages: List<ChatMessage> = emptyList(),
            pendingOutgoing: List<PendingOutgoingMessage> = emptyList(),
            artifacts: List<HtmlArtifact> = emptyList(),
            pinnedMessages: List<PinnedMessageSummary> = emptyList(),
            replyTargetsByTab: Map<String, MessageReplyRef> = emptyMap(),
            statusDetail: String? = null,
            history: TabHistoryUiState = TabHistoryUiState(),
            toolCallDetails: Map<ToolCallDetailKey, ToolCallDetailState> = emptyMap(),
        ): TabContentSource =
            TabContentSource(
                messages = if (messages.isEmpty()) EMPTY_MESSAGES else MutableStateFlow(messages),
                pendingOutgoing =
                    if (pendingOutgoing.isEmpty()) EMPTY_PENDING_OUTGOING
                    else MutableStateFlow(pendingOutgoing),
                artifacts =
                    if (artifacts.isEmpty()) EMPTY_ARTIFACTS else MutableStateFlow(artifacts),
                pinnedMessages =
                    if (pinnedMessages.isEmpty()) EMPTY_PINNED_MESSAGES
                    else MutableStateFlow(pinnedMessages),
                replyTargetsByTab =
                    if (replyTargetsByTab.isEmpty()) EMPTY_REPLY_TARGETS
                    else MutableStateFlow(replyTargetsByTab),
                statusDetail =
                    if (statusDetail == null) EMPTY_STATUS_DETAIL
                    else MutableStateFlow(statusDetail),
                history =
                    if (history == TabHistoryUiState()) EMPTY_HISTORY
                    else MutableStateFlow(history),
                toolCallDetails =
                    if (toolCallDetails.isEmpty()) EMPTY_TOOL_CALL_DETAILS
                    else MutableStateFlow(toolCallDetails),
            )
    }
}

@Immutable
internal data class WorkspaceChromeUiState(
    val debugSharingEnabled: Boolean = false,
    val showOverflowMenu: Boolean = false,
    val showTaskSummary: Boolean = false,
    val showTaskSummaryWhenEmpty: Boolean = false,
    val searchOpenForActiveTab: Boolean = false,
    val searchFocusNonce: Int = 0,
    val appUpdateState: AppUpdateUiState = AppUpdateUiState(),
    val sshProfile: SshProfile = SshProfile(),
    val daemonUpdateUiState: DaemonUpdateUiState = DaemonUpdateUiState(),
    val interruptedTabsUiState: InterruptedTabsUiState = InterruptedTabsUiState(),
    val ptyPalette: TerminalThemePalette? = null,
    val isNotesSelected: Boolean = false,
    val notesBadgeCount: Int = 0,
    val notes: List<ReminderNote> = emptyList(),
)

internal fun dismissSoftKeyboard(
    focusManager: FocusManager,
    keyboardController: SoftwareKeyboardController?,
    view: View,
) {
    focusManager.clearFocus(force = true)
    keyboardController?.hide()
    val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(view.windowToken, 0)
}

@Immutable
internal data class WorkspaceActions(
    val onToggleOverflow: (Boolean) -> Unit = {},
    val onOpenAppUpdate: () -> Unit = {},
    val onOpenDrawer: () -> Unit = {},
    val onNewTab: () -> Unit = {},
    val onQuickDebugDump: () -> Unit = {},
    val onSelectTab: (String) -> Unit = {},
    val onOpenTabOptions: (String) -> Unit = {},
    val onFindInTab: (String) -> Unit = {},
    val onDismissSearch: () -> Unit = {},
    val onToggleTaskSummary: () -> Unit = {},
    val onDismissTaskSummary: () -> Unit = {},
    val onRenameTab: (String) -> Unit = {},
    val onChangeFolder: (String) -> Unit = {},
    val onChangePermission: (String) -> Unit = {},
    val onChangeModel: () -> Unit = {},
    val onTogglePinTab: (TabRecord, Boolean) -> Unit = { _, _ -> },
    val onToggleTaskDone: (TabRecord, Boolean) -> Unit = { _, _ -> },
    val onDeleteTab: (String) -> Unit = {},
    val onConfirmDeleteTab: (String) -> Unit = {},
    val onCloseFinishedTabs: () -> Unit = {},
    val onOpenRecentlyClosed: () -> Unit = {},
    val onReviveClosedTab: (String) -> Unit = {},
    val onOpenDesktop: () -> Unit = {},
    val onOpenSettings: () -> Unit = {},
    val onOpenVmSwitcher: () -> Unit = {},
    val onPrefetchHostHealthDetails: () -> Unit = {},
    val onOpenHostHealthDetails: () -> Unit = {},
    val onUpdateDaemon: (() -> Unit)? = null,
    val onContinueInterruptedTabs: () -> Unit = {},
    val onCancelAutoContinueInterruptedTabs: () -> Unit = {},
    val onDismissInterruptedTabs: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onReconnect: () -> Unit = {},
    val onShowMessage: (String) -> Unit = {},
    val onSelectNotes: () -> Unit = {},
    val onOpenNote: (String) -> Unit = {},
    val onDetachNoteFromActiveTab: (String) -> Unit = {},
    val onOpenActiveTabNotesPicker: () -> Unit = {},
)

@Immutable
internal data class WorkspaceChatActions(
    val onSendMessage: (String) -> Unit = {},
    val onSendStdin: ((data: String?, eof: Boolean) -> Unit)? = null,
    val onInterrupt: () -> Unit = {},
    val onForceInterrupt: (String?) -> Unit = {},
    val onRemoveQueuedMessage: (String) -> Unit = {},
    val onRetryPendingOutgoing: (String) -> Unit = {},
    val onDismissPendingOutgoing: (String) -> Unit = {},
    val onRetryFullAccess: () -> Unit = {},
    val onSignIn: () -> Unit = {},
    val onRetryLastPrompt: () -> Unit = {},
    val onOpenArtifact: (HtmlArtifact) -> Unit = {},
    val onShareArtifact: (HtmlArtifact) -> Unit = {},
    val onRetryHistory: () -> Unit = {},
    val onLoadOlderMessages: () -> Unit = {},
    val onSetReplyTarget: ((MessageReplyRef) -> Unit)? = null,
    val onClearReplyTarget: (() -> Unit)? = null,
    val onTogglePinMessage: ((ChatMessage, Boolean) -> Unit)? = null,
    val onPrepareEditMessage: ((ChatMessage) -> Unit)? = null,
    val onPrepareEditQueuedMessage: ((QueuedMessage) -> Unit)? = null,
    val onCancelEditMessage: (() -> Unit)? = null,
    val onEditMessage:
        (suspend (message: ChatMessage, editedText: String, replyToMessageId: String?) -> Result<
                Unit,
            >)? =
        null,
    val onEditQueuedMessage:
        (suspend (
            queuedMessage: QueuedMessage,
            editedText: String,
            replyToMessageId: String?,
        ) -> Result<Unit>)? =
        null,
    val editAttachments: ComposerAttachments? = null,
    val onForwardToTab: ((tabId: String, text: String) -> Unit)? = null,
    val onShareText: ((String) -> Unit)? = null,
    val onShowMessage: (String) -> Unit = {},
    val onLoadToolDetails:
        ((
            messageId: String,
            toolCallId: String,
            expectedStatus: ToolCallStatus?,
            force: Boolean,
        ) -> Unit)? =
        null,
    val onChangeFolder: (() -> Unit)? = null,
    val ptySessionProvider: ((tabId: String, palette: TerminalThemePalette) -> PtyTabSession)? =
        null,
    /** The VM's virtual desktop, shown above the chat of agent tabs while it runs. */
    val desktop: DesktopUiSource? = null,
)

/**
 * Holds per-tab [TextFieldState] instances composed above route transitions so drafts survive
 * Settings navigation and cross-tab forwarding can synchronously prefill any open tab's composer.
 */
@Stable
internal data class TabDraftRegistry(
    val activeDraft: TextFieldState?,
    private val draftsByTabId: Map<String, TextFieldState>,
) {
    fun prefillDraft(tabId: String, text: String): Boolean {
        val target = draftsByTabId[tabId] ?: return false
        val next = appendDraftText(target.text.toString(), text)
        target.setTextAndPlaceCursorAtEnd(next)
        return true
    }
}

private val TabDraftMapSaver =
    listSaver<MutableMap<String, TextFieldState>, Any>(
        save = { store ->
            buildList {
                for ((key, state) in store) {
                    if (state.text.isEmpty()) continue
                    add(key)
                    add(state.text.toString())
                    add(state.selection.start)
                    add(state.selection.end)
                }
            }
        },
        restore = { saved ->
            val map = LinkedHashMap<String, TextFieldState>()
            var i = 0
            while (i + 3 < saved.size) {
                val key = saved[i] as? String
                val text = saved[i + 1] as? String
                val rawStart = (saved[i + 2] as? Int) ?: 0
                val rawEnd = (saved[i + 3] as? Int) ?: 0
                if (key != null && text != null) {
                    val start = rawStart.coerceIn(0, text.length)
                    val end = rawEnd.coerceIn(0, text.length)
                    map[key] =
                        TextFieldState(
                            initialText = text,
                            initialSelection = TextRange(start, end),
                        )
                }
                i += 4
            }
            map
        },
    )

// Keep the editors composed while their tabs are open, including while Settings covers the
// workspace.
@Composable
internal fun rememberTabDrafts(state: WorkspaceChromeState): TabDraftRegistry {
    val draftStore = rememberSaveable(saver = TabDraftMapSaver) { LinkedHashMap() }
    val hostPrefix = "${state.config.host}:${state.config.port}:"
    if (state.connectionState == ConnectionState.CONNECTED && state.tabs.isNotEmpty()) {
        val activeIds = HashSet<String>(state.tabs.size)
        for (tab in state.tabs) activeIds.add(tab.id)
        draftStore.keys.removeAll { key ->
            key.startsWith(hostPrefix) && key.removePrefix(hostPrefix) !in activeIds
        }
    }
    var activeDraft: TextFieldState? = null
    val selectedId = state.activeTab?.id
    val draftsByTabId = LinkedHashMap<String, TextFieldState>(state.tabs.size)
    for (tab in state.tabs) {
        val draft = draftStore.getOrPut(hostPrefix + tab.id) { TextFieldState() }
        draftsByTabId[tab.id] = draft
        if (tab.id == selectedId) activeDraft = draft
    }
    return TabDraftRegistry(activeDraft = activeDraft, draftsByTabId = draftsByTabId)
}

@Composable
internal fun rememberActiveDraft(state: WorkspaceChromeState): TextFieldState? =
    rememberTabDrafts(state).activeDraft
