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
import androidx.compose.material3.BasicAlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Shape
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
 * A dialog with a title, a body and its buttons. Each theme wraps it in its own frame: a blue
 * window in Retro, inked/brass panels in Comic/Steampunk, HUD chamfered frame in Cyberpunk,
 * porcelain frame in Garden Tea, and crisp bordered surfaces in the remaining themes.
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
    when (val panels = AppTheme.chrome.panels) {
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
        is PanelStyle.Inked -> {
            val shape = themedCorner(16.dp)
            FramedAlertDialog(
                onDismissRequest = onDismissRequest,
                title = title,
                text = text,
                confirmButton = confirmButton,
                modifier = modifier,
                dismissButton = dismissButton,
                properties = properties,
                frame =
                    DialogFrameStyle(
                        shape = shape,
                        containerColor = Color.Transparent,
                        border = null,
                        frameModifier = Modifier.inkPanel(panels.inks, shape, panels.inks.panel),
                    ),
            )
        }
        PanelStyle.Material -> {
            val backdrop = AppTheme.chrome.backdrop
            val scheme = MaterialTheme.colorScheme
            val shape =
                when (backdrop) {
                    is Backdrop.CodeRain -> themedCorner(6.dp)
                    is Backdrop.CyberCircuit -> themedCorner(12.dp)
                    is Backdrop.Vacation -> VacationNotchedShape(8.dp)
                    is Backdrop.FeverMuseum -> FeverMuseumNotchedShape(8.dp)
                    is Backdrop.Paris -> ParisNotchedShape(8.dp)
                    is Backdrop.HalftoneJellyfish -> themedCorner(16.dp)
                    else -> themedCorner(20.dp)
                }
            val containerColor =
                when (backdrop) {
                    is Backdrop.CyberCircuit -> CyberpunkSurfaceContainer
                    is Backdrop.Botanical -> GardenTeaPorcelain
                    is Backdrop.Vacation -> VacationAlabaster
                    is Backdrop.FeverMuseum -> FeverMuseumSurfaceContainer
                    is Backdrop.Paris -> ParisIvory
                    is Backdrop.Snowfall -> ChristmasSurfaceContainer
                    is Backdrop.CodeRain -> Hacking90sSurfaceContainer
                    is Backdrop.HalftoneJellyfish -> backdrop.texture.elevatedSurface
                    Backdrop.Plain,
                    is Backdrop.Paper,
                    is Backdrop.Gearwork ->
                        if (AppTheme.isDark) scheme.surfaceContainer else scheme.surface
                }
            val border =
                when (backdrop) {
                    is Backdrop.CyberCircuit,
                    is Backdrop.Botanical,
                    is Backdrop.Vacation,
                    is Backdrop.FeverMuseum,
                    is Backdrop.Paris,
                    is Backdrop.Snowfall,
                    is Backdrop.HalftoneJellyfish -> null
                    is Backdrop.CodeRain -> BorderStroke(1.dp, Hacking90sOutline)
                    Backdrop.Plain,
                    is Backdrop.Paper,
                    is Backdrop.Gearwork ->
                        BorderStroke(
                            1.dp,
                            if (AppTheme.isDark) scheme.outline else scheme.outlineVariant,
                        )
                }
            val frameModifier =
                when (backdrop) {
                    is Backdrop.CyberCircuit ->
                        Modifier.cyberpunkHudFrame(cut = 12.dp, showTicks = false)
                    is Backdrop.Botanical -> Modifier.porcelainFrame(20.dp)
                    is Backdrop.Vacation -> Modifier.vacationFrame(notchRadius = 8.dp)
                    is Backdrop.FeverMuseum -> Modifier.feverMuseumFrame(notchRadius = 8.dp)
                    is Backdrop.Paris -> Modifier.parisFrame(notchRadius = 8.dp)
                    is Backdrop.Snowfall -> Modifier.frostedPineFrame(20.dp)
                    is Backdrop.HalftoneJellyfish ->
                        Modifier.halftoneCardFrame(
                            cornerRadius = themedCornerRadius(16.dp),
                            texture = backdrop.texture,
                            strong = true,
                        )
                    else -> Modifier
                }
            FramedAlertDialog(
                onDismissRequest = onDismissRequest,
                title = title,
                text = text,
                confirmButton = confirmButton,
                modifier = modifier,
                dismissButton = dismissButton,
                properties = properties,
                frame =
                    DialogFrameStyle(
                        shape = shape,
                        containerColor = containerColor,
                        border = border,
                        frameModifier = frameModifier,
                    ),
            )
        }
    }
}

private data class DialogFrameStyle(
    val shape: Shape,
    val containerColor: Color,
    val border: BorderStroke?,
    val frameModifier: Modifier = Modifier,
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun FramedAlertDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier,
    dismissButton: @Composable (() -> Unit)?,
    properties: DialogProperties,
    frame: DialogFrameStyle,
) {
    BasicAlertDialog(
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        properties = properties,
    ) {
        Surface(
            shape = frame.shape,
            color = frame.containerColor,
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = frame.border,
            modifier = Modifier.widthIn(min = 280.dp, max = 560.dp).then(frame.frameModifier),
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(24.dp)) {
                CompositionLocalProvider(
                    LocalContentColor provides MaterialTheme.colorScheme.onSurface,
                ) {
                    Box(modifier = Modifier.padding(bottom = 16.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.headlineSmall, title)
                    }
                }
                CompositionLocalProvider(
                    LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant,
                ) {
                    Box(modifier = Modifier.weight(1f, fill = false).padding(bottom = 24.dp)) {
                        ProvideTextStyle(MaterialTheme.typography.bodyMedium, text)
                    }
                }
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    dismissButton?.invoke()
                    CompositionLocalProvider(LocalIsDefaultButton provides true, confirmButton)
                }
            }
        }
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
    val shape =
        when {
            AppTheme.chrome.panels is PanelStyle.Inked -> themedCorner(12.dp)
            AppTheme.chrome.panels is PanelStyle.Retro -> RoundedCornerShape(RetroMaxCorner)
            AppTheme.chrome.backdrop is Backdrop.CyberCircuit -> themedCorner(10.dp)
            AppTheme.chrome.backdrop is Backdrop.CodeRain -> themedCorner(6.dp)
            else -> themedCorner(12.dp)
        }
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier,
        shape = shape,
        containerColor = popupSurfaceColor(),
        border = popupBorderStroke(),
        content = content,
    )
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
                modifier = modifier.inkPanel(panels.inks, shape, panels.inks.panel),
                shape = shape,
                color = Color.Transparent,
                contentColor = MaterialTheme.colorScheme.onSurface,
                content = content,
            )
        PanelStyle.Retro ->
            Surface(
                modifier = modifier,
                shape = shape,
                color = popupSurfaceColor(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = popupBorderStroke(),
                shadowElevation = 4.dp,
                content = content,
            )
        PanelStyle.Material -> {
            val halftone = (AppTheme.chrome.backdrop as? Backdrop.HalftoneJellyfish)?.texture
            Surface(
                modifier =
                    if (halftone != null) {
                        modifier.halftoneCardFrame(
                            cornerRadius = themedCornerRadius(cornerRadius),
                            texture = halftone,
                            strong = true,
                        )
                    } else {
                        modifier
                    },
                shape = shape,
                color = popupSurfaceColor(),
                contentColor = MaterialTheme.colorScheme.onSurface,
                border = if (halftone != null) null else popupBorderStroke(),
                shadowElevation = 8.dp,
                content = content,
            )
        }
    }
}
