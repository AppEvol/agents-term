package com.appevol.agentsterm.attachments

import android.graphics.Bitmap
import android.graphics.Color
import androidx.exifinterface.media.ExifInterface
import com.appevol.agentsterm.testing.TestIo
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class FileAttachmentPreparerTest {

    @Test
    fun prepareKeepsNonImageFileBytesMimeAndFileNameVerbatim() {
        val bytes = "%PDF-1.7\nQuarterly report".toByteArray()

        val prepared =
            FileAttachmentPreparer.prepare(
                bytes = bytes,
                mimeType = "application/pdf",
                fileName = "  Q4 Report.pdf ",
                maxBytes = 1024L,
            )

        assertArrayEquals(bytes, prepared.bytes)
        assertEquals("application/pdf", prepared.mimeType)
        assertEquals("Q4 Report.pdf", prepared.fileName)
        assertNull(prepared.thumbnail)
    }

    @Test
    fun prepareFallsBackToOctetStreamForBlankMime() {
        val bytes = byteArrayOf(1, 2, 3)

        val prepared =
            FileAttachmentPreparer.prepare(
                bytes = bytes,
                mimeType = "   ",
                fileName = null,
                maxBytes = 1024L,
            )

        assertEquals("application/octet-stream", prepared.mimeType)
        assertNull(prepared.fileName)
        assertNull(prepared.thumbnail)
    }

    @Test
    fun prepareGeneratesThumbnailWhenValidImageIsPickedAsFile() {
        val png =
            ByteArrayOutputStream()
                .also {
                    Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
                        .apply { eraseColor(Color.CYAN) }
                        .compress(Bitmap.CompressFormat.PNG, 100, it)
                }
                .toByteArray()

        val prepared =
            FileAttachmentPreparer.prepare(
                bytes = png,
                mimeType = "image/png",
                fileName = "diagram.png",
                maxBytes = 1024L * 1024L,
            )

        assertArrayEquals("Picked image file bytes are not recompressed", png, prepared.bytes)
        assertEquals("diagram.png", prepared.fileName)
        assertNotNull(prepared.thumbnail)
    }

    @Test
    fun prepareRejectsEmptyAndOversizedFiles() {
        val emptyErr =
            assertThrows(AttachmentException::class.java) {
                FileAttachmentPreparer.prepare(
                    bytes = ByteArray(0),
                    mimeType = "text/plain",
                    fileName = "empty.txt",
                    maxBytes = 1024L,
                )
            }
        assertTrue(emptyErr.message.orEmpty().contains("empty", ignoreCase = true))

        val tooLargeErr =
            assertThrows(AttachmentException::class.java) {
                FileAttachmentPreparer.prepare(
                    bytes = ByteArray(1025),
                    mimeType = "application/zip",
                    fileName = "archive.zip",
                    maxBytes = 1024L,
                )
            }
        assertTrue(tooLargeErr.message.orEmpty().contains("too large", ignoreCase = true))
    }

    @Test
    fun prepareRotatesImageThumbnailAccordingToExifOrientation() {
        val jpegFile = TestIo.newTempFile("exif_file_", ".jpg")
        try {
            jpegFile.outputStream().use { out ->
                Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(Color.BLUE) }
                    .compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            ExifInterface(jpegFile.absolutePath).apply {
                setAttribute(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_ROTATE_90.toString(),
                )
                saveAttributes()
            }
            val jpegBytes = jpegFile.readBytes()

            val prepared =
                FileAttachmentPreparer.prepare(
                    bytes = jpegBytes,
                    mimeType = "image/jpeg",
                    fileName = "rotated.jpg",
                    maxBytes = 1024L * 1024L,
                )

            val thumb = checkNotNull(prepared.thumbnail)
            assertTrue(
                "EXIF 90-degree JPEG thumbnail should be portrait (h > w)",
                thumb.height > thumb.width,
            )
        } finally {
            jpegFile.delete()
        }
    }
}
