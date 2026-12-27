package com.appevol.agentsterm.ui

import android.view.Window
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.SecureFlagPolicy
import com.appevol.agentsterm.BuildConfig
import com.appevol.agentsterm.ui.settings.findActivityOrNull
import java.util.WeakHashMap

/**
 * Tracks nested `FLAG_SECURE` holders per [Window] so overlapping credential surfaces (e.g., a
 * dialog opened over a credential screen) never clear `FLAG_SECURE` prematurely, and restores the
 * window's original flag state when the last holder leaves composition.
 */
internal object WindowSecureFlagTracker {
    private data class Entry(
        val originallySecure: Boolean,
        var count: Int,
    )

    private val entries = WeakHashMap<Window, Entry>()

    fun acquire(window: Window) {
        val existing = entries[window]
        if (existing != null) {
            existing.count += 1
        } else {
            val originallySecure =
                (window.attributes?.flags ?: 0) and WindowManager.LayoutParams.FLAG_SECURE != 0
            entries[window] = Entry(originallySecure = originallySecure, count = 1)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(window: Window) {
        val existing = entries[window] ?: return
        existing.count -= 1
        if (existing.count <= 0) {
            entries.remove(window)
            if (!existing.originallySecure) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }
}

/**
 * Default policy for protecting visible plaintext credentials with
 * [WindowManager.LayoutParams.FLAG_SECURE]: enabled on non-debug builds (`release`, `benchmark`) to
 * block Recents thumbnails, system screenshots, and screen capture while raw credentials are on
 * screen, while left off in `debug` builds so QA and debug E2E tooling can screenshot flows.
 */
internal fun defaultSecureCredentialWindows(): Boolean = !BuildConfig.DEBUG

internal fun credentialDialogSecurePolicy(
    secureWindowEnabled: Boolean = defaultSecureCredentialWindows(),
): SecureFlagPolicy =
    if (secureWindowEnabled) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit

/**
 * Sets [WindowManager.LayoutParams.FLAG_SECURE] on the host Activity's window while this composable
 * is in composition and [enabled] is true, and restores the prior flag state on dispose.
 */
@Composable
fun SecureWindowEffect(enabled: Boolean = defaultSecureCredentialWindows()) {
    if (!enabled) return
    val context = LocalContext.current
    val window = context.findActivityOrNull()?.window ?: return
    DisposableEffect(window) {
        WindowSecureFlagTracker.acquire(window)
        onDispose { WindowSecureFlagTracker.release(window) }
    }
}
