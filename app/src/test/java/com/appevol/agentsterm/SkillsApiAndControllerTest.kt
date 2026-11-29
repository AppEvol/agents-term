package com.appevol.agentsterm

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Code
import androidx.compose.ui.graphics.vector.ImageVector
import com.appevol.agentsterm.data.AgentsTermApiClient
import com.appevol.agentsterm.data.ArtifactCapabilities
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.InterruptTabRequest
import com.appevol.agentsterm.data.MessageSkillPayload
import com.appevol.agentsterm.data.MessageSkillRef
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.SendMessageRequest
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.SkillCapabilities
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.skills.BuiltInSkill
import com.appevol.agentsterm.skills.SkillController
import com.appevol.agentsterm.skills.SkillRegistry
import com.appevol.agentsterm.skills.htmlartifacts.HtmlArtifactsSkill
import com.appevol.agentsterm.skills.skillsEnabledForTab
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Unit tests for built-in skills registry, controller, capability checks, and wire format. */
class SkillsApiAndControllerTest {

    private val server = MockWebServer()
    private val api = AgentsTermApiClient()
    private lateinit var config: ConnectionConfig

    @Before
    fun setUp() {
        server.start()
        config =
            ConnectionConfig(host = server.hostName, port = server.port, token = "secret-token")
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun fakeSkill(
        id: String,
        name: String = id,
        available: (ServerInfo?) -> Boolean = { true },
    ): BuiltInSkill =
        object : BuiltInSkill {
            override val id: String = id
            override val name: String = name
            override val subtitle: String = "Subtitle for $name"
            override val icon: ImageVector = Icons.Rounded.Code
            override val instructions: String = "Instructions for $name"

            override fun isAvailable(serverInfo: ServerInfo?): Boolean = available(serverInfo)
        }

    @Test
    fun registryContainsHtmlArtifactsAndAllSkillsSatisfyDaemonWireBounds() {
        assertTrue(SkillRegistry.all.isNotEmpty())
        assertEquals(HtmlArtifactsSkill, SkillRegistry.byId("html-artifacts"))
        assertNull(SkillRegistry.byId("non-existent"))

        val ids = HashSet<String>()
        for (skill in SkillRegistry.all) {
            assertTrue("Duplicate skill id: ${skill.id}", ids.add(skill.id))
            assertTrue("Invalid skill id '${skill.id}'", BuiltInSkill.ID_REGEX.matches(skill.id))
            val trimmedName = skill.name.trim()
            assertTrue("Skill name must be non-empty", trimmedName.isNotEmpty())
            assertTrue(
                "Skill name exceeds max length",
                trimmedName.length <= BuiltInSkill.MAX_NAME_CHARS,
            )
            assertFalse(
                "Skill name must not contain control chars",
                trimmedName.any { it.isISOControl() },
            )
            val trimmedInstructions = skill.instructions.trim()
            assertTrue("Skill instructions must be non-empty", trimmedInstructions.isNotEmpty())
            assertTrue(
                "Skill instructions exceed 16 KB daemon limit",
                skill.instructions.toByteArray(Charsets.UTF_8).size <=
                    SkillCapabilities.DEFAULT_MAX_SKILL_INSTRUCTION_BYTES,
            )
        }
    }

    @Test
    fun htmlArtifactsSkillDefinesPromptGuidanceAndCapabilityRequirements() {
        assertEquals("html-artifacts", HtmlArtifactsSkill.id)
        assertEquals("HTML Artifacts", HtmlArtifactsSkill.name)
        assertEquals(
            "Create an interactive web page you can preview and share",
            HtmlArtifactsSkill.subtitle,
        )
        assertTrue(HtmlArtifactsSkill.instructions.contains("agentsterm-daemon artifact create"))
        assertTrue(HtmlArtifactsSkill.instructions.contains("\$AGENTSTERM_TAB_ID"))
        assertTrue(HtmlArtifactsSkill.instructions.contains("\$AGENTSTERM_MESSAGE_ID"))
        assertTrue(HtmlArtifactsSkill.instructions.contains(".html"))

        val fullDaemon =
            ServerInfo(
                artifacts = ArtifactCapabilities(),
                skills = SkillCapabilities(),
            )
        val artifactsOnlyDaemon = ServerInfo(artifacts = ArtifactCapabilities(), skills = null)
        val skillsOnlyDaemon = ServerInfo(artifacts = null, skills = SkillCapabilities())
        val legacyDaemon = ServerInfo(artifacts = null, skills = null)

        assertTrue(HtmlArtifactsSkill.isAvailable(fullDaemon))
        assertFalse(HtmlArtifactsSkill.isAvailable(artifactsOnlyDaemon))
        assertFalse(HtmlArtifactsSkill.isAvailable(skillsOnlyDaemon))
        assertFalse(HtmlArtifactsSkill.isAvailable(legacyDaemon))
        assertFalse(HtmlArtifactsSkill.isAvailable(null))
    }

    @Test
    fun skillsAreEnabledOnlyOnAgentTabs() {
        val claudeTab = TabRecord(id = "t1", title = "Claude", agent = "claude", cwd = "/home")
        val agyTab = claudeTab.copy(id = "t2", agent = "agy")
        val shellTab = claudeTab.copy(id = "t3", agent = "shell")

        assertTrue(skillsEnabledForTab(claudeTab))
        assertTrue(skillsEnabledForTab(agyTab))
        assertFalse(skillsEnabledForTab(shellTab))
        assertFalse(skillsEnabledForTab(null))
    }

    @Test
    fun controllerTogglesEnforcesLimitsIsolatesTabsAndClearsOnConsume() {
        val s1 = fakeSkill("skill-one", "Skill One")
        val s2 = fakeSkill("skill-two", "Skill Two")
        val s3 = fakeSkill("skill-three", "Skill Three")
        val limitHits = mutableListOf<Int>()
        val controller =
            SkillController(
                registry = listOf(s1, s2, s3),
                onLimitReached = { limitHits += it },
            )

        // Toggle on & off on tab_1
        assertTrue(controller.toggle("tab_1", "skill-one", maxPerMessage = 2))
        assertEquals(listOf(s1), controller.activeSkills("tab_1"))
        assertFalse(controller.toggle("tab_1", "skill-one", maxPerMessage = 2))
        assertTrue(controller.activeSkills("tab_1").isEmpty())

        // Unknown skill is ignored
        assertFalse(controller.toggle("tab_1", "unknown-skill"))

        // Per-tab isolation & max limit enforcement
        assertTrue(controller.toggle("tab_1", "skill-one", maxPerMessage = 2))
        assertTrue(controller.toggle("tab_1", "skill-two", maxPerMessage = 2))
        assertFalse(controller.toggle("tab_1", "skill-three", maxPerMessage = 2))
        assertEquals(listOf(2), limitHits)
        assertTrue(controller.toggle("tab_2", "skill-three", maxPerMessage = 2))

        assertEquals(listOf(s1, s2), controller.activeSkills("tab_1"))
        assertEquals(listOf(s3), controller.activeSkills("tab_2"))

        // Next-message-only consume clears tab_1 while leaving tab_2 intact
        val consumed = controller.takeActive("tab_1")
        assertEquals(listOf(s1, s2), consumed)
        assertTrue(controller.activeSkills("tab_1").isEmpty())
        assertTrue(controller.takeActive("tab_1").isEmpty())
        assertEquals(listOf(s3), controller.activeSkills("tab_2"))

        // Remove and clear work per tab
        controller.remove("tab_2", "skill-three")
        assertTrue(controller.activeSkills("tab_2").isEmpty())
        controller.toggle("tab_2", "skill-one")
        controller.clear("tab_2")
        assertTrue(controller.activeSkills("tab_2").isEmpty())
    }

    @Test
    fun takeActiveFiltersUnavailableSkillsAndRespectsServerCap() {
        val available = fakeSkill("ok-skill", "OK", available = { true })
        val second = fakeSkill("second-skill", "Second", available = { true })
        val gated = fakeSkill("gated-skill", "Gated", available = { it?.supportsArtifacts == true })
        val controller = SkillController(registry = listOf(available, second, gated))

        controller.toggle("tab_1", "gated-skill")
        controller.toggle("tab_1", "ok-skill")
        controller.toggle("tab_1", "second-skill")

        val serverInfo =
            ServerInfo(
                artifacts = null,
                skills = SkillCapabilities(maxPerMessage = 1, maxInstructionBytes = 16_384),
            )
        val taken = controller.takeActive("tab_1", serverInfo)
        assertEquals(listOf(available), taken)
        assertTrue(controller.activeSkills("tab_1").isEmpty())
    }

    @Test
    fun sendMessageAndInterruptSerializeSkillsOnlyWhenPresent() = runBlocking {
        server.enqueue(MockResponse().setBody("""{"queued":false}"""))
        server.enqueue(MockResponse().setBody("""{"queued":false}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))
        server.enqueue(MockResponse().setBody("""{"ok":true}"""))

        val payload = HtmlArtifactsSkill.toWirePayload()
        api.sendMessage(config, "tab_9", "Build a timer", skills = listOf(payload))
        api.sendMessage(config, "tab_9", "Plain prompt")
        api.interruptTab(
            config,
            "tab_9",
            processQueue = true,
            text = "Switch to chart",
            skills = listOf(payload),
        )
        api.interruptTab(config, "tab_9", processQueue = false)

        val withSkillBody = server.takeRequest().body.readUtf8()
        val decodedSend = decodeAgentsTermJson<SendMessageRequest>(withSkillBody)
        assertEquals("Build a timer", decodedSend.text)
        assertEquals(listOf(payload), decodedSend.skills)

        val plainSendBody = server.takeRequest().body.readUtf8()
        assertFalse(
            "Empty skills must be omitted from JSON: $plainSendBody",
            "skills" in plainSendBody,
        )

        val interruptWithSkillBody = server.takeRequest().body.readUtf8()
        val decodedInterrupt = decodeAgentsTermJson<InterruptTabRequest>(interruptWithSkillBody)
        assertEquals("Switch to chart", decodedInterrupt.text)
        assertEquals(listOf(payload), decodedInterrupt.skills)

        val plainInterruptBody = server.takeRequest().body.readUtf8()
        assertFalse(
            "Empty skills must be omitted from interrupt JSON: $plainInterruptBody",
            "skills" in plainInterruptBody,
        )
    }

    @Test
    fun decodesServerInfoCapabilitiesAndMessageQueueSkillBadges() {
        val infoWithSkills =
            decodeAgentsTermJson<ServerInfo>(
                """{"version":"0.3.0","artifacts":{"maxBytes":2097152,"maxPerTab":50},""" +
                    """"skills":{"maxPerMessage":5,"maxInstructionBytes":16384}}""",
            )
        assertTrue(infoWithSkills.supportsSkills)
        assertTrue(infoWithSkills.supportsArtifacts)
        assertEquals(5, infoWithSkills.skills?.maxPerMessage)
        assertEquals(16_384, infoWithSkills.skills?.maxInstructionBytes)

        val infoWithoutSkills = decodeAgentsTermJson<ServerInfo>("""{"version":"0.3.0"}""")
        assertFalse(infoWithoutSkills.supportsSkills)
        assertNull(infoWithoutSkills.skills)

        val msg =
            decodeAgentsTermJson<ChatMessage>(
                """{"id":"m1","tabId":"t1","role":"user","text":"Build a budget tracker",""" +
                    """"skills":[{"id":"html-artifacts","name":"HTML Artifacts"}]}""",
            )
        assertEquals(
            listOf(MessageSkillRef(id = "html-artifacts", name = "HTML Artifacts")),
            msg.skills,
        )

        val queued =
            decodeAgentsTermJson<QueuedMessage>(
                """{"id":"q1","text":"Make a flowchart","skills":[{"id":"html-artifacts","name":"HTML Artifacts"}]}""",
            )
        assertEquals(
            listOf(MessageSkillRef(id = "html-artifacts", name = "HTML Artifacts")),
            queued.skills,
        )

        val legacyMsg =
            decodeAgentsTermJson<ChatMessage>(
                """{"id":"m0","tabId":"t1","role":"user","text":"hi"}""",
            )
        assertTrue(legacyMsg.skills.isEmpty())
        assertNotNull(MessageSkillPayload("html-artifacts", "HTML Artifacts", "do it"))
    }
}
