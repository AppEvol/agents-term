package com.appevol.agentsterm.ui.workspace

import androidx.compose.material3.DrawerValue
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabMessagesResponse
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.settings.ConnectionSettings
import com.appevol.agentsterm.sync.AgentsTermApiClient
import com.appevol.agentsterm.sync.AgentsTermRepository
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Verifies #186 UI isolation: progress-only `tab_status` updates on background or active tabs never
 * recompose chrome shells (drawer, header, quick tab strip), while active status leaves (composer
 * status detail and expanded task summary card) still update live.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class TabStatusIsolationTest {

    @get:Rule val composeRule = createComposeRule()

    private class InMemorySettings(
        private var connection: ConnectionConfig = ConnectionConfig(),
    ) : ConnectionSettings {
        private var lastTabId: String? = null

        override fun loadConnection(): ConnectionConfig = connection

        override fun saveConnection(config: ConnectionConfig) {
            connection = config
        }

        override fun loadLastTabId(): String? = lastTabId

        override fun saveLastTabId(tabId: String?) {
            lastTabId = tabId
        }

        override fun loadLastCwd(host: String): String? = null

        override fun saveLastCwd(host: String, cwd: String?) = Unit
    }

    private class FakeWebSocket(
        private val onOpenCb: () -> Unit,
        private val onEventCb: (WsServerEvent) -> Unit,
    ) : WebSocket {
        fun emitOpen() = onOpenCb()

        fun emitEvent(env: WsServerEvent) = onEventCb(env)

        override fun request(): Request = Request.Builder().url("http://127.0.0.1:7501/ws").build()

        override fun queueSize(): Long = 0L

        override fun send(text: String): Boolean = true

        override fun send(bytes: ByteString): Boolean = true

        override fun close(code: Int, reason: String?): Boolean = true

        override fun cancel() = Unit
    }

    private class FakeApi(private val tabs: List<TabRecord>) : AgentsTermApiClient() {
        val sockets = mutableListOf<FakeWebSocket>()

        override suspend fun markRead(config: ConnectionConfig, tabId: String) = Unit

        override suspend fun getTabMessages(
            config: ConnectionConfig,
            tabId: String,
            afterSeq: Long?,
            before: String?,
            limit: Int?,
        ): TabMessagesResponse =
            TabMessagesResponse(
                tab = tabs.first { it.id == tabId },
                messages = emptyList(),
            )

        override fun openWebSocket(
            config: ConnectionConfig,
            onOpen: () -> Unit,
            onEvent: (WsServerEvent) -> Unit,
            onClosed: (String?, Int?) -> Unit,
        ): WebSocket = FakeWebSocket(onOpen, onEvent).also { sockets.add(it) }
    }

    @Test
    fun statusDetailUpdatesDoNotRecomposeChromeWhileUpdatingActiveLeaves() {
        val tabs =
            listOf(
                TabRecord(
                    id = "tab_active",
                    title = "Active Tab",
                    agent = AgentKind.Agy,
                    cwd = "/workspace/app",
                    status = TabStatus.WORKING,
                    statusDetail = "Starting agy…",
                    taskSummary = "Verify tab status isolation",
                ),
                TabRecord(
                    id = "tab_bg",
                    title = "Background Tab",
                    agent = AgentKind.Claude,
                    cwd = "/workspace/daemon",
                    status = TabStatus.WORKING,
                    statusDetail = "Starting claude…",
                ),
            )
        val config = ConnectionConfig(host = "127.0.0.1", port = 7501, token = "tok")
        val api = FakeApi(tabs)
        val repo = AgentsTermRepository(api = api, settings = InMemorySettings(config))
        repo.connect(config)
        val socket = api.sockets.single()
        socket.emitOpen()
        socket.emitEvent(
            WsServerEvent.Snapshot(tabs = tabs, activeTabId = "tab_active"),
        )
        socket.emitEvent(
            WsServerEvent.MessageCreated(
                tabId = "tab_active",
                message =
                    ChatMessage(
                        id = "m_stream",
                        tabId = "tab_active",
                        role = MessageRole.ASSISTANT,
                        text = "Working on #186…",
                        segments =
                            listOf(
                                MessageSegment(
                                    type = MessageSegmentType.TEXT,
                                    text = "Working on #186…",
                                ),
                            ),
                        status = MessageStatus.STREAMING,
                    ),
            ),
        )

        var shellContentRecompositions = 0
        composeRule.setContent {
            val chromeState by repo.chromeState.collectAsStateWithLifecycle()
            val drawerState = rememberDrawerState(DrawerValue.Closed)
            val snackbarHostState = remember { SnackbarHostState() }
            val tabContent =
                remember(repo) {
                    TabContentSource(
                        messages = repo.activeMessages,
                        artifacts = repo.activeArtifacts,
                        statusDetail = repo.activeStatusDetail,
                    )
                }
            AgentsTermTheme {
                WorkspaceNavigationShell(
                    isExpanded = true,
                    drawerState = drawerState,
                    state = chromeState,
                    debugSharingEnabled = false,
                ) {
                    SideEffect { shellContentRecompositions++ }
                    WorkspaceScaffold(
                        state = chromeState,
                        isExpanded = true,
                        snackbarHostState = snackbarHostState,
                        uiState = WorkspaceChromeUiState(showTaskSummary = true),
                        tabContent = tabContent,
                    )
                }
            }
        }
        composeRule.waitForIdle()
        val baselineShell = shellContentRecompositions

        // 10 background-tab progress updates -> 0 chrome recompositions.
        for (i in 0 until 10) {
            socket.emitEvent(
                WsServerEvent.TabStatus(
                    tabId = "tab_bg",
                    status = TabStatus.WORKING,
                    statusDetail = "Background tool step $i",
                    updatedAt = 1_700_000_010_000L + i * 500L,
                ),
            )
            composeRule.waitForIdle()
        }
        assertEquals(baselineShell, shellContentRecompositions)

        // 10 active-tab progress updates -> 0 chrome recompositions, while both composer status
        // line and expanded task summary card reflect the latest detail live.
        for (i in 0 until 10) {
            socket.emitEvent(
                WsServerEvent.TabStatus(
                    tabId = "tab_active",
                    status = TabStatus.WORKING,
                    statusDetail = "Running cargo test #$i",
                    updatedAt = 1_700_000_020_000L + i * 500L,
                ),
            )
            composeRule.waitForIdle()
        }
        assertEquals(baselineShell, shellContentRecompositions)
        composeRule
            .onNodeWithTag("composer_status_detail")
            .assertTextEquals("Running cargo test #9")
        composeRule
            .onNode(
                hasText("Running cargo test #9", substring = true) and
                    hasAnyAncestor(hasTestTag("tab_task_summary_card")),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()

        // Structural status transition (working -> done) MUST recompose chrome so badges update.
        socket.emitEvent(
            WsServerEvent.TabStatus(
                tabId = "tab_bg",
                status = TabStatus.DONE,
                statusDetail = "Task finished",
                updatedAt = 1_700_000_040_000L,
            ),
        )
        composeRule.waitForIdle()
        assertTrue(
            "expected chrome to recompose when tab status transitions to done",
            shellContentRecompositions > baselineShell,
        )
    }
}
