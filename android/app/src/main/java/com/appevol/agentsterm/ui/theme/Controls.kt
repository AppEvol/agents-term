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
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * The app's controls, drawn the way the current theme wants them. Each one takes the same
 * arguments as the Material component it stands in for, so screens are written once: use these
 * instead of `Button`, `Switch` and friends, and a theme with its own `ControlStyle` restyles them.
 */

private val RetroButtonShape = RoundedCornerShape(3.dp)

/** How faded a disabled Start or caption button is. */
private const val DISABLED_ALPHA = 0.5f
private val RetroFieldShape = RoundedCornerShape(1.dp)

private const val GLOW_RINGS = 4
private const val GLOW_ALPHA = 0.22f

/** True when the current theme draws retro desktop controls. */
val isRetroControls: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.controls == ControlStyle.RETRO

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
    if (isRetroControls) {
        RetroPushButton(onClick, modifier, enabled, isDefault, 40.dp, contentPadding, content)
    } else if (isInkedControls) {
        ComicButton(
            onClick,
            modifier,
            enabled,
            fill = if (isDefault) AppTheme.inks.action else AppTheme.inks.panel,
            minHeight = 40.dp,
            contentPadding = contentPadding,
            content = content,
        )
    } else {
        // A button with colors of its own keeps them.
        val brush = AppTheme.chrome.primaryActionBrush?.takeIf { enabled && isDefault }
        if (brush != null && colors == ButtonDefaults.buttonColors()) {
            BrushButton(onClick, modifier, brush, shape, 40.dp, contentPadding, content)
            return
        }
        Button(
            onClick,
            modifier,
            enabled,
            shape,
            colors,
            contentPadding = contentPadding,
            content = content,
        )
    }
}

/**
 * A filled button whose fill is a [brush], which a Material button cannot have. It is only drawn
 * enabled: a disabled one is the Material button, greyed out.
 */
@Composable
private fun BrushButton(
    onClick: () -> Unit,
    modifier: Modifier,
    brush: Brush,
    shape: Shape,
    minHeight: Dp,
    contentPadding: PaddingValues,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier =
            modifier
                .clip(shape)
                .background(brush)
                .defaultMinSize(minWidth = 58.dp, minHeight = minHeight)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(contentPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CompositionLocalProvider(LocalContentColor provides AppTheme.chrome.onPrimaryAction) {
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
    if (isRetroControls) {
        RetroPushButton(
            onClick,
            modifier,
            enabled,
            isDefault = false,
            40.dp,
            contentPadding,
            content,
        )
    } else if (isInkedControls) {
        ComicButton(
            onClick,
            modifier,
            enabled,
            fill = AppTheme.inks.panel,
            minHeight = 40.dp,
            contentPadding = contentPadding,
            content = content,
        )
    } else {
        OutlinedButton(
            onClick,
            modifier,
            enabled,
            shape,
            colors,
            border = border,
            contentPadding = contentPadding,
            content = content,
        )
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
    if (isRetroControls) {
        // The retro look has no borderless buttons: the buttons of a dialog are ordinary push
        // buttons.
        RetroPushButton(
            onClick = onClick,
            modifier = modifier.padding(horizontal = 3.dp, vertical = 4.dp),
            enabled = enabled,
            isDefault = isDefault,
            minHeight = 34.dp,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            content = content,
        )
    } else if (isInkedControls) {
        // Comic dialogs letter their buttons in ink on a small panel, the default one in mustard.
        ComicButton(
            onClick = onClick,
            modifier = modifier.padding(horizontal = 3.dp, vertical = 4.dp),
            enabled = enabled,
            fill = if (isDefault) AppTheme.inks.action else AppTheme.inks.panel,
            minHeight = 34.dp,
            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
            content = content,
        )
    } else {
        TextButton(onClick, modifier, enabled, content = content)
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
    if (isInkedControls) {
        ComicFilterChip(selected, onClick, label, modifier, leadingIcon)
        return
    }
    if (!isRetroControls) {
        FilterChip(selected, onClick, label, modifier, leadingIcon = leadingIcon)
        return
    }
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
    if (isInkedControls) {
        ComicButton(
            onClick = onClick,
            modifier = modifier,
            enabled = enabled,
            fill = AppTheme.chrome.primaryAction,
            minHeight = 44.dp,
            contentPadding = PaddingValues(horizontal = 16.dp),
            textStyle =
                MaterialTheme.typography.titleMedium.copy(
                    fontWeight = FontWeight.Bold,
                    fontStyle = FontStyle.Italic,
                ),
            // The one button that pops off the page: halftone ends, and strokes bursting out.
            halftone = AppTheme.inks.actionDeep.copy(alpha = 0.55f),
            pop = enabled,
            content = content,
        )
        return
    }
    if (!isRetroControls) {
        val glow = AppTheme.chrome.primaryActionGlow?.takeIf { enabled }
        val corner = 14.dp.coerceAtMost(AppTheme.chrome.maxCorner)
        val brush = AppTheme.chrome.primaryActionBrush
        if (brush != null && enabled) {
            val padding = ButtonDefaults.ContentPadding
            BrushButton(
                onClick,
                modifier,
                brush,
                RoundedCornerShape(corner),
                44.dp,
                padding,
                content,
            )
            return
        }
        Button(
            onClick = onClick,
            modifier =
                if (glow != null) modifier.drawBehind { drawGlow(glow, corner) } else modifier,
            enabled = enabled,
            shape = RoundedCornerShape(corner),
            colors =
                ButtonDefaults.buttonColors(
                    containerColor = AppTheme.chrome.primaryAction,
                    contentColor = AppTheme.chrome.onPrimaryAction,
                ),
            border = glow?.let { BorderStroke(1.5.dp, it) },
            content = content,
        )
        return
    }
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
    if (isInkedControls) {
        Switch(
            checked,
            onCheckedChange,
            modifier,
            enabled = enabled,
            colors =
                SwitchDefaults.colors(
                    checkedThumbColor = AppTheme.inks.panel,
                    checkedTrackColor = AppTheme.inks.accent,
                    checkedBorderColor = AppTheme.inks.ink,
                    uncheckedThumbColor = AppTheme.inks.ink,
                    uncheckedTrackColor = AppTheme.inks.panel,
                    uncheckedBorderColor = AppTheme.inks.ink,
                ),
        )
        return
    }
    if (!isRetroControls) {
        Switch(checked, onCheckedChange, modifier, enabled = enabled)
        return
    }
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
    if (!isRetroControls) {
        RadioButton(
            selected = selected,
            onClick = null,
            modifier = modifier,
            colors =
                if (isInkedControls) {
                    RadioButtonDefaults.colors(
                        selectedColor = AppTheme.inks.accent,
                        unselectedColor = AppTheme.inks.ink,
                    )
                } else {
                    RadioButtonDefaults.colors()
                },
        )
        return
    }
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
    if (!isRetroControls) {
        IconButton(onClick = onClick, modifier = modifier, enabled = enabled, content = content)
        return
    }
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
    get() = if (isRetroControls) RetroGroupTitle else MaterialTheme.colorScheme.onSurface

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
    if (!isRetroControls) {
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
            shape = shape,
            colors =
                if (isInkedControls) comicTextFieldColors() else OutlinedTextFieldDefaults.colors(),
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
    if (!isRetroControls) {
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
            shape = shape,
            colors =
                if (isInkedControls) comicTextFieldColors() else OutlinedTextFieldDefaults.colors(),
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
    val inks = AppTheme.inks
    // Halftone dots and pop strokes belong to the printed page, not to a brass plate.
    val printed = inks.frame == PanelFrame.INK
    Row(
        modifier =
            modifier
                .alpha(if (enabled) 1f else DISABLED_ALPHA)
                .then(if (pop && printed) Modifier.popStrokes(inks.pop) else Modifier)
                .inkPanel(ComicButtonShape, fill, pressed = pressed)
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
        CompositionLocalProvider(LocalContentColor provides AppTheme.inks.ink) {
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
) {
    Row(
        modifier =
            modifier
                .padding(vertical = 4.dp)
                .inkPanel(
                    ComicButtonShape,
                    if (selected) AppTheme.inks.accentPale else AppTheme.inks.panel,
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
        CompositionLocalProvider(LocalContentColor provides AppTheme.inks.ink) {
            val weight = if (selected) FontWeight.Bold else FontWeight.Normal
            ProvideTextStyle(MaterialTheme.typography.labelLarge.copy(fontWeight = weight)) {
                leadingIcon?.invoke()
                label()
            }
        }
    }
}

/** Text boxes on comic paper: a pale panel in an ink outline that turns teal while typing. */
@Composable
private fun comicTextFieldColors(): TextFieldColors =
    OutlinedTextFieldDefaults.colors(
        focusedContainerColor = AppTheme.inks.panel,
        unfocusedContainerColor = AppTheme.inks.panel,
        errorContainerColor = AppTheme.inks.panel,
        focusedBorderColor = AppTheme.inks.accent,
        unfocusedBorderColor = AppTheme.inks.outline,
        focusedLabelColor = AppTheme.inks.accent,
        unfocusedLabelColor = AppTheme.inks.inkMuted,
    )

private val RetroTabShape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)

/** Draws a retro tab behind the content. The selected tab is paler and wears an orange cap. */
fun Modifier.retroTab(selected: Boolean): Modifier =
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
fun Modifier.retroTabBaseline(): Modifier = drawBehind {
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
fun RetroMarquee(phase: () -> Float, modifier: Modifier = Modifier) {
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

/** Overload of [RetroMarquee] for callers holding a static [phase] value. */
@Composable
fun RetroMarquee(phase: Float, modifier: Modifier = Modifier) {
    RetroMarquee(phase = { phase }, modifier = modifier)
}

/**
 * A backdrop in the spirit of an old desktop wallpaper: a deep blue sky with a few clouds over a
 * rolling green hill. Drawn rather than bundled, so it scales to any size.
 */
@Composable
fun RetroHillBackdrop(modifier: Modifier = Modifier) {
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
