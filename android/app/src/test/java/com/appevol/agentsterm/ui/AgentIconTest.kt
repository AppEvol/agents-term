package com.appevol.agentsterm.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w411dp-h900dp-420dpi")
class AgentIconTest {

    @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun emptyChatStateRendersDistinctHarnessIcons() {
        var agent by mutableStateOf<AgentKind>(AgentKind.Agy)
        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab =
                        TabRecord(
                            id = "tab_${agent.wireValue}",
                            title = "${agent.wireValue} · agents-term",
                            agent = agent,
                            cwd = "/home/ned/projects/agents-term",
                        ),
                    messages = emptyList(),
                    isLoading = false,
                    isConnected = true,
                    actions = ChatWorkspaceActions(),
                )
            }
        }

        val captured =
            listOf(AgentKind.Agy, AgentKind.Claude, AgentKind.Codex, AgentKind.Shell).associate {
                candidate ->
                agent = candidate
                composeRule.waitForIdle()
                candidate.wireValue to captureNodeBitmap("empty_chat_agent_icon")
            }

        assertDistinctBitmaps(captured)
    }

    @Test
    fun assistantMessageHeaderRendersDistinctHarnessIcons() {
        var agent by mutableStateOf<AgentKind>(AgentKind.Agy)
        composeRule.setContent {
            AgentsTermTheme {
                ChatWorkspace(
                    tab =
                        TabRecord(
                            id = "tab_${agent.wireValue}",
                            title = "${agent.wireValue} · agents-term",
                            agent = agent,
                            cwd = "/home/ned/projects/agents-term",
                        ),
                    messages =
                        listOf(
                            ChatMessage(
                                id = "msg_1",
                                tabId = "tab_${agent.wireValue}",
                                role = MessageRole.ASSISTANT,
                                text = "Ready.",
                            ),
                        ),
                    isLoading = false,
                    isConnected = true,
                    actions = ChatWorkspaceActions(),
                )
            }
        }

        val captured =
            listOf(AgentKind.Agy, AgentKind.Claude, AgentKind.Codex, AgentKind.Shell).associate {
                candidate ->
                agent = candidate
                composeRule.waitForIdle()
                candidate.wireValue to captureNodeBitmap("assistant_header_agent_icon")
            }

        assertDistinctBitmaps(captured)
    }

    private fun captureNodeBitmap(tag: String): Bitmap {
        val bounds =
            composeRule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val view = composeRule.activity.window.decorView
        val full = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        composeRule.runOnUiThread { view.draw(Canvas(full)) }
        val offset = IntArray(2)
        composeRule.runOnUiThread {
            composeRule.activity
                .findViewById<android.view.View>(android.R.id.content)
                .getLocationInWindow(offset)
        }
        val left = (offset[0] + bounds.left.toInt()).coerceIn(0, full.width - 1)
        val top = (offset[1] + bounds.top.toInt()).coerceIn(0, full.height - 1)
        val width = bounds.width.toInt().coerceIn(1, full.width - left)
        val height = bounds.height.toInt().coerceIn(1, full.height - top)
        return Bitmap.createBitmap(full, left, top, width, height)
    }

    private fun assertDistinctBitmaps(bitmaps: Map<String, Bitmap>) {
        val entries = bitmaps.entries.toList()
        for (i in entries.indices) {
            for (j in i + 1 until entries.size) {
                val (aName, aBitmap) = entries[i]
                val (bName, bBitmap) = entries[j]
                assertFalse(
                    "Expected $aName and $bName to render distinct harness icons",
                    aBitmap.sameAs(bBitmap),
                )
            }
        }
    }
}
