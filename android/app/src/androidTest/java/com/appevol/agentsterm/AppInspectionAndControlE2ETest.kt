package com.appevol.agentsterm

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppInspectionAndControlE2ETest {

    @get:Rule(order = 0)
    val windowFocusDiagnostics = AgentsTermE2EHarness.windowFocusDiagnosticsRule()

    @get:Rule(order = 1) val composeRule = createEmptyComposeRule()

    private lateinit var harness: AgentsTermE2EHarness

    @Before
    fun setUp() {
        harness = AgentsTermE2EHarness(composeRule)
        harness.setUp()
    }

    @After
    fun tearDown() {
        harness.tearDown()
    }

    @Test
    fun settingsDebugSharingUploadsDumpToVmAndEnablesQuickBugButton() {
        val tab1 =
            TabRecord(
                id = "tab_1",
                title = "Antigravity · app",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(tab1))
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Antigravity · app")

        // Open Settings & Debug from overflow menu
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        harness
            .scrollSettingsTo("vm_connection", "settings_copy_setup_link_button")
            .assertIsDisplayed()

        // Enable Debug Sharing to VM and upload a dump with a note
        harness.scrollSettingsTo("debug_sharing", "debug_sharing_switch").performClick()
        harness
            .scrollSettingsTo("debug_sharing", "debug_note_input")
            .performTextInput("agy glitched on comment")
        harness.closeSoftKeyboard()
        harness
            .scrollSettingsTo("debug_sharing", "upload_debug_dump_button")
            .performSemanticsAction(SemanticsActions.OnClick)

        // Wait for VM upload confirmation card showing remote dump directory
        harness.waitForTag("last_uploaded_dump_card")
        composeRule
            .onNodeWithText("20261124_", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        assertTrue(activeDaemon.uploadedDebugDumps.any { it.note == "agy glitched on comment" })

        // Return to workspace and verify the quick TopAppBar Bug Report icon is visible and works
        composeRule.onNodeWithTag("settings_back_button").performClick()
        harness.waitForTag("top_debug_dump_button")
        composeRule.onNodeWithTag("top_debug_dump_button").performClick()
        harness.waitForTag("quick_debug_note_input")
        composeRule.onNodeWithTag("quick_debug_note_input").performTextInput("quick dump from chat")
        composeRule
            .onNodeWithTag("quick_debug_upload_confirm")
            .performSemanticsAction(SemanticsActions.OnClick)

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.uploadedDebugDumps.any { it.note == "quick dump from chat" }
        }
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun appStateReporterAnswersVmRequestsOnlyWhileUserAllowsInspection() {
        val tab1 =
            TabRecord(
                id = "tab_1",
                title = "Antigravity · app",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(tab1))
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Antigravity · app")

        // The app announces itself after the snapshot. Inspection is off by default and refused.
        composeRule.waitUntil(timeoutMillis = 10_000L) { activeDaemon.latestAppHello() != null }
        assertEquals(false, activeDaemon.latestAppHello()!!["enabled"])
        val refused = activeDaemon.requestAppState("state")
        assertEquals(false, refused["ok"])
        assertTrue((refused["error"] as String).contains("disabled"))

        // The user opts in from Settings: debug sharing, then "Allow VM agents to inspect the app".
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        harness.scrollSettingsTo("debug_sharing", "debug_sharing_switch").performClick()
        harness.scrollSettingsTo("debug_sharing", "debug_remote_inspection_switch").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.latestAppHello()?.get("enabled") == true
        }
        val commands = activeDaemon.latestAppHello()!!["commands"] as List<String>
        assertTrue(
            commands.containsAll(
                listOf("ping", "state", "logs", "logcat", "crash", "screenshot", "dump"),
            ),
        )

        // state: live UI + workspace, with the token reported only as a boolean.
        val state = activeDaemon.requestAppState("state")
        assertEquals(true, state["ok"])
        val result = state["result"] as Map<String, Any?>
        val ui = result["ui"] as Map<String, Any?>
        assertEquals("settings", ui["screen"])
        assertEquals(true, ui["appInForeground"])
        assertEquals(true, (ui["debugSettings"] as Map<String, Any?>)["remoteInspectionEnabled"])
        val workspace = result["workspace"] as Map<String, Any?>
        assertEquals("CONNECTED", workspace["connectionState"])
        assertEquals(true, workspace["hasToken"])
        assertEquals("tab_1", ((workspace["tabs"] as List<Map<String, Any?>>).single())["id"])

        // logs: the in-app event buffer, filterable by category.
        val logs = activeDaemon.requestAppState("logs", """{"categories":["ui"],"limit":50}""")
        val events = (logs["result"] as Map<String, Any?>)["events"] as List<Map<String, Any?>>
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it["category"] == "ui" })
        assertTrue(events.any { it["event"] == "debug_settings_updated" })

        // screenshot: a real PNG of the app window.
        val shot = activeDaemon.requestAppState("screenshot")
        assertEquals("screenshot failed: ${shot["error"]}", true, shot["ok"])
        val png =
            Base64.decode(
                (shot["result"] as Map<String, Any?>)["pngBase64"] as String,
                Base64.DEFAULT,
            )
        assertTrue("screenshot too small: ${png.size} bytes", png.size > 2_000)
        assertEquals(
            listOf(0x89, 'P'.code, 'N'.code, 'G'.code),
            png.take(4).map { it.toInt() and 0xFF },
        )
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        assertTrue(bitmap.width > 100 && bitmap.height > 100)

        assertEquals(
            false,
            (activeDaemon.requestAppState("crash")["result"] as Map<String, Any?>)["hasCrash"],
        )
        assertEquals(false, activeDaemon.requestAppState("bogus")["ok"])

        // Nothing the app sent may contain the bearer token.
        assertTrue(activeDaemon.receivedAppFrames.none { it.contains(activeDaemon.token) })

        // Turning the switch off takes effect immediately.
        harness.scrollSettingsTo("debug_sharing", "debug_remote_inspection_switch").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.latestAppHello()?.get("enabled") == false
        }
        assertEquals(false, activeDaemon.requestAppState("state")["ok"])
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun vmAgentDrivesTheAppOnceTheUserAllowsControl() {
        val tab1 =
            TabRecord(
                id = "tab_1",
                title = "Antigravity · app",
                agent = AgentKind.Agy,
                cwd = "/home/ci/projects",
                status = TabStatus.IDLE,
            )
        val activeDaemon = harness.startDaemon(initialTabs = listOf(tab1))
        harness.launchWithPairingUri(activeDaemon)
        harness.waitForText("Antigravity · app")

        fun agent(command: String, argsJson: String = "{}"): Map<String, Any?> =
            runAgentRpc(activeDaemon, command, argsJson)
        fun flattenTree(items: List<Map<String, Any?>>): List<Map<String, Any?>> {
            val out = mutableListOf<Map<String, Any?>>()
            fun visit(node: Map<String, Any?>) {
                out += node
                val children = node["children"] as? List<Map<String, Any?>> ?: return
                for (child in children) visit(child)
            }
            for (root in items) visit(root)
            return out
        }
        fun uiSnapshot(argsJson: String = "{}") = agent("ui", argsJson)
        fun nodes(argsJson: String = "{}") =
            flattenTree(uiSnapshot(argsJson)["roots"] as List<Map<String, Any?>>)
        fun screen() = (agent("state")["ui"] as Map<String, Any?>)["screen"]
        fun agentWaitsFor(what: String, condition: () -> Boolean) {
            try {
                composeRule.waitUntil(timeoutMillis = 10_000L) { condition() }
            } catch (e: ComposeTimeoutException) {
                throw AssertionError(
                    "Timed out waiting for $what. On screen: ${nodes().map { it["tag"] ?: it["text"] }}",
                    e,
                )
            }
        }
        fun agentTaps(tag: String): Map<String, Any?> {
            agentWaitsFor("'$tag' to tap") { nodes("""{"tag":"$tag"}""").isNotEmpty() }
            return agent("tap", """{"tag":"$tag"}""")
        }

        // The user allows inspection only: the agent can read the screen but not touch it.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        harness.scrollSettingsTo("debug_sharing", "debug_sharing_switch").performClick()
        harness.scrollSettingsTo("debug_sharing", "debug_remote_inspection_switch").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.latestAppHello()?.get("enabled") == true
        }
        assertEquals(false, activeDaemon.latestAppHello()!!["controlEnabled"])
        harness.scrollSettingsTo("debug_sharing", "debug_remote_control_switch")
        assertEquals(
            "on screen: ${nodes()}",
            "off",
            nodes("""{"tag":"debug_remote_control_switch"}""").singleOrNull()?.get("toggle"),
        )
        val refused = activeDaemon.requestAppState("key", """{"key":"back"}""")
        assertEquals(false, refused["ok"])
        assertTrue((refused["error"] as String).contains("Remote control is disabled"))
        assertEquals("settings", screen())

        // The user allows control too.
        harness.scrollSettingsTo("debug_sharing", "debug_remote_control_switch").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.latestAppHello()?.get("controlEnabled") == true
        }
        agentWaitsFor("the control switch to show on") {
            nodes("""{"tag":"debug_remote_control_switch"}""").singleOrNull()?.get("toggle") == "on"
        }
        assertTrue(
            (activeDaemon.latestAppHello()!!["commands"] as List<String>).containsAll(
                listOf("ui", "tap", "long_press", "swipe", "scroll", "type", "key"),
            ),
        )

        // Scroll the settings list back up, by dragging it.
        val scrolled = agent("scroll", """{"direction":"up"}""")
        assertEquals("activity", (scrolled["window"] as Map<String, Any?>)["type"])
        agentWaitsFor("the top of Settings") {
            nodes("""{"tag":"settings_back_button"}""").isNotEmpty()
        }

        // Back leaves Settings.
        assertEquals("navigated", agent("key", """{"key":"back"}""")["outcome"])
        agentWaitsFor("the workspace") { screen() == "workspace" }

        // Open the overflow menu. It is a separate window, and shows up in the UI tree and
        // screenshot.
        agentTaps("overflow_menu_button")
        agentWaitsFor("the overflow menu") { nodes("""{"tag":"menu_app_settings"}""").isNotEmpty() }
        val menuItem = nodes("""{"tag":"menu_app_settings"}""").single()
        assertTrue(
            "the menu item should be in a window above the Activity",
            (menuItem["window"] as Number).toInt() >= 1,
        )
        val shot = agent("screenshot")
        val png = Base64.decode(shot["pngBase64"] as String, Base64.DEFAULT)
        val bitmap = BitmapFactory.decodeByteArray(png, 0, png.size)
        val ui = uiSnapshot()
        assertEquals(
            "ui and screenshot share one coordinate space",
            bitmap.width,
            (ui["width"] as Number).toInt(),
        )
        assertEquals(bitmap.height, (ui["height"] as Number).toInt())
        val menuRoots = ui["roots"] as List<Map<String, Any?>>
        assertTrue("expected hierarchical roots in ui response", menuRoots.isNotEmpty())
        assertTrue(
            "expected activity window 0 to be obscured while popup menu is open",
            ((ui["obscuredWindows"] as? List<Number>)?.map { it.toInt() }.orEmpty()).contains(0),
        )

        // Back closes the menu and nothing else.
        assertEquals("dismissed", agent("key", """{"key":"back"}""")["outcome"])
        agentWaitsFor("the menu to close") { nodes("""{"tag":"menu_app_settings"}""").isEmpty() }
        assertEquals("workspace", screen())

        // Open NewTabSheet with post-action uiDiff (no screenshot needed), verify active-modal
        // filtering, target by node --id, and dismiss the ModalBottomSheet cleanly with key back.
        val openedSheet =
            agent("tap", """{"tag":"quick_tab_new_button","after":"diff","settleMs":600}""")
        val openDiff = openedSheet["uiDiff"] as Map<String, Any?>
        assertEquals(true, openDiff["changed"])
        agentWaitsFor("NewTabSheet modal") { nodes("""{"tag":"new_tab_sheet"}""").isNotEmpty() }
        val sheetUi = uiSnapshot()
        assertEquals("new_tab", sheetUi["activeModal"])
        assertEquals("workspace", sheetUi["screen"])
        val sheetRoots = sheetUi["roots"] as List<Map<String, Any?>>
        assertTrue(
            "expected nested children inside hierarchical roots",
            flattenTree(sheetRoots).any { (it["children"] as? List<*>)?.isNotEmpty() == true },
        )
        assertTrue(
            "expected window 0 to be obscured while NewTabSheet is open",
            ((sheetUi["obscuredWindows"] as? List<Number>)?.map { it.toInt() }.orEmpty()).contains(
                0,
            ),
        )
        assertTrue(
            "background composer should be filtered out by default while modal is open",
            nodes("""{"tag":"composer_input"}""").isEmpty(),
        )
        assertTrue(
            "allWindows=true should still expose obscured background composer",
            nodes("""{"tag":"composer_input","allWindows":true}""").isNotEmpty(),
        )

        // Target agent_option_shell by its numeric node id and inspect post-action uiDiff.
        val shellOption = nodes("""{"tag":"agent_option_shell"}""").single()
        assertEquals(false, shellOption["selected"])
        val shellOptionId = (shellOption["id"] as Number).toInt()
        val selectedShell = agent("tap", """{"id":$shellOptionId,"after":"diff","settleMs":300}""")
        assertEquals(true, (selectedShell["uiDiff"] as Map<String, Any?>)["changed"])
        agentWaitsFor("agent_option_shell selected=true") {
            nodes("""{"tag":"agent_option_shell"}""").singleOrNull()?.get("selected") == true
        }

        // Key back reliably dismisses Compose ModalBottomSheet via OnBackPressedDispatcher.
        val dismissedSheet = agent("key", """{"key":"back","after":"diff","settleMs":600}""")
        assertEquals("dismissed", dismissedSheet["outcome"])
        assertEquals(true, (dismissedSheet["uiDiff"] as Map<String, Any?>)["changed"])
        agentWaitsFor("NewTabSheet to close") { nodes("""{"tag":"new_tab_sheet"}""").isEmpty() }
        assertEquals(null, uiSnapshot()["activeModal"])

        // Tap a menu item by the position read from the UI tree, like an agent working from a
        // screenshot.
        agentTaps("overflow_menu_button")
        agentWaitsFor("the overflow menu") { nodes("""{"tag":"menu_app_settings"}""").isNotEmpty() }
        val center = nodes("""{"tag":"menu_app_settings"}""").single()["center"] as List<Number>
        val tapped = agent("tap", """{"x":${center[0].toInt()},"y":${center[1].toInt()}}""")
        assertEquals("popup", (tapped["window"] as Map<String, Any?>)["type"])
        agentWaitsFor("Settings") { screen() == "settings" }
        agentTaps("settings_back_button")
        agentWaitsFor("the workspace") { screen() == "workspace" }

        // Write a prompt and send it.
        agentWaitsFor("the composer") { nodes("""{"tag":"composer_input"}""").isNotEmpty() }
        val typed = agent("type", """{"tag":"composer_input","text":"Summarize the repo"}""")
        assertEquals(18, (typed["chars"] as Number).toInt())
        agentWaitsFor("the prompt in the composer") {
            nodes("""{"tag":"composer_input"}""").singleOrNull()?.get("value") ==
                "Summarize the repo"
        }
        agentTaps("send_button")
        agentWaitsFor("the agent's reply") {
            nodes("""{"text":"Repository is clean on main branch."}""").isNotEmpty()
        }
        harness.waitForText("Repository is clean on main branch.")

        // Every control action is in the app's debug log, and no frame leaked the token.
        val logged =
            (agent("logs", """{"categories":["app_state"],"limit":200}""")["events"]
                    as List<Map<String, Any?>>)
                .map { it["detail"] as String }
        assertTrue(logged.any { it.contains("'tap'") })
        assertTrue(logged.any { it.contains("'type'") })
        assertTrue(activeDaemon.receivedAppFrames.none { it.contains(activeDaemon.token) })

        // Turning control off takes effect immediately; inspection keeps working.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        harness.scrollSettingsTo("debug_sharing", "debug_remote_control_switch").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.latestAppHello()?.get("controlEnabled") == false
        }
        assertEquals(
            false,
            activeDaemon.requestAppState("tap", """{"tag":"settings_back_button"}""")["ok"],
        )
        assertEquals("settings", screen())

        // Screen recording has its own switch, off by default.
        assertEquals(false, activeDaemon.latestAppHello()!!["recordingEnabled"])
        assertEquals("recording_disabled", activeDaemon.requestAppState("record_status")["code"])
        harness.scrollSettingsTo("debug_sharing", "debug_remote_recording_switch").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            activeDaemon.latestAppHello()?.get("recordingEnabled") == true
        }
        val recording = activeDaemon.requestAppState("record_status")
        assertEquals("idle", (recording["result"] as Map<String, Any?>)["state"])
    }

    @Suppress("UNCHECKED_CAST")
    private fun runAgentRpc(
        daemon: FakeAgentsTermDaemon,
        command: String,
        argsJson: String,
    ): Map<String, Any?> {
        // Run the blocking WebSocket RPC off the instrumentation thread while pumping Compose
        // frames so single-RPC `after: "diff"` / `settleMs` and animated overlays recompose during
        // the settle window under `createEmptyComposeRule()`.
        val resultRef = AtomicReference<Result<Map<String, Any?>>?>()
        val done = CountDownLatch(1)
        val worker =
            Thread(
                    {
                        resultRef.set(runCatching { daemon.requestAppState(command, argsJson) })
                        done.countDown()
                    },
                    "e2e-agent-rpc",
                )
                .apply { start() }
        while (!done.await(25L, TimeUnit.MILLISECONDS)) {
            composeRule.waitForIdle()
        }
        worker.join(5_000L)
        composeRule.waitForIdle()
        val response = checkNotNull(resultRef.get()).getOrThrow()
        assertEquals("'$command' $argsJson failed: ${response["error"]}", true, response["ok"])
        return response["result"] as Map<String, Any?>
    }
}
