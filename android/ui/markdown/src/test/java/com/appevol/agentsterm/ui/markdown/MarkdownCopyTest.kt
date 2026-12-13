package com.appevol.agentsterm.ui.markdown

import androidx.activity.ComponentActivity
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * #39: selecting a message and tapping "Copy" must give the message's own text. The no-break spaces
 * that pad inline code chips and the zero-width break hints are layout only; in a copied shell
 * command they would be invisible and break it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [NoMagnifier::class])
class MarkdownCopyTest {

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun copyingSelectedTextLeavesOutChipPaddingAndBreakHints() {
        val selection = SelectionToolbarTestHarness()
        compose.setContent {
            selection.Provide {
                AgentsTermTheme {
                    MarkdownText(
                        markdown = "Run `gradle :app:connectedDebugAndroidTest --stacktrace` now",
                    )
                }
            }
        }
        compose.onNodeWithText("Run", substring = true).performTouchInput { longClick() }
        compose.waitForIdle()
        val selectAll = compose.runOnUiThread {
            selection.toolbar.action(TextContextMenuKeys.SelectAllKey)
        }
        assertNotNull("long press selects text and opens the toolbar", selectAll)
        compose.runOnUiThread { checkNotNull(selectAll).invoke() }
        compose.waitForIdle()
        compose.runOnUiThread {
            checkNotNull(selection.toolbar.action(TextContextMenuKeys.CopyKey)).invoke()
        }
        compose.waitForIdle()
        assertEquals(
            "Run gradle :app:connectedDebugAndroidTest --stacktrace now",
            selection.copiedText,
        )
    }
}
