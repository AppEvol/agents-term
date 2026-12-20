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
    private data class CachedPreview(
        val bitmap: Bitmap,
        val etag: String?,
        val validatedEpoch: Int = 0,
    )

    private data class NotFoundEntry(val atMs: Long, val validatedEpoch: Int = 0)

    private val previewCache = LruCache<String, CachedPreview>(PREVIEW_CACHE_ENTRIES)
    private val notFoundCache = ConcurrentHashMap<String, NotFoundEntry>()
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<BytesOutcome>>()

    private sealed interface BytesOutcome {
        class Ready(
            val bytes: ByteArray,
            val mimeType: String,
            val etag: String? = null,
            val fromCache: Boolean = false,
            val validated: Boolean = true,
        ) : BytesOutcome

        data class PreviewUnchanged(val etag: String? = null) : BytesOutcome

        data object NotFound : BytesOutcome

        data class Error(val message: String? = null) : BytesOutcome
    }

    private data class DiskEntry(val bytes: ByteArray, val etag: String?, val mimeType: String)

    /** Fast synchronous lookup used by Compose before launching async loads. */
    fun cachedPreview(tabId: String, path: String): VmInlineImageOutcome? {
        val key = cacheKey(tabId, path)
        previewCache.get(key)?.let {
            return VmInlineImageOutcome.Loaded(it.bitmap)
        }
        val entry = notFoundCache[key]
        if (entry != null) {
            if (clockMs() - entry.atMs <= notFoundTtlMs) {
                return VmInlineImageOutcome.NotFound
            }
            notFoundCache.remove(key, entry)
        }
        return null
    }

    /**
     * Returns whether a cached preview or 404 entry for ([tabId], [path]) has not yet been
     * validated for [reconnectEpoch] (for example when the image card was scrolled offscreen or
     * repositioned across a reconnect).
     */
    fun needsPreviewRevalidation(tabId: String, path: String, reconnectEpoch: Int): Boolean {
        if (reconnectEpoch <= 0) return false
        val key = cacheKey(tabId, path)
        previewCache.get(key)?.let {
            return it.validatedEpoch < reconnectEpoch
        }
        notFoundCache[key]?.let {
            return it.validatedEpoch < reconnectEpoch
        }
        return false
    }

    suspend fun loadPreview(
        tabId: String,
        path: String,
        revalidate: Boolean = false,
        reconnectEpoch: Int = 0,
    ): VmInlineImageOutcome {
        val key = cacheKey(tabId, path)
        val existing = previewCache.get(key)
        val staleForEpoch =
            reconnectEpoch > 0 &&
                (existing?.validatedEpoch ?: notFoundCache[key]?.validatedEpoch ?: 0) <
                    reconnectEpoch
        val effectiveRevalidate = revalidate || staleForEpoch
        if (!effectiveRevalidate && existing != null) {
            return VmInlineImageOutcome.Loaded(existing.bitmap)
        }
        if (effectiveRevalidate) {
            notFoundCache.remove(key)
        }
        val fetched = fetchPreviewBytes(tabId, path, key, hasExistingBitmap = existing != null)
        return resolvePreviewOutcome(
            key = key,
            fetched = fetched,
            existing = existing,
            effectiveRevalidate = effectiveRevalidate,
            reconnectEpoch = reconnectEpoch,
        )
    }

    private suspend fun fetchPreviewBytes(
        tabId: String,
        path: String,
        key: String,
        hasExistingBitmap: Boolean,
    ): BytesOutcome =
        when (val initial = fetchBytesDeduped(tabId, path)) {
            is BytesOutcome.PreviewUnchanged ->
                if (hasExistingBitmap) {
                    initial
                } else {
                    fetchUnconditional(tabId, path, key)
                }

            else -> initial
        }

    private suspend fun resolvePreviewOutcome(
        key: String,
        fetched: BytesOutcome,
        existing: CachedPreview?,
        effectiveRevalidate: Boolean,
        reconnectEpoch: Int,
    ): VmInlineImageOutcome =
        when (fetched) {
            is BytesOutcome.Ready -> {
                val epochToRecord = if (fetched.validated) reconnectEpoch else 0
                if (canReuseExistingBitmap(existing, fetched)) {
                    reusePreviewBitmap(key, existing!!, fetched.etag, epochToRecord)
                } else {
                    decodeAndStorePreview(key, fetched.bytes, fetched.etag, epochToRecord)
                }
            }

            is BytesOutcome.PreviewUnchanged ->
                if (existing != null) {
                    reusePreviewBitmap(key, existing, fetched.etag ?: existing.etag, reconnectEpoch)
                } else {
                    VmInlineImageOutcome.NotFound
                }

            BytesOutcome.NotFound -> {
                markNotFound(key, reconnectEpoch)
                VmInlineImageOutcome.NotFound
            }

            is BytesOutcome.Error ->
                if (effectiveRevalidate && existing != null) {
                    VmInlineImageOutcome.Loaded(existing.bitmap)
                } else {
                    VmInlineImageOutcome.Error(fetched.message)
                }
        }

    private fun canReuseExistingBitmap(
        existing: CachedPreview?,
        fetched: BytesOutcome.Ready,
    ): Boolean {
        if (!fetched.fromCache || existing == null) return false
        if (!fetched.validated) return true
        return existing.etag != null && existing.etag == fetched.etag
    }

    private fun reusePreviewBitmap(
        key: String,
        existing: CachedPreview,
        etag: String?,
        reconnectEpoch: Int,
    ): VmInlineImageOutcome {
        notFoundCache.remove(key)
        val mergedEtag = cleanEtag(etag) ?: existing.etag
        val mergedEpoch = maxOf(existing.validatedEpoch, reconnectEpoch)
        if (mergedEtag != existing.etag || mergedEpoch != existing.validatedEpoch) {
            previewCache.put(
                key,
                existing.copy(etag = mergedEtag, validatedEpoch = mergedEpoch),
            )
        }
        return VmInlineImageOutcome.Loaded(existing.bitmap)
    }

    private suspend fun decodeAndStorePreview(
        key: String,
        bytes: ByteArray,
        etag: String?,
        reconnectEpoch: Int,
    ): VmInlineImageOutcome {
        val decoded =
            withContext(ioDispatcher) {
                ImageAttachmentPreparer.decodeUprightSampled(bytes, PREVIEW_MAX_EDGE_PX)
            }
        return if (decoded != null) {
            notFoundCache.remove(key)
            val prevEpoch = previewCache.get(key)?.validatedEpoch ?: 0
            previewCache.put(
                key,
                CachedPreview(
                    bitmap = decoded,
                    etag = cleanEtag(etag),
                    validatedEpoch = maxOf(prevEpoch, reconnectEpoch),
                ),
            )
            VmInlineImageOutcome.Loaded(decoded)
        } else {
            markNotFound(key, reconnectEpoch)
            VmInlineImageOutcome.NotFound
        }
    }

    suspend fun loadFull(tabId: String, path: String): VmInlineImageOutcome {
        val key = cacheKey(tabId, path)
        val fetched =
            when (val initial = fetchBytesDeduped(tabId, path)) {
                is BytesOutcome.PreviewUnchanged -> fetchUnconditional(tabId, path, key)
                else -> initial
            }
        return when (fetched) {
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

            is BytesOutcome.PreviewUnchanged,
            BytesOutcome.NotFound -> {
                markNotFound(key)
                VmInlineImageOutcome.NotFound
            }

            is BytesOutcome.Error -> VmInlineImageOutcome.Error(fetched.message)
        }
    }

    /** Returns raw image bytes + MIME type for sharing from the full-screen viewer. */
    suspend fun bytesForShare(tabId: String, path: String): CachedInlineImageBytes? {
        val key = cacheKey(tabId, path)
        val fetched =
            when (val initial = fetchBytesDeduped(tabId, path)) {
                is BytesOutcome.PreviewUnchanged -> fetchUnconditional(tabId, path, key)
                else -> initial
            }
        return when (fetched) {
            is BytesOutcome.Ready -> CachedInlineImageBytes(fetched.bytes, fetched.mimeType)
            is BytesOutcome.PreviewUnchanged,
            BytesOutcome.NotFound,
            is BytesOutcome.Error -> null
        }
    }

    suspend fun pruneDiskCache() {
        val dir = cacheDir ?: return
        val folder = File(dir, CACHE_FOLDER)
        withContext(ioDispatcher) { pruneDiskCacheFolder(folder, protectedStem = null) }
    }

    private fun markNotFound(key: String, reconnectEpoch: Int = 0) {
        previewCache.remove(key)
        val prevEpoch = notFoundCache[key]?.validatedEpoch ?: 0
        notFoundCache[key] =
            NotFoundEntry(atMs = clockMs(), validatedEpoch = maxOf(prevEpoch, reconnectEpoch))
    }

    private fun cleanEtag(etag: String?): String? = etag?.trim()?.takeIf { it.isNotEmpty() }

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

    private suspend fun fetchUnconditional(
        tabId: String,
        path: String,
        key: String,
    ): BytesOutcome {
        val stem = diskStem(key)
        return when (val retry = fetch(tabId, path, null)) {
            is VmInlineImageFetchResult.Ok -> {
                val etag = cleanEtag(retry.etag)
                writeDiskEntry(stem, retry.bytes, etag, retry.mimeType)
                BytesOutcome.Ready(retry.bytes, retry.mimeType, etag = etag)
            }

            VmInlineImageFetchResult.NotFound -> {
                deleteDiskEntry(stem)
                BytesOutcome.NotFound
            }

            is VmInlineImageFetchResult.NotModified -> BytesOutcome.NotFound

            is VmInlineImageFetchResult.Error -> BytesOutcome.Error(retry.message)
        }
    }

    private suspend fun fetchBytesInternal(
        tabId: String,
        path: String,
        key: String,
    ): BytesOutcome {
        val stem = diskStem(key)
        val disk = readDiskEntry(stem)
        val requestEtag = cleanEtag(disk?.etag) ?: previewCache.get(key)?.etag
        val response = fetch(tabId, path, requestEtag)
        return when (response) {
            is VmInlineImageFetchResult.Ok -> {
                val etag = cleanEtag(response.etag)
                writeDiskEntry(stem, response.bytes, etag, response.mimeType)
                BytesOutcome.Ready(response.bytes, response.mimeType, etag = etag)
            }

            is VmInlineImageFetchResult.NotModified -> {
                val effectiveEtag = cleanEtag(response.etag) ?: requestEtag
                if (disk != null) {
                    touchDiskEntry(stem)
                    BytesOutcome.Ready(
                        disk.bytes,
                        disk.mimeType,
                        etag = effectiveEtag,
                        fromCache = true,
                    )
                } else if (previewCache.get(key) != null) {
                    BytesOutcome.PreviewUnchanged(etag = effectiveEtag)
                } else {
                    // Server returned 304 without a readable local copy; fetch unconditionally.
                    fetchUnconditional(tabId, path, key)
                }
            }

            VmInlineImageFetchResult.NotFound -> {
                deleteDiskEntry(stem)
                BytesOutcome.NotFound
            }

            is VmInlineImageFetchResult.Error -> {
                // Offline fallback: serve the last cached copy if available without marking the
                // current reconnect epoch as server-validated.
                if (disk != null) {
                    BytesOutcome.Ready(
                        disk.bytes,
                        disk.mimeType,
                        etag = cleanEtag(disk.etag),
                        fromCache = true,
                        validated = false,
                    )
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
