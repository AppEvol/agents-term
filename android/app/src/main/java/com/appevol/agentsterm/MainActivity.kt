package com.appevol.agentsterm

import android.content.Intent
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.metrics.performance.JankStats
import androidx.metrics.performance.PerformanceMetricsState
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.debug.ForegroundActivityTracker
import com.appevol.agentsterm.debug.JankStatsTracker
import com.appevol.agentsterm.debug.ScreenCaptureConsent
import com.appevol.agentsterm.debug.ScreenCaptureConsentHost
import com.appevol.agentsterm.reminders.alarm.ReminderAlarmScheduler
import com.appevol.agentsterm.ui.AgentsTermApp
import com.appevol.agentsterm.ui.AppRoute
import com.appevol.agentsterm.ui.MainViewModel
import com.appevol.agentsterm.ui.chat.LocalAttachmentImages
import com.appevol.agentsterm.ui.chat.LocalVmInlineImages
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppTheme

class MainActivity : ComponentActivity(), ScreenCaptureConsentHost {
    override val defaultViewModelProviderFactory: ViewModelProvider.Factory
        get() = MainViewModel.Factory((application as AgentsTermApplication).container)

    private val viewModel: MainViewModel by viewModels()
    private var jankStats: JankStats? = null

    private val screenCaptureConsent =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            ScreenCaptureConsent.deliver(it)
        }

    override fun launchScreenCaptureConsent() {
        screenCaptureConsent.launch(
            getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(),
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val launchedFromHistory =
            ((intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
        if (savedInstanceState == null && !launchedFromHistory) {
            handleIntent(intent)
        }
        setContent {
            val theme by viewModel.appTheme.collectAsStateWithLifecycle()
            AgentsTermTheme(theme = theme) {
                SystemBarIcons()
                JankScreenStateEffect()
                CompositionLocalProvider(
                    LocalAttachmentImages provides viewModel.attachmentImages,
                    LocalVmInlineImages provides viewModel.vmInlineImages,
                ) {
                    Box(
                        modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
                    ) {
                        AgentsTermApp(viewModel = viewModel)
                    }
                }
            }
        }
        jankStats =
            JankStats.createAndTrack(window) { frameData ->
                val states = frameData.states.associate { it.key to it.value }
                viewModel.jankStatsTracker.recordFrame(
                    durationMs = frameData.frameDurationUiNanos / NANOS_PER_MS,
                    isJank = frameData.isJank,
                    states = states,
                )
            }
    }

    /** Tags JankStats frames with the current screen/tab type so jank can be attributed. */
    @Composable
    private fun JankScreenStateEffect() {
        val view = LocalView.current
        val route by viewModel.route.collectAsStateWithLifecycle()
        val chromeState by viewModel.chromeState.collectAsStateWithLifecycle()
        val isNotesSelected by viewModel.notesNav.isNotesSelected.collectAsStateWithLifecycle()
        val screenTag =
            when (route) {
                is AppRoute.Connect -> "connect"
                is AppRoute.Settings -> "settings"
                is AppRoute.Appearance -> "appearance"
                AppRoute.Workspace -> {
                    val tab = chromeState.activeTab
                    when {
                        isNotesSelected -> "workspace:notes"
                        tab == null -> "workspace:empty"
                        tab.isPtyShell -> "workspace:terminal"
                        else -> "workspace:chat"
                    }
                }
            }
        LaunchedEffect(view, screenTag) {
            PerformanceMetricsState.getHolderForHierarchy(view)
                .state
                ?.putState(JankStatsTracker.STATE_KEY_SCREEN, screenTag)
        }
    }

    /** Keeps the status and navigation bar icons readable on the current theme's bars. */
    @Composable
    private fun SystemBarIcons() {
        val lightStatusIcons = AppTheme.lightStatusBarIcons
        val lightNavigationIcons = AppTheme.isDark
        LaunchedEffect(lightStatusIcons, lightNavigationIcons) {
            enableEdgeToEdge(
                statusBarStyle = systemBarStyle(lightIcons = lightStatusIcons),
                navigationBarStyle = systemBarStyle(lightIcons = lightNavigationIcons),
            )
        }
    }

    private fun systemBarStyle(lightIcons: Boolean): SystemBarStyle =
        if (lightIcons) {
            SystemBarStyle.dark(Color.TRANSPARENT)
        } else {
            SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        jankStats?.isTrackingEnabled = true
        ForegroundActivityTracker.onResumed(this)
        viewModel.onForegroundChanged(inForeground = true)
    }

    override fun onPause() {
        jankStats?.isTrackingEnabled = false
        ForegroundActivityTracker.onPaused(this)
        super.onPause()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            viewModel.onForegroundChanged(inForeground = false)
        }
        super.onStop()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val alreadyConsumed = runCatching {
            intent.getBooleanExtra(EXTRA_DEEP_LINK_CONSUMED, false)
        }
            .getOrDefault(false)
        if (alreadyConsumed) return
        val openNoteId = runCatching {
            intent.getStringExtra(ReminderAlarmScheduler.EXTRA_OPEN_NOTE_ID)
        }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        if (openNoteId != null) {
            runCatching { intent.putExtra(EXTRA_DEEP_LINK_CONSUMED, true) }
            viewModel.reminders.reloadFromMirror()
            viewModel.notesNav.openNoteInFullMode(openNoteId)
            return
        }
        val data = intent.dataString ?: return
        if (data.startsWith("agentsterm://", ignoreCase = true)) {
            // Mark consumed via an extra rather than clearing intent.data so ActivityScenario's
            // Intent.filterEquals() matching still recognizes this activity on launch/recreate.
            runCatching { intent.putExtra(EXTRA_DEEP_LINK_CONSUMED, true) }
            viewModel.handleIncomingPairingUri(data)
        }
    }

    internal companion object {
        const val EXTRA_DEEP_LINK_CONSUMED = "com.appevol.agentsterm.extra.DEEP_LINK_CONSUMED"
        private const val NANOS_PER_MS = 1_000_000.0
    }
}
