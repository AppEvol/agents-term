package com.appevol.agentsterm

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.printToString
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.debug.appWindowRoots
import com.appevol.agentsterm.storage.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.rules.TestRule
import org.junit.runners.model.Statement

/**
 * Shared instrumentation test harness for Android E2E suites.
 *
 * Consolidates window-focus failure diagnostics, ADB shell helpers, IME dismissal, preference
 * resets, activity/daemon lifecycle management, and Compose wait/action utilities across all
 * `androidTest` suites.
 */
internal class AgentsTermE2EHarness(
    private val composeRule: ComposeTestRule,
    private val defaultTimeoutMs: Long = 10_000L,
) {
    var scenario: ActivityScenario<MainActivity>? = null
        private set

    var daemon: FakeAgentsTermDaemon? = null
        private set

    var sshServer: FakeSshVmServer? = null
        private set

    fun setUp() {
        // A leftover system dialog would keep window focus away from the app for the whole run.
        shell("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        context
            .getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        context
            .getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    fun tearDown() {
        scenario?.close()
        scenario = null
        sshServer?.close()
        sshServer = null
        daemon?.close()
        daemon = null
    }

    fun registerDaemon(activeDaemon: FakeAgentsTermDaemon): FakeAgentsTermDaemon {
        daemon = activeDaemon
        return activeDaemon
    }

    fun registerSshServer(server: FakeSshVmServer): FakeSshVmServer {
        sshServer = server
        return server
    }

    fun startDaemon(
        initialTabs: List<TabRecord> = emptyList(),
        initialMessages: Map<String, List<ChatMessage>> = emptyMap(),
    ): FakeAgentsTermDaemon =
        FakeAgentsTermDaemon(
                initialTabs = initialTabs,
                initialMessages = initialMessages,
            )
            .also {
                it.start()
                daemon = it
            }

    fun launchMainActivity(intent: Intent? = null): ActivityScenario<MainActivity> {
        scenario?.close()
        val launched =
            if (intent != null) {
                ActivityScenario.launch(intent)
            } else {
                ActivityScenario.launch(MainActivity::class.java)
            }
        scenario = launched
        if (intent?.dataString?.contains("://connect?") == true) confirmPairingLink()
        return launched
    }

    fun launchWithPairingUri(activeDaemon: FakeAgentsTermDaemon): ActivityScenario<MainActivity> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val deepLink =
            Intent(Intent.ACTION_VIEW, Uri.parse(activeDaemon.pairingUri())).apply {
                setClass(context, MainActivity::class.java)
            }
        return launchMainActivity(deepLink)
    }

    /** Connect deep links only pre-fill the Connect screen; the user must tap Connect. */
    fun confirmPairingLink() {
        waitForTag("connect_button")
        composeRule.waitForIdle()
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("connect_button")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    fun closeSoftKeyboard() {
        // Flush pending Compose recompositions (e.g. CoreTextField's EditProcessor.reset after
        // performTextInput/performTextReplacement) before clearFocus() triggers TextFieldDelegate
        // onBlur, which otherwise writes the stale EditProcessor text back through onValueChange.
        composeRule.waitForIdle()
        scenario?.onActivity { activity ->
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            for (root in appWindowRoots(activity).asReversed()) {
                val focused = root.findFocus()
                val token = focused?.windowToken ?: root.windowToken
                focused?.clearFocus()
                WindowCompat.getInsetsController(activity.window, root)
                    .hide(WindowInsetsCompat.Type.ime())
                imm?.hideSoftInputFromWindow(token, 0)
            }
        }
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            var imeVisible = false
            scenario?.onActivity { activity ->
                imeVisible =
                    appWindowRoots(activity).any { root ->
                        ViewCompat.getRootWindowInsets(root)
                            ?.isVisible(WindowInsetsCompat.Type.ime()) == true
                    }
            }
            !imeVisible
        }
        composeRule.waitForIdle()
    }

    fun pressBack() {
        scenario?.onActivity { activity ->
            val decorView = activity.window.decorView
            val top =
                appWindowRoots(activity).last { root ->
                    root === decorView ||
                        ((root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0) and
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
                }
            val dispatcher =
                top.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher
                    ?: activity.onBackPressedDispatcher
            dispatcher.onBackPressed()
        }
        composeRule.waitForIdle()
    }

    fun formatFailureDiagnostics(header: String): String {
        val focus = queryWindowFocusDiagnostics()
        val reqs = daemon?.recordedRequests?.joinToString("\n  ")
        val dbg =
            (InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
                    as? AgentsTermApplication)
                ?.container
                ?.debugRecorder
                ?.snapshot()
                ?.takeLast(30)
                ?.joinToString("\n  ") { "[${it.category}] ${it.event}: ${it.detail}" }
                ?: "(no debug events)"
        val roots = runCatching {
            composeRule.onAllNodes(isRoot()).printToString(maxDepth = Int.MAX_VALUE)
        }
            .getOrElse { it.toString() }
        return buildString {
            append(header)
            append("\n[window focus at failure] ").append(focus)
            if (reqs != null) {
                append("\nDaemon requests:\n  ").append(reqs)
            }
            append("\nApp debug events:\n  ").append(dbg)
            append("\nCompose roots:\n").append(roots)
        }
    }

    fun waitForCondition(
        description: String,
        timeoutMs: Long = defaultTimeoutMs,
        condition: () -> Boolean,
    ) {
        try {
            composeRule.waitUntil(timeoutMillis = timeoutMs, condition = condition)
        } catch (e: ComposeTimeoutException) {
            throw AssertionError(
                formatFailureDiagnostics("Timed out waiting for $description."),
                e,
            )
        } catch (e: Throwable) {
            throw AssertionError(
                formatFailureDiagnostics(
                    "Error while waiting for $description (${e::class.simpleName}: ${e.message}).",
                ),
                e,
            )
        }
    }

    fun waitForText(
        text: String,
        substring: Boolean = false,
        timeoutMs: Long = defaultTimeoutMs,
    ) {
        waitForCondition("text='$text' (substring=$substring)", timeoutMs) {
            composeRule
                .onAllNodesWithText(text, substring = substring)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
    }

    fun waitForTextGone(
        text: String,
        substring: Boolean = false,
        timeoutMs: Long = defaultTimeoutMs,
    ) {
        waitForCondition("text='$text' (substring=$substring) to disappear", timeoutMs) {
            composeRule
                .onAllNodesWithText(text, substring = substring)
                .fetchSemanticsNodes()
                .isEmpty()
        }
    }

    fun waitForTag(
        tag: String,
        timeoutMs: Long = defaultTimeoutMs,
        useUnmergedTree: Boolean = false,
    ) {
        waitForCondition("tag='$tag'", timeoutMs) {
            composeRule
                .onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
                .fetchSemanticsNodes(atLeastOneRootRequired = false)
                .isNotEmpty()
        }
    }

    fun waitForTagGone(
        tag: String,
        timeoutMs: Long = defaultTimeoutMs,
        useUnmergedTree: Boolean = false,
    ) {
        waitForCondition("tag='$tag' to disappear", timeoutMs) {
            composeRule
                .onAllNodesWithTag(tag, useUnmergedTree = useUnmergedTree)
                .fetchSemanticsNodes()
                .isEmpty()
        }
    }

    fun scrollSettingsTo(sectionKey: String, tag: String): SemanticsNodeInteraction {
        waitForTag("settings_list")
        composeRule.onNodeWithTag("settings_list").performScrollToKey(sectionKey)
        waitForTag(tag)
        return composeRule.onNodeWithTag(tag).performScrollTo()
    }

    fun scrollNewTabTo(sectionKey: String, tag: String): SemanticsNodeInteraction {
        waitForTag("new_tab_sheet_list")
        composeRule.onNodeWithTag("new_tab_sheet_list").performScrollToKey(sectionKey)
        waitForTag(tag)
        return composeRule.onNodeWithTag(tag).performScrollTo()
    }

    /**
     * Types [text] into the composer and triggers send via its semantics click action rather than a
     * fixed-coordinate touch, which can miss or cancel when the out-of-process IME opens and shifts
     * the composer upward via `imePadding()`.
     */
    fun sendComposerMessage(text: String, dismissKeyboardAfter: Boolean = false) {
        composeRule.onNodeWithTag("composer_input").performTextInput(text)
        composeRule.onNodeWithTag("send_button").performSemanticsAction(SemanticsActions.OnClick)
        waitForCondition("composer_input to clear after sending '$text'", timeoutMs = 5_000L) {
            val nodes = composeRule.onAllNodesWithTag("composer_input").fetchSemanticsNodes()
            nodes.isEmpty() ||
                nodes.all { node ->
                    node.config
                        .getOrNull(SemanticsProperties.EditableText)
                        ?.text
                        .orEmpty()
                        .isEmpty()
                }
        }
        if (dismissKeyboardAfter) closeSoftKeyboard()
    }

    /**
     * Sets `new_tab_name_input` to [title], dismisses the IME, and verifies the field retains
     * [title] after focus/IME blur settles.
     */
    fun enterNewTabName(title: String) {
        repeat(NEW_TAB_NAME_INPUT_MAX_ATTEMPTS) { attempt ->
            scrollNewTabTo("tab_name", "new_tab_name_input").performTextReplacement(title)
            closeSoftKeyboard()
            val current =
                scrollNewTabTo("tab_name", "new_tab_name_input")
                    .fetchSemanticsNode()
                    .config
                    .getOrNull(SemanticsProperties.EditableText)
                    ?.text
            if (current == title) return
            if (attempt == NEW_TAB_NAME_INPUT_MAX_ATTEMPTS - 1) {
                assertEquals(
                    "new_tab_name_input did not retain '$title' after IME dismissal",
                    title,
                    current,
                )
            }
        }
    }

    /**
     * Submits the open NewTabSheet and waits for the sheet to close before matching
     * [expectedTitle].
     */
    fun submitNewTab(expectedTitle: String) {
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("create_tab_button")
            .performSemanticsAction(SemanticsActions.OnClick)
        waitForTagGone("create_tab_button")
        waitForText(expectedTitle)
    }

    fun connectDirectlyThroughUi(
        targetDaemon: FakeAgentsTermDaemon,
        token: String = targetDaemon.token,
    ) {
        composeRule.onNodeWithTag("mode_direct_uri").performClick()
        composeRule
            .onNodeWithTag("host_input")
            .performScrollTo()
            .performTextReplacement(targetDaemon.host)
        composeRule
            .onNodeWithTag("port_input")
            .performScrollTo()
            .performTextReplacement(targetDaemon.port.toString())
        composeRule.onNodeWithTag("token_input").performScrollTo().performTextReplacement(token)
        closeSoftKeyboard()
        composeRule
            .onNodeWithTag("connect_button")
            .performScrollTo()
            .performSemanticsAction(SemanticsActions.OnClick)
    }

    companion object {
        private const val NEW_TAB_NAME_INPUT_MAX_ATTEMPTS = 3

        /**
         * On failure, appends which window holds input focus. A system dialog on a CI emulator (for
         * example "System UI isn't responding") can steal window focus from the app, and the stack
         * trace alone does not show what is on top.
         */
        fun windowFocusDiagnosticsRule(): TestRule = TestRule { base, _ ->
            object : Statement() {
                override fun evaluate() {
                    try {
                        base.evaluate()
                    } catch (t: Throwable) {
                        if ("[window focus at failure]" in t.message.orEmpty()) throw t
                        val focus = queryWindowFocusDiagnostics()
                        throw AssertionError("${t.message}\n[window focus at failure] $focus", t)
                    }
                }
            }
        }

        fun shell(command: String): String {
            val fd =
                InstrumentationRegistry.getInstrumentation()
                    .uiAutomation
                    .executeShellCommand(command)
            return ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use {
                it.readText()
            }
        }

        fun queryWindowFocusDiagnostics(): String = runCatching {
            val lines =
                sequenceOf("dumpsys window displays", "dumpsys window")
                    .map { shell(it) }
                    .map { output ->
                        output
                            .lineSequence()
                            .filter {
                                "mCurrentFocus" in it ||
                                    "mFocusedApp" in it ||
                                    "mObscuringWindow" in it
                            }
                            .map { it.trim() }
                            .distinct()
                            .toList()
                    }
                    .firstOrNull { it.isNotEmpty() }
                    .orEmpty()
            if (lines.isEmpty()) "(none found)" else lines.joinToString(" | ")
        }
            .getOrElse { "unavailable: $it" }
    }
}
