package com.appevol.agentsterm.ui.workspace

import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.sync.AgentsTermRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Coordinates refreshing and reviving recently closed tabs for the workspace sheet and undo flows.
 */
class ClosedTabsController(
    private val repo: AgentsTermRepository,
    private val scope: CoroutineScope,
) {
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _revivingTabId = MutableStateFlow<String?>(null)
    val revivingTabId: StateFlow<String?> = _revivingTabId.asStateFlow()

    fun refresh() {
        scope.launch {
            _isRefreshing.value = true
            try {
                repo.refreshClosedTabs()
            } finally {
                _isRefreshing.value = false
            }
        }
    }

    fun revive(
        tabId: String,
        onRevived: ((TabRecord) -> Unit)? = null,
    ) {
        if (_revivingTabId.value != null) return
        _revivingTabId.value = tabId
        val job = scope.launch {
            try {
                repo.reviveClosedTab(tabId).onSuccess { onRevived?.invoke(it) }
            } finally {
                _revivingTabId.value = null
            }
        }
        if (job.isCancelled) {
            _revivingTabId.value = null
        }
    }
}
