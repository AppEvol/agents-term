package com.appevol.agentsterm.ui.workspace

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UpdateTabRequest
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.debug.DebugRecorder
import com.appevol.agentsterm.storage.InterruptedTabsPreferences
import com.appevol.agentsterm.sync.AgentsTermRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * True only for non-shell agent tabs that had an active turn interrupted by a VM daemon restart and
 * are still idle with no queued follow-ups. Tabs stopped manually by the user or waiting for user
 * input (`interruptedByRestart == false`) are excluded.
 */
internal fun TabRecord.isEligibleForRestartContinue(): Boolean =
    interruptedByRestart && !agent.isShell && status == TabStatus.IDLE && queuedMessages.isEmpty()

/**
 * Deterministic `clientMutationId` for auto-continuing a restart-interrupted tab so reconnects or
 * multiple devices cannot send duplicate `"continue"` messages for the same interruption.
 */
internal fun restartContinueMutationId(tab: TabRecord): String {
    val anchor = tab.lastMessageId?.trim()?.takeIf { it.isNotEmpty() } ?: "seq_${tab.seq}"
    return "auto_continue:${tab.id}:$anchor"
}

@Immutable
data class InterruptedTabsUiState(
    val interruptedTabs: List<TabRecord> = emptyList(),
    val countdownSecondsRemaining: Int? = null,
    val isAutoContinueEnabled: Boolean = true,
    val isContinuing: Boolean = false,
    val isAutoContinueCancelled: Boolean = false,
) {
    val hasInterruptedTabs: Boolean
        get() = interruptedTabs.isNotEmpty()
}

/**
 * Detects tabs interrupted by a VM daemon restart, runs a cancellable 5-second auto-continue
 * countdown (when enabled), and nudges each interrupted tab with `"continue"` using a deterministic
 * `clientMutationId`.
 */
class InterruptedTabsController(
    private val repo: AgentsTermRepository,
    private val prefs: InterruptedTabsPreferences,
    private val debugRecorder: DebugRecorder? = null,
    private val scope: CoroutineScope,
    private val isWorkspaceVisible: StateFlow<Boolean> = MutableStateFlow(true),
    private val countdownSeconds: Int = DEFAULT_COUNTDOWN_SECONDS,
    private val countdownTickMs: Long = DEFAULT_COUNTDOWN_TICK_MS,
) {
    private val _uiState =
        MutableStateFlow(
            InterruptedTabsUiState(isAutoContinueEnabled = prefs.loadAutoContinueInterruptedTabs()),
        )
    val uiState: StateFlow<InterruptedTabsUiState> = _uiState.asStateFlow()

    private var countdownJob: Job? = null
    private var actionJob: Job? = null
    private var activeCountdownBatchKey: String? = null
    private val suppressedMutationIds = mutableSetOf<String>()

    init {
        scope.launch {
            combine(repo.chromeState, isWorkspaceVisible) { chrome, visible -> chrome to visible }
                .collect { (chrome, visible) ->
                    onWorkspaceObserved(chrome = chrome, workspaceVisible = visible)
                }
        }
    }

    fun setAutoContinueEnabled(enabled: Boolean) {
        if (_uiState.value.isAutoContinueEnabled == enabled) return
        prefs.saveAutoContinueInterruptedTabs(enabled)
        _uiState.update { it.copy(isAutoContinueEnabled = enabled) }
        if (!enabled) {
            cancelCountdown()
        } else {
            suppressedMutationIds.clear()
            _uiState.update { it.copy(isAutoContinueCancelled = false) }
            onWorkspaceObserved(
                chrome = repo.chromeState.value,
                workspaceVisible = isWorkspaceVisible.value,
            )
        }
    }

    fun cancelAutoContinue() {
        val currentTabs = _uiState.value.interruptedTabs
        cancelCountdown()
        currentTabs.forEach { suppressedMutationIds.add(restartContinueMutationId(it)) }
        _uiState.update { it.copy(isAutoContinueCancelled = currentTabs.isNotEmpty()) }
        debugRecorder?.record(
            category = "ui",
            event = "interrupted_tabs_auto_continue_cancelled",
            detail = "Cancelled auto-continue for ${currentTabs.size} tab(s)",
        )
    }

    fun continueAllNow() {
        continueTabs(onlyUnsuppressed = false)
    }

    fun dismissInterruptedTabs() {
        cancelCountdown()
        val targets = repo.chromeState.value.tabs.filter { it.isEligibleForRestartContinue() }
        targets.forEach { suppressedMutationIds.add(restartContinueMutationId(it)) }
        _uiState.update {
            it.copy(
                countdownSecondsRemaining = null,
                isAutoContinueCancelled = targets.isNotEmpty(),
            )
        }
        if (targets.isEmpty()) return
        actionJob?.cancel()
        actionJob = scope.launch {
            debugRecorder?.record(
                category = "ui",
                event = "interrupted_tabs_dismissed",
                detail = "Dismissed interrupted state for ${targets.size} tab(s)",
            )
            for (tab in targets) {
                repo.updateTab(tab.id, UpdateTabRequest(interruptedByRestart = false))
            }
        }
    }

    private fun continueTabs(onlyUnsuppressed: Boolean) {
        if (_uiState.value.isContinuing) return
        cancelCountdown()
        val eligible =
            repo.chromeState.value.tabs.filter { tab ->
                tab.isEligibleForRestartContinue() &&
                    (!onlyUnsuppressed || restartContinueMutationId(tab) !in suppressedMutationIds)
            }
        if (eligible.isEmpty()) return
        // Suppress auto-re-triggering the same interruption if any send fails transiently.
        eligible.forEach { suppressedMutationIds.add(restartContinueMutationId(it)) }
        actionJob?.cancel()
        actionJob = scope.launch {
            _uiState.update {
                it.copy(
                    isContinuing = true,
                    countdownSecondsRemaining = null,
                )
            }
            debugRecorder?.record(
                category = "ui",
                event = "interrupted_tabs_continue_start",
                detail = "Sending continue to ${eligible.size} restart-interrupted tab(s)",
            )
            var succeeded = 0
            try {
                for (tab in eligible) {
                    val stillEligible =
                        repo.chromeState.value.tabs
                            .firstOrNull { it.id == tab.id }
                            ?.isEligibleForRestartContinue() == true
                    if (!stillEligible) continue
                    val result =
                        repo.sendMessage(
                            tabId = tab.id,
                            text = CONTINUE_PROMPT_TEXT,
                            clientMutationId = restartContinueMutationId(tab),
                        )
                    if (result.isSuccess) {
                        succeeded += 1
                    }
                }
                if (succeeded > 0) {
                    val msg =
                        if (succeeded == 1) {
                            "Continued 1 interrupted tab"
                        } else {
                            "Continued $succeeded interrupted tabs"
                        }
                    repo.showBanner(msg)
                }
            } finally {
                _uiState.update { it.copy(isContinuing = false) }
                onWorkspaceObserved(
                    chrome = repo.chromeState.value,
                    workspaceVisible = isWorkspaceVisible.value,
                )
            }
        }
    }

    private fun onWorkspaceObserved(chrome: WorkspaceChromeState, workspaceVisible: Boolean) {
        if (chrome.connectionState != ConnectionState.CONNECTED) {
            cancelCountdown()
            _uiState.update {
                it.copy(
                    interruptedTabs = emptyList(),
                    countdownSecondsRemaining = null,
                )
            }
            return
        }

        val eligible = chrome.tabs.filter { it.isEligibleForRestartContinue() }
        if (eligible.isEmpty()) {
            cancelCountdown()
            suppressedMutationIds.clear()
            _uiState.update {
                it.copy(
                    interruptedTabs = emptyList(),
                    countdownSecondsRemaining = null,
                    isAutoContinueCancelled = false,
                )
            }
            return
        }

        val activeIds = eligible.mapTo(mutableSetOf(), ::restartContinueMutationId)
        suppressedMutationIds.retainAll(activeIds)
        val pendingAuto = eligible.filter {
            restartContinueMutationId(it) !in suppressedMutationIds
        }
        val allSuppressed = pendingAuto.isEmpty()

        _uiState.update {
            it.copy(
                interruptedTabs = eligible,
                isAutoContinueCancelled = allSuppressed,
            )
        }

        val cur = _uiState.value
        val shouldTick =
            workspaceVisible && cur.isAutoContinueEnabled && !cur.isContinuing && !allSuppressed

        if (!shouldTick) {
            cancelCountdown()
            return
        }

        val batchKey = batchKeyFor(pendingAuto)
        if (countdownJob?.isActive == true && activeCountdownBatchKey == batchKey) {
            return
        }

        startCountdown(batchKey)
    }

    private fun startCountdown(batchKey: String) {
        cancelCountdown()
        activeCountdownBatchKey = batchKey
        if (countdownSeconds <= 0) {
            continueTabs(onlyUnsuppressed = true)
            return
        }
        countdownJob = scope.launch {
            for (remaining in countdownSeconds downTo 1) {
                _uiState.update { it.copy(countdownSecondsRemaining = remaining) }
                delay(countdownTickMs)
            }
            activeCountdownBatchKey = null
            _uiState.update { it.copy(countdownSecondsRemaining = null) }
            continueTabs(onlyUnsuppressed = true)
        }
    }

    private fun cancelCountdown() {
        countdownJob?.cancel()
        countdownJob = null
        activeCountdownBatchKey = null
        _uiState.update { it.copy(countdownSecondsRemaining = null) }
    }

    private fun batchKeyFor(tabs: List<TabRecord>): String =
        tabs.map(::restartContinueMutationId).sorted().joinToString("|")

    companion object {
        const val CONTINUE_PROMPT_TEXT = "continue"
        const val DEFAULT_COUNTDOWN_SECONDS = 5
        const val DEFAULT_COUNTDOWN_TICK_MS = 1_000L
    }
}
