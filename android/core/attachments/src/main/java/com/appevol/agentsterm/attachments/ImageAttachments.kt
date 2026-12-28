package com.appevol.agentsterm.attachments

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import android.util.LruCache
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** An image made ready for upload, with a small preview for the composer. */
class PreparedImage(
    val bytes: ByteArray,
    val mimeType: String,
    val thumbnail: Bitmap,
)

/** Bytes or a live stream ready to upload without holding large files in memory. */
sealed interface AttachmentUploadBody {
    /** Exact byte length when known, or `-1L` when unknown (chunked streaming). */
    val contentLength: Long

    class InMemory(val bytes: ByteArray) : AttachmentUploadBody {
        override val contentLength: Long
            get() = bytes.size.toLong()
    }

    /** Streams directly from an already-opened [InputStream] up to [maxBytes]. */
    class Streaming(
        val inputStream: InputStream,
        override val contentLength: Long,
        val maxBytes: Long,
    ) : AttachmentUploadBody
}

/** Any attachment (image or file) made ready for upload, with an optional thumbnail preview. */
class PreparedAttachment(
    val body: AttachmentUploadBody,
    val mimeType: String,
    val fileName: String? = null,
    val thumbnail: Bitmap? = null,
) {
    constructor(
        bytes: ByteArray,
        mimeType: String,
        fileName: String? = null,
        thumbnail: Bitmap? = null,
    ) : this(
        body = AttachmentUploadBody.InMemory(bytes),
        mimeType = mimeType,
        fileName = fileName,
        thumbnail = thumbnail,
    )

    val bytes: ByteArray
        get() = (body as? AttachmentUploadBody.InMemory)?.bytes ?: ByteArray(0)

    val sizeBytes: Long?
        get() = body.contentLength.takeIf { it >= 0L }

    fun closeQuietly() {
        val stream = (body as? AttachmentUploadBody.Streaming)?.inputStream ?: return
        try {
            stream.close()
        } catch (_: IOException) {
            // Best-effort cleanup on cancellation or failed upload.
        }
    }
}

/** A problem with an attachment the user tried to add; [message] is shown to the user. */
open class AttachmentException(message: String) : IOException(message)

/** A problem with an image the user tried to attach; [message] is shown to the user. */
class ImageAttachmentException(message: String) : AttachmentException(message)

/**
 * Turns an image picked on the phone into bytes worth uploading: photos are scaled down and
 * re-encoded so they travel quickly over mobile data, while small images go through untouched.
 */
object ImageAttachmentPreparer {
    const val MAX_EDGE_PX = 2048
    const val THUMBNAIL_EDGE_PX = 256

    /** Images at most this big, and no larger than [MAX_EDGE_PX], are uploaded as they are. */
    const val PASSTHROUGH_MAX_BYTES = 1536 * 1024

    private const val MAX_SOURCE_BYTES = 64L * 1024 * 1024
    private const val LOSSLESS_MAX_BYTES = 3 * 1024 * 1024
    private const val JPEG_START_QUALITY = 85
    private const val JPEG_MIN_QUALITY = 40
    private const val JPEG_QUALITY_STEP = 15
    private const val MIME_JPEG = "image/jpeg"
    private const val MIME_PNG = "image/png"
    private val passthroughMimeTypes = setOf(MIME_PNG, MIME_JPEG, "image/gif", "image/webp")

    /** The size an image of [width] x [height] is scaled to so its long edge fits [maxEdge]. */
    fun targetSize(width: Int, height: Int, maxEdge: Int): Pair<Int, Int> {
        val longEdge = max(width, height)
        if (longEdge <= maxEdge) return width to height
        val scale = maxEdge.toFloat() / longEdge
        return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
    }

    /** The largest power-of-two subsampling that still leaves the long edge at least [maxEdge]. */
    fun sampleSizeFor(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        while (max(width, height) / (sample * 2) >= maxEdge) sample *= 2
        return sample
    }

    /**
     * Opens [uri] immediately and returns the work of reading and preparing it, to run off the main
     * thread. A pasted image may only be readable while the paste is being handled, but a stream
     * opened in time stays readable.
     */
    fun open(resolver: ContentResolver, uri: Uri, maxBytes: Long): () -> PreparedImage {
        val opened = runCatching { resolver.openInputStream(uri) }
        return {
            val input =
                opened.getOrElse {
                    throw ImageAttachmentException("The app is not allowed to read that image")
                } ?: throw ImageAttachmentException("That image could not be opened")
            prepare(input.use { readCapped(it) }, maxBytes)
        }
    }

    fun prepare(source: ByteArray, maxBytes: Long): PreparedImage {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source, 0, source.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw ImageAttachmentException("That file is not an image the app can read")
        }
        val sourceMime = bounds.outMimeType.orEmpty().lowercase()
        val rotation = exifRotationDegrees(source)
        val fitsAsIs =
            max(bounds.outWidth, bounds.outHeight) <= MAX_EDGE_PX &&
                rotation == 0 &&
                sourceMime in passthroughMimeTypes &&
                source.size <= minOf(PASSTHROUGH_MAX_BYTES.toLong(), maxBytes)

        val decoded =
            decodeSampled(source, MAX_EDGE_PX)
                ?: throw ImageAttachmentException("That file is not an image the app can read")
        val upright = rotate(scaleToFit(decoded, MAX_EDGE_PX), rotation)
        val thumbnail = scaleToFit(upright, THUMBNAIL_EDGE_PX)
        if (fitsAsIs) {
            return PreparedImage(source, sourceMime, thumbnail)
        }
        val (bytes, mime) =
            encode(upright, preferLossless = sourceMime == MIME_PNG, maxBytes = maxBytes)
        return PreparedImage(bytes, mime, thumbnail)
    }

    /** Decodes [bytes] into an upright bitmap whose long edge is at most about [maxEdge]. */
    fun decodeUprightSampled(bytes: ByteArray, maxEdge: Int): Bitmap? {
        val decoded = decodeSampled(bytes, maxEdge) ?: return null
        val rotation = exifRotationDegrees(bytes)
        return rotate(decoded, rotation)
    }

    /** Decodes [bytes] into a bitmap whose long edge is at most about [maxEdge]. */
    fun decodeSampled(bytes: ByteArray, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight, maxEdge)
            }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    fun scaleToFit(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val (w, h) = targetSize(bitmap.width, bitmap.height, maxEdge)
        if (w == bitmap.width && h == bitmap.height) return bitmap
        return bitmap.scale(w, h)
    }

    private fun readCapped(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            if (out.size() > MAX_SOURCE_BYTES) {
                throw ImageAttachmentException("That image is too large to attach")
            }
        }
        return out.toByteArray()
    }

    private fun exifRotationDegrees(source: ByteArray): Int = runCatching {
        val orientation =
            ExifInterface(ByteArrayInputStream(source))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }
        .getOrDefault(0)

    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0) return bitmap
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun encode(
        bitmap: Bitmap,
        preferLossless: Boolean,
        maxBytes: Long,
    ): Pair<ByteArray, String> {
        if (preferLossless) {
            // Screenshots stay PNG so their text remains sharp, unless that is too heavy.
            val png = compress(bitmap, Bitmap.CompressFormat.PNG, 100)
            if (png.size <= minOf(LOSSLESS_MAX_BYTES.toLong(), maxBytes)) return png to MIME_PNG
        }
        val opaque = flattenOnWhite(bitmap)
        var quality = JPEG_START_QUALITY
        while (true) {
            val jpeg = compress(opaque, Bitmap.CompressFormat.JPEG, quality)
            if (jpeg.size <= maxBytes) return jpeg to MIME_JPEG
            if (quality <= JPEG_MIN_QUALITY) {
                throw ImageAttachmentException("That image is too large to attach")
            }
            quality = max(JPEG_MIN_QUALITY, quality - JPEG_QUALITY_STEP)
        }
    }

    private fun compress(bitmap: Bitmap, format: Bitmap.CompressFormat, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(format, quality, out)
        return out.toByteArray()
    }

    /** JPEG has no transparency; without this, transparent areas would turn black. */
    private fun flattenOnWhite(bitmap: Bitmap): Bitmap {
        if (!bitmap.hasAlpha()) return bitmap
        val flat = createBitmap(bitmap.width, bitmap.height)
        Canvas(flat).apply {
            drawColor(Color.WHITE)
            drawBitmap(bitmap, 0f, 0f, null)
        }
        return flat
    }
}

/**
 * Loads the images of sent messages for the transcript. Attachments never change once stored on the
 * VM, so each is downloaded once and kept in a bounded size/age disk cache inside the app's cache
 * folder.
 */
class AttachmentImageStore(
    private val cacheDir: File?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxDiskCacheBytes: Long = DEFAULT_MAX_DISK_CACHE_BYTES,
    private val maxDiskCacheAgeMs: Long = DEFAULT_MAX_DISK_CACHE_AGE_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val downloadToFile:
        (suspend (tabId: String, attachmentId: String, target: File) -> Result<Long>)? =
        null,
    private val download: suspend (tabId: String, attachmentId: String) -> Result<ByteArray>,
) {
    private val thumbnails = LruCache<String, Bitmap>(THUMBNAIL_CACHE_ENTRIES)

    fun cachedThumbnail(attachmentId: String): Bitmap? = thumbnails.get(attachmentId)

    /** Remembers the preview of an image the user just uploaded, so sending it shows no reload. */
    fun rememberThumbnail(attachmentId: String, thumbnail: Bitmap) {
        thumbnails.put(attachmentId, thumbnail)
    }

    suspend fun thumbnail(tabId: String, attachmentId: String): Bitmap? {
        cachedThumbnail(attachmentId)?.let {
            return it
        }
        val decoded =
            load(tabId, attachmentId, ImageAttachmentPreparer.THUMBNAIL_EDGE_PX * 2) ?: return null
        thumbnails.put(attachmentId, decoded)
        return decoded
    }

    suspend fun fullImage(tabId: String, attachmentId: String): Bitmap? =
        load(tabId, attachmentId, ImageAttachmentPreparer.MAX_EDGE_PX)

    private suspend fun load(tabId: String, attachmentId: String, maxEdge: Int): Bitmap? {
        val bytes = bytesFor(tabId, attachmentId) ?: return null
        return withContext(ioDispatcher) {
            ImageAttachmentPreparer.decodeUprightSampled(bytes, maxEdge)
        }
    }

    suspend fun pruneDiskCache() {
        val dir = cacheDir ?: return
        val folder = File(dir, CACHE_FOLDER)
        withContext(ioDispatcher) { pruneDiskCacheFolder(folder, protectedFile = null) }
    }

    /**
     * Writes an attachment directly to [target] without buffering large files in heap memory.
     * Reuses the disk cache when present; otherwise streams from [downloadToFile] when available.
     */
    suspend fun exportToFile(tabId: String, attachmentId: String, target: File): Boolean {
        val cached = cacheFile(attachmentId)
        if (cached != null && copyValidCacheFile(cached, target)) {
            return true
        }
        val streamDownload = downloadToFile
        if (streamDownload != null) {
            return streamDownload(tabId, attachmentId, target).isSuccess
        }
        val bytes = bytesFor(tabId, attachmentId) ?: return false
        return withContext(ioDispatcher) {
            runCatching {
                target.parentFile?.mkdirs()
                target.writeBytes(bytes)
            }
                .isSuccess
        }
    }

    private suspend fun copyValidCacheFile(cached: File, target: File): Boolean =
        withContext(ioDispatcher) {
            runCatching {
                    if (!cached.isFile) return@runCatching false
                    val now = clockMs()
                    if (isExpired(cached, now)) {
                        cached.delete()
                        return@runCatching false
                    }
                    if (cached.length() <= 0L) return@runCatching false
                    target.parentFile?.mkdirs()
                    cached.inputStream().use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    cached.setLastModified(now)
                    true
                }
                .getOrDefault(false)
        }

    suspend fun bytesFor(tabId: String, attachmentId: String): ByteArray? {
        val cached = cacheFile(attachmentId)
        if (cached != null) {
            val onDisk =
                withContext(ioDispatcher) {
                    runCatching {
                        if (!cached.isFile) return@runCatching null
                        val now = clockMs()
                        if (isExpired(cached, now)) {
                            cached.delete()
                            return@runCatching null
                        }
                        cached
                            .readBytes()
                            .takeIf { it.isNotEmpty() }
                            ?.also {
                                cached.setLastModified(now)
                            }
                    }
                        .getOrNull()
                }
            if (onDisk != null) return onDisk
        }
        val downloaded = download(tabId, attachmentId).getOrNull() ?: return null
        if (cached != null && downloaded.size.toLong() <= maxDiskCacheBytes) {
            withContext(ioDispatcher) {
                runCatching {
                    val parent = cached.parentFile ?: return@runCatching
                    parent.mkdirs()
                    val temp = File.createTempFile("${cached.name}.", ".tmp", parent)
                    var renamed = false
                    try {
                        temp.writeBytes(downloaded)
                        renamed = temp.renameTo(cached)
                        if (!renamed) {
                            cached.writeBytes(downloaded)
                        }
                        cached.setLastModified(clockMs())
                    } finally {
                        if (!renamed) temp.delete()
                    }
                    pruneDiskCacheFolder(parent, protectedFile = cached)
                }
            }
        }
        return downloaded
    }

    private fun isExpired(file: File, nowMs: Long): Boolean {
        if (maxDiskCacheAgeMs <= 0L) return true
        val ageMs = nowMs - file.lastModified()
        return ageMs > maxDiskCacheAgeMs
    }

    private fun pruneDiskCacheFolder(folder: File, protectedFile: File?) {
        if (!folder.isDirectory) return
        val entries = folder.listFiles()?.filter { it.isFile } ?: return
        val now = clockMs()
        val surviving = mutableListOf<File>()
        for (file in entries) {
            if (file == protectedFile) {
                surviving += file
            } else if (file.name.endsWith(".tmp") || isExpired(file, now)) {
                runCatching { file.delete() }
            } else {
                surviving += file
            }
        }

        var totalBytes = surviving.sumOf { it.length() }
        if (totalBytes <= maxDiskCacheBytes) return

        val evictable =
            surviving
                .filter { it != protectedFile }
                .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (file in evictable) {
            if (totalBytes <= maxDiskCacheBytes) break
            val size = file.length()
            if (runCatching { file.delete() }.getOrDefault(false)) {
                totalBytes -= size
            }
        }
    }

    private fun cacheFile(attachmentId: String): File? {
        val dir = cacheDir ?: return null
        if (!SAFE_ID.matches(attachmentId)) return null
        return File(File(dir, CACHE_FOLDER), attachmentId)
    }

    companion object {
        const val CACHE_FOLDER = "attachment_images"
        const val DEFAULT_MAX_DISK_CACHE_BYTES = 50L * 1024 * 1024
        const val DEFAULT_MAX_DISK_CACHE_AGE_MS = 14L * 24 * 60 * 60 * 1000
        private const val THUMBNAIL_CACHE_ENTRIES = 64
        private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,80}$")
    }
}
