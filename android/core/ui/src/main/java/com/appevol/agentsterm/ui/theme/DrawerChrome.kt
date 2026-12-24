package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.text.font.FontStyle as TextFontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private val RetroHeaderShape = RoundedCornerShape(8.dp)
private val RetroCardShape = RoundedCornerShape(6.dp)
private val RetroHeaderBorderStroke = BorderStroke(1.dp, RetroSelectionEdge)
private val RetroSelectedRowBorderStroke = BorderStroke(1.dp, RetroNavy)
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

/** Colors and optional outline for compact pill badges (finished count, closed count). */
@Immutable
data class StatusBadgeChrome(
    val containerColor: Color,
    val contentColor: Color,
    val border: BorderStroke?,
)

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
    val pinnedIconTint: Color,
    val unselectedTitleWeight: FontWeight,
    val summaryFontStyle: TextFontStyle?,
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
        PanelStyle.Material -> {
            val backdrop = AppTheme.chrome.backdrop
            val isCyber = backdrop is Backdrop.CyberCircuit
            val isBotanical = backdrop is Backdrop.Botanical
            val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
            DrawerChrome(
                finishedCountBadge =
                    StatusBadgeChrome(
                        containerColor =
                            if (isBotanical) GardenTeaSageWash
                            else semantic.success.copy(alpha = 0.16f),
                        contentColor = semantic.success,
                        border =
                            when {
                                isCyber -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.4f))
                                halftone != null ->
                                    BorderStroke(1.dp, semantic.success.copy(alpha = 0.45f))
                                else -> null
                            },
                    ),
                closedCountBadge =
                    when {
                        isBotanical ->
                            StatusBadgeChrome(
                                containerColor = GardenTeaSageWash,
                                contentColor = GardenTeaSage,
                                border = BorderStroke(1.dp, GardenTeaFrameSage.copy(alpha = 0.55f)),
                            )
                        halftone != null ->
                            StatusBadgeChrome(
                                containerColor = halftone.selectedChipBg,
                                contentColor = halftone.selectedChipContent,
                                border = BorderStroke(1.dp, halftone.borderStrong),
                            )
                        else ->
                            StatusBadgeChrome(
                                containerColor = scheme.primaryContainer,
                                contentColor = scheme.onPrimaryContainer,
                                border =
                                    if (isCyber) {
                                        BorderStroke(1.dp, scheme.primary.copy(alpha = 0.45f))
                                    } else {
                                        null
                                    },
                            )
                    },
                settingsIconOverride = if (isCyber) CyberpunkNeonCyan else null,
            )
        }
    }
}

private val CyberpunkSelectedRowBrush =
    Brush.horizontalGradient(listOf(CyberpunkSelectedRowStart, CyberpunkSelectedRowEnd))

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
    val backdrop = AppTheme.chrome.backdrop
    val isBotanical = backdrop is Backdrop.Botanical
    val isSnowfall = backdrop is Backdrop.Snowfall
    val isCyber = backdrop is Backdrop.CyberCircuit
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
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
            when {
                panels is PanelStyle.Inked -> null
                panels is PanelStyle.Retro -> RetroHeaderBorderStroke
                isBotanical || isSnowfall || isCyber || halftone != null -> null
                isDaylight -> BorderStroke(1.dp, DaylightHeaderEdge)
                else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            },
        modifier =
            modifier
                .then(
                    when (panels) {
                        PanelStyle.Retro -> Modifier.shadow(2.dp, shape)
                        is PanelStyle.Inked ->
                            Modifier.inkPanel(panels.inks, shape, Color.Transparent)
                        PanelStyle.Material -> Modifier.daylightLift(shape)
                    },
                )
                .clip(shape)
                .barBackground(header)
                .then(
                    when {
                        isBotanical -> Modifier.porcelainFrame(16.dp)
                        isSnowfall -> Modifier.frostedPineFrame(16.dp)
                        isCyber -> Modifier.cyberpunkQuietFrame()
                        halftone != null ->
                            Modifier.halftoneCardFrame(themedCornerRadius(16.dp), halftone)
                        panels is PanelStyle.Retro ->
                            Modifier.retroBevel(8.dp, RetroBevelLight, RetroTaskHeaderColors.last())
                        else -> Modifier
                    },
                ),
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
    val backdrop = AppTheme.chrome.backdrop
    val isCyber = backdrop is Backdrop.CyberCircuit
    val isSnowfall = backdrop is Backdrop.Snowfall
    val isBotanical = backdrop is Backdrop.Botanical
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val shape = themedCorner(8.dp)
    Surface(
        shape = shape,
        color =
            when (panels) {
                PanelStyle.Retro -> Color.Transparent
                is PanelStyle.Inked -> panels.inks.danger
                PanelStyle.Material ->
                    when {
                        isSnowfall -> ChristmasCrimsonContainer
                        isBotanical -> GardenTeaRoseBlushChip
                        halftone != null -> halftone.elevatedSurface
                        else -> MaterialTheme.colorScheme.surfaceContainerHigh
                    }
            },
        border =
            when (panels) {
                PanelStyle.Retro -> RetroButtonBorderStroke
                // Note: uses inks.ink (not inks.outline) so Steampunk uses SteamInk (0xFF2B1A0E).
                is PanelStyle.Inked -> BorderStroke(1.5.dp, panels.inks.ink)
                PanelStyle.Material ->
                    when {
                        isCyber -> BorderStroke(1.dp, CyberpunkQuietCyan)
                        isSnowfall -> BorderStroke(1.dp, ChristmasHollyRed.copy(alpha = 0.45f))
                        isBotanical -> BorderStroke(1.dp, GardenTeaGilt.copy(alpha = 0.55f))
                        halftone != null -> BorderStroke(1.dp, halftone.borderStrong)
                        else -> BorderStroke(1.dp, AppTheme.colors.success.copy(alpha = 0.4f))
                    }
            },
        modifier =
            modifier
                .clip(shape)
                .then(
                    when (panels) {
                        PanelStyle.Retro ->
                            Modifier.background(RetroButtonFaceBands).retroBevel(4.dp)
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
                    PanelStyle.Material ->
                        when {
                            isCyber -> CyberpunkCyan
                            isSnowfall -> ChristmasOnCrimsonContainer
                            isBotanical -> GardenTeaOnRoseBlush
                            else -> AppTheme.colors.success
                        }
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

/**
 * Optional artwork, still or animated, rendered in the open whitespace behind the tabs drawer list.
 * [availableTopOffsetPx] is read in the draw phase to keep the artwork below visible tab cards
 * without triggering recomposition.
 */
@Composable
fun DrawerWhitespaceArtwork(
    modifier: Modifier = Modifier,
    availableTopOffsetPx: () -> Float = { 0f },
) {
    when (val backdrop = AppTheme.chrome.backdrop) {
        is Backdrop.HalftoneJellyfish ->
            HalftoneJellyfishDrawerScene(backdrop.texture, modifier, availableTopOffsetPx)
        is Backdrop.CyberCircuit -> CyberpunkDrawerScene(availableTopOffsetPx, modifier)
        is Backdrop.CodeRain -> CodeRainDrawerScene(availableTopOffsetPx, modifier)
        is Backdrop.Paper -> ComicDrawerScene(availableTopOffsetPx, modifier)
        is Backdrop.Gearwork -> SteampunkDrawerScene(availableTopOffsetPx, modifier)
        is Backdrop.Snowfall -> ChristmasDrawerScene(availableTopOffsetPx, modifier)
        is Backdrop.Botanical -> GardenTeaDrawerScene(availableTopOffsetPx, modifier)
        Backdrop.Plain ->
            when {
                AppTheme.chrome.panels is PanelStyle.Retro ->
                    RetroDrawerScene(availableTopOffsetPx, modifier)
                AppTheme.isDark -> MidnightDrawerScene(availableTopOffsetPx, modifier)
                else -> DaylightDrawerScene(availableTopOffsetPx, modifier)
            }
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
    val halftone = (AppTheme.chrome.backdrop as? Backdrop.HalftoneJellyfish)?.texture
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
                PanelStyle.Material ->
                    halftone?.elevatedSurface ?: MaterialTheme.colorScheme.surfaceContainer
            },
        border =
            when (panels) {
                is PanelStyle.Inked -> null
                PanelStyle.Retro -> RetroBeigeShadowBorderStroke
                PanelStyle.Material ->
                    BorderStroke(1.dp, halftone?.border ?: MaterialTheme.colorScheme.outlineVariant)
            },
        modifier =
            modifier
                .then(
                    when (panels) {
                        PanelStyle.Retro ->
                            Modifier.shadow(1.dp, shape)
                                .clip(shape)
                                .background(RetroButtonFaceBands)
                                .retroBevel(6.dp)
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
    val isCyber = chrome.backdrop is Backdrop.CyberCircuit
    val isSnowfall = chrome.backdrop is Backdrop.Snowfall
    val isBotanical = chrome.backdrop is Backdrop.Botanical
    val isPlain = chrome.backdrop is Backdrop.Plain
    val isCodeRain = chrome.backdrop is Backdrop.CodeRain
    val halftone = (chrome.backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val selection = chrome.selectedRow.takeIf { selected }
    val selectedHalftone = halftone.takeIf { selected && selection == null }
    val semantic = selection?.semantic ?: AppTheme.colors
    val contentColor =
        when {
            selection != null -> selection.content
            selectedHalftone != null -> selectedHalftone.selectedChipContent
            else -> scheme.onSurface
        }
    val mutedColor =
        when {
            selection != null -> selection.mutedContent
            selectedHalftone != null -> selectedHalftone.selectedChipContent.copy(alpha = 0.78f)
            isBotanical && selected -> GardenTeaOnRoseBlushMuted
            isCodeRain && selected -> Hacking90sOnGreenContainerMuted
            else -> scheme.onSurfaceVariant
        }
    val accentColor =
        when {
            selection != null -> selection.content
            selectedHalftone != null -> selectedHalftone.selectedChipContent
            else -> scheme.primary
        }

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
                    isBotanical ->
                        when {
                            selected -> scheme.primaryContainer
                            finished ->
                                GardenTeaSageWash.copy(alpha = 0.78f)
                                    .compositeOver(scheme.surfaceContainer)
                            else -> scheme.surfaceContainer
                        }
                    isSnowfall ->
                        when {
                            selected -> ChristmasCrimsonContainer
                            finished ->
                                semantic.success
                                    .copy(alpha = 0.10f)
                                    .compositeOver(scheme.surfaceContainer)
                            else -> scheme.surfaceContainer
                        }
                    isCyber ->
                        when {
                            selected -> Color.Transparent
                            finished -> CyberpunkMint.copy(alpha = 0.10f)
                            else -> scheme.surfaceContainer
                        }
                    halftone != null ->
                        when {
                            selected -> halftone.selectedChipBg
                            finished ->
                                semantic.success
                                    .copy(alpha = 0.10f)
                                    .compositeOver(scheme.surfaceContainer)
                            else -> scheme.surfaceContainer
                        }
                    selected -> scheme.primaryContainer.copy(alpha = 0.6f)
                    finished && isPlain ->
                        semantic.success.copy(alpha = 0.08f).compositeOver(scheme.surfaceContainer)
                    finished -> semantic.success.copy(alpha = 0.08f)
                    isCodeRain -> scheme.surfaceContainer
                    isPlain -> scheme.surfaceContainer
                    else -> Color.Transparent
                }
        }
    val border =
        when (panels) {
            is PanelStyle.Inked -> null
            PanelStyle.Retro ->
                when {
                    selection != null -> RetroSelectedRowBorderStroke
                    finished -> RetroCardFinishedBorderStroke
                    else -> RetroCardBorderStroke
                }
            PanelStyle.Material ->
                when {
                    selection != null -> null
                    isBotanical ->
                        when {
                            selected -> BorderStroke(1.25.dp, scheme.secondary.copy(alpha = 0.65f))
                            finished -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.45f))
                            else -> BorderStroke(1.dp, GardenTeaGilt.copy(alpha = 0.65f))
                        }
                    isSnowfall ->
                        when {
                            selected -> BorderStroke(1.25.dp, ChristmasGold.copy(alpha = 0.72f))
                            finished -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.45f))
                            else -> BorderStroke(1.dp, scheme.outlineVariant)
                        }
                    isCyber ->
                        when {
                            selected -> null
                            finished -> BorderStroke(1.dp, CyberpunkMint.copy(alpha = 0.42f))
                            else -> BorderStroke(1.dp, scheme.outlineVariant)
                        }
                    halftone != null ->
                        when {
                            selected -> BorderStroke(1.25.dp, halftone.borderStrong)
                            finished -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.45f))
                            else -> BorderStroke(1.dp, halftone.border)
                        }
                    selected -> BorderStroke(1.dp, scheme.primary.copy(alpha = 0.45f))
                    finished -> BorderStroke(1.dp, semantic.success.copy(alpha = 0.35f))
                    isCodeRain -> BorderStroke(1.dp, scheme.outlineVariant)
                    isPlain ->
                        BorderStroke(
                            1.dp,
                            if (AppTheme.isDark) scheme.outlineVariant
                            else scheme.outlineVariant.copy(alpha = 0.7f),
                        )
                    else -> null
                }
        }
    val tokens =
        when (panels) {
            is PanelStyle.Inked -> {
                val inks = panels.inks
                DrawerTabRowTokens(
                    semantic = semantic,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                    pinnedIconTint = if (selection == null) inks.accent else accentColor,
                    unselectedTitleWeight = FontWeight.SemiBold,
                    summaryFontStyle = TextFontStyle.Italic,
                )
            }
            PanelStyle.Retro ->
                DrawerTabRowTokens(
                    semantic = semantic,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                    pinnedIconTint = accentColor,
                    unselectedTitleWeight = FontWeight.Medium,
                    summaryFontStyle = null,
                )
            PanelStyle.Material ->
                DrawerTabRowTokens(
                    semantic = semantic,
                    contentColor = contentColor,
                    mutedColor = mutedColor,
                    pinnedIconTint = if (isCyber && selected) CyberpunkMagenta else accentColor,
                    unselectedTitleWeight = FontWeight.Medium,
                    summaryFontStyle = null,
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
                        PanelStyle.Retro ->
                            if (isCyber && selected) {
                                Modifier.background(CyberpunkSelectedRowBrush)
                                    .cyberpunkHudFrame(
                                        cut = CyberpunkMaxCut,
                                        accentStart = CyberpunkNeonMagenta,
                                        accentEnd = CyberpunkNeonCyan,
                                        showTicks = false,
                                    )
                            } else if (panels is PanelStyle.Retro && selection != null) {
                                Modifier.retroBevel(
                                    6.dp,
                                    RetroSelectedRowBevelLight,
                                    RetroSelectedRowBevelShade,
                                )
                            } else {
                                Modifier
                            }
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
