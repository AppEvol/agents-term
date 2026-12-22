package com.appevol.agentsterm.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.FsListResponse
import com.appevol.agentsterm.data.MessageReplyRef
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.PinnedMessageSummary
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.terminal.PtyConnectionState
import com.appevol.agentsterm.terminal.PtyTabChromeState
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.ui.chat.AgentKeyboard
import com.appevol.agentsterm.ui.chat.ChatComposer
import com.appevol.agentsterm.ui.chat.ChatComposerActions
import com.appevol.agentsterm.ui.chat.ChatComposerState
import com.appevol.agentsterm.ui.chat.ChatPinnedBanner
import com.appevol.agentsterm.ui.settings.AppearanceScreen
import com.appevol.agentsterm.ui.settings.SettingsScreen
import com.appevol.agentsterm.ui.terminal.PtyTerminalActions
import com.appevol.agentsterm.ui.terminal.PtyTerminalContent
import com.appevol.agentsterm.ui.terminal.PtyTerminalDisplayState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AlertDialogScene
import com.appevol.agentsterm.ui.theme.AppThemeId
import com.appevol.agentsterm.ui.theme.ComposerScene
import com.appevol.agentsterm.ui.theme.ComposerSceneContent
import com.appevol.agentsterm.ui.theme.ConnectScene
import com.appevol.agentsterm.ui.theme.DesktopControlScene
import com.appevol.agentsterm.ui.theme.DesktopPaneScene
import com.appevol.agentsterm.ui.theme.DesktopViewerScene
import com.appevol.agentsterm.ui.theme.DrawerScene
import com.appevol.agentsterm.ui.theme.MessageActionOverlayScene
import com.appevol.agentsterm.ui.theme.MessageActionScene
import com.appevol.agentsterm.ui.theme.OverflowMenuScene
import com.appevol.agentsterm.ui.theme.WorkspaceBarScene
import com.appevol.agentsterm.ui.workspace.NewTabSheetContent
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class AccessibilityAuditTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun drawerSceneMeetsAccessibilityRequirements() {
        composeRule.setContent { AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { DrawerScene() } }
        composeRule.assertAccessible("DrawerScene")
    }

    @Test
    fun workspaceBarSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { WorkspaceBarScene() }
        }
        composeRule.assertAccessible(
            "WorkspaceBarScene",
            AccessibilityAuditConfig(
                // Compact inline dismiss icon inside the single-line task-summary banner.
                exemptTouchTargetTags = setOf("dismiss_task_summary_button"),
            ),
        )
    }

    @Test
    fun overflowMenuSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { OverflowMenuScene() }
        }
        composeRule.assertAccessible(
            "OverflowMenuScene",
            AccessibilityAuditConfig(
                exemptTouchTargetTags = setOf("dismiss_task_summary_button"),
            ),
        )
    }

    @Test
    fun composerIdleSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ComposerSceneContent(ComposerScene.IDLE)
            }
        }
        composeRule.assertAccessible(
            "ComposerIdleScene",
            AccessibilityAuditConfig(
                // Compact inline dismiss icon inside the active skill chip.
                exemptTouchTargetTags = setOf("remove_skill_html-artifacts"),
            ),
        )
    }

    @Test
    fun composerWorkingSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ComposerSceneContent(ComposerScene.WORKING)
            }
        }
        composeRule.assertAccessible(
            "ComposerWorkingScene",
            AccessibilityAuditConfig(
                // Compact inline dismiss icon inside a single-line queued-message row.
                exemptTouchTargetTags = setOf("remove_queued_q1"),
            ),
        )
    }

    @Test
    fun connectSceneMeetsAccessibilityRequirements() {
        composeRule.setContent { AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { ConnectScene() } }
        composeRule.assertAccessible("ConnectScene")
    }

    @Test
    fun alertDialogSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { AlertDialogScene() }
        }
        composeRule.assertAccessible("AlertDialogScene")
    }

    @Test
    fun desktopScenesMeetAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { DesktopPaneScene() }
        }
        composeRule.assertAccessible("DesktopPaneScene")
    }

    @Test
    fun desktopViewerSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { DesktopViewerScene() }
        }
        composeRule.assertAccessible("DesktopViewerScene")
    }

    @Test
    fun desktopControlSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) { DesktopControlScene() }
        }
        composeRule.assertAccessible("DesktopControlScene")
    }

    @Test
    fun messageActionOverlaySceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                MessageActionOverlayScene(MessageActionScene.ASSISTANT)
            }
        }
        composeRule.assertAccessible(
            "MessageActionOverlayScene",
            AccessibilityAuditConfig(
                exemptTouchTargetTags = setOf("dismiss_task_summary_button"),
            ),
        )
    }

    @Test
    fun pinnedMessagesBannerMeetsAccessibilityRequirements() {
        val pinned =
            listOf(
                PinnedMessageSummary(
                    id = "m1",
                    role = MessageRole.ASSISTANT,
                    preview = "Remember to verify the migration checklist.",
                    createdAt = 1_700_000_000_000L,
                ),
                PinnedMessageSummary(
                    id = "m2",
                    role = MessageRole.USER,
                    preview = "Check memory usage on idle.",
                    createdAt = 1_700_000_060_000L,
                ),
            )
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ChatPinnedBanner(
                    pinnedMessages = pinned,
                    activeIndex = 0,
                    agentLabel = "Claude",
                    isJumping = false,
                    onTapBanner = {},
                    onOpenAllPinned = {},
                    onUnpinSingle = {},
                )
            }
        }
        composeRule.assertAccessible("PinnedMessagesBanner")
    }

    @Test
    fun composerSlashSceneMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ComposerSceneContent(ComposerScene.SLASH)
            }
        }
        composeRule.assertAccessible("ComposerSlashScene")
    }

    @Test
    fun composerWithReplyBannerMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                ChatComposer(
                    state =
                        ChatComposerState(
                            tabId = "tab-1",
                            placeholder = "Message Claude",
                            isWorking = false,
                            isConnected = true,
                            statusDetail = null,
                            replyTarget =
                                MessageReplyRef(
                                    messageId = "msg-1",
                                    role = MessageRole.ASSISTANT,
                                    preview = "Let me check the logs.",
                                ),
                        ),
                    draft = remember { TextFieldState("Following up on that") },
                    keyboard = AgentKeyboard,
                    actions = ChatComposerActions(),
                )
            }
        }
        composeRule.assertAccessible("ComposerWithReplyBanner")
    }

    @Test
    fun settingsScreenMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                SettingsScreen(
                    workspaceState =
                        WorkspaceChromeState(
                            config =
                                ConnectionConfig(
                                    host = "100.64.0.10",
                                    port = 7777,
                                    token = "tok_test",
                                ),
                            connectionState = ConnectionState.CONNECTED,
                        ),
                    onBack = {},
                    onOpenVmConnection = {},
                )
            }
        }
        composeRule.assertAccessible("SettingsScreen")
    }

    @Test
    fun appearanceScreenMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                AppearanceScreen(
                    appTheme = AppThemeId.MIDNIGHT,
                    onSelectTheme = {},
                    onBack = {},
                )
            }
        }
        composeRule.assertAccessible("AppearanceScreen")
    }

    @Test
    fun ptyTerminalSelectionBarMeetsAccessibilityRequirements() {
        composeRule.setContent {
            val frame = remember { mutableStateOf<TerminalFrame?>(null) }
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                PtyTerminalContent(
                    chrome =
                        PtyTabChromeState(
                            connectionState = PtyConnectionState.CONNECTED,
                            hasSelection = true,
                        ),
                    frameState = frame,
                    display = PtyTerminalDisplayState(),
                    actions = PtyTerminalActions(),
                )
            }
        }
        composeRule.assertAccessible("PtyTerminalWithSelection")
    }

    @Test
    fun ptyTerminalPasteBarMeetsAccessibilityRequirements() {
        composeRule.setContent {
            val frame = remember { mutableStateOf<TerminalFrame?>(null) }
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                PtyTerminalContent(
                    chrome =
                        PtyTabChromeState(
                            connectionState = PtyConnectionState.CONNECTED,
                            hasSelection = false,
                        ),
                    frameState = frame,
                    display = PtyTerminalDisplayState(showContextMenu = true),
                    actions = PtyTerminalActions(),
                )
            }
        }
        composeRule.assertAccessible("PtyTerminalWithPasteBar")
    }

    @Test
    fun newTabSheetMeetsAccessibilityRequirements() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NewTabSheetContent(
                    agents =
                        listOf(
                            AvailableAgentInfo(
                                type = AgentKind.Claude,
                                name = "Claude",
                                label = "Claude",
                                available = true,
                            ),
                            AvailableAgentInfo(
                                type = AgentKind.Codex,
                                name = "Codex",
                                label = "Codex",
                                available = true,
                            ),
                            AvailableAgentInfo(
                                type = AgentKind.Shell,
                                name = "Shell",
                                label = "Shell",
                                available = true,
                            ),
                        ),
                    defaultCwd = "/home/user/project",
                    canCreateTab = true,
                    onLoadDirectories = {
                        Result.success(FsListResponse(path = "/home/user", exists = true))
                    },
                    onCreate = { _, _, _, _, _, _, _ -> },
                )
            }
        }
        composeRule.assertAccessible("NewTabSheetContent")
    }
}
