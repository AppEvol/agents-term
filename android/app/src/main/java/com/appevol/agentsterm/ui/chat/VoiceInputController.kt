package com.appevol.agentsterm.ui.chat

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.compose.runtime.Immutable
import java.util.Locale
import kotlin.math.pow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class VoiceInputPhase {
    IDLE,
    RECORDING,
    TRANSCRIBING,
}

internal enum class VoiceFinishAction {
    INSERT_INTO_DRAFT,
    SEND_IMMEDIATELY,
}

internal enum class VoiceInputError {
    PERMISSION_DENIED,
    UNAVAILABLE,
    NO_SPEECH,
    AUDIO,
    NETWORK,
    GENERIC,
}

internal enum class VoiceRecognizerError {
    NO_MATCH,
    SPEECH_TIMEOUT,
    INSUFFICIENT_PERMISSIONS,
    AUDIO,
    NETWORK,
    BUSY,
    CLIENT,
    OTHER,
}

@Immutable
internal data class VoiceInputUiState(
    val phase: VoiceInputPhase = VoiceInputPhase.IDLE,
    val waveformSamples: List<Float> = emptyList(),
    val finishAction: VoiceFinishAction? = null,
    val error: VoiceInputError? = null,
) {
    val isActive: Boolean
        get() = phase != VoiceInputPhase.IDLE
}

internal interface VoiceRecognizerCallbacks {
    fun onRmsChanged(rmsdB: Float)

    fun onPartialResult(text: String)

    fun onFinalResult(text: String)

    fun onError(error: VoiceRecognizerError)
}

internal interface VoiceRecognizerEngine {
    fun isAvailable(): Boolean

    fun startListening(callbacks: VoiceRecognizerCallbacks)

    fun stopListening()

    fun cancel()

    fun destroy()
}

internal fun mergeVoiceTranscript(existingDraft: String, transcript: String): String {
    val trimmed = transcript.trim()
    if (trimmed.isEmpty()) return existingDraft
    if (existingDraft.isBlank()) return trimmed
    return if (existingDraft.last().isWhitespace()) {
        "$existingDraft$trimmed"
    } else {
        "$existingDraft $trimmed"
    }
}

internal fun normalizeVoiceRmsDb(rmsdB: Float): Float {
    val linear = ((rmsdB - RMS_FLOOR_DB) / RMS_RANGE_DB).coerceIn(0f, 1f)
    return linear.pow(RMS_CURVE_EXPONENT)
}

/**
 * Coordinates ChatGPT-style voice recording: captures speech continuously in the background while
 * driving a scrolling audio waveform, then converts the accumulated speech to text only when the
 * user taps Stop (insert into draft) or Send (insert and immediately submit).
 */
internal class VoiceInputController(
    private val engine: VoiceRecognizerEngine,
    private val scope: CoroutineScope,
    private val onTranscriptReady: (text: String, action: VoiceFinishAction) -> Unit,
    private val waveformTickMs: Long = DEFAULT_WAVEFORM_TICK_MS,
    private val restartDelayMs: Long = DEFAULT_RESTART_DELAY_MS,
    private val finalizeTimeoutMs: Long = DEFAULT_FINALIZE_TIMEOUT_MS,
) {
    private val _uiState = MutableStateFlow(VoiceInputUiState())
    val uiState: StateFlow<VoiceInputUiState> = _uiState.asStateFlow()

    private var sessionId = 0L
    private var isEngineListening = false
    private val committedSegments = mutableListOf<String>()
    private var latestPartial = ""
    private var consecutiveSilentRestarts = 0
    private var consecutiveBusyRetries = 0
    private var pendingPeakAmplitude = 0f
    private var smoothedAmplitude = 0f
    private val waveformBuffer = ArrayDeque<Float>(MAX_WAVEFORM_SAMPLES)

    private var waveformJob: Job? = null
    private var restartJob: Job? = null
    private var finalizeTimeoutJob: Job? = null

    fun startRecording() {
        if (_uiState.value.isActive) return
        if (!engine.isAvailable()) {
            showError(VoiceInputError.UNAVAILABLE)
            return
        }
        resetBuffers()
        sessionId++
        val activeSession = sessionId
        _uiState.value =
            VoiceInputUiState(
                phase = VoiceInputPhase.RECORDING,
                waveformSamples = emptyList(),
                finishAction = null,
                error = null,
            )
        startWaveformTicker(activeSession)
        beginListeningSession(activeSession)
    }

    fun stopRecording(action: VoiceFinishAction) {
        if (_uiState.value.phase != VoiceInputPhase.RECORDING) return
        stopTimers()
        val activeSession = sessionId
        _uiState.value =
            _uiState.value.copy(
                phase = VoiceInputPhase.TRANSCRIBING,
                finishAction = action,
                error = null,
            )
        if (!isEngineListening) {
            finishTranscription(fallbackError = null)
            return
        }
        finalizeTimeoutJob = scope.launch {
            delay(finalizeTimeoutMs)
            if (
                sessionId == activeSession && _uiState.value.phase == VoiceInputPhase.TRANSCRIBING
            ) {
                isEngineListening = false
                sessionId++
                engine.cancel()
                finishTranscription(fallbackError = null)
            }
        }
        engine.stopListening()
    }

    fun cancel() {
        if (!_uiState.value.isActive && _uiState.value.error == null) return
        sessionId++
        isEngineListening = false
        stopTimers()
        resetBuffers()
        engine.cancel()
        _uiState.value = VoiceInputUiState()
    }

    fun showError(error: VoiceInputError) {
        _uiState.value = _uiState.value.copy(error = error)
    }

    fun clearError() {
        if (_uiState.value.error != null) {
            _uiState.value = _uiState.value.copy(error = null)
        }
    }

    fun destroy() {
        sessionId++
        isEngineListening = false
        stopTimers()
        resetBuffers()
        engine.destroy()
        _uiState.value = VoiceInputUiState()
    }

    private fun beginListeningSession(activeSession: Long) {
        if (sessionId != activeSession || _uiState.value.phase != VoiceInputPhase.RECORDING) return
        isEngineListening = true
        engine.startListening(
            object : VoiceRecognizerCallbacks {
                override fun onRmsChanged(rmsdB: Float) {
                    if (sessionId != activeSession) return
                    val normalized = normalizeVoiceRmsDb(rmsdB)
                    if (normalized > pendingPeakAmplitude) {
                        pendingPeakAmplitude = normalized
                    }
                }

                override fun onPartialResult(text: String) {
                    if (sessionId != activeSession) return
                    val trimmed = text.trim()
                    if (trimmed.isNotEmpty()) {
                        latestPartial = trimmed
                        consecutiveSilentRestarts = 0
                        consecutiveBusyRetries = 0
                    }
                }

                override fun onFinalResult(text: String) {
                    if (sessionId != activeSession) return
                    handleFinalResult(activeSession, text)
                }

                override fun onError(error: VoiceRecognizerError) {
                    if (sessionId != activeSession) return
                    handleRecognizerError(activeSession, error)
                }
            },
        )
    }

    private fun handleFinalResult(activeSession: Long, text: String) {
        isEngineListening = false
        commitSegment(text)
        latestPartial = ""
        consecutiveSilentRestarts = 0
        consecutiveBusyRetries = 0
        when (_uiState.value.phase) {
            VoiceInputPhase.TRANSCRIBING -> finishTranscription(fallbackError = null)
            VoiceInputPhase.RECORDING -> scheduleRestart(activeSession, restartDelayMs)
            VoiceInputPhase.IDLE -> Unit
        }
    }

    private fun handleRecognizerError(activeSession: Long, error: VoiceRecognizerError) {
        isEngineListening = false
        when (_uiState.value.phase) {
            VoiceInputPhase.TRANSCRIBING -> {
                val fallback =
                    when (error) {
                        VoiceRecognizerError.NO_MATCH,
                        VoiceRecognizerError.SPEECH_TIMEOUT,
                        VoiceRecognizerError.CLIENT -> null
                        else -> mapError(error)
                    }
                finishTranscription(fallbackError = fallback)
            }

            VoiceInputPhase.RECORDING -> handleRecordingError(activeSession, error)

            VoiceInputPhase.IDLE -> Unit
        }
    }

    private fun handleRecordingError(activeSession: Long, error: VoiceRecognizerError) {
        when (error) {
            VoiceRecognizerError.NO_MATCH,
            VoiceRecognizerError.SPEECH_TIMEOUT -> {
                val hadPartial = latestPartial.isNotBlank()
                if (hadPartial) {
                    commitSegment(latestPartial)
                    latestPartial = ""
                    consecutiveSilentRestarts = 0
                } else {
                    consecutiveSilentRestarts++
                }
                if (consecutiveSilentRestarts >= MAX_CONSECUTIVE_SILENT_RESTARTS) {
                    stopTimers()
                    val transcript = assembleTranscript()
                    resetBuffers()
                    if (transcript.isNotEmpty()) {
                        _uiState.value = VoiceInputUiState()
                        onTranscriptReady(transcript, VoiceFinishAction.INSERT_INTO_DRAFT)
                    } else {
                        _uiState.value = VoiceInputUiState(error = VoiceInputError.NO_SPEECH)
                    }
                } else {
                    scheduleRestart(activeSession, restartDelayMs)
                }
            }

            VoiceRecognizerError.BUSY,
            VoiceRecognizerError.CLIENT -> {
                if (consecutiveBusyRetries < MAX_BUSY_RETRIES) {
                    consecutiveBusyRetries++
                    scheduleRestart(activeSession, BUSY_RETRY_DELAY_MS)
                } else {
                    abortRecordingWithError(mapError(error))
                }
            }

            else -> abortRecordingWithError(mapError(error))
        }
    }

    private fun abortRecordingWithError(error: VoiceInputError) {
        stopTimers()
        val transcript = assembleTranscript()
        resetBuffers()
        _uiState.value = VoiceInputUiState(error = error)
        if (transcript.isNotEmpty()) {
            onTranscriptReady(transcript, VoiceFinishAction.INSERT_INTO_DRAFT)
        }
    }

    private fun finishTranscription(fallbackError: VoiceInputError?) {
        stopTimers()
        val action = _uiState.value.finishAction ?: VoiceFinishAction.INSERT_INTO_DRAFT
        val transcript = assembleTranscript()
        resetBuffers()
        if (transcript.isNotEmpty()) {
            _uiState.value = VoiceInputUiState()
            onTranscriptReady(transcript, action)
        } else {
            _uiState.value = VoiceInputUiState(error = fallbackError ?: VoiceInputError.NO_SPEECH)
        }
    }

    private fun startWaveformTicker(activeSession: Long) {
        waveformJob?.cancel()
        waveformJob = scope.launch {
            while (
                sessionId == activeSession && _uiState.value.phase == VoiceInputPhase.RECORDING
            ) {
                delay(waveformTickMs)
                if (
                    sessionId != activeSession || _uiState.value.phase != VoiceInputPhase.RECORDING
                ) {
                    break
                }
                val target = pendingPeakAmplitude
                pendingPeakAmplitude = 0f
                smoothedAmplitude =
                    if (target >= smoothedAmplitude) {
                        target
                    } else {
                        (smoothedAmplitude * WAVEFORM_DECAY_FACTOR).coerceAtLeast(target)
                    }
                if (waveformBuffer.size >= MAX_WAVEFORM_SAMPLES) {
                    waveformBuffer.removeFirst()
                }
                waveformBuffer.addLast(smoothedAmplitude)
                _uiState.value = _uiState.value.copy(waveformSamples = waveformBuffer.toList())
            }
        }
    }

    private fun scheduleRestart(activeSession: Long, delayMs: Long) {
        restartJob?.cancel()
        restartJob = scope.launch {
            delay(delayMs)
            if (sessionId == activeSession && _uiState.value.phase == VoiceInputPhase.RECORDING) {
                beginListeningSession(activeSession)
            }
        }
    }

    private fun commitSegment(text: String) {
        val trimmed = text.trim()
        if (trimmed.isNotEmpty()) {
            committedSegments.add(trimmed)
        }
    }

    private fun assembleTranscript(): String {
        val parts = ArrayList<String>(committedSegments.size + 1)
        parts.addAll(committedSegments)
        val trailing = latestPartial.trim()
        if (trailing.isNotEmpty() && parts.lastOrNull() != trailing) {
            parts.add(trailing)
        }
        return parts.joinToString(" ").trim()
    }

    private fun stopTimers() {
        waveformJob?.cancel()
        waveformJob = null
        restartJob?.cancel()
        restartJob = null
        finalizeTimeoutJob?.cancel()
        finalizeTimeoutJob = null
    }

    private fun resetBuffers() {
        committedSegments.clear()
        latestPartial = ""
        consecutiveSilentRestarts = 0
        consecutiveBusyRetries = 0
        pendingPeakAmplitude = 0f
        smoothedAmplitude = 0f
        waveformBuffer.clear()
    }

    private fun mapError(error: VoiceRecognizerError): VoiceInputError =
        when (error) {
            VoiceRecognizerError.INSUFFICIENT_PERMISSIONS -> VoiceInputError.PERMISSION_DENIED
            VoiceRecognizerError.AUDIO -> VoiceInputError.AUDIO
            VoiceRecognizerError.NETWORK -> VoiceInputError.NETWORK
            VoiceRecognizerError.NO_MATCH,
            VoiceRecognizerError.SPEECH_TIMEOUT -> VoiceInputError.NO_SPEECH
            VoiceRecognizerError.BUSY,
            VoiceRecognizerError.CLIENT,
            VoiceRecognizerError.OTHER -> VoiceInputError.GENERIC
        }

    companion object {
        internal const val MAX_WAVEFORM_SAMPLES = 96
        internal const val DEFAULT_WAVEFORM_TICK_MS = 70L
        internal const val DEFAULT_RESTART_DELAY_MS = 80L
        internal const val DEFAULT_FINALIZE_TIMEOUT_MS = 2_500L
        internal const val MAX_CONSECUTIVE_SILENT_RESTARTS = 6
        private const val MAX_BUSY_RETRIES = 1
        private const val BUSY_RETRY_DELAY_MS = 160L
        private const val WAVEFORM_DECAY_FACTOR = 0.55f
    }
}

internal class AndroidVoiceRecognizerEngine(
    context: Context,
) : VoiceRecognizerEngine {
    private val appContext = context.applicationContext
    private var speechRecognizer: SpeechRecognizer? = null
    private var activeCallbacks: VoiceRecognizerCallbacks? = null

    override fun isAvailable(): Boolean = SpeechRecognizer.isRecognitionAvailable(appContext)

    override fun startListening(callbacks: VoiceRecognizerCallbacks) {
        activeCallbacks = callbacks
        val recognizer =
            speechRecognizer
                ?: runCatching { SpeechRecognizer.createSpeechRecognizer(appContext) }
                    .getOrNull()
                    ?.also { created ->
                        created.setRecognitionListener(createListener())
                        speechRecognizer = created
                    }
        if (recognizer == null) {
            callbacks.onError(VoiceRecognizerError.OTHER)
            return
        }
        val intent =
            Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(
                    RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                )
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, appContext.packageName)
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                    POSSIBLY_COMPLETE_SILENCE_MS,
                )
                putExtra(
                    RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                    COMPLETE_SILENCE_MS,
                )
            }
        try {
            recognizer.startListening(intent)
        } catch (_: SecurityException) {
            callbacks.onError(VoiceRecognizerError.INSUFFICIENT_PERMISSIONS)
        } catch (_: RuntimeException) {
            callbacks.onError(VoiceRecognizerError.OTHER)
        }
    }

    override fun stopListening() {
        runCatching { speechRecognizer?.stopListening() }
    }

    override fun cancel() {
        activeCallbacks = null
        runCatching { speechRecognizer?.cancel() }
    }

    override fun destroy() {
        activeCallbacks = null
        val recognizer = speechRecognizer
        speechRecognizer = null
        if (recognizer != null) {
            runCatching { recognizer.cancel() }
            runCatching { recognizer.destroy() }
        }
    }

    private fun createListener(): RecognitionListener =
        object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) = Unit

            override fun onBeginningOfSpeech() = Unit

            override fun onRmsChanged(rmsdB: Float) {
                activeCallbacks?.onRmsChanged(rmsdB)
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() = Unit

            override fun onError(error: Int) {
                activeCallbacks?.onError(mapAndroidSpeechError(error))
            }

            override fun onResults(results: Bundle?) {
                val text =
                    results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                activeCallbacks?.onFinalResult(text)
            }

            override fun onPartialResults(partialResults: Bundle?) {
                val text =
                    partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        .orEmpty()
                activeCallbacks?.onPartialResult(text)
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        }

    companion object {
        private const val POSSIBLY_COMPLETE_SILENCE_MS = 3_000L
        private const val COMPLETE_SILENCE_MS = 5_000L

        internal fun mapAndroidSpeechError(errorCode: Int): VoiceRecognizerError =
            when (errorCode) {
                SpeechRecognizer.ERROR_NO_MATCH -> VoiceRecognizerError.NO_MATCH
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> VoiceRecognizerError.SPEECH_TIMEOUT
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
                    VoiceRecognizerError.INSUFFICIENT_PERMISSIONS
                SpeechRecognizer.ERROR_AUDIO -> VoiceRecognizerError.AUDIO
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> VoiceRecognizerError.NETWORK
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> VoiceRecognizerError.BUSY
                SpeechRecognizer.ERROR_CLIENT -> VoiceRecognizerError.CLIENT
                else -> VoiceRecognizerError.OTHER
            }
    }
}

private const val RMS_FLOOR_DB = -2f
private const val RMS_RANGE_DB = 12f
private const val RMS_CURVE_EXPONENT = 0.75f
