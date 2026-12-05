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
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until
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
                .appendQueryParameter("ssh_port", sshPort)
                .appendQueryParameter("daemon_port", daemonPort)
                .build()
        val intent =
            Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(targetPackage)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            }
        InstrumentationRegistry.getInstrumentation().context.startActivity(intent)
        assertTrue(
            "Target package $targetPackage did not launch",
            device.wait(Until.hasObject(By.pkg(targetPackage).depth(0)), LAUNCH_WAIT_MS),
        )
        waitForObject(By.res("ssh_host_input"), LAUNCH_WAIT_MS)
    }

    private fun submitSshBootstrap(sshPass: String) {
        val authPassword = scrollUntilFound(By.res("auth_password"), maxSwipes = 6)
        authPassword.click()

        val passwordInput = scrollUntilFound(By.res("ssh_password_input"), maxSwipes = 4)
        passwordInput.click()
        passwordInput.text = sshPass
        hideSoftKeyboardIfVisible()

        val bootstrapButton = scrollUntilFound(By.res("ssh_bootstrap_button"), maxSwipes = 6)
        bootstrapButton.click()
    }

    private fun confirmHostKeyAndWaitForWorkspace() {
        val confirmButton = waitForObject(By.res("ssh_confirm_host_key_button"), HOST_KEY_WAIT_MS)
        val fingerprintText = device.findObject(By.res("ssh_host_key_dialog_fingerprint"))?.text
        assertNotNull("Expected ssh_host_key_dialog_fingerprint in dialog", fingerprintText)
        assertTrue(
            "Expected SHA256 host key fingerprint, got: $fingerprintText",
            fingerprintText.orEmpty().contains("SHA256:"),
        )
        confirmButton.click()
        waitForObject(By.res("top_new_tab_button"), BOOTSTRAP_WAIT_MS)
    }

    private fun enableRemoteInspectionAndControl() {
        waitForObject(By.res("overflow_menu_button"), SHORT_WAIT_MS).click()
        waitForObject(By.res("menu_app_settings"), SHORT_WAIT_MS).click()
        waitForObject(By.res("settings_back_button"), SHORT_WAIT_MS)

        ensureSwitchChecked("debug_sharing_switch")
        ensureSwitchChecked("debug_remote_inspection_switch")
        ensureSwitchChecked("debug_remote_control_switch")

        waitForObject(By.res("settings_back_button"), SHORT_WAIT_MS).click()
        waitForObject(By.res("top_new_tab_button"), SHORT_WAIT_MS)
    }

    private fun ensureSwitchChecked(resId: String) {
        val toggle = scrollUntilFound(By.res(resId), maxSwipes = 10)
        if (!toggle.isChecked) {
            toggle.click()
            val deadline = SystemClock.uptimeMillis() + SHORT_WAIT_MS
            while (SystemClock.uptimeMillis() < deadline) {
                val refreshed = device.findObject(By.res(resId))
                if (refreshed?.isChecked == true) return
                SystemClock.sleep(POLL_MS)
            }
            val finalState = device.findObject(By.res(resId))?.isChecked
            assertTrue("Switch '$resId' did not become checked (state=$finalState)", finalState == true)
        }
    }

    private fun scrollUntilFound(selector: BySelector, maxSwipes: Int): UiObject2 {
        device.wait(Until.findObject(selector), QUICK_FIND_MS)?.let {
            return it
        }
        val width = device.displayWidth
        val height = device.displayHeight
        val startX = width / 2
        val startY = (height * 0.72f).toInt()
        val endY = (height * 0.28f).toInt()
        repeat(maxSwipes) {
            device.swipe(startX, startY, startX, endY, SWIPE_STEPS)
            device.wait(Until.findObject(selector), QUICK_FIND_MS)?.let {
                return it
            }
        }
        throw AssertionError("Could not find UI element matching $selector after $maxSwipes scrolls")
    }

    private fun waitForObject(selector: BySelector, timeoutMs: Long): UiObject2 {
        val found = device.wait(Until.findObject(selector), timeoutMs)
        assertNotNull("Timed out after ${timeoutMs}ms waiting for $selector", found)
        return requireNotNull(found)
    }

    private fun hideSoftKeyboardIfVisible() {
        val imeOutput = device.executeShellCommand("dumpsys input_method")
        if ("mInputShown=true" in imeOutput) {
            device.pressBack()
            SystemClock.sleep(SETTLE_MS)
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
        val roots =
            buildList {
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
        const val IDLE_TIMEOUT_MS = 500L
        const val SELECTOR_TIMEOUT_MS = 500L
        const val QUICK_FIND_MS = 1_500L
        const val SHORT_WAIT_MS = 15_000L
        const val LAUNCH_WAIT_MS = 20_000L
        const val HOST_KEY_WAIT_MS = 25_000L
        const val UPLOAD_WAIT_MS = 30_000L
        const val BOOTSTRAP_WAIT_MS = 60_000L
        const val SHARE_CHOOSER_WAIT_MS = 10_000L
        const val SETTLE_MS = 400L
        const val POLL_MS = 250L
        const val SWIPE_STEPS = 20
    }
}
