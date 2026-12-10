package com.appevol.agentsterm.ui.desktop

import androidx.compose.runtime.Immutable
import com.appevol.agentsterm.desktop.DesktopFrame
import com.appevol.agentsterm.desktop.DesktopKey
import com.appevol.agentsterm.desktop.DesktopStreamState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * What the desktop UI needs from the rest of the app. The flows are collected inside the leaves
 * that show them, so a new picture never recomposes the chat around the pane.
 */
@Immutable
internal data class DesktopUiSource(
    val frame: StateFlow<DesktopFrame?> = MutableStateFlow(null),
    val streamState: StateFlow<DesktopStreamState> = MutableStateFlow(DesktopStreamState.IDLE),
    val isPaneExpanded: StateFlow<Boolean> = MutableStateFlow(true),
    val isBusy: StateFlow<Boolean> = MutableStateFlow(false),
    /** Keeps the stream open until the returned handle is closed. */
    val watch: () -> AutoCloseable = { AutoCloseable {} },
    val onSetPaneExpanded: (Boolean) -> Unit = {},
    val onOpenViewer: () -> Unit = {},
    val onStart: () -> Unit = {},
    val onStop: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    /** Clicks on a pixel of the desktop's screen. */
    val onTap: (x: Int, y: Int) -> Unit = { _, _ -> },
    val onTypeText: (String) -> Unit = {},
    val onPressKey: (DesktopKey) -> Unit = {},
)
