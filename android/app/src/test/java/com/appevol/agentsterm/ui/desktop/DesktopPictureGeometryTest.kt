package com.appevol.agentsterm.ui.desktop

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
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
}
