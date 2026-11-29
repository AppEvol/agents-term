package com.appevol.agentsterm.ui.markdown

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w448dp-h915dp-420dpi")
class MarkdownTableUiTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun markdownTableRelayoutsColumnsWhenParentWidthChanges() {
        val markdown =
            """
            | Column One | Column Two |
            | --- | --- |
            | Alpha beta gamma delta | Epsilon zeta eta theta |
            | Iota kappa lambda mu | Nu xi omicron pi |
            """
                .trimIndent()
        var containerWidth by mutableStateOf(420.dp)

        composeRule.setContent {
            AgentsTermTheme {
                Box(
                    modifier = Modifier.width(containerWidth).testTag("table_container"),
                ) {
                    MarkdownText(markdown = markdown)
                }
            }
        }
        composeRule.waitForIdle()

        val wideBounds =
            composeRule.onNodeWithTag("table_container").fetchSemanticsNode().boundsInRoot

        // Narrow the parent container: cells must wrap into taller rows instead of keeping stale
        // wide widths.
        containerWidth = 220.dp
        composeRule.waitForIdle()
        val narrowBounds =
            composeRule.onNodeWithTag("table_container").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Expected table height to increase when parent width narrows from 420dp to 220dp " +
                "(wide=${wideBounds.height}, narrow=${narrowBounds.height})",
            narrowBounds.height > wideBounds.height,
        )

        // Widening back must re-measure and restore the original shorter height.
        containerWidth = 420.dp
        composeRule.waitForIdle()
        val restoredBounds =
            composeRule.onNodeWithTag("table_container").fetchSemanticsNode().boundsInRoot
        assertEquals(wideBounds.height, restoredBounds.height, 1f)
    }
}
