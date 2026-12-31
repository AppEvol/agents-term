package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * The app's controls, drawn the way the current theme wants them. Each one takes the same
 * arguments as the Material component it stands in for, so screens are written once: use these
 * instead of `Button`, `Switch` and friends, and a theme with its own `PanelStyle` restyles them.
 */

private const val GLOW_RINGS = 4
private const val GLOW_ALPHA = 0.22f
internal const val DEFAULT_ERROR_LABEL = "Invalid input"
private val CyberErrorFieldContainer = Color(0xFF1D0D1D)
private val CodeRainErrorFieldContainer = Color(0xFF1C0C0C)
private val ChristmasErrorFieldContainer = Color(0xFF261114)
private val ComicButtonShape = RoundedCornerShape(10.dp)

/**
 * A filled button. Set [isDefault] on the one a screen expects you to press, as old desktop dialogs
 * do.
 */
@Composable
fun ThemedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isDefault: Boolean = true,
    shape: Shape = ButtonDefaults.shape,
    colors: ButtonColors = ButtonDefaults.buttonColors(),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    when (val panels = AppTheme.chrome.panels) {
        PanelStyle.Retro ->
            RetroPushButton(onClick, modifier, enabled, isDefault, 40.dp, contentPadding, content)
        is PanelStyle.Inked ->
            ComicButton(
                onClick = onClick,
                modifier = modifier,
                enabled = enabled,
                inks = panels.inks,
                fill = if (isDefault) panels.inks.action else panels.inks.panel,
                minHeight = 40.dp,
                contentPadding = contentPadding,
                content = content,
            )
        PanelStyle.Material ->
            MaterialThemedButton(
                onClick = onClick,
                modifier = modifier,
                enabled = enabled,
                isDefault = isDefault,
                shape = shape,
                colors = colors,
                contentPadding = contentPadding,
                content = content,
            )
    }
}

@Composable
private fun MaterialThemedButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    isDefault: Boolean,
    shape: Shape,
    colors: ButtonColors,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    val backdrop = AppTheme.chrome.backdrop
    val isCyber = backdrop is Backdrop.CyberCircuit
    val isCodeRain = backdrop is Backdrop.CodeRain
    val isSnowfall = backdrop is Backdrop.Snowfall
    val isBotanical = backdrop is Backdrop.Botanical
    val isVacation = backdrop is Backdrop.Vacation
    val isFeverMuseum = backdrop is Backdrop.FeverMuseum
    val isPlain = backdrop is Backdrop.Plain
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val effectiveShape =
        when {
            isCyber && shape == ButtonDefaults.shape -> CutCornerShape(8.dp)
            isCodeRain && shape == ButtonDefaults.shape -> themedCorner(6.dp)
            halftone != null && shape == ButtonDefaults.shape -> themedCorner(8.dp)
            else -> shape
        }
    val brushed =
        when (val action = AppTheme.chrome.primaryAction) {
            is PrimaryActionStyle.Solid,
            is PrimaryActionStyle.Glowing -> null
            is PrimaryActionStyle.Brushed -> action.takeIf { enabled && isDefault }
        }
    // A button with colors of its own keeps them.
    val usesDefaultColors = colors == ButtonDefaults.buttonColors()
    if (brushed != null && usesDefaultColors) {
        BrushButton(onClick, modifier, brushed, effectiveShape, 40.dp, contentPadding, content)
        return
    }
    val effectiveColors =
        when {
            !usesDefaultColors -> colors
            isCyber && !isDefault ->
                ButtonDefaults.buttonColors(
                    containerColor = CyberpunkPrimaryContainer,
                    contentColor = CyberpunkInk,
                    disabledContainerColor = CyberpunkSurfaceContainer,
                    disabledContentColor = CyberpunkInkFaint,
                )
            isSnowfall && !isDefault ->
                ButtonDefaults.buttonColors(
                    containerColor = ChristmasPineContainer,
                    contentColor = ChristmasOnPineContainer,
                    disabledContainerColor = ChristmasSurfaceLow,
                    disabledContentColor = ChristmasSnowFaint,
                )
            isSnowfall ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = ChristmasSurfaceLow,
                    disabledContentColor = ChristmasSnowFaint,
                )
            isCodeRain ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = Hacking90sSurfaceContainerHigh,
                    disabledContentColor = Hacking90sPhosphorDim,
                )
            isCyber ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = CyberpunkSurfaceContainer,
                    disabledContentColor = CyberpunkInkFaint,
                )
            halftone != null && !isDefault ->
                ButtonDefaults.buttonColors(
                    containerColor = halftone.selectedChipBg,
                    contentColor = halftone.selectedChipContent,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    disabledContentColor = halftoneDisabledInk(),
                )
            halftone != null ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    disabledContentColor = halftoneDisabledInk(),
                )
            isBotanical ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = GardenTeaBiscuit,
                    disabledContentColor = GardenTeaInkFaint,
                )
            isVacation && !isDefault ->
                ButtonDefaults.buttonColors(
                    containerColor = VacationEmerald,
                    contentColor = VacationAlabasterLowest,
                    disabledContainerColor = VacationSandDeep,
                    disabledContentColor = VacationInkFaint,
                )
            isVacation ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = VacationSandDeep,
                    disabledContentColor = VacationInkFaint,
                )
            isFeverMuseum && !isDefault ->
                ButtonDefaults.buttonColors(
                    containerColor = FeverMuseumCrimsonContainer,
                    contentColor = FeverMuseumParchment,
                    disabledContainerColor = FeverMuseumSurfaceContainer,
                    disabledContentColor = FeverMuseumParchmentFaint,
                )
            isFeverMuseum ->
                ButtonDefaults.buttonColors(
                    disabledContainerColor = FeverMuseumSurfaceContainer,
                    disabledContentColor = FeverMuseumParchmentFaint,
                )
            isPlain -> plainButtonColors()
            else -> colors
        }
    val border =
        when {
            !usesDefaultColors -> null
            isCyber ->
                BorderStroke(
                    width = 1.dp,
                    color = if (enabled) CyberpunkQuietCyan else CyberpunkOutlineVariant,
                )
            isSnowfall && !isDefault ->
                BorderStroke(
                    width = 1.dp,
                    color = if (enabled) ChristmasOutline else ChristmasOutlineVariant,
                )
            isCodeRain && !enabled -> BorderStroke(1.dp, Hacking90sOutlineVariant)
            isBotanical && !enabled -> BorderStroke(1.dp, GardenTeaOutlineVariant)
            isVacation && !enabled -> BorderStroke(1.dp, VacationOutlineVariant)
            isFeverMuseum ->
                BorderStroke(
                    width = 1.dp,
                    color = if (enabled) FeverMuseumGold else FeverMuseumOutlineVariant,
                )
            isPlain && !enabled -> plainDisabledBorder()
            halftone != null ->
                BorderStroke(
                    width = 1.dp,
                    color = if (enabled) halftone.borderStrong else halftone.border,
                )
            else -> null
        }
    Button(
        onClick,
        modifier,
        enabled,
        effectiveShape,
        effectiveColors,
        border = border,
        contentPadding = contentPadding,
        content = content,
    )
}

/** The label of a disabled button in the jellyfish themes: quiet, but still readable. */
@Composable
@ReadOnlyComposable
private fun halftoneDisabledInk(): Color =
    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f)

/**
 * A filled button whose fill is the brush of [style], which a Material button cannot have. It is
 * only drawn enabled: a disabled one is the Material button, greyed out.
 */
@Composable
private fun BrushButton(
    onClick: () -> Unit,
    modifier: Modifier,
    style: PrimaryActionStyle.Brushed,
    shape: Shape,
    minHeight: Dp,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    val isVacation = AppTheme.chrome.backdrop is Backdrop.Vacation
    val isFeverMuseum = AppTheme.chrome.backdrop is Backdrop.FeverMuseum
    val effectiveShape = if (isFeverMuseum) FeverMuseumNotchedShape(5.dp) else shape
    Row(
        modifier =
            modifier
                .clip(effectiveShape)
                .background(style.brush)
                .then(
                    when {
                        isVacation ->
                            Modifier.vacationDoublePillRim(
                                outerColor = VacationGold,
                                innerColor = VacationGoldLight.copy(alpha = 0.85f),
                                inset = 2.dp,
                            )
                        isFeverMuseum ->
                            Modifier.feverMuseumFrame(
                                notchRadius = 5.dp,
                                outerColor = FeverMuseumGoldLight,
                                innerColor = FeverMuseumGoldDeep,
                                gap = 1.8.dp,
                                baroqueCorners = false,
                            )
                        style.border != null ->
                            Modifier.border(1.25.dp, style.border, effectiveShape)
                        else -> Modifier
                    },
                )
                .defaultMinSize(minWidth = 58.dp, minHeight = minHeight)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(contentPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides style.content) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge) { content() }
        }
    }
}

@Composable
fun ThemedOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = ButtonDefaults.outlinedShape,
    colors: ButtonColors = ButtonDefaults.outlinedButtonColors(),
    border: BorderStroke? = ButtonDefaults.outlinedButtonBorder(enabled),
    contentPadding: PaddingValues = ButtonDefaults.ContentPadding,
    content: @Composable RowScope.() -> Unit,
) {
    when (val panels = AppTheme.chrome.panels) {
        PanelStyle.Retro ->
            RetroPushButton(
                onClick,
                modifier,
                enabled,
                isDefault = false,
                40.dp,
                contentPadding,
                content,
            )
        is PanelStyle.Inked ->
            ComicButton(
                onClick = onClick,
                modifier = modifier,
                enabled = enabled,
                inks = panels.inks,
                fill = panels.inks.panel,
                minHeight = 40.dp,
                contentPadding = contentPadding,
                content = content,
            )
        PanelStyle.Material -> {
            val backdrop = AppTheme.chrome.backdrop
            val isCyber = backdrop is Backdrop.CyberCircuit
            val isCodeRain = backdrop is Backdrop.CodeRain
            val isVacation = backdrop is Backdrop.Vacation
            val isFeverMuseum = backdrop is Backdrop.FeverMuseum
            val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
            val effectiveShape =
                when {
                    isCyber && shape == ButtonDefaults.outlinedShape -> CutCornerShape(8.dp)
                    isCodeRain && shape == ButtonDefaults.outlinedShape -> themedCorner(6.dp)
                    isFeverMuseum && shape == ButtonDefaults.outlinedShape ->
                        FeverMuseumNotchedShape(5.dp)
                    halftone != null && shape == ButtonDefaults.outlinedShape -> themedCorner(8.dp)
                    else -> shape
                }
            val usesDefaultBorder = border == ButtonDefaults.outlinedButtonBorder(enabled)
            val useVacationDoubleRim = isVacation && enabled && usesDefaultBorder
            val effectiveColors =
                when {
                    isVacation && colors == ButtonDefaults.outlinedButtonColors() ->
                        ButtonDefaults.outlinedButtonColors(
                            containerColor = VacationAlabasterLowest,
                            contentColor = VacationGoldDeep,
                        )
                    isFeverMuseum && colors == ButtonDefaults.outlinedButtonColors() ->
                        ButtonDefaults.outlinedButtonColors(
                            containerColor = FeverMuseumSurfaceContainer,
                            contentColor = FeverMuseumParchment,
                            disabledContentColor = FeverMuseumParchmentFaint,
                        )
                    else -> colors
                }
            val effectiveBorder =
                when {
                    useVacationDoubleRim -> null
                    isFeverMuseum && enabled && usesDefaultBorder -> null
                    isVacation && usesDefaultBorder -> BorderStroke(1.dp, VacationOutlineVariant)
                    isFeverMuseum && usesDefaultBorder ->
                        BorderStroke(1.dp, FeverMuseumOutlineVariant)
                    isCyber && usesDefaultBorder ->
                        BorderStroke(
                            width = if (enabled) 1.25.dp else 1.dp,
                            color =
                                if (enabled) CyberpunkCyan.copy(alpha = 0.62f)
                                else CyberpunkOutlineVariant,
                        )
                    halftone != null && usesDefaultBorder ->
                        BorderStroke(
                            width = 1.dp,
                            color = if (enabled) halftone.borderStrong else halftone.border,
                        )
                    else -> border
                }
            if (useVacationDoubleRim) {
                VacationDoubleRimOutlinedButton(
                    onClick = onClick,
                    modifier = modifier,
                    shape = effectiveShape,
                    contentPadding = contentPadding,
                    content = content,
                )
            } else {
                OutlinedButton(
                    onClick,
                    modifier =
                        if (isFeverMuseum && enabled && usesDefaultBorder) {
                            modifier.feverMuseumFrame(
                                notchRadius = 5.dp,
                                outerColor = FeverMuseumGold,
                                innerColor = FeverMuseumGoldDeep,
                                gap = 1.8.dp,
                                baroqueCorners = false,
                            )
                        } else {
                            modifier
                        },
                    enabled,
                    effectiveShape,
                    effectiveColors,
                    border = effectiveBorder,
                    contentPadding = contentPadding,
                    content = content,
                )
            }
        }
    }
}

/** Pill outlined button with crisp antique-gold double hairline matching `04_controls.jpg`. */
@Composable
private fun VacationDoubleRimOutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier,
    shape: Shape,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier =
            modifier
                .clip(shape)
                .background(VacationAlabasterLowest)
                .vacationDoublePillRim(
                    outerColor = VacationGold,
                    innerColor = VacationGoldLight.copy(alpha = 0.9f),
                    inset = 2.dp,
                )
                .defaultMinSize(minWidth = 58.dp, minHeight = 40.dp)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(contentPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides VacationGoldDeep) {
            ProvideTextStyle(MaterialTheme.typography.labelLarge) { content() }
        }
    }
}

@Composable
fun ThemedTextButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    isDefault: Boolean = LocalIsDefaultButton.current,
    content: @Composable RowScope.() -> Unit,
) {
    when (val panels = AppTheme.chrome.panels) {
        // The retro look has no borderless buttons: the buttons of a dialog are ordinary push
        // buttons.
        PanelStyle.Retro ->
            RetroPushButton(
                onClick = onClick,
                modifier = modifier.padding(horizontal = 3.dp, vertical = 4.dp),
                enabled = enabled,
                isDefault = isDefault,
                minHeight = 34.dp,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                content = content,
            )
        // Comic dialogs letter their buttons in ink on a small panel, the default one in mustard.
        is PanelStyle.Inked ->
            ComicButton(
                onClick = onClick,
                modifier = modifier.padding(horizontal = 3.dp, vertical = 4.dp),
                enabled = enabled,
                inks = panels.inks,
                fill = if (isDefault) panels.inks.action else panels.inks.panel,
                minHeight = 34.dp,
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                content = content,
            )
        PanelStyle.Material -> {
            val backdrop = AppTheme.chrome.backdrop
            val colors =
                when {
                    backdrop is Backdrop.CyberCircuit && isDefault ->
                        ButtonDefaults.textButtonColors(contentColor = CyberpunkMagenta)
                    backdrop is Backdrop.Botanical && isDefault ->
                        ButtonDefaults.textButtonColors(contentColor = GardenTeaRosewood)
                    backdrop is Backdrop.Vacation && isDefault ->
                        ButtonDefaults.textButtonColors(contentColor = VacationTerracottaText)
                    backdrop is Backdrop.Vacation ->
                        ButtonDefaults.textButtonColors(contentColor = VacationEmerald)
                    backdrop is Backdrop.FeverMuseum && isDefault ->
                        ButtonDefaults.textButtonColors(contentColor = FeverMuseumGoldLight)
                    backdrop is Backdrop.FeverMuseum ->
                        ButtonDefaults.textButtonColors(contentColor = FeverMuseumGold)
                    backdrop is Backdrop.CodeRain && isDefault ->
                        ButtonDefaults.textButtonColors(contentColor = Hacking90sGreen)
                    backdrop is Backdrop.CodeRain ->
                        ButtonDefaults.textButtonColors(contentColor = Hacking90sPhosphorMuted)
                    backdrop is Backdrop.Snowfall && isDefault ->
                        ButtonDefaults.textButtonColors(contentColor = ChristmasGold)
                    backdrop is Backdrop.Snowfall ->
                        ButtonDefaults.textButtonColors(contentColor = ChristmasSnowMuted)
                    else -> ButtonDefaults.textButtonColors()
                }
            TextButton(onClick, modifier, enabled, colors = colors, content = content)
        }
    }
}

/**
 * A chip that is one of a set of choices. In the retro look it is a small button that stays down.
 */
@Composable
fun ThemedFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    leadingIcon: @Composable (() -> Unit)? = null,
) {
    when (val panels = AppTheme.chrome.panels) {
        is PanelStyle.Inked ->
            ComicFilterChip(selected, onClick, label, modifier, leadingIcon, panels.inks)
        PanelStyle.Material ->
            MaterialThemedFilterChip(selected, onClick, label, modifier, leadingIcon)
        PanelStyle.Retro -> RetroFilterChip(selected, onClick, label, modifier, leadingIcon)
    }
}

@Composable
private fun MaterialThemedFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier,
    leadingIcon: @Composable (() -> Unit)?,
) {
    val scheme = MaterialTheme.colorScheme
    when (val backdrop = AppTheme.chrome.backdrop) {
        is Backdrop.CyberCircuit ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                shape = CutCornerShape(6.dp),
                colors =
                    FilterChipDefaults.filterChipColors(
                        containerColor = CyberpunkSurfaceContainer,
                        labelColor = CyberpunkInkMuted,
                        iconColor = CyberpunkCyan,
                        selectedContainerColor = CyberpunkSecondaryContainer,
                        selectedLabelColor = CyberpunkInk,
                        selectedLeadingIconColor = CyberpunkInk,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = CyberpunkOutlineVariant,
                        selectedBorderColor = CyberpunkNeonMagenta,
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.25.dp,
                    ),
            )
        is Backdrop.Snowfall ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                colors =
                    FilterChipDefaults.filterChipColors(
                        containerColor = ChristmasSurfaceContainer,
                        labelColor = ChristmasSnowMuted,
                        iconColor = ChristmasGold,
                        selectedContainerColor = ChristmasCrimsonContainer,
                        selectedLabelColor = ChristmasOnCrimsonContainer,
                        selectedLeadingIconColor = ChristmasGold,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = ChristmasOutlineVariant,
                        selectedBorderColor = ChristmasGold.copy(alpha = 0.7f),
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.25.dp,
                    ),
            )
        is Backdrop.Botanical ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                colors =
                    FilterChipDefaults.filterChipColors(
                        selectedContainerColor = scheme.primaryContainer,
                        selectedLabelColor = scheme.onPrimaryContainer,
                        selectedLeadingIconColor = scheme.onPrimaryContainer,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = scheme.outlineVariant,
                        selectedBorderColor = GardenTeaGilt,
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.25.dp,
                    ),
            )
        is Backdrop.Vacation ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                colors =
                    FilterChipDefaults.filterChipColors(
                        containerColor = VacationAlabasterLowest,
                        labelColor = VacationInk,
                        iconColor = VacationEmerald,
                        selectedContainerColor = VacationTerracottaBlush,
                        selectedLabelColor = VacationOnTerracottaBlush,
                        selectedLeadingIconColor = VacationTerracotta,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = VacationEmerald,
                        selectedBorderColor = VacationTerracotta,
                        borderWidth = 1.25.dp,
                        selectedBorderWidth = 1.25.dp,
                    ),
            )
        is Backdrop.FeverMuseum ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                colors =
                    FilterChipDefaults.filterChipColors(
                        containerColor = FeverMuseumSurfaceContainer,
                        labelColor = FeverMuseumParchmentMuted,
                        iconColor = FeverMuseumGold,
                        selectedContainerColor = FeverMuseumCrimson,
                        selectedLabelColor = FeverMuseumOnCrimson,
                        selectedLeadingIconColor = FeverMuseumGoldLight,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = FeverMuseumGoldHairline,
                        selectedBorderColor = FeverMuseumGoldLight,
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.25.dp,
                    ),
            )
        is Backdrop.CodeRain ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                shape = themedCorner(6.dp),
            )
        is Backdrop.HalftoneJellyfish ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                shape = themedCorner(8.dp),
                colors =
                    FilterChipDefaults.filterChipColors(
                        containerColor = backdrop.texture.elevatedSurface,
                        labelColor = scheme.onSurfaceVariant,
                        iconColor = scheme.primary,
                        selectedContainerColor = backdrop.texture.selectedChipBg,
                        selectedLabelColor = backdrop.texture.selectedChipContent,
                        selectedLeadingIconColor = backdrop.texture.selectedChipContent,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = backdrop.texture.border,
                        selectedBorderColor = backdrop.texture.borderStrong,
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.25.dp,
                    ),
            )
        Backdrop.Plain,
        is Backdrop.Paper,
        is Backdrop.Gearwork ->
            FilterChip(
                selected = selected,
                onClick = onClick,
                label = label,
                modifier = modifier,
                leadingIcon = leadingIcon,
                colors =
                    FilterChipDefaults.filterChipColors(
                        selectedContainerColor = scheme.primaryContainer,
                        selectedLabelColor = scheme.onPrimaryContainer,
                        selectedLeadingIconColor = scheme.onPrimaryContainer,
                    ),
                border =
                    FilterChipDefaults.filterChipBorder(
                        enabled = true,
                        selected = selected,
                        borderColor = scheme.outlineVariant,
                        selectedBorderColor = scheme.primary.copy(alpha = 0.6f),
                        borderWidth = 1.dp,
                        selectedBorderWidth = 1.dp,
                    ),
            )
    }
}

/** The app's main call to action, "New tab". In the retro look it is the green Start button. */
@Composable
fun PrimaryActionButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    val action = AppTheme.chrome.primaryAction
    when (val panels = AppTheme.chrome.panels) {
        is PanelStyle.Inked ->
            ComicButton(
                onClick = onClick,
                modifier = modifier,
                enabled = enabled,
                inks = panels.inks,
                fill = action.fill,
                minHeight = 44.dp,
                contentPadding = PaddingValues(horizontal = 16.dp),
                textStyle =
                    MaterialTheme.typography.titleMedium.copy(
                        fontWeight = FontWeight.Bold,
                        fontStyle = FontStyle.Italic,
                    ),
                // The one button that pops off the page: halftone ends, and strokes bursting out.
                halftone = panels.inks.actionDeep.copy(alpha = 0.55f),
                pop = enabled,
                content = content,
            )
        PanelStyle.Material -> {
            val corner = 14.dp.coerceAtMost(AppTheme.chrome.maxCorner)
            val shape = themedCorner(corner)
            when (action) {
                is PrimaryActionStyle.Solid ->
                    FilledActionButton(onClick, modifier, enabled, action, corner, null, content)
                is PrimaryActionStyle.Glowing -> {
                    val glow = action.glow.takeIf { enabled }
                    FilledActionButton(onClick, modifier, enabled, action, corner, glow, content)
                }
                is PrimaryActionStyle.Brushed ->
                    if (enabled) {
                        BrushButton(
                            onClick,
                            modifier,
                            action,
                            shape,
                            44.dp,
                            ButtonDefaults.ContentPadding,
                            content,
                        )
                    } else {
                        FilledActionButton(
                            onClick,
                            modifier,
                            enabled,
                            action,
                            corner,
                            null,
                            content,
                        )
                    }
            }
        }
        PanelStyle.Retro -> RetroStartButton(onClick, modifier, enabled, content)
    }
}

/**
 * The main call to action as a Material button in the flat fill of [style], with a border of [glow]
 * that glows when there is one.
 */
@Composable
private fun FilledActionButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    style: PrimaryActionStyle,
    corner: Dp,
    glow: Color?,
    content: @Composable RowScope.() -> Unit,
) {
    val backdrop = AppTheme.chrome.backdrop
    val isCyber = backdrop is Backdrop.CyberCircuit
    val isCodeRain = backdrop is Backdrop.CodeRain
    val isSnowfall = backdrop is Backdrop.Snowfall
    val isBotanical = backdrop is Backdrop.Botanical
    val isVacation = backdrop is Backdrop.Vacation
    val isFeverMuseum = backdrop is Backdrop.FeverMuseum
    val isPlain = backdrop is Backdrop.Plain
    val halftone = (backdrop as? Backdrop.HalftoneJellyfish)?.texture
    val shape =
        when {
            isCyber -> CutCornerShape(corner)
            isFeverMuseum -> FeverMuseumNotchedShape(5.dp)
            else -> RoundedCornerShape(corner)
        }
    val colors =
        when {
            isCodeRain ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = Hacking90sSurfaceContainerHigh,
                    disabledContentColor = Hacking90sPhosphorDim,
                )
            isSnowfall ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = ChristmasSurfaceLow,
                    disabledContentColor = ChristmasSnowFaint,
                )
            isCyber ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = CyberpunkSurfaceContainer,
                    disabledContentColor = CyberpunkInkFaint,
                )
            isBotanical ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = GardenTeaBiscuit,
                    disabledContentColor = GardenTeaInkFaint,
                )
            isVacation ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = VacationSandDeep,
                    disabledContentColor = VacationInkFaint,
                )
            isFeverMuseum ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = FeverMuseumSurfaceContainer,
                    disabledContentColor = FeverMuseumParchmentFaint,
                )
            isPlain -> plainButtonColors(style.fill, style.content)
            halftone != null ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    disabledContentColor = halftoneDisabledInk(),
                )
            else ->
                ButtonDefaults.buttonColors(
                    containerColor = style.fill,
                    contentColor = style.content,
                )
        }
    val border =
        glow?.let { BorderStroke(1.5.dp, it) }
            ?: when {
                isCyber && !enabled -> BorderStroke(1.dp, CyberpunkOutlineVariant)
                isCodeRain && !enabled -> BorderStroke(1.dp, Hacking90sOutlineVariant)
                isSnowfall && !enabled -> BorderStroke(1.dp, ChristmasOutlineVariant)
                isBotanical && !enabled -> BorderStroke(1.dp, GardenTeaOutlineVariant)
                isVacation && !enabled -> BorderStroke(1.dp, VacationOutlineVariant)
                isFeverMuseum && !enabled -> BorderStroke(1.dp, FeverMuseumOutlineVariant)
                isPlain && !enabled -> plainDisabledBorder()
                halftone != null && !enabled -> BorderStroke(1.dp, halftone.border)
                else -> null
            }
    Button(
        onClick = onClick,
        modifier = if (glow != null) modifier.drawBehind { drawGlow(glow, corner) } else modifier,
        enabled = enabled,
        shape = shape,
        colors = colors,
        border = border,
        content = content,
    )
}

/** A halo around the bounds: rings that widen and fade, which is cheaper than a blurred layer. */
private fun DrawScope.drawGlow(color: Color, corner: Dp) {
    val step = 1.5.dp.toPx()
    for (ring in 1..GLOW_RINGS) {
        val spread = ring * step
        drawRoundRect(
            color = color.copy(alpha = GLOW_ALPHA / ring),
            topLeft = Offset(-spread, -spread),
            size = Size(size.width + 2 * spread, size.height + 2 * spread),
            cornerRadius = CornerRadius(corner.toPx() + spread),
            style = Stroke(step),
        )
    }
}

@Composable
private fun materialSwitchColors(): SwitchColors {
    val scheme = MaterialTheme.colorScheme
    return when (val backdrop = AppTheme.chrome.backdrop) {
        Backdrop.Plain -> plainSwitchColors()
        is Backdrop.Vacation ->
            SwitchDefaults.colors(
                checkedThumbColor = VacationAlabasterLowest,
                checkedTrackColor = VacationEmeraldBarBottom,
                checkedBorderColor = Color.Transparent,
                uncheckedThumbColor = VacationGold,
                uncheckedTrackColor = VacationAlabasterLowest,
                uncheckedBorderColor = VacationGold,
                disabledCheckedThumbColor = VacationAlabasterLowest,
                disabledCheckedTrackColor = VacationTerracottaBlushDisabled,
                disabledCheckedBorderColor = Color.Transparent,
                disabledUncheckedThumbColor = VacationGoldHairline,
                disabledUncheckedTrackColor = VacationSandLow,
                disabledUncheckedBorderColor = VacationGoldHairline,
            )
        is Backdrop.Snowfall ->
            SwitchDefaults.colors(
                uncheckedThumbColor = scheme.onSurfaceVariant,
                uncheckedBorderColor = scheme.outline,
            )
        is Backdrop.HalftoneJellyfish ->
            SwitchDefaults.colors(
                uncheckedThumbColor = scheme.onSurfaceVariant,
                uncheckedBorderColor = scheme.outline,
                disabledCheckedTrackColor = backdrop.texture.border,
            )
        else -> SwitchDefaults.colors()
    }
}

/** An on/off setting. The retro look has no switches, so there it is a check box. */
@Composable
fun ThemedSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    when (val panels = AppTheme.chrome.panels) {
        is PanelStyle.Inked -> InkedSwitch(checked, onCheckedChange, modifier, enabled, panels.inks)
        PanelStyle.Material ->
            when (AppTheme.chrome.backdrop) {
                is Backdrop.CyberCircuit ->
                    CyberpunkSwitch(checked, onCheckedChange, modifier, enabled)
                is Backdrop.FeverMuseum ->
                    FeverMuseumSwitch(checked, onCheckedChange, modifier, enabled)
                else ->
                    Switch(
                        checked,
                        onCheckedChange,
                        modifier,
                        enabled = enabled,
                        colors = materialSwitchColors(),
                    )
            }
        PanelStyle.Retro -> RetroCheckBox(checked, onCheckedChange, modifier, enabled)
    }
}

/** Shows whether an option is the chosen one. The row around it is expected to take the tap. */
@Composable
fun ThemedRadioIndicator(selected: Boolean, modifier: Modifier = Modifier) {
    when (val panels = AppTheme.chrome.panels) {
        PanelStyle.Material ->
            when (AppTheme.chrome.backdrop) {
                is Backdrop.CyberCircuit -> CyberpunkRadioIndicator(selected, modifier)
                is Backdrop.FeverMuseum -> FeverMuseumRadioIndicator(selected, modifier)
                else ->
                    RadioButton(
                        selected = selected,
                        onClick = null,
                        modifier = modifier,
                        colors =
                            if (AppTheme.chrome.backdrop is Backdrop.Vacation) {
                                RadioButtonDefaults.colors(
                                    selectedColor = VacationEmeraldBarBottom,
                                    unselectedColor = VacationGold,
                                )
                            } else {
                                RadioButtonDefaults.colors()
                            },
                    )
            }
        is PanelStyle.Inked -> InkedRadioIndicator(selected, modifier, panels.inks)
        PanelStyle.Retro -> RetroRadioIndicator(selected, modifier)
    }
}

/**
 * An icon button on a title bar. In the retro look it is a caption button, like minimize and
 * maximize.
 */
@Composable
fun TitleBarIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    when (AppTheme.chrome.panels) {
        PanelStyle.Material,
        is PanelStyle.Inked ->
            IconButton(onClick = onClick, modifier = modifier, enabled = enabled, content = content)
        PanelStyle.Retro -> RetroCaptionButton(onClick, modifier, enabled, content)
    }
}

/** [base] as the title on a title bar: the retro look sets it in bold with a dark drop shadow. */
@Composable
@ReadOnlyComposable
fun titleBarTitleStyle(base: TextStyle): TextStyle {
    val shadow =
        AppTheme.chrome.titleBar.titleShadow ?: return base.copy(fontWeight = FontWeight.SemiBold)
    return base.copy(fontWeight = FontWeight.Bold, shadow = shadow)
}

/**
 * The color of a section or group heading. The retro look writes the caption of a group box in
 * blue.
 */
val sectionTitleColor: Color
    @Composable
    @ReadOnlyComposable
    get() =
        when (AppTheme.chrome.panels) {
            PanelStyle.Retro -> RetroGroupTitle
            PanelStyle.Material,
            is PanelStyle.Inked -> MaterialTheme.colorScheme.onSurface
        }

/**
 * A text box. In the retro look it is a white well with a thin steel-blue edge, and its label stays
 * inside the box while any supporting text sits cleanly outside the border.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = OutlinedTextFieldDefaults.shape,
) {
    val outlinedColors = outlinedTextFieldColors()
    val panels = AppTheme.chrome.panels
    if (panels is PanelStyle.Inked && outlinedColors != null) {
        InkedTextBox(
            state = InkedFieldState(value, enabled, isError, singleLine, visualTransformation),
            slots = InkedFieldSlots(label, placeholder, leadingIcon, trailingIcon, supportingText),
            inks = panels.inks,
            shape = effectiveFieldShape(shape),
            colors = outlinedColors,
            textStyle = textStyle,
            modifier = modifier,
        ) { fieldModifier, style, cursor, interaction, decoration ->
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = fieldModifier,
                enabled = enabled,
                readOnly = readOnly,
                textStyle = style,
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                singleLine = singleLine,
                maxLines = maxLines,
                minLines = minLines,
                visualTransformation = visualTransformation,
                interactionSource = interaction,
                cursorBrush = cursor,
                decorationBox = decoration,
            )
        }
        return
    }
    if (outlinedColors != null) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier =
                if (label != null) {
                    modifier.labelNotchBacking(
                        outlinedColors.restingContainerColor(enabled, isError),
                    )
                } else {
                    modifier
                },
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            label = label,
            placeholder = placeholder,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            supportingText = supportingText,
            isError = isError,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            shape = effectiveFieldShape(shape),
            colors = outlinedColors,
        )
        return
    }
    RetroFieldInput(
        modifier = modifier,
        enabled = enabled,
        isError = isError,
        textStyle = textStyle,
    ) { fieldModifier, resolvedStyle, cursorBrush, interaction, colors, edge ->
        val fill = if (enabled) Color.White else RetroButtonFaceDisabled
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = fieldModifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = resolvedStyle,
            cursorBrush = cursorBrush,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            interactionSource = interaction,
            decorationBox = { innerTextField ->
                TextFieldDefaults.DecorationBox(
                    value = value,
                    innerTextField = innerTextField,
                    enabled = enabled,
                    singleLine = singleLine,
                    visualTransformation = visualTransformation,
                    interactionSource = interaction,
                    isError = isError,
                    label = label,
                    placeholder = placeholder,
                    leadingIcon = leadingIcon,
                    trailingIcon = trailingIcon,
                    supportingText = supportingText,
                    shape = RetroFieldShape,
                    colors = colors,
                    container = {
                        Box(
                            Modifier.background(fill, RetroFieldShape)
                                .retroFieldWell(enabled)
                                .border(1.dp, edge, RetroFieldShape),
                        )
                    },
                )
            },
        )
    }
}

/**
 * Overload of [ThemedTextField] supporting [TextFieldValue] for explicit cursor/selection control.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemedTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    textStyle: TextStyle = LocalTextStyle.current,
    label: @Composable (() -> Unit)? = null,
    placeholder: @Composable (() -> Unit)? = null,
    leadingIcon: @Composable (() -> Unit)? = null,
    trailingIcon: @Composable (() -> Unit)? = null,
    supportingText: @Composable (() -> Unit)? = null,
    isError: Boolean = false,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    minLines: Int = 1,
    shape: Shape = OutlinedTextFieldDefaults.shape,
) {
    val outlinedColors = outlinedTextFieldColors()
    val panels = AppTheme.chrome.panels
    if (panels is PanelStyle.Inked && outlinedColors != null) {
        InkedTextBox(
            state = InkedFieldState(value.text, enabled, isError, singleLine, visualTransformation),
            slots = InkedFieldSlots(label, placeholder, leadingIcon, trailingIcon, supportingText),
            inks = panels.inks,
            shape = effectiveFieldShape(shape),
            colors = outlinedColors,
            textStyle = textStyle,
            modifier = modifier,
        ) { fieldModifier, style, cursor, interaction, decoration ->
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = fieldModifier,
                enabled = enabled,
                readOnly = readOnly,
                textStyle = style,
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                singleLine = singleLine,
                maxLines = maxLines,
                minLines = minLines,
                visualTransformation = visualTransformation,
                interactionSource = interaction,
                cursorBrush = cursor,
                decorationBox = decoration,
            )
        }
        return
    }
    if (outlinedColors != null) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier =
                if (label != null) {
                    modifier.labelNotchBacking(
                        outlinedColors.restingContainerColor(enabled, isError),
                    )
                } else {
                    modifier
                },
            enabled = enabled,
            readOnly = readOnly,
            textStyle = textStyle,
            label = label,
            placeholder = placeholder,
            leadingIcon = leadingIcon,
            trailingIcon = trailingIcon,
            supportingText = supportingText,
            isError = isError,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            shape = effectiveFieldShape(shape),
            colors = outlinedColors,
        )
        return
    }
    RetroFieldInput(
        modifier = modifier,
        enabled = enabled,
        isError = isError,
        textStyle = textStyle,
    ) { fieldModifier, resolvedStyle, cursorBrush, interaction, colors, edge ->
        val fill = if (enabled) Color.White else RetroButtonFaceDisabled
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = fieldModifier,
            enabled = enabled,
            readOnly = readOnly,
            textStyle = resolvedStyle,
            cursorBrush = cursorBrush,
            visualTransformation = visualTransformation,
            keyboardOptions = keyboardOptions,
            keyboardActions = keyboardActions,
            singleLine = singleLine,
            maxLines = maxLines,
            minLines = minLines,
            interactionSource = interaction,
            decorationBox = { innerTextField ->
                TextFieldDefaults.DecorationBox(
                    value = value.text,
                    innerTextField = innerTextField,
                    enabled = enabled,
                    singleLine = singleLine,
                    visualTransformation = visualTransformation,
                    interactionSource = interaction,
                    isError = isError,
                    label = label,
                    placeholder = placeholder,
                    leadingIcon = leadingIcon,
                    trailingIcon = trailingIcon,
                    supportingText = supportingText,
                    shape = RetroFieldShape,
                    colors = colors,
                    container = {
                        Box(
                            Modifier.background(fill, RetroFieldShape)
                                .retroFieldWell(enabled)
                                .border(1.dp, edge, RetroFieldShape),
                        )
                    },
                )
            },
        )
    }
}

private fun TextFieldColors.restingContainerColor(enabled: Boolean, isError: Boolean): Color =
    when {
        !enabled -> disabledContainerColor
        isError -> errorContainerColor
        else -> unfocusedContainerColor
    }

// The space an outlined text box leaves above its outline for a floating label, and how far in
// from each end the label's notch can start.
private val FieldLabelTopPadding = 8.dp
private val FieldLabelNotchInset = 12.dp
private val FieldLabelNotchDepth = 14.dp

/**
 * Fills in behind the floating label of an outlined text box. The notch that the box cuts in its
 * outline for the label is cut out of its fill too, so on a page of another color the page shows
 * through as a patch below the label. This paints the box's [color] there first. It draws nothing
 * for a see-through fill, which has no patch to hide. The outline is [top] below the label's top.
 */
internal fun Modifier.labelNotchBacking(
    color: Color,
    top: Dp = FieldLabelTopPadding,
): Modifier =
    if (color.alpha < 1f) {
        this
    } else {
        drawBehind {
            val inset = FieldLabelNotchInset.toPx()
            val width = size.width - 2 * inset
            if (width > 0f) {
                drawRect(
                    color = color,
                    topLeft = Offset(inset, top.toPx()),
                    size = Size(width, FieldLabelNotchDepth.toPx()),
                )
            }
        }
    }

@Composable
private fun effectiveFieldShape(shape: Shape): Shape {
    if (shape != OutlinedTextFieldDefaults.shape) return shape
    return when (AppTheme.chrome.backdrop) {
        is Backdrop.CyberCircuit -> CutCornerShape(8.dp)
        is Backdrop.CodeRain -> themedCorner(6.dp)
        is Backdrop.FeverMuseum -> FeverMuseumNotchedShape(5.dp)
        is Backdrop.HalftoneJellyfish -> themedCorner(8.dp)
        is Backdrop.Paper,
        is Backdrop.Gearwork -> ComicButtonShape
        else -> shape
    }
}

@Composable
private fun RetroFieldInput(
    modifier: Modifier,
    enabled: Boolean,
    isError: Boolean,
    textStyle: TextStyle,
    content:
        @Composable
        (
            Modifier,
            TextStyle,
            SolidColor,
            MutableInteractionSource,
            TextFieldColors,
            Color,
        ) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val colors = retroTextFieldColors()
    val edge =
        when {
            isError -> MaterialTheme.colorScheme.error
            !enabled -> RetroButtonBorderDisabled
            focused -> RetroBlue
            else -> RetroInputBorder
        }
    val textColor = if (enabled) RetroInk else RetroInkDisabled
    val cursor = SolidColor(if (isError) MaterialTheme.colorScheme.error else RetroBlue)
    val fieldModifier =
        modifier
            .semantics { if (isError) error(DEFAULT_ERROR_LABEL) }
            .defaultMinSize(
                minWidth = TextFieldDefaults.MinWidth,
                minHeight = TextFieldDefaults.MinHeight,
            )
    content(
        fieldModifier,
        textStyle.merge(TextStyle(color = textColor)),
        cursor,
        interaction,
        colors,
        edge,
    )
}

/**
 * A hand-drawn button: lettering in ink on a flat [fill], in the theme's panel frame. See
 * [inkPanel].
 */
@Composable
private fun ComicButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    inks: PanelInks,
    fill: Color,
    minHeight: Dp,
    contentPadding: PaddingValues,
    textStyle: TextStyle = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
    halftone: Color? = null,
    pop: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // Halftone dots and pop strokes belong to the printed page, not to a brass plate.
    val printed = inks.frame == PanelFrame.INK
    val actualFill = if (enabled) fill else inks.panelDeep
    val textColor = if (enabled) inks.ink else inks.inkMuted
    Row(
        modifier =
            modifier
                .then(if (enabled && pop && printed) Modifier.popStrokes(inks.pop) else Modifier)
                .inkPanel(
                    inks,
                    ComicButtonShape,
                    actualFill,
                    pressed = pressed && enabled,
                    flat = !enabled,
                )
                .then(
                    if (enabled && halftone != null && printed) {
                        Modifier.clip(ComicButtonShape).halftoneEnds(halftone)
                    } else {
                        Modifier
                    },
                )
                .defaultMinSize(minWidth = 64.dp, minHeight = minHeight)
                .clickable(
                    interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(contentPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides textColor) {
            ProvideTextStyle(textStyle) { content() }
        }
    }
}

/** A comic choice chip: a small inked panel, washed in teal while selected. */
@Composable
private fun ComicFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier,
    leadingIcon: @Composable (() -> Unit)?,
    inks: PanelInks,
) {
    Row(
        modifier =
            modifier
                .padding(vertical = 4.dp)
                .inkPanel(
                    inks,
                    ComicButtonShape,
                    if (selected) inks.accentPale else inks.panel,
                    shadow = 2.dp,
                )
                .defaultMinSize(minHeight = 32.dp)
                .selectable(
                    selected = selected,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    role = Role.Checkbox,
                    onClick = onClick,
                )
                .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides inks.ink) {
            val weight = if (selected) FontWeight.Bold else FontWeight.Normal
            ProvideTextStyle(MaterialTheme.typography.labelLarge.copy(fontWeight = weight)) {
                leadingIcon?.invoke()
                label()
            }
        }
    }
}

/**
 * The colors of the theme's outlined text box, or null in the retro look, whose text box is not an
 * outlined one and has colors of its own.
 */
@Composable
private fun outlinedTextFieldColors(): TextFieldColors? =
    when (val panels = AppTheme.chrome.panels) {
        PanelStyle.Material ->
            when (val backdrop = AppTheme.chrome.backdrop) {
                is Backdrop.CyberCircuit ->
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = CyberpunkSurfaceContainer,
                        unfocusedContainerColor = CyberpunkSurfaceContainer,
                        errorContainerColor = CyberErrorFieldContainer,
                        disabledContainerColor = CyberpunkSurfaceLow,
                        focusedBorderColor = CyberpunkNeonCyan,
                        unfocusedBorderColor = CyberpunkOutline,
                        errorBorderColor = CyberpunkCrimson,
                        focusedLabelColor = CyberpunkCyan,
                        unfocusedLabelColor = CyberpunkInkMuted,
                        errorLabelColor = CyberpunkCrimson,
                        errorSupportingTextColor = CyberpunkCrimson,
                    )
                is Backdrop.Botanical ->
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = GardenTeaPorcelainLowest,
                        unfocusedContainerColor = GardenTeaPorcelainLowest,
                        errorContainerColor = GardenTeaPorcelainLowest,
                        disabledContainerColor = GardenTeaPorcelainLow,
                        focusedBorderColor = GardenTeaSage,
                        unfocusedBorderColor = GardenTeaGilt,
                        errorBorderColor = GardenTeaRosehipRed,
                        focusedLabelColor = GardenTeaSage,
                        unfocusedLabelColor = GardenTeaInkMuted,
                        errorLabelColor = GardenTeaRosehipRed,
                        errorSupportingTextColor = GardenTeaRosehipRed,
                    )
                is Backdrop.Vacation ->
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = VacationAlabasterLowest,
                        unfocusedContainerColor = VacationAlabasterLowest,
                        errorContainerColor = VacationAlabasterLowest,
                        disabledContainerColor = VacationSandLow,
                        focusedBorderColor = VacationEmerald,
                        unfocusedBorderColor = VacationGold,
                        errorBorderColor = VacationDanger,
                        focusedLabelColor = VacationEmerald,
                        unfocusedLabelColor = VacationGoldDeep,
                        errorLabelColor = VacationDanger,
                        errorSupportingTextColor = VacationDanger,
                    )
                is Backdrop.FeverMuseum ->
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = FeverMuseumSurfaceContainer,
                        unfocusedContainerColor = FeverMuseumSurfaceContainer,
                        errorContainerColor = FeverMuseumErrorFieldContainer,
                        disabledContainerColor = FeverMuseumSurfaceLow,
                        focusedBorderColor = FeverMuseumGoldLight,
                        unfocusedBorderColor = FeverMuseumGold,
                        errorBorderColor = FeverMuseumScarlet,
                        focusedLabelColor = FeverMuseumGoldLight,
                        unfocusedLabelColor = FeverMuseumParchmentMuted,
                        errorLabelColor = FeverMuseumScarlet,
                        errorSupportingTextColor = FeverMuseumScarlet,
                    )
                is Backdrop.CodeRain ->
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Hacking90sSurfaceContainer,
                        unfocusedContainerColor = Hacking90sSurfaceContainer,
                        errorContainerColor = CodeRainErrorFieldContainer,
                        disabledContainerColor = Hacking90sSurfaceContainerLow,
                        focusedBorderColor = Hacking90sOutline,
                        unfocusedBorderColor = Hacking90sOutlineVariant,
                        errorBorderColor = Hacking90sRed,
                        focusedLabelColor = Hacking90sGreen,
                        unfocusedLabelColor = Hacking90sPhosphorMuted,
                        errorLabelColor = Hacking90sRed,
                        errorSupportingTextColor = Hacking90sRed,
                    )
                is Backdrop.Snowfall ->
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = ChristmasSurfaceContainer,
                        unfocusedContainerColor = ChristmasSurfaceContainer,
                        errorContainerColor = ChristmasErrorFieldContainer,
                        disabledContainerColor = ChristmasSurfaceLow,
                        focusedBorderColor = ChristmasGold,
                        unfocusedBorderColor = ChristmasOutline,
                        errorBorderColor = ChristmasBerryRed,
                        focusedLabelColor = ChristmasGold,
                        unfocusedLabelColor = ChristmasSnowMuted,
                        errorLabelColor = ChristmasBerryRed,
                        errorSupportingTextColor = ChristmasBerryRed,
                    )
                is Backdrop.HalftoneJellyfish -> {
                    val scheme = MaterialTheme.colorScheme
                    OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = backdrop.texture.elevatedSurface,
                        unfocusedContainerColor = backdrop.texture.elevatedSurface,
                        errorContainerColor = backdrop.texture.elevatedSurface,
                        disabledContainerColor = scheme.surfaceContainerLow,
                        focusedBorderColor = scheme.primary,
                        unfocusedBorderColor = backdrop.texture.borderStrong,
                        errorBorderColor = scheme.error,
                        focusedLabelColor = scheme.primary,
                        unfocusedLabelColor = scheme.onSurfaceVariant,
                        errorLabelColor = scheme.error,
                        errorSupportingTextColor = scheme.error,
                    )
                }
                Backdrop.Plain -> plainTextFieldColors()
                is Backdrop.Paper,
                is Backdrop.Gearwork -> OutlinedTextFieldDefaults.colors()
            }
        is PanelStyle.Inked -> comicTextFieldColors(panels.inks)
        PanelStyle.Retro -> null
    }

/** Text boxes on comic/steampunk paper: a pale panel in an ink/brass outline. */
@Composable
private fun comicTextFieldColors(inks: PanelInks): TextFieldColors =
    OutlinedTextFieldDefaults.colors(
        focusedContainerColor = inks.panel,
        unfocusedContainerColor = inks.panel,
        errorContainerColor = inks.panel,
        disabledContainerColor = inks.panelDeep,
        focusedBorderColor = inks.accent,
        unfocusedBorderColor = inks.outline,
        errorBorderColor = inks.danger,
        focusedLabelColor = inks.accent,
        unfocusedLabelColor = inks.inkMuted,
        disabledLabelColor = inks.inkMuted,
        errorLabelColor = inks.danger,
        errorSupportingTextColor = inks.danger,
    )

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
            val halftone = (AppTheme.chrome.backdrop as? Backdrop.HalftoneJellyfish)?.texture
            val barShape = if (isFeverMuseum) FeverMuseumNotchedShape(6.dp) else themedCorner(16.dp)
            Surface(
                shape = barShape,
                color =
                    when {
                        isVacation -> VacationAlabaster
                        isFeverMuseum -> FeverMuseumSurfaceContainer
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
