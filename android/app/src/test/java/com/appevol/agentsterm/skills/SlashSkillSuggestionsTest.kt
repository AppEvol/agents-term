package com.appevol.agentsterm.skills

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ArtifactCapabilities
import com.appevol.agentsterm.data.AttachmentLimits
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.data.MessageSkillInput
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SkillsCapabilities
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.isShell
import com.appevol.agentsterm.skills.browser.BrowserSkill
import com.appevol.agentsterm.skills.htmlartifacts.HtmlArtifactsSkill
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class SlashSkillSuggestionsTest {

    @get:Rule val composeRule = createComposeRule()

    private class FakeSkill(override val id: String, override val name: String) : BuiltInSkill {
        override val subtitle: String = "About $name"
        override val icon: ImageVector = AppIcons.Code
        override val instructions: String = "Do $name"
    }

    private val htmlArtifacts = FakeSkill("html-artifacts", "HTML Artifacts")
    private val deepResearch = FakeSkill("deep-research", "Deep Research")
    private val importMemory = FakeSkill("import-memory", "Import Memory")
    private val fakeSkills = listOf(deepResearch, htmlArtifacts, importMemory)

    private val fullServerInfo =
        ServerInfo(
            attachments = AttachmentLimits(),
            artifacts = ArtifactCapabilities(),
            skills = SkillsCapabilities(),
        )

    private val agentTab =
        TabRecord(
            id = "tab_1",
            title = "Claude · app",
            agent = AgentKind.Claude,
            cwd = "/home/ned/app",
        )
    private val shellTab =
        TabRecord(
            id = "tab_sh",
            title = "Shell · app",
            agent = AgentKind.Shell,
            cwd = "/home/ned/app",
        )

    private fun ids(query: String) = matchSlashSkills(query, fakeSkills).map { it.id }

    @Test
    fun slashQueryIsOnlyALeadingSlashAndPartialName() {
        assertEquals("", slashSkillQuery("/"))
        assertEquals("artif", slashSkillQuery("/artif"))
        assertEquals("html-a", slashSkillQuery("/HTML-a"))

        assertNull(slashSkillQuery(""))
        assertNull(slashSkillQuery("artif"))
        assertNull(slashSkillQuery(" /artif"))
        assertNull(slashSkillQuery("/artif "))
        assertNull(slashSkillQuery("/artif build a page"))
        assertNull(slashSkillQuery("/home/ned"))
        assertNull(slashSkillQuery("see src/main"))
        assertNull(slashSkillQuery("/" + "a".repeat(65)))
    }

    @Test
    fun emptyQueryListsEverySkillInRegistryOrder() {
        assertEquals(listOf("deep-research", "html-artifacts", "import-memory"), ids(""))
    }

    @Test
    fun fuzzyQueriesFindSkillsByPartialAndScatteredLetters() {
        // A word inside the id, not its start.
        assertEquals(listOf("html-artifacts"), ids("artif"))
        // Start of the id, any case, with or without the separator.
        assertEquals(listOf("html-artifacts"), ids("html"))
        assertEquals(listOf("html-artifacts"), ids("HTML-Art"))
        assertEquals(listOf("html-artifacts"), ids("htmlart"))
        // Middle of a word.
        assertEquals(listOf("html-artifacts"), ids("tifac"))
        // Scattered letters in order.
        assertEquals(listOf("html-artifacts"), ids("hta"))
        assertEquals(listOf("deep-research"), ids("dprs"))
        // Letters out of order, or not there at all, match nothing.
        assertEquals(emptyList<String>(), ids("zzz"))
        assertEquals(emptyList<String>(), ids("factsarti"))
        assertEquals(emptyList<String>(), ids("-"))
    }

    @Test
    fun betterMatchesRankFirst() {
        // "mem": start of a word in import-memory; nothing else has it.
        assertEquals(listOf("import-memory"), ids("mem"))
        // "re": word start in deep-research, scattered in the others that have r…e.
        assertEquals("deep-research", ids("re").first())
        // "i": prefix of import-memory beats a mid-word "i" in html-artifacts.
        assertEquals(listOf("import-memory", "html-artifacts"), ids("i"))
        // "m": word start (import-memory) beats mid-word (html-artifacts).
        assertEquals(listOf("import-memory", "html-artifacts"), ids("m"))
    }

    private fun composerText(): String =
        composeRule
            .onNodeWithTag("composer_input")
            .fetchSemanticsNode()
            .config[SemanticsProperties.EditableText]
            .text

    private fun setChat(
        controller: SkillController,
        serverInfo: ServerInfo? = fullServerInfo,
        desktopStatus: DesktopStatus = DesktopStatus(state = DesktopState.STOPPED),
        tabProvider: () -> TabRecord = { agentTab },
        onSend: (String, List<MessageSkillInput>) -> Unit = { _, _ -> },
    ) {
        composeRule.setContent {
            AgentsTermTheme {
                val tab = tabProvider()
                val activeByTab by controller.activeIdsByTab.collectAsState()
                ChatWorkspace(
                    tab = tab,
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    skills =
                        if (tab.agent.isShell) {
                            null
                        } else {
                            ComposerSkills(
                                allSkills = SkillRegistry.all,
                                active = SkillRegistry.resolveAll(activeByTab[tab.id].orEmpty()),
                                serverInfo = serverInfo,
                                desktopStatus = desktopStatus,
                                onToggle = { controller.toggle(tab.id, it) },
                                onRemove = { controller.remove(tab.id, it) },
                            )
                        },
                    actions =
                        ChatWorkspaceActions(
                            onSendMessage = { text ->
                                onSend(
                                    text,
                                    controller.takeActivePayloads(
                                        tab.id,
                                        serverInfo,
                                        desktopStatus,
                                    ),
                                )
                            },
                        ),
                )
            }
        }
    }

    @Test
    fun typingSlashListsSkillsAndPickingOneAttachesItAndClearsTheQuery() {
        val controller = SkillController()
        val sent = mutableListOf<Pair<String, List<MessageSkillInput>>>()
        setChat(controller, onSend = { text, skills -> sent += text to skills })

        composeRule.onAllNodesWithTag("slash_skill_suggestions").assertCountEquals(0)

        // A bare slash lists the skills by their slash name, with the description below.
        composeRule.onNodeWithTag("composer_input").performTextInput("/")
        composeRule.onNodeWithTag("slash_skill_suggestions").assertIsDisplayed()
        composeRule.onNodeWithText("/html-artifacts", useUnmergedTree = true).assertIsDisplayed()
        composeRule
            .onNodeWithText(HtmlArtifactsSkill.subtitle, useUnmergedTree = true)
            .assertIsDisplayed()

        // A fuzzy query keeps the match on screen.
        composeRule.onNodeWithTag("composer_input").performTextReplacement("/artif")
        composeRule.onNodeWithTag("slash_skill_html-artifacts").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        // The skill is now a chip, the typed query is gone, and so is the list.
        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()
        assertEquals("", composerText())
        composeRule.onAllNodesWithTag("slash_skill_suggestions").assertCountEquals(0)

        // The next message carries the skill.
        composeRule.onNodeWithTag("composer_input").performTextInput("Build a timer")
        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals(listOf("Build a timer" to listOf(HtmlArtifactsSkill.toWirePayload())), sent)
    }

    @Test
    fun pickingAnAlreadyAttachedSkillKeepsItAttached() {
        val controller = SkillController()
        setChat(controller)
        controller.toggle(agentTab.id, HtmlArtifactsSkill.id)

        composeRule.onNodeWithTag("composer_input").performTextInput("/html")
        composeRule.onNodeWithTag("slash_skill_html-artifacts").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("active_skill_chip_html-artifacts").assertIsDisplayed()
        assertEquals("", composerText())
    }

    @Test
    fun textThatIsNotASkillQueryShowsNoSuggestionsAndIsSentAsTyped() {
        val controller = SkillController()
        val sent = mutableListOf<Pair<String, List<MessageSkillInput>>>()
        setChat(controller, onSend = { text, skills -> sent += text to skills })

        for (text in listOf("/zzz", "/home/ned", "/html build a page", "see src/main")) {
            composeRule.onNodeWithTag("composer_input").performTextReplacement(text)
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("slash_skill_suggestions").assertCountEquals(0)
        }

        // An agent's own slash command passes through untouched.
        composeRule.onNodeWithTag("composer_input").performTextReplacement("/compact")
        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals(listOf("/compact" to emptyList<MessageSkillInput>()), sent)
    }

    @Test
    fun shellTabsShowNoSuggestions() {
        var tab by mutableStateOf(shellTab)
        setChat(SkillController(), tabProvider = { tab })

        composeRule.onNodeWithTag("composer_input").performTextInput("/")
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("slash_skill_suggestions").assertCountEquals(0)

        tab = agentTab
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("composer_input").performTextReplacement("/")
        composeRule.onNodeWithTag("slash_skill_suggestions").assertIsDisplayed()
    }

    @Test
    fun skillIsListedButCannotBePickedBeforeADaemonIsConnected() {
        val controller = SkillController()
        setChat(controller, serverInfo = null)

        composeRule.onNodeWithTag("composer_input").performTextInput("/artif")
        composeRule.onNodeWithTag("slash_skill_html-artifacts").assertIsNotEnabled().performClick()
        composeRule
            .onNodeWithText("Update daemon to use", useUnmergedTree = true)
            .assertIsDisplayed()

        assertTrue(controller.activeSkills(agentTab.id).isEmpty())
        assertEquals("/artif", composerText())
    }

    @Test
    fun browserSlashSuggestionAttachesWhenAvailableAndDisablesWhenDesktopUnavailable() {
        val controller = SkillController()
        val sent = mutableListOf<Pair<String, List<MessageSkillInput>>>()
        setChat(
            controller,
            desktopStatus = DesktopStatus(state = DesktopState.STOPPED),
            onSend = { text, skills -> sent += text to skills },
        )

        composeRule.onNodeWithTag("composer_input").performTextInput("/bro")
        composeRule.onNodeWithTag("slash_skill_browser").assertIsDisplayed().performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("active_skill_chip_browser").assertIsDisplayed()
        assertEquals("", composerText())

        composeRule.onNodeWithTag("composer_input").performTextInput("Check Hacker News")
        composeRule.onNodeWithTag("send_button").performClick()
        assertEquals(listOf("Check Hacker News" to listOf(BrowserSkill.toWirePayload())), sent)
    }

    @Test
    fun browserSlashSuggestionShowsUnavailableHintWhenDesktopIsMissing() {
        val controller = SkillController()
        val detail = "Install tigervnc-standalone-server"
        setChat(
            controller,
            desktopStatus = DesktopStatus(state = DesktopState.UNAVAILABLE, detail = detail),
        )

        composeRule.onNodeWithTag("composer_input").performTextInput("/browser")
        composeRule.onNodeWithTag("slash_skill_browser").assertIsNotEnabled().performClick()
        composeRule.onNodeWithText(detail, useUnmergedTree = true).assertIsDisplayed()

        assertTrue(controller.activeSkills(agentTab.id).isEmpty())
        assertEquals("/browser", composerText())
    }
}
