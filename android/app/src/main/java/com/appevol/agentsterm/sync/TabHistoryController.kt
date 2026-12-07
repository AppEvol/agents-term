package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.ToolCallStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * Exposes active-tab history sync/pagination state and on-demand tool-call details to the UI
 * without adding extra methods or properties directly to `MainViewModel`.
 */
class TabHistoryController(
    private val repo: AgentsTermRepository,
    scope: CoroutineScope,
) {
    val activeTabHistoryState: StateFlow<TabHistoryUiState> =
        repo.state
            .map { it.activeTabHistoryState }
            .distinctUntilChanged()
            .stateIn(
                scope = scope,
                started = SharingStarted.Eagerly,
                initialValue = repo.state.value.activeTabHistoryState,
            )

    val toolCallDetails: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> =
        repo.toolCallDetails

    fun retryActiveTab() {
        val activeId = repo.state.value.activeTab?.id ?: return
        repo.retryTabHistory(activeId)
    }

    fun loadOlderForActiveTab() {
        val activeId = repo.state.value.activeTab?.id ?: return
        repo.loadOlderMessages(activeId)
    }

    fun loadToolDetailsForActiveTab(
        messageId: String,
        toolCallId: String,
        expectedStatus: ToolCallStatus? = null,
        force: Boolean = false,
    ) {
        val activeId = repo.state.value.activeTab?.id ?: return
        repo.loadToolCallDetails(
            tabId = activeId,
            messageId = messageId,
            toolCallId = toolCallId,
            expectedStatus = expectedStatus,
            force = force,
        )
    }
}
