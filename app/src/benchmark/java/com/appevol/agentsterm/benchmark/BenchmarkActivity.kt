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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.appevol.agentsterm.ui.AgentsTermApp
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.applyOfflineBenchmarkEvent
import com.appevol.agentsterm.ui.chat.LocalAttachmentImages
import com.appevol.agentsterm.ui.loadOfflineBenchmarkState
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
    private val viewModel: MainViewModel by viewModels()
    private val streamStarted = MutableStateFlow(false)
    private val streamDispatchedComplete = MutableStateFlow(false)
    private var streamingPlan: StreamingReplyPlan? = null
    private var streamJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val mode = intent?.getStringExtra(EXTRA_MODE) ?: BenchmarkWorkloads.MODE_HEAVY_SCROLL
        val isStreamingMode = mode == BenchmarkWorkloads.MODE_STREAMING_REPLY
        val autoStart = intent?.getBooleanExtra(EXTRA_AUTO_START, false) ?: false

        streamJob?.cancel()
        streamStarted.value = false
        streamDispatchedComplete.value = false
        // Pre-build the streaming plan during activity setup (outside Macrobenchmark measureBlock)
        // so starting the stream does zero fixture allocation on the UI thread.
        streamingPlan = if (isStreamingMode) BenchmarkWorkloads.streamingReplyPlan() else null
        viewModel.loadOfflineBenchmarkState(
            if (isStreamingMode) {
                BenchmarkWorkloads.streamingWorkspace()
            } else {
                BenchmarkWorkloads.heavyWorkspace()
            },
        )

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
                                streamStarted = streamStarted,
                                streamDispatchedComplete = streamDispatchedComplete,
                                autoStart = autoStart,
                                onStart = ::startStreamingReplay,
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

    override fun onDestroy() {
        streamJob?.cancel()
        streamJob = null
        super.onDestroy()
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
                    viewModel.applyOfflineBenchmarkEvent(deltaEvent)
                }
                val finalizeTargetMs = startMs + (plan.deltaEvents.size + 1) * plan.deltaIntervalMs
                val finalizeWaitMs = finalizeTargetMs - SystemClock.elapsedRealtime()
                if (finalizeWaitMs > 0L) delay(finalizeWaitMs)
                viewModel.applyOfflineBenchmarkEvent(plan.messageUpdatedEvent)
                viewModel.applyOfflineBenchmarkEvent(plan.tabIdleEvent)
                streamDispatchedComplete.value = true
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
            activeMessages.any {
                it.id == BenchmarkWorkloads.STREAMING_MESSAGE_ID && it.status == "complete"
            }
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
