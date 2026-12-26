package com.appevol.agentsterm.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import com.appevol.agentsterm.connect.ConnectScreen
import com.appevol.agentsterm.connect.ConnectScreenActions
import com.appevol.agentsterm.connect.ConnectScreenState
import com.appevol.agentsterm.connect.TailscaleStatus
import com.appevol.agentsterm.connect.parseDirectConnectPort
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.WorkspaceChromeState
import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.debug.DebugSharingSettings
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class SettingsAndConnectUxTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val connectedState =
        WorkspaceChromeState(
            config = ConnectionConfig(host = "100.71.219.26", port = 7501, token = "tok"),
            connectionState = ConnectionState.CONNECTED,
        )

    @Test
    fun debugRecorderRevisionAdvancesPastRingBufferCapAndOnClear() {
        val recorder = DebugRecorder(maxEvents = 3)
        val notifications = mutableListOf<Pair<Int, Long>>()
        recorder.setChangeListener { count, revision -> notifications += count to revision }

        for (i in 1..5) {
            recorder.record(category = "ui", event = "evt_$i", detail = "detail $i")
        }

        assertEquals(3, recorder.count)
        assertEquals(5L, recorder.revision)
        assertEquals(listOf(1 to 1L, 2 to 2L, 3 to 3L, 3 to 4L, 3 to 5L), notifications)

        recorder.clear()
        assertEquals(0, recorder.count)
        assertEquals(6L, recorder.revision)
        assertEquals(0 to 6L, notifications.last())
    }

    @Test
    fun settingsRecentEventsViewerUpdatesWhileRingBufferIsFull() {
        val recorder = DebugRecorder(maxEvents = 3)
        var eventCount by mutableIntStateOf(0)
        var eventRevision by mutableLongStateOf(0L)
        recorder.setChangeListener { count, revision ->
            eventCount = count
            eventRevision = revision
        }

        for (i in 1..3) {
            recorder.record(category = "ui", event = "evt_$i", detail = "detail $i")
        }
        assertEquals(3, eventCount)
        assertEquals(3L, eventRevision)

        composeRule.setContent {
            AgentsTermTheme {
                SettingsScreen(
                    workspaceState = connectedState,
                    onBack = {},
                    onOpenVmConnection = {},
                    debugState =
                        SettingsDebugState(
                            settings = DebugSharingSettings(enabled = true),
                            eventCount = eventCount,
                            eventRevision = eventRevision,
                            recentEventsProvider = { recorder.snapshot().reversed() },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("settings_list").performScrollToKey("diagnostics_buffer")
        composeRule.onNodeWithTag("recent_events_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("recent_events_list").performScrollTo()
        composeRule.onNodeWithText("[ui] evt_3: detail 3").assertIsDisplayed()
        composeRule.onNodeWithText("[ui] evt_1: detail 1").assertExists()

        // Buffer is already at capacity (3); recording a 4th event keeps count at 3 while
        // incrementing revision so the open viewer refreshes immediately.
        composeRule.runOnIdle {
            recorder.record(category = "ui", event = "evt_4", detail = "detail 4")
        }
        composeRule.waitForIdle()

        assertEquals(3, eventCount)
        assertEquals(4L, eventRevision)
        composeRule.onNodeWithText("[ui] evt_4: detail 4").assertIsDisplayed()
        composeRule.onNodeWithText("[ui] evt_1: detail 1").assertDoesNotExist()
    }

    @Test
    fun settingsHidesRemoteScreenRecordingToggleWhenUnsupported() {
        composeRule.setContent {
            AgentsTermTheme {
                SettingsScreen(
                    workspaceState = connectedState,
                    onBack = {},
                    onOpenVmConnection = {},
                    debugState =
                        SettingsDebugState(
                            settings =
                                DebugSharingSettings(
                                    enabled = true,
                                    remoteInspectionEnabled = true,
                                ),
                            screenRecordingSupported = false,
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("settings_list").performScrollToKey("debug_sharing")
        composeRule
            .onNodeWithTag("debug_remote_inspection_switch")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("debug_remote_control_switch")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithTag("debug_remote_recording_switch").assertDoesNotExist()
    }

    @Test
    fun settingsDebugDumpPrefersCachedWorkspaceScreenshotAndShowsHint() {
        var uploadedNote: String? = null
        var uploadedScreenshot: String? = null
        var exportedScreenshot: String? = null

        composeRule.setContent {
            AgentsTermTheme {
                SettingsScreen(
                    workspaceState = connectedState,
                    onBack = {},
                    onOpenVmConnection = {},
                    debugState =
                        SettingsDebugState(
                            settings =
                                DebugSharingSettings(enabled = true, includeScreenshot = true),
                            cachedWorkspaceScreenshotBase64 = "CACHED_WORKSPACE_SHOT",
                        ),
                    debugActions =
                        SettingsDebugActions(
                            onUploadDumpToVm = { note, shot ->
                                uploadedNote = note
                                uploadedScreenshot = shot
                            },
                            onExportOfflineZip = { _, shot ->
                                exportedScreenshot = shot
                                Result.failure(IllegalStateException("stop before share sheet"))
                            },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("settings_list").performScrollToKey("debug_sharing")
        composeRule.onNodeWithTag("debug_screenshot_hint").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithText("Will attach the workspace screenshot captured when opening Settings.")
            .assertIsDisplayed()

        composeRule
            .onNodeWithTag("debug_note_input")
            .performScrollTo()
            .performTextInput("button froze")
        composeRule.onNodeWithTag("upload_debug_dump_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertEquals("button froze", uploadedNote)
        assertEquals("CACHED_WORKSPACE_SHOT", uploadedScreenshot)

        composeRule.onNodeWithTag("share_debug_dump_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertEquals("CACHED_WORKSPACE_SHOT", exportedScreenshot)
    }

    @Test
    fun settingsDebugDumpWithoutCachedScreenshotShowsFallbackHintAndRespectsToggle() {
        var settings by
            mutableStateOf(
                DebugSharingSettings(enabled = true, includeScreenshot = true),
            )
        var cachedShot by mutableStateOf<String?>(null)
        var uploadedShot: String? = "SENTINEL"

        composeRule.setContent {
            AgentsTermTheme {
                SettingsScreen(
                    workspaceState = connectedState,
                    onBack = {},
                    onOpenVmConnection = {},
                    debugState =
                        SettingsDebugState(
                            settings = settings,
                            cachedWorkspaceScreenshotBase64 = cachedShot,
                        ),
                    debugActions =
                        SettingsDebugActions(
                            onUpdateSettings = { transform -> settings = transform(settings) },
                            onUploadDumpToVm = { _, shot -> uploadedShot = shot },
                            onExportOfflineZip = { _, _ ->
                                Result.success(TestIo.tempFile("unused.zip"))
                            },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("settings_list").performScrollToKey("debug_sharing")
        composeRule.onNodeWithTag("debug_screenshot_hint").performScrollTo().assertIsDisplayed()
        composeRule
            .onNodeWithText(
                "No workspace screenshot cached — dumps from here will capture this Settings screen instead.",
            )
            .assertIsDisplayed()

        // Disabling includeScreenshot hides the hint and suppresses even a cached screenshot.
        composeRule.runOnIdle {
            cachedShot = "CACHED_WORKSPACE_SHOT"
            settings = settings.copy(includeScreenshot = false)
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("debug_screenshot_hint").assertDoesNotExist()
        composeRule.onNodeWithTag("upload_debug_dump_button").performScrollTo().performClick()
        composeRule.waitForIdle()

        assertNull(uploadedShot)
    }

    @Test
    fun settingsScreenLazilyComposesBelowTheFoldSectionsAndPreservesStateAcrossScroll() {
        val recorder = DebugRecorder(maxEvents = 5)
        recorder.record(category = "ui", event = "evt_lazy", detail = "loaded on scroll")
        var openedAppearance = 0

        composeRule.setContent {
            AgentsTermTheme {
                SettingsScreen(
                    workspaceState = connectedState,
                    onBack = {},
                    onOpenVmConnection = {},
                    onOpenAppearance = { openedAppearance++ },
                    debugState =
                        SettingsDebugState(
                            settings = DebugSharingSettings(enabled = true),
                            eventCount = recorder.count,
                            eventRevision = recorder.revision,
                            recentEventsProvider = { recorder.snapshot() },
                        ),
                )
            }
        }

        // Frame 1 composes the visible top section without eagerly composing below-the-fold cards.
        composeRule.onNodeWithTag("settings_list").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_appearance_card").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_appearance_card").performClick()
        assertEquals(1, openedAppearance)
        composeRule.onNodeWithTag("settings_app_update_card").assertIsDisplayed()
        composeRule.onNodeWithTag("debug_sharing_switch").assertIsDisplayed()
        composeRule.onNodeWithTag("recent_events_toggle").assertDoesNotExist()

        // Scrolling down composes lower sections on demand.
        composeRule.onNodeWithTag("settings_list").performScrollToKey("debug_sharing")
        composeRule
            .onNodeWithTag("debug_note_input")
            .performScrollTo()
            .performTextInput("persisted across recycle")

        composeRule.onNodeWithTag("settings_list").performScrollToKey("diagnostics_buffer")
        composeRule.onNodeWithTag("recent_events_toggle").performScrollTo().performClick()
        composeRule.onNodeWithTag("recent_events_list").performScrollTo()
        composeRule.onNodeWithText("[ui] evt_lazy: loaded on scroll").assertIsDisplayed()

        // Scrolling back to top disposes unfocused lower items while state held above LazyColumn
        // (both the note input and the expanded events toggle) survives scrolling back down.
        composeRule.onNodeWithTag("settings_list").performScrollToKey("appearance_summary")
        composeRule.onNodeWithTag("recent_events_toggle").assertDoesNotExist()
        composeRule.onNodeWithTag("settings_list").performScrollToKey("debug_sharing")
        composeRule.onNodeWithTag("debug_note_input").performScrollTo()
        composeRule.onNodeWithText("persisted across recycle").assertIsDisplayed()
        composeRule.onNodeWithTag("settings_list").performScrollToKey("diagnostics_buffer")
        composeRule.onNodeWithTag("recent_events_list").performScrollTo()
        composeRule.onNodeWithText("[ui] evt_lazy: loaded on scroll").assertIsDisplayed()
    }

    private fun renderedTextOf(tag: String): String {
        val node = composeRule.onNodeWithTag(tag).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.first().layoutInput.text.text
    }

    @Test
    fun connectScreenPassphraseVisibilityToggleRevealsAndHidesPassphrase() {
        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig(),
                            preferSshMode = true,
                        ),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                )
            }
        }

        val secret = "top-secret-passphrase"
        composeRule.onNodeWithTag("auth_private_key").performScrollTo().performClick()
        composeRule.onNodeWithTag("ssh_passphrase_input").performScrollTo().performTextInput(secret)

        // Initially masked with password bullets.
        assertEquals("\u2022".repeat(secret.length), renderedTextOf("ssh_passphrase_input"))

        // Tapping the visibility toggle reveals the plaintext passphrase.
        composeRule.onNodeWithTag("toggle_ssh_passphrase_visibility").performClick()
        assertEquals(secret, renderedTextOf("ssh_passphrase_input"))

        // Tapping again masks it back.
        composeRule.onNodeWithTag("toggle_ssh_passphrase_visibility").performClick()
        assertEquals("\u2022".repeat(secret.length), renderedTextOf("ssh_passphrase_input"))
    }

    @Test
    fun connectScreenDirectConnectValidatesPortAndRequiresToken() {
        val submitted = mutableListOf<ConnectionConfig>()
        val hasError = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig(),
                            preferSshMode = false,
                        ),
                    actions = ConnectScreenActions(onConnect = { submitted += it }),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                )
            }
        }

        composeRule.onNodeWithTag("mode_direct_uri").performScrollTo().performClick()

        // Host + valid port, but blank token -> Connect stays disabled.
        composeRule.onNodeWithTag("host_input").performScrollTo().performTextReplacement("dev-vm")
        composeRule.onNodeWithTag("port_input").performScrollTo().performTextReplacement("7501")
        composeRule.onNodeWithTag("connect_button").performScrollTo().assertIsNotEnabled()

        // Filling token enables Connect.
        composeRule
            .onNodeWithTag("token_input")
            .performScrollTo()
            .performTextReplacement("tok-secret")
        composeRule.onNodeWithTag("connect_button").performScrollTo().assertIsEnabled()

        // Port 0 -> inline error shown and Connect disabled (no silent fallback to 7501).
        composeRule.onNodeWithTag("port_input").performScrollTo().performTextReplacement("0")
        composeRule.onNodeWithTag("port_input").assert(hasError)
        composeRule.onNodeWithTag("port_input_error", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("connect_button").performScrollTo().assertIsNotEnabled()

        // Port 99999 -> inline error shown and Connect disabled.
        composeRule.onNodeWithTag("port_input").performScrollTo().performTextReplacement("99999")
        composeRule.onNodeWithTag("port_input").assert(hasError)
        composeRule.onNodeWithTag("port_input_error", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("connect_button").performScrollTo().assertIsNotEnabled()

        // Blank port defaults cleanly to 7501 and submits.
        composeRule.onNodeWithTag("port_input").performScrollTo().performTextReplacement("")
        composeRule.onNodeWithTag("port_input").assert(!hasError)
        composeRule.onNodeWithTag("port_input_error", useUnmergedTree = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag("connect_button")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(
            listOf(ConnectionConfig(host = "dev-vm", port = 7501, token = "tok-secret")),
            submitted,
        )

        // Valid custom port submits the exact port entered.
        composeRule.onNodeWithTag("port_input").performScrollTo().performTextReplacement("8443")
        composeRule.onNodeWithTag("port_input").assert(!hasError)
        composeRule.onNodeWithTag("port_input_error", useUnmergedTree = true).assertDoesNotExist()
        composeRule
            .onNodeWithTag("connect_button")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(
            ConnectionConfig(host = "dev-vm", port = 8443, token = "tok-secret"),
            submitted.last(),
        )
    }

    @Test
    fun parseDirectConnectPortDefaultsBlankAndRejectsOutOfRangeValues() {
        assertEquals(7501, parseDirectConnectPort(""))
        assertEquals(7501, parseDirectConnectPort("   "))
        assertEquals(1, parseDirectConnectPort("1"))
        assertEquals(7501, parseDirectConnectPort("7501"))
        assertEquals(65535, parseDirectConnectPort("65535"))
        assertNull(parseDirectConnectPort("0"))
        assertNull(parseDirectConnectPort("00000"))
        assertNull(parseDirectConnectPort("65536"))
        assertNull(parseDirectConnectPort("99999"))
        assertNull(parseDirectConnectPort("abc"))
    }

    @Test
    fun sshConnectScreenShowsInlineFieldErrorsAndDisabledButtonHint() {
        val hasError = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig(),
                            preferSshMode = true,
                        ),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                )
            }
        }

        // Fresh untouched form shows required-fields hint below disabled CTA without red borders.
        composeRule.onNodeWithTag("ssh_bootstrap_button").performScrollTo().assertIsNotEnabled()
        composeRule
            .onNodeWithTag("ssh_bootstrap_validation_hint")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithText("Enter required fields: VM Host, VM SSH Username")
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("ssh_username_input_error", useUnmergedTree = true)
            .assertDoesNotExist()

        // Filling Host while leaving Username blank highlights Username in red and explains CTA.
        composeRule
            .onNodeWithTag("ssh_host_input")
            .performScrollTo()
            .performTextReplacement("100.71.219.26")
        composeRule.onNodeWithTag("ssh_username_input").performScrollTo().assert(hasError)
        composeRule
            .onNodeWithTag("ssh_username_input_error", useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("VM SSH Username is required").assertIsDisplayed()
        composeRule
            .onNodeWithTag("ssh_bootstrap_validation_hint")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Missing or invalid: VM SSH Username").assertIsDisplayed()
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsNotEnabled()

        // Filling Username enables CTA and clears validation hint.
        composeRule
            .onNodeWithTag("ssh_username_input")
            .performScrollTo()
            .performTextReplacement("ned")
        composeRule.onNodeWithTag("ssh_bootstrap_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("ssh_bootstrap_validation_hint").assertDoesNotExist()

        // Invalid SSH port shows inline error and disables CTA.
        composeRule.onNodeWithTag("ssh_port_input").performScrollTo().performTextReplacement("0")
        composeRule.onNodeWithTag("ssh_port_input").performScrollTo().assert(hasError)
        composeRule
            .onNodeWithTag("ssh_port_input_error", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("ssh_bootstrap_validation_hint")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Missing or invalid: SSH Port").assertIsDisplayed()
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsNotEnabled()

        // Fixing port and switching to Password auth flags missing Password.
        composeRule.onNodeWithTag("ssh_port_input").performScrollTo().performTextReplacement("22")
        composeRule.onNodeWithTag("auth_password").performScrollTo().performClick()
        composeRule.onNodeWithTag("ssh_password_input").performScrollTo().assert(hasError)
        composeRule
            .onNodeWithTag("ssh_password_input_error", useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("SSH Password is required").assertIsDisplayed()
        composeRule
            .onNodeWithTag("ssh_bootstrap_validation_hint")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Missing or invalid: SSH Password").assertIsDisplayed()
        composeRule.onNodeWithTag("ssh_bootstrap_button").assertIsNotEnabled()

        composeRule
            .onNodeWithTag("ssh_password_input")
            .performScrollTo()
            .performTextReplacement("secret")
        composeRule.onNodeWithTag("ssh_bootstrap_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("ssh_bootstrap_validation_hint").assertDoesNotExist()
    }

    @Test
    fun directConnectScreenShowsInlineFieldErrorsAndDisabledButtonHint() {
        val hasError = SemanticsMatcher.keyIsDefined(SemanticsProperties.Error)

        composeRule.setContent {
            AgentsTermTheme {
                ConnectScreen(
                    state =
                        ConnectScreenState(
                            initialConfig = ConnectionConfig(),
                            preferSshMode = false,
                        ),
                    tailscaleStatus = TailscaleStatus.Active("100.80.14.113"),
                )
            }
        }

        composeRule.onNodeWithTag("mode_direct_uri").performScrollTo().performClick()
        composeRule
            .onNodeWithTag("host_input")
            .performScrollTo()
            .performTextReplacement("100.71.219.26")
        composeRule.onNodeWithTag("token_input").performScrollTo().assert(hasError)
        composeRule
            .onNodeWithTag("token_input_error", useUnmergedTree = true)
            .performScrollTo()
            .assertIsDisplayed()
        composeRule.onNodeWithText("Auth Token is required").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_validation_hint").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("Missing or invalid: Auth Token").assertIsDisplayed()
        composeRule.onNodeWithTag("connect_button").assertIsNotEnabled()

        composeRule.onNodeWithTag("token_input").performScrollTo().performTextReplacement("tok-123")
        composeRule.onNodeWithTag("connect_button").performScrollTo().assertIsEnabled()
        composeRule.onNodeWithTag("connect_validation_hint").assertDoesNotExist()
    }
}
