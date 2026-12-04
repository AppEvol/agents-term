package com.appevol.agentsterm.ui.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceInputControllerTest {

    private class FakeVoiceRecognizerEngine(
        var available: Boolean = true,
    ) : VoiceRecognizerEngine {
        var startCount = 0
        var stopCount = 0
        var cancelCount = 0
        var destroyCount = 0
        var callbacks: VoiceRecognizerCallbacks? = null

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

        override fun destroy() {
            destroyCount++
        }
    }

    @Test
    fun mergeVoiceTranscriptHandlesEmptyTrailingSpaceAndAppend() {
        assertEquals("hello world", mergeVoiceTranscript("", "  hello world  "))
        assertEquals("hello world", mergeVoiceTranscript("   ", "hello world"))
        assertEquals("Fix the bug in login", mergeVoiceTranscript("Fix the bug", "in login"))
        assertEquals("Fix the bug in login", mergeVoiceTranscript("Fix the bug ", "in login"))
        assertEquals("Line 1\nLine 2", mergeVoiceTranscript("Line 1\n", "Line 2"))
        assertEquals("Existing", mergeVoiceTranscript("Existing", "   "))
    }

    @Test
    fun normalizeVoiceRmsDbClampsAndScalesMonotonically() {
        assertEquals(0f, normalizeVoiceRmsDb(-10f), 0.0001f)
        assertEquals(0f, normalizeVoiceRmsDb(-2f), 0.0001f)
        assertEquals(1f, normalizeVoiceRmsDb(10f), 0.0001f)
        assertEquals(1f, normalizeVoiceRmsDb(25f), 0.0001f)
        val quiet = normalizeVoiceRmsDb(1f)
        val loud = normalizeVoiceRmsDb(7f)
        assertTrue(quiet in 0f..1f)
        assertTrue(loud > quiet)
    }

    @Test
    fun unavailableEngineShowsErrorWithoutRecording() = runTest {
        val engine = FakeVoiceRecognizerEngine(available = false)
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertEquals(VoiceInputError.UNAVAILABLE, controller.uiState.value.error)
        assertEquals(0, engine.startCount)
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun recordingCapturesWaveformAndTranscribesOnlyAfterStop() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        assertEquals(VoiceInputPhase.RECORDING, controller.uiState.value.phase)
        assertEquals(1, engine.startCount)

        engine.callbacks?.onRmsChanged(6f)
        engine.callbacks?.onPartialResult("Hey what can")
        advanceTimeBy(VoiceInputController.DEFAULT_WAVEFORM_TICK_MS)
        runCurrent()

        assertEquals(1, controller.uiState.value.waveformSamples.size)
        assertTrue(controller.uiState.value.waveformSamples.first() > 0.5f)
        assertTrue("Transcript must not be delivered before stop", delivered.isEmpty())

        controller.stopRecording(VoiceFinishAction.INSERT_INTO_DRAFT)
        assertEquals(VoiceInputPhase.TRANSCRIBING, controller.uiState.value.phase)
        assertEquals(VoiceFinishAction.INSERT_INTO_DRAFT, controller.uiState.value.finishAction)
        assertEquals(1, engine.stopCount)

        engine.callbacks?.onFinalResult("Hey, what can you do for me?")
        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertNull(controller.uiState.value.error)
        assertEquals(
            listOf("Hey, what can you do for me?" to VoiceFinishAction.INSERT_INTO_DRAFT),
            delivered,
        )
    }

    @Test
    fun continuousRecordingRestartsAcrossPausesAndJoinsSegmentsOnSend() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        engine.callbacks?.onFinalResult("First sentence.")
        assertEquals(VoiceInputPhase.RECORDING, controller.uiState.value.phase)
        assertTrue(delivered.isEmpty())

        advanceTimeBy(VoiceInputController.DEFAULT_RESTART_DELAY_MS)
        runCurrent()
        assertEquals(2, engine.startCount)

        engine.callbacks?.onPartialResult("Second sentence")
        controller.stopRecording(VoiceFinishAction.SEND_IMMEDIATELY)
        engine.callbacks?.onFinalResult("Second sentence.")

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertEquals(
            listOf("First sentence. Second sentence." to VoiceFinishAction.SEND_IMMEDIATELY),
            delivered,
        )
    }

    @Test
    fun noMatchAfterStopFlushesCapturedPartialTranscript() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        engine.callbacks?.onPartialResult("Run the unit tests")
        controller.stopRecording(VoiceFinishAction.INSERT_INTO_DRAFT)
        engine.callbacks?.onError(VoiceRecognizerError.NO_MATCH)

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertNull(controller.uiState.value.error)
        assertEquals(listOf("Run the unit tests" to VoiceFinishAction.INSERT_INTO_DRAFT), delivered)
    }

    @Test
    fun finalizeTimeoutPreventsHangingAndDeliversCapturedSpeech() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        engine.callbacks?.onPartialResult("Check git status")
        controller.stopRecording(VoiceFinishAction.INSERT_INTO_DRAFT)

        advanceTimeBy(VoiceInputController.DEFAULT_FINALIZE_TIMEOUT_MS)
        runCurrent()

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertEquals(1, engine.cancelCount)
        assertEquals(listOf("Check git status" to VoiceFinishAction.INSERT_INTO_DRAFT), delivered)
    }

    @Test
    fun cancelDiscardsSpeechAndIgnoresStaleCallbacks() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        val staleCallbacks = requireNotNull(engine.callbacks)
        staleCallbacks.onPartialResult("Discard this")

        controller.cancel()
        assertFalse(controller.uiState.value.isActive)
        assertEquals(1, engine.cancelCount)

        // Late platform callbacks after cancel must be ignored.
        staleCallbacks.onFinalResult("Discard this")
        staleCallbacks.onError(VoiceRecognizerError.AUDIO)

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertNull(controller.uiState.value.error)
        assertTrue(delivered.isEmpty())
    }

    @Test
    fun fatalErrorPreservesAlreadyCapturedSegments() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        engine.callbacks?.onFinalResult("Keep this part")
        advanceTimeBy(VoiceInputController.DEFAULT_RESTART_DELAY_MS)
        runCurrent()

        engine.callbacks?.onError(VoiceRecognizerError.NETWORK)

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertEquals(VoiceInputError.NETWORK, controller.uiState.value.error)
        assertEquals(listOf("Keep this part" to VoiceFinishAction.INSERT_INTO_DRAFT), delivered)
    }

    @Test
    fun stopWithNoSpeechReportsNoSpeechError() = runTest {
        val engine = FakeVoiceRecognizerEngine()
        val delivered = mutableListOf<Pair<String, VoiceFinishAction>>()
        val controller =
            VoiceInputController(
                engine = engine,
                scope = backgroundScope,
                onTranscriptReady = { text, action -> delivered += text to action },
            )

        controller.startRecording()
        controller.stopRecording(VoiceFinishAction.INSERT_INTO_DRAFT)
        engine.callbacks?.onError(VoiceRecognizerError.NO_MATCH)

        assertEquals(VoiceInputPhase.IDLE, controller.uiState.value.phase)
        assertEquals(VoiceInputError.NO_SPEECH, controller.uiState.value.error)
        assertTrue(delivered.isEmpty())
    }
}
