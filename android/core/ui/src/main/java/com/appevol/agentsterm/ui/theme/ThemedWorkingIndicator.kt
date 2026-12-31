package com.appevol.agentsterm.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

/**
 * Theme-appropriate busy indicator driven by [phase] in `0f..1f`. Every theme draws its own
 * signature motif and reads [phase] exclusively during draw so animation frames never trigger
 * recomposition.
 */
@Composable
fun ThemedWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
    color: Color = AppTheme.colors.info,
) {
    val chrome = AppTheme.chrome
    when (val panels = chrome.panels) {
        PanelStyle.Retro -> RetroMarquee(phase = phase, modifier = modifier)
        is PanelStyle.Inked ->
            when (panels.inks.frame) {
                PanelFrame.INK ->
                    ComicWorkingIndicator(phase = phase, inks = panels.inks, modifier = modifier)
                PanelFrame.BRASS ->
                    SteampunkWorkingIndicator(
                        phase = phase,
                        inks = panels.inks,
                        modifier = modifier,
                    )
            }
        PanelStyle.Material ->
            when (val backdrop = chrome.backdrop) {
                Backdrop.Plain ->
                    if (AppTheme.isDark) {
                        MidnightWorkingIndicator(phase = phase, color = color, modifier = modifier)
                    } else {
                        DaylightWorkingIndicator(phase = phase, color = color, modifier = modifier)
                    }
                is Backdrop.CodeRain ->
                    Hacking90sWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.CyberCircuit ->
                    CyberpunkWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.Snowfall ->
                    ChristmasWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.Botanical ->
                    GardenTeaWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.Vacation -> VacationWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.FeverMuseum ->
                    FeverMuseumWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.Paris -> ParisWorkingIndicator(phase = phase, modifier = modifier)
                is Backdrop.HalftoneJellyfish ->
                    HalftoneJellyfishWorkingIndicator(
                        phase = phase,
                        texture = backdrop.texture,
                        modifier = modifier,
                    )
                is Backdrop.Paper,
                is Backdrop.Gearwork ->
                    DaylightWorkingIndicator(phase = phase, color = color, modifier = modifier)
            }
    }
}
