package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp

/*
 * The skyline in the free space of the Cyberpunk theme's tab drawer: neon towers across a bay, with
 * their lights on the water. It is a still picture made of the same prepared steps as the Connect
 * hero's city (see CyberpunkHero.kt). It has no sky or ground of its own, so it has no edges
 * against the drawer's backdrop.
 */

/** Where the towers meet the water, as a fraction of the scene's height. */
private const val WATERLINE = 0.80f
private const val MAX_HEIGHT_DP = 250f
private const val HEIGHT_TO_WIDTH = 0.78f

/** With less free space than this the skyline is gone; it is at full strength from the second. */
private const val MIN_SPACE_DP = 88f
private const val FULL_SPACE_DP = 150f

/** Room kept between the last tab and the tallest mast. */
private const val TOP_GAP_DP = 12f

private val FarSkyline =
    listOf(
        Tower(0.035f, 0.075f, 0.15f),
        Tower(0.125f, 0.070f, 0.27f, Roof.SLANTED),
        Tower(0.215f, 0.080f, 0.38f, Roof.STEPPED),
        Tower(0.315f, 0.075f, 0.50f),
        Tower(0.400f, 0.070f, 0.58f, Roof.MAST),
        Tower(0.555f, 0.080f, 0.55f, Roof.SLANTED),
        Tower(0.650f, 0.070f, 0.46f),
        Tower(0.735f, 0.080f, 0.42f, Roof.MAST),
        Tower(0.830f, 0.070f, 0.25f, Roof.STEPPED),
        Tower(0.905f, 0.065f, 0.14f),
    )

private val NearSkyline =
    listOf(
        Tower(0.075f, 0.085f, 0.13f, windows = WindowWarm),
        Tower(0.170f, 0.090f, 0.26f, Roof.STEPPED),
        Tower(0.268f, 0.085f, 0.40f, Roof.SLANTED, WindowWarm),
        Tower(0.440f, 0.115f, 0.66f, Roof.STEPPED),
        Tower(0.575f, 0.075f, 0.32f, Roof.FLAT, WindowWarm),
        Tower(0.660f, 0.100f, 0.52f, Roof.MAST),
        Tower(0.775f, 0.080f, 0.29f, Roof.SLANTED, WindowWarm),
        Tower(0.865f, 0.070f, 0.12f),
    )

/** The tallest tower of [NearSkyline], which has a crown of neon. */
private const val LANDMARK = 3

private fun CityPainter.paintSkyline() {
    glow(CyberpunkNeonMagenta, 0.28f, 0.60f, 0.56f, 0.33f)
    glow(CyberpunkNeonCyan, 0.16f, 0.34f, 0.52f, 0.32f)
    for (tower in FarSkyline) {
        val top = streetY - h * tower.height
        fill(towerOutline(tower), cityFade(FarTowerTop, FarTowerBase, top, streetY), 0.8f)
        paintMast(tower, FarTowerBase)
        val area =
            Rect(
                w * tower.x + dp(4f),
                top + dp(12f),
                w * (tower.x + tower.width) - dp(4f),
                streetY - dp(8f),
            )
        paintWindows(area, WindowCool, 0.22f, 0.35f)
    }
    for (tower in NearSkyline) {
        val top = streetY - h * tower.height
        fill(towerOutline(tower), cityFade(MidTowerTop, MidTowerBase, top, streetY))
        paintMast(tower, MidTowerBase)
        val area =
            Rect(
                w * tower.x + dp(5f),
                top + dp(16f),
                w * (tower.x + tower.width) - dp(5f),
                streetY - dp(6f),
            )
        paintWindows(area, tower.windows, 0.5f, 0.75f)
    }
    paintLandmark(NearSkyline[LANDMARK], foot = 0f)
    paintSign(x = 0.310f, top = 0.50f, bottom = 0.70f, widthDp = 10f, color = CyberpunkNeonCyan)
    paintSign(x = 0.710f, top = 0.38f, bottom = 0.65f, widthDp = 11f, color = CyberpunkNeonMagenta)
    paintSign(x = 0.612f, top = 0.55f, bottom = 0.70f, widthDp = 8f, color = CyberpunkSignAmber)
}

/** The shore's line of light, fading out to both sides, and the city's lights on the water. */
private fun CityPainter.paintWater() {
    val middle = w * 0.5f
    val line = dp(1.2f)
    fun half(from: Float, to: Float, color: Color) =
        rect(
            Brush.horizontalGradient(
                listOf(color.copy(alpha = 0f), color),
                startX = from,
                endX = to,
            ),
            Rect(minOf(from, to), streetY, maxOf(from, to), streetY + line),
            alpha = 0.9f,
        )
    half(0f, middle, CyberpunkNeonMagenta)
    half(w, middle, CyberpunkNeonMagenta)
    val first = WATERLINE + 0.02f
    paintReflection(0.118f, 8f, WindowWarm, from = first, until = 0.97f)
    paintReflection(0.215f, 8f, CyberpunkNeonCyan, from = first, until = 0.97f)
    paintReflection(0.310f, 14f, CyberpunkNeonCyan, from = first, until = 0.97f)
    paintReflection(0.455f, 8f, CyberpunkNeonCyan, from = first, until = 0.97f)
    paintReflection(0.540f, 8f, CyberpunkNeonCyan, from = first, until = 0.97f)
    paintReflection(0.612f, 11f, CyberpunkSignAmber, from = first, until = 0.97f)
    paintReflection(0.710f, 16f, CyberpunkNeonMagenta, from = first, until = 0.97f)
    paintReflection(0.815f, 8f, WindowWarm, from = first, until = 0.97f)
}

/** A flying car's light trail across the sky. */
private fun CityPainter.paintTrail(fromX: Float, toX: Float, y: Float, color: Color) {
    val start = Offset(w * fromX, h * y)
    val end = Offset(w * toX, h * (y - 0.03f))
    val brush = Brush.linearGradient(listOf(color.copy(alpha = 0f), color), start, end)
    line(cityLine(listOf(start, end)), brush, 1.2f, alpha = 0.7f)
    val lamp = dp(1.2f)
    rect(
        SolidColor(Color.White),
        Rect(end.x - lamp, end.y - lamp, end.x + lamp, end.y + lamp),
        alpha = 0.9f,
    )
}

private fun buildSkyline(size: Size, density: Density): Array<CityStep> {
    val painter = CityPainter(size.width, size.height, density, WATERLINE, vanishingX = 0.5f)
    with(painter) {
        paintTrail(fromX = 0.04f, toX = 0.24f, y = 0.30f, color = CyberpunkNeonCyan)
        paintTrail(fromX = 0.97f, toX = 0.84f, y = 0.42f, color = CyberpunkNeonMagenta)
        paintSkyline()
        paintWater()
    }
    return painter.steps.toTypedArray()
}

/**
 * The neon skyline at the foot of the tab drawer's free space, which starts [availableTopOffsetPx]
 * from the top. The offset is read while drawing, so a changing tab list does not recompose this:
 * as the space gets tight the skyline shrinks, then fades out.
 */
@Composable
internal fun CyberpunkDrawerScene(
    modifier: Modifier = Modifier,
    availableTopOffsetPx: () -> Float = { 0f },
) {
    Spacer(
        modifier.drawWithCache {
            val sceneH = minOf(size.width * HEIGHT_TO_WIDTH, MAX_HEIGHT_DP.dp.toPx())
            val sceneTop = size.height - sceneH
            val steps = buildSkyline(Size(size.width, sceneH), this)
            val minSpace = MIN_SPACE_DP.dp.toPx()
            val fullSpace = FULL_SPACE_DP.dp.toPx()
            val gap = TOP_GAP_DP.dp.toPx()
            onDrawBehind {
                val space = size.height - availableTopOffsetPx().coerceIn(0f, size.height)
                if (space <= minSpace) return@onDrawBehind
                val fade = ((space - minSpace) / (fullSpace - minSpace)).coerceAtMost(1f)
                val scale = ((space - gap) / sceneH).coerceAtMost(1f)
                clipRect {
                    withTransform({
                        scale(scale, scale, Offset(size.width * 0.5f, size.height))
                        translate(top = sceneTop)
                    }) {
                        for (i in steps.indices) {
                            with(steps[i]) { draw(fade) }
                        }
                    }
                }
            }
        },
    )
}
