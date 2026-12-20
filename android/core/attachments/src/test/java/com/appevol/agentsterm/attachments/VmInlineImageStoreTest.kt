package com.appevol.agentsterm.attachments

import android.graphics.Bitmap
import android.graphics.Color
import com.appevol.agentsterm.testing.TestIo
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class VmInlineImageStoreTest {
    @get:Rule val tempFolder = TemporaryFolder()

    private fun solidPng(width: Int, height: Int, color: Int): ByteArray {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(color)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

    @Test
    fun cachesInMemoryAndRevalidatesDiskWithEtagAcrossStoreRestarts() = runBlocking {
        val pngV1 = solidPng(48, 32, Color.RED)
        val pngV2 = solidPng(64, 40, Color.BLUE)
        var currentEtag = "\"v1\""
        var currentBytes = pngV1
        val seenIfNoneMatch = mutableListOf<String?>()
        val fetchCount = AtomicInteger(0)

        fun makeStore(): VmInlineImageStore =
            VmInlineImageStore(cacheDir = tempFolder.root) { _, _, ifNoneMatch ->
                fetchCount.incrementAndGet()
                seenIfNoneMatch += ifNoneMatch
                if (ifNoneMatch == currentEtag) {
                    VmInlineImageFetchResult.NotModified(currentEtag)
                } else {
                    VmInlineImageFetchResult.Ok(currentBytes, "image/png", currentEtag)
                }
            }

        val store1 = makeStore()
        assertNull(store1.cachedPreview("tab_1", "/tmp/a.png"))

        val first = store1.loadPreview("tab_1", "/tmp/a.png")
        assertTrue(first is VmInlineImageOutcome.Loaded)
        assertEquals(48, (first as VmInlineImageOutcome.Loaded).bitmap.width)
        assertEquals(listOf<String?>(null), seenIfNoneMatch)

        // Second call hits synchronous memory cache with no network round-trip.
        assertTrue(store1.cachedPreview("tab_1", "/tmp/a.png") is VmInlineImageOutcome.Loaded)
        assertTrue(store1.loadPreview("tab_1", "/tmp/a.png") is VmInlineImageOutcome.Loaded)
        assertEquals(1, fetchCount.get())

        // Cold restart: sends stored ETag, receives 304, decodes from disk.
        val store2 = makeStore()
        val revalidated = store2.loadPreview("tab_1", "/tmp/a.png")
        assertTrue(revalidated is VmInlineImageOutcome.Loaded)
        assertEquals(48, (revalidated as VmInlineImageOutcome.Loaded).bitmap.width)
        assertEquals(listOf(null, "\"v1\""), seenIfNoneMatch)

        // Overwrite file on VM (new ETag) -> cold store downloads updated bytes.
        currentEtag = "\"v2\""
        currentBytes = pngV2
        val store3 = makeStore()
        val updated = store3.loadPreview("tab_1", "/tmp/a.png")
        assertTrue(updated is VmInlineImageOutcome.Loaded)
        assertEquals(64, (updated as VmInlineImageOutcome.Loaded).bitmap.width)
        assertEquals(listOf(null, "\"v1\"", "\"v1\""), seenIfNoneMatch)
    }

    @Test
    fun offlineErrorFallsBackToDiskCacheAndNegativeCachesNotFoundWithTtl() = runBlocking {
        var now = 1_000L
        val png = solidPng(32, 32, Color.GREEN)
        var mode = "ok"
        val fetches = AtomicInteger(0)

        fun makeStore(): VmInlineImageStore =
            VmInlineImageStore(
                cacheDir = tempFolder.root,
                notFoundTtlMs = 5_000L,
                clockMs = { now },
            ) { _, _, _ ->
                fetches.incrementAndGet()
                when (mode) {
                    "ok" -> VmInlineImageFetchResult.Ok(png, "image/png", "\"e1\"")
                    "not_found" -> VmInlineImageFetchResult.NotFound
                    else -> VmInlineImageFetchResult.Error("offline")
                }
            }

        val store1 = makeStore()
        assertTrue(store1.loadPreview("tab_1", "/tmp/cached.png") is VmInlineImageOutcome.Loaded)

        // Offline restart still serves disk-cached image instead of failing.
        mode = "error"
        val store2 = makeStore()
        val fallback = store2.loadPreview("tab_1", "/tmp/cached.png")
        assertTrue(fallback is VmInlineImageOutcome.Loaded)

        // Missing file is negative-cached within TTL, then expires so retry can succeed.
        mode = "not_found"
        assertEquals(VmInlineImageOutcome.NotFound, store2.loadPreview("tab_1", "/tmp/missing.png"))
        assertEquals(
            VmInlineImageOutcome.NotFound,
            store2.cachedPreview("tab_1", "/tmp/missing.png"),
        )
        now += 6_000L
        assertNull(store2.cachedPreview("tab_1", "/tmp/missing.png"))
    }

    @Test
    fun deduplicatesConcurrentRequestsAndPrunesAgedDiskEntries() = runBlocking {
        var now = 10_000L
        val png = solidPng(24, 24, Color.YELLOW)
        val fetches = AtomicInteger(0)
        val store =
            VmInlineImageStore(
                cacheDir = tempFolder.root,
                maxDiskCacheAgeMs = 1_000L,
                clockMs = { now },
            ) { _, _, _ ->
                fetches.incrementAndGet()
                delay(40)
                VmInlineImageFetchResult.Ok(png, "image/png", "\"e\"")
            }

        val results =
            listOf(
                    async { store.loadFull("tab_1", "/tmp/shared.png") },
                    async { store.loadFull("tab_1", "/tmp/shared.png") },
                    async { store.loadFull("tab_1", "/tmp/shared.png") },
                )
                .awaitAll()
        assertTrue(results.all { it is VmInlineImageOutcome.Loaded })
        assertEquals(1, fetches.get())
        assertNotNull(store.bytesForShare("tab_1", "/tmp/shared.png"))

        val folder = TestIo.childWithin(tempFolder.root, VmInlineImageStore.CACHE_FOLDER)
        assertTrue(folder.listFiles().orEmpty().isNotEmpty())
        now += 2_000L
        store.pruneDiskCache()
        assertEquals(0, folder.listFiles().orEmpty().size)
    }

    @Test
    fun activeWaiterTakesOverWhenLeaderCallerIsCancelled() = runBlocking {
        val png = solidPng(32, 20, Color.MAGENTA)
        val fetches = AtomicInteger(0)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val store =
            VmInlineImageStore(cacheDir = tempFolder.root) { _, _, _ ->
                val attempt = fetches.incrementAndGet()
                if (attempt == 1) {
                    firstStarted.complete(Unit)
                    releaseFirst.await()
                }
                VmInlineImageFetchResult.Ok(png, "image/png", "\"e1\"")
            }

        val leader = async { store.loadPreview("tab_1", "/tmp/race.png") }
        firstStarted.await()
        val waiter = async { store.loadPreview("tab_1", "/tmp/race.png") }
        // Yield briefly so the waiter suspends on the shared in-flight deferred.
        delay(20)
        leader.cancel()
        val waiterResult = waiter.await()
        assertTrue(waiterResult is VmInlineImageOutcome.Loaded)
        assertEquals(32, (waiterResult as VmInlineImageOutcome.Loaded).bitmap.width)
        assertEquals(2, fetches.get())
    }
}
