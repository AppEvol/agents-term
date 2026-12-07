package com.appevol.agentsterm.benchmark

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.appevol.agentsterm.AgentsTermApplication
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.ui.AgentsTermApp
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.applyOfflineBenchmarkDeltaBuffered
import com.appevol.agentsterm.ui.applyOfflineBenchmarkEvent
import com.appevol.agentsterm.ui.chat.LocalAttachmentImages
import com.appevol.agentsterm.ui.injectOfflinePtyBenchmarkOutput
import com.appevol.agentsterm.ui.loadOfflineBenchmarkState
import com.appevol.agentsterm.ui.seedOfflinePtyBenchmarkSession
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Benchmark-only entry activity (excluded from `debug` and `release` builds).
 *
 * Seeds [MainViewModel] with a deterministic, zero-network workspace before composing
 * [AgentsTermApp] so Jetpack Macrobenchmark can measure Compose scrolling, Markdown layout/drawing,
 * tool-call runs, tab switching, and live 60 ms-batched streaming replies without a live VM daemon.
 */
class BenchmarkActivity : ComponentActivity() {
    override val defaultViewModelProviderFactory: ViewModelProvider.Factory
        get() = MainViewModel.Factory((application as AgentsTermApplication).container)

    private val viewModel: MainViewModel by viewModels()
    private val streamStarted = MutableStateFlow(false)
    private val streamDispatchedComplete = MutableStateFlow(false)
    private val ptyStarted = MutableStateFlow(false)
    private val ptyCompleted = MutableStateFlow(false)
    private var streamingPlan: StreamingReplyPlan? = null
    private var useBufferedStreamingDeltas: Boolean = false
    private var ptyPlan: PtyOutputPlan? = null
    private var streamJob: Job? = null
    private var ptyJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: BenchmarkWorkloads.MODE_HEAVY_SCROLL
        val isStreamingMode =
            mode == BenchmarkWorkloads.MODE_STREAMING_REPLY ||
                mode == BenchmarkWorkloads.MODE_STREAMING_HEAVY ||
                mode == BenchmarkWorkloads.MODE_STREAMING_STATUS_CHURN
        val isPtyMode = mode == BenchmarkWorkloads.MODE_PTY_TERMINAL
        val autoStart = intent?.getBooleanExtra(EXTRA_AUTO_START, false) ?: false

        configureBenchmarkMode(mode = mode, isPtyMode = isPtyMode)

        setContent {
            val theme by viewModel.appTheme.collectAsStateWithLifecycle()
            AgentsTermTheme(theme = theme) {
                CompositionLocalProvider(
                    LocalAttachmentImages provides viewModel.attachmentImages,
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
                    ) {
                        AgentsTermApp(viewModel = viewModel)
                        if (isStreamingMode) {
                            StreamingBenchmarkOverlayHost(
                                viewModel = viewModel,
                                expectedMessageId =
                                    streamingPlan?.messageId
                                        ?: BenchmarkWorkloads.STREAMING_MESSAGE_ID,
                                streamStarted = streamStarted,
                                streamDispatchedComplete = streamDispatchedComplete,
                                autoStart = autoStart,
                                onStart = ::startStreamingReplay,
                                modifier =
                                    Modifier.align(Alignment.TopCenter)
                                        .statusBarsPadding()
                                        .padding(top = 4.dp),
                            )
                        } else if (isPtyMode) {
                            PtyBenchmarkOverlayHost(
                                ptyStarted = ptyStarted,
                                ptyCompleted = ptyCompleted,
                                autoStart = autoStart,
                                onStart = ::startPtyReplay,
                                modifier =
                                    Modifier.align(Alignment.TopCenter)
                                        .statusBarsPadding()
                                        .padding(top = 4.dp),
                            )
                        }
                    }
                }
            }
        }
    }

    private fun configureBenchmarkMode(mode: String, isPtyMode: Boolean) {
        streamJob?.cancel()
        ptyJob?.cancel()
        streamStarted.value = false
        streamDispatchedComplete.value = false
        ptyStarted.value = false
        ptyCompleted.value = false
        // Pre-build replay plans during activity setup (outside Macrobenchmark measureBlock)
        // so starting the replay does zero fixture allocation on the UI thread.
        streamingPlan =
            when (mode) {
                BenchmarkWorkloads.MODE_STREAMING_REPLY -> BenchmarkWorkloads.streamingReplyPlan()
                BenchmarkWorkloads.MODE_STREAMING_HEAVY ->
                    BenchmarkWorkloads.streamingHeavyReplyPlan()
                BenchmarkWorkloads.MODE_STREAMING_STATUS_CHURN ->
                    BenchmarkWorkloads.streamingStatusChurnReplyPlan()
                else -> null
            }
        useBufferedStreamingDeltas =
            mode == BenchmarkWorkloads.MODE_STREAMING_HEAVY ||
                mode == BenchmarkWorkloads.MODE_STREAMING_STATUS_CHURN
        ptyPlan = if (isPtyMode) BenchmarkWorkloads.ptyHighThroughputPlan() else null
        viewModel.loadOfflineBenchmarkState(
            when (mode) {
                BenchmarkWorkloads.MODE_STREAMING_REPLY -> BenchmarkWorkloads.streamingWorkspace()
                BenchmarkWorkloads.MODE_STREAMING_HEAVY ->
                    BenchmarkWorkloads.streamingHeavyWorkspace()
                BenchmarkWorkloads.MODE_STREAMING_STATUS_CHURN ->
                    BenchmarkWorkloads.streamingStatusChurnWorkspace()
                BenchmarkWorkloads.MODE_PTY_TERMINAL -> BenchmarkWorkloads.ptyWorkspace()
                else -> BenchmarkWorkloads.heavyWorkspace()
            },
        )
        // Seed the offline PTY shell tab so both PtyTerminalMacrobenchmark and Chat↔PTY
        // tabSwitchingAndScroll render a populated terminal without any network connection.
        val initialPtyBytes = ptyPlan?.initialVtOutput ?: BenchmarkWorkloads.ptyInitialScreenBytes()
        viewModel.seedOfflinePtyBenchmarkSession(
            tabId = BenchmarkWorkloads.TAB_PTY_SHELL_ID,
            initialVtOutput = initialPtyBytes,
        )
    }

    override fun onDestroy() {
        streamJob?.cancel()
        streamJob = null
        ptyJob?.cancel()
        ptyJob = null
        super.onDestroy()
    }

    private fun startPtyReplay() {
        val plan = ptyPlan ?: return
        if (!ptyStarted.compareAndSet(false, true)) return
        ptyJob =
            lifecycleScope.launch(Dispatchers.Default) {
                val startMs = SystemClock.elapsedRealtime()
                plan.outputChunks.forEachIndexed { idx, chunk ->
                    val targetMs = startMs + (idx + 1) * plan.chunkIntervalMs
                    val waitMs = targetMs - SystemClock.elapsedRealtime()
                    if (waitMs > 0L) delay(waitMs)
                    val isLast = idx == plan.outputChunks.lastIndex
                    viewModel.injectOfflinePtyBenchmarkOutput(
                        tabId = plan.tabId,
                        vtBytes = chunk,
                        flushImmediately = isLast,
                    )
                }
                delay(plan.chunkIntervalMs * 2)
                ptyCompleted.value = true
            }
    }

    private fun startStreamingReplay() {
        val plan = streamingPlan ?: return
        if (!streamStarted.compareAndSet(false, true)) return
        streamJob =
            lifecycleScope.launch(Dispatchers.Default) {
                viewModel.applyOfflineBenchmarkEvent(plan.tabWorkingEvent)
                viewModel.applyOfflineBenchmarkEvent(plan.messageCreatedEvent)
                val startMs = SystemClock.elapsedRealtime()
                plan.deltaEvents.forEachIndexed { idx, deltaEvent ->
                    val targetMs = startMs + (idx + 1) * plan.deltaIntervalMs
                    val waitMs = targetMs - SystemClock.elapsedRealtime()
                    if (waitMs > 0L) delay(waitMs)
                    dispatchBenchmarkStreamEvent(deltaEvent)
                }
                val finalizeTargetMs = startMs + (plan.deltaEvents.size + 1) * plan.deltaIntervalMs
                val finalizeWaitMs = finalizeTargetMs - SystemClock.elapsedRealtime()
                if (finalizeWaitMs > 0L) delay(finalizeWaitMs)
                viewModel.applyOfflineBenchmarkEvent(plan.messageUpdatedEvent)
                viewModel.applyOfflineBenchmarkEvent(plan.tabIdleEvent)
                streamDispatchedComplete.value = true
            }
    }

    private fun dispatchBenchmarkStreamEvent(event: WsServerEvent) {
        if (useBufferedStreamingDeltas && event is WsServerEvent.MessageDelta) {
            viewModel.applyOfflineBenchmarkDeltaBuffered(event, flushNow = true)
        } else {
            viewModel.applyOfflineBenchmarkEvent(event)
        }
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val EXTRA_AUTO_START = "auto_start"
    }
}

/**
 * Isolated recomposition scope for the streaming benchmark status pill.
 *
 * Keeps [MainViewModel.activeMessages] collection out of the root `Box` lambda and gated behind
 * [streamDispatchedComplete] so the overlay does zero state collection or recomposition while
 * streaming deltas are actively being measured.
 */
@Composable
private fun StreamingBenchmarkOverlayHost(
    viewModel: MainViewModel,
    expectedMessageId: String,
    streamStarted: StateFlow<Boolean>,
    streamDispatchedComplete: StateFlow<Boolean>,
    autoStart: Boolean,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val started by streamStarted.collectAsStateWithLifecycle()
    val dispatchedComplete by streamDispatchedComplete.collectAsStateWithLifecycle()
    if (autoStart) {
        LaunchedEffect(Unit) { onStart() }
    }
    val renderedComplete =
        if (dispatchedComplete) {
            val activeMessages by viewModel.activeMessages.collectAsStateWithLifecycle()
            activeMessages.any { it.id == expectedMessageId && it.status == MessageStatus.COMPLETE }
        } else {
            false
        }
    StreamingBenchmarkOverlay(
        started = started,
        completed = renderedComplete,
        onStart = onStart,
        modifier = modifier,
    )
}

@Composable
private fun StreamingBenchmarkOverlay(
    started: Boolean,
    completed: Boolean,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (tag, label) =
        when {
            completed -> "benchmark_stream_complete" to "Done"
            started -> "benchmark_stream_running" to "Live"
            else -> "benchmark_stream_start" to "Start"
        }
    val clickModifier = if (!started) Modifier.clickable(onClick = onStart) else Modifier
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        modifier = modifier.then(clickModifier).testTag(tag),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}

/**
 * Isolated recomposition scope for the interactive PTY benchmark status pill.
 *
 * Does zero terminal frame state collection while VT output chunks are actively being measured.
 */
@Composable
private fun PtyBenchmarkOverlayHost(
    ptyStarted: StateFlow<Boolean>,
    ptyCompleted: StateFlow<Boolean>,
    autoStart: Boolean,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val started by ptyStarted.collectAsStateWithLifecycle()
    val completed by ptyCompleted.collectAsStateWithLifecycle()
    if (autoStart) {
        LaunchedEffect(Unit) { onStart() }
    }
    val (tag, label) =
        when {
            completed -> "benchmark_pty_complete" to "Done"
            started -> "benchmark_pty_running" to "Live"
            else -> "benchmark_pty_start" to "Start"
        }
    val clickModifier = if (!started) Modifier.clickable(onClick = onStart) else Modifier
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        tonalElevation = 2.dp,
        modifier = modifier.then(clickModifier).testTag(tag),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        )
    }
}
