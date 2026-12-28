package com.appevol.agentsterm.attachments

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import com.appevol.agentsterm.data.PREVIEWABLE_IMAGE_MIME_TYPES
import com.appevol.agentsterm.data.formatAttachmentBytes
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.PushbackInputStream

/**
 * Prepares an arbitrary file or video picked via Android's document or media picker without
 * recompressing it.
 *
 * Opens the input stream and queries display name / size immediately on the calling thread while
 * transient URI permissions are active. Non-image files (including videos) stay streaming so large
 * uploads never buffer their full payload into JVM heap memory.
 */
object FileAttachmentPreparer {
    private const val FALLBACK_MIME_TYPE = "application/octet-stream"
    private const val READ_BUFFER_BYTES = 64 * 1024
    private const val MAX_IN_MEMORY_THUMBNAIL_IMAGE_BYTES = 25L * 1024 * 1024

    fun queryDisplayName(resolver: ContentResolver, uri: Uri): String? =
        queryMeta(resolver, uri).displayName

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
        var handedOff = false
        try {
            checkReportedSize(meta.size, maxBytes)
            val effectiveMime = mime.trim().ifEmpty { FALLBACK_MIME_TYPE }
            val cleanName = meta.displayName?.trim()?.takeIf { it.isNotEmpty() }
            if (shouldBufferForImageThumbnail(effectiveMime, meta.size, maxBytes)) {
                val bytes = input.use { readCapped(it, maxBytes) }
                handedOff = true
                return prepare(
                    bytes = bytes,
                    mimeType = effectiveMime,
                    fileName = cleanName,
                    maxBytes = maxBytes,
                )
            }
            val uploadStream = ensureNonEmptyStream(input, meta.size)
            handedOff = true
            return PreparedAttachment(
                body =
                    AttachmentUploadBody.Streaming(
                        inputStream = uploadStream,
                        contentLength = meta.size ?: -1L,
                        maxBytes = maxBytes,
                    ),
                mimeType = effectiveMime,
                fileName = cleanName,
                thumbnail = null,
            )
        } finally {
            if (!handedOff) {
                try {
                    input.close()
                } catch (_: java.io.IOException) {
                    // Best-effort cleanup before rethrowing preparation failure.
                }
            }
        }
    }

    private fun shouldBufferForImageThumbnail(
        mime: String,
        reportedSize: Long?,
        maxBytes: Long,
    ): Boolean {
        if (mime.lowercase() !in PREVIEWABLE_IMAGE_MIME_TYPES) return false
        val effectiveCap =
            if (maxBytes > 0L) minOf(maxBytes, MAX_IN_MEMORY_THUMBNAIL_IMAGE_BYTES)
            else MAX_IN_MEMORY_THUMBNAIL_IMAGE_BYTES
        return reportedSize != null && reportedSize <= effectiveCap
    }

    private fun ensureNonEmptyStream(input: InputStream, reportedSize: Long?): InputStream {
        if (reportedSize != null) return input
        val pushback = PushbackInputStream(input, 1)
        val firstByte = pushback.read()
        if (firstByte < 0) {
            throw AttachmentException("That file is empty")
        }
        pushback.unread(firstByte)
        return pushback
    }

    private fun checkReportedSize(reportedSize: Long?, maxBytes: Long) {
        if (reportedSize == 0L) {
            throw AttachmentException("That file is empty")
        }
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
