package com.appevol.agentsterm.ui.theme

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.random.Random

/*
 * The Cyberpunk theme's Neo-Tokyo HUD artistry: obsidian-indigo screens with whisper-soft margin
 * PCB circuit traces, stepped neon cyan-to-magenta title bar trim, chamfered octagonal HUD frames
 * with glowing corner brackets and hatch ticks for what matters most, quieter slate frames for the
 * rest, and chamfered switches and radio buttons. The Connect hero's city is in CyberpunkHero.kt.
 * Everything is drawn from fixed seeds so it scales cleanly at every density and
 * stays deterministic in golden tests. All paths, brushes, strokes, and random layouts are cached
 * inside drawWithCache so redraws allocate nothing and ambient glows draw as bounded circles.
 */

internal val CyberpunkMaxCut: Dp = 10.dp

private const val CIRCUIT_SEED = 2077
private val CircuitFieldHeight = 1000.dp

private class CachedCircuitTrace(
    val path: Path,
    val end: Offset,
    val color: Color,
    val nodeCoreColor: Color,
)

private class CachedCrosshair(
    val hStart: Offset,
    val hEnd: Offset,
    val vStart: Offset,
    val vEnd: Offset,
    val color: Color,
)

private class CachedSegment(val start: Offset, val end: Offset)

internal class CyberGlow(val center: Offset, val radius: Float, val brush: Brush)

private class CachedCyberTitleBar(
    val neonBrush: Brush,
    val steppedPath: Path,
    val haloStroke: Stroke,
    val coreStroke: Stroke,
    val leftTab: Path,
    val hatches: Array<CachedSegment>,
    val hatchStroke: Float,
    val dotRadius: Float,
    val dots: Array<Offset>,
)

internal fun buildRadialGlow(color: Color, alpha: Float, center: Offset, radius: Float): CyberGlow {
    val safeRadius = radius.coerceAtLeast(1f)
    return CyberGlow(
        center = center,
        radius = safeRadius,
        brush =
            Brush.radialGradient(
                listOf(color.copy(alpha = alpha), Color.Transparent),
                center,
                safeRadius,
            ),
    )
}

/**
 * Obsidian-indigo screen backdrop with whisper-soft cyan/magenta edge atmosphere, faint PCB circuit
 * traces along the outer margins, and subtle HUD crosshair ticks.
 */
internal fun Modifier.cyberpunkBackdrop(
    background: Color,
    texture: CyberCircuitTexture,
): Modifier = drawWithCache {
    val width = size.width
    val fieldHeight = CircuitFieldHeight.toPx()
    val traceStrokePx = 1.dp.toPx()
    val traceStroke = Stroke(traceStrokePx, cap = StrokeCap.Square, join = StrokeJoin.Miter)
    val nodeStroke = Stroke(traceStrokePx)
    val nodeRadius = 2.dp.toPx()
    val nodeCoreRadius = nodeRadius * 0.45f
    val traces = buildCachedMarginTraces(width, fieldHeight, texture)
    val crosshairs = buildCachedCrosshairs(width, fieldHeight, texture.tick, density)
    val baseGradient =
        Brush.verticalGradient(
            listOf(background, CyberpunkSurface, background),
            startY = 0f,
            endY = fieldHeight,
        )
    val topLeftGlow =
        buildRadialGlow(
            texture.primaryGlow,
            0.06f,
            Offset(width * 0.08f, width * 0.28f),
            width * 0.72f,
        )
    val midRightGlow =
        buildRadialGlow(
            texture.secondaryGlow,
            0.055f,
            Offset(width * 0.94f, width * 0.92f),
            width * 0.75f,
        )
    val lowerLeftGlow =
        buildRadialGlow(
            texture.primaryGlow,
            0.045f,
            Offset(width * 0.06f, width * 1.65f),
            width * 0.68f,
        )
    onDrawBehind {
        drawRect(baseGradient)
        clipRect {
            drawCircle(topLeftGlow.brush, topLeftGlow.radius, topLeftGlow.center)
            drawCircle(midRightGlow.brush, midRightGlow.radius, midRightGlow.center)
            drawCircle(lowerLeftGlow.brush, lowerLeftGlow.radius, lowerLeftGlow.center)
            for (i in traces.indices) {
                val trace = traces[i]
                drawPath(trace.path, trace.color, style = traceStroke)
                drawCircle(trace.color, nodeRadius, trace.end, style = nodeStroke)
                drawCircle(trace.nodeCoreColor, nodeCoreRadius, trace.end)
            }
            for (i in crosshairs.indices) {
                val cross = crosshairs[i]
                drawLine(cross.color, cross.hStart, cross.hEnd, traceStrokePx)
                drawLine(cross.color, cross.vStart, cross.vEnd, traceStrokePx)
            }
        }
    }
}

private fun buildCachedMarginTraces(
    width: Float,
    fieldHeight: Float,
    texture: CyberCircuitTexture,
): Array<CachedCircuitTrace> {
    val random = Random(CIRCUIT_SEED)
    val marginWidth = width * 0.24f
    val count = 14
    return Array(count) { i ->
        val rightSide = i % 2 == 1
        val startX = if (rightSide) width + 2f else -2f
        val dir = if (rightSide) -1f else 1f
        val y0 = (i + 0.35f) * (fieldHeight / count) + (random.nextFloat() - 0.5f) * 28f
        val seg1 = marginWidth * (0.28f + random.nextFloat() * 0.36f)
        val diag = marginWidth * (0.14f + random.nextFloat() * 0.16f)
        val dySign = if (random.nextBoolean()) 1f else -1f
        val seg2 = marginWidth * (0.18f + random.nextFloat() * 0.25f)
        val p1x = startX + dir * seg1
        val p2x = p1x + dir * diag
        val p2y = y0 + dySign * diag
        val end = Offset(p2x + dir * seg2, p2y)
        val path =
            Path().apply {
                moveTo(startX, y0)
                lineTo(p1x, y0)
                lineTo(p2x, p2y)
                lineTo(end.x, end.y)
            }
        val alpha = 0.12f + random.nextFloat() * 0.08f
        val color =
            if (i % 3 == 0) texture.primaryGlow.copy(alpha = alpha * 0.85f)
            else texture.trace.copy(alpha = alpha * 1.45f)
        CachedCircuitTrace(path, end, color, color.copy(alpha = color.alpha * 0.55f))
    }
}

private fun buildCachedCrosshairs(
    width: Float,
    fieldHeight: Float,
    tickColor: Color,
    pxPerDp: Float,
): Array<CachedCrosshair> {
    val random = Random(CIRCUIT_SEED + 7)
    val count = 10
    return Array(count) { i ->
        val rightSide = i % 2 == 0
        val x =
            if (rightSide) width * (0.86f + random.nextFloat() * 0.11f)
            else width * (0.03f + random.nextFloat() * 0.11f)
        val y = (i + 0.5f) * (fieldHeight / count)
        val half = (1.5f + random.nextFloat() * 1.25f) * pxPerDp
        val alpha = 0.14f + random.nextFloat() * 0.08f
        CachedCrosshair(
            hStart = Offset(x - half, y),
            hEnd = Offset(x + half, y),
            vStart = Offset(x, y - half),
            vEnd = Offset(x, y + half),
            color = tickColor.copy(alpha = alpha),
        )
    }
}

private fun Density.buildCyberTitleBar(w: Float, h: Float, trim: CyberTrim): CachedCyberTitleBar {
    val stepY = h - 3.dp.toPx()
    val riseY = h - 8.dp.toPx()
    val leftTabEnd = w * 0.16f
    val stepRiseStart = w * 0.72f
    val stepRiseEnd = w * 0.75f
    val steppedPath =
        Path().apply {
            moveTo(0f, stepY)
            lineTo(stepRiseStart, stepY)
            lineTo(stepRiseEnd, riseY)
            lineTo(w, riseY)
        }
    val leftTab =
        Path().apply {
            moveTo(0f, stepY - 1.dp.toPx())
            lineTo(leftTabEnd, stepY - 1.dp.toPx())
            lineTo(leftTabEnd - 5.dp.toPx(), h)
            lineTo(0f, h)
            close()
        }
    val hatchTop = riseY + 2.5.dp.toPx()
    val hatchBottom = h - 1.dp.toPx()
    val hatchStart = stepRiseEnd + 4.dp.toPx()
    val hatchStep = 4.dp.toPx()
    val hatchSkew = 2.5.dp.toPx()
    val hatches =
        Array(6) { i ->
            val x = hatchStart + i * hatchStep
            CachedSegment(Offset(x + hatchSkew, hatchTop), Offset(x, hatchBottom))
        }
    return CachedCyberTitleBar(
        neonBrush = Brush.horizontalGradient(listOf(trim.primaryNeon, trim.secondaryNeon)),
        steppedPath = steppedPath,
        haloStroke = Stroke(5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
        coreStroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter),
        leftTab = leftTab,
        hatches = hatches,
        hatchStroke = 1.dp.toPx(),
        dotRadius = 1.6.dp.toPx(),
        dots =
            arrayOf(
                Offset(leftTabEnd + 36.dp.toPx(), h - 1.5.dp.toPx()),
                Offset(w - 14.dp.toPx(), h - 3.dp.toPx()),
            ),
    )
}

/**
 * Draws the stepped neon cyan-to-magenta HUD bar trim along the bottom of a title bar, or a subtle
 * ambient cyber glow inside a drawer VM header card when [trim.subtle] is true.
 */
internal fun Modifier.cyberpunkBar(trim: CyberTrim): Modifier = drawWithCache {
    if (trim.subtle) {
        val topGlow =
            Brush.horizontalGradient(
                listOf(
                    trim.primaryNeon.copy(alpha = 0.08f),
                    Color.Transparent,
                    trim.secondaryNeon.copy(alpha = 0.08f),
                ),
            )
        onDrawWithContent {
            drawContent()
            drawRect(topGlow, Offset.Zero, size)
        }
    } else {
        val bar = buildCyberTitleBar(size.width, size.height, trim)
        val hatchColor = trim.secondaryNeon.copy(alpha = 0.55f)
        onDrawWithContent {
            drawContent()
            drawPath(bar.steppedPath, bar.neonBrush, alpha = 0.24f, style = bar.haloStroke)
            drawPath(bar.steppedPath, bar.neonBrush, alpha = 0.95f, style = bar.coreStroke)
            drawPath(bar.leftTab, trim.primaryNeon)
            for (i in bar.hatches.indices) {
                drawLine(hatchColor, bar.hatches[i].start, bar.hatches[i].end, bar.hatchStroke)
            }
            drawCircle(trim.tickAccent, bar.dotRadius, bar.dots[0])
            drawCircle(trim.tickAccent, bar.dotRadius, bar.dots[1])
        }
    }
}

private fun buildHudCornerBrackets(
    w: Float,
    h: Float,
    inset: Float,
    cut: Float,
    density: Density,
): Array<Path> =
    with(density) {
        val armH = (w * 0.10f).coerceIn(10.dp.toPx(), 26.dp.toPx())
        val armV = (h * 0.20f).coerceIn(10.dp.toPx(), 24.dp.toPx())
        val tl =
            Path().apply {
                moveTo(inset, inset + cut + armV)
                lineTo(inset, inset + cut)
                lineTo(inset + cut, inset)
                lineTo(inset + cut + armH, inset)
            }
        val bl =
            Path().apply {
                moveTo(inset, h - inset - cut - armV * 0.7f)
                lineTo(inset, h - inset - cut)
                lineTo(inset + cut, h - inset)
                lineTo(inset + cut + armH, h - inset)
            }
        val tr =
            Path().apply {
                moveTo(w - inset - cut - armH, inset)
                lineTo(w - inset - cut, inset)
                lineTo(w - inset, inset + cut)
                lineTo(w - inset, inset + cut + armV * 0.7f)
            }
        val br =
            Path().apply {
                moveTo(w - inset, h - inset - cut - armV)
                lineTo(w - inset, h - inset - cut)
                lineTo(w - inset - cut, h - inset)
                lineTo(w - inset - cut - armH, h - inset)
            }
        arrayOf(tl, bl, tr, br)
    }

private fun buildHudFrameTicks(
    w: Float,
    h: Float,
    inset: Float,
    cut: Float,
    density: Density,
): Array<CachedSegment> =
    with(density) {
        val hatchStart = inset + cut + 28.dp.toPx()
        val hatchStep = 4.dp.toPx()
        val hatchLen = 3.5.dp.toPx()
        val hatchSkew = 2.dp.toPx()
        val brStart = w - inset - cut - 48.dp.toPx()
        val topY = inset + 1.5.dp.toPx()
        val botY = h - inset - 1.5.dp.toPx()
        Array(10) { i ->
            if (i < 5) {
                val x = hatchStart + i * hatchStep
                CachedSegment(Offset(x + hatchSkew, topY), Offset(x, topY + hatchLen))
            } else {
                val x = brStart + (i - 5) * hatchStep
                CachedSegment(Offset(x + hatchSkew, botY - hatchLen), Offset(x, botY))
            }
        }
    }

private fun chamferedRectPath(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    cut: Float,
): Path =
    Path().apply {
        moveTo(left + cut, top)
        lineTo(right - cut, top)
        lineTo(right, top + cut)
        lineTo(right, bottom - cut)
        lineTo(right - cut, bottom)
        lineTo(left + cut, bottom)
        lineTo(left, bottom - cut)
        lineTo(left, top + cut)
        close()
    }

/**
 * Draws the signature chamfered Cyberpunk HUD frame around the one thing on a screen that should
 * stand out (the hero, a dialog, the selected row): a crisp octagonal cyan-to-magenta hairline in a
 * soft neon halo, thick corner brackets, and optional side bars, hatch ticks and crosshairs.
 * Everything else takes [cyberpunkQuietFrame].
 */
internal fun Modifier.cyberpunkHudFrame(
    cut: Dp = 10.dp,
    accentStart: Color = CyberpunkNeonCyan,
    accentEnd: Color = CyberpunkNeonMagenta,
    showTicks: Boolean = true,
): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val cutPx = cut.toPx().coerceAtMost(size.minDimension * 0.25f)
    val inset = 1.dp.toPx()
    val framePath = chamferedRectPath(inset, inset, w - inset, h - inset, cutPx)
    val gradBrush = Brush.horizontalGradient(listOf(accentStart, accentEnd))
    val wideHaloStroke = Stroke(9.dp.toPx(), join = StrokeJoin.Miter)
    val haloStroke = Stroke(4.dp.toPx(), join = StrokeJoin.Miter)
    val coreStroke = Stroke(1.25.dp.toPx(), join = StrokeJoin.Miter)
    val bracketStroke = Stroke(2.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    val brackets = buildHudCornerBrackets(w, h, inset, cutPx, this)
    val hasTicks = showTicks && w > 120.dp.toPx() && h > 72.dp.toPx()
    val ticks = if (hasTicks) buildHudFrameTicks(w, h, inset, cutPx, this) else emptyArray()
    val tickStrokePx = 1.dp.toPx()
    val startTickColor = accentStart.copy(alpha = 0.65f)
    val endTickColor = accentEnd.copy(alpha = 0.65f)
    val sideBarPx = 3.5.dp.toPx()
    val sideBarTop = h * 0.40f
    val sideBarBottom = h * 0.62f
    val leftBarX = inset + sideBarPx * 0.5f
    val rightBarX = w - leftBarX
    onDrawWithContent {
        drawContent()
        drawPath(framePath, gradBrush, alpha = 0.05f, style = wideHaloStroke)
        drawPath(framePath, gradBrush, alpha = 0.18f, style = haloStroke)
        drawPath(framePath, gradBrush, alpha = 0.88f, style = coreStroke)
        drawPath(brackets[0], accentStart, style = bracketStroke)
        drawPath(brackets[1], accentStart, style = bracketStroke)
        drawPath(brackets[2], accentEnd, style = bracketStroke)
        drawPath(brackets[3], accentEnd, style = bracketStroke)
        if (hasTicks) {
            for (i in 0 until 5) {
                drawLine(startTickColor, ticks[i].start, ticks[i].end, tickStrokePx)
            }
            for (i in 5 until 10) {
                drawLine(endTickColor, ticks[i].start, ticks[i].end, tickStrokePx)
            }
            drawLine(
                accentStart,
                Offset(leftBarX, sideBarTop),
                Offset(leftBarX, sideBarBottom),
                sideBarPx,
            )
            drawLine(
                accentEnd,
                Offset(rightBarX, sideBarTop),
                Offset(rightBarX, sideBarBottom),
                sideBarPx,
            )
        }
    }
}

/**
 * The HUD frame of a panel that is always there (the connection header, a task summary, a setup
 * card): a slate hairline without any glow, and dimmed cyan and magenta brackets on two opposite
 * corners. It keeps the theme's geometry and leaves the neon to [cyberpunkHudFrame].
 */
internal fun Modifier.cyberpunkQuietFrame(cut: Dp = CyberpunkMaxCut): Modifier = drawWithCache {
    val w = size.width
    val h = size.height
    val cutPx = cut.toPx().coerceAtMost(size.minDimension * 0.25f)
    val inset = 0.5.dp.toPx()
    val framePath = chamferedRectPath(inset, inset, w - inset, h - inset, cutPx)
    val lineStroke = Stroke(1.dp.toPx(), join = StrokeJoin.Miter)
    val bracketStroke = Stroke(1.5.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    val brackets = buildHudCornerBrackets(w, h, 0.75.dp.toPx(), cutPx, this)
    onDrawWithContent {
        drawContent()
        drawPath(framePath, CyberpunkQuietLine, style = lineStroke)
        drawPath(brackets[0], CyberpunkNeonCyan, alpha = 0.62f, style = bracketStroke)
        drawPath(brackets[3], CyberpunkNeonMagenta, alpha = 0.62f, style = bracketStroke)
    }
}

private val SwitchWidth = 52.dp
private val SwitchHeight = 32.dp
private val SwitchThumb = 20.dp
private val SwitchCut = 8.dp

/**
 * An on/off switch cut like the rest of the HUD: a chamfered track with a chamfered thumb that
 * lights up in cyan when it is on. It takes the same room and the same taps as Material's switch.
 */
@Composable
internal fun CyberpunkSwitch(
    checked: Boolean,
    onCheckedChange: ((Boolean) -> Unit)?,
    modifier: Modifier,
    enabled: Boolean,
) {
    val interaction = remember { MutableInteractionSource() }
    val position = animateFloatAsState(if (checked) 1f else 0f, label = "cyber_switch_thumb")
    val toggle =
        if (onCheckedChange != null) {
            Modifier.minimumInteractiveComponentSize()
                .toggleable(
                    value = checked,
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Switch,
                    onValueChange = onCheckedChange,
                )
        } else {
            Modifier
        }
    val track =
        when {
            checked && enabled -> CyberpunkSwitchTrackOn
            else -> CyberpunkSurfaceContainerHigh
        }
    val edge =
        when {
            !enabled -> CyberpunkOutlineVariant
            checked -> CyberpunkNeonCyan
            else -> CyberpunkInkFaint
        }
    val thumb =
        when {
            !enabled -> CyberpunkOutline
            checked -> CyberpunkNeonCyan
            else -> CyberpunkInkFaint
        }
    Spacer(
        modifier
            .then(toggle)
            .wrapContentSize(Alignment.Center)
            .requiredSize(SwitchWidth, SwitchHeight)
            .clip(CutCornerShape(SwitchCut))
            .indication(interaction, ripple())
            .drawWithCache {
                val strokePx = 1.5.dp.toPx()
                val inset = strokePx * 0.5f
                val trackPath =
                    chamferedRectPath(
                        inset,
                        inset,
                        size.width - inset,
                        size.height - inset,
                        SwitchCut.toPx() - inset,
                    )
                val thumbPx = SwitchThumb.toPx()
                val gap = (size.height - thumbPx) * 0.5f
                val thumbPath =
                    chamferedRectPath(gap, gap, gap + thumbPx, gap + thumbPx, 5.dp.toPx())
                val travel = size.width - thumbPx - 2f * gap
                val trackStroke = Stroke(strokePx, join = StrokeJoin.Miter)
                val glowStroke = Stroke(5.dp.toPx(), join = StrokeJoin.Miter)
                onDrawBehind {
                    drawPath(trackPath, track)
                    drawPath(trackPath, edge, style = trackStroke)
                    translate(left = travel * position.value) {
                        if (checked && enabled) {
                            drawPath(thumbPath, thumb, alpha = 0.22f, style = glowStroke)
                        }
                        drawPath(thumbPath, thumb)
                    }
                }
            },
    )
}

/** A radio button as a chamfered ring, with a lit chamfered core while [selected]. */
@Composable
internal fun CyberpunkRadioIndicator(selected: Boolean, modifier: Modifier) {
    val color = if (selected) CyberpunkNeonCyan else CyberpunkInkFaint
    Spacer(
        modifier.wrapContentSize(Alignment.Center).requiredSize(24.dp).drawWithCache {
            val ringInset = 3.dp.toPx()
            val coreInset = 7.5.dp.toPx()
            val end = size.width
            val ring =
                chamferedRectPath(
                    ringInset,
                    ringInset,
                    end - ringInset,
                    end - ringInset,
                    5.dp.toPx(),
                )
            val core =
                chamferedRectPath(
                    coreInset,
                    coreInset,
                    end - coreInset,
                    end - coreInset,
                    2.5.dp.toPx(),
                )
            val ringStroke = Stroke(2.dp.toPx(), join = StrokeJoin.Miter)
            onDrawBehind {
                drawPath(ring, color, style = ringStroke)
                if (selected) drawPath(core, color)
            }
        },
    )
}
