package com.appevol.agentsterm.ui.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Robolectric only for `android.graphics.RectF`, which is a stub on the plain JVM. */
@RunWith(RobolectricTestRunner::class)
class DesktopPictureGeometryTest {
    @Test
    fun pictureIsLetterboxedAndAZoomedPictureCannotLeaveTheScreen() {
        // A 16:9 screen in a tall container keeps its shape and sits in the middle.
        val tall = fitPicture(1280, 720, Size(400f, 800f))
        assertEquals(
            listOf(0f, 287.5f, 400f, 512.5f),
            listOf(tall.left, tall.top, tall.right, tall.bottom),
        )
        val wide = fitPicture(1280, 720, Size(1600f, 450f))
        assertEquals(
            listOf(400f, 0f, 1200f, 450f),
            listOf(wide.left, wide.top, wide.right, wide.bottom),
        )
        assertEquals(0f, fitPicture(0, 0, Size(100f, 100f)).width())

        val size = IntSize(400, 200)
        assertEquals(Offset.Zero, clampPan(Offset(50f, -50f), scale = 1f, size = size))
        assertEquals(Offset(200f, -100f), clampPan(Offset(900f, -900f), scale = 2f, size = size))
        assertEquals(Offset(-30f, 40f), clampPan(Offset(-30f, 40f), scale = 2f, size = size))
    }

    @Test
    fun touchMapsToThePixelUnderItThroughLetterboxAndZoom() {
        // A 1280x720 screen in a 400x800 container is drawn 400x225 with its top at 287.5.
        val container = IntSize(400, 800)
        fun pixel(x: Float, y: Float, scale: Float = 1f, pan: Offset = Offset.Zero) =
            picturePixelAt(Offset(x, y), scale, pan, container, 1280, 720)

        assertEquals(IntOffset(640, 360), pixel(200f, 400f))
        assertEquals(IntOffset(0, 0), pixel(0f, 287.5f))
        assertEquals(IntOffset(320, 720 - 16), pixel(100f, 507.5f))
        // The last pixel is the far edge, never one past it.
        assertEquals(IntOffset(1279, 719), pixel(400f, 512.5f))
        // The black bars above and below belong to nothing on the desktop.
        assertNull(pixel(200f, 200f))
        assertNull(pixel(200f, 600f))

        // Zoomed in twice around the centre, the picture's middle half fills the width.
        assertEquals(IntOffset(640, 360), pixel(200f, 400f, scale = 2f))
        assertEquals(IntOffset(320, 360), pixel(0f, 400f, scale = 2f))
        assertEquals(IntOffset(960, 200), pixel(400f, 300f, scale = 2f))
        // Moved 100 to the right, what was at the left edge is now 100 in.
        assertEquals(IntOffset(320, 360), pixel(100f, 400f, scale = 2f, pan = Offset(100f, 0f)))
        // A bar that zooming moved under the finger is still a bar.
        assertNull(pixel(200f, 100f, scale = 2f))

        assertNull(picturePixelAt(Offset(1f, 1f), 1f, Offset.Zero, container, 0, 0))
    }
}
