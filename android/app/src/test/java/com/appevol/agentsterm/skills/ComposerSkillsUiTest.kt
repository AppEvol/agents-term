package com.appevol.agentsterm.skills

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ArtifactCapabilities
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSkill
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SkillsCapabilities
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.skills.browser.BrowserSkill
import com.appevol.agentsterm.skills.htmlartifacts.HtmlArtifactsSkill
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.chat.ComposerAttachments
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class ComposerSkillsUiTest {

    @get:Rule val composeRule = createComposeRule()

    private val fullServerInfo =
        ServerInfo(
            attachments = AttachmentLimits(),
            artifacts = ArtifactCapabilities(),
            skills = SkillsCapabilities(),
        )

    private val agentTab1 =
        TabRecord(
            id = "tab_1",
            title = "Claude · app",
            agent = AgentKind.Claude,
            cwd = "/home/ned/app",
        )
    private val agentTab2 =
        TabRecord(
            id = "tab_2",
            title = "Codex · api",
            agent = AgentKind.Codex,
            cwd = "/home/ned/api",
        )
    private val shellTab =
        TabRecord(
            id = "tab_sh",
            title = "Shell · app",
            agent = AgentKind.Shell,
            cwd = "/home/ned/app",
        )

    private fun composerAttachments() =
        ComposerAttachments(
            limits = AttachmentLimits(),
            pending = emptyList(),
            onAttach = {},
            onRemove = {},
        )

    @Test
    fun plusMenuShowsCameraPhotosAndSkillsWithoutFilesStubAndHidesOnShellTab() {
        var currentTab by mutableStateOf(agentTab1)
        val controller = SkillController()

        composeRule.setContent {
            AgentsTermTheme {
                val activeByTab by controller.activeIdsByTab.collectAsState()
                val isShell = currentTab.agent.isShell
                val skills =
                    if (isShell) {
                        null
                    } else {
                        ComposerSkills(
                            allSkills = SkillRegistry.all,
                            active = SkillRegistry.resolveAll(activeByTab[currentTab.id].orEmpty()),
                            serverInfo = fullServerInfo,
                            onToggle = { controller.toggle(currentTab.id, it) },
                            onRemove = { controller.remove(currentTab.id, it) },
                        )
                    }
                ChatWorkspace(
                    tab = currentTab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    attachments = if (isShell) null else composerAttachments(),
                    skills = skills,
                )
            }
        }

        composeRule.onNodeWithTag("composer_plus_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("composer_plus_menu").assertIsDisplayed()
        composeRule.onNodeWithTag("attach_camera").assertIsDisplayed()
        composeRule.onNodeWithText("Camera").assertIsDisplayed()
        composeRule.onNodeWithTag("attach_photos").assertIsDisplayed()
        composeRule.onNodeWithText("Photos & videos").assertIsDisplayed()
        composeRule.onNodeWithTag("attach_files").assertIsDisplayed()
        composeRule.onNodeWithText("Files").assertIsDisplayed()
        composeRule.onNodeWithTag("composer_menu_skills").assertIsDisplayed()
        composeRule.onNodeWithText("Skills").assertIsDisplayed()

        // Switching to a shell tab hides `+` completely.
        currentTab = shellTab
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("composer_plus_button").assertCountEquals(0)
    }

    @Test
    fun plusMenuShowsSkillsOnlyWhenImageAttachmentsAreUnavailable() {
        val controller = SkillController()
        composeRule.setContent {
            AgentsTermTheme {
                val activeByTab by controller.activeIdsByTab.collectAsState()
                ChatWorkspace(
                    tab = agentTab1,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    attachments = null,
                    skills =
                        ComposerSkills(
                            allSkills = SkillRegistry.all,
                            active = SkillRegistry.resolveAll(activeByTab[agentTab1.id].orEmpty()),
                            serverInfo = fullServerInfo,
                            onToggle = { controller.toggle(agentTab1.id, it) },
                            onRemove = { controller.remove(agentTab1.id, it) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("composer_plus_button").performClick()
        composeRule.onNodeWithTag("composer_menu_skills").assertIsDisplayed()
        composeRule.onAllNodesWithTag("attach_camera").assertCountEquals(0)
        composeRule.onAllNodesWithTag("attach_photos").assertCountEquals(0)
        composeRule.onAllNodesWithTag("attach_files").assertCountEquals(0)
    }

    @Test
    fun skillsSheetDisablesSkillsWithHintBeforeADaemonIsConnected() {
        val controller = SkillController()
        composeRule.setContent {
            AgentsTermTheme {
                val activeByTab by controller.activeIdsByTab.collectAsState()
                ChatWorkspace(
                    tab = agentTab1,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    skills =
                        ComposerSkills(
                            allSkills = SkillRegistry.all,
                            active =
                                SkillRegistry.resolveAll(activeByTab[agentTab1.id].orEmpty())
                                    .filter { it.isAvailable(null) },
                            serverInfo = null,
                            onToggle = { controller.toggle(agentTab1.id, it) },
                            onRemove = { controller.remove(agentTab1.id, it) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("composer_plus_button").performClick()
        composeRule.onNodeWithTag("composer_menu_skills").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("skills_picker_sheet").assertIsDisplayed()
        composeRule
            .onNodeWithTag("skill_option_html-artifacts")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertIsNotSelected()
        composeRule
            .onNodeWithTag("skill_unavailable_html-artifacts", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Update daemon to use")
        composeRule
            .onNodeWithTag("skill_option_browser")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertIsNotSelected()
        composeRule
            .onNodeWithTag("skill_unavailable_browser", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("Update daemon to use")

        // Tapping a disabled skill does not activate it.
        composeRule.onNodeWithTag("skill_option_html-artifacts").performClick()
        assertTrue(controller.activeSkills(agentTab1.id).isEmpty())
    }

    @Test
    fun browserSkillShowsDesktopUnavailableDetailAndEnablesWhenDesktopIsSupported() {
        val controller = SkillController()
        val unavailableDetail = "Install tigervnc-standalone-server on the VM."
        var desktopStatus by
            mutableStateOf(
                DesktopStatus(state = DesktopState.UNAVAILABLE, detail = unavailableDetail),
            )
        composeRule.setContent {
            AgentsTermTheme {
                val activeByTab by controller.activeIdsByTab.collectAsState()
                ChatWorkspace(
                    tab = agentTab1,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    skills =
                        ComposerSkills(
                            allSkills = SkillRegistry.all,
                            active =
                                SkillRegistry.resolveAll(activeByTab[agentTab1.id].orEmpty())
                                    .filter { it.isAvailable(fullServerInfo, desktopStatus) },
                            serverInfo = fullServerInfo,
                            desktopStatus = desktopStatus,
                            onToggle = { controller.toggle(agentTab1.id, it) },
                            onRemove = { controller.remove(agentTab1.id, it) },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("composer_plus_button").performClick()
        composeRule.onNodeWithTag("composer_menu_skills").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("skill_option_html-artifacts").assertIsEnabled()
        composeRule.onNodeWithTag("skill_option_browser").assertIsDisplayed().assertIsNotEnabled()
        composeRule
            .onNodeWithTag("skill_unavailable_browser", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals(unavailableDetail)

        desktopStatus = DesktopStatus(state = DesktopState.STOPPED)
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("skill_option_browser").assertIsEnabled().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("active_skill_chip_browser").assertIsDisplayed()
        assertEquals(listOf(BrowserSkill), controller.activeSkills(agentTab1.id))
    }

    @Test
    fun selectingSkillShowsRemovableChipAndTogglingAgainRemovesIt() {
        val controller = SkillController()
        composeRule.setContent {
            AgentsTermTheme {
                val activeByTab by controller.activeIdsByTab.collectAsState()
                ChatWorkspace(
                    tab = agentTab1,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    skills =
                        ComposerSkills(
                            allSkills = SkillRegistry.all,
                            active = SkillRegistry.resolveAll(activeByTab[agentTab1.id].orEmpty()),
                            serverInfo = fullServerInfo,
                            onToggle = { controller.toggle(agentTab1.id, it) },
                            onRemove = { controller.remove(agentTab1.id, it) },
                        ),
                )
            }
        }

        // Open Skills sheet and enable HTML Artifacts
        composeRule.onNodeWithTag("composer_plus_button").performClick()
        composeRule.onNodeWithTag("composer_menu_skills").performClick()
        composeRule.waitForIdle()
        composeRule
            .onNodeWithTag("skill_option_html-artifacts")
            .assertIsEnabled()
            .assertIsNotSelected()
            .performClick()
        composeRule.waitForIdle()

        // Chip appears in composer
        composeRule.onNodeWithTag("active_skills_row").assertIsDisplayed()
        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()
        composeRule.onNodeWithText("HTML Artifacts").assertIsDisplayed()

        // Re-opening Skills sheet shows it selected, and tapping toggles it off
        composeRule.onNodeWithTag("composer_plus_button").performClick()
        composeRule.onNodeWithTag("composer_menu_skills").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("skill_option_html-artifacts").assertIsSelected().performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("active_skill_chip_html-artifacts").assertCountEquals(0)

        // Enable again and remove via chip × button
        composeRule.onNodeWithTag("composer_plus_button").performClick()
        composeRule.onNodeWithTag("composer_menu_skills").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("skill_option_html-artifacts").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("remove_skill_html-artifacts").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("active_skill_chip_html-artifacts").assertCountEquals(0)
    }

    private fun setStatefulSkillsChat(
        controller: SkillController,
        currentTabProvider: () -> TabRecord,
        onSend: (String, List<MessageSkillInput>) -> Unit = { _, _ -> },
        onInterrupt: (String?, List<MessageSkillInput>) -> Unit = { _, _ -> },
    ) {
        composeRule.setContent {
            AgentsTermTheme {
                val tab = currentTabProvider()
                val activeByTab by controller.activeIdsByTab.collectAsState()
                val skills =
                    remember(tab.id, activeByTab) {
                        ComposerSkills(
                            allSkills = SkillRegistry.all,
                            active = SkillRegistry.resolveAll(activeByTab[tab.id].orEmpty()),
                            serverInfo = fullServerInfo,
                            onToggle = { controller.toggle(tab.id, it) },
                            onRemove = { controller.remove(tab.id, it) },
                        )
                    }
                ChatWorkspace(
                    tab = tab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    skills = skills,
                    actions =
                        ChatWorkspaceActions(
                            onSendMessage = { text ->
                                onSend(text, controller.takeActivePayloads(tab.id, fullServerInfo))
                            },
                            onForceInterrupt = { text ->
                                val taken =
                                    if (!text.isNullOrBlank()) {
                                        controller.takeActivePayloads(tab.id, fullServerInfo)
                                    } else {
                                        emptyList()
                                    }
                                onInterrupt(text, taken)
                            },
                        ),
                )
            }
        }
    }

    @Test
    fun sendingAndInterruptingAutoClearActiveSkillsForNextMessageOnly() {
        val controller = SkillController()
        var currentTab by mutableStateOf(agentTab1)
        val sentPayloads = mutableListOf<Pair<String, List<MessageSkillInput>>>()
        val interruptPayloads = mutableListOf<Pair<String?, List<MessageSkillInput>>>()

        setStatefulSkillsChat(
            controller = controller,
            currentTabProvider = { currentTab },
            onSend = { text, skills -> sentPayloads += text to skills },
            onInterrupt = { text, skills -> interruptPayloads += text to skills },
        )

        controller.toggle(agentTab1.id, HtmlArtifactsSkill.id)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()

        // Empty idle composer hides send in favor of voice input, leaving the skill chip intact
        composeRule.onAllNodesWithTag("send_button").assertCountEquals(0)
        composeRule.onNodeWithTag("voice_input_button").assertIsDisplayed()
        assertTrue(sentPayloads.isEmpty())
        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()

        // Typing and sending attaches the skill and immediately clears the chip
        composeRule.onNodeWithTag("composer_input").performTextInput("Build a Pomodoro timer")
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf("Build a Pomodoro timer" to listOf(HtmlArtifactsSkill.toWirePayload())),
            sentPayloads,
        )
        composeRule.onAllNodesWithTag("active_skill_chip_html-artifacts").assertCountEquals(0)

        // Next message has NO skill attached
        composeRule.onNodeWithTag("composer_input").performTextInput("Follow-up question")
        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals("Follow-up question" to emptyList<MessageSkillInput>(), sentPayloads[1])

        // Interrupt-send while working also attaches and clears the skill
        currentTab = agentTab1.copy(status = TabStatus.WORKING)
        controller.toggle(agentTab1.id, HtmlArtifactsSkill.id)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_input").performTextInput("Urgent dashboard")
        composeRule
            .onNodeWithTag("send_button")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        composeRule.waitForIdle()
        val expectedInterrupt =
            listOf<Pair<String?, List<MessageSkillInput>>>(
                "Urgent dashboard" to listOf(HtmlArtifactsSkill.toWirePayload()),
            )
        assertEquals(expectedInterrupt, interruptPayloads)
        composeRule.onAllNodesWithTag("active_skill_chip_html-artifacts").assertCountEquals(0)
    }

    @Test
    fun switchingTabsPreservesPendingSkillChipsIndependently() {
        val controller = SkillController()
        var currentTab by mutableStateOf(agentTab1)
        val sentPayloads = mutableListOf<Pair<String, List<MessageSkillInput>>>()

        setStatefulSkillsChat(
            controller = controller,
            currentTabProvider = { currentTab },
            onSend = { text, skills -> sentPayloads += text to skills },
        )

        controller.toggle(agentTab1.id, HtmlArtifactsSkill.id)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()

        // Switch to tab_2: chip is NOT shown, and sending on tab_2 does not clear tab_1
        currentTab = agentTab2
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("active_skill_chip_html-artifacts").assertCountEquals(0)
        composeRule.onNodeWithTag("composer_input").performTextInput("Hello from tab 2")
        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals(listOf("Hello from tab 2" to emptyList<MessageSkillInput>()), sentPayloads)

        // Switch back to tab_1: chip is still intact
        currentTab = agentTab1
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()
    }

    @Test
    fun sentUserMessagesAndQueuedMessagesDisplaySkillPills() {
        val messages =
            listOf(
                ChatMessage(
                    id = "m_skill",
                    tabId = agentTab1.id,
                    role = MessageRole.USER,
                    text = "Build a budget calculator",
                    skills = listOf(MessageSkill(id = "html-artifacts", name = "HTML Artifacts")),
                ),
                ChatMessage(
                    id = "m_plain",
                    tabId = agentTab1.id,
                    role = MessageRole.USER,
                    text = "Explain how this works",
                ),
            )
        val queued =
            listOf(
                QueuedMessage(
                    id = "q_skill",
                    text = "Build an SVG editor",
                    skills = listOf(MessageSkill(id = "html-artifacts", name = "HTML Artifacts")),
                ),
                QueuedMessage(
                    id = "q_plain",
                    text = "Run tests",
                ),
            )

        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab = agentTab1.copy(status = TabStatus.WORKING, queuedMessages = queued),
                    messages = messages,
                    isLoading = false,
                    isConnected = true,
                )
            }
        }

        // User bubble skill pill
        composeRule.onNodeWithTag("message_skills_m_skill").assertIsDisplayed()
        composeRule.onNodeWithTag("message_skill_m_skill_html-artifacts").assertIsDisplayed()
        composeRule.onAllNodesWithTag("message_skills_m_plain").assertCountEquals(0)

        // Queued message skill pill
        composeRule.onNodeWithTag("queued_skills_q_skill").assertIsDisplayed()
        composeRule.onNodeWithTag("queued_skill_q_skill_html-artifacts").assertIsDisplayed()
        composeRule.onAllNodesWithTag("queued_skills_q_plain").assertCountEquals(0)
    }
}
