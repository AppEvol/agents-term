package com.appevol.agentsterm.releasee2e

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Self-instrumenting UiAutomator driver for the R8-minified, non-debuggable `:app:releaseE2e` APK.
 *
 * Handles only the OS-level steps that `agents_term_app_cli` cannot perform itself:
 * 1. Initial launch via `agentsterm://ssh?...`, real JSch SSH bootstrap against Docker `sshd`,
 *    host-key confirmation, and enabling Settings > Debug sharing + Remote inspection + Remote
 *    control.
 * 2. Staging a real PNG on the Android clipboard via `FileProvider` + triggering `ACTION_PASTE`
 *    into the composer.
 * 3. Verifying and dismissing Android's system Share Sheet chooser after HTML artifact export.
 *
 * Once `agents_term_app_cli` is enabled in step 1, the host Python test suite drives all remaining
 * flows directly through the real `agents_term_app_cli` binary.
 */
@RunWith(AndroidJUnit4::class)
class ReleaseE2eUiHelperTest {
    private lateinit var device: UiDevice

    @Before
    fun setUp() {
        val configurator = Configurator.getInstance()
        configurator.waitForIdleTimeout = IDLE_TIMEOUT_MS
        configurator.waitForSelectorTimeout = SELECTOR_TIMEOUT_MS
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
    }

    @Test
    fun bootstrapOverRealSshAndEnableAppCli() {
        val targetPackage = arg("targetPackage", DEFAULT_TARGET_PACKAGE)
        val sshHost = arg("sshHost", "127.0.0.1")
        val sshPort = arg("sshPort", "2222")
        val sshUser = arg("sshUser", "vmuser")
        val sshPass = arg("sshPass", "agentsterm-e2e-pass")
        val daemonPort = arg("daemonPort", "7591")

        launchSshAutofill(targetPackage, sshHost, sshPort, sshUser, daemonPort)
        submitSshBootstrap(sshPass)
        confirmHostKeyAndWaitForWorkspace()
        enableRemoteInspectionAndControl()
    }

    @Test
    fun pasteClipboardImageIntoComposer() {
        val targetPackage = arg("targetPackage", DEFAULT_TARGET_PACKAGE)
        val context = InstrumentationRegistry.getInstrumentation().context
        val imageFile = createStagedPng(context)
        val imageBytes = imageFile.length().toInt()
        val uri =
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.testfileprovider",
                imageFile,
            )
        context.grantUriPermission(targetPackage, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newUri(context.contentResolver, "screenshot", uri))
        }

        val composer = waitForObject(By.res("composer_input"), SHORT_WAIT_MS)
        composer.click()
        SystemClock.sleep(SETTLE_MS)

        val pastedViaA11y = performAccessibilityPaste("composer_input")
        if (!pastedViaA11y) {
            device.pressKeyCode(KeyEvent.KEYCODE_PASTE)
        }
        waitForObject(By.desc("Attached image"), UPLOAD_WAIT_MS)

        val status = Bundle().apply { putInt("stagedImageBytes", imageBytes) }
        InstrumentationRegistry.getInstrumentation().sendStatus(Activity.RESULT_OK, status)
    }

    @Test
    fun verifyAndDismissSystemShareChooser() {
        val targetPackage = arg("targetPackage", DEFAULT_TARGET_PACKAGE)
        val deadline = SystemClock.uptimeMillis() + SHARE_CHOOSER_WAIT_MS
        var leftTargetApp = false
        while (SystemClock.uptimeMillis() < deadline) {
            val currentPkg = device.currentPackageName.orEmpty()
            if (currentPkg.isNotEmpty() && currentPkg != targetPackage) {
                leftTargetApp = true
                break
            }
            SystemClock.sleep(POLL_MS)
        }
        assertTrue(
            "Expected Android share chooser to open outside $targetPackage, " +
                "but currentPackageName remained '${device.currentPackageName}'",
            leftTargetApp,
        )
        device.pressBack()
        val returned =
            device.wait(Until.hasObject(By.pkg(targetPackage).depth(0)), SHARE_CHOOSER_WAIT_MS)
        if (!returned) {
            // Some Android versions require a second Back to dismiss the resolver sheet completely.
            device.pressBack()
            assertTrue(
                "Expected $targetPackage to return to foreground after dismissing share chooser",
                device.wait(Until.hasObject(By.pkg(targetPackage).depth(0)), SHARE_CHOOSER_WAIT_MS),
            )
        }
    }

    private fun launchSshAutofill(
        targetPackage: String,
        sshHost: String,
        sshPort: String,
        sshUser: String,
        daemonPort: String,
    ) {
        val uri =
            Uri.Builder()
                .scheme("agentsterm")
                .authority("ssh")
                .appendQueryParameter("host", sshHost)
                .appendQueryParameter("user", sshUser)
                .appendQueryParameter("sshPort", sshPort)
                .appendQueryParameter("daemonPort", daemonPort)
                .appendQueryParameter("auth", "password")
                .build()
        val intent =
            Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(targetPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        dismissSystemErrorDialogs()
        InstrumentationRegistry.getInstrumentation().context.startActivity(intent)
        var launched =
            device.wait(Until.hasObject(By.pkg(targetPackage).depth(0)), LAUNCH_WAIT_MS / 2)
        if (!launched) {
            // The dialog can also appear while the app is starting.
            dismissSystemErrorDialogs()
            launched =
                device.wait(Until.hasObject(By.pkg(targetPackage).depth(0)), LAUNCH_WAIT_MS / 2)
        }
        if (!launched) {
            throw AssertionError(
                "Target package $targetPackage did not launch within ${LAUNCH_WAIT_MS}ms.\n" +
                    describeForegroundState(),
            )
        }
        waitForObject(By.res("ssh_host_input"), LAUNCH_WAIT_MS)
        hideSoftKeyboardIfVisible()
    }

    /**
     * Closes a system "isn't responding" or "keeps stopping" dialog. The emulator shares the CI
     * runner's CPU with the Gradle build that runs before this suite, so the launcher can stop
     * responding and leave its dialog up. `hide_error_dialogs` does not remove a dialog that is
     * already showing, and while it is up the app launches underneath it, invisible to UiAutomator.
     */
    private fun dismissSystemErrorDialogs() {
        device.executeShellCommand("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS")
        val button =
            device.findObject(By.res("android:id/aerr_wait"))
                ?: device.findObject(By.res("android:id/aerr_close"))
                ?: return
        runCatching { button.click() }
        SystemClock.sleep(SETTLE_MS)
    }

    private fun submitSshBootstrap(sshPass: String) {
        hideSoftKeyboardIfVisible()
        if (device.findObject(By.res("ssh_password_input")) == null) {
            clickSafely(By.res("auth_password"), maxSwipes = 6)
        }

        setTextSafely(By.res("ssh_password_input"), sshPass, maxSwipes = 6)
        hideSoftKeyboardIfVisible()

        if (!ensureBootstrapButtonEnabled()) {
            // Retry once with explicit focus in case direct ACTION_SET_TEXT was ignored.
            setTextSafely(By.res("ssh_password_input"), sshPass, maxSwipes = 6, focusFirst = true)
            hideSoftKeyboardIfVisible()
            assertTrue(
                "Expected ssh_bootstrap_button to become enabled after entering SSH password.\n" +
                    summarizeVisibleHierarchy(),
                ensureBootstrapButtonEnabled(),
            )
        }
        clickSafely(By.res("ssh_bootstrap_button"), maxSwipes = 6)
    }

    private fun ensureBootstrapButtonEnabled(): Boolean {
        val selector = By.res("ssh_bootstrap_button")
        repeat(STALE_RETRIES) { attempt ->
            try {
                scrollUntilFound(selector, maxSwipes = 6)
                val deadline = SystemClock.uptimeMillis() + QUICK_FIND_MS
                while (SystemClock.uptimeMillis() < deadline) {
                    val btn = device.findObject(selector)
                    if (btn?.isEnabled == true) return true
                    SystemClock.sleep(POLL_MS)
                }
                return device.findObject(selector)?.isEnabled == true
            } catch (e: StaleObjectException) {
                if (attempt == STALE_RETRIES - 1) throw e
                SystemClock.sleep(SETTLE_MS)
            }
        }
        return false
    }

    private fun confirmHostKeyAndWaitForWorkspace() {
        // Compose Dialog windows do not inherit testTagsAsResourceId from MainActivity's root Box,
        // so locate the host-key fingerprint and confirmation button by visible text.
        // Also handle already-trusted retries cleanly when the app jumps directly to Workspace.
        val confirmSelector = By.text("Trust & Connect")
        val workspaceSelector = By.res("quick_tab_new_button")
        val deadline = SystemClock.uptimeMillis() + BOOTSTRAP_WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (device.findObject(confirmSelector) != null) {
                val fingerprintText = device.findObject(By.textContains("SHA256:"))?.text
                assertNotNull(
                    "Expected SHA256 host key fingerprint in host-key dialog",
                    fingerprintText,
                )
                assertTrue(
                    "Expected SHA256 host key fingerprint, got: $fingerprintText",
                    fingerprintText.orEmpty().contains("SHA256:"),
                )
                clickSafely(confirmSelector, maxSwipes = 0, waitMs = HOST_KEY_WAIT_MS)
                waitForObject(workspaceSelector, BOOTSTRAP_WAIT_MS)
                return
            }
            if (device.findObject(workspaceSelector) != null) {
                return
            }
            SystemClock.sleep(POLL_MS)
        }
        throw AssertionError(
            "Timed out after ${BOOTSTRAP_WAIT_MS}ms waiting for host-key dialog or workspace.\n" +
                summarizeVisibleHierarchy(),
        )
    }

    private fun enableRemoteInspectionAndControl() {
        clickSafely(By.res("overflow_menu_button"), maxSwipes = 0, waitMs = SHORT_WAIT_MS)
        // DropdownMenu renders in a separate Compose Popup window that does not inherit
        // testTagsAsResourceId from MainActivity.
        clickSafely(By.text("Settings & Debug"), maxSwipes = 0, waitMs = SHORT_WAIT_MS)
        waitForObject(By.res("settings_back_button"), SHORT_WAIT_MS)

        ensureSwitchChecked("debug_sharing_switch")
        ensureSwitchChecked("debug_remote_inspection_switch")
        ensureSwitchChecked("debug_remote_control_switch")

        clickSafely(By.res("settings_back_button"), maxSwipes = 0, waitMs = SHORT_WAIT_MS)
        waitForObject(By.res("quick_tab_new_button"), SHORT_WAIT_MS)
    }

    private fun ensureSwitchChecked(resId: String) {
        val selector = By.res(resId)
        repeat(STALE_RETRIES) { attempt ->
            try {
                val toggle = scrollUntilFound(selector, maxSwipes = 14)
                val bounds = toggle.visibleBounds
                if (bounds.bottom > device.displayHeight - NAV_BAR_MARGIN_PX) {
                    val x = device.displayWidth / 2
                    val startY = (device.displayHeight * 0.62f).toInt()
                    val endY = (device.displayHeight * 0.42f).toInt()
                    device.swipe(x, startY, x, endY, SWIPE_STEPS)
                    SystemClock.sleep(SETTLE_MS)
                } else if (bounds.top < TOP_BAR_MARGIN_PX) {
                    val x = device.displayWidth / 2
                    val startY = (device.displayHeight * 0.42f).toInt()
                    val endY = (device.displayHeight * 0.62f).toInt()
                    device.swipe(x, startY, x, endY, SWIPE_STEPS)
                    SystemClock.sleep(SETTLE_MS)
                }
                val current = waitForObject(selector, SHORT_WAIT_MS)
                if (current.isChecked) return
                current.click()
                val deadline = SystemClock.uptimeMillis() + SHORT_WAIT_MS
                while (SystemClock.uptimeMillis() < deadline) {
                    val refreshed = device.findObject(selector)
                    if (refreshed?.isChecked == true) return
                    SystemClock.sleep(POLL_MS)
                }
                val finalState = device.findObject(selector)?.isChecked
                assertTrue(
                    "Switch '$resId' did not become checked (state=$finalState)",
                    finalState == true,
                )
                return
            } catch (e: StaleObjectException) {
                if (attempt == STALE_RETRIES - 1) throw e
                SystemClock.sleep(SETTLE_MS)
            }
        }
    }

    private fun clickSafely(
        selector: BySelector,
        maxSwipes: Int,
        waitMs: Long = QUICK_FIND_MS,
    ) {
        repeat(STALE_RETRIES) { attempt ->
            try {
                val target =
                    if (maxSwipes > 0) {
                        scrollUntilFound(selector, maxSwipes)
                    } else {
                        waitForObject(selector, waitMs)
                    }
                target.click()
                return
            } catch (e: StaleObjectException) {
                if (attempt == STALE_RETRIES - 1) throw e
                SystemClock.sleep(SETTLE_MS)
            }
        }
    }

    private fun setTextSafely(
        selector: BySelector,
        value: String,
        maxSwipes: Int,
        focusFirst: Boolean = false,
    ) {
        repeat(STALE_RETRIES) { attempt ->
            try {
                hideSoftKeyboardIfVisible()
                val field = scrollUntilFound(selector, maxSwipes)
                if (focusFirst) {
                    // Opening the soft keyboard can push the field out of the visible viewport;
                    // re-locate with IME-aware scrolling instead of a blind wait.
                    field.click()
                    SystemClock.sleep(SETTLE_MS)
                    scrollUntilFound(selector, maxSwipes = 4).text = value
                } else {
                    // Use ACTION_SET_TEXT directly so Gboard's password keyboard does not pop up
                    // over the form and hide the target field mid-input.
                    field.text = value
                }
                return
            } catch (e: StaleObjectException) {
                if (attempt == STALE_RETRIES - 1) throw e
                SystemClock.sleep(SETTLE_MS)
            }
        }
    }

    private fun scrollUntilFound(selector: BySelector, maxSwipes: Int): UiObject2 {
        device.wait(Until.findObject(selector), QUICK_FIND_MS)?.let {
            return it
        }
        val width = device.displayWidth
        val height = device.displayHeight
        val startX = width / 2
        // When the soft keyboard is visible, swipe strictly above it so drags scroll the app
        // container instead of landing on keyboard keys.
        val imeOpen = isSoftKeyboardVisible()
        // Use a gentle ~23-30% viewport drag at SWIPE_STEPS=80 (~400ms) so Android does not trigger
        // a fast fling that overshoots items between scroll checks.
        val lowerY = (height * if (imeOpen) 0.45f else 0.65f).toInt()
        val upperY = (height * if (imeOpen) 0.22f else 0.35f).toInt()
        repeat(maxSwipes) {
            device.swipe(startX, lowerY, startX, upperY, SWIPE_STEPS)
            device.wait(Until.findObject(selector), QUICK_FIND_MS)?.let {
                return it
            }
        }
        // Fallback: if the target was already scrolled above the viewport, walk back upward.
        repeat(maxSwipes) {
            device.swipe(startX, upperY, startX, lowerY, SWIPE_STEPS)
            device.wait(Until.findObject(selector), QUICK_FIND_MS)?.let {
                return it
            }
        }
        throw AssertionError(
            "Could not find UI element matching $selector after $maxSwipes down + $maxSwipes up scrolls.\n" +
                summarizeVisibleHierarchy(),
        )
    }

    private fun summarizeVisibleHierarchy(): String = runCatching {
        val out = ByteArrayOutputStream()
        device.dumpWindowHierarchy(out)
        val xml = out.toString(Charsets.UTF_8.name())
        val resIds =
            Regex("""resource-id="([^"]+)"""")
                .findAll(xml)
                .map { it.groupValues[1] }
                .filter { it.isNotBlank() }
                .distinct()
                .take(30)
                .toList()
        val texts =
            Regex("""text="([^"]+)"""")
                .findAll(xml)
                .map { it.groupValues[1] }
                .filter { it.isNotBlank() }
                .distinct()
                .take(20)
                .toList()
        "Visible resource-ids: $resIds\nVisible texts: $texts"
    }
        .getOrElse { "Failed to dump hierarchy: ${it.message}" }

    private fun waitForObject(selector: BySelector, timeoutMs: Long): UiObject2 {
        return device.wait(Until.findObject(selector), timeoutMs)
            ?: throw AssertionError(
                "Timed out after ${timeoutMs}ms waiting for $selector.\n" +
                    describeForegroundState(),
            )
    }

    /**
     * What is on screen when a wait gives up: the package UiAutomator sees in front, every
     * accessibility window, the window manager's focus, and the visible ids and texts. A wait can
     * time out while the app is running fine underneath another window, and this is the only place
     * that state is still current.
     */
    private fun describeForegroundState(): String {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val windows = runCatching {
            automation.windows.joinToString("\n") { window ->
                "  type=${window.type} layer=${window.layer} active=${window.isActive} " +
                    "focused=${window.isFocused} title=${window.title} " +
                    "package=${window.root?.packageName}"
            }
        }
            .getOrElse { "  failed to list windows: ${it.message}" }
        val focus = runCatching {
            device
                .executeShellCommand("dumpsys window windows")
                .lineSequence()
                .filter { line -> FOCUS_KEYS.any { it in line } }
                .joinToString("\n") { "  ${it.trim()}" }
        }
            .getOrElse { "  failed to read window focus: ${it.message}" }
        return "Current package: ${runCatching { device.currentPackageName }.getOrNull()}\n" +
            "Accessibility windows:\n$windows\n" +
            "Window focus:\n$focus\n" +
            summarizeVisibleHierarchy()
    }

    private fun isSoftKeyboardVisible(): Boolean =
        "mInputShown=true" in device.executeShellCommand("dumpsys input_method")

    private fun hideSoftKeyboardIfVisible() {
        if (!isSoftKeyboardVisible()) return
        device.pressBack()
        val deadline = SystemClock.uptimeMillis() + KEYBOARD_HIDE_WAIT_MS
        while (SystemClock.uptimeMillis() < deadline) {
            if (!isSoftKeyboardVisible()) return
            SystemClock.sleep(POLL_MS)
        }
    }

    private fun createStagedPng(context: Context): File {
        val dir = File(context.cacheDir, "test_images").apply { mkdirs() }
        val file = File(dir, "release_e2e_shot.png")
        val bitmap = Bitmap.createBitmap(540, 960, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(28, 110, 210))
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun performAccessibilityPaste(resId: String): Boolean {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val roots = buildList {
            automation.rootInActiveWindow?.let(::add)
            for (window in automation.windows) {
                window.root?.let(::add)
            }
        }
        for (root in roots) {
            val matches = root.findAccessibilityNodeInfosByViewId(resId)
            for (node in matches) {
                if (node.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    return true
                }
            }
            val foundByScan = findNodeByViewIdSuffix(root, resId)
            if (foundByScan?.performAction(AccessibilityNodeInfo.ACTION_PASTE) == true) {
                return true
            }
        }
        return false
    }

    private fun findNodeByViewIdSuffix(
        node: AccessibilityNodeInfo,
        suffix: String,
    ): AccessibilityNodeInfo? {
        val viewId = node.viewIdResourceName
        if (viewId != null && (viewId == suffix || viewId.endsWith("/$suffix"))) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val hit = findNodeByViewIdSuffix(child, suffix)
            if (hit != null) return hit
        }
        return null
    }

    private fun arg(key: String, default: String): String =
        InstrumentationRegistry.getArguments().getString(key)?.takeIf { it.isNotBlank() } ?: default

    private companion object {
        const val DEFAULT_TARGET_PACKAGE = "com.appevol.agentsterm"
        val FOCUS_KEYS = listOf("mCurrentFocus", "mFocusedApp", "mInputMethodWindow")
        const val IDLE_TIMEOUT_MS = 500L
        const val SELECTOR_TIMEOUT_MS = 500L
        const val QUICK_FIND_MS = 1_500L
        const val SHORT_WAIT_MS = 15_000L
        const val LAUNCH_WAIT_MS = 20_000L
        const val HOST_KEY_WAIT_MS = 25_000L
        const val UPLOAD_WAIT_MS = 30_000L
        const val BOOTSTRAP_WAIT_MS = 60_000L
        const val SHARE_CHOOSER_WAIT_MS = 10_000L
        const val KEYBOARD_HIDE_WAIT_MS = 3_000L
        const val SETTLE_MS = 400L
        const val POLL_MS = 250L
        const val SWIPE_STEPS = 80
        const val STALE_RETRIES = 4
        const val TOP_BAR_MARGIN_PX = 240
        const val NAV_BAR_MARGIN_PX = 160
    }
}
