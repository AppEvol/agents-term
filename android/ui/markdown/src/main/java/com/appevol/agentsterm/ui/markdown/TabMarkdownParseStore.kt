package com.appevol.agentsterm.ui.markdown

import com.appevol.agentsterm.markdown.MdBlock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * Per-tab, Compose-free store of [AsyncMarkdownSession] instances keyed by opaque segment keys.
 *
 * Keeps Markdown parsing decoupled from chat domain models and Compose composition: callers own key
 * naming and lifecycle, while this store manages per-key incremental parser sessions, monotonic
 * [commitVersion] tracking, and deterministic cancellation/eviction.
 */
class TabMarkdownParseStore(
    private val scope: CoroutineScope,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
    private val ownerDispatcher: CoroutineDispatcher? = null,
    private val onAsyncCommit: (key: String, blocks: List<MdBlock>) -> Unit = { _, _ -> },
) {
    private val sessions = HashMap<String, AsyncMarkdownSession>()

    /** Monotonic counter incremented on the owner thread before each [onAsyncCommit] callback. */
    var commitVersion: Long = 0L
        private set

    val sessionCount: Int
        get() = sessions.size

    fun sessionFor(key: String): AsyncMarkdownSession =
        sessions.getOrPut(key) {
            AsyncMarkdownSession(
                scope = scope,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = syncThresholdChars,
                onAsyncCommit = { blocks ->
                    commitVersion++
                    onAsyncCommit(key, blocks)
                },
                streamingSyncThresholdChars = streamingSyncThresholdChars,
                ownerDispatcher = ownerDispatcher,
            )
        }

    /**
     * Returns already-committed blocks for [key] when they match [markdown] without creating a
     * session, mutating parser state, or scheduling background work.
     */
    fun peekCommittedBlocks(key: String, markdown: String): List<MdBlock>? =
        sessions[key]?.committedBlocksFor(markdown)

    fun requestBlocks(
        key: String,
        markdown: String,
        isStreaming: Boolean,
        maxSyncChars: Int? = null,
        launchImmediately: Boolean = true,
    ): List<MdBlock> {
        val session = sessionFor(key)
        val blocks =
            if (maxSyncChars != null) {
                session.requestBlocks(markdown, isStreaming, maxSyncChars)
            } else {
                session.requestBlocks(markdown, isStreaming)
            }
        if (launchImmediately && session.hasPendingLaunch) {
            session.launchIfNeeded()
        }
        return blocks
    }

    fun retainKeys(predicate: (String) -> Boolean) {
        if (sessions.isEmpty()) return
        val iter = sessions.iterator()
        while (iter.hasNext()) {
            val (key, session) = iter.next()
            if (!predicate(key)) {
                session.cancel()
                iter.remove()
            }
        }
    }

    fun cancelAll() {
        for (session in sessions.values) {
            session.cancel()
        }
        sessions.clear()
    }
}
