package com.appevol.agentsterm.ui.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.data.DesktopState
import com.appevol.agentsterm.data.DesktopStatus
import com.appevol.agentsterm.desktop.DesktopStreamState
import com.appevol.agentsterm.feature.desktop.R
import com.appevol.agentsterm.ui.icons.AppIcons
import com.appevol.agentsterm.ui.theme.AppTheme

/** Tall enough for a 16:9 screen on a phone, short enough to leave the chat room on a tablet. */
private val PANE_PICTURE_MAX_HEIGHT = 260.dp

/**
 * The desktop above the chat of an agent tab: a title bar that is always there while a desktop
 * runs, and under it the live picture, which the user can fold away.
 *
 * Shows nothing while no desktop is running or starting.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DesktopPane(
    status: DesktopStatus,
    source: DesktopUiSource,
    modifier: Modifier = Modifier,
) {
    if (status.state != DesktopState.RUNNING && status.state != DesktopState.STARTING) return
    val expanded by source.isPaneExpanded.collectAsStateWithLifecycle()
    // With the keyboard up there is not enough room for the picture and the chat.
    val showPicture = expanded && status.state == DesktopState.RUNNING && !WindowInsets.isImeVisible
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier.fillMaxWidth().testTag("desktop_pane"),
    ) {
        Column {
            DesktopPaneTitleBar(
                status = status,
                source = source,
                expanded = expanded,
                showsPicture = showPicture,
            )
            if (showPicture) {
                val fullscreenLabel = stringResource(R.string.desktop_action_fullscreen)
                Box(
                    modifier =
                        Modifier.fillMaxWidth()
                            .background(Color.Black)
                            .semantics { contentDescription = fullscreenLabel }
                            .clickable(
                                onClickLabel = fullscreenLabel,
                                role = Role.Button,
                                onClick = source.onOpenViewer,
                            )
                            .testTag("desktop_pane_picture"),
                    contentAlignment = Alignment.Center,
                ) {
                    DesktopLiveView(
                        source = source,
                        modifier =
                            Modifier.heightIn(max = PANE_PICTURE_MAX_HEIGHT)
                                .aspectRatio(status.aspectRatio()),
                    )
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        }
    }
}

private fun DesktopStatus.aspectRatio(): Float =
    if (width > 0 && height > 0) width.toFloat() / height else 16f / 9f

@Composable
private fun DesktopPaneTitleBar(
    status: DesktopStatus,
    source: DesktopUiSource,
    expanded: Boolean,
    showsPicture: Boolean,
) {
    val toggleLabel =
        stringResource(
            if (expanded) R.string.desktop_action_collapse else R.string.desktop_action_expand,
        )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier =
            Modifier.fillMaxWidth()
                .clickable(
                    onClickLabel = toggleLabel,
                    role = Role.Button,
                    onClick = { source.onSetPaneExpanded(!expanded) },
                )
                .padding(start = 16.dp, end = 4.dp)
                .testTag("desktop_pane_toggle"),
    ) {
        Icon(
            imageVector = AppIcons.DesktopWindows,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = stringResource(R.string.desktop_title),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.width(8.dp))
        DesktopPaneStatusText(status = status, source = source, showsPicture = showsPicture)
        Spacer(Modifier.weight(1f))
        IconButton(
            onClick = source.onOpenViewer,
            modifier = Modifier.testTag("desktop_fullscreen_button"),
        ) {
            Icon(
                imageVector = AppIcons.OpenInFull,
                contentDescription = stringResource(R.string.desktop_action_fullscreen),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp),
            )
        }
        Icon(
            imageVector = if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 12.dp).size(24.dp),
        )
    }
}

/** "Starting…" for the desktop itself, otherwise the state of the picture while it is shown. */
@Composable
private fun DesktopPaneStatusText(
    status: DesktopStatus,
    source: DesktopUiSource,
    showsPicture: Boolean,
) {
    val streamState =
        if (status.state != DesktopState.STARTING && showsPicture) {
            val collected by source.streamState.collectAsStateWithLifecycle()
            collected
        } else {
            null
        }
    val label =
        when {
            status.state == DesktopState.STARTING -> R.string.desktop_status_starting
            streamState != null -> streamState.label() ?: return
            else -> return
        }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (streamState == DesktopStreamState.LIVE) {
            Box(
                modifier = Modifier.size(6.dp).background(AppTheme.colors.success, CircleShape),
            )
        }
        Text(
            text = stringResource(label),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("desktop_pane_status"),
        )
    }
}

internal fun DesktopStreamState.label(): Int? =
    when (this) {
        DesktopStreamState.IDLE -> null
        DesktopStreamState.CONNECTING -> R.string.desktop_status_connecting
        DesktopStreamState.LIVE -> R.string.desktop_status_live
        DesktopStreamState.RECONNECTING -> R.string.desktop_status_reconnecting
    }
