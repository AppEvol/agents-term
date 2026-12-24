package com.appevol.agentsterm.ui.theme

import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import kotlin.math.ceil

/** The units a painted drawer scene is drawn in: about one to a dp on a phone. */
internal const val DRAWER_SCENE_W = 292f
internal const val DRAWER_SCENE_H = 228f

/** How far from each edge a painted scene has fully emerged from the drawer, in scene units. */
internal class SceneFade(val sides: Float, val top: Float, val foot: Float)

/**
 * Runs [paint] once, in units of [DRAWER_SCENE_W] by [DRAWER_SCENE_H], into a bitmap of [scene]'s
 * size whose edges melt away over [fade]. Returns the drawing for [DrawerStillScene], which only
 * draws that bitmap, so the art can be as detailed as it likes.
 */
internal fun CacheDrawScope.paintedDrawerScene(
    scene: Size,
    fade: SceneFade,
    paint: DrawScope.() -> Unit,
): DrawScope.() -> Unit {
    if (scene.width < 1f || scene.height < 1f) return {}
    val bitmap = ImageBitmap(ceil(scene.width).toInt(), ceil(scene.height).toInt())
    val unit = minOf(scene.width / DRAWER_SCENE_W, scene.height / DRAWER_SCENE_H)
    val left = (scene.width - DRAWER_SCENE_W * unit) / 2f
    val top = scene.height - DRAWER_SCENE_H * unit
    CanvasDrawScope().draw(this, layoutDirection, Canvas(bitmap), scene) {
        withTransform({
            translate(left, top)
            scale(unit, unit, Offset.Zero)
        }) {
            paint()
            fadeEdges(fade)
        }
    }
    return { drawImage(bitmap) }
}

private fun DrawScope.fadeEdges(fade: SceneFade) {
    val across = Offset(DRAWER_SCENE_W, 0f)
    val down = Offset(0f, DRAWER_SCENE_H)
    val sides = fade.sides / DRAWER_SCENE_W
    // Reaches past the bitmap, whose last row and column may be a fraction of a pixel wider.
    val from = Offset(-DRAWER_SCENE_W, -DRAWER_SCENE_H)
    val area = Size(DRAWER_SCENE_W * 3f, DRAWER_SCENE_H * 3f)
    drawRect(fadeBrush(across, sides, sides), from, area, blendMode = BlendMode.DstIn)
    drawRect(
        fadeBrush(down, fade.top / DRAWER_SCENE_H, fade.foot / DRAWER_SCENE_H),
        from,
        area,
        blendMode = BlendMode.DstIn,
    )
}

/**
 * A mask from the origin to [end] that emerges over the first [head] of the way and is gone again
 * over the last [tail]. It is eased, so that the eye finds no line where a fade begins or ends.
 */
private fun fadeBrush(end: Offset, head: Float, tail: Float): Brush {
    val clear = Color.Black.copy(alpha = 0f)
    val faint = Color.Black.copy(alpha = 0.16f)
    val strong = Color.Black.copy(alpha = 0.84f)
    return Brush.linearGradient(
        0f to clear,
        0.3f * head to faint,
        0.7f * head to strong,
        head to Color.Black,
        1f - tail to Color.Black,
        1f - 0.7f * tail to strong,
        1f - 0.3f * tail to faint,
        1f to clear,
        start = Offset.Zero,
        end = end,
    )
}

/**
 * Melts what is painted so far into an ellipse around [center], [reach] wide and high to each side.
 * It is whole up to [solid] of the way out. Used under a scene's ground, so that it has no corners.
 */
internal fun DrawScope.vignette(center: Offset, reach: Size, solid: Float) {
    withTransform({ scale(1f, reach.height / reach.width, center) }) {
        val span = DRAWER_SCENE_W * 3f
        drawRect(
            Brush.radialGradient(
                solid to Color.Black,
                solid + (1f - solid) * 0.35f to Color.Black.copy(alpha = 0.78f),
                solid + (1f - solid) * 0.7f to Color.Black.copy(alpha = 0.2f),
                1f to Color.Black.copy(alpha = 0f),
                center = center,
                radius = reach.width,
            ),
            center - Offset(span, span),
            Size(span * 2f, span * 2f),
            blendMode = BlendMode.DstIn,
        )
    }
}
