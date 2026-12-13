package com.appevol.agentsterm.ui.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.core.graphics.createBitmap
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.desktop.DesktopFrame
import com.appevol.agentsterm.desktop.DesktopStreamState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp")
class DesktopUiTest {
    @get:Rule val composeRule = createComposeRule()

    /** Counts who is watching and what was asked for, like the controller behind the UI. */
    private class Recorder {
        var watchers = 0
        val calls = mutableListOf<String>()
        val expanded = MutableStateFlow(true)
        val streamState = MutableStateFlow(DesktopStreamState.CONNECTING)
        val source =
            DesktopUiSource(
                streamState = streamState,
                isPaneExpanded = expanded,
                watch = {
                    watchers++
                    AutoCloseable { watchers-- }
                },
                onSetPaneExpanded = { expanded.value = it },
                onOpenViewer = { calls += "viewer" },
                onStart = { calls += "start" },
                onStop = { calls += "stop" },
                onRefresh = { calls += "refresh" },
            )
    }

    private val running = DesktopStatus(state = DesktopState.RUNNING, width = 1280, height = 720)

    /** The status sits inside the title bar, which reads as one button to accessibility. */
    private fun paneStatus() =
        composeRule.onNodeWithTag("desktop_pane_status", useUnmergedTree = true)

    @Test
    fun paneAppearsWithTheDesktopAndStreamsOnlyWhileItsPictureShows() {
        val recorder = Recorder()
        var status by mutableStateOf(DesktopStatus(state = DesktopState.STOPPED))
        composeRule.setContent {
            AgentsTermTheme { DesktopPane(status = status, source = recorder.source) }
        }
        composeRule.onNodeWithTag("desktop_pane").assertDoesNotExist()

        // While the desktop starts, the pane says so. There is nothing to stream yet.
        status = DesktopStatus(state = DesktopState.STARTING)
        paneStatus().assertTextEquals("Starting…")
        composeRule.onNodeWithTag("desktop_pane_picture").assertDoesNotExist()
        assertEquals(0, recorder.watchers)

        status = running
        composeRule.onNodeWithTag("desktop_pane_picture").assertIsDisplayed()
        paneStatus().assertTextEquals("Connecting…")
        composeRule.onNodeWithTag("desktop_stream_progress").assertIsDisplayed()
        assertEquals(1, recorder.watchers)
        recorder.streamState.value = DesktopStreamState.LIVE
        paneStatus().assertTextEquals("Live")
        composeRule.onNodeWithTag("desktop_stream_progress").assertDoesNotExist()

        // Folding the pane away must stop the stream, not just hide the picture.
        composeRule.onNodeWithTag("desktop_pane_toggle").performClick()
        composeRule.onNodeWithTag("desktop_pane_picture").assertDoesNotExist()
        paneStatus().assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(0, recorder.watchers) }
        composeRule.onNodeWithTag("desktop_pane_toggle").performClick()
        composeRule.onNodeWithTag("desktop_pane_picture").assertIsDisplayed()
        composeRule.runOnIdle { assertEquals(1, recorder.watchers) }

        // The picture and the button both lead to the full-screen view.
        composeRule.onNodeWithTag("desktop_pane_picture").performClick()
        composeRule.onNodeWithTag("desktop_fullscreen_button").performClick()
        composeRule.runOnIdle { assertEquals(listOf("viewer", "viewer"), recorder.calls) }

        status = DesktopStatus(state = DesktopState.STOPPED)
        composeRule.onNodeWithTag("desktop_pane").assertDoesNotExist()
        composeRule.runOnIdle { assertEquals(0, recorder.watchers) }
    }

    @Test
    fun viewerOffersTheNextStepForEveryStateOfTheDesktop() {
        val recorder = Recorder()
        var status by
            mutableStateOf(
                DesktopStatus(state = DesktopState.UNAVAILABLE, detail = "Install TigerVNC."),
            )
        composeRule.setContent {
            AgentsTermTheme {
                DesktopViewerDialog(
                    status = status,
                    source = recorder.source,
                    onDismiss = { recorder.calls += "dismiss" },
                )
            }
        }
        // Opening the view asks the daemon to look again for a display server.
        composeRule.runOnIdle { assertEquals(listOf("refresh"), recorder.calls) }
        composeRule.onNodeWithTag("desktop_viewer_detail").assertTextEquals("Install TigerVNC.")
        composeRule.onNodeWithTag("desktop_refresh_button").performClick()

        status = DesktopStatus(state = DesktopState.STOPPED, detail = "No fonts found")
        composeRule.onNodeWithTag("desktop_viewer_detail").assertTextEquals("No fonts found")
        composeRule.onNodeWithTag("desktop_start_button").performClick()
        composeRule.runOnIdle { assertEquals(0, recorder.watchers) }

        status = running.copy(detail = "No Chrome or Chromium was found.")
        composeRule.onNodeWithTag("desktop_viewer_picture").assertIsDisplayed()
        composeRule.onNodeWithTag("desktop_viewer_notice").assertIsDisplayed()
        composeRule
            .onNodeWithTag("desktop_viewer_status")
            .assertTextEquals("1280×720 · Connecting…")
        composeRule.runOnIdle { assertEquals(1, recorder.watchers) }

        // Stopping closes whatever the agent has open, so it asks first.
        composeRule.onNodeWithTag("desktop_stop_button").performClick()
        composeRule.onNodeWithText("Stop the desktop?").assertIsDisplayed()
        composeRule.runOnIdle {
            assertEquals(listOf("refresh", "refresh", "start"), recorder.calls)
        }
        composeRule.onNodeWithTag("desktop_stop_confirm_button").performClick()
        composeRule.onNodeWithTag("desktop_viewer_close").performClick()
        composeRule.runOnIdle {
            assertEquals(listOf("refresh", "refresh", "start", "stop", "dismiss"), recorder.calls)
        }
    }

    @Test
    fun tapsAndTextActOnTheDesktopOnlyWhileControlIsOn() {
        val recorder = Recorder()
        val source =
            recorder.source.copy(
                frame =
                    MutableStateFlow(
                        DesktopFrame(createBitmap(1280, 720), revision = 1),
                    ),
                onTap = { x, y -> recorder.calls += "tap $x,$y" },
                onTypeText = { recorder.calls += "type $it" },
                onPressKey = { recorder.calls += "key $it" },
            )
        var status by mutableStateOf(running)
        composeRule.setContent {
            AgentsTermTheme {
                DesktopViewerDialog(status = status, source = source, onDismiss = {})
            }
        }
        composeRule.runOnIdle { recorder.calls.clear() }

        // Watching is the default. A tap on the picture must not reach the browser.
        composeRule.onNodeWithTag("desktop_control_toggle").assertIsNotSelected()
        composeRule.onNodeWithTag("desktop_control_banner").assertDoesNotExist()
        composeRule.onNodeWithTag("desktop_text_field").assertDoesNotExist()
        composeRule.onNodeWithTag("desktop_picture").performTouchInput { click(center) }
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.runOnIdle { assertEquals(emptyList<String>(), recorder.calls) }

        composeRule.onNodeWithTag("desktop_control_toggle").performClick()
        composeRule.onNodeWithTag("desktop_control_toggle").assertIsSelected()
        composeRule.onNodeWithTag("desktop_control_banner").assertIsDisplayed()
        // The middle of the view is the middle of the screen, whatever the view's size.
        composeRule.onNodeWithTag("desktop_picture").performTouchInput { click(center) }
        composeRule.runOnIdle { assertEquals(listOf("tap 640,360"), recorder.calls) }
        // The bars beside the picture are not part of the desktop.
        composeRule.onNodeWithTag("desktop_picture").performTouchInput { click(topCenter) }
        composeRule.runOnIdle { assertEquals(listOf("tap 640,360"), recorder.calls) }

        // Text is sent as a whole and the field is ready for the next one.
        composeRule.onNodeWithTag("desktop_text_send").assertIsNotEnabled()
        composeRule.onNodeWithTag("desktop_text_field").performTextInput("482913")
        composeRule.onNodeWithTag("desktop_text_send").performClick()
        composeRule.onNodeWithTag("desktop_text_send").assertIsNotEnabled()
        composeRule.onNodeWithTag("desktop_key_backspace").performClick()
        composeRule.onNodeWithTag("desktop_key_enter").performClick()
        composeRule.runOnIdle {
            assertEquals(
                listOf("tap 640,360", "type 482913", "key BACKSPACE", "key ENTER"),
                recorder.calls,
            )
        }

        // A desktop that stopped and came back is one the user has not looked at yet.
        status = DesktopStatus(state = DesktopState.STOPPED)
        composeRule.onNodeWithTag("desktop_control_toggle").assertDoesNotExist()
        status = running
        composeRule.onNodeWithTag("desktop_control_toggle").assertIsNotSelected()
        composeRule.onNodeWithTag("desktop_control_banner").assertDoesNotExist()
    }
}
