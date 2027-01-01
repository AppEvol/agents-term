package com.appevol.agentsterm

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * End-to-end instrumented tests connecting the real Android app on the Emulator to a real Linux
 * Docker VM container over `adb reverse` (real OpenSSH -> real daemon install -> real HTTP/WS ->
 * real bash & deterministic agent CLIs -> real live app debugging via `agents_term_app_cli`).
 *
 * Activated when instrumentation argument `realVmSshPort` is supplied (see
 * `.github/workflows/ci.yml`).
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class RealVmDockerE2ETest {

    @get:Rule(order = 0)
    val windowFocusDiagnostics = AgentsTermE2EHarness.windowFocusDiagnosticsRule()

    @get:Rule(order = 1) val composeRule = createEmptyComposeRule()

    private lateinit var harness: AgentsTermE2EHarness

    private fun arg(key: String, default: String = ""): String =
        InstrumentationRegistry.getArguments().getString(key)?.takeIf { it.isNotBlank() } ?: default

    private fun requireDockerVmArgs() {
        assumeTrue(
            "Skipping RealVmDockerE2ETest: pass -Pandroid.testInstrumentationRunnerArguments.realVmSshPort=...",
            arg("realVmSshPort").isNotBlank(),
        )
    }

    @Before
    fun setUp() {
        requireDockerVmArgs()
        harness = AgentsTermE2EHarness(composeRule, defaultTimeoutMs = 20_000L)
        harness.setUp()
    }

    @After
    fun tearDown() {
        if (::harness.isInitialized) harness.tearDown()
    }

    private fun closeSoftKeyboard() = harness.closeSoftKeyboard()

    private fun waitForCondition(
        description: String,
        timeoutMs: Long,
        condition: () -> Boolean,
    ) = harness.waitForCondition(description, timeoutMs, condition)

    private fun waitForText(text: String, substring: Boolean = false, timeoutMs: Long = 30_000L) =
        harness.waitForText(text, substring = substring, timeoutMs = timeoutMs)

    private fun waitForTag(tag: String, timeoutMs: Long = 20_000L) =
        harness.waitForTag(tag, timeoutMs = timeoutMs)

    private fun waitForTagGone(tag: String, timeoutMs: Long = 20_000L) =
        harness.waitForTagGone(tag, timeoutMs = timeoutMs)

    private fun scrollSettingsTo(sectionKey: String, tag: String) =
        harness.scrollSettingsTo(sectionKey, tag)

    private fun sendComposerMessage(text: String) =
        harness.sendComposerMessage(text, dismissKeyboardAfter = true)

    private fun bootstrapOverRealSsh() {
        val host = arg("realVmSshHost", "127.0.0.1")
        val sshPort = arg("realVmSshPort")
        val user = arg("realVmSshUser", "vmuser")
        val pass = arg("realVmSshPass", "agentsterm-e2e-pass")
        val daemonPort = arg("realVmDaemonPort", "7591")

        harness.launchMainActivity()
        waitForTag("ssh_host_input")

        composeRule.onNodeWithTag("ssh_host_input").performScrollTo().performTextReplacement(host)
        composeRule
            .onNodeWithTag("ssh_username_input")
            .performScrollTo()
            .performTextReplacement(user)
        composeRule
            .onNodeWithTag("ssh_port_input")
            .performScrollTo()
            .performTextReplacement(sshPort)
        composeRule
            .onNodeWithTag("ssh_daemon_port_input")
            .performScrollTo()
            .performTextReplacement(daemonPort)
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("auth_password")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("ssh_password_input")
        composeRule
            .onNodeWithTag("ssh_password_input")
            .performScrollTo()
            .performTextReplacement(pass)
        closeSoftKeyboard()

        composeRule
            .onNodeWithTag("ssh_bootstrap_button")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
        // First connect to a non-Tailscale host (127.0.0.1 / Docker VM) prompts to confirm its
        // SHA-256 host key fingerprint before sending password credentials.
        waitForTag("ssh_confirm_host_key_button", timeoutMs = 20_000L)
        composeRule.onNodeWithTag("ssh_confirm_host_key_button").performClick()
        // Wait until ConnectScreen closes and the workspace top bar appears (works with 0 or >0
        // tabs).
        waitForTag("quick_tab_new_button", timeoutMs = 60_000L)
    }

    private fun createTab(agentType: String, name: String) {
        waitForTag("quick_tab_new_button")
        composeRule
            .onNodeWithTag("quick_tab_new_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForText("New Persistent Agent Tab")
        harness
            .scrollNewTabTo("agent_selector", "agent_option_$agentType")
            .performSemanticsAction(SemanticsActions.OnClick)
        harness.enterNewTabName(name)
        composeRule
            .onNodeWithTag("create_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        // Wait for NewTabSheet to dismiss first: otherwise waitForText(name) can match
        // new_tab_name_input while POST /api/tabs is still in flight.
        waitForTagGone("create_tab_button")
        waitForTag("composer_input")
        waitForText(name)
    }

    private fun createPtyShellTab(name: String) {
        waitForTag("quick_tab_new_button")
        composeRule
            .onNodeWithTag("quick_tab_new_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForText("New Persistent Agent Tab")
        harness
            .scrollNewTabTo("agent_selector", "agent_option_shell")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("new_tab_shell_description")
        harness.enterNewTabName(name)
        composeRule
            .onNodeWithTag("create_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("create_tab_button")
        waitForTag("pty_terminal_canvas", timeoutMs = 20_000L)
        waitForCondition("initial PTY prompt output", timeoutMs = 20_000L) {
            currentPtyPlainText().isNotBlank()
        }
    }

    private fun waitForPtyInputFocused(timeoutMs: Long = 10_000L) {
        waitForCondition("pty_terminal_input to gain focus", timeoutMs = timeoutMs) {
            composeRule
                .onAllNodesWithTag("pty_terminal_input")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .any { node -> node.config.getOrNull(SemanticsProperties.Focused) == true }
        }
    }

    private fun currentPtyPlainText(): String =
        composeRule
            .onAllNodesWithTag("pty_terminal_canvas")
            .fetchSemanticsNodes(atLeastOneRootRequired = false)
            .firstOrNull()
            ?.config
            ?.getOrNull(SemanticsProperties.Text)
            ?.joinToString("") { it.text }
            .orEmpty()

    private fun runPtyCommand(command: String) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("pty_cmd", command))
        }
        composeRule.onNodeWithTag("pty_terminal_canvas").performClick()
        waitForPtyInputFocused()
        composeRule
            .onNodeWithTag("pty_terminal_canvas")
            .performSemanticsAction(SemanticsActions.PasteText)
        composeRule.waitForIdle()
        val pfd =
            InstrumentationRegistry.getInstrumentation()
                .uiAutomation
                .executeShellCommand("input keyevent 66")
        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
    }

    private fun waitForPtyText(expected: String, timeoutMs: Long = 20_000L) {
        waitForCondition("PTY canvas text containing '$expected'", timeoutMs = timeoutMs) {
            currentPtyPlainText().contains(expected)
        }
    }

    @Test
    fun test01_sshBootstrapRealDockerVmAndRunShellAndClaudeTabs() {
        bootstrapOverRealSsh()

        // 1. Real Linux PTY shell tab executing inside the Docker container.
        createPtyShellTab("Real Shell")
        runPtyCommand("echo REAL_DOCKER_SHELL_\$(uname -s)")
        waitForPtyText("REAL_DOCKER_SHELL_Linux", timeoutMs = 20_000L)
        closeSoftKeyboard()

        // 2. Real Claude runner executing the deterministic fake CLI inside Docker.
        createTab("claude", "Real Claude")
        sendComposerMessage("Verify container status")
        waitForText("Claude reply [sess=claude-sess-e2e-1", substring = true, timeoutMs = 20_000L)
        waitForText("Docker E2E Claude Task", substring = true, timeoutMs = 15_000L)
    }

    @Test
    fun test02_idempotentReBootstrapAndLiveAppDebuggingFromDockerVm() {
        // Re-running SSH bootstrap against the already-running Docker daemon must succeed
        // idempotently.
        bootstrapOverRealSsh()

        // Enable remote inspection in Settings so agents_term_app_cli inside Docker can query this
        // live app.
        composeRule.onNodeWithTag("overflow_menu_button").performClick()
        composeRule.onNodeWithTag("menu_app_settings").performClick()
        scrollSettingsTo("debug_sharing", "debug_sharing_switch").performClick()
        scrollSettingsTo("debug_sharing", "debug_remote_inspection_switch").performClick()
        composeRule.onNodeWithTag("settings_back_button").performClick()
        waitForTag("quick_tab_new_button")

        // Invoke native agents_term_app_cli symlink from inside the zero-dependency Docker VM via a
        // real PTY Shell tab.
        val daemonPort = arg("realVmDaemonPort", "7591")
        val cliCmd = arg("realVmAppStateCliCmd", "agents_term_app_cli")
        createPtyShellTab("Live Debug Shell")
        runPtyCommand(
            "$cliCmd --port $daemonPort state | grep -o '\"connectionState\":\"[^\"]*\"'",
        )
        waitForPtyText("\"connectionState\":\"CONNECTED\"", timeoutMs = 25_000L)
    }

    /** Puts a real PNG on the clipboard as a content URI, the way copying a screenshot does. */
    private fun copyScreenshotToClipboard(name: String, color: Int): Int {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File(File(context.cacheDir, "camera_captures").apply { mkdirs() }, name)
        val bitmap =
            Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val uri =
            FileProvider.getUriForFile(context, "${context.packageName}.debugfileprovider", file)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "screenshot", uri))
        }
        return file.length().toInt()
    }

    private fun waitForReadyAttachments(count: Int) {
        waitForCondition("$count uploaded image(s)", timeoutMs = 30_000L) {
            composeRule
                .onAllNodesWithContentDescription("Attached image")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .size == count
        }
    }

    @Test
    fun test03_pastedImagesAreStoredOnTheVmShownInTheChatAndOpenedByTheAgent() {
        bootstrapOverRealSsh()
        createTab("claude", "Real Images")
        waitForTag("composer_plus_button")

        // Paste two copied screenshots into the composer; each uploads to the VM straight away.
        val firstSize = copyScreenshotToClipboard("e2e_shot_1.png", Color.rgb(20, 90, 200))
        composeRule
            .onNodeWithTag("composer_input")
            .performSemanticsAction(SemanticsActions.PasteText)
        waitForReadyAttachments(1)
        val secondSize = copyScreenshotToClipboard("e2e_shot_2.png", Color.rgb(200, 60, 20))
        composeRule
            .onNodeWithTag("composer_input")
            .performSemanticsAction(SemanticsActions.PasteText)
        waitForReadyAttachments(2)

        // One of them can be removed again before sending.
        val pendingTags =
            composeRule
                .onAllNodesWithContentDescription("Attached image")
                .fetchSemanticsNodes()
                .map { it.config[SemanticsProperties.TestTag] }
        composeRule
            .onNodeWithTag(pendingTags.last().replace("pending_attachment_", "remove_attachment_"))
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForReadyAttachments(1)
        composeRule
            .onNodeWithTag("composer_input")
            .performSemanticsAction(SemanticsActions.PasteText)
        waitForReadyAttachments(2)

        sendComposerMessage("What is wrong in these?")

        // The agent CLI on the VM opened both files at the paths it was handed. Small
        // screenshots are uploaded untouched, so the sizes it saw are the sizes that were pasted.
        waitForText("Claude reply [sess=claude-sess-e2e-1", substring = true, timeoutMs = 20_000L)
        waitForText(".png:$firstSize", substring = true)
        waitForText(".png:$secondSize", substring = true)
        assertTrue(
            composeRule
                .onAllNodesWithText("image-unreadable", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )
        assertTrue(
            composeRule
                .onAllNodesWithText("image-outside-add-dir", substring = true)
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // The transcript shows the text and both images; the composer is empty again.
        composeRule.onNodeWithTag("chat_message_list").performScrollToIndex(0)
        waitForText("What is wrong in these?")
        waitForTag("message_attachments")
        composeRule.onNodeWithContentDescription("Sent image 1 of 2").assertExists()
        composeRule.onNodeWithContentDescription("Sent image 2 of 2").assertExists()
        assertTrue(
            composeRule
                .onAllNodesWithTag("pending_attachments_row")
                .fetchSemanticsNodes()
                .isEmpty(),
        )

        // Tapping a sent image opens it full size, downloaded back from the VM.
        // Opened through its click action rather than a touch at screen coordinates: the list
        // is still settling under the keyboard as the reply's footer arrives, and a touch aimed
        // at where the thumbnail was a moment ago can miss it.
        composeRule
            .onNodeWithContentDescription("Sent image 1 of 2")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("attachment_viewer")
        waitForTag("attachment_viewer_image", timeoutMs = 30_000L)
        composeRule
            .onNodeWithTag("attachment_viewer_close")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("attachment_viewer", timeoutMs = 10_000L)

        // An image with no text at all is a complete message.
        copyScreenshotToClipboard("e2e_shot_3.png", Color.rgb(30, 160, 60))
        composeRule
            .onNodeWithTag("composer_input")
            .performSemanticsAction(SemanticsActions.PasteText)
        waitForReadyAttachments(1)
        composeRule.onNodeWithTag("send_button").performSemanticsAction(SemanticsActions.OnClick)
        waitForText("resumed=yes", substring = true, timeoutMs = 20_000L)
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("chat_message_list")
            .performScrollToNode(hasContentDescription("Sent image 1 of 1"))
        composeRule.onNodeWithContentDescription("Sent image 1 of 1").assertExists()

        // Inline VM image rendering: agent writes an absolute PNG and a cwd-relative PNG on the
        // real Docker VM and references them via Markdown image + file link; app fetches both via
        // GET /api/tabs/{id}/image, renders them inline, and opens the full-screen zoom viewer.
        sendComposerMessage("INLINE_IMAGE_DEMO")
        waitForCondition("2 inline VM images rendered from real daemon", timeoutMs = 25_000L) {
            composeRule
                .onAllNodesWithTag("markdown_inline_image")
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .size == 2
        }
        composeRule
            .onAllNodesWithTag("markdown_inline_image")[0]
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("inline_image_viewer", timeoutMs = 15_000L)
        waitForTag("inline_image_viewer_image", timeoutMs = 30_000L)
        waitForTag("inline_image_viewer_copy_path", timeoutMs = 10_000L)
        composeRule
            .onNodeWithTag("inline_image_viewer_close")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("inline_image_viewer", timeoutMs = 10_000L)
        composeRule
            .onNodeWithTag("chat_message_list")
            .performScrollToNode(hasText("Generated inline theme previews:", substring = true))
        waitForText("Generated inline theme previews:", substring = true, timeoutMs = 10_000L)
    }

    @Test
    fun test04_interactivePtyShellTabSupportsAutocompleteAndCtrlC() {
        bootstrapOverRealSsh()

        // Create a Shell tab (always interactive PTY).
        createPtyShellTab("Real PTY")

        // Verify the native libghostty-vt terminal canvas and mobile extra-keys bar render.
        waitForTag("pty_control_toolbar", timeoutMs = 10_000L)
        waitForTag("pty_key_tab")
        waitForTag("pty_key_ctrl_c")
        waitForTag("pty_key_esc")
        waitForTag("pty_key_up")

        // Tap the terminal canvas to focus the IME view and verify Ctrl+C & Tab toolbar keys work
        // without crashing. Trigger toolbar keys via semantics actions so the IME slide-up
        // animation triggered by focusing the terminal cannot make a touch miss the toolbar.
        composeRule.onNodeWithTag("pty_terminal_canvas").performClick()
        waitForPtyInputFocused()
        composeRule.onNodeWithTag("pty_key_tab").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.onNodeWithTag("pty_key_ctrl_c").performSemanticsAction(SemanticsActions.OnClick)
        composeRule.waitForIdle()
    }
}
