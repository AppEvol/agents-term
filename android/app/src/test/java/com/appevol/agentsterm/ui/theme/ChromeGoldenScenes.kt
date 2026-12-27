package com.appevol.agentsterm.ui.theme

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.connect.ConnectScreen
import com.appevol.agentsterm.connect.ConnectScreenState
import com.appevol.agentsterm.connect.TailscaleStatus
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.HostHealth
import com.appevol.agentsterm.data.HostHealthLevel
import com.appevol.agentsterm.data.HostHealthSample
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.desktop.DesktopFrame
import com.appevol.agentsterm.desktop.DesktopStreamState
import com.appevol.agentsterm.skills.BuiltInSkill
import com.appevol.agentsterm.skills.ComposerSkills
import com.appevol.agentsterm.skills.SkillRegistry
import com.appevol.agentsterm.ui.chat.AgentKeyboard
import com.appevol.agentsterm.ui.chat.ChatComposer
import com.appevol.agentsterm.ui.chat.ChatComposerActions
import com.appevol.agentsterm.ui.chat.ChatComposerState
import com.appevol.agentsterm.ui.chat.ChatMessageActionOverlay
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.chat.LocalHasRecordAudioPermission
import com.appevol.agentsterm.ui.chat.LocalMessageTimeFormatter
import com.appevol.agentsterm.ui.chat.LocalVoiceRecognizerFactory
import com.appevol.agentsterm.ui.chat.MessageActionOverlayCallbacks
import com.appevol.agentsterm.ui.chat.MessageTimeFormatter
import com.appevol.agentsterm.ui.chat.VoiceRecognizerCallbacks
import com.appevol.agentsterm.ui.chat.VoiceRecognizerEngine
import com.appevol.agentsterm.ui.desktop.DesktopPane
import com.appevol.agentsterm.ui.desktop.DesktopUiSource
import com.appevol.agentsterm.ui.desktop.DesktopViewer
import com.appevol.agentsterm.ui.desktop.DesktopViewerDialog
import com.appevol.agentsterm.ui.workspace.ActiveTabSummaryBanner
import com.appevol.agentsterm.ui.workspace.QuickTabStrip
import com.appevol.agentsterm.ui.workspace.TabDrawerContent
import com.appevol.agentsterm.ui.workspace.WorkspaceActions
import com.appevol.agentsterm.ui.workspace.WorkspaceChromeUiState
import com.appevol.agentsterm.ui.workspace.WorkspaceTopBar
import java.util.TimeZone
import kotlinx.coroutines.flow.MutableStateFlow

/*
 * The fixed app states that ChromeGoldenTest draws. Nothing here reads the clock, the network or
 * the build's version, so every run draws the same pixels.
 */

private const val CWD = "/home/dev/projects/agents-term"

private val selectedTab =
    TabRecord(
        id = "tab_selected",
        title = "Claude · agents-term",
        agent = AgentKind.Claude,
        cwd = CWD,
        status = TabStatus.IDLE,
        lastMessagePreview = "Which of the two layouts do you prefer?",
        taskSummary = "Encapsulate theme styling behind semantic surface primitives",
    )

private val workingTab =
    TabRecord(
        id = "tab_working",
        title = "Codex · daemon",
        agent = AgentKind.Codex,
        cwd = "$CWD/daemon",
        status = TabStatus.WORKING,
        statusDetail = "Running cargo test",
        taskSummary = "Fix the reconnect backoff",
    )

private val finishedTab =
    TabRecord(
        id = "tab_finished",
        title = "Antigravity · docs",
        agent = AgentKind.Agy,
        cwd = "$CWD/docs",
        status = TabStatus.DONE,
        unread = true,
        lastMessagePreview = "Merged the pull request and cleaned up the worktree.",
    )

private val pinnedTab =
    TabRecord(
        id = "tab_pinned",
        title = "Claude · release notes",
        agent = AgentKind.Claude,
        cwd = CWD,
        status = TabStatus.IDLE,
        pinned = true,
    )

private val shellTab =
    TabRecord(
        id = "tab_shell",
        title = "Shell · agents-term",
        agent = AgentKind.Shell,
        cwd = CWD,
        status = TabStatus.ERROR,
        statusDetail = "exit 1",
    )

private val closedTab =
    TabRecord(id = "tab_closed", title = "Claude · old task", agent = AgentKind.Claude, cwd = CWD)

private val serverInfo = ServerInfo(version = "1.0.0", hostname = "dev-vm")

private const val GOLDEN_HEALTH_NOW_MS = 1_700_000_000_000L

private val goldenHostHealth: HostHealth = run {
    val stepMs = 180_000L
    val samples =
        (0 until 120).map { i ->
            val ts = GOLDEN_HEALTH_NOW_MS - (119 - i) * stepMs
            val cpuLevel =
                when {
                    i in 72..82 -> HostHealthLevel.CRITICAL
                    i in 64..71 || i in 83..90 -> HostHealthLevel.ELEVATED
                    else -> HostHealthLevel.NORMAL
                }
            val ramLevel =
                when {
                    i in 88..119 -> HostHealthLevel.ELEVATED
                    else -> HostHealthLevel.NORMAL
                }
            HostHealthSample(ts = ts, cpuLevel = cpuLevel, memoryLevel = ramLevel)
        }
    HostHealth(
        cpuPercent = 28.0,
        cpuCores = 16,
        loadAvg1m = 1.85,
        cpuLevel = HostHealthLevel.NORMAL,
        cpuLevelSince = GOLDEN_HEALTH_NOW_MS - 87 * 60_000L,
        memoryUsedBytes = 25L * 1024 * 1024 * 1024,
        memoryTotalBytes = 32L * 1024 * 1024 * 1024,
        memoryPercent = 78.1,
        memoryLevel = HostHealthLevel.ELEVATED,
        memoryLevelSince = GOLDEN_HEALTH_NOW_MS - 96 * 60_000L,
        historyIntervalSecs = 180,
        historyWindowSecs = 21_600,
        sampledAt = GOLDEN_HEALTH_NOW_MS,
        history = samples,
    )
}

/** A connected workspace with one tab in each state the drawer and the tab strip tell apart. */
internal val chromeGoldenWorkspace =
    WorkspaceChromeState(
        config = ConnectionConfig(host = "100.71.219.26", port = 7501, token = "token"),
        connectionState = ConnectionState.CONNECTED,
        serverInfo = serverInfo,
        tabs = listOf(selectedTab, workingTab, finishedTab, pinnedTab, shellTab),
        closedTabs = listOf(closedTab, closedTab.copy(id = "tab_closed_2")),
        selectedTabId = selectedTab.id,
    )

/** The tab drawer, as tall as the window. */
@Composable
internal fun DrawerScene() {
    TabDrawerContent(
        state = chromeGoldenWorkspace,
        nowMs = GOLDEN_HEALTH_NOW_MS,
        hostHealth = goldenHostHealth,
        onOpenHostHealthDetails = {},
        onSelectTab = {},
        onNewTab = {},
        onDeleteTab = {},
        onOpenSettings = {},
        onReconnect = {},
    )
}

/** A sparse tab drawer with two tabs, showing the whitespace backdrop artwork beneath them. */
@Composable
internal fun DrawerWhitespaceScene() {
    TabDrawerContent(
        state =
            chromeGoldenWorkspace.copy(
                tabs = listOf(workingTab, finishedTab),
                selectedTabId = finishedTab.id,
            ),
        nowMs = GOLDEN_HEALTH_NOW_MS,
        hostHealth = goldenHostHealth,
        onOpenHostHealthDetails = {},
        onSelectTab = {},
        onNewTab = {},
        onDeleteTab = {},
        onOpenSettings = {},
        onReconnect = {},
    )
}

/**
 * The top bar, the task summary banner, and the bottom quick tab strip, as the workspace stacks
 * them.
 */
@Composable
internal fun WorkspaceBarScene(
    showOverflowMenu: Boolean = false,
    fillHeight: Boolean = false,
) {
    val state = chromeGoldenWorkspace
    Column(
        modifier =
            Modifier.fillMaxWidth()
                .then(if (fillHeight) Modifier.fillMaxSize() else Modifier)
                .screenBackdrop(),
    ) {
        WorkspaceTopBar(
            state = state,
            activeTab = state.activeTab,
            activeModelInfo = "opus",
            isExpanded = false,
            uiState = WorkspaceChromeUiState(showOverflowMenu = showOverflowMenu),
            actions = WorkspaceActions(),
        )
        ActiveTabSummaryBanner(
            activeTab = state.activeTab,
            showTaskSummary = true,
            showTaskSummaryWhenEmpty = false,
            imeVisible = false,
            activeTabFinished = false,
            onDismiss = {},
        )
        // Some of the page between the top and bottom bars, where the see-through themes show it.
        if (fillHeight) {
            Spacer(Modifier.weight(1f))
        } else {
            Spacer(Modifier.height(48.dp))
        }
        QuickTabStrip(
            tabs = state.orderedTabs,
            activeTabId = state.activeTab?.id,
            finishedTabIds = state.finishedTabIds,
            onSelect = {},
        )
    }
}

/** The overflow menu open under the top bar, over enough of the page to hold it. */
@Composable
internal fun OverflowMenuScene() {
    Box(Modifier.fillMaxSize().screenBackdrop()) {
        WorkspaceBarScene(showOverflowMenu = true, fillHeight = true)
    }
}

/** A picture that is the same on every run: bands of colour with a block where a page would be. */
private fun desktopGoldenFrame(): DesktopFrame {
    val bitmap = Bitmap.createBitmap(320, 180, Bitmap.Config.ARGB_8888)
    val canvas = android.graphics.Canvas(bitmap)
    val paint = android.graphics.Paint()
    canvas.drawColor(0xFFF4F4F5.toInt())
    paint.color = 0xFFD3E3FD.toInt()
    canvas.drawRect(0f, 0f, 320f, 22f, paint)
    paint.color = 0xFFFFFFFF.toInt()
    canvas.drawRect(8f, 4f, 120f, 22f, paint)
    paint.color = 0xFF1F6FEB.toInt()
    canvas.drawRect(24f, 48f, 200f, 64f, paint)
    paint.color = 0xFF9CA3AF.toInt()
    for (line in 0 until 4) {
        canvas.drawRect(24f, 80f + 18f * line, 296f - 40f * line, 88f + 18f * line, paint)
    }
    return DesktopFrame(bitmap, revision = 1)
}

private val runningDesktop = DesktopStatus(state = DesktopState.RUNNING, width = 1280, height = 720)

/** The desktop pane as it sits above a chat: showing the live picture, then folded away. */
@Composable
internal fun DesktopPaneScene() {
    val live = remember {
        DesktopUiSource(
            frame = MutableStateFlow(desktopGoldenFrame()),
            streamState = MutableStateFlow(DesktopStreamState.LIVE),
        )
    }
    val folded = remember { DesktopUiSource(isPaneExpanded = MutableStateFlow(false)) }
    Column(Modifier.fillMaxWidth().screenBackdrop()) {
        DesktopPane(status = runningDesktop, source = live)
        Spacer(Modifier.height(24.dp))
        DesktopPane(status = runningDesktop, source = folded)
        Spacer(Modifier.height(24.dp))
    }
}

/** The full-screen desktop view while taps and text go to the desktop. */
@Composable
internal fun DesktopControlScene() {
    val live = remember {
        DesktopUiSource(
            frame = MutableStateFlow(desktopGoldenFrame()),
            streamState = MutableStateFlow(DesktopStreamState.LIVE),
        )
    }
    DesktopViewer(
        status = runningDesktop,
        source = live,
        controlling = true,
        onSetControlling = {},
        onDismiss = {},
    )
}

/** The full-screen desktop view while the desktop is stopped after a failed start. */
@Composable
internal fun DesktopViewerScene() {
    DesktopViewerDialog(
        status =
            DesktopStatus(
                state = DesktopState.STOPPED,
                detail = "The display server failed to start: (EE) no fonts found",
            ),
        source = remember { DesktopUiSource() },
        onDismiss = {},
    )
}

private val assistantActionMessage =
    ChatMessage(
        id = "msg_assistant",
        tabId = selectedTab.id,
        role = MessageRole.ASSISTANT,
        text =
            """
            Opened [PR #442](https://github.com/AppEvol/agents-term/pull/442) from
            `feat/message-timestamps`. Next:

            - Check CI at **10-minute** intervals
            - Queue the merge once all checks are green
            - Clean up the worktree after it lands

            CI update: 6 checks passed, 7 still running, 0 failing. Will check again in 10 minutes.

            All 16 CI checks passed, so the pull request is in the merge queue now.
            """
                .trimIndent(),
        status = MessageStatus.COMPLETE,
        pinned = true,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_005_000L,
    )

private val userActionMessage =
    ChatMessage(
        id = "msg_user",
        tabId = selectedTab.id,
        role = MessageRole.USER,
        text = "Looks good. Merge it when CI is green.",
        replyTo =
            MessageReplyRef(
                messageId = assistantActionMessage.id,
                role = MessageRole.ASSISTANT,
                preview = "Opened PR #442 from feat/message-timestamps.",
            ),
        createdAt = 1_700_000_060_000L,
    )

/** Which message the long-press overlay is drawn for. */
internal enum class MessageActionScene(val message: ChatMessage) {
    /** An assistant reply with Markdown in it, pinned, and too long to show whole. */
    ASSISTANT(assistantActionMessage),

    /** One of the user's own messages, sent as a reply. */
    USER(userActionMessage),
}

/** The long-press message overlay (preview and actions) over the workspace bars. */
@Composable
internal fun MessageActionOverlayScene(scene: MessageActionScene) {
    val context = LocalContext.current
    val utcTime =
        remember(context) { MessageTimeFormatter.fromContext(context, TimeZone.getTimeZone("UTC")) }
    Box(Modifier.fillMaxSize().screenBackdrop()) {
        WorkspaceBarScene(fillHeight = true)
        CompositionLocalProvider(LocalMessageTimeFormatter provides utcTime) {
            ChatMessageActionOverlay(
                message = scene.message,
                agent = AgentKind.Claude,
                agentLabel = "Claude",
                isShellTab = false,
                callbacks = MessageActionOverlayCallbacks(),
            )
        }
    }
}

/** What the composer is drawn with: the draft and the tab's state. */
internal enum class ComposerScene(
    val draft: String,
    val isWorking: Boolean = false,
    val withActiveSkill: Boolean = false,
) {
    /** A typed message ready to send, with a skill attached. */
    IDLE(draft = "Move the drawer rows onto the new panel primitive", withActiveSkill = true),

    /** A turn in progress: the status line and a queued message. */
    WORKING(draft = "", isWorking = true),

    /** `/` and part of a skill's name, which lists the matching skills above the box. */
    SLASH(draft = "/html"),
}

private object SilentVoiceEngine : VoiceRecognizerEngine {
    override fun isAvailable(): Boolean = true

    override fun startListening(callbacks: VoiceRecognizerCallbacks) = Unit

    override fun stopListening() = Unit

    override fun cancel() = Unit

    override fun destroy() = Unit
}

/** The chat composer at the bottom of a page, with some of the page above it. */
@Composable
internal fun ComposerSceneContent(scene: ComposerScene) {
    val skills: List<BuiltInSkill> = SkillRegistry.all
    CompositionLocalProvider(
        LocalVoiceRecognizerFactory provides { SilentVoiceEngine },
        LocalHasRecordAudioPermission provides { true },
    ) {
        Column(Modifier.fillMaxWidth().screenBackdrop()) {
            Spacer(Modifier.height(32.dp))
            ChatComposer(
                state =
                    ChatComposerState(
                        tabId = selectedTab.id,
                        placeholder = "Message Claude",
                        isWorking = scene.isWorking,
                        isConnected = true,
                        statusDetail = if (scene.isWorking) "Running cargo test" else null,
                        queuedMessages =
                            if (scene.isWorking) {
                                listOf(QueuedMessage(id = "q1", text = "Then open a pull request"))
                            } else {
                                emptyList()
                            },
                    ),
                draft = remember { TextFieldState(scene.draft) },
                keyboard = AgentKeyboard,
                actions = ChatComposerActions(),
                attachments =
                    ComposerAttachments(
                        limits = AttachmentLimits(),
                        pending = emptyList(),
                        onAttach = {},
                        onRemove = {},
                    ),
                skills =
                    ComposerSkills(
                        allSkills = skills,
                        active = if (scene.withActiveSkill) skills.take(1) else emptyList(),
                        serverInfo = serverInfo,
                        onToggle = {},
                        onRemove = {},
                    ),
            )
        }
    }
}

/** The connect screen as a new user first sees it: the hero, the mode tabs and the SSH form. */
@Composable
internal fun ConnectScene() {
    ConnectScreen(
        state = ConnectScreenState(initialConfig = ConnectionConfig(), preferSshMode = true),
        tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
        secureWindowEnabled = false,
    )
}

/** One of each themed control, in each state that is drawn differently. */
@Composable
internal fun ControlsScene() {
    Column(
        modifier = Modifier.fillMaxWidth().screenBackdrop().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ControlsRow {
            ThemedButton(onClick = {}) { Text("Default") }
            ThemedButton(onClick = {}, isDefault = false) { Text("Plain") }
            ThemedButton(onClick = {}, enabled = false) { Text("Off") }
        }
        ControlsRow {
            ThemedOutlinedButton(onClick = {}) { Text("Outlined") }
            ThemedTextButton(onClick = {}) { Text("Text") }
            ThemedTextButton(onClick = {}, isDefault = true) { Text("Confirm") }
        }
        ControlsRow {
            ThemedFilterChip(selected = true, onClick = {}, label = { Text("Selected") })
            ThemedFilterChip(selected = false, onClick = {}, label = { Text("Unselected") })
        }
        PrimaryActionButton(onClick = {}, modifier = Modifier.fillMaxWidth().height(48.dp)) {
            Text("New tab")
        }
        PrimaryActionButton(
            onClick = {},
            enabled = false,
            modifier = Modifier.fillMaxWidth().height(48.dp),
        ) {
            Text("Tab limit reached")
        }
        ControlsRow {
            ThemedSwitch(checked = true, onCheckedChange = {})
            ThemedSwitch(checked = false, onCheckedChange = {})
            ThemedSwitch(checked = true, onCheckedChange = {}, enabled = false)
            ThemedRadioIndicator(selected = true)
            ThemedRadioIndicator(selected = false)
        }
        ControlsRow {
            ThemedWorkingIndicator(phase = { 0f })
            Surface(
                shape = themedCorner(10.dp),
                color = AppTheme.colors.info.copy(alpha = 0.14f),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    ThemedWorkingIndicator(phase = { 0f }, color = AppTheme.colors.info)
                    Text(
                        text = "Working",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = AppTheme.colors.info,
                    )
                }
            }
        }
        ThemedTextField(
            value = "dev-vm.tailnet.ts.net",
            onValueChange = {},
            label = { Text("Host") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        ThemedTextField(
            value = "",
            onValueChange = {},
            label = { Text("Port") },
            placeholder = { Text("7501") },
            supportingText = { Text("Enter a port from 1 to 65535") },
            isError = true,
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = "Section title",
            style = MaterialTheme.typography.titleSmall,
            color = sectionTitleColor,
        )
    }
}

@Composable
private fun ControlsRow(content: @Composable () -> Unit) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
    }
}

/** A confirmation dialog over the page. */
@Composable
internal fun AlertDialogScene() {
    Box(Modifier.fillMaxSize().screenBackdrop()) {
        ThemedAlertDialog(
            onDismissRequest = {},
            title = { Text("Close 3 finished tabs?") },
            text = { Text("Closed tabs stay under Recently closed for a day.") },
            confirmButton = { ThemedTextButton(onClick = {}) { Text("Close tabs") } },
            dismissButton = { ThemedTextButton(onClick = {}) { Text("Cancel") } },
        )
    }
}
