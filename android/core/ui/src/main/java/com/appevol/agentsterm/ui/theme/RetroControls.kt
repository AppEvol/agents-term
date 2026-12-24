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
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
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
import kotlin.random.Random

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

private val RetroCloudShade = Color(0xFFB4D0F2)
private val RetroCloudHighlight = Color(0xFFFDFEFF)
private val RetroHeroNavyScrim = Color(0x8C0A246A)
private val RetroHeroForestScrim = Color(0xC20B3312)
private const val RETRO_GRASS_SEED = 2001
private const val RETRO_GRASS_BLADES = 240

/** The soft drop shadow that lifts the hero's white copy off the scenery. */
internal val RetroHeroTextShadow =
    Shadow(color = Color(0xCC08204F), offset = Offset(1f, 2f), blurRadius = 5f)
private val RetroRadioDotHighlight = Color(0xFF7BE47D)

/**
 * The bevel just inside the 1dp border of a raised retro control: a 1dp line that turns from
 * [light] at the top to [shade] at the bottom. Swap the two for a control that is pressed in.
 * [corner] is the radius of the control itself.
 */
internal fun Modifier.retroBevel(
    corner: Dp,
    light: Color = RetroBevelLight,
    shade: Color = RetroBevelShade,
): Modifier = drawWithCache {
    val line = 1.dp.toPx()
    val inset = line * 1.5f
    val brush = Brush.verticalGradient(listOf(light, shade))
    val topLeft = Offset(inset, inset)
    val bevelSize =
        Size(
            (size.width - 2 * inset).coerceAtLeast(0f),
            (size.height - 2 * inset).coerceAtLeast(0f),
        )
    val radius = CornerRadius((corner.toPx() - inset).coerceAtLeast(0f))
    val stroke = Stroke(line)
    onDrawBehind { drawRoundRect(brush, topLeft, bevelSize, radius, style = stroke) }
}

/** The shade a text box's top and left edges cast into its white well. */
internal fun Modifier.retroFieldWell(enabled: Boolean): Modifier =
    if (!enabled) this
    else
        drawBehind {
            val edge = 1.dp.toPx()
            val depth = 1.5.dp.toPx()
            drawRect(RetroFieldShade, Offset(edge, edge), Size(size.width - 2 * edge, depth))
            drawRect(RetroFieldShade, Offset(edge, edge), Size(depth, size.height - 2 * edge))
        }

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
                    if (selected) {
                        Modifier.background(RetroSelectionSoft)
                            .retroBevel(3.dp, RetroSunkenShade, RetroSelectionSoft)
                    } else {
                        Modifier.background(RetroButtonFaceBands).retroBevel(3.dp)
                    },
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
                        Modifier.background(RetroStartBands)
                            .retroBevel(8.dp, RetroStartBevelLight, RetroStartBevelShade)
                            .drawBehind {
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
                .then(
                    if (enabled && !isDefault && !pressed) Modifier.retroBevel(3.dp) else Modifier,
                )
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
 * A backdrop in the spirit of an old desktop wallpaper: cumulus clouds in a blue sky that pales
 * toward a hazy ridge, over rolling hills with the sun on their right shoulder. The left and bottom
 * are shaded so the hero copy stays readable.
 */
@Composable
internal fun RetroHillBackdrop(modifier: Modifier = Modifier) {
    Spacer(
        modifier.drawWithCache {
            val w = size.width
            val h = size.height
            val skyBrush = Brush.verticalGradient(RetroSkyColors, startY = 0f, endY = h * 0.78f)
            val ridgeBrush =
                Brush.verticalGradient(RetroRidgeColors, startY = h * 0.52f, endY = h * 0.74f)
            val farHillBrush =
                Brush.verticalGradient(RetroFarHillColors, startY = h * 0.6f, endY = h)
            val nearHillBrush =
                Brush.verticalGradient(RetroNearHillColors, startY = h * 0.58f, endY = h)
            val ridge =
                Path().apply {
                    moveTo(0f, h * 0.66f)
                    cubicTo(w * 0.16f, h * 0.56f, w * 0.28f, h * 0.60f, w * 0.42f, h * 0.62f)
                    cubicTo(w * 0.58f, h * 0.52f, w * 0.70f, h * 0.50f, w * 0.80f, h * 0.55f)
                    cubicTo(w * 0.88f, h * 0.51f, w * 0.95f, h * 0.50f, w, h * 0.52f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val farHill =
                Path().apply {
                    moveTo(0f, h * 0.76f)
                    cubicTo(w * 0.25f, h * 0.58f, w * 0.55f, h * 0.60f, w, h * 0.84f)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val crest =
                Path().apply {
                    moveTo(0f, h * 0.96f)
                    cubicTo(w * 0.35f, h * 0.88f, w * 0.62f, h * 0.62f, w, h * 0.60f)
                }
            val nearHill =
                Path().apply {
                    addPath(crest)
                    lineTo(w, h)
                    lineTo(0f, h)
                    close()
                }
            val crestStroke = Stroke(1.5.dp.toPx())
            val crestBrush =
                Brush.horizontalGradient(
                    listOf(Color.Transparent, RetroHillSunlight.copy(alpha = 0.8f)),
                    startX = w * 0.45f,
                    endX = w,
                )
            val sunlight =
                Brush.radialGradient(
                    listOf(RetroHillSunlight.copy(alpha = 0.55f), Color.Transparent),
                    center = Offset(w * 0.92f, h * 0.60f),
                    radius = (w * 0.30f).coerceAtLeast(1f),
                )
            val grass = retroGrass(w, h)
            val grassStroke = Stroke(1.dp.toPx(), cap = StrokeCap.Round)
            val clouds =
                listOf(
                    RetroCloud(cx = w * 0.76f, base = h * 0.32f, scale = h * 0.17f, alpha = 1f),
                    RetroCloud(cx = w * 0.95f, base = h * 0.43f, scale = h * 0.10f, alpha = 0.9f),
                    RetroCloud(cx = w * 0.57f, base = h * 0.46f, scale = h * 0.06f, alpha = 0.6f),
                )
            val leftScrim =
                Brush.horizontalGradient(
                    colors = listOf(RetroHeroNavyScrim, Color.Transparent),
                    startX = 0f,
                    endX = w * 0.75f,
                )
            // Shades the copy's corner only, so the sunlit shoulder on the right stays bright.
            val copyScrim =
                Brush.radialGradient(
                    colors =
                        listOf(
                            RetroHeroForestScrim,
                            RetroHeroForestScrim.copy(alpha = 0.62f),
                            Color.Transparent,
                        ),
                    center = Offset(w * 0.36f, h * 1.05f),
                    radius = (w * 0.70f).coerceAtLeast(1f),
                )
            onDrawBehind {
                drawRect(skyBrush)
                for (i in clouds.indices) clouds[i].draw(this)
                drawPath(ridge, ridgeBrush)
                drawPath(farHill, farHillBrush)
                drawPath(nearHill, nearHillBrush)
                drawPath(nearHill, sunlight)
                drawPath(grass, RetroHillShadow.copy(alpha = 0.17f), style = grassStroke)
                drawPath(crest, crestBrush, style = crestStroke)
                drawRect(leftScrim)
                drawPath(ridge, copyScrim)
            }
        },
    )
}

/** Short blades of grass scattered over the near hill, longer toward the viewer. */
private fun retroGrass(w: Float, h: Float): Path {
    val random = Random(RETRO_GRASS_SEED)
    return Path().apply {
        repeat(RETRO_GRASS_BLADES) {
            val across = 0.40f + 0.60f * random.nextFloat()
            val x = w * across
            // Stays below the crest, which climbs to the right.
            val top = h * (0.90f - 0.27f * ((across - 0.40f) / 0.60f).coerceAtMost(1f))
            val depth = random.nextFloat()
            val y = top + (h - top) * depth
            val length = h * (0.010f + 0.016f * depth)
            moveTo(x, y)
            lineTo(x + length * (random.nextFloat() - 0.4f), y - length)
        }
    }
}

/**
 * A cumulus cloud standing on a flat [base]: one solid outline shaded blue toward its underside,
 * with brighter puffs in front.
 */
internal class RetroCloud(
    cx: Float,
    base: Float,
    scale: Float,
    private val alpha: Float,
) {
    private val body =
        Path().apply {
            puff(cx - scale * 1.05f, base - scale * 0.26f, scale * 0.26f)
            puff(cx - scale * 0.62f, base - scale * 0.46f, scale * 0.46f)
            puff(cx - scale * 0.05f, base - scale * 0.78f, scale * 0.58f)
            puff(cx + scale * 0.52f, base - scale * 0.54f, scale * 0.48f)
            puff(cx + scale * 1.02f, base - scale * 0.30f, scale * 0.30f)
            addRoundRect(
                RoundRect(
                    left = cx - scale * 1.31f,
                    top = base - scale * 0.52f,
                    right = cx + scale * 1.32f,
                    bottom = base,
                    cornerRadius = CornerRadius(scale * 0.26f),
                ),
            )
        }
    private val front =
        Path().apply {
            puff(cx - scale * 0.66f, base - scale * 0.56f, scale * 0.30f)
            puff(cx - scale * 0.10f, base - scale * 0.92f, scale * 0.40f)
            puff(cx + scale * 0.48f, base - scale * 0.66f, scale * 0.31f)
        }
    private val bodyBrush =
        Brush.verticalGradient(
            listOf(RetroCloudHighlight, RetroCloudShade),
            startY = base - scale * 1.0f,
            endY = base,
        )
    private val frontBrush =
        Brush.verticalGradient(
            listOf(Color.White, Color.White.copy(alpha = 0f)),
            startY = base - scale * 1.2f,
            endY = base - scale * 0.35f,
        )

    fun draw(scope: DrawScope) {
        scope.drawPath(body, bodyBrush, alpha = alpha)
        scope.drawPath(front, frontBrush, alpha = alpha)
    }

    private fun Path.puff(x: Float, y: Float, radius: Float) {
        addOval(Rect(center = Offset(x, y), radius = radius))
    }
}
