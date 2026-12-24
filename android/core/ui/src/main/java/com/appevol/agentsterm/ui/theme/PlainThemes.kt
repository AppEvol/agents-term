package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/*
 * The finish of the two plain themes, Daylight and Midnight. They have no scenery, so depth comes
 * from surface steps and hairlines: Daylight lays white cards with a soft shadow on a cool ground,
 * Midnight lifts each layer a step lighter. Midnight's filled controls are all cobalt; its pale
 * blue is for text, icons and outlines.
 */

/** Whether the theme is Daylight or Midnight, the Material themes without a backdrop. */
internal val ChromeStyle.isPlain: Boolean
    get() = panels is PanelStyle.Material && backdrop is Backdrop.Plain

internal val isDaylight: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.isPlain && !AppTheme.isDark

internal val isMidnight: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.isPlain && AppTheme.isDark

internal val MidnightActionBrush =
    Brush.horizontalGradient(listOf(MidnightActionStart, MidnightActionEnd))

/** The soft, blue-grey shadow under Daylight's raised cards. Other themes draw none. */
@Composable
internal fun Modifier.daylightLift(shape: Shape): Modifier =
    if (isDaylight) {
        shadow(2.dp, shape, ambientColor = DaylightShadow, spotColor = DaylightShadow)
    } else {
        this
    }

/** Filled buttons: a disabled one is a flat, outlined slab whose label can still be read. */
@Composable
internal fun plainButtonColors(
    container: Color = if (isMidnight) MidnightActionEnd else MaterialTheme.colorScheme.primary,
    content: Color = Color.White,
): ButtonColors =
    ButtonDefaults.buttonColors(
        containerColor = container,
        contentColor = content,
        disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        disabledContentColor = if (isMidnight) MidnightInkDisabled else DaylightInkDisabled,
    )

@Composable
@ReadOnlyComposable
internal fun plainDisabledBorder(): BorderStroke =
    BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)

@Composable
internal fun plainSwitchColors(): SwitchColors {
    val scheme = MaterialTheme.colorScheme
    val midnight = isMidnight
    return SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = if (midnight) MidnightActionEnd else scheme.primary,
        uncheckedThumbColor = if (midnight) scheme.onSurfaceVariant else LightIdle,
        uncheckedTrackColor = if (midnight) scheme.surfaceContainerHigh else Color.White,
        uncheckedBorderColor = if (midnight) scheme.outline else LightIdle,
        disabledCheckedThumbColor = if (midnight) MidnightInkDisabled else Color.White,
        disabledCheckedTrackColor = if (midnight) scheme.primaryContainer else DaylightHeaderEdge,
        disabledUncheckedThumbColor = scheme.outline,
        disabledUncheckedTrackColor = scheme.surfaceContainerHigh,
        disabledUncheckedBorderColor = scheme.outlineVariant,
    )
}

/** Text boxes sit one step above the page, so an empty one still reads as a place to type. */
@Composable
internal fun plainTextFieldColors(): TextFieldColors {
    val scheme = MaterialTheme.colorScheme
    val container = if (isMidnight) scheme.surfaceContainerLow else Color.White
    return OutlinedTextFieldDefaults.colors(
        focusedContainerColor = container,
        unfocusedContainerColor = container,
        errorContainerColor = container,
        disabledContainerColor = scheme.surfaceContainerLowest,
    )
}
