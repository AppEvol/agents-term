package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.random.Random

/*
 * What a screen is painted on: the theme's background color and, for a theme with
 * `ChromeStyle.codeRain`, faint columns of falling code. Put it on a screen's `Scaffold` and make
 * the scaffold's own container transparent.
 */

/** Half-width katakana and digits, as in the film's code. */
private const val RAIN_GLYPHS = "ｱｲｳｴｵｶｷｸｹｺｻｼｽｾｿﾀﾁﾂﾃﾄﾅﾆﾇﾈﾉﾊﾋﾌﾍﾎﾏﾐﾑﾒﾓﾔﾕﾖﾗﾘﾙﾚﾛﾜﾝ0123456789"
private val RainColumnSpacing = 22.dp
private val RainGlyphSize = 12.sp
private val RainLineHeight = 15.sp

/**
 * Streams are laid out over this height whatever the screen's, so they stay put when the keyboard
 * opens.
 */
private val RainFieldHeight = 1000.dp

/** Text is read on top of the rain, so even the head of a stream is faint. */
private const val RAIN_HEAD_ALPHA = 0.17f
private const val RAIN_SEED = 1999
private const val RAIN_COLUMN_CHANCE = 0.85f
private const val RAIN_MIN_LENGTH = 5
private const val RAIN_MAX_LENGTH = 22
private const val RAIN_MAX_STREAMS = 3

private class RainStream(val layout: TextLayoutResult, val topLeft: Offset)

@Composable
fun Modifier.screenBackdrop(): Modifier {
    val background = MaterialTheme.colorScheme.background
    val rain = AppTheme.chrome.codeRain ?: return background(background)
    val measurer = rememberTextMeasurer()
    // Each stream fades from nothing at its tail to its brightest at the head, lowest glyph.
    val fade = Brush.verticalGradient(listOf(Color.Transparent, rain.copy(alpha = RAIN_HEAD_ALPHA)))
    return background(background).drawWithCache {
        val streams = rainStreams(measurer, this, size.width)
        onDrawBehind {
            clipRect {
                for (stream in streams) drawText(stream.layout, fade, stream.topLeft)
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
            repeat(count) {
                val length = random.nextInt(RAIN_MIN_LENGTH, RAIN_MAX_LENGTH + 1)
                val text =
                    (1..length)
                        .map { RAIN_GLYPHS[random.nextInt(RAIN_GLYPHS.length)] }
                        .joinToString("\n")
                val y = random.nextFloat() * fieldHeight - RainLineHeight.toPx() * length / 2
                streams += RainStream(measurer.measure(text, style), Offset(x, y))
            }
            x += spacing
        }
        streams
    }
