package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Container for a horizontal row of mutually-exclusive mode tabs (segmented pill or desktop tab
 * strip).
 */
@Composable
fun ThemedSegmentedBar(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    when (val panels = AppTheme.chrome.panels) {
        PanelStyle.Retro ->
            Surface(
                shape = RectangleShape,
                color = Color.Transparent,
                border = null,
                modifier = modifier.fillMaxWidth().retroTabBaseline(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(PaddingValues(horizontal = 4.dp)),
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    content = content,
                )
            }
        is PanelStyle.Inked -> {
            val shape = themedCorner(16.dp)
            Surface(
                shape = shape,
                color = panels.inks.panel,
                border = inkBorder(panels.inks),
                modifier = modifier.fillMaxWidth().brassOuterRim(panels.inks, shape),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(PaddingValues(4.dp)),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    content = content,
                )
            }
        }
        PanelStyle.Material -> {
            val isVacation = AppTheme.chrome.backdrop is Backdrop.Vacation
            val isFeverMuseum = AppTheme.chrome.backdrop is Backdrop.FeverMuseum
            val isParis = AppTheme.chrome.backdrop is Backdrop.Paris
            val halftone = (AppTheme.chrome.backdrop as? Backdrop.HalftoneJellyfish)?.texture
            val barShape = if (isFeverMuseum) FeverMuseumNotchedShape(6.dp) else themedCorner(16.dp)
            Surface(
                shape = barShape,
                color =
                    when {
                        isVacation -> VacationAlabaster
                        isFeverMuseum -> FeverMuseumSurfaceContainer
                        isParis -> ParisIvory
                        halftone != null -> halftone.elevatedSurface
                        // A sunken trough, in which the selected tab is the raised white piece.
                        isDaylight -> MaterialTheme.colorScheme.surfaceContainerHigh
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    },
                border =
                    if (isFeverMuseum) {
                        null
                    } else {
                        BorderStroke(
                            1.dp,
                            when {
                                isVacation -> VacationGoldHairline
                                isParis -> ParisZincSlateSoft
                                halftone != null -> halftone.border
                                else -> MaterialTheme.colorScheme.outlineVariant
                            },
                        )
                    },
                modifier =
                    modifier
                        .fillMaxWidth()
                        .then(
                            if (isFeverMuseum) {
                                Modifier.feverMuseumFrame(
                                    notchRadius = 6.dp,
                                    gap = 2.dp,
                                    baroqueCorners = false,
                                )
                            } else {
                                Modifier
                            },
                        ),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(PaddingValues(4.dp)),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    content = content,
                )
            }
        }
    }
}

/** One selectable tab inside a [ThemedSegmentedBar]. */
@Composable
fun ThemedSegmentedTab(
    selected: Boolean,
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val panels = AppTheme.chrome.panels
    val backdrop = AppTheme.chrome.backdrop
    val isCyber = backdrop is Backdrop.CyberCircuit
    val isVacation = backdrop is Backdrop.Vacation
    val isFeverMuseum = backdrop is Backdrop.FeverMuseum
    val isParis = backdrop is Backdrop.Paris
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val cyberAction =
        if (isCyber && selected) AppTheme.chrome.primaryAction as? PrimaryActionStyle.Brushed
        else null
    val contentColor =
        when {
            panels is PanelStyle.Retro -> MaterialTheme.colorScheme.onSurface
            panels is PanelStyle.Inked -> if (selected) panels.inks.ink else panels.inks.inkMuted
            cyberAction != null -> cyberAction.content
            halftone != null && selected -> halftone.selectedChipContent
            isVacation && selected -> VacationOnTerracottaBlush
            isFeverMuseum && selected -> FeverMuseumOnCrimson
            isParis && selected -> ParisOnRoseBlush
            selected -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    val shape =
        when (panels) {
            PanelStyle.Retro -> RectangleShape
            PanelStyle.Material,
            is PanelStyle.Inked ->
                if (isFeverMuseum) FeverMuseumNotchedShape(4.dp) else themedCorner(12.dp)
        }
    Surface(
        shape = shape,
        color =
            when {
                panels is PanelStyle.Retro -> Color.Transparent
                panels is PanelStyle.Inked ->
                    if (selected) panels.inks.accentPale else Color.Transparent
                cyberAction != null -> Color.Transparent
                halftone != null && selected -> halftone.selectedChipBg
                isVacation && selected -> VacationTerracottaBlush
                isFeverMuseum && selected -> FeverMuseumCrimson
                isParis && selected -> ParisRoseBlush
                isDaylight && selected -> Color.White
                selected -> MaterialTheme.colorScheme.primaryContainer
                else -> Color.Transparent
            },
        border =
            when {
                panels is PanelStyle.Inked && selected -> BorderStroke(1.5.dp, panels.inks.outline)
                cyberAction != null -> BorderStroke(1.25.dp, CyberpunkActionEdge)
                halftone != null && selected -> BorderStroke(1.dp, halftone.borderStrong)
                isVacation && selected -> BorderStroke(1.25.dp, VacationTerracotta)
                isFeverMuseum && selected -> BorderStroke(1.25.dp, FeverMuseumGoldLight)
                isParis && selected -> BorderStroke(1.25.dp, ParisRouge)
                AppTheme.chrome.isPlain && selected ->
                    BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f))
                else -> null
            },
        modifier =
            modifier
                .height(44.dp)
                .then(if (selected) Modifier.daylightLift(shape) else Modifier)
                .then(
                    when (panels) {
                        PanelStyle.Retro -> Modifier.retroTab(selected)
                        PanelStyle.Material,
                        is PanelStyle.Inked ->
                            Modifier.clip(shape)
                                .then(
                                    if (cyberAction != null) Modifier.background(cyberAction.brush)
                                    else Modifier,
                                )
                    },
                )
                .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = contentColor,
                modifier = Modifier.size(17.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge,
                fontWeight =
                    if (panels is PanelStyle.Inked && selected) FontWeight.Bold
                    else FontWeight.Medium,
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
