package com.appevol.agentsterm.ui.theme

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Small controls of the hand-drawn themes: switches, radio marks, text boxes and mini panels, in
 * the comic theme's ink or the steampunk theme's brass. See `PanelInks`.
 */

private const val DISABLED_LINE_ALPHA = 0.55f

private val SwitchSize = Size(52f, 32f)
private val SwitchTrackTopLeft = Offset(1f, 2f)
private val SwitchTrackSize = Size(48f, 26f)
private const val SWITCH_THUMB_RADIUS = 8.5f

private class SwitchPaint(
    val track: Color,
    val line: Color,
    val thumb: Brush,
    val frame: Brush?,
    val shadow: Color,
    val shadowShift: Offset,
)

/** A dome of brass around the origin, lit from its top left. */
private fun brassKnob(radius: Float): Brush =
    Brush.radialGradient(
        listOf(SteamParchmentLight, SteamBrassLight, SteamBrass),
        Offset(-radius, -radius) * 0.35f,
        radius * 1.4f,
    )

private fun switchPaint(
    inks: PanelInks,
    checked: Boolean,
    enabled: Boolean,
    knobRadius: Float,
): SwitchPaint {
    val brass = inks.frame == PanelFrame.BRASS
    val on = if (enabled) inks.accent else inks.accentMid.copy(alpha = 0.45f)
    return SwitchPaint(
        track = if (checked) on.compositeOver(inks.panelDeep) else inks.panelDeep,
        line = if (enabled) inks.ink else inks.inkMuted.copy(alpha = DISABLED_LINE_ALPHA),
        thumb =
            if (brass && enabled) brassKnob(knobRadius)
            else SolidColor(if (enabled) inks.panel else inks.panelDeep),
        frame = if (brass && enabled) BrassBrush else null,
        shadow = if (brass) PanelShadow else inks.ink,
        shadowShift = if (brass) Offset(1f, 2f) else Offset(2f, 2f),
    )
}

/**
 * A switch as a small panel with a knob in it. It takes the room of the Material switch it stands
 * in for. Off and on differ in the knob's side as well as in the track's color.
 */
@Composable
internal fun InkedSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier,
    enabled: Boolean,
    inks: PanelInks,
) {
    val position by animateFloatAsState(if (checked) 1f else 0f, label = "inked switch")
    val toggle =
        if (onCheckedChange != null) {
            Modifier.minimumInteractiveComponentSize()
                .toggleable(
                    value = checked,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
        } else {
            Modifier
        }
    Spacer(
        modifier
            .then(toggle)
            .wrapContentSize(Alignment.Center)
            .requiredSize(SwitchSize.width.dp, SwitchSize.height.dp)
            .drawWithCache {
                val unit = 1.dp.toPx()
                val radius = SWITCH_THUMB_RADIUS * unit
                val paint = switchPaint(inks, checked, enabled, radius)
                val topLeft = SwitchTrackTopLeft * unit
                val size = SwitchTrackSize * unit
                val line = ComicInkWidth.toPx()
                val rim = Stroke(if (paint.frame != null) unit else line)
                val brass = Stroke(3f * unit)
                val knobLine = Stroke(if (paint.frame != null) 1.5f * unit else line)
                val travel = size.width - size.height
                onDrawBehind {
                    if (enabled) {
                        drawPill(SolidColor(paint.shadow), topLeft + paint.shadowShift * unit, size)
                    }
                    drawPill(SolidColor(paint.track), topLeft, size)
                    if (paint.frame != null) drawPillEdge(paint.frame, topLeft, size, brass)
                    drawPillEdge(SolidColor(paint.line), topLeft, size, rim)
                    val center =
                        topLeft + Offset(size.height / 2 + travel * position, size.height / 2)
                    drawKnob(paint, center, radius, knobLine)
                }
            },
    )
}

private fun DrawScope.drawPill(brush: Brush, topLeft: Offset, size: Size) {
    drawRoundRect(brush, topLeft, size, CornerRadius(size.height / 2))
}

/** A line of [stroke] along the inside of a pill's edge. */
private fun DrawScope.drawPillEdge(brush: Brush, topLeft: Offset, size: Size, stroke: Stroke) {
    val half = stroke.width / 2
    val inner = Size(size.width - stroke.width, size.height - stroke.width)
    drawRoundRect(
        brush,
        topLeft + Offset(half, half),
        inner,
        CornerRadius(inner.height / 2),
        style = stroke,
    )
}

private fun DrawScope.drawKnob(paint: SwitchPaint, center: Offset, radius: Float, line: Stroke) {
    translate(center.x, center.y) {
        drawCircle(paint.thumb, radius, Offset.Zero)
        drawCircle(paint.line, radius, Offset.Zero, style = line)
    }
}

/** A radio mark: a ring of ink or brass, with a dot of the accent color in the chosen one. */
@Composable
internal fun InkedRadioIndicator(selected: Boolean, modifier: Modifier, inks: PanelInks) {
    Spacer(
        modifier.wrapContentSize(Alignment.Center).padding(2.dp).requiredSize(20.dp).drawWithCache {
            val brass = inks.frame == PanelFrame.BRASS
            val radius = size.minDimension / 2
            val line = Stroke(if (brass) 1.dp.toPx() else ComicInkWidth.toPx())
            val frame = Stroke(3.dp.toPx())
            onDrawBehind {
                drawCircle(inks.panel, radius)
                if (brass) drawCircle(BrassBrush, radius - frame.width / 2, style = frame)
                drawCircle(inks.ink, radius - line.width / 2, style = line)
                if (selected) drawCircle(inks.accent, radius * 0.5f)
            }
        },
    )
}

/**
 * The frame of a text box: the fill in a bold outline, with no shadow, since a box is written in
 * and not pressed. The outline takes the accent color while [focused] and red on an error.
 */
private fun Modifier.inkedFieldFrame(
    inks: PanelInks,
    shape: Shape,
    enabled: Boolean,
    isError: Boolean,
    focused: Boolean,
): Modifier {
    val signal =
        when {
            isError -> inks.danger
            focused -> inks.accent
            else -> null
        }
    if (!enabled) {
        return border(ComicInkWidth, inks.inkMuted.copy(alpha = DISABLED_LINE_ALPHA), shape)
            .background(inks.panelDeep, shape)
    }
    return if (inks.frame == PanelFrame.BRASS) {
        border(1.dp, inks.ink, shape)
            .border(BrassFrameWidth, signal?.let { SolidColor(it) } ?: BrassBrush, shape)
            .background(inks.panel, shape)
    } else {
        border(if (signal != null) 2.5.dp else ComicInkWidth, signal ?: inks.ink, shape)
            .background(inks.panel, shape)
    }
}

/** What a text box shows around the text typed into it. */
internal class InkedFieldSlots(
    val label: @Composable (() -> Unit)?,
    val placeholder: @Composable (() -> Unit)?,
    val leadingIcon: @Composable (() -> Unit)?,
    val trailingIcon: @Composable (() -> Unit)?,
    val supportingText: @Composable (() -> Unit)?,
)

/** How a text box behaves right now, and the [text] in it. */
internal class InkedFieldState(
    val text: String,
    val enabled: Boolean,
    val isError: Boolean,
    val singleLine: Boolean,
    val visualTransformation: VisualTransformation,
)

/**
 * A text box in a hand-drawn frame. Material still lays it out, floats its label and cuts the
 * label's notch, so it lines up with an outlined text box; only the frame is the theme's own.
 * [field] draws the text field itself with the modifier, text style, cursor, interactions and
 * decoration it is given.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InkedTextBox(
    state: InkedFieldState,
    slots: InkedFieldSlots,
    inks: PanelInks,
    shape: Shape,
    colors: TextFieldColors,
    textStyle: TextStyle,
    modifier: Modifier,
    field:
        @Composable
        (
            Modifier,
            TextStyle,
            Brush,
            MutableInteractionSource,
            @Composable (@Composable () -> Unit) -> Unit,
        ) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    // A floating label straddles the outline, so half of it stands above the box.
    val labelLine = MaterialTheme.typography.bodySmall.lineHeight
    val labelRoom = with(LocalDensity.current) { labelLine.toDp() / 2 }
    val fill = if (state.enabled) inks.panel else inks.panelDeep
    val fieldModifier =
        modifier
            .then(
                if (slots.label != null) {
                    // Inset by a pixel's worth, so that no fill shows above the outline.
                    Modifier.labelNotchBacking(fill, top = labelRoom + 1.dp)
                        .semantics(mergeDescendants = true) {}
                        .padding(top = labelRoom)
                } else {
                    Modifier
                },
            )
            .semantics { if (state.isError) error(DEFAULT_ERROR_LABEL) }
            .defaultMinSize(OutlinedTextFieldDefaults.MinWidth, OutlinedTextFieldDefaults.MinHeight)
    val ink = if (state.enabled) inks.ink else inks.inkMuted
    val cursor = SolidColor(if (state.isError) inks.danger else inks.accent)
    field(
        fieldModifier,
        textStyle.merge(TextStyle(color = ink)),
        cursor,
        interaction,
    ) { innerTextField ->
        OutlinedTextFieldDefaults.DecorationBox(
            value = state.text,
            innerTextField = innerTextField,
            enabled = state.enabled,
            singleLine = state.singleLine,
            visualTransformation = state.visualTransformation,
            interactionSource = interaction,
            isError = state.isError,
            label = slots.label,
            placeholder = slots.placeholder,
            leadingIcon = slots.leadingIcon,
            trailingIcon = slots.trailingIcon,
            supportingText = slots.supportingText,
            colors = colors,
            container = {
                Box(Modifier.inkedFieldFrame(inks, shape, state.enabled, state.isError, focused))
            },
        )
    }
}

/**
 * A small raised control, such as an icon button or a removable chip: in the hand-drawn themes a
 * little panel in the theme's frame with a shadow, elsewhere a flat surface with [border]. The
 * content is expected to be only an icon or a short label.
 */
@Composable
fun ThemedMiniPanel(
    shape: Shape,
    color: Color,
    border: BorderStroke,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val click = if (onClick != null) Modifier.clip(shape).clickable(onClick = onClick) else Modifier
    val panels = AppTheme.chrome.panels
    if (panels is PanelStyle.Inked) {
        Surface(
            shape = shape,
            color = Color.Transparent,
            modifier =
                modifier
                    .inkPanel(panels.inks, shape, color.copy(alpha = 1f), shadow = MiniPanelShadow)
                    .then(click),
            content = content,
        )
    } else {
        Surface(
            shape = shape,
            color = color,
            border = border,
            modifier = modifier.then(click),
            content = content,
        )
    }
}

private val MiniPanelShadow: Dp = 2.dp
