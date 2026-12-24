package com.appevol.agentsterm.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.pow
import kotlin.random.Random

/*
 * What a screen is painted on: the theme's background color under whatever its
 * `ChromeStyle.backdrop` says. That is nothing more (`Backdrop.Plain`), faint columns of falling
 * code (`Backdrop.CodeRain`), an aged comic page (`Backdrop.Paper`), a workshop wall
 * (`Backdrop.Gearwork`) or cyberpunk circuits (`Backdrop.CyberCircuit`). Put `screenBackdrop` on a screen's
 * `Scaffold` and make the scaffold's own container transparent.
 */

/** Plain ASCII: hex digits and the symbols of source code. */
internal const val RAIN_GLYPHS = "0123456789abcdef<>{}[]()/\\=+*#$%&|;:"
private val RainColumnSpacing = 22.dp
private val RainGlyphSize = 12.sp
private val RainLineHeight = 15.sp

/**
 * Streams are laid out over this height whatever the screen's, so they stay put when the keyboard
 * opens.
 */
private val RainFieldHeight = 1000.dp

/** Text is read on top of the rain, so even the head of a stream is faint. */
private const val RAIN_HEAD_ALPHA = 0.18f

/** How much of that is left in the middle of the screen, where labels sit right on the backdrop. */
private const val RAIN_CENTER_ALPHA = 0.35f
private const val RAIN_SEED = 1999
private const val RAIN_COLUMN_CHANCE = 0.85f
private const val RAIN_MIN_LENGTH = 5
private const val RAIN_MAX_LENGTH = 22
private const val RAIN_MAX_STREAMS = 3

private class RainStream(val layout: TextLayoutResult, val topLeft: Offset, val alpha: Float)

/**
 * Controls whether continuous ambient backdrop animations run in this subtree. Defaults to `true`
 * so animations run normally unless a host (such as a closed modal drawer) pauses them.
 */
val LocalBackdropAnimationsEnabled = compositionLocalOf { true }

/** The current theme's [Backdrop], over its background color. */
@Composable
fun Modifier.screenBackdrop(): Modifier {
    val background = MaterialTheme.colorScheme.background
    return when (val backdrop = AppTheme.chrome.backdrop) {
        Backdrop.Plain -> background(background)
        is Backdrop.CodeRain -> codeRainBackdrop(background, backdrop.color)
        is Backdrop.Paper -> paperTexture(background, backdrop.texture)
        is Backdrop.Gearwork -> gearworkBackdrop(background, backdrop.texture)
        is Backdrop.CyberCircuit -> cyberpunkBackdrop(background, backdrop.texture)
        is Backdrop.Snowfall -> snowfallBackdrop(background, backdrop.texture)
        is Backdrop.Botanical -> botanicalBackdrop(background, backdrop.texture)
        is Backdrop.HalftoneJellyfish -> halftoneJellyfishBackdrop(background, backdrop.texture)
    }
}

/** [background] under faint, still columns of falling code in [rain]. */
@Composable
private fun Modifier.codeRainBackdrop(background: Color, rain: Color): Modifier {
    val measurer = rememberTextMeasurer()
    // Each stream fades from nothing at its tail to its brightest at the head, lowest glyph.
    val fade =
        remember(rain) {
            Brush.verticalGradient(listOf(Color.Transparent, rain.copy(alpha = RAIN_HEAD_ALPHA)))
        }
    return background(background).drawWithCache {
        val streams = rainStreams(measurer, this, size.width)
        onDrawBehind {
            clipRect {
                for (stream in streams) {
                    drawText(stream.layout, fade, stream.topLeft, alpha = stream.alpha)
                }
            }
        }
    }
}

/** The same streams every time for a given width: the backdrop is a still, not an animation. */
private fun rainStreams(measurer: TextMeasurer, density: Density, width: Float): List<RainStream> =
    with(density) {
        val random = Random(RAIN_SEED)
        val style =
            TextStyle(
                fontFamily = FontFamily.Monospace,
                fontSize = RainGlyphSize,
                lineHeight = RainLineHeight,
            )
        val spacing = RainColumnSpacing.toPx()
        val fieldHeight = RainFieldHeight.toPx()
        val streams = mutableListOf<RainStream>()
        var x = spacing / 2
        while (x < width) {
            // Draw the numbers for a column even when it stays empty, so columns do not depend on
            // each other.
            val count =
                if (random.nextFloat() < RAIN_COLUMN_CHANCE) random.nextInt(1, RAIN_MAX_STREAMS + 1)
                else 0
            // Brightest along the screen's edges and quiet behind its content.
            val fromCenter = abs(x / width - 0.5f) * 2f
            val alpha = RAIN_CENTER_ALPHA + (1f - RAIN_CENTER_ALPHA) * fromCenter.pow(4)
            repeat(count) {
                val length = random.nextInt(RAIN_MIN_LENGTH, RAIN_MAX_LENGTH + 1)
                val text =
                    (1..length)
                        .map { RAIN_GLYPHS[random.nextInt(RAIN_GLYPHS.length)] }
                        .joinToString("\n")
                val y = random.nextFloat() * fieldHeight - RainLineHeight.toPx() * length / 2
                streams += RainStream(measurer.measure(text, style), Offset(x, y), alpha)
            }
            x += spacing
        }
        streams
    }

private val HeroColumnSpacing = 14.dp
private val HeroGlyphSize = 13.sp
private val HeroCellHeight = 15.dp
private const val HERO_SEED = 1990

/** How often the rain moves on, in steps per second: whole-cell steps, like a terminal redraw. */
private const val HERO_STEPS_PER_SECOND = 24f
private const val HERO_MIN_SPEED = 5f
private const val HERO_MAX_SPEED = 13f
private const val HERO_MIN_TRAIL = 7
private const val HERO_MAX_TRAIL = 14

/** A glyph in a trail is swapped for another about this many times a second. */
private const val HERO_GLYPH_CHURN = 3f
private const val HERO_TRAIL_ALPHA = 0.85f

/** The longest pause between a column's trails, in rows. */
private const val HERO_MAX_GAP = 4

/**
 * The hero's copy sits on the left, so the rain is a whisper up to [HERO_CALM_UNTIL] of the width
 * and reaches full strength at [HERO_VIVID_FROM].
 */
private const val HERO_CALM_ALPHA = 0.07f
private const val HERO_CALM_UNTIL = 0.66f
private const val HERO_VIVID_FROM = 0.82f

private class HeroColumn(
    val speed: Float,
    val phase: Float,
    val trail: Int,
    val gap: Int,
    val churnPhase: Float,
    val strength: Float,
)

/**
 * Animated falling code filling its bounds, in [color] with a pale [headColor] leading glyph. Each
 * column drops a trail that fades out behind its head and swaps glyphs as it goes. Only the draw
 * phase reads the clock, so the rain never recomposes. With animations turned off in the system
 * settings it holds still.
 */
@Composable
internal fun CodeRain(color: Color, headColor: Color, modifier: Modifier = Modifier) {
    val measurer = rememberTextMeasurer()
    val fontFamily = MaterialTheme.typography.bodySmall.fontFamily ?: FontFamily.Monospace
    val context = LocalContext.current
    val animate = remember {
        Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) != 0f
    }
    val step = remember { mutableLongStateOf(0L) }
    if (animate) {
        LaunchedEffect(Unit) {
            val start = withInfiniteAnimationFrameNanos { it }
            while (true) {
                withInfiniteAnimationFrameNanos { now ->
                    step.longValue = ((now - start) * HERO_STEPS_PER_SECOND / 1e9).toLong()
                }
            }
        }
    }
    Spacer(
        modifier.drawWithCache {
            val style = TextStyle(fontFamily = fontFamily, fontSize = HeroGlyphSize)
            val glyphs = RAIN_GLYPHS.map { measurer.measure(it.toString(), style) }
            val spacing = HeroColumnSpacing.toPx()
            val cell = HeroCellHeight.toPx()
            // Whole rows only, so no glyph is sliced by the bottom edge.
            val rows = (size.height / cell).toInt().coerceAtLeast(1)
            // Whole columns only, centered, so none is cut off at the edge.
            val count = (size.width / spacing).toInt().coerceAtLeast(1)
            val left = (size.width - (count - 1) * spacing) / 2
            val glow =
                Brush.radialGradient(
                    listOf(color.copy(alpha = 0.16f), Color.Transparent),
                    center = Offset(size.width, size.height * 0.4f),
                    radius = (size.width * 0.45f).coerceAtLeast(1f),
                )
            val random = Random(HERO_SEED)
            val columns =
                List(count) { index ->
                    val ramp =
                        ((left + index * spacing) / size.width - HERO_CALM_UNTIL) /
                            (HERO_VIVID_FROM - HERO_CALM_UNTIL)
                    HeroColumn(
                        speed =
                            HERO_MIN_SPEED + random.nextFloat() * (HERO_MAX_SPEED - HERO_MIN_SPEED),
                        phase = random.nextFloat() * 1000f,
                        trail = random.nextInt(HERO_MIN_TRAIL, HERO_MAX_TRAIL + 1),
                        gap = random.nextInt(0, HERO_MAX_GAP + 1),
                        churnPhase = random.nextFloat() * 100f,
                        strength = HERO_CALM_ALPHA + (1f - HERO_CALM_ALPHA) * ramp.coerceIn(0f, 1f),
                    )
                }
            onDrawBehind {
                drawRect(glow)
                // Seconds since the rain started, read here so a new step only redraws.
                val time = step.longValue / HERO_STEPS_PER_SECOND + 30f
                for (index in columns.indices) {
                    val column = columns[index]
                    val x = left + index * spacing
                    val cycle = rows + column.trail + column.gap
                    val head = ((time * column.speed + column.phase) % cycle).toInt()
                    for (offset in 0..column.trail) {
                        val row = head - offset
                        if (row !in 0 until rows) continue
                        val churn = (time * HERO_GLYPH_CHURN + column.churnPhase + row * 0.37f)
                        val glyph =
                            glyphs[
                                Math.floorMod(
                                    index * 31 + row * 17 + churn.toInt() * 7,
                                    glyphs.size,
                                )]
                        val alpha = HERO_TRAIL_ALPHA * (1f - offset.toFloat() / (column.trail + 1))
                        drawText(
                            glyph,
                            color = if (offset == 0 && column.strength > 0.5f) headColor else color,
                            topLeft = Offset(x - glyph.size.width / 2f, row * cell),
                            alpha = column.strength * if (offset == 0) 1f else alpha,
                        )
                    }
                }
            }
        },
    )
}
