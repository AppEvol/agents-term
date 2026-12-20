package com.appevol.agentsterm.attachments

import android.graphics.Bitmap
import android.util.LruCache
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Network response for `GET /api/tabs/{id}/image?path=...`. */
sealed interface VmInlineImageFetchResult {
    class Ok(val bytes: ByteArray, val mimeType: String, val etag: String?) :
        VmInlineImageFetchResult

    data class NotModified(val etag: String?) : VmInlineImageFetchResult

    data object NotFound : VmInlineImageFetchResult

    data class Error(val message: String? = null) : VmInlineImageFetchResult
}

/** Decoded result of loading a VM-local inline image. */
sealed interface VmInlineImageOutcome {
    class Loaded(val bitmap: Bitmap) : VmInlineImageOutcome

    data object NotFound : VmInlineImageOutcome

    data class Error(val message: String? = null) : VmInlineImageOutcome
}

data class CachedInlineImageBytes(val bytes: ByteArray, val mimeType: String)

/**
 * Loads and caches VM-hosted images referenced inline from agent chat Markdown.
 *
 * Unlike immutable user attachments, VM files can be overwritten across turns, so disk cache
 * entries persist their HTTP `ETag` and revalidate via `If-None-Match` → `304 Not Modified`.
 */
class VmInlineImageStore(
    private val cacheDir: File?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxDiskCacheBytes: Long = DEFAULT_MAX_DISK_CACHE_BYTES,
    private val maxDiskCacheAgeMs: Long = DEFAULT_MAX_DISK_CACHE_AGE_MS,
    private val notFoundTtlMs: Long = DEFAULT_NOT_FOUND_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val fetch:
        suspend (tabId: String, path: String, ifNoneMatch: String?) -> VmInlineImageFetchResult,
) {
    private val previewCache = LruCache<String, Bitmap>(PREVIEW_CACHE_ENTRIES)
    private val notFoundCache = ConcurrentHashMap<String, Long>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<BytesOutcome>>()

    private sealed interface BytesOutcome {
        class Ready(val bytes: ByteArray, val mimeType: String) : BytesOutcome

        data object NotFound : BytesOutcome

        data class Error(val message: String? = null) : BytesOutcome
    }

    private data class DiskEntry(val bytes: ByteArray, val etag: String?, val mimeType: String)

    /** Fast synchronous lookup used by Compose before launching async loads. */
    fun cachedPreview(tabId: String, path: String): VmInlineImageOutcome? {
        val key = cacheKey(tabId, path)
        previewCache.get(key)?.let {
            return VmInlineImageOutcome.Loaded(it)
        }
        val notFoundAt = notFoundCache[key]
        if (notFoundAt != null) {
            if (clockMs() - notFoundAt <= notFoundTtlMs) {
                return VmInlineImageOutcome.NotFound
            }
            notFoundCache.remove(key, notFoundAt)
        }
        return null
    }

    suspend fun loadPreview(tabId: String, path: String): VmInlineImageOutcome {
        val key = cacheKey(tabId, path)
        previewCache.get(key)?.let {
            return VmInlineImageOutcome.Loaded(it)
        }
        return when (val fetched = fetchBytesDeduped(tabId, path)) {
            is BytesOutcome.Ready -> {
                val decoded =
                    withContext(ioDispatcher) {
                        ImageAttachmentPreparer.decodeUprightSampled(
                            fetched.bytes,
                            PREVIEW_MAX_EDGE_PX,
                        )
                    }
                if (decoded != null) {
                    notFoundCache.remove(key)
                    previewCache.put(key, decoded)
                    VmInlineImageOutcome.Loaded(decoded)
                } else {
                    markNotFound(key)
                    VmInlineImageOutcome.NotFound
                }
            }

            BytesOutcome.NotFound -> {
                markNotFound(key)
                VmInlineImageOutcome.NotFound
            }

            is BytesOutcome.Error -> VmInlineImageOutcome.Error(fetched.message)
        }
    }

    suspend fun loadFull(tabId: String, path: String): VmInlineImageOutcome {
        val key = cacheKey(tabId, path)
        return when (val fetched = fetchBytesDeduped(tabId, path)) {
            is BytesOutcome.Ready -> {
                val decoded =
                    withContext(ioDispatcher) {
                        ImageAttachmentPreparer.decodeUprightSampled(
                            fetched.bytes,
                            ImageAttachmentPreparer.MAX_EDGE_PX,
                        )
                    }
                if (decoded != null) {
                    notFoundCache.remove(key)
                    VmInlineImageOutcome.Loaded(decoded)
                } else {
                    markNotFound(key)
                    VmInlineImageOutcome.NotFound
                }
            }

            BytesOutcome.NotFound -> {
                markNotFound(key)
                VmInlineImageOutcome.NotFound
            }

            is BytesOutcome.Error -> VmInlineImageOutcome.Error(fetched.message)
        }
    }

    /** Returns raw image bytes + MIME type for sharing from the full-screen viewer. */
    suspend fun bytesForShare(tabId: String, path: String): CachedInlineImageBytes? =
        when (val fetched = fetchBytesDeduped(tabId, path)) {
            is BytesOutcome.Ready -> CachedInlineImageBytes(fetched.bytes, fetched.mimeType)
            BytesOutcome.NotFound,
            is BytesOutcome.Error -> null
        }

    suspend fun pruneDiskCache() {
        val dir = cacheDir ?: return
        val folder = File(dir, CACHE_FOLDER)
        withContext(ioDispatcher) { pruneDiskCacheFolder(folder, protectedStem = null) }
    }

    private fun markNotFound(key: String) {
        previewCache.remove(key)
        notFoundCache[key] = clockMs()
    }

    private suspend fun fetchBytesDeduped(tabId: String, path: String): BytesOutcome {
        val key = cacheKey(tabId, path)
        while (true) {
            val existing = inFlight[key]
            if (existing != null) {
                try {
                    return existing.await()
                } catch (_: CancellationException) {
                    // Only propagate cancellation if this caller was cancelled; if the leader
                    // caller was cancelled while leaving the viewport, retry and take over.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            val created = CompletableDeferred<BytesOutcome>()
            if (inFlight.putIfAbsent(key, created) != null) continue
            return runDedupedFetch(tabId, path, key, created)
        }
    }

    private suspend fun runDedupedFetch(
        tabId: String,
        path: String,
        key: String,
        deferred: CompletableDeferred<BytesOutcome>,
    ): BytesOutcome {
        var completed = false
        try {
            val outcome = fetchBytesInternal(tabId, path, key)
            completed = true
            inFlight.remove(key, deferred)
            deferred.complete(outcome)
            return outcome
        } finally {
            // Remove from inFlight before cancelling deferred so active waiters immediately
            // take over with a fresh entry instead of observing the dying deferred.
            inFlight.remove(key, deferred)
            if (!completed && !deferred.isCompleted) deferred.cancel()
        }
    }

    private suspend fun fetchBytesInternal(
        tabId: String,
        path: String,
        key: String,
    ): BytesOutcome {
        val stem = diskStem(key)
        val disk = readDiskEntry(stem)
        val response = fetch(tabId, path, disk?.etag)
        return when (response) {
            is VmInlineImageFetchResult.Ok -> {
                writeDiskEntry(stem, response.bytes, response.etag, response.mimeType)
                BytesOutcome.Ready(response.bytes, response.mimeType)
            }

            is VmInlineImageFetchResult.NotModified -> {
                if (disk != null) {
                    touchDiskEntry(stem)
                    BytesOutcome.Ready(disk.bytes, disk.mimeType)
                } else {
                    // Server returned 304 without a readable local copy; fetch unconditionally.
                    when (val retry = fetch(tabId, path, null)) {
                        is VmInlineImageFetchResult.Ok -> {
                            writeDiskEntry(stem, retry.bytes, retry.etag, retry.mimeType)
                            BytesOutcome.Ready(retry.bytes, retry.mimeType)
                        }

                        VmInlineImageFetchResult.NotFound -> {
                            deleteDiskEntry(stem)
                            BytesOutcome.NotFound
                        }

                        is VmInlineImageFetchResult.NotModified -> BytesOutcome.NotFound

                        is VmInlineImageFetchResult.Error -> BytesOutcome.Error(retry.message)
                    }
                }
            }

            VmInlineImageFetchResult.NotFound -> {
                deleteDiskEntry(stem)
                BytesOutcome.NotFound
            }

            is VmInlineImageFetchResult.Error -> {
                // Offline fallback: serve the last cached copy if available.
                if (disk != null) {
                    BytesOutcome.Ready(disk.bytes, disk.mimeType)
                } else {
                    BytesOutcome.Error(response.message)
                }
            }
        }
    }

    private suspend fun readDiskEntry(stem: String): DiskEntry? {
        val folder = cacheFolder() ?: return null
        return withContext(ioDispatcher) {
            runCatching {
                val bin = File(folder, "$stem.bin")
                if (!bin.isFile) return@runCatching null
                val now = clockMs()
                if (isExpired(bin, now)) {
                    bin.delete()
                    File(folder, "$stem.meta").delete()
                    return@runCatching null
                }
                val bytes = bin.readBytes()
                if (bytes.isEmpty()) return@runCatching null
                val metaLines =
                    File(folder, "$stem.meta").takeIf { it.isFile }?.readLines().orEmpty()
                val etag = metaLines.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }
                val mimeType =
                    metaLines.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() } ?: "image/png"
                DiskEntry(bytes = bytes, etag = etag, mimeType = mimeType)
            }
                .getOrNull()
        }
    }

    private suspend fun touchDiskEntry(stem: String) {
        val folder = cacheFolder() ?: return
        withContext(ioDispatcher) {
            runCatching {
                val now = clockMs()
                File(folder, "$stem.bin").setLastModified(now)
                File(folder, "$stem.meta").setLastModified(now)
            }
        }
    }

    private suspend fun writeDiskEntry(
        stem: String,
        bytes: ByteArray,
        etag: String?,
        mimeType: String,
    ) {
        val folder = cacheFolder() ?: return
        if (bytes.size.toLong() > maxDiskCacheBytes) return
        withContext(ioDispatcher) {
            runCatching {
                folder.mkdirs()
                val bin = File(folder, "$stem.bin")
                val meta = File(folder, "$stem.meta")
                atomicWrite(folder, bin, bytes)
                val metaPayload = "${etag.orEmpty()}\n$mimeType\n".toByteArray(Charsets.UTF_8)
                atomicWrite(folder, meta, metaPayload)
                val now = clockMs()
                bin.setLastModified(now)
                meta.setLastModified(now)
                pruneDiskCacheFolder(folder, protectedStem = stem)
            }
        }
    }

    private fun atomicWrite(folder: File, dest: File, payload: ByteArray) {
        val temp = File.createTempFile("${dest.name}.", ".tmp", folder)
        var renamed = false
        try {
            temp.writeBytes(payload)
            renamed = temp.renameTo(dest)
            if (!renamed) {
                dest.writeBytes(payload)
            }
        } finally {
            if (!renamed) temp.delete()
        }
    }

    private suspend fun deleteDiskEntry(stem: String) {
        val folder = cacheFolder() ?: return
        withContext(ioDispatcher) {
            runCatching {
                File(folder, "$stem.bin").delete()
                File(folder, "$stem.meta").delete()
            }
        }
    }

    private fun isExpired(file: File, nowMs: Long): Boolean {
        if (maxDiskCacheAgeMs <= 0L) return true
        return nowMs - file.lastModified() > maxDiskCacheAgeMs
    }

    private fun pruneDiskCacheFolder(folder: File, protectedStem: String?) {
        if (!folder.isDirectory) return
        val entries = folder.listFiles()?.filter { it.isFile } ?: return
        val now = clockMs()
        val survivingBins = mutableListOf<File>()
        for (file in entries) {
            val stem = file.name.substringBeforeLast('.')
            if (stem == protectedStem) {
                if (file.name.endsWith(".bin")) survivingBins += file
            } else if (file.name.endsWith(".tmp") || isExpired(file, now)) {
                runCatching { file.delete() }
            } else if (file.name.endsWith(".bin")) {
                survivingBins += file
            }
        }
        var totalBytes = survivingBins.sumOf { it.length() }
        if (totalBytes <= maxDiskCacheBytes) return

        val evictable =
            survivingBins
                .filter { it.name.removeSuffix(".bin") != protectedStem }
                .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        for (bin in evictable) {
            if (totalBytes <= maxDiskCacheBytes) break
            val size = bin.length()
            val stem = bin.name.removeSuffix(".bin")
            if (runCatching { bin.delete() }.getOrDefault(false)) {
                runCatching { File(folder, "$stem.meta").delete() }
                totalBytes -= size
            }
        }
    }

    private fun cacheFolder(): File? = cacheDir?.let { File(it, CACHE_FOLDER) }

    private fun cacheKey(tabId: String, path: String): String = "$tabId\u0000$path"

    private fun diskStem(key: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return buildString(digest.size * 2) {
            for (b in digest) {
                append(HEX[(b.toInt() ushr 4) and 0x0f])
                append(HEX[b.toInt() and 0x0f])
            }
        }
    }

    companion object {
        const val CACHE_FOLDER = "vm_inline_images"
        const val DEFAULT_MAX_DISK_CACHE_BYTES = 50L * 1024 * 1024
        const val DEFAULT_MAX_DISK_CACHE_AGE_MS = 7L * 24 * 60 * 60 * 1000
        const val DEFAULT_NOT_FOUND_TTL_MS = 15_000L
        const val PREVIEW_MAX_EDGE_PX = 1024
        private const val PREVIEW_CACHE_ENTRIES = 48
        private const val HEX = "0123456789abcdef"
    }
}
