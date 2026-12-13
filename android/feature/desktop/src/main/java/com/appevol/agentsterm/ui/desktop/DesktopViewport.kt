package com.appevol.agentsterm.ui.desktop

import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appevol.agentsterm.desktop.DesktopFrame
import com.appevol.agentsterm.desktop.DesktopStreamState

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f

/** The largest rectangle with the picture's proportions that fits [container], centered. */
internal fun fitPicture(pictureWidth: Int, pictureHeight: Int, container: Size): RectF {
    if (pictureWidth <= 0 || pictureHeight <= 0) return RectF()
    val scale = minOf(container.width / pictureWidth, container.height / pictureHeight)
    val width = pictureWidth * scale
    val height = pictureHeight * scale
    val left = (container.width - width) / 2f
    val top = (container.height - height) / 2f
    return RectF(left, top, left + width, top + height)
}

/**
 * How far a picture zoomed by [scale] may be moved before its edge would leave the edge of a
 * container of [size].
 */
internal fun clampPan(offset: Offset, scale: Float, size: IntSize): Offset {
    if (scale <= 1f) return Offset.Zero
    val maxX = size.width * (scale - 1f) / 2f
    val maxY = size.height * (scale - 1f) / 2f
    return Offset(offset.x.coerceIn(-maxX, maxX), offset.y.coerceIn(-maxY, maxY))
}

/**
 * The pixel of the picture under a touch at [position], or null when the touch is beside the
 * picture.
 *
 * [position] is in the coordinates of the [container] the picture is fitted into, before the zoom
 * ([scale] around the container's centre, then moved by [pan]) is applied.
 */
internal fun picturePixelAt(
    position: Offset,
    scale: Float,
    pan: Offset,
    container: IntSize,
    pictureWidth: Int,
    pictureHeight: Int,
): IntOffset? {
    if (scale <= 0f) return null
    val center = Offset(container.width / 2f, container.height / 2f)
    val unzoomed = center + (position - pan - center) / scale
    val picture = fitPicture(pictureWidth, pictureHeight, container.toSize())
    // `RectF.contains` leaves out the right and bottom edges, which a finger can still touch.
    val inside =
        unzoomed.x in picture.left..picture.right && unzoomed.y in picture.top..picture.bottom
    if (picture.isEmpty || !inside) return null
    val x = ((unzoomed.x - picture.left) / picture.width() * pictureWidth).toInt()
    val y = ((unzoomed.y - picture.top) / picture.height() * pictureHeight).toInt()
    return IntOffset(x.coerceIn(0, pictureWidth - 1), y.coerceIn(0, pictureHeight - 1))
}

/** Draws the live picture. The frame is read while drawing, so updates skip recomposition. */
@Composable
private fun DesktopPicture(frame: State<DesktopFrame?>, modifier: Modifier = Modifier) {
    val paint = remember { Paint(Paint.FILTER_BITMAP_FLAG) }
    Canvas(modifier) {
        val current = frame.value ?: return@Canvas
        val bitmap = current.bitmap
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawBitmap(
                bitmap,
                null,
                fitPicture(bitmap.width, bitmap.height, size),
                paint,
            )
        }
    }
}

/**
 * The live picture of the desktop with a progress mark while it is not up to date. Keeps the stream
 * open for as long as it is on screen.
 *
 * With [controlling], a tap on the zoomable picture clicks on the desktop instead of zooming.
 */
@Composable
internal fun DesktopLiveView(
    source: DesktopUiSource,
    modifier: Modifier = Modifier,
    zoomable: Boolean = false,
    controlling: Boolean = false,
) {
    DisposableEffect(source) {
        val watching = source.watch()
        onDispose { watching.close() }
    }
    val frame = source.frame.collectAsStateWithLifecycle()
    val streamState by source.streamState.collectAsStateWithLifecycle()
    val zoom = remember { ZoomState() }
    // The gesture detector keeps the first handler it was given, so the handler reads what it
    // needs through state.
    val currentSource by rememberUpdatedState(source)
    val onTap: ((Offset) -> Unit)? =
        if (controlling) {
            { position ->
                frame.value?.bitmap?.let { picture ->
                    zoom.picturePixelAt(position, picture.width, picture.height)?.let { pixel ->
                        currentSource.onTap(pixel.x, pixel.y)
                    }
                }
            }
        } else {
            null
        }
    Box(modifier = modifier.clipToBounds(), contentAlignment = Alignment.Center) {
        DesktopPicture(
            frame = frame,
            modifier =
                Modifier.fillMaxSize()
                    .then(if (zoomable) Modifier.zoomable(zoom, onTap) else Modifier)
                    .testTag("desktop_picture"),
        )
        if (streamState != DesktopStreamState.LIVE) {
            CircularProgressIndicator(
                color = Color.White,
                strokeWidth = 2.dp,
                modifier = Modifier.testTag("desktop_stream_progress"),
            )
        }
    }
}

/** Zoom and position of the picture in the full-screen view. */
@Stable
private class ZoomState {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    var size by mutableStateOf(IntSize.Zero)

    fun transform(pan: Offset, zoom: Float) {
        scale = (scale * zoom).coerceIn(1f, MAX_ZOOM)
        offset = clampPan(offset + pan, scale, size)
    }

    fun picturePixelAt(position: Offset, pictureWidth: Int, pictureHeight: Int): IntOffset? =
        picturePixelAt(position, scale, offset, size, pictureWidth, pictureHeight)

    /** Zooms in on the tapped point, or back out when already zoomed. */
    fun toggle(tap: Offset) {
        if (scale > 1f) {
            scale = 1f
            offset = Offset.Zero
        } else {
            scale = DOUBLE_TAP_ZOOM
            val center = Offset(size.width / 2f, size.height / 2f)
            offset = clampPan((center - tap) * (scale - 1f), scale, size)
        }
    }
}

/**
 * Pinch to zoom and drag to move the zoomed picture. A double-tap zooms in and back out, unless
 * taps have somewhere to go: with [onTap] every tap is passed on at once, the second of a quick
 * pair included, the way a double-click needs it.
 */
private fun Modifier.zoomable(state: ZoomState, onTap: ((Offset) -> Unit)?): Modifier =
    this.onSizeChanged { state.size = it }
        .pointerInput(state) {
            detectTransformGestures { _, pan, zoom, _ -> state.transform(pan, zoom) }
        }
        .pointerInput(state, onTap != null) {
            if (onTap != null) {
                detectTapGestures(onTap = onTap)
            } else {
                detectTapGestures(onDoubleTap = state::toggle)
            }
        }
        .graphicsLayer {
            scaleX = state.scale
            scaleY = state.scale
            translationX = state.offset.x
            translationY = state.offset.y
        }
