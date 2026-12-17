package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontStyle as TextFontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.TabStatus

private val RetroHeaderShape = RoundedCornerShape(8.dp)
private val RetroCardShape = RoundedCornerShape(6.dp)
private val ChipCornerShape = RoundedCornerShape(3.dp)
private val RetroWindowBorderStroke = BorderStroke(1.dp, RetroWindowFrameEdge)
private val RetroCardBorderStroke = BorderStroke(1.dp, RetroCardBorder)
private val RetroCardFinishedBorderStroke = BorderStroke(1.dp, RetroCardFinishedBorder)
private val RetroBeigeShadowBorderStroke = BorderStroke(1.dp, RetroBeigeShadow)
private val RetroButtonBorderStroke = BorderStroke(1.dp, RetroButtonBorder)

/** Colors and optional status-dot outline for content inside a [ThemedPanelHeaderCard]. */
@Immutable
data class PanelHeaderTokens(
    val content: Color,
    val mutedContent: Color,
    val semantic: SemanticColors,
    val statusDotBorder: BorderStroke?,
)

/**
 * Colors and optional outline for compact pill badges (finished count, closed count, row done tag).
 */
@Immutable
data class StatusBadgeChrome(
    val containerColor: Color,
    val contentColor: Color,
    val border: BorderStroke?,
)

/** Background, optional border, shape, and horizontal padding for an inline status chip. */
@Immutable
data class ActivityChipChrome(
    val background: Color,
    val border: BorderStroke?,
    val horizontalPadding: Dp,
    val shape: Shape,
)

/**
 * Applies [chip] decoration around a compact status label, or returns `this` unchanged when null.
 */
fun Modifier.activityChip(chip: ActivityChipChrome?): Modifier {
    if (chip == null) return this
    return background(chip.background, chip.shape)
        .then(if (chip.border != null) Modifier.border(chip.border, chip.shape) else Modifier)
        .padding(horizontal = chip.horizontalPadding)
}

/** Activity text and chip tokens for non-finished rows inside [ThemedDrawerTabCard]. */
@Immutable
data class DrawerActivityChrome(
    val fontStyle: TextFontStyle?,
    val workingColor: Color?,
    val waitingColor: Color?,
    val workingChip: ActivityChipChrome?,
    val waitingChip: ActivityChipChrome?,
) {
    /**
     * Text color for the activity line; falls back to [statusColor] when the theme uses status
     * hues.
     */
    fun textColor(status: TabStatus, working: Boolean, semantic: SemanticColors): Color =
        (if (working) workingColor else waitingColor) ?: statusColor(status, semantic)

    /** Optional chip decoration for the activity line. */
    fun chip(working: Boolean): ActivityChipChrome? = if (working) workingChip else waitingChip
}

/** Semantic tokens for badges and icons inside the tab drawer outside individual tab rows. */
@Immutable
data class DrawerChrome(
    val finishedCountBadge: StatusBadgeChrome,
    val closedCountBadge: StatusBadgeChrome,
    private val settingsIconOverride: Color?,
) {
    /**
     * Tint for the App Settings row icon, honoring [settingsIconOverride] when a theme sets one.
     */
    fun settingsIconTint(
        debugSharingEnabled: Boolean,
        debugTint: Color,
        defaultTint: Color,
    ): Color = settingsIconOverride ?: if (debugSharingEnabled) debugTint else defaultTint
}

/** Semantic tokens provided to content inside a [ThemedDrawerTabCard]. */
@Immutable
data class DrawerTabRowTokens(
    val semantic: SemanticColors,
    val contentColor: Color,
    val mutedColor: Color,
    val accentColor: Color,
    val pinnedIconTint: Color,
    val unselectedTitleWeight: FontWeight,
    val summaryFontStyle: TextFontStyle?,
    val finishedBadge: StatusBadgeChrome,
    val activity: DrawerActivityChrome,
)

/** Role of a utility action row anchored at the bottom of the tab drawer. */
enum class DrawerActionRole {
    /** Recently closed tabs history row. */
    HISTORY,

    /** App settings utility row. */
    SETTINGS,
}

@Composable
@ReadOnlyComposable
internal fun currentDrawerChrome(): DrawerChrome {
    val panels = AppTheme.chrome.panels
    val semantic = AppTheme.colors
    val scheme = MaterialTheme.colorScheme
    return when (panels) {
        is PanelStyle.Inked ->
            DrawerChrome(
                finishedCountBadge =
                    StatusBadgeChrome(
                        containerColor = semantic.success,
                        contentColor = panels.inks.panel,
                        border = inkBorder(panels.inks, 1.5.dp),
                    ),
                closedCountBadge =
                    StatusBadgeChrome(
                        containerColor = scheme.primaryContainer,
                        contentColor = scheme.onPrimaryContainer,
                        border = inkBorder(panels.inks, 1.5.dp),
                    ),
                settingsIconOverride = semantic.accent,
            )
        PanelStyle.Retro ->
            DrawerChrome(
                finishedCountBadge =
                    StatusBadgeChrome(
                        containerColor = semantic.success.copy(alpha = 0.16f),
                        contentColor = semantic.success,
                        border = RetroCardFinishedBorderStroke,
                    ),
                closedCountBadge =
                    StatusBadgeChrome(
                        containerColor = RetroSelection,
                        contentColor = Color.White,
                        border = null,
                    ),
                settingsIconOverride = null,
            )
        PanelStyle.Material ->
            DrawerChrome(
                finishedCountBadge =
                    StatusBadgeChrome(
                        containerColor = semantic.success.copy(alpha = 0.16f),
                        contentColor = semantic.success,
                        border = null,
                    ),
                closedCountBadge =
                    StatusBadgeChrome(
                        containerColor = scheme.primaryContainer,
                        contentColor = scheme.onPrimaryContainer,
                        border = null,
                    ),
                settingsIconOverride = null,
            )
    }
}

/** Framed header card for the sidebar/drawer top connection summary, with optional theme emblem. */
@Composable
fun ThemedPanelHeaderCard(
    modifier: Modifier = Modifier,
    emblem: (@Composable () -> Unit)? = null,
    contentPadding: PaddingValues =
        PaddingValues(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
    footer: (@Composable (PanelHeaderTokens) -> Unit)? = null,
    content: @Composable RowScope.(PanelHeaderTokens) -> Unit,
) {
    val header = AppTheme.chrome.panelHeader
    val panels = AppTheme.chrome.panels
    val shape =
        when (panels) {
            PanelStyle.Retro -> RetroHeaderShape
            PanelStyle.Material,
            is PanelStyle.Inked -> themedCorner(16.dp)
        }
    val tokens =
        PanelHeaderTokens(
            content = header.content,
            mutedContent = header.mutedContent,
            semantic = header.semantic,
            statusDotBorder =
                when (panels) {
                    is PanelStyle.Inked -> BorderStroke(1.dp, panels.inks.ink)
                    PanelStyle.Material,
                    PanelStyle.Retro -> null
                },
        )
    Surface(
        shape = shape,
        color = Color.Transparent,
        contentColor = header.content,
        border =
            when (panels) {
                is PanelStyle.Inked -> null
                PanelStyle.Retro -> RetroWindowBorderStroke
                PanelStyle.Material -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            },
        modifier =
            modifier
                .then(
                    when (panels) {
                        PanelStyle.Retro -> Modifier.shadow(3.dp, shape)
                        is PanelStyle.Inked ->
                            Modifier.inkPanel(panels.inks, shape, Color.Transparent)
                        PanelStyle.Material -> Modifier
                    },
                )
                .clip(shape)
                .barBackground(header),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(contentPadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val showEmblem =
                    when (panels) {
                        is PanelStyle.Inked -> true
                        PanelStyle.Material,
                        PanelStyle.Retro -> false
                    }
                if (emblem != null && showEmblem) {
                    emblem()
                    Spacer(Modifier.width(8.dp))
                }
                content(tokens)
            }
            footer?.invoke(tokens)
        }
    }
}

/** Compact inline action pill in a drawer section header (e.g. "Close finished"). */
@Composable
fun ThemedCompactActionChip(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val panels = AppTheme.chrome.panels
    val shape = themedCorner(8.dp)
    Surface(
        shape = shape,
        color =
            when (panels) {
                PanelStyle.Retro -> Color.Transparent
                is PanelStyle.Inked -> panels.inks.danger
                PanelStyle.Material -> MaterialTheme.colorScheme.surfaceContainerHigh
            },
        border =
            when (panels) {
                PanelStyle.Retro -> RetroButtonBorderStroke
                // Note: uses inks.ink (not inks.outline) so Steampunk uses SteamInk (0xFF2B1A0E).
                is PanelStyle.Inked -> BorderStroke(1.5.dp, panels.inks.ink)
                PanelStyle.Material ->
                    BorderStroke(1.dp, AppTheme.colors.success.copy(alpha = 0.4f))
            },
        modifier =
            modifier
                .clip(shape)
                .then(
                    when (panels) {
                        PanelStyle.Retro -> Modifier.background(RetroButtonFaceBands)
                        PanelStyle.Material,
                        is PanelStyle.Inked -> Modifier
                    },
                )
                .clickable(onClick = onClick),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight =
                when (panels) {
                    is PanelStyle.Inked -> FontWeight.Bold
                    PanelStyle.Material,
                    PanelStyle.Retro -> FontWeight.Medium
                },
            color =
                when (panels) {
                    PanelStyle.Retro -> RetroInk
                    is PanelStyle.Inked -> panels.inks.panel
                    PanelStyle.Material -> AppTheme.colors.success
                },
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
        )
    }
}

/** Optional decorative mascot rendered in open drawer space behind the tab list. */
@Composable
fun DrawerBackdropMascot(modifier: Modifier = Modifier) {
    when (val panels = AppTheme.chrome.panels) {
        is PanelStyle.Inked -> MascotRobot(inks = panels.inks, modifier = modifier)
        PanelStyle.Material,
        PanelStyle.Retro -> Unit
    }
}

/** Utility action row card at the bottom of the tab drawer (History / App Settings). */
@Composable
fun ThemedDrawerActionCard(
    role: DrawerActionRole,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val panels = AppTheme.chrome.panels
    val shape =
        when (panels) {
            PanelStyle.Retro -> RetroCardShape
            PanelStyle.Material,
            is PanelStyle.Inked -> themedCorner(14.dp)
        }
    Surface(
        shape = shape,
        color =
            when (panels) {
                PanelStyle.Retro,
                is PanelStyle.Inked -> Color.Transparent
                PanelStyle.Material -> MaterialTheme.colorScheme.surfaceContainer
            },
        border =
            when (panels) {
                is PanelStyle.Inked -> null
                PanelStyle.Retro -> RetroBeigeShadowBorderStroke
                PanelStyle.Material -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            },
        modifier =
            modifier
                .then(
                    when (panels) {
                        PanelStyle.Retro ->
                            Modifier.shadow(1.dp, shape)
                                .clip(shape)
                                .background(RetroButtonFaceBands)
                        is PanelStyle.Inked -> {
                            val shade =
                                when (role) {
                                    DrawerActionRole.HISTORY -> panels.inks.closedShade
                                    DrawerActionRole.SETTINGS -> panels.inks.settingsShade
                                }
                            Modifier.inkPanel(panels.inks, shape, panels.inks.panel)
                                .clip(shape)
                                .panelEdges(panels.inks, shade)
                        }
                        PanelStyle.Material -> Modifier.clip(shape)
                    },
                )
                .clickable(onClick = onClick),
        content = content,
    )
}

/** Selectable tab card in the tab drawer/sidebar, providing [DrawerTabRowTokens] to its content. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ThemedDrawerTabCard(
    selected: Boolean,
    finished: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    content: @Composable (DrawerTabRowTokens) -> Unit,
) {
    val chrome = AppTheme.chrome
    val panels = chrome.panels
    val scheme = MaterialTheme.colorScheme
    val selection = chrome.selectedRow.takeIf { selected }
    val semantic = selection?.semantic ?: AppTheme.colors
    val contentColor = selection?.content ?: scheme.onSurface
    val mutedColor = selection?.mutedContent ?: scheme.onSurfaceVariant
    val accentColor = selection?.content ?: scheme.primary

    val shape =
        when (panels) {
            PanelStyle.Retro -> RetroCardShape
            PanelStyle.Material,
            is PanelStyle.Inked -> themedCorner(14.dp)
        }
    val bg =
        when (panels) {
            is PanelStyle.Inked -> Color.Transparent
            PanelStyle.Retro ->
                when {
                    selection != null -> Color.Transparent
                    finished -> RetroCardFinished
                    else -> Color.White
                }
            PanelStyle.Material ->
                when {
                    selection != null -> Color.Transparent
                    selected -> scheme.primaryContainer.copy(alpha = 0.6f)
                    finished -> semantic.success.copy(alpha = 0.08f)
                    else -> Color.Transparent
                }
        }
    val border =
        when (panels) {
            is PanelStyle.Inked -> null
            PanelStyle.Retro ->
                when {
                    selection != null -> RetroWindowBorderStroke
                    finished -> RetroCardFinishedBorderStroke
                    else -> RetroCardBorderStroke
                }
            PanelStyle.Material ->
                when {
                    selection != null -> null
                    selected -> BorderStroke(1.dp, scheme.primary.copy(alpha = 0.45f))
                    finished -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.35f))
                    else -> null
                }
        }
    val tokens =
        when (panels) {
            is PanelStyle.Inked -> {
                val inks = panels.inks
                val chipBorder = BorderStroke(1.dp, inks.ink.copy(alpha = 0.5f))
                DrawerTabRowTokens(
                    semantic = semantic,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                    accentColor = accentColor,
                    pinnedIconTint = if (selection == null) inks.accent else accentColor,
                    unselectedTitleWeight = FontWeight.SemiBold,
                    summaryFontStyle = TextFontStyle.Italic,
                    finishedBadge =
                        StatusBadgeChrome(
                            containerColor = inks.finished,
                            contentColor = inks.panel,
                            border = inkBorder(inks, 1.5.dp),
                        ),
                    activity =
                        DrawerActivityChrome(
                            fontStyle = TextFontStyle.Italic,
                            workingColor = inks.accent,
                            waitingColor = inks.inkMuted,
                            workingChip =
                                ActivityChipChrome(
                                    background = inks.accentPale,
                                    border = chipBorder,
                                    horizontalPadding = 5.dp,
                                    shape = ChipCornerShape,
                                ),
                            waitingChip =
                                ActivityChipChrome(
                                    background = inks.panelDeep,
                                    border = chipBorder,
                                    horizontalPadding = 5.dp,
                                    shape = ChipCornerShape,
                                ),
                        ),
                )
            }
            PanelStyle.Retro ->
                DrawerTabRowTokens(
                    semantic = semantic,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                    accentColor = accentColor,
                    pinnedIconTint = accentColor,
                    unselectedTitleWeight = FontWeight.Medium,
                    summaryFontStyle = null,
                    finishedBadge =
                        StatusBadgeChrome(
                            containerColor = semantic.success.copy(alpha = 0.18f),
                            contentColor = semantic.success,
                            border = if (selection == null) RetroCardFinishedBorderStroke else null,
                        ),
                    activity =
                        DrawerActivityChrome(
                            fontStyle = null,
                            workingColor = null,
                            waitingColor = null,
                            workingChip =
                                ActivityChipChrome(
                                    background =
                                        if (selection != null) Color.White.copy(alpha = 0.2f)
                                        else RetroWorkingChip,
                                    border = null,
                                    horizontalPadding = 4.dp,
                                    shape = ChipCornerShape,
                                ),
                            waitingChip = null,
                        ),
                )
            PanelStyle.Material ->
                DrawerTabRowTokens(
                    semantic = semantic,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                    accentColor = accentColor,
                    pinnedIconTint = accentColor,
                    unselectedTitleWeight = FontWeight.Medium,
                    summaryFontStyle = null,
                    finishedBadge =
                        StatusBadgeChrome(
                            containerColor = semantic.success.copy(alpha = 0.18f),
                            contentColor = semantic.success,
                            border = null,
                        ),
                    activity =
                        DrawerActivityChrome(
                            fontStyle = null,
                            workingColor = null,
                            waitingColor = null,
                            workingChip = null,
                            waitingChip = null,
                        ),
                )
        }

    Surface(
        shape = shape,
        color = bg,
        contentColor = contentColor,
        border = border,
        modifier =
            modifier
                .fillMaxWidth()
                .then(
                    when (panels) {
                        PanelStyle.Retro -> Modifier.shadow(1.dp, shape)
                        is PanelStyle.Inked ->
                            Modifier.inkPanel(panels.inks, shape, panels.inks.panel)
                        PanelStyle.Material -> Modifier
                    },
                )
                .clip(shape)
                .then(if (selection != null) Modifier.barBackground(selection) else Modifier)
                .then(
                    when (panels) {
                        is PanelStyle.Inked ->
                            Modifier.panelEdges(
                                panels.inks,
                                if (selection != null) panels.inks.selectedCardShade
                                else panels.inks.cardShade,
                            )
                        PanelStyle.Material,
                        PanelStyle.Retro -> Modifier
                    },
                )
                .then(
                    if (onLongClick != null) {
                        Modifier.combinedClickable(
                            onClick = onClick,
                            onLongClick = onLongClick,
                            onLongClickLabel = onLongClickLabel,
                        )
                    } else {
                        Modifier.clickable(onClick = onClick)
                    },
                ),
    ) {
        content(tokens)
    }
}
