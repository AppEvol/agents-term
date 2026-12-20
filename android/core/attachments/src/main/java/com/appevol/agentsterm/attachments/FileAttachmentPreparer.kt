package com.appevol.agentsterm.attachments

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.appevol.agentsterm.data.PREVIEWABLE_IMAGE_MIME_TYPES
import com.appevol.agentsterm.data.formatAttachmentBytes
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Reads an arbitrary file picked via Android's document picker without recompressing it.
 *
 * Opens the input stream and queries display name / size immediately on the calling thread while
 * transient document URI permissions are active, then streams and bounds the bytes off the main
 * thread.
 */
object FileAttachmentPreparer {
    private const val FALLBACK_MIME_TYPE = "application/octet-stream"
    private const val READ_BUFFER_BYTES = 64 * 1024

    fun open(resolver: ContentResolver, uri: Uri, maxBytes: Long): () -> PreparedAttachment {
        val meta = queryMeta(resolver, uri)
        val mime =
            runCatching { resolver.getType(uri) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                ?: FALLBACK_MIME_TYPE
        val opened = runCatching { resolver.openInputStream(uri) }
        return { readOpenedStream(opened, meta, mime, maxBytes) }
    }

    private fun readOpenedStream(
        opened: Result<InputStream?>,
        meta: DocumentMeta,
        mime: String,
        maxBytes: Long,
    ): PreparedAttachment {
        val input =
            opened.getOrElse {
                throw AttachmentException("The app is not allowed to read that file")
            } ?: throw AttachmentException("That file could not be opened")
        return input.use { stream ->
            checkSizeCap(meta.size, maxBytes)
            val bytes = readCapped(stream, maxBytes)
            prepare(
                bytes = bytes,
                mimeType = mime,
                fileName = meta.displayName,
                maxBytes = maxBytes,
            )
        }
    }

    private fun checkSizeCap(reportedSize: Long?, maxBytes: Long) {
        if (reportedSize != null && maxBytes > 0L && reportedSize > maxBytes) {
            throw AttachmentException(
                "That file is too large (max ${formatAttachmentBytes(maxBytes)})",
            )
        }
    }

    fun prepare(
        bytes: ByteArray,
        mimeType: String,
        fileName: String?,
        maxBytes: Long,
    ): PreparedAttachment {
        if (bytes.isEmpty()) {
            throw AttachmentException("That file is empty")
        }
        if (maxBytes > 0L && bytes.size.toLong() > maxBytes) {
            throw AttachmentException(
                "That file is too large (max ${formatAttachmentBytes(maxBytes)})",
            )
        }
        val effectiveMime = mimeType.trim().ifEmpty { FALLBACK_MIME_TYPE }
        val cleanName = fileName?.trim()?.takeIf { it.isNotEmpty() }
        val thumbnail =
            if (effectiveMime.lowercase() in PREVIEWABLE_IMAGE_MIME_TYPES) {
                runCatching {
                    ImageAttachmentPreparer.decodeUprightSampled(
                        bytes,
                        ImageAttachmentPreparer.THUMBNAIL_EDGE_PX,
                    )
                }
                    .getOrNull()
            } else {
                null
            }
        return PreparedAttachment(
            bytes = bytes,
            mimeType = effectiveMime,
            fileName = cleanName,
            thumbnail = thumbnail,
        )
    }

    private fun readCapped(input: InputStream, maxBytes: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (maxBytes > 0L && out.size().toLong() > maxBytes) {
                throw AttachmentException(
                    "That file is too large (max ${formatAttachmentBytes(maxBytes)})",
                )
            }
        }
        return out.toByteArray()
    }

    private data class DocumentMeta(
        val displayName: String?,
        val size: Long?,
    )

    private fun queryMeta(resolver: ContentResolver, uri: Uri): DocumentMeta {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val queried = runCatching {
            resolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name =
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        cursor.getString(nameIdx)?.trim()?.takeIf { it.isNotEmpty() }
                    } else {
                        null
                    }
                val size =
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        cursor.getLong(sizeIdx).takeIf { it >= 0L }
                    } else {
                        null
                    }
                DocumentMeta(displayName = name, size = size)
            }
        }
            .getOrNull()
        val fallbackName =
            uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')?.trim()?.takeIf {
                it.isNotEmpty()
            }
        return DocumentMeta(
            displayName = queried?.displayName ?: fallbackName,
            size = queried?.size,
        )
    }
}
