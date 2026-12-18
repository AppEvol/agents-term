package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.sin

/*
 * The app's controls, drawn the way the current theme wants them. Each one takes the same
 * arguments as the Material component it stands in for, so screens are written once: use these
 * instead of `Button`, `Switch` and friends, and a theme with its own `PanelStyle` restyles them.
 */

private val RetroButtonShape = RoundedCornerShape(3.dp)

/** How faded a disabled Start or caption button is. */
private const val DISABLED_ALPHA = 0.5f
private val RetroFieldShape = RoundedCornerShape(1.dp)

private const val GLOW_RINGS = 4
private const val GLOW_ALPHA = 0.22f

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
        PanelStyle.Material -> {
            val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
            val effectiveShape =
                if (isCyber && shape == ButtonDefaults.shape) CutCornerShape(8.dp) else shape
            val brushed =
                when (val action = AppTheme.chrome.primaryAction) {
                    is PrimaryActionStyle.Solid,
                    is PrimaryActionStyle.Glowing -> null
                    is PrimaryActionStyle.Brushed -> action.takeIf { enabled && isDefault }
                }
            // A button with colors of its own keeps them.
            if (brushed != null && colors == ButtonDefaults.buttonColors()) {
                BrushButton(
                    onClick,
                    modifier,
                    brushed,
                    effectiveShape,
                    40.dp,
                    contentPadding,
                    content,
                )
                return
            }
            val effectiveColors =
                if (isCyber && !isDefault && colors == ButtonDefaults.buttonColors()) {
                    ButtonDefaults.buttonColors(
                        containerColor = CyberpunkPrimaryContainer,
                        contentColor = CyberpunkInk,
                        disabledContainerColor = CyberpunkSurfaceContainer,
                        disabledContentColor = CyberpunkInkFaint,
                    )
                } else {
                    colors
                }
            val border =
                if (isCyber && colors == ButtonDefaults.buttonColors()) {
                    BorderStroke(
                        width = if (enabled) 1.25.dp else 1.dp,
                        color =
                            if (enabled) CyberpunkNeonCyan.copy(alpha = 0.85f)
                            else CyberpunkOutlineVariant,
                    )
                } else {
                    null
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
    }
}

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
    Row(
        modifier =
            modifier
                .clip(shape)
                .background(style.brush)
                .then(style.border?.let { Modifier.border(1.25.dp, it, shape) } ?: Modifier)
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
            val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
            val effectiveShape =
                if (isCyber && shape == ButtonDefaults.outlinedShape) {
                    CutCornerShape(8.dp)
                } else {
                    shape
                }
            val effectiveBorder =
                if (isCyber && border == ButtonDefaults.outlinedButtonBorder(enabled)) {
                    BorderStroke(
                        width = if (enabled) 1.25.dp else 1.dp,
                        color =
                            if (enabled) CyberpunkNeonCyan.copy(alpha = 0.88f)
                            else CyberpunkOutlineVariant,
                    )
                } else {
                    border
                }
            OutlinedButton(
                onClick,
                modifier,
                enabled,
                effectiveShape,
                colors,
                border = effectiveBorder,
                contentPadding = contentPadding,
                content = content,
            )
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
            val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
            val colors =
                if (isCyber && isDefault) {
                    ButtonDefaults.textButtonColors(contentColor = CyberpunkMagenta)
                } else {
                    ButtonDefaults.textButtonColors()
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
        PanelStyle.Material -> {
            if (AppTheme.chrome.backdrop is Backdrop.CyberCircuit) {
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
            } else {
                FilterChip(selected, onClick, label, modifier, leadingIcon = leadingIcon)
            }
        }
        PanelStyle.Retro -> RetroFilterChip(selected, onClick, label, modifier, leadingIcon)
    }
}

/** A retro choice chip: a small push button that stays down while selected. */
@Composable
private fun RetroFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier,
    leadingIcon: @Composable (() -> Unit)?,
) {
    Row(
        modifier =
            modifier
                .padding(vertical = 4.dp)
                .defaultMinSize(minHeight = 34.dp)
                .clip(RetroButtonShape)
                .then(
                    if (selected) Modifier.background(RetroSelectionSoft)
                    else Modifier.background(RetroButtonFaceBands),
                )
                .border(1.dp, if (selected) RetroSelection else RetroButtonBorder, RetroButtonShape)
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
        CompositionLocalProvider(LocalContentColor provides if (selected) RetroNavy else RetroInk) {
            val weight = if (selected) FontWeight.SemiBold else FontWeight.Normal
            ProvideTextStyle(MaterialTheme.typography.labelLarge.copy(fontWeight = weight)) {
                leadingIcon?.invoke()
                label()
            }
        }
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
    val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
    val shape = if (isCyber) CutCornerShape(corner) else RoundedCornerShape(corner)
    Button(
        onClick = onClick,
        modifier = if (glow != null) modifier.drawBehind { drawGlow(glow, corner) } else modifier,
        enabled = enabled,
        shape = shape,
        colors =
            ButtonDefaults.buttonColors(
                containerColor = style.fill,
                contentColor = style.content,
            ),
        border =
            glow?.let { BorderStroke(1.5.dp, it) }
                ?: if (isCyber && !enabled) BorderStroke(1.dp, CyberpunkOutlineVariant) else null,
        content = content,
    )
}

/** The retro main call to action: the green Start button. */
@Composable
private fun RetroStartButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    // The glossy green of the Start button, as a rounded push button.
    val shape = RoundedCornerShape(8.dp)
    val style =
        MaterialTheme.typography.titleMedium.copy(
            fontWeight = FontWeight.SemiBold,
            shadow = Shadow(color = RetroStartTextShadow, offset = Offset(1f, 1f), blurRadius = 2f),
        )
    Row(
        modifier =
            modifier
                .shadow(2.dp, shape)
                .clip(shape)
                .background(RetroStartBands)
                .drawBehind { if (pressed) drawRect(Color.Black.copy(alpha = 0.18f)) }
                .border(1.dp, RetroStartBorder, shape)
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .clickable(
                    interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides Color.White) {
            ProvideTextStyle(style) { content() }
        }
    }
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
private fun RetroPushButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    isDefault: Boolean,
    minHeight: Dp,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Row(
        modifier =
            modifier
                .defaultMinSize(minWidth = 64.dp, minHeight = minHeight)
                .clip(RetroButtonShape)
                .drawBehind {
                    when {
                        !enabled -> drawRect(RetroButtonFaceDisabled)
                        pressed -> RetroButtonPressedBands.draw(this)
                        else -> RetroButtonFaceBands.draw(this)
                    }
                    if (enabled && isDefault && !pressed) drawDefaultRing()
                }
                .border(
                    1.dp,
                    if (enabled) RetroButtonBorder else RetroButtonBorderDisabled,
                    RetroButtonShape,
                )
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
        CompositionLocalProvider(
            LocalContentColor provides if (enabled) RetroInk else RetroInkDisabled,
        ) {
            ProvideTextStyle(
                MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Normal),
            ) {
                content()
            }
        }
    }
}

/** The pale blue ring just inside the border of a dialog's default button. */
private fun DrawScope.drawDefaultRing() {
    val width = 2.dp.toPx()
    val inset = 1.dp.toPx() + width / 2
    drawRoundRect(
        brush = Brush.verticalGradient(RetroDefaultRingColors),
        topLeft = Offset(inset, inset),
        size = Size(size.width - 2 * inset, size.height - 2 * inset),
        cornerRadius = CornerRadius(2.dp.toPx()),
        style = Stroke(width),
    )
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
        is PanelStyle.Inked -> {
            val inks = panels.inks
            Switch(
                checked,
                onCheckedChange,
                modifier,
                enabled = enabled,
                colors =
                    SwitchDefaults.colors(
                        checkedThumbColor = inks.panel,
                        checkedTrackColor = inks.accent,
                        checkedBorderColor = inks.ink,
                        uncheckedThumbColor = inks.ink,
                        uncheckedTrackColor = inks.panel,
                        uncheckedBorderColor = inks.ink,
                    ),
            )
        }
        PanelStyle.Material -> Switch(checked, onCheckedChange, modifier, enabled = enabled)
        PanelStyle.Retro -> RetroCheckBox(checked, onCheckedChange, modifier, enabled)
    }
}

/** The retro look's on/off setting: a check box with a green tick. */
@Composable
private fun RetroCheckBox(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier,
    enabled: Boolean,
) {
    val toggle =
        if (onCheckedChange != null) {
            Modifier.toggleable(
                value = checked,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = onCheckedChange,
            )
        } else {
            Modifier
        }
    Box(modifier = modifier.then(toggle).size(44.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(20.dp)) {
            val stroke = 1.dp.toPx()
            if (enabled) {
                drawRect(Brush.linearGradient(RetroCheckFaceColors))
            } else {
                drawRect(Color.White)
            }
            drawRect(
                color = if (enabled) RetroCheckBorder else RetroCheckBorderDisabled,
                topLeft = Offset(stroke / 2, stroke / 2),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(stroke),
            )
            if (checked) {
                val mark =
                    Path().apply {
                        moveTo(size.width * 0.24f, size.height * 0.50f)
                        lineTo(size.width * 0.43f, size.height * 0.70f)
                        lineTo(size.width * 0.78f, size.height * 0.28f)
                    }
                drawPath(
                    path = mark,
                    color = if (enabled) RetroCheckMark else RetroCheckBorderDisabled,
                    style =
                        Stroke(
                            width = 3.dp.toPx(),
                            cap = StrokeCap.Square,
                            join = StrokeJoin.Miter,
                        ),
                )
            }
        }
    }
}

/** Shows whether an option is the chosen one. The row around it is expected to take the tap. */
@Composable
fun ThemedRadioIndicator(selected: Boolean, modifier: Modifier = Modifier) {
    when (val panels = AppTheme.chrome.panels) {
        PanelStyle.Material ->
            RadioButton(
                selected = selected,
                onClick = null,
                modifier = modifier,
                colors = RadioButtonDefaults.colors(),
            )
        is PanelStyle.Inked ->
            RadioButton(
                selected = selected,
                onClick = null,
                modifier = modifier,
                colors =
                    RadioButtonDefaults.colors(
                        selectedColor = panels.inks.accent,
                        unselectedColor = panels.inks.ink,
                    ),
            )
        PanelStyle.Retro -> RetroRadioIndicator(selected, modifier)
    }
}

/** The retro look's radio button: a white well with a green dot in it while selected. */
@Composable
private fun RetroRadioIndicator(selected: Boolean, modifier: Modifier) {
    Canvas(modifier.size(20.dp)) {
        val stroke = 1.dp.toPx()
        drawCircle(Brush.linearGradient(RetroCheckFaceColors))
        drawCircle(
            RetroCheckBorder,
            radius = (size.minDimension - stroke) / 2,
            style = Stroke(stroke),
        )
        if (selected) {
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(Color(0xFF7BE47D), RetroCheckMark),
                        center = Offset(size.width * 0.42f, size.height * 0.42f),
                        radius = size.minDimension * 0.3f,
                    ),
                radius = size.minDimension * 0.24f,
            )
        }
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

/** A caption button on a retro title bar, like minimize and maximize. */
@Composable
private fun RetroCaptionButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(4.dp)
    Box(
        modifier =
            modifier
                .size(48.dp)
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .clickable(
                    interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                ),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier =
                Modifier.size(34.dp)
                    .clip(shape)
                    .background(Brush.linearGradient(RetroCaptionButtonColors))
                    .drawBehind { if (pressed) drawRect(Color.Black.copy(alpha = 0.25f)) }
                    .border(1.dp, Color.White.copy(alpha = 0.9f), shape),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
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
 * inside the box instead of sitting in a notch on the border.
 */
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
    if (outlinedColors != null) {
        val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
        val effectiveShape =
            if (isCyber && shape == OutlinedTextFieldDefaults.shape) {
                CutCornerShape(8.dp)
            } else {
                shape
            }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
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
            shape = effectiveShape,
            colors = outlinedColors,
        )
        return
    }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val edge =
        when {
            isError -> MaterialTheme.colorScheme.error
            !enabled -> RetroButtonBorderDisabled
            focused -> RetroBlue
            else -> RetroInputBorder
        }
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.border(1.dp, edge, RetroFieldShape),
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
        interactionSource = interaction,
        shape = RetroFieldShape,
        colors =
            TextFieldDefaults.colors(
                focusedContainerColor = Color.White,
                unfocusedContainerColor = Color.White,
                errorContainerColor = Color.White,
                disabledContainerColor = RetroButtonFaceDisabled,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent,
                errorIndicatorColor = Color.Transparent,
                unfocusedLabelColor = RetroInkMuted,
                disabledTextColor = RetroInkDisabled,
            ),
    )
}

/**
 * Overload of [ThemedTextField] supporting [TextFieldValue] for explicit cursor/selection control.
 */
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
    if (outlinedColors != null) {
        val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
        val effectiveShape =
            if (isCyber && shape == OutlinedTextFieldDefaults.shape) {
                CutCornerShape(8.dp)
            } else {
                shape
            }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = modifier,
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
            shape = effectiveShape,
            colors = outlinedColors,
        )
        return
    }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val edge =
        when {
            isError -> MaterialTheme.colorScheme.error
            !enabled -> RetroButtonBorderDisabled
            focused -> RetroBlue
            else -> RetroInputBorder
        }
    TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier.border(1.dp, edge, RetroFieldShape),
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
        interactionSource = interaction,
        shape = RetroFieldShape,
        colors =
            TextFieldDefaults.colors(
                focusedContainerColor = Color.White,
                unfocusedContainerColor = Color.White,
                errorContainerColor = Color.White,
                disabledContainerColor = RetroButtonFaceDisabled,
                focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent,
                disabledIndicatorColor = Color.Transparent,
                errorIndicatorColor = Color.Transparent,
                unfocusedLabelColor = RetroInkMuted,
                disabledTextColor = RetroInkDisabled,
            ),
    )
}

private val ComicButtonShape = RoundedCornerShape(10.dp)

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
    Row(
        modifier =
            modifier
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .then(if (pop && printed) Modifier.popStrokes(inks.pop) else Modifier)
                .inkPanel(inks, ComicButtonShape, fill, pressed = pressed)
                .then(
                    if (halftone != null && printed) {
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
        CompositionLocalProvider(LocalContentColor provides inks.ink) {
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
            if (AppTheme.chrome.backdrop is Backdrop.CyberCircuit) {
                OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CyberpunkSurfaceContainer,
                    unfocusedContainerColor = CyberpunkSurfaceContainer,
                    errorContainerColor = CyberpunkCrimson.copy(alpha = 0.08f),
                    focusedBorderColor = CyberpunkNeonCyan,
                    unfocusedBorderColor = CyberpunkOutlineVariant,
                    errorBorderColor = CyberpunkCrimson,
                    focusedLabelColor = CyberpunkCyan,
                    unfocusedLabelColor = CyberpunkInkMuted,
                    errorLabelColor = CyberpunkCrimson,
                    errorSupportingTextColor = CyberpunkCrimson,
                )
            } else {
                OutlinedTextFieldDefaults.colors()
            }
        is PanelStyle.Inked -> comicTextFieldColors(panels.inks)
        PanelStyle.Retro -> null
    }

/** Text boxes on comic paper: a pale panel in an ink outline that turns teal while typing. */
@Composable
private fun comicTextFieldColors(inks: PanelInks): TextFieldColors =
    OutlinedTextFieldDefaults.colors(
        focusedContainerColor = inks.panel,
        unfocusedContainerColor = inks.panel,
        errorContainerColor = inks.panel,
        focusedBorderColor = inks.accent,
        unfocusedBorderColor = inks.outline,
        focusedLabelColor = inks.accent,
        unfocusedLabelColor = inks.inkMuted,
    )

private val RetroTabShape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)

/** Draws a retro tab behind the content. The selected tab is paler and wears an orange cap. */
private fun Modifier.retroTab(selected: Boolean): Modifier =
    this.clip(RetroTabShape)
        .then(
            if (selected) Modifier.background(RetroTabPage)
            else Modifier.background(RetroTabFaceBands),
        )
        .border(1.dp, if (selected) RetroTabPageBorder else RetroTabBorder, RetroTabShape)
        .drawWithContent {
            drawContent()
            if (selected) {
                drawRect(RetroTabCap, size = Size(size.width, 3.dp.toPx()))
                drawRect(RetroTabCapEdge, size = Size(size.width, 1.dp.toPx()))
            }
        }

/** The line a row of retro tabs stands on. */
private fun Modifier.retroTabBaseline(): Modifier = drawBehind {
    val stroke = 1.dp.toPx()
    drawRect(
        RetroTabPageBorder,
        topLeft = Offset(0f, size.height - stroke),
        size = Size(size.width, stroke),
    )
}

private val RetroMarqueeShape = RoundedCornerShape(3.dp)

/**
 * The retro "busy" progress bar: a short train of green blocks crossing a white track. [phase]
 * returns a value from 0 to 1 for one crossing and is read inside draw to avoid recomposition.
 */
@Composable
private fun RetroMarquee(phase: () -> Float, modifier: Modifier = Modifier) {
    Canvas(
        modifier
            .size(width = 46.dp, height = 11.dp)
            .clip(RetroMarqueeShape)
            .background(Color.White)
            .border(1.dp, RetroProgressBorder, RetroMarqueeShape),
    ) {
        val inset = 2.dp.toPx()
        val block = 5.dp.toPx()
        val gap = 1.5.dp.toPx()
        val train = 3 * block + 2 * gap
        // Offset so phase 0 (used when system animations are disabled) centers the blocks inside
        // the track instead of hiding them off the left edge.
        val shiftedPhase = (phase() + 0.45f) % 1f
        val start = -train + (size.width + train) * shiftedPhase
        for (i in 0..2) {
            val left = start + i * (block + gap)
            val from = left.coerceAtLeast(inset)
            val to = (left + block).coerceAtMost(size.width - inset)
            if (to > from)
                RetroProgressBands.draw(
                    this,
                    Offset(from, inset),
                    Size(to - from, size.height - 2 * inset),
                )
        }
    }
}

/**
 * A backdrop in the spirit of an old desktop wallpaper: a deep blue sky with a few clouds over a
 * rolling green hill. Drawn rather than bundled, so it scales to any size.
 */
@Composable
internal fun RetroHillBackdrop(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRect(Brush.verticalGradient(RetroSkyColors))
        for ((cx, cy, r) in RetroClouds) {
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors =
                            listOf(Color.White.copy(alpha = 0.75f), Color.White.copy(alpha = 0f)),
                        center = Offset(w * cx, h * cy),
                        radius = h * r,
                    ),
                radius = h * r,
                center = Offset(w * cx, h * cy),
            )
        }
        val farHill =
            Path().apply {
                moveTo(0f, h * 0.78f)
                cubicTo(w * 0.25f, h * 0.60f, w * 0.55f, h * 0.66f, w, h * 0.86f)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
        drawPath(farHill, Brush.verticalGradient(RetroFarHillColors, startY = h * 0.6f, endY = h))
        val nearHill =
            Path().apply {
                moveTo(0f, h * 0.96f)
                cubicTo(w * 0.35f, h * 0.86f, w * 0.65f, h * 0.62f, w, h * 0.58f)
                lineTo(w, h)
                lineTo(0f, h)
                close()
            }
        drawPath(
            nearHill,
            Brush.verticalGradient(RetroNearHillColors, startY = h * 0.58f, endY = h),
        )
    }
}

/**
 * Theme-appropriate busy indicator driven by [phase] in `0f..1f`. [phase] is read only during draw
 * or graphicsLayer so animation frames never trigger recomposition.
 */
@Composable
fun ThemedWorkingIndicator(
    phase: () -> Float,
    modifier: Modifier = Modifier,
    color: Color = AppTheme.colors.info,
    dotSize: Dp = 5.dp,
) {
    when (AppTheme.chrome.panels) {
        PanelStyle.Retro -> RetroMarquee(phase = phase, modifier = modifier)
        PanelStyle.Material,
        is PanelStyle.Inked ->
            PulseDotsIndicator(phase = phase, color = color, dotSize = dotSize, modifier = modifier)
    }
}

@Composable
private fun PulseDotsIndicator(
    phase: () -> Float,
    color: Color,
    dotSize: Dp,
    modifier: Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(dotSize * 0.7f),
    ) {
        for (i in 0..2) {
            val dotOffset = i * 0.2f
            Box(
                modifier =
                    Modifier.size(dotSize)
                        .graphicsLayer {
                            val shifted = (phase() - dotOffset + 1f) % 1f
                            val wave = ((sin(shifted * 2.0 * PI) + 1.0) / 2.0).toFloat()
                            val scale = 0.72f + 0.36f * wave
                            scaleX = scale
                            scaleY = scale
                            alpha = 0.32f + 0.68f * wave
                        }
                        .clip(CircleShape)
                        .background(color),
            )
        }
    }
}

/**
 * Container for a horizontal row of mutually-exclusive mode tabs (segmented pill or desktop tab
 * strip).
 */
@Composable
fun ThemedSegmentedBar(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    when (AppTheme.chrome.panels) {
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
        PanelStyle.Material,
        is PanelStyle.Inked ->
            Surface(
                shape = themedCorner(16.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(PaddingValues(4.dp)),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    content = content,
                )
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
    val isCyber = AppTheme.chrome.backdrop is Backdrop.CyberCircuit
    val cyberAction =
        if (isCyber && selected) AppTheme.chrome.primaryAction as? PrimaryActionStyle.Brushed
        else null
    val contentColor =
        when {
            panels is PanelStyle.Retro -> MaterialTheme.colorScheme.onSurface
            cyberAction != null -> cyberAction.content
            selected -> MaterialTheme.colorScheme.onPrimaryContainer
            else -> MaterialTheme.colorScheme.onSurfaceVariant
        }
    val shape =
        when (panels) {
            PanelStyle.Retro -> RectangleShape
            PanelStyle.Material,
            is PanelStyle.Inked -> themedCorner(12.dp)
        }
    Surface(
        shape = shape,
        color =
            when {
                panels is PanelStyle.Retro -> Color.Transparent
                cyberAction != null -> Color.Transparent
                selected -> MaterialTheme.colorScheme.primaryContainer
                else -> Color.Transparent
            },
        border =
            if (cyberAction != null) {
                BorderStroke(1.25.dp, CyberpunkNeonCyan.copy(alpha = 0.85f))
            } else {
                null
            },
        modifier =
            modifier
                .height(44.dp)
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
                color = contentColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
