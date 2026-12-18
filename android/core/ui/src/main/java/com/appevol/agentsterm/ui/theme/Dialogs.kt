package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.appevol.agentsterm.core.ui.R

/**
 * True inside the confirm slot of a [ThemedAlertDialog]: buttons there are the dialog's default.
 */
internal val LocalIsDefaultButton = compositionLocalOf { false }

private val RetroWindowShape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp)

/**
 * A dialog with a title, a body and its buttons. In the retro look it is a small window: a blue
 * title bar with a red close button, over a beige body.
 */
@Composable
fun ThemedAlertDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    properties: DialogProperties = DialogProperties(),
) {
    when (AppTheme.chrome.panels) {
        PanelStyle.Material,
        is PanelStyle.Inked ->
            AlertDialog(
                onDismissRequest = onDismissRequest,
                title = title,
                text = text,
                confirmButton = confirmButton,
                modifier = modifier,
                dismissButton = dismissButton,
                containerColor = AlertDialogDefaults.containerColor.solid(),
                properties = properties,
            )
        PanelStyle.Retro ->
            RetroAlertDialog(
                onDismissRequest,
                title,
                text,
                confirmButton,
                modifier,
                dismissButton,
                properties,
            )
    }
}

/** A retro dialog: a small window with a blue title bar and a red close button. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RetroAlertDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier,
    dismissButton: @Composable (() -> Unit)?,
    properties: DialogProperties,
) {
    val titleBar = AppTheme.chrome.titleBar
    BasicAlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        properties = properties,
    ) {
        Column(
            modifier =
                Modifier.widthIn(min = 280.dp, max = 560.dp)
                    .shadow(12.dp, RetroWindowShape)
                    .clip(RetroWindowShape)
                    .background(RetroWindowFrame)
                    .border(1.dp, RetroWindowFrameEdge, RetroWindowShape),
        ) {
            Row(
                modifier =
                    Modifier.fillMaxWidth()
                        .barBackground(titleBar)
                        .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    CompositionLocalProvider(LocalContentColor provides titleBar.content) {
                        ProvideTextStyle(
                            titleBarTitleStyle(MaterialTheme.typography.titleSmall),
                            title,
                        )
                    }
                }
                RetroCloseButton(onClick = onDismissRequest)
            }
            Column(
                modifier =
                    Modifier.padding(start = 3.dp, end = 3.dp, bottom = 3.dp)
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background)
                        .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 8.dp),
            ) {
                CompositionLocalProvider(
                    LocalContentColor provides MaterialTheme.colorScheme.onBackground,
                ) {
                    Box(modifier = Modifier.weight(1f, fill = false)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                    // Desktop dialog order: the default button first, Cancel last.
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        CompositionLocalProvider(LocalIsDefaultButton provides true, confirmButton)
                        dismissButton?.invoke()
                    }
                }
            }
        }
    }
}

/** The red close button at the end of a retro title bar. */
@Composable
private fun RetroCloseButton(onClick: () -> Unit) {
    val shape = RoundedCornerShape(4.dp)
    val label = stringResource(R.string.action_close)
    Box(
        modifier =
            Modifier.size(30.dp)
                .clip(shape)
                .background(Brush.linearGradient(RetroCloseButtonColors))
                .border(1.dp, Color.White.copy(alpha = 0.9f), shape)
                .clickable(onClickLabel = label, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Close,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(20.dp),
        )
    }
}

/**
 * An overflow or context dropdown menu styled for the current theme and always opaque over content.
 */
@Composable
fun ThemedDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    when (val panels = AppTheme.chrome.panels) {
        is PanelStyle.Inked ->
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = onDismissRequest,
                modifier = modifier,
                shape = themedCorner(12.dp),
                containerColor = panels.inks.panel,
                border = inkBorder(panels.inks),
                content = content,
            )
        PanelStyle.Material,
        PanelStyle.Retro -> {
            val backdrop = AppTheme.chrome.backdrop
            val isCyber = backdrop is Backdrop.CyberCircuit
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = onDismissRequest,
                modifier = modifier,
                shape = if (isCyber) themedCorner(10.dp) else MenuDefaults.shape,
                containerColor = MenuDefaults.containerColor.solid(),
                border =
                    when (backdrop) {
                        is Backdrop.Botanical ->
                            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                        is Backdrop.CyberCircuit ->
                            BorderStroke(1.dp, CyberpunkNeonCyan.copy(alpha = 0.6f))
                        else -> null
                    },
                content = content,
            )
        }
    }
}

/**
 * A panel that floats over a dimmed screen with nothing to anchor it, such as the actions for a
 * long-pressed message. It has the colors of a [ThemedDropdownMenu] and is as opaque.
 */
@Composable
fun ThemedFloatingPanel(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 16.dp,
    content: @Composable () -> Unit,
) {
    val shape = themedCorner(cornerRadius)
    when (val panels = AppTheme.chrome.panels) {
        is PanelStyle.Inked ->
            Surface(
                modifier = modifier,
                shape = shape,
                color = panels.inks.panel,
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = inkBorder(panels.inks),
                content = content,
            )
        PanelStyle.Material,
        PanelStyle.Retro ->
            Surface(
                modifier = modifier,
                shape = shape,
                color = MenuDefaults.containerColor.solid(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                shadowElevation = 8.dp,
                content = content,
            )
    }
}
