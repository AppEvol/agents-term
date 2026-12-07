package com.appevol.agentsterm.sync

import com.appevol.agentsterm.data.TabHistoryUiState
import com.appevol.agentsterm.data.ToolCallStatus
import kotlinx.coroutines.flow.StateFlow

/**
 * Exposes active-tab history sync/pagination state and on-demand tool-call details to the UI
 * without adding extra methods or properties directly to `MainViewModel`.
 */
class TabHistoryController(
    private val repo: AgentsTermRepository,
) {
    val activeTabHistoryState: StateFlow<TabHistoryUiState> = repo.activeTabHistory

    val toolCallDetails: StateFlow<Map<ToolCallDetailKey, ToolCallDetailState>> =
        repo.toolCallDetails

    fun retryActiveTab() {
        val activeId = repo.chromeState.value.activeTab?.id ?: return
        repo.retryTabHistory(activeId)
    }

    fun loadOlderForActiveTab() {
        val activeId = repo.chromeState.value.activeTab?.id ?: return
        repo.loadOlderMessages(activeId)
    }

    fun loadToolDetailsForActiveTab(
        messageId: String,
        toolCallId: String,
        expectedStatus: ToolCallStatus? = null,
        force: Boolean = false,
    ) {
        val activeId = repo.chromeState.value.activeTab?.id ?: return
        repo.loadToolCallDetails(
            tabId = activeId,
            messageId = messageId,
            toolCallId = toolCallId,
            expectedStatus = expectedStatus,
            force = force,
        )
    }
}
