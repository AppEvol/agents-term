package com.appevol.agentsterm

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.ui.chat.ChatWorkspace
import com.appevol.agentsterm.ui.chat.ChatWorkspaceActions
import com.appevol.agentsterm.ui.chat.LocalHasRecordAudioPermission
import com.appevol.agentsterm.ui.chat.LocalVoiceRecognizerFactory
import com.appevol.agentsterm.ui.chat.VoiceRecognizerCallbacks
import com.appevol.agentsterm.ui.chat.VoiceRecognizerEngine
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w411dp-h915dp")
class VoiceComposerUiTest {

    @get:Rule val composeRule = createComposeRule()

    private class FakeUiVoiceEngine(
        var available: Boolean = true,
    ) : VoiceRecognizerEngine {
        var callbacks: VoiceRecognizerCallbacks? = null
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0

        override fun isAvailable(): Boolean = available

        override fun startListening(callbacks: VoiceRecognizerCallbacks) {
            startCount++
            this.callbacks = callbacks
        }

        override fun stopListening() {
            stopCount++
        }

        override fun cancel() {
            cancelCount++
        }

        override fun destroy() = Unit
    }

    private val idleTab =
        TabRecord(
            id = "tab_voice_1",
            title = "Antigravity · app",
            agent = "agy",
            cwd = "/home/ned/projects/agents-term",
            status = "idle",
        )

    private val workingTab = idleTab.copy(status = "working", statusDetail = "Thinking…")

    @Test
    fun emptyIdleComposerShowsMicOnlyAndTypingShowsMicBesideSend() {
        val engine = FakeUiVoiceEngine()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = idleTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("voice_input_button").assertIsDisplayed()
        composeRule.onAllNodesWithTag("send_button").assertCountEquals(0)

        composeRule.onNodeWithTag("composer_input").performTextInput("Hello")
        composeRule.onNodeWithTag("voice_input_button").assertIsDisplayed()
        composeRule.onNodeWithTag("send_button").assertIsDisplayed()
    }

    @Test
    fun workingComposerShowsMicBesideStopButton() {
        val engine = FakeUiVoiceEngine()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = workingTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("voice_input_button").assertIsDisplayed()
        composeRule.onNodeWithTag("send_button").assertIsDisplayed()
    }

    @Test
    fun stopButtonTranscribesIntoDraftForReviewAndAppendsToExistingText() {
        val engine = FakeUiVoiceEngine()
        val sent = mutableListOf<String>()

        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = idleTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                        actions = ChatWorkspaceActions(onSendMessage = { sent += it }),
                    )
                }
            }
        }

        composeRule.onNodeWithTag("composer_input").performTextInput("Hey,")
        composeRule.onNodeWithTag("voice_input_button").performClick()

        composeRule.onNodeWithTag("voice_recording_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_cancel_button").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_waveform").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_stop_button").assertIsDisplayed()
        composeRule.onNodeWithTag("voice_send_button").assertIsDisplayed()
        composeRule.onAllNodesWithTag("composer_input").assertCountEquals(0)

        composeRule.runOnIdle {
            engine.callbacks?.onRmsChanged(7f)
            engine.callbacks?.onPartialResult("what can you do for me?")
        }
        composeRule.onNodeWithTag("voice_stop_button").performClick()
        composeRule.onNodeWithTag("voice_stop_progress").assertIsDisplayed()

        composeRule.runOnIdle { engine.callbacks?.onFinalResult("what can you do for me?") }
        composeRule.waitForIdle()

        composeRule.onAllNodesWithTag("voice_recording_bar").assertCountEquals(0)
        composeRule.onNodeWithTag("composer_input").assertTextEquals("Hey, what can you do for me?")
        composeRule.onNodeWithTag("voice_input_button").assertIsDisplayed()
        composeRule.onNodeWithTag("send_button").assertIsDisplayed()
        assertTrue("Stop must place transcript into draft without sending", sent.isEmpty())
    }

    @Test
    fun sendButtonInRecordingBarTranscribesAndSendsImmediately() {
        val engine = FakeUiVoiceEngine()
        val sent = mutableListOf<String>()

        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = idleTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                        actions = ChatWorkspaceActions(onSendMessage = { sent += it }),
                    )
                }
            }
        }

        composeRule.onNodeWithTag("voice_input_button").performClick()
        composeRule.onNodeWithTag("voice_send_button").performClick()
        composeRule.onNodeWithTag("voice_send_progress").assertIsDisplayed()

        composeRule.runOnIdle { engine.callbacks?.onFinalResult("Ship the release notes") }
        composeRule.waitForIdle()

        assertEquals(listOf("Ship the release notes"), sent)
        composeRule.onAllNodesWithTag("voice_recording_bar").assertCountEquals(0)
        val editableText =
            composeRule
                .onNodeWithTag("composer_input")
                .fetchSemanticsNode()
                .config[SemanticsProperties.EditableText]
                .text
        assertEquals("", editableText)
        composeRule.onNodeWithTag("voice_input_button").assertIsDisplayed()
        composeRule.onAllNodesWithTag("send_button").assertCountEquals(0)
    }

    @Test
    fun cancelButtonDiscardsRecordingAndPreservesExistingDraft() {
        val engine = FakeUiVoiceEngine()

        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = idleTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("composer_input").performTextInput("Original draft")
        composeRule.onNodeWithTag("voice_input_button").performClick()
        composeRule.runOnIdle { engine.callbacks?.onPartialResult("Should be discarded") }
        composeRule.onNodeWithTag("voice_cancel_button").performClick()

        composeRule.onAllNodesWithTag("voice_recording_bar").assertCountEquals(0)
        composeRule.onNodeWithTag("composer_input").assertTextEquals("Original draft")
        assertEquals(1, engine.cancelCount)
    }

    @Test
    fun unavailableSpeechServiceShowsStatusBanner() {
        val engine = FakeUiVoiceEngine(available = false)

        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = idleTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("voice_input_button").performClick()

        composeRule.onNodeWithTag("voice_status_banner").assertIsDisplayed()
        composeRule
            .onNodeWithText("Speech recognition is not available on this device")
            .assertIsDisplayed()
        composeRule.onAllNodesWithTag("voice_recording_bar").assertCountEquals(0)
    }

    @Test
    fun disconnectedStateDisablesVoiceSendWhileAllowingStopToDraft() {
        val engine = FakeUiVoiceEngine()

        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = idleTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = false,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("voice_input_button").performClick()
        composeRule.onNodeWithTag("voice_send_button").assertIsNotEnabled()
        composeRule.onNodeWithTag("voice_stop_button").performClick()

        composeRule.runOnIdle { engine.callbacks?.onFinalResult("Draft offline") }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("composer_input").assertTextEquals("Draft offline")
    }

    @Test
    fun switchingTabsCancelsActiveVoiceRecording() {
        val engine = FakeUiVoiceEngine()
        var currentTab by mutableStateOf(idleTab)

        composeRule.setContent {
            CompositionLocalProvider(
                LocalVoiceRecognizerFactory provides { engine },
                LocalHasRecordAudioPermission provides { true },
            ) {
                AgentsTermTheme {
                    ChatWorkspace(
                        tab = currentTab,
                        messages = emptyList(),
                        isLoading = false,
                        isConnected = true,
                    )
                }
            }
        }

        composeRule.onNodeWithTag("voice_input_button").performClick()
        composeRule.onNodeWithTag("voice_recording_bar").assertIsDisplayed()

        currentTab = idleTab.copy(id = "tab_voice_2", title = "Claude · repo")
        composeRule.waitForIdle()

        composeRule.onAllNodesWithTag("voice_recording_bar").assertCountEquals(0)
        assertTrue(engine.cancelCount >= 1)
    }
}
