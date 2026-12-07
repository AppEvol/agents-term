package com.appevol.agentsterm.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.clipRect

/*
 * The glass look: panes whose container colors are see-through, on a backdrop of soft lights
 * (`Backdrop.Glow`). Nothing is blurred, so it costs no more to draw than a flat theme.
 *
 * A pane is only see-through where it sits on the page. Whatever floats over content (a menu, a
 * dialog, a toolbar over the terminal) has to hide what is under it, so it takes its color through
 * [solid].
 */

/** True when the current theme's panes are see-through over a backdrop of lights. */
val isGlassPanels: Boolean
    @Composable @ReadOnlyComposable get() = AppTheme.chrome.panesShowBackdrop

/**
 * This container color for something that floats over content: laid on the theme's surface, so a
 * see-through one becomes solid. Colors that are already solid come back unchanged.
 */
@Composable
@ReadOnlyComposable
fun Color.solid(): Color =
    if (alpha == 1f) this else compositeOver(MaterialTheme.colorScheme.surface)

/**
 * A light falls off fast, then trails away: this much of it is left at [GLOW_MID_AT] of its radius,
 * and none at the edge.
 */
internal const val GLOW_MID_AT = 0.5f
internal const val GLOW_MID_LEFT = 0.42f

private class Light(val brush: Brush, val center: Offset, val radius: Float)

/**
 * [background] lit by the lights of [glow]. They are placed by the width alone, so they stay put
 * when the keyboard opens and the screen gets shorter.
 */
internal fun Modifier.glowBackdrop(background: Color, glow: GlowTexture): Modifier = drawWithCache {
    val width = size.width
    val lights =
        glow.orbs.map { orb ->
            val center = Offset(orb.x * width, orb.y * width)
            val radius = orb.radius * width
            val light = orb.color.copy(alpha = orb.alpha)
            val brush =
                Brush.radialGradient(
                    0f to light,
                    GLOW_MID_AT to light.copy(alpha = orb.alpha * GLOW_MID_LEFT),
                    1f to Color.Transparent,
                    center = center,
                    radius = radius,
                )
            Light(brush, center, radius)
        }
    onDrawBehind {
        drawRect(background)
        clipRect {
            for (light in lights) drawCircle(light.brush, light.radius, light.center)
        }
    }
}
