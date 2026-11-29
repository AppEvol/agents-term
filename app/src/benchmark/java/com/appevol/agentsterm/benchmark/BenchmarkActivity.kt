package com.appevol.agentsterm.benchmark

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.ui.AgentsTermApp
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.chat.LocalAttachmentImages
import com.appevol.agentsterm.ui.loadOfflineBenchmarkState
import com.appevol.agentsterm.ui.theme.AgentsTermTheme

/**
 * Benchmark-only entry activity (excluded from `debug` and `release` builds).
 *
 * Seeds [MainViewModel] with a deterministic, zero-network workspace before composing
 * [AgentsTermApp] so Jetpack Macrobenchmark can measure Compose scrolling, Markdown
 * layout/drawing, tool-call runs, and tab switching without a live VM daemon.
 */
class BenchmarkActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        viewModel.loadOfflineBenchmarkState(BenchmarkWorkloads.heavyWorkspace())
        setContent {
            val theme by viewModel.appTheme.collectAsStateWithLifecycle()
            AgentsTermTheme(theme = theme) {
                CompositionLocalProvider(LocalAttachmentImages provides viewModel.attachmentImages) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { testTagsAsResourceId = true },
                    ) {
                        AgentsTermApp(viewModel = viewModel)
                    }
                }
            }
        }
    }
}
