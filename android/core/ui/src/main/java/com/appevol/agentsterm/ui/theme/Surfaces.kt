package com.appevol.agentsterm.ui.theme

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle as TextFontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * This container color for something that floats over content: laid on the theme's surface, so a
 * translucent one becomes opaque. Colors that are already solid come back unchanged.
 */
@Composable
@ReadOnlyComposable
internal fun Color.solid(): Color =
    if (alpha == 1f) this else compositeOver(MaterialTheme.colorScheme.surface)

/**
 * Semantic surface container colors that adapt to translucent glass, textured paper, and retro
 * chrome.
 */
@Immutable
data class SurfaceTokens(
    /**
     * Opaque high-emphasis container color for menus, popups, FABs, and overlays floating over
     * content.
     */
    val floatingContainer: Color,
    /** Background color of the navigation drawer and permanent sidebar pane. */
    val sidebarContainer: Color,
    /**
     * Background color of inline chrome bars (summary banner wrapper, composer dock) that yield to
     * rich backdrops.
     */
    val inlineBarContainer: Color,
    /**
     * Opaque elevated fill for popups, autocomplete cards, and dropdown menus that need crisp
     * separation from surrounding docks and fields.
     */
    val popupContainer: Color,
    /** Hairline or inked border paired with [popupContainer]. */
    val popupBorder: BorderStroke,
)

@Composable
@ReadOnlyComposable
internal fun popupSurfaceColor(): Color {
    val chrome = AppTheme.chrome
    val scheme = MaterialTheme.colorScheme
    return when (val panels = chrome.panels) {
        is PanelStyle.Inked -> panels.inks.panel
        PanelStyle.Retro -> Color.White
        PanelStyle.Material ->
            when (val backdrop = chrome.backdrop) {
                is Backdrop.Botanical -> GardenTeaPorcelainLowest
                is Backdrop.Vacation -> VacationAlabasterLowest
                is Backdrop.FeverMuseum -> FeverMuseumSurfaceContainer
                is Backdrop.Paris -> ParisIvoryLowest
                is Backdrop.CyberCircuit -> CyberpunkSurfaceContainer
                is Backdrop.Snowfall -> ChristmasSurfaceContainer
                is Backdrop.CodeRain -> Hacking90sSurfaceContainer
                is Backdrop.HalftoneJellyfish -> backdrop.texture.elevatedSurface
                Backdrop.Plain,
                is Backdrop.Paper,
                is Backdrop.Gearwork -> if (AppTheme.isDark) DarkSurfaceContainer else Color.White
            }
    }
}

@Composable
@ReadOnlyComposable
internal fun popupBorderStroke(): BorderStroke {
    val chrome = AppTheme.chrome
    val scheme = MaterialTheme.colorScheme
    return when (val panels = chrome.panels) {
        // A popup has no dark rim around its brass, so it takes the darker end of the metal.
        is PanelStyle.Inked ->
            if (panels.inks.frame == PanelFrame.BRASS) BrassPopupBorder else inkBorder(panels.inks)
        PanelStyle.Retro -> BorderStroke(1.dp, RetroBeigeShadow)
        PanelStyle.Material ->
            when (val backdrop = chrome.backdrop) {
                is Backdrop.Botanical -> BorderStroke(1.dp, GardenTeaGilt.copy(alpha = 0.72f))
                is Backdrop.Vacation -> BorderStroke(1.dp, VacationGold)
                is Backdrop.FeverMuseum -> BorderStroke(1.dp, FeverMuseumGold)
                is Backdrop.Paris -> BorderStroke(1.dp, ParisZincSlate)
                is Backdrop.CyberCircuit -> BorderStroke(1.dp, CyberpunkQuietCyan)
                is Backdrop.Snowfall -> BorderStroke(1.dp, ChristmasOutline)
                is Backdrop.CodeRain -> BorderStroke(1.dp, Hacking90sOutline)
                is Backdrop.HalftoneJellyfish -> BorderStroke(1.dp, backdrop.texture.borderStrong)
                Backdrop.Plain,
                is Backdrop.Paper,
                is Backdrop.Gearwork ->
                    BorderStroke(
                        1.dp,
                        if (AppTheme.isDark) scheme.outline else scheme.outlineVariant,
                    )
            }
    }
}

@Composable
@ReadOnlyComposable
internal fun currentSurfaceTokens(): SurfaceTokens {
    val chrome = AppTheme.chrome
    val scheme = MaterialTheme.colorScheme
    val sidebar =
        when (val panels = chrome.panels) {
            PanelStyle.Retro -> RetroBeige
            is PanelStyle.Inked -> panels.inks.page
            PanelStyle.Material -> if (isMidnight) scheme.surface else scheme.surfaceContainerLow
        }
    val inlineBar =
        when (chrome.panels) {
            is PanelStyle.Inked -> Color.Transparent
            PanelStyle.Retro -> scheme.surface
            PanelStyle.Material ->
                if (chrome.panesShowBackdrop) Color.Transparent else scheme.surface
        }
    return SurfaceTokens(
        floatingContainer = scheme.surfaceContainerHigh.solid(),
        sidebarContainer = sidebar,
        inlineBarContainer = inlineBar,
        popupContainer = popupSurfaceColor(),
        popupBorder = popupBorderStroke(),
    )
}

/** Paints the screen backdrop inside a sidebar or modal drawer when the theme's panes reveal it. */
@Composable
fun Modifier.sidebarBackdrop(): Modifier {
    val show =
        when (AppTheme.chrome.panels) {
            is PanelStyle.Inked -> true
            PanelStyle.Retro -> false
            PanelStyle.Material -> AppTheme.chrome.panesShowBackdrop
        }
    return if (show) screenBackdrop() else this
}

private val RetroActionButtonShape = RoundedCornerShape(4.dp)
private val RetroSendBrush = Brush.verticalGradient(listOf(Color(0xFF2568DC), Color(0xFF0C47C0)))
private val CyberpunkSendBrush =
    Brush.horizontalGradient(listOf(Color(0xFF007E9E), CyberpunkActionStart))
private val CyberpunkActionButtonShape = CutCornerShape(9.dp)
private val CyberpunkSelectedTabBorder =
    BorderStroke(
        1.5.dp,
        Brush.horizontalGradient(listOf(CyberpunkNeonCyan, CyberpunkNeonMagenta)),
    )

/**
 * Semantic styling tokens for the chat composer dock, input pill, voice buttons, and attach button.
 */
@Immutable
data class ComposerChrome(
    val dockColor: Color,
    val dockTonalElevation: Dp,
    val inputColor: Color,
    val inputBorderColor: Color,
    val inputBorderWidth: Dp,
    val inputAlertBorderWidth: Dp,
    val actionButtonShape: Shape,
    /**
     * Border applied to circular/square composer action controls (send, voice controls, `+`
     * button).
     */
    val actionButtonBorder: BorderStroke?,
    val attachButtonFill: Color,
    /** Optional 2-stop gradient fill for the enabled send button (use white icon tint). */
    val sendButtonBrush: Brush? = null,
) {
    /**
     * Border for the composer input pill, widening and tinting with [alertColor] when [isAlert] is
     * true.
     */
    fun inputBorder(isAlert: Boolean, alertColor: Color): BorderStroke =
        BorderStroke(
            width = if (isAlert) inputAlertBorderWidth else inputBorderWidth,
            color = if (isAlert) alertColor else inputBorderColor,
        )
}

@Composable
@ReadOnlyComposable
internal fun currentComposerChrome(): ComposerChrome {
    val chrome = AppTheme.chrome
    val scheme = MaterialTheme.colorScheme
    val clearDock =
        when (chrome.panels) {
            is PanelStyle.Inked -> true
            PanelStyle.Retro -> false
            PanelStyle.Material -> chrome.panesShowBackdrop
        }
    return when (val panels = chrome.panels) {
        PanelStyle.Retro ->
            ComposerChrome(
                dockColor = scheme.surface,
                dockTonalElevation = 4.dp,
                inputColor = Color.White,
                inputBorderColor = RetroInputBorder,
                inputBorderWidth = 1.dp,
                inputAlertBorderWidth = 1.25.dp,
                actionButtonShape = RetroActionButtonShape,
                actionButtonBorder = BorderStroke(1.dp, RetroButtonBorder),
                attachButtonFill = RetroBeigeLight,
                sendButtonBrush = RetroSendBrush,
            )
        is PanelStyle.Inked ->
            ComposerChrome(
                dockColor = Color.Transparent,
                dockTonalElevation = 0.dp,
                inputColor = panels.inks.panel,
                inputBorderColor = panels.inks.outline,
                inputBorderWidth = ComicInkWidth,
                inputAlertBorderWidth = ComicInkWidth,
                actionButtonShape = CircleShape,
                actionButtonBorder = inkBorder(panels.inks, 1.5.dp),
                attachButtonFill = panels.inks.action,
            )
        PanelStyle.Material -> {
            val backdrop = chrome.backdrop
            val isCyber = backdrop is Backdrop.CyberCircuit
            val isBotanical = backdrop is Backdrop.Botanical
            val isVacation = backdrop is Backdrop.Vacation
            val isFeverMuseum = backdrop is Backdrop.FeverMuseum
            val isParis = backdrop is Backdrop.Paris
            val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
            ComposerChrome(
                dockColor =
                    when {
                        clearDock -> Color.Transparent
                        isDaylight -> scheme.surfaceContainerLowest
                        else -> scheme.surface
                    },
                dockTonalElevation = if (clearDock || chrome.isPlain) 0.dp else 4.dp,
                inputColor =
                    when {
                        isCyber -> CyberpunkSurfaceContainer
                        isBotanical -> GardenTeaPorcelainLowest
                        isVacation -> VacationAlabasterLowest
                        isFeverMuseum -> FeverMuseumSurfaceContainer
                        isParis -> ParisIvoryLowest
                        halftone != null -> halftone.elevatedSurface
                        isDaylight -> scheme.surface
                        else -> scheme.surfaceContainerHigh
                    },
                inputBorderColor =
                    when {
                        isCyber -> CyberpunkQuietCyan
                        isBotanical -> GardenTeaGilt
                        isVacation -> VacationGold
                        isFeverMuseum -> FeverMuseumGold
                        isParis -> ParisBrass
                        halftone != null -> halftone.borderStrong
                        else -> scheme.outlineVariant
                    },
                inputBorderWidth =
                    when {
                        isCyber || isBotanical || isVacation || isFeverMuseum || isParis -> 1.25.dp
                        halftone != null -> 1.25.dp
                        else -> 1.dp
                    },
                inputAlertBorderWidth = 1.5.dp,
                actionButtonShape = if (isCyber) CyberpunkActionButtonShape else CircleShape,
                actionButtonBorder =
                    when {
                        isCyber -> BorderStroke(1.dp, CyberpunkOutline)
                        isBotanical -> BorderStroke(1.dp, GardenTeaGilt)
                        isVacation -> BorderStroke(1.dp, VacationGoldHairline)
                        isFeverMuseum -> BorderStroke(1.dp, FeverMuseumGold)
                        isParis -> BorderStroke(1.dp, ParisBrassHairline)
                        halftone != null -> BorderStroke(1.dp, halftone.borderStrong)
                        else -> null
                    },
                attachButtonFill =
                    when {
                        isBotanical -> GardenTeaRoseBlush
                        isVacation -> VacationTerracottaBlush
                        isFeverMuseum -> FeverMuseumSurfaceContainerHigh
                        isParis -> ParisRoseBlush
                        else -> scheme.surfaceContainerHighest
                    },
                sendButtonBrush =
                    when {
                        isCyber -> CyberpunkSendBrush
                        isMidnight -> MidnightActionBrush
                        isFeverMuseum ->
                            Brush.verticalGradient(
                                listOf(FeverMuseumCrimson, FeverMuseumCrimsonDeep),
                            )
                        isParis ->
                            Brush.verticalGradient(
                                listOf(ParisEnamelTop, ParisEnamelBottom),
                            )
                        else -> null
                    },
            )
        }
    }
}

/** Semantic styling tokens for the chat feed's message bubble and its inline cards. */
@Immutable
data class ChatChrome(
    /** Outline of the user's message bubble, or null where the theme leaves it borderless. */
    val userBubbleBorder: BorderStroke? = null,
    /**
     * Outline that replaces the tinted hairline of an inline card (reasoning, tool runs, the
     * queued-message tray, a setup callout), or null to keep each card's own hairline.
     */
    val inlineCardBorder: BorderStroke? = null,
)

private val PlainChatChrome = ChatChrome()

// A speech balloon and its caption boxes are inked like every other panel on the page.
private val ComicChatChrome =
    ChatChrome(
        userBubbleBorder = BorderStroke(1.5.dp, ComicInk),
        inlineCardBorder = BorderStroke(1.5.dp, ComicInk),
    )

private val BrassPopupBorder =
    BorderStroke(ComicInkWidth, Brush.linearGradient(listOf(SteamBrass, SteamBrassDeep)))

// The same cards in a workshop: a line of dark brass, too fine for a whole frame.
private val SteampunkChatChrome =
    ChatChrome(
        userBubbleBorder = BorderStroke(1.5.dp, SteamBrassDeep),
        inlineCardBorder = BorderStroke(1.5.dp, SteamBrassDeep),
    )

// The steel-blue edge of a selected item, as on the retro look's selection rectangles.
private val RetroChatChrome = ChatChrome(userBubbleBorder = BorderStroke(1.dp, RetroSelectionEdge))

// A fine rosebud rim, like the painted edge of a china saucer.
private val GardenTeaChatChrome =
    ChatChrome(userBubbleBorder = BorderStroke(1.dp, GardenTeaRosebud.copy(alpha = 0.75f)))

// Crisp olive-gold hairlines on warm alabaster chat bubbles and inline cards.
private val VacationChatChrome =
    ChatChrome(
        userBubbleBorder = BorderStroke(1.dp, VacationGoldHairline),
        inlineCardBorder = BorderStroke(1.dp, VacationGoldHairline),
    )

// Tarnished antique-gold hairlines on dark espresso-walnut chat bubbles and inline cards.
private val FeverMuseumChatChrome =
    ChatChrome(
        userBubbleBorder = BorderStroke(1.dp, FeverMuseumGoldDeep),
        inlineCardBorder = BorderStroke(1.dp, FeverMuseumGoldHairline),
    )

// Refined Parisian zinc-slate and brass hairlines on limestone-ivory chat bubbles and inline cards.
private val ParisChatChrome =
    ChatChrome(
        userBubbleBorder = BorderStroke(1.dp, ParisZincSlateSoft),
        inlineCardBorder = BorderStroke(1.dp, ParisBrassHairline),
    )

@Composable
@ReadOnlyComposable
internal fun currentChatChrome(): ChatChrome {
    val chrome = AppTheme.chrome
    return when (val panels = chrome.panels) {
        PanelStyle.Retro -> RetroChatChrome
        is PanelStyle.Inked ->
            if (panels.inks.frame == PanelFrame.INK) ComicChatChrome else SteampunkChatChrome
        PanelStyle.Material ->
            when (chrome.backdrop) {
                is Backdrop.Botanical -> GardenTeaChatChrome
                is Backdrop.Vacation -> VacationChatChrome
                is Backdrop.FeverMuseum -> FeverMuseumChatChrome
                is Backdrop.Paris -> ParisChatChrome
                else -> PlainChatChrome
            }
    }
}

private val RetroTabIndicatorShape = RoundedCornerShape(bottomStart = 1.dp, bottomEnd = 1.dp)
private val DefaultTabIndicatorShape = RoundedCornerShape(bottomStart = 2.dp, bottomEnd = 2.dp)
private val RetroTabBorderStroke = BorderStroke(1.dp, RetroTabBorder)
private val ComicTabBorderStroke = BorderStroke(1.5.dp, ComicInk)
private val ComicSelectedTabBorderStroke = BorderStroke(ComicInkWidth, ComicInk)
private val BrassTabBorderStroke = BorderStroke(1.5.dp, SteamBrassDeep)
private val BrassSelectedTabBorderStroke = BorderStroke(ComicInkWidth, SteamBrassDeep)

/** Semantic styling tokens for the horizontal quick-tab strip docked below workspace content. */
@Immutable
data class QuickTabStripChrome(
    val background: Color,
    val baselineColor: Color,
    val unselectedTabBorder: BorderStroke,
    val indicatorShape: Shape,
    /** Fill color for the selected tab's top indicator cap. */
    val indicatorColor: Color,
    /** Optional 1dp outer edge drawn above [indicatorColor] (used by Retro's orange Luna cap). */
    val indicatorEdgeColor: Color? = null,
    /** Outline of the selected tab, or null for the default outline in the primary color. */
    val selectedTabBorder: BorderStroke? = null,
)

@Composable
@ReadOnlyComposable
internal fun currentQuickTabStripChrome(): QuickTabStripChrome {
    val chrome = AppTheme.chrome
    val scheme = MaterialTheme.colorScheme
    return when (val panels = chrome.panels) {
        PanelStyle.Retro ->
            QuickTabStripChrome(
                background = scheme.surfaceContainerHigh,
                baselineColor = RetroTabPageBorder,
                unselectedTabBorder = RetroTabBorderStroke,
                indicatorShape = RetroTabIndicatorShape,
                indicatorColor = RetroTabCap,
                indicatorEdgeColor = RetroTabCapEdge,
            )
        is PanelStyle.Inked -> {
            // Tabs are small panels: inked ones on the printed page, brass-edged in the workshop.
            val printed = panels.inks.frame == PanelFrame.INK
            QuickTabStripChrome(
                background = Color.Transparent,
                baselineColor = if (printed) panels.inks.ink else panels.inks.outline,
                unselectedTabBorder = if (printed) ComicTabBorderStroke else BrassTabBorderStroke,
                indicatorShape = DefaultTabIndicatorShape,
                indicatorColor = scheme.primary,
                selectedTabBorder =
                    if (printed) ComicSelectedTabBorderStroke else BrassSelectedTabBorderStroke,
            )
        }
        PanelStyle.Material ->
            QuickTabStripChrome(
                background = if (chrome.panesShowBackdrop) Color.Transparent else scheme.surface,
                baselineColor =
                    when (val backdrop = chrome.backdrop) {
                        is Backdrop.Snowfall -> ChristmasOutlineVariant
                        is Backdrop.Botanical -> GardenTeaGilt.copy(alpha = 0.55f)
                        is Backdrop.Vacation -> VacationGold.copy(alpha = 0.55f)
                        is Backdrop.FeverMuseum -> FeverMuseumGoldDeep.copy(alpha = 0.65f)
                        is Backdrop.Paris -> ParisBrass.copy(alpha = 0.55f)
                        is Backdrop.HalftoneJellyfish -> backdrop.texture.borderStrong
                        else -> scheme.outlineVariant
                    },
                unselectedTabBorder =
                    BorderStroke(
                        1.dp,
                        when (chrome.backdrop) {
                            is Backdrop.Vacation -> VacationGoldHairline
                            is Backdrop.FeverMuseum -> FeverMuseumGoldHairline
                            is Backdrop.Paris -> ParisZincSlateSoft
                            else -> scheme.outlineVariant.copy(alpha = 0.65f)
                        },
                    ),
                indicatorShape = DefaultTabIndicatorShape,
                indicatorColor =
                    when (chrome.backdrop) {
                        is Backdrop.Vacation -> VacationTerracotta
                        is Backdrop.FeverMuseum -> FeverMuseumCrimson
                        is Backdrop.Paris -> ParisRouge
                        else -> scheme.primary
                    },
                selectedTabBorder =
                    when (chrome.backdrop) {
                        is Backdrop.CyberCircuit -> CyberpunkSelectedTabBorder
                        is Backdrop.Vacation -> BorderStroke(1.25.dp, VacationTerracotta)
                        is Backdrop.FeverMuseum -> BorderStroke(1.25.dp, FeverMuseumGold)
                        is Backdrop.Paris -> BorderStroke(1.25.dp, ParisRouge)
                        else -> null
                    },
            )
    }
}

/** Visual role of a compact uppercase or section caption heading. */
enum class SectionCaptionRole {
    /** Eyebrow label inside a summary or callout card (e.g. "TASK SUMMARY"). */
    CARD_EYEBROW,

    /** Section heading above a list in a drawer or sidebar (e.g. "PERSISTENT TABS"). */
    LIST_SECTION,
}

/**
 * Resolved [TextStyle] (including color, family, weight, and slant) for a themed section caption.
 */
@Composable
@ReadOnlyComposable
fun sectionCaptionStyle(role: SectionCaptionRole): TextStyle {
    val panels = AppTheme.chrome.panels
    val isBotanical = AppTheme.chrome.backdrop is Backdrop.Botanical
    val isVacation = AppTheme.chrome.backdrop is Backdrop.Vacation
    val isFeverMuseum = AppTheme.chrome.backdrop is Backdrop.FeverMuseum
    val isParis = AppTheme.chrome.backdrop is Backdrop.Paris
    val type = MaterialTheme.typography
    val scheme = MaterialTheme.colorScheme
    return when (role) {
        SectionCaptionRole.CARD_EYEBROW ->
            when {
                panels is PanelStyle.Inked ->
                    type.labelSmall.copy(
                        fontWeight = FontWeight.Bold,
                        fontStyle = TextFontStyle.Italic,
                        color = panels.inks.ink,
                    )
                isVacation ->
                    type.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = VacationTerracottaText,
                    )
                isParis ->
                    type.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = ParisRougeText,
                    )
                isFeverMuseum ->
                    type.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = FeverMuseumGoldLight,
                    )
                isBotanical ->
                    type.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.primary,
                    )
                else ->
                    type.labelSmall.copy(
                        fontFamily = MonoFontFamily,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.primary,
                    )
            }
        SectionCaptionRole.LIST_SECTION ->
            when {
                panels is PanelStyle.Inked ->
                    type.labelMedium.copy(
                        fontWeight = FontWeight.Bold,
                        fontStyle = TextFontStyle.Italic,
                        color = panels.inks.ink,
                    )
                isFeverMuseum ->
                    type.labelSmall.copy(
                        fontWeight = FontWeight.SemiBold,
                        color = FeverMuseumPlaqueText,
                    )
                panels is PanelStyle.Retro || isBotanical || isVacation ->
                    type.labelSmall.copy(color = scheme.onSurfaceVariant)
                else ->
                    type.labelSmall.copy(
                        fontFamily = MonoFontFamily,
                        color = scheme.onSurfaceVariant,
                    )
            }
    }
}

/**
 * The active theme's ornamental frame for a featured callout card with [cornerRadius] corners,
 * drawn over the card's own hairline. Themes without one leave the card as it is.
 */
@Composable
fun Modifier.themedCalloutFrame(cornerRadius: Dp): Modifier =
    when (AppTheme.chrome.backdrop) {
        is Backdrop.Botanical -> porcelainFrame(cornerRadius)
        is Backdrop.Vacation -> vacationFrame(notchRadius = 8.dp)
        is Backdrop.FeverMuseum -> feverMuseumFrame(notchRadius = 8.dp)
        is Backdrop.Paris -> parisFrame(notchRadius = 8.dp)
        is Backdrop.Snowfall -> frostedPineFrame(cornerRadius, snowCap = true)
        is Backdrop.CyberCircuit -> cyberpunkQuietFrame()
        is Backdrop.Gearwork -> rivetedFrame(themedCorner(cornerRadius))
        is Backdrop.Paper -> border(ComicInkWidth, ComicInk, themedCorner(cornerRadius))
        else -> this
    }

/** Framed card container for collapsible workspace summaries (e.g. active task summary). */
@Composable
fun ThemedSummaryCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    content: @Composable () -> Unit,
) {
    val panels = AppTheme.chrome.panels
    val backdrop = AppTheme.chrome.backdrop
    val isBotanical = backdrop is Backdrop.Botanical
    val isVacation = backdrop is Backdrop.Vacation
    val isFeverMuseum = backdrop is Backdrop.FeverMuseum
    val isParis = backdrop is Backdrop.Paris
    val isSnowfall = backdrop is Backdrop.Snowfall
    val isCyber = backdrop is Backdrop.CyberCircuit
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val shape =
        when {
            isVacation -> VacationNotchedShape(8.dp)
            isFeverMuseum -> FeverMuseumNotchedShape(8.dp)
            isParis -> ParisNotchedShape(8.dp)
            else -> themedCorner(14.dp)
        }
    val surfaceColor = MaterialTheme.colorScheme.surfaceContainer
    val border =
        when {
            panels is PanelStyle.Inked -> inkBorder(panels.inks)
            isBotanical ||
                isVacation ||
                isFeverMuseum ||
                isParis ||
                isSnowfall ||
                isCyber ||
                halftone != null -> null
            else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        }
    val cardModifier =
        modifier.then(
            when {
                panels is PanelStyle.Inked ->
                    Modifier.brassOuterRim(panels.inks, shape)
                        .clip(shape)
                        .background(surfaceColor)
                        .panelEdges(panels.inks, panels.inks.actionDeep.copy(alpha = 0.4f))
                isBotanical -> Modifier.porcelainFrame(14.dp)
                isVacation -> Modifier.vacationFrame(notchRadius = 8.dp)
                isFeverMuseum -> Modifier.feverMuseumFrame(notchRadius = 8.dp)
                isParis -> Modifier.parisFrame(notchRadius = 8.dp)
                isSnowfall -> Modifier.frostedPineFrame(14.dp)
                isCyber -> Modifier.cyberpunkQuietFrame()
                halftone != null -> Modifier.halftoneCardFrame(themedCornerRadius(14.dp), halftone)
                else -> Modifier.daylightLift(shape)
            },
        )
    if (onClick != null) {
        Surface(
            onClick = onClick,
            shape = shape,
            color = surfaceColor,
            border = border,
            modifier =
                cardModifier.then(
                    if (onClickLabel != null) {
                        Modifier.semantics { onClick(label = onClickLabel, action = null) }
                    } else {
                        Modifier
                    },
                ),
            content = content,
        )
    } else {
        Surface(
            shape = shape,
            color = surfaceColor,
            border = border,
            modifier = cardModifier,
            content = content,
        )
    }
}

/**
 * Atmospheric hero banner card for onboarding/connect screens. Dispatches across [PanelStyle] and
 * [Backdrop] so each theme renders its own scene (photo, live code rain, retro hill,
 * comic/steampunk sky + mascot).
 */
@Composable
fun ThemedHeroCard(
    title: String,
    subtitle: String,
    badgeLabel: String,
    badgeIcon: ImageVector,
    bannerText: String,
    @DrawableRes backdropImageRes: Int,
    modifier: Modifier = Modifier,
) {
    val panels = AppTheme.chrome.panels
    val backdrop = AppTheme.chrome.backdrop
    val isBotanical = backdrop is Backdrop.Botanical
    val isVacation = backdrop is Backdrop.Vacation
    val isFeverMuseum = backdrop is Backdrop.FeverMuseum
    val isParis = backdrop is Backdrop.Paris
    val isSnowfall = backdrop is Backdrop.Snowfall
    val isCyber = backdrop is Backdrop.CyberCircuit
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val heroShape =
        when {
            isVacation -> VacationNotchedShape(8.dp)
            isFeverMuseum -> FeverMuseumNotchedShape(8.dp)
            isParis -> ParisNotchedShape(8.dp)
            else -> themedCorner(22.dp)
        }
    Surface(
        shape = heroShape,
        color =
            when {
                isBotanical -> GardenTeaPorcelain
                isVacation -> VacationAlabaster
                isFeverMuseum -> FeverMuseumSurfaceContainer
                isParis -> ParisIvory
                isCyber -> CyberpunkObsidian
                halftone != null -> halftone.heroBackground
                isDaylight -> DaylightHeroGround
                backdrop is Backdrop.CodeRain -> Hacking90sBackground
                else -> DarkBackground
            },
        border =
            when {
                panels is PanelStyle.Inked -> inkBorder(panels.inks)
                isBotanical ||
                    isVacation ||
                    isFeverMuseum ||
                    isParis ||
                    isSnowfall ||
                    isCyber ||
                    halftone != null -> null
                isDaylight -> BorderStroke(1.dp, DaylightHeaderEdge)
                else -> BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
            },
        modifier =
            modifier.then(
                when {
                    panels is PanelStyle.Inked -> Modifier.brassOuterRim(panels.inks, heroShape)
                    isBotanical -> Modifier.porcelainFrame(22.dp)
                    isVacation -> Modifier.vacationFrame(notchRadius = 8.dp)
                    isFeverMuseum -> Modifier.feverMuseumFrame(notchRadius = 8.dp)
                    isParis -> Modifier.parisFrame(notchRadius = 8.dp)
                    isSnowfall -> Modifier.gildedSnowFrame(22.dp)
                    isCyber -> Modifier.cyberpunkHudFrame(cut = CyberpunkMaxCut)
                    halftone != null ->
                        Modifier.halftoneCardFrame(
                            cornerRadius = themedCornerRadius(22.dp),
                            texture = halftone,
                            strong = true,
                        )
                    else -> Modifier.daylightLift(heroShape)
                },
            ),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            when (panels) {
                is PanelStyle.Inked -> {
                    Box(modifier = Modifier.fillMaxSize().heroSky(panels.inks))
                    MascotRobot(
                        inks = panels.inks,
                        modifier =
                            Modifier.align(Alignment.BottomEnd)
                                .padding(end = 6.dp, bottom = 4.dp)
                                .height(132.dp)
                                .testTag("connect_hero_robot"),
                    )
                }
                PanelStyle.Retro -> RetroHillBackdrop(modifier = Modifier.fillMaxSize())
                PanelStyle.Material -> {
                    when (backdrop) {
                        is Backdrop.CodeRain ->
                            CodeRain(
                                color = backdrop.color,
                                headColor = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_rain"),
                            )
                        is Backdrop.Snowfall ->
                            ChristmasHeroScene(
                                texture = backdrop.texture,
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_snow"),
                            )
                        is Backdrop.Botanical ->
                            GardenTeaHeroScene(
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_garden"),
                            )
                        is Backdrop.Vacation ->
                            VacationHeroScene(
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_vacation"),
                            )
                        is Backdrop.FeverMuseum ->
                            FeverMuseumHeroScene(
                                modifier =
                                    Modifier.fillMaxSize().testTag("connect_hero_fever_museum"),
                            )
                        is Backdrop.Paris ->
                            ParisHeroScene(
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_paris"),
                            )
                        is Backdrop.CyberCircuit ->
                            CyberpunkHeroScene(
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_cyber"),
                            )
                        is Backdrop.HalftoneJellyfish ->
                            HalftoneJellyfishHeroScene(
                                texture = backdrop.texture,
                                modifier = Modifier.fillMaxSize().testTag("connect_hero_jellyfish"),
                            )
                        Backdrop.Plain,
                        is Backdrop.Paper,
                        is Backdrop.Gearwork ->
                            if (isDaylight) {
                                DaylightHeroScene(
                                    modifier =
                                        Modifier.fillMaxSize().testTag("connect_hero_daylight"),
                                )
                            } else {
                                Image(
                                    painter = painterResource(id = backdropImageRes),
                                    contentDescription = title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                    }
                    // The code rain keeps clear of the copy, and the cyberpunk city fades out
                    // behind
                    // it, by themselves.
                    val fadesItself =
                        backdrop is Backdrop.CodeRain ||
                            isCyber ||
                            isBotanical ||
                            isVacation ||
                            isFeverMuseum ||
                            isParis ||
                            isDaylight
                    if (!fadesItself) {
                        val scrimBase =
                            when {
                                isSnowfall -> ChristmasNight
                                halftone != null -> halftone.heroBackground
                                else -> DarkBackground
                            }
                        val scrimStartAlpha =
                            when {
                                isSnowfall -> 0.88f
                                halftone != null -> 0.92f
                                else -> 0.92f
                            }
                        val scrimMidAlpha =
                            when {
                                isSnowfall -> 0.50f
                                halftone != null -> 0.22f
                                else -> 0.65f
                            }
                        Box(
                            modifier =
                                Modifier.fillMaxSize()
                                    .background(
                                        Brush.horizontalGradient(
                                            colors =
                                                listOf(
                                                    scrimBase.copy(alpha = scrimStartAlpha),
                                                    scrimBase.copy(alpha = scrimMidAlpha),
                                                    Color.Transparent,
                                                ),
                                        ),
                                    ),
                        )
                    }
                }
            }
            Column(
                modifier = Modifier.fillMaxSize().padding(20.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                when (panels) {
                    is PanelStyle.Inked -> HeroBanner(text = bannerText, inks = panels.inks)
                    PanelStyle.Material,
                    PanelStyle.Retro -> {
                        val isCodeRain = backdrop is Backdrop.CodeRain
                        val isRetro = panels is PanelStyle.Retro
                        val badgeContainer =
                            when {
                                isRetro -> RetroNavy.copy(alpha = 0.80f)
                                isBotanical -> GardenTeaHeroBadgeBg
                                isVacation -> VacationHeroBadgeBg
                                isFeverMuseum -> FeverMuseumHeroBadgeBg
                                isParis -> ParisHeroBadgeBg
                                isSnowfall -> ChristmasGold.copy(alpha = 0.22f)
                                isCyber -> CyberpunkHeroBadgeBg
                                isCodeRain -> Hacking90sGreenContainer
                                halftone != null -> halftone.heroBadgeBg
                                isDaylight -> Color.White.copy(alpha = 0.88f)
                                else -> AgentsTermBlue.copy(alpha = 0.22f)
                            }
                        val badgeBorder =
                            when {
                                isRetro -> Color.White.copy(alpha = 0.50f)
                                isBotanical -> GardenTeaGilt.copy(alpha = 0.7f)
                                isVacation -> VacationGold
                                isFeverMuseum -> FeverMuseumGold
                                isParis -> ParisBrass
                                isSnowfall -> ChristmasGold.copy(alpha = 0.45f)
                                isCyber -> CyberpunkHeroBadgeBorder.copy(alpha = 0.75f)
                                isCodeRain -> Hacking90sOutline
                                halftone != null -> halftone.borderStrong
                                isDaylight -> DaylightHeaderEdge
                                else -> AgentsTermBlue.copy(alpha = 0.45f)
                            }
                        val iconTint =
                            when {
                                isRetro -> RetroTitleSuccess
                                isBotanical -> GardenTeaGiltLight
                                isVacation -> VacationGoldLight
                                isFeverMuseum -> FeverMuseumGoldLight
                                isParis -> ParisBrassLight
                                isSnowfall -> ChristmasGold
                                isCyber -> CyberpunkMint
                                isCodeRain -> Hacking90sGreen
                                halftone != null -> halftone.heroBadgeText
                                isDaylight -> LightSuccess
                                else -> AgentsTermEmerald
                            }
                        val badgeText =
                            when {
                                isRetro -> Color.White
                                isBotanical -> GardenTeaHeroBadgeText
                                isVacation -> VacationHeroBadgeText
                                isFeverMuseum -> FeverMuseumHeroBadgeText
                                isParis -> ParisHeroBadgeText
                                isSnowfall -> ChristmasSnow
                                isCyber -> CyberpunkInk
                                isCodeRain -> Hacking90sPhosphor
                                halftone != null -> halftone.heroBadgeText
                                isDaylight -> LightOnPrimaryContainer
                                else -> DarkOnSurface
                            }
                        Surface(
                            shape = themedCorner(10.dp),
                            color = badgeContainer,
                            border = BorderStroke(1.dp, badgeBorder),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = badgeIcon,
                                    contentDescription = null,
                                    tint = iconTint,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = badgeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = MonoFontFamily,
                                    color = badgeText,
                                )
                            }
                        }
                    }
                }
                val heroTitleColor =
                    when {
                        panels is PanelStyle.Inked -> panels.inks.ink
                        isBotanical -> GardenTeaInk
                        isVacation -> VacationInk
                        isFeverMuseum -> FeverMuseumParchment
                        isParis -> ParisEnamelBottom
                        isCyber -> CyberpunkInk
                        halftone != null -> halftone.heroTitle
                        isDaylight -> LightOnSurface
                        panels is PanelStyle.Retro -> Color.White
                        backdrop is Backdrop.CodeRain -> Hacking90sPhosphor
                        else -> DarkOnSurface
                    }
                val heroSubtitleColor =
                    when {
                        halftone != null -> halftone.heroSubtitle
                        isDaylight -> LightOnSurfaceVariant
                        panels is PanelStyle.Retro -> RetroOnTitleBarMuted
                        // The hand lettering is thin, so it needs the full ink on a picture.
                        panels is PanelStyle.Inked -> heroTitleColor
                        else -> heroTitleColor.copy(alpha = 0.8f)
                    }
                val heroTextShadow = RetroHeroTextShadow.takeIf { panels is PanelStyle.Retro }
                Column(
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier =
                        when {
                            panels is PanelStyle.Inked -> Modifier.fillMaxWidth(0.62f)
                            // Wide enough for the title to stay on one line beside the rose arch.
                            isBotanical -> Modifier.fillMaxWidth(0.7f)
                            isVacation -> Modifier.fillMaxWidth(0.68f)
                            isFeverMuseum -> Modifier.fillMaxWidth(0.68f)
                            isParis -> Modifier.fillMaxWidth(0.68f)
                            halftone != null -> Modifier.fillMaxWidth(0.65f)
                            panels is PanelStyle.Material && (isSnowfall || isCyber) ->
                                Modifier.fillMaxWidth(0.68f)
                            // The title's width, which leaves the right side to the rain.
                            backdrop is Backdrop.CodeRain -> Modifier.fillMaxWidth(0.72f)
                            else -> Modifier
                        },
                ) {
                    Text(
                        text = title,
                        style =
                            MaterialTheme.typography.headlineSmall.copy(shadow = heroTextShadow),
                        fontWeight = FontWeight.Bold,
                        color = heroTitleColor,
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall.copy(shadow = heroTextShadow),
                        color = heroSubtitleColor,
                    )
                }
            }
        }
    }
}
