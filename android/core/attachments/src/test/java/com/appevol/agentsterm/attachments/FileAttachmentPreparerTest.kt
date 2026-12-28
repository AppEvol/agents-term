package com.appevol.agentsterm.attachments

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.appevol.agentsterm.testing.TestIo
import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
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

    @Test
    fun openStreamsVideoWithoutBufferingAndResolvesDisplayName() {
        val videoFile = TestIo.newTempFile("clip_", ".mp4")
        val payload = ByteArray(4096) { (it % 251).toByte() }
        videoFile.writeBytes(payload)
        try {
            val authority = "com.appevol.agentsterm.test.video"
            val provider =
                FakeDocumentProvider(
                    file = videoFile,
                    displayName = "PXL_20261228_145600.mp4",
                    reportedSize = payload.size.toLong(),
                    mimeType = "video/mp4",
                )
            Robolectric.buildContentProvider(FakeDocumentProvider::class.java)
                .create(authority)
                .get()
                .also { it.delegate = provider }

            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val uri = Uri.parse("content://$authority/document/video%3A3941")

            assertEquals(
                "PXL_20261228_145600.mp4",
                FileAttachmentPreparer.queryDisplayName(resolver, uri),
            )

            val prepared = FileAttachmentPreparer.open(resolver, uri, maxBytes = 10_000L).invoke()
            try {
                assertEquals("video/mp4", prepared.mimeType)
                assertEquals("PXL_20261228_145600.mp4", prepared.fileName)
                assertNull(prepared.thumbnail)
                val streaming = prepared.body as AttachmentUploadBody.Streaming
                assertEquals(payload.size.toLong(), streaming.contentLength)
                assertEquals(10_000L, streaming.maxBytes)
                assertArrayEquals(payload, streaming.inputStream.readBytes())
            } finally {
                prepared.closeQuietly()
            }

            // Reported size exceeding maxBytes fails fast with an actionable message.
            val oversized =
                assertThrows(AttachmentException::class.java) {
                    FileAttachmentPreparer.open(resolver, uri, maxBytes = 1024L).invoke()
                }
            assertTrue(oversized.message.orEmpty().contains("too large", ignoreCase = true))
        } finally {
            videoFile.delete()
        }
    }

    @Test
    fun openRejectsUnknownSizeEmptyStreamAndPreservesFirstByteWhenNonEmpty() {
        val emptyFile = TestIo.newTempFile("empty_", ".mp4")
        val nonEmptyFile = TestIo.newTempFile("nonempty_", ".mp4")
        nonEmptyFile.writeBytes(byteArrayOf(0x11, 0x22, 0x33))
        try {
            val authority = "com.appevol.agentsterm.test.unknownsize"
            val host =
                Robolectric.buildContentProvider(FakeDocumentProvider::class.java)
                    .create(authority)
                    .get()
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val uri = Uri.parse("content://$authority/document/video%3A3940")

            host.delegate =
                FakeDocumentProvider(
                    file = emptyFile,
                    displayName = "empty.mp4",
                    reportedSize = null,
                    mimeType = "video/mp4",
                )
            val emptyErr =
                assertThrows(AttachmentException::class.java) {
                    FileAttachmentPreparer.open(resolver, uri, maxBytes = 1024L).invoke()
                }
            assertTrue(emptyErr.message.orEmpty().contains("empty", ignoreCase = true))

            host.delegate =
                FakeDocumentProvider(
                    file = nonEmptyFile,
                    displayName = "short.mp4",
                    reportedSize = null,
                    mimeType = "video/mp4",
                )
            val prepared = FileAttachmentPreparer.open(resolver, uri, maxBytes = 1024L).invoke()
            try {
                val streaming = prepared.body as AttachmentUploadBody.Streaming
                assertEquals(-1L, streaming.contentLength)
                assertArrayEquals(byteArrayOf(0x11, 0x22, 0x33), streaming.inputStream.readBytes())
            } finally {
                prepared.closeQuietly()
            }
        } finally {
            emptyFile.delete()
            nonEmptyFile.delete()
        }
    }

    class FakeDocumentProvider(
        var file: File? = null,
        var displayName: String? = null,
        var reportedSize: Long? = null,
        var mimeType: String? = null,
    ) : ContentProvider() {
        var delegate: FakeDocumentProvider? = null

        private fun active(): FakeDocumentProvider = delegate ?: this

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val active = active()
            val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
            cursor.addRow(arrayOf<Any?>(active.displayName, active.reportedSize))
            return cursor
        }

        override fun getType(uri: Uri): String? = active().mimeType

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(
                checkNotNull(active().file),
                ParcelFileDescriptor.MODE_READ_ONLY,
            )

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null

        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
            0

        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int = 0
    }
}
