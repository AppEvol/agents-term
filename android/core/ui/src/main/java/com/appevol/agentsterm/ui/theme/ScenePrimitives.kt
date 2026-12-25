package com.appevol.agentsterm.ui.theme

import android.provider.Settings
import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.DrawResult
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.DrawStyle
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import kotlin.math.ceil

/*
 * Shared drawing plumbing for procedural theme scenes:
 * - One throttled animation clock that respects both `LocalBackdropAnimationsEnabled` and the
 *   system `ANIMATOR_DURATION_SCALE` setting, read only in the draw phase.
 * - One offscreen `ImageBitmap` baker for dense static scenes (avoids per-frame path/blend replay
 *   and cold-start GPU shader compilation).
 * - One zero-allocation recorded draw-step list (`RecordedScene`) shared by the procedural vector
 *   painters (`InkedSketch`, `IsoPainter`, `CityPainter`, `DeskPainter`).
 */

/**
 * Returns whether ambient scene animations should advance in this subtree, honoring both
 * [LocalBackdropAnimationsEnabled] and Android's global `ANIMATOR_DURATION_SCALE`.
 */
@Composable
internal fun rememberAnimateFlag(): Boolean {
    val context = LocalContext.current
    val enabled = LocalBackdropAnimationsEnabled.current
    val systemAnimate =
        remember(context) {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            ) != 0f
        }
    return enabled && systemAnimate
}

/**
 * Advances a discrete step counter at [fps] steps per second while [animate] is true, resuming
 * smoothly from its last step when re-enabled. Read [MutableLongState.longValue] only inside draw
 * lambdas so animation ticks never trigger recomposition.
 */
@Composable
internal fun rememberAnimationStep(fps: Float, animate: Boolean): MutableLongState {
    val step = remember { mutableLongStateOf(0L) }
    if (animate) {
        LaunchedEffect(fps) {
            val baseStep = step.longValue
            val start = withInfiniteAnimationFrameNanos { it }
            while (true) {
                withInfiniteAnimationFrameNanos { now ->
                    step.longValue = baseStep + ((now - start) * fps / 1e9).toLong()
                }
            }
        }
    }
    return step
}

/**
 * Paints [paint] once into a freshly allocated offscreen [ImageBitmap] of [bitmapSize] pixels.
 * Returns `null` when either dimension is smaller than 1 px.
 */
internal fun CacheDrawScope.bakeBitmap(
    bitmapSize: Size = size,
    paint: DrawScope.() -> Unit,
): ImageBitmap? {
    if (bitmapSize.width < 1f || bitmapSize.height < 1f) return null
    val bitmap =
        ImageBitmap(
            ceil(bitmapSize.width).toInt().coerceAtLeast(1),
            ceil(bitmapSize.height).toInt().coerceAtLeast(1),
        )
    CanvasDrawScope().draw(this, layoutDirection, Canvas(bitmap), bitmapSize, paint)
    return bitmap
}

/**
 * Bakes a static scene into an offscreen [ImageBitmap] inside `drawWithCache` and returns a
 * [DrawResult] that blits the cached bitmap on every redraw.
 */
internal fun CacheDrawScope.bakedBitmapDraw(
    bitmapSize: Size = size,
    paint: DrawScope.() -> Unit,
): DrawResult {
    val bitmap = bakeBitmap(bitmapSize, paint) ?: return onDrawBehind {}
    return onDrawBehind { drawImage(bitmap) }
}

/** One prebuilt draw primitive stored inside a [RecordedScene]. */
internal sealed interface SceneOp {
    fun DrawScope.draw()
}

private class PathOp(
    private val path: Path,
    private val brush: Brush,
    private val style: DrawStyle,
    private val alpha: Float,
) : SceneOp {
    override fun DrawScope.draw() {
        drawPath(path = path, brush = brush, alpha = alpha, style = style)
    }
}

private class RectOp(
    private val brush: Brush,
    private val topLeft: Offset,
    private val areaSize: Size,
    private val alpha: Float,
) : SceneOp {
    override fun DrawScope.draw() {
        drawRect(brush = brush, topLeft = topLeft, size = areaSize, alpha = alpha)
    }
}

private class CircleOp(
    private val brush: Brush,
    private val radius: Float,
    private val origin: Offset,
    private val alpha: Float,
) : SceneOp {
    override fun DrawScope.draw() {
        drawCircle(brush = brush, radius = radius, center = origin, alpha = alpha)
    }
}

private class ScaledCircleOp(
    private val brush: Brush,
    private val radius: Float,
    private val origin: Offset,
    private val scaleY: Float,
) : SceneOp {
    override fun DrawScope.draw() {
        scale(1f, scaleY, origin) { drawCircle(brush = brush, radius = radius, center = origin) }
    }
}

private class ClippedOp(
    private val outline: Path,
    private val inner: Array<SceneOp>,
) : SceneOp {
    override fun DrawScope.draw() {
        clipPath(outline) {
            for (i in inner.indices) {
                with(inner[i]) { draw() }
            }
        }
    }
}

private class CustomOp(private val action: DrawScope.() -> Unit) : SceneOp {
    override fun DrawScope.draw() {
        action()
    }
}

/**
 * Immutable list of prebuilt vector drawing operations replayed back-to-front with zero per-frame
 * allocations.
 */
internal class RecordedScene(private val ops: Array<SceneOp>) {
    fun draw(scope: DrawScope) {
        for (i in ops.indices) {
            with(ops[i]) { scope.draw() }
        }
    }

    fun asDrawLambda(): DrawScope.() -> Unit = { draw(this) }
}

/** Collects prebuilt [SceneOp] entries into an immutable [RecordedScene]. */
internal class RecordedSceneBuilder {
    private var ops = ArrayList<SceneOp>()

    fun fill(path: Path, brush: Brush, alpha: Float = 1f) {
        ops += PathOp(path, brush, Fill, alpha)
    }

    fun stroke(path: Path, brush: Brush, style: DrawStyle, alpha: Float = 1f) {
        ops += PathOp(path, brush, style, alpha)
    }

    fun rect(brush: Brush, area: Rect, alpha: Float = 1f) {
        ops += RectOp(brush, area.topLeft, area.size, alpha)
    }

    fun circle(brush: Brush, radius: Float, center: Offset, alpha: Float = 1f) {
        ops += CircleOp(brush, radius, center, alpha)
    }

    fun scaledCircle(brush: Brush, radius: Float, center: Offset, scaleY: Float) {
        ops += ScaledCircleOp(brush, radius, center, scaleY)
    }

    fun clip(outline: Path, block: RecordedSceneBuilder.() -> Unit) {
        val outer = ops
        ops = ArrayList()
        block()
        val inner = ops.toTypedArray()
        ops = outer
        ops += ClippedOp(outline, inner)
    }

    fun custom(action: DrawScope.() -> Unit) {
        ops += CustomOp(action)
    }

    fun build(): RecordedScene = RecordedScene(ops.toTypedArray())
}
