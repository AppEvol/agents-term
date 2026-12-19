package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.TextFieldColors
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Retro Desktop (Win9x / XP Luna) control implementations and cached wallpaper drawings.
 */

internal val RetroButtonShape = RoundedCornerShape(3.dp)
internal val RetroFieldShape = RoundedCornerShape(1.dp)
private val RetroStartShape = RoundedCornerShape(8.dp)
private val RetroTabShape = RoundedCornerShape(topStart = 3.dp, topEnd = 3.dp)
private val RetroMarqueeShape = RoundedCornerShape(3.dp)
private val RetroCaptionShape = RoundedCornerShape(4.dp)

/** How faded a disabled Start or caption button is. */
private const val RETRO_DISABLED_ALPHA = 0.5f

private val RetroCloudShade = Color(0xFFDCEBFF)
private val RetroCloudHighlight = Color(0xFFFDFEFF)
private val RetroHeroNavyScrim = Color(0x660A246A)
private val RetroHeroForestScrim = Color(0x7A0E3D16)
private val RetroRadioDotHighlight = Color(0xFF7BE47D)

/** A retro choice chip: a small push button that stays down while selected. */
@Composable
internal fun RetroFilterChip(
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

/** The retro main call to action: the green Start button. */
@Composable
internal fun RetroStartButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val style =
        if (enabled) {
            MaterialTheme.typography.titleMedium.copy(
                fontWeight = FontWeight.SemiBold,
                shadow =
                    Shadow(color = RetroStartTextShadow, offset = Offset(1f, 1f), blurRadius = 2f),
            )
        } else {
            MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
        }
    Row(
        modifier =
            modifier
                .then(if (enabled) Modifier.shadow(2.dp, RetroStartShape) else Modifier)
                .clip(RetroStartShape)
                .then(
                    if (enabled) {
                        Modifier.background(RetroStartBands).drawBehind {
                            if (pressed) drawRect(Color.Black.copy(alpha = 0.18f))
                        }
                    } else {
                        Modifier.background(RetroButtonFaceDisabled)
                    },
                )
                .border(
                    1.dp,
                    if (enabled) RetroStartBorder else RetroButtonBorderDisabled,
                    RetroStartShape,
                )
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
        CompositionLocalProvider(
            LocalContentColor provides if (enabled) Color.White else RetroInkDisabled,
        ) {
            ProvideTextStyle(style) { content() }
        }
    }
}

@Composable
internal fun RetroPushButton(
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
                .drawWithCache {
                    val normalBands = RetroButtonFaceBands.compile(0f, size.height)
                    val pressedBands = RetroButtonPressedBands.compile(0f, size.height)
                    val ringWidth = 2.dp.toPx()
                    val ringInset = 1.dp.toPx() + ringWidth / 2
                    val ringCorner = CornerRadius(2.dp.toPx())
                    val ringStroke = Stroke(ringWidth)
                    val ringBrush = Brush.verticalGradient(RetroDefaultRingColors)
                    val ringSize = Size(size.width - 2 * ringInset, size.height - 2 * ringInset)
                    val ringTopLeft = Offset(ringInset, ringInset)
                    onDrawBehind {
                        when {
                            !enabled -> drawRect(RetroButtonFaceDisabled)
                            pressed -> pressedBands.draw(this)
                            else -> normalBands.draw(this)
                        }
                        if (enabled && isDefault && !pressed) {
                            drawRoundRect(
                                brush = ringBrush,
                                topLeft = ringTopLeft,
                                size = ringSize,
                                cornerRadius = ringCorner,
                                style = ringStroke,
                            )
                        }
                    }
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

/** The retro look's on/off setting: a check box with a green tick. */
@Composable
internal fun RetroCheckBox(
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
        Spacer(
            Modifier.size(20.dp).drawWithCache {
                val stroke = 1.dp.toPx()
                val faceBrush = Brush.linearGradient(RetroCheckFaceColors)
                val borderStroke = Stroke(stroke)
                val borderTopLeft = Offset(stroke / 2, stroke / 2)
                val borderSize = Size(size.width - stroke, size.height - stroke)
                val mark =
                    Path().apply {
                        moveTo(size.width * 0.24f, size.height * 0.50f)
                        lineTo(size.width * 0.43f, size.height * 0.70f)
                        lineTo(size.width * 0.78f, size.height * 0.28f)
                    }
                val markStroke =
                    Stroke(width = 3.dp.toPx(), cap = StrokeCap.Square, join = StrokeJoin.Miter)
                onDrawBehind {
                    if (enabled) drawRect(faceBrush) else drawRect(Color.White)
                    drawRect(
                        color = if (enabled) RetroCheckBorder else RetroCheckBorderDisabled,
                        topLeft = borderTopLeft,
                        size = borderSize,
                        style = borderStroke,
                    )
                    if (checked) {
                        drawPath(
                            path = mark,
                            color = if (enabled) RetroCheckMark else RetroCheckBorderDisabled,
                            style = markStroke,
                        )
                    }
                }
            },
        )
    }
}

/** The retro look's radio button: a white well with a green dot in it while selected. */
@Composable
internal fun RetroRadioIndicator(selected: Boolean, modifier: Modifier) {
    Spacer(
        modifier.size(20.dp).drawWithCache {
            val stroke = 1.dp.toPx()
            val faceBrush = Brush.linearGradient(RetroCheckFaceColors)
            val borderStroke = Stroke(stroke)
            val borderRadius = (size.minDimension - stroke) / 2
            val dotRadius = size.minDimension * 0.24f
            val dotBrush =
                Brush.radialGradient(
                    colors = listOf(RetroRadioDotHighlight, RetroCheckMark),
                    center = Offset(size.width * 0.42f, size.height * 0.42f),
                    radius = size.minDimension * 0.3f,
                )
            onDrawBehind {
                drawCircle(faceBrush)
                drawCircle(RetroCheckBorder, radius = borderRadius, style = borderStroke)
                if (selected) {
                    drawCircle(brush = dotBrush, radius = dotRadius)
                }
            }
        },
    )
}

/** A caption button on a retro title bar, like minimize and maximize. */
@Composable
internal fun RetroCaptionButton(
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean,
    content: @Composable () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier =
            modifier
                .size(48.dp)
                .alpha(if (enabled) 1f else RETRO_DISABLED_ALPHA)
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
                    .clip(RetroCaptionShape)
                    .background(Brush.linearGradient(RetroCaptionButtonColors))
                    .drawBehind { if (pressed) drawRect(Color.Black.copy(alpha = 0.25f)) }
                    .border(1.dp, Color.White.copy(alpha = 0.9f), RetroCaptionShape),
            contentAlignment = Alignment.Center,
        ) {
            content()
        }
    }
}

@Composable
internal fun retroTextFieldColors(): TextFieldColors =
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
    )

/** Draws a retro tab behind the content. The selected tab is paler and wears an orange cap. */
internal fun Modifier.retroTab(selected: Boolean): Modifier =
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
internal fun Modifier.retroTabBaseline(): Modifier = drawBehind {
    val stroke = 1.dp.toPx()
    drawRect(
        RetroTabPageBorder,
        topLeft = Offset(0f, size.height - stroke),
        size = Size(size.width, stroke),
    )
}

/**
 * The retro "busy" progress bar: a short train of green blocks crossing a white track. [phase]
 * returns a value from 0 to 1 for one crossing and is read inside draw to avoid recomposition.
 */
@Composable
internal fun RetroMarquee(phase: () -> Float, modifier: Modifier = Modifier) {
    Spacer(
        modifier
            .size(width = 46.dp, height = 11.dp)
            .clip(RetroMarqueeShape)
            .background(Color.White)
            .border(1.dp, RetroProgressBorder, RetroMarqueeShape)
            .drawWithCache {
                val inset = 2.dp.toPx()
                val block = 5.dp.toPx()
                val gap = 1.5.dp.toPx()
                val train = 3 * block + 2 * gap
                val bands = RetroProgressBands.compile(inset, size.height - 2 * inset)
                onDrawBehind {
                    // Offset so phase 0 (used when system animations are disabled) centers the
                    // blocks inside the track instead of hiding them off the left edge.
                    val shiftedPhase = (phase() + 0.45f) % 1f
                    val start = -train + (size.width + train) * shiftedPhase
                    for (i in 0..2) {
                        val left = start + i * (block + gap)
                        val from = left.coerceAtLeast(inset)
                        val to = (left + block).coerceAtMost(size.width - inset)
                        if (to > from) {
                            bands.draw(this, left = from, width = to - from)
                        }
                    }
                }
            },
    )
}

/**
 * A backdrop in the spirit of an old desktop wallpaper: a deep blue sky with crisp layered cumulus
 * clouds over rolling green hills, finished with a subtle left/bottom contrast scrim so hero copy
 * stays readable.
 */
@Composable
internal fun RetroHillBackdrop(modifier: Modifier = Modifier) {
    Spacer(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val skyBrush = Brush.verticalGradient(RetroSkyColors)
            val farHillBrush =
                Brush.verticalGradient(RetroFarHillColors, startY = h * 0.6f, endY = h)
            val nearHillBrush =
                Brush.verticalGradient(RetroNearHillColors, startY = h * 0.58f, endY = h)
            val farHill =
                Path().apply {
                    moveTo(0f, h * 0.78f)
                    cubicTo(w * 0.25f, h * 0.60f, w * 0.55f, h * 0.66f, w, h * 0.86f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val nearHill =
                Path().apply {
                    moveTo(0f, h * 0.96f)
                    cubicTo(w * 0.35f, h * 0.86f, w * 0.65f, h * 0.62f, w, h * 0.58f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val leftScrim =
                Brush.horizontalGradient(
                    colors = listOf(RetroHeroNavyScrim, Color.Transparent),
                    startX = 0f,
                    endX = w * 0.80f,
                )
            val bottomScrim =
                Brush.verticalGradient(
                    colors = listOf(Color.Transparent, RetroHeroForestScrim),
                    startY = h * 0.36f,
                    endY = h,
                )
            onDrawBehind {
                drawRect(skyBrush)
                // Crisp layered cumulus bank on the right sky.
                drawLunaCloud(
                    cx = w * 0.72f,
                    cy = h * 0.25f,
                    scale = h * 0.14f,
                    alpha = 0.90f,
                )
                // Smaller distant cumulus puff tucked right of the main bank, clear of the badge.
                drawLunaCloud(
                    cx = w * 0.89f,
                    cy = h * 0.40f,
                    scale = h * 0.085f,
                    alpha = 0.78f,
                )
                drawPath(farHill, farHillBrush)
                drawPath(nearHill, nearHillBrush)
                drawRect(leftScrim)
                drawRect(bottomScrim)
            }
        },
    )
}

private fun DrawScope.drawLunaCloud(
    cx: Float,
    cy: Float,
    scale: Float,
    alpha: Float,
) {
    val shade = RetroCloudShade.copy(alpha = alpha * 0.78f)
    val body = RetroCloudHighlight.copy(alpha = alpha)
    // Soft blue-tinted underside base giving the cloud crisp volume against the sky.
    drawOval(
        color = shade,
        topLeft = Offset(cx - scale * 1.15f, cy - scale * 0.06f),
        size = Size(scale * 2.30f, scale * 0.62f),
    )
    // Layered white cumulus puffs sitting just above the shaded underside.
    drawCircle(
        color = body,
        radius = scale * 0.44f,
        center = Offset(cx - scale * 0.68f, cy + scale * 0.04f),
    )
    drawCircle(
        color = body,
        radius = scale * 0.62f,
        center = Offset(cx - scale * 0.18f, cy - scale * 0.18f),
    )
    drawCircle(
        color = body,
        radius = scale * 0.56f,
        center = Offset(cx + scale * 0.36f, cy - scale * 0.12f),
    )
    drawCircle(
        color = body,
        radius = scale * 0.38f,
        center = Offset(cx + scale * 0.78f, cy + scale * 0.06f),
    )
    drawOval(
        color = body,
        topLeft = Offset(cx - scale * 1.05f, cy - scale * 0.10f),
        size = Size(scale * 2.10f, scale * 0.50f),
    )
}
