package com.appevol.agentsterm.terminal

import com.appevol.agentsterm.terminal.model.GhosttyKeyAction
import com.appevol.agentsterm.terminal.model.GhosttyMods
import com.appevol.agentsterm.terminal.model.TerminalFrame
import com.appevol.agentsterm.terminal.model.TerminalFrameDecoder
import com.appevol.agentsterm.terminal.model.TerminalThemePalette
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** Thin JNI declaration class bound to `app/src/main/jni/ghostty_vt_jni.c`. */
private object GhosttyVtNative {
    private val loaded = AtomicBoolean(false)

    fun ensureLoaded() {
        if (loaded.get()) return
        synchronized(this) {
            if (loaded.get()) return
            System.loadLibrary("ghostty_vt_jni")
            loaded.set(true)
        }
    }

    @JvmStatic external fun nativeCreate(cols: Int, rows: Int, maxScrollbackBytes: Long): Long

    @JvmStatic external fun nativeDestroy(handle: Long)

    @JvmStatic external fun nativeReset(handle: Long)

    @JvmStatic
    external fun nativeResize(
        handle: Long,
        cols: Int,
        rows: Int,
        cellWidthPx: Int,
        cellHeightPx: Int,
    ): Boolean

    @JvmStatic
    external fun nativeSetColors(
        handle: Long,
        fgRgb: Int,
        bgRgb: Int,
        cursorRgb: Int,
        paletteRgb: IntArray?,
    )

    @JvmStatic
    external fun nativeWriteVt(
        handle: Long,
        data: ByteArray,
        offset: Int,
        length: Int,
        suppressReplies: Boolean,
    ): ByteArray?

    // JNI entry point mirrors the flat C parameter list to avoid allocating a parameter struct per
    // keystroke.
    @Suppress("LongParameterList")
    @JvmStatic
    external fun nativeEncodeKey(
        handle: Long,
        key: Int,
        mods: Int,
        action: Int,
        utf8Bytes: ByteArray?,
        unshiftedCodepoint: Int,
    ): ByteArray?

    @JvmStatic external fun nativeIsPasteSafe(data: ByteArray): Boolean

    @JvmStatic
    external fun nativeEncodePaste(
        handle: Long,
        data: ByteArray,
        allowUnsafe: Boolean,
    ): ByteArray?

    @JvmStatic external fun nativeScrollViewport(handle: Long, tag: Int, delta: Int)

    @JvmStatic external fun nativeGetTitleUtf8(handle: Long): ByteArray?

    @JvmStatic external fun nativeSnapshotEncode(handle: Long): ByteArray?

    @JvmStatic external fun nativeSnapshotDecode(handle: Long, data: ByteArray): Boolean

    @JvmStatic external fun nativeCaptureFrame(handle: Long, forceFull: Boolean): ByteArray?
}

/** Selection, plain-text formatting, and hyperlink JNI entry points for `libghostty-vt`. */
private object GhosttyVtSelectionNative {
    @JvmStatic external fun nativeSelectWord(handle: Long, col: Int, row: Int): Boolean

    @JvmStatic external fun nativeSelectLine(handle: Long, col: Int, row: Int): Boolean

    @JvmStatic external fun nativeSelectAll(handle: Long): Boolean

    @JvmStatic
    external fun nativeSetSelectionRange(
        handle: Long,
        startCol: Int,
        startRow: Int,
        endCol: Int,
        endRow: Int,
    ): Boolean

    @JvmStatic
    external fun nativeBeginSelectionHandleDrag(handle: Long, isStartHandle: Boolean): Boolean

    @JvmStatic external fun nativeExtendSelection(handle: Long, col: Int, row: Int): Boolean

    @JvmStatic external fun nativeClearSelection(handle: Long)

    @JvmStatic external fun nativeGetSelectionTextUtf8(handle: Long): ByteArray?

    @JvmStatic external fun nativeGetViewportTextUtf8(handle: Long): ByteArray?

    @JvmStatic external fun nativeGetHyperlinkUriUtf8(handle: Long, col: Int, row: Int): ByteArray?

    @JvmStatic
    external fun nativeGetLogicalLineAtViewport(handle: Long, col: Int, row: Int): ByteArray?
}

data class LogicalLineAtPoint(
    val text: String,
    val charOffset: Int,
)

/**
 * Thread-safe, `AutoCloseable` wrapper around a native `libghostty-vt` terminal instance.
 *
 * Uses a two-tier lock order (`captureLock -> lock`) so native VT mutations and input encoding do
 * not wait on Kotlin frame decoding while incremental dirty-row decode order stays strictly
 * serialized.
 */
class GhosttyTerminalEngine(
    initialCols: Int = 80,
    initialRows: Int = 24,
    maxScrollbackBytes: Long = DEFAULT_SCROLLBACK_BYTES,
) : AutoCloseable {
    private val captureLock = Any()
    private val lock = Any()
    private val decoder: TerminalFrameDecoder
    private var handle: Long
    private var lastPalette: TerminalThemePalette? = null

    init {
        GhosttyVtNative.ensureLoaded()
        val created = GhosttyVtNative.nativeCreate(initialCols, initialRows, maxScrollbackBytes)
        require(created != 0L) {
            "Failed to create libghostty-vt terminal (${initialCols}x$initialRows)"
        }
        handle = created
        decoder = TerminalFrameDecoder(initialCols = initialCols, initialRows = initialRows)
    }

    fun writeVt(
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
        suppressReplies: Boolean = false,
    ): ByteArray? =
        synchronized(lock) {
            if (handle == 0L || length <= 0) return null
            GhosttyVtNative.nativeWriteVt(handle, data, offset, length, suppressReplies)
        }

    fun resize(
        cols: Int,
        rows: Int,
        cellWidthPx: Int = 10,
        cellHeightPx: Int = 20,
    ): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtNative.nativeResize(handle, cols, rows, cellWidthPx, cellHeightPx)
        }

    fun reset() {
        synchronized(captureLock) {
            synchronized(lock) {
                if (handle == 0L) return
                GhosttyVtNative.nativeReset(handle)
            }
            decoder.resetTitle()
        }
    }

    fun setThemeColors(palette: TerminalThemePalette) {
        synchronized(lock) {
            if (handle == 0L) return
            lastPalette = palette
            GhosttyVtNative.nativeSetColors(
                handle,
                palette.foregroundRgb,
                palette.backgroundRgb,
                palette.cursorRgb,
                palette.ansi16Rgb,
            )
        }
    }

    fun encodeKey(
        key: Int,
        mods: Int = GhosttyMods.NONE,
        action: Int = GhosttyKeyAction.PRESS,
        utf8: String? = null,
        unshiftedCodepoint: Int = 0,
    ): ByteArray? =
        synchronized(lock) {
            if (handle == 0L) return null
            val utf8Bytes = utf8?.takeIf { it.isNotEmpty() }?.encodeToByteArray()
            GhosttyVtNative.nativeEncodeKey(
                handle,
                key,
                mods,
                action,
                utf8Bytes,
                unshiftedCodepoint,
            )
        }

    fun isPasteSafe(text: String): Boolean {
        GhosttyVtNative.ensureLoaded()
        return GhosttyVtNative.nativeIsPasteSafe(text.encodeToByteArray())
    }

    fun encodePaste(text: String, allowUnsafe: Boolean = false): ByteArray? =
        synchronized(lock) {
            if (handle == 0L || text.isEmpty()) return null
            GhosttyVtNative.nativeEncodePaste(handle, text.encodeToByteArray(), allowUnsafe)
        }

    fun scrollViewportTop() =
        synchronized(lock) {
            if (handle != 0L) GhosttyVtNative.nativeScrollViewport(handle, SCROLL_TOP, 0)
        }

    fun scrollViewportBottom() =
        synchronized(lock) {
            if (handle != 0L) GhosttyVtNative.nativeScrollViewport(handle, SCROLL_BOTTOM, 0)
        }

    fun scrollViewportDelta(deltaLines: Int) =
        synchronized(lock) {
            if (handle != 0L && deltaLines != 0) {
                GhosttyVtNative.nativeScrollViewport(handle, SCROLL_DELTA, deltaLines)
            }
        }

    fun snapshotEncode(): ByteArray? =
        synchronized(lock) {
            if (handle == 0L) return null
            GhosttyVtNative.nativeSnapshotEncode(handle)
        }

    fun snapshotDecode(snapshot: ByteArray): Boolean =
        synchronized(lock) {
            if (handle == 0L || snapshot.isEmpty()) return false
            val ok = GhosttyVtNative.nativeSnapshotDecode(handle, snapshot)
            if (ok) {
                lastPalette?.let { palette ->
                    GhosttyVtNative.nativeSetColors(
                        handle,
                        palette.foregroundRgb,
                        palette.backgroundRgb,
                        palette.cursorRgb,
                        palette.ansi16Rgb,
                    )
                }
            }
            ok
        }

    fun selectWord(col: Int, row: Int): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtSelectionNative.nativeSelectWord(handle, col, row)
        }

    fun selectLine(col: Int, row: Int): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtSelectionNative.nativeSelectLine(handle, col, row)
        }

    fun selectAll(): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtSelectionNative.nativeSelectAll(handle)
        }

    fun setSelectionRange(startCol: Int, startRow: Int, endCol: Int, endRow: Int): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtSelectionNative.nativeSetSelectionRange(
                handle,
                startCol,
                startRow,
                endCol,
                endRow,
            )
        }

    fun beginSelectionHandleDrag(isStartHandle: Boolean): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtSelectionNative.nativeBeginSelectionHandleDrag(handle, isStartHandle)
        }

    fun extendSelection(col: Int, row: Int): Boolean =
        synchronized(lock) {
            if (handle == 0L) return false
            GhosttyVtSelectionNative.nativeExtendSelection(handle, col, row)
        }

    fun clearSelection() {
        synchronized(lock) {
            if (handle != 0L) {
                GhosttyVtSelectionNative.nativeClearSelection(handle)
            }
        }
    }

    fun getSelectionText(): String? =
        synchronized(lock) {
            if (handle == 0L) return null
            GhosttyVtSelectionNative.nativeGetSelectionTextUtf8(handle)?.decodeToString()
        }

    fun getViewportPlainText(): String? =
        synchronized(lock) {
            if (handle == 0L) return null
            GhosttyVtSelectionNative.nativeGetViewportTextUtf8(handle)?.decodeToString()
        }

    fun getHyperlinkUri(col: Int, row: Int): String? =
        synchronized(lock) {
            if (handle == 0L) return null
            GhosttyVtSelectionNative.nativeGetHyperlinkUriUtf8(handle, col, row)?.decodeToString()
        }

    fun getLogicalLineAtViewport(col: Int, row: Int): LogicalLineAtPoint? =
        synchronized(lock) {
            if (handle == 0L) return null
            val packed =
                GhosttyVtSelectionNative.nativeGetLogicalLineAtViewport(handle, col, row)
                    ?: return null
            if (packed.size <= 4) return null
            val prefixByteLen =
                ByteBuffer.wrap(packed, 0, 4)
                    .order(ByteOrder.BIG_ENDIAN)
                    .int
                    .coerceIn(0, packed.size - 4)
            val fullText = packed.decodeToString(startIndex = 4, endIndex = packed.size)
            if (fullText.isEmpty()) return null
            val prefixChars =
                if (prefixByteLen == 0) {
                    0
                } else {
                    packed.decodeToString(startIndex = 4, endIndex = 4 + prefixByteLen).length
                }
            val charOffset = (prefixChars - 1).coerceIn(0, fullText.length - 1)
            LogicalLineAtPoint(text = fullText, charOffset = charOffset)
        }

    /**
     * Captures the latest Ghostty render state into an immutable [TerminalFrame]. Returns `null`
     * when nothing is dirty and [forceFull] is `false`.
     */
    fun captureFrame(forceFull: Boolean = false): TerminalFrame? =
        synchronized(captureLock) {
            val captured =
                synchronized(lock) {
                    if (handle == 0L) return null
                    val raw = GhosttyVtNative.nativeCaptureFrame(handle, forceFull) ?: return null
                    val titleChanged = TerminalFrameDecoder.isTitleChanged(raw)
                    val title =
                        if (titleChanged) {
                            GhosttyVtNative.nativeGetTitleUtf8(handle)?.decodeToString()
                        } else {
                            null
                        }
                    CapturedNativeFrame(
                        raw = raw,
                        titleUpdated = titleChanged,
                        updatedTitle = title,
                    )
                }
            decoder.decode(
                raw = captured.raw,
                titleUpdated = captured.titleUpdated,
                updatedTitle = captured.updatedTitle,
            )
        }

    override fun close() =
        synchronized(captureLock) {
            synchronized(lock) {
                if (handle != 0L) {
                    GhosttyVtNative.nativeDestroy(handle)
                    handle = 0L
                }
            }
        }

    private class CapturedNativeFrame(
        val raw: ByteArray,
        val titleUpdated: Boolean,
        val updatedTitle: String?,
    )

    companion object {
        private const val DEFAULT_SCROLLBACK_BYTES = 4L * 1024L * 1024L
        private const val SCROLL_TOP = 0
        private const val SCROLL_BOTTOM = 1
        private const val SCROLL_DELTA = 2
    }
}
