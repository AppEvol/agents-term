package com.appevol.agentsterm.ui.theme

import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * With less free space than this a drawer scene is gone; it is at full strength from the second.
 */
private val MinSpace = 88.dp
private val FullSpace = 150.dp

/** Room kept between the last tab and the top of the scene. */
private val TopGap = 12.dp

/**
 * A still picture at the foot of the tab drawer's free space, which starts [availableTopOffsetPx]
 * from the top. The offset is read while drawing, so a changing tab list does not recompose this:
 * as the space gets tight the picture shrinks towards its foot, then fades out.
 *
 * The picture is as wide as the drawer's content and [heightToWidth] times as high, up to
 * [maxHeight]. [build] gets its size, prepares everything it needs once per size, and returns the
 * drawing itself, which should not allocate.
 */
@Composable
internal fun DrawerStillScene(
    availableTopOffsetPx: () -> Float,
    modifier: Modifier = Modifier,
    heightToWidth: Float = 0.78f,
    maxHeight: Dp = 250.dp,
    build: CacheDrawScope.(Size) -> DrawScope.() -> Unit,
) {
    Spacer(
        modifier.drawWithCache {
            val scene = Size(size.width, minOf(size.width * heightToWidth, maxHeight.toPx()))
            val drawScene = build(scene)
            val minSpace = MinSpace.toPx()
            val fullSpace = FullSpace.toPx()
            val gap = TopGap.toPx()
            val foot = Offset(size.width * 0.5f, size.height)
            val bounds = Rect(Offset.Zero, size)
            val fadePaint = Paint()
            onDrawBehind {
                val space = size.height - availableTopOffsetPx().coerceIn(0f, size.height)
                if (space <= minSpace || scene.height <= 0f) return@onDrawBehind
                val fade = ((space - minSpace) / (fullSpace - minSpace)).coerceAtMost(1f)
                val shrink = ((space - gap) / scene.height).coerceAtMost(1f)
                // Only a fading picture needs a layer, to fade as a whole.
                if (fade < 1f) {
                    fadePaint.alpha = fade
                    drawIntoCanvas { it.saveLayer(bounds, fadePaint) }
                }
                clipRect {
                    withTransform({
                        scale(shrink, shrink, foot)
                        translate(top = size.height - scene.height)
                    }) {
                        drawScene()
                    }
                }
                if (fade < 1f) drawIntoCanvas { it.restore() }
            }
        },
    )
}
