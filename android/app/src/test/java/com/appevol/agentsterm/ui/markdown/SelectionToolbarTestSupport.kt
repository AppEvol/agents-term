package com.appevol.agentsterm.ui.markdown

import android.widget.Magnifier
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.foundation.text.selection.LocalTextClassifierCoroutineContext
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Selecting text shows the platform magnifier, which draws to a surface that Robolectric does not
 * have. The magnifier is not under test, so it does nothing here.
 */
@Implements(Magnifier::class)
class NoMagnifier {
    // The parameters are unused, but the signature has to match the method it replaces.
    @Suppress("UnusedParameter")
    @Implementation
    fun show(sourceX: Float, sourceY: Float, magnifierX: Float, magnifierY: Float) = Unit

    @Implementation fun dismiss() = Unit

    @Implementation fun update() = Unit
}

internal class FakeClipboard(
    private val real: Clipboard,
    private val onCopy: (String?) -> Unit = {},
) : Clipboard {
    var copied: String? = null
        private set

    override val nativeClipboard
        get() = real.nativeClipboard

    override suspend fun getClipEntry(): ClipEntry? = null

    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
        val text = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
        copied = text
        onCopy(text)
    }
}

/** Stands in for the floating Copy / Select all toolbar and exposes its active actions. */
internal class FakeTextContextMenuProvider : TextContextMenuProvider {
    private var dataProvider: TextContextMenuDataProvider? = null
    private var session: TextContextMenuSession? = null

    fun action(key: Any): (() -> Unit)? {
        val activeSession = session ?: return null
        val item =
            dataProvider?.data()?.components?.filterIsInstance<TextContextMenuItem>()?.firstOrNull {
                it.key == key
            } ?: return null
        return { item.onClick.invoke(activeSession) }
    }

    override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider) {
        val closed = CompletableDeferred<Unit>()
        val activeSession =
            object : TextContextMenuSession {
                override fun close() {
                    closed.complete(Unit)
                }
            }
        this.dataProvider = dataProvider
        this.session = activeSession
        try {
            closed.await()
        } finally {
            if (this.session === activeSession) {
                this.session = null
                this.dataProvider = null
            }
        }
    }
}

/**
 * Captures selection toolbar actions and clipboard copies deterministically under Robolectric.
 *
 * Overrides [LocalTextClassifierCoroutineContext] with [EmptyCoroutineContext] so Compose's
 * `PlatformSelectionBehaviors` does not hop onto untracked `Dispatchers.IO` during long-press
 * selection or toolbar display (which would otherwise race `composeRule.waitForIdle()`).
 */
internal class SelectionToolbarTestHarness {
    val toolbar = FakeTextContextMenuProvider()
    var copiedText: String? = null
        private set

    @Composable
    fun Provide(content: @Composable () -> Unit) {
        val real = LocalClipboard.current
        val clipboard = remember(real) { FakeClipboard(real) { copiedText = it } }
        CompositionLocalProvider(
            LocalClipboard provides clipboard,
            LocalTextContextMenuToolbarProvider provides toolbar,
            LocalTextClassifierCoroutineContext provides EmptyCoroutineContext,
            content = content,
        )
    }
}
