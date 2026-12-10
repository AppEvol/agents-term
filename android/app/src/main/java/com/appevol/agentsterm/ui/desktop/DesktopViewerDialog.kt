package com.appevol.agentsterm.ui.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.R
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme
import com.appevol.agentsterm.ui.theme.ThemedAlertDialog
import com.appevol.agentsterm.ui.theme.ThemedButton
import com.appevol.agentsterm.ui.theme.ThemedOutlinedButton
import com.appevol.agentsterm.ui.theme.ThemedTextButton

/**
 * The desktop on the whole screen: the live picture with pinch-to-zoom while it runs, and otherwise
 * what is needed to get it running.
 */
@Composable
internal fun DesktopViewerDialog(
    status: DesktopStatus,
    source: DesktopUiSource,
    onDismiss: () -> Unit,
) {
    // Makes the daemon look again for a display server, in case one was just installed.
    LaunchedEffect(Unit) { source.onRefresh() }
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // A surface, so that text without a colour of its own contrasts with the background.
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize().testTag("desktop_viewer_dialog"),
        ) {
            Column(modifier = Modifier.statusBarsPadding().navigationBarsPadding()) {
                DesktopViewerTitleBar(status = status, source = source, onDismiss = onDismiss)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                DesktopViewerContent(
                    status = status,
                    source = source,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun DesktopViewerTitleBar(
    status: DesktopStatus,
    source: DesktopUiSource,
    onDismiss: () -> Unit,
) {
    val isBusy by source.isBusy.collectAsStateWithLifecycle()
    var confirmStop by rememberSaveable { mutableStateOf(false) }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            IconButton(onClick = onDismiss, modifier = Modifier.testTag("desktop_viewer_close")) {
                Icon(
                    imageVector = Icons.Rounded.Close,
                    contentDescription = stringResource(R.string.desktop_action_close),
                )
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 4.dp)) {
                Text(
                    text = stringResource(R.string.desktop_title),
                    style = MaterialTheme.typography.titleMedium,
                )
                if (status.state == DesktopState.RUNNING) {
                    val streamState by source.streamState.collectAsStateWithLifecycle()
                    Text(
                        text =
                            listOfNotNull(
                                    "${status.width}×${status.height}",
                                    streamState.label()?.let { stringResource(it) },
                                )
                                .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("desktop_viewer_status"),
                    )
                }
            }
            if (status.state == DesktopState.RUNNING) {
                ThemedTextButton(
                    onClick = { confirmStop = true },
                    enabled = !isBusy,
                    modifier = Modifier.testTag("desktop_stop_button"),
                ) {
                    Text(
                        text = stringResource(R.string.desktop_action_stop),
                        color = AppTheme.colors.danger,
                    )
                }
            }
        }
    }
    if (confirmStop) {
        ThemedAlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(stringResource(R.string.desktop_stop_confirm_title)) },
            text = { Text(stringResource(R.string.desktop_stop_confirm_body)) },
            confirmButton = {
                ThemedTextButton(
                    onClick = {
                        confirmStop = false
                        source.onStop()
                    },
                    modifier = Modifier.testTag("desktop_stop_confirm_button"),
                ) {
                    Text(stringResource(R.string.desktop_action_stop))
                }
            },
            dismissButton = {
                ThemedTextButton(onClick = { confirmStop = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun DesktopViewerContent(
    status: DesktopStatus,
    source: DesktopUiSource,
    modifier: Modifier = Modifier,
) {
    when (status.state) {
        DesktopState.RUNNING ->
            Column(modifier = modifier.background(Color.Black)) {
                status.detail?.let { detail ->
                    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier =
                                Modifier.fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                                    .testTag("desktop_viewer_notice"),
                        )
                    }
                }
                DesktopLiveView(
                    source = source,
                    zoomable = true,
                    modifier = Modifier.weight(1f).fillMaxWidth().testTag("desktop_viewer_picture"),
                )
            }
        DesktopState.STARTING ->
            DesktopViewerMessage(
                title = stringResource(R.string.desktop_starting_body),
                body = null,
                modifier = modifier,
            ) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(28.dp))
            }
        DesktopState.STOPPED ->
            DesktopViewerMessage(
                title = stringResource(R.string.desktop_stopped_title),
                body = status.detail ?: stringResource(R.string.desktop_stopped_body),
                modifier = modifier,
            ) {
                val isBusy by source.isBusy.collectAsStateWithLifecycle()
                ThemedButton(
                    onClick = source.onStart,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("desktop_start_button"),
                ) {
                    Text(stringResource(R.string.desktop_action_start))
                }
            }
        DesktopState.UNAVAILABLE ->
            DesktopViewerMessage(
                title = stringResource(R.string.desktop_unavailable_title),
                body = status.detail,
                modifier = modifier,
            ) {
                val isBusy by source.isBusy.collectAsStateWithLifecycle()
                ThemedOutlinedButton(
                    onClick = source.onRefresh,
                    enabled = !isBusy,
                    modifier = Modifier.testTag("desktop_refresh_button"),
                ) {
                    Text(stringResource(R.string.desktop_action_check_again))
                }
            }
    }
}

/** A centered explanation with one thing to do about it. */
@Composable
private fun DesktopViewerMessage(
    title: String,
    body: String?,
    modifier: Modifier = Modifier,
    action: @Composable () -> Unit,
) {
    Box(modifier = modifier.padding(32.dp), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.widthIn(max = 420.dp),
        ) {
            Icon(
                imageVector = AppIcons.DesktopWindows,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(40.dp),
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            if (body != null) {
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag("desktop_viewer_detail"),
                )
            }
            action()
        }
    }
}
