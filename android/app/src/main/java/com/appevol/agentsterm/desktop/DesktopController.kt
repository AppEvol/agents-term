package com.appevol.agentsterm.desktop

import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * The VM's virtual desktop as the app sees it: starts and stops it through the daemon and owns the
 * live picture ([stream]).
 *
 * The desktop's state is not kept here. The daemon announces every change on the workspace socket,
 * also the ones an agent or another device caused, and the workspace state follows that.
 */
class DesktopController(
    private val repo: AgentsTermRepository,
    private val api: AgentsTermApiClient,
    val stream: DesktopStreamSession,
    private val scope: CoroutineScope,
) : AutoCloseable {
    private val mutableBusy = MutableStateFlow(false)

    /** A start, stop or refresh is waiting for the daemon. */
    val isBusy: StateFlow<Boolean> = mutableBusy.asStateFlow()

    private val mutablePaneExpanded = MutableStateFlow(true)

    /** Whether the pane above the chat shows the picture or only its title bar. */
    val isPaneExpanded: StateFlow<Boolean> = mutablePaneExpanded.asStateFlow()

    /** Points [stream] at the desktop whenever one runs on the connected VM. */
    fun observeWorkspace(chromeState: StateFlow<WorkspaceChromeState>) {
        scope.launch {
            chromeState
                .map { chrome ->
                    val watchable =
                        chrome.connectionState == ConnectionState.CONNECTED &&
                            chrome.desktopStatus.state == DesktopState.RUNNING
                    chrome.config.takeIf { watchable }
                }
                .distinctUntilChanged()
                .collect(stream::setSource)
        }
    }

    fun setPaneExpanded(expanded: Boolean) {
        mutablePaneExpanded.value = expanded
    }

    /** Makes the daemon look again for a display server, in case one was just installed. */
    fun refresh() = request(api::getDesktopStatus)

    fun start() = request(api::startDesktop)

    fun stop() = request(api::stopDesktop)

    private fun request(call: suspend (ConnectionConfig) -> DesktopStatus) {
        val config = repo.chromeState.value.config
        // One request at a time: starting twice or stopping while starting helps nobody.
        if (!config.isValid || !mutableBusy.compareAndSet(expect = false, update = true)) return
        scope.launch {
            try {
                call(config)
            } catch (err: IOException) {
                repo.showBanner(err.message ?: "The desktop request failed")
            } finally {
                mutableBusy.value = false
            }
        }
    }

    override fun close() = stream.close()
}
