package com.appevol.agentsterm.ui.markdown

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import com.appevol.agentsterm.markdown.MdBlock
import com.appevol.agentsterm.markdown.StreamingMarkdownState
import com.appevol.agentsterm.trace.AppTrace
import com.appevol.agentsterm.trace.appTrace
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Maximum estimated parse work (in characters) handled synchronously on the UI thread for exact
 * first-frame height and zero frame lag. Larger static documents and large growing streaming tails
 * are dispatched off the UI thread with latest-wins coalescing and monotonic revisions.
 */
const val DEFAULT_SYNC_PARSE_THRESHOLD_CHARS = 4_096

/**
 * Tighter synchronous character budget applied while a message is actively streaming.
 *
 * O(1) open-fence appends estimate only the newly appended delta line (typically < 100 chars), so
 * they stay synchronous with zero latency, while large non-fence streaming tails (e.g., growing
 * tables or long lists) dispatch off the UI thread onto [LocalMarkdownParseDispatcher].
 */
const val DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS = 768

/**
 * Dispatcher used for off-UI-thread Markdown parsing. Defaults to [Dispatchers.Default]; tests can
 * override it to drive background parses deterministically.
 */
val LocalMarkdownParseDispatcher =
    staticCompositionLocalOf<CoroutineDispatcher> {
        Dispatchers.Default
    }

/**
 * Threshold (in estimated parse chars) below which Markdown parses synchronously; tests can set
 * this to `0` to force all non-empty parses onto [LocalMarkdownParseDispatcher].
 */
val LocalMarkdownSyncParseThreshold = staticCompositionLocalOf {
    DEFAULT_SYNC_PARSE_THRESHOLD_CHARS
}

internal data class MarkdownParseRequest(
    val revision: Long,
    val markdown: String,
    val isStreaming: Boolean,
)

/**
 * Coordinates synchronous small/O(1) parses with off-UI-thread parsing on [parseDispatcher] for
 * large static documents and large growing streaming blocks.
 *
 * Ownership of the underlying [StreamingMarkdownState] is strictly single-owner without blocking
 * locks on the owner thread:
 * - While [workerActive] is `false`, only the owner thread reads or mutates [state].
 * - While [workerActive] is `true`, only the single background drain coroutine mutates [state], and
 *   incoming updates coalesce into [pendingRequest] (latest-wins) with monotonic revisions.
 *
 * Standalone Compose callers call [requestBlocks] during composition and invoke [launchIfNeeded]
 * from a [SideEffect]; non-Compose pipelines invoke [launchIfNeeded] immediately outside
 * composition.
 */
class AsyncMarkdownSession(
    private val scope: CoroutineScope,
    private val parseDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val syncThresholdChars: Int = DEFAULT_SYNC_PARSE_THRESHOLD_CHARS,
    private val onAsyncCommit: (List<MdBlock>) -> Unit = {},
    private val streamingSyncThresholdChars: Int =
        minOf(syncThresholdChars, DEFAULT_STREAMING_SYNC_PARSE_THRESHOLD_CHARS),
    private val ownerDispatcher: CoroutineDispatcher? = null,
) {
    private val state = StreamingMarkdownState()
    private val latestRevision = AtomicLong(0L)
    private val pendingRequest = AtomicReference<MarkdownParseRequest?>(null)

    private var workerActive: Boolean = false
    private var needsWorkerLaunch: Boolean = false
    private var workerJob: Job? = null

    private var requestedRevision: Long = -1L
    private var requestedMarkdown: String = ""
    private var requestedStreaming: Boolean = false

    private var committedRevision: Long = 0L
    private var committedMarkdown: String = ""
    private var committedStreaming: Boolean = false
    private var committedBlocks: List<MdBlock> = emptyList()

    /** Number of background parse dispatches triggered by this session; exposed for tests. */
    var asyncDispatchCount: Int = 0
        private set

    /** Estimated chars parsed synchronously by the most recent [requestBlocks] call. */
    var lastSyncWorkChars: Int = 0
        private set

    /** Whether a background drain worker needs to be launched on the next [launchIfNeeded] call. */
    val hasPendingLaunch: Boolean
        get() = needsWorkerLaunch && !workerActive

    /** Whether this session already has committed content from an earlier parse. */
    val hasCommittedContent: Boolean
        get() = committedMarkdown.isNotEmpty()

    val blocks: List<MdBlock>
        get() = committedBlocks

    /**
     * Returns blocks for `(markdown, isStreaming)`.
     *
     * Initial renders (up to [syncThresholdChars]), small streaming tails, and O(1) open-fence
     * appends run synchronously when no worker is active and fit within [maxSyncChars]. Larger
     * streaming non-fence re-parses (beyond [streamingSyncThresholdChars]) and large initial docs
     * queue a latest-wins async request and return the most recently committed blocks until the
     * background parse completes.
     */
    fun requestBlocks(
        markdown: String,
        isStreaming: Boolean,
        maxSyncChars: Int =
            if (isStreaming && hasCommittedContent) {
                streamingSyncThresholdChars
            } else {
                syncThresholdChars
            },
    ): List<MdBlock> {
        lastSyncWorkChars = 0
        if (isCommittedAndIdle(markdown, isStreaming)) {
            return committedBlocks
        }
        if (!workerActive) {
            val estimatedChars =
                if (markdown.isEmpty()) 0 else state.estimatedWorkChars(markdown, isStreaming)
            if (markdown.isEmpty() || estimatedChars <= maxSyncChars) {
                val rev = latestRevision.incrementAndGet()
                val result = state.update(markdown, isStreaming)
                pendingRequest.set(null)
                needsWorkerLaunch = false
                requestedRevision = rev
                requestedMarkdown = markdown
                requestedStreaming = isStreaming
                committedRevision = rev
                committedMarkdown = markdown
                committedStreaming = isStreaming
                committedBlocks = result
                lastSyncWorkChars = estimatedChars
                return result
            }
        }
        if (hasMatchingInFlightRequest(markdown, isStreaming)) {
            if (!workerActive) {
                needsWorkerLaunch = true
            }
            return committedBlocks
        }
        val rev = latestRevision.incrementAndGet()
        requestedRevision = rev
        requestedMarkdown = markdown
        requestedStreaming = isStreaming
        pendingRequest.set(
            MarkdownParseRequest(
                revision = rev,
                markdown = markdown,
                isStreaming = isStreaming,
            ),
        )
        if (!workerActive) {
            needsWorkerLaunch = true
        }
        return committedBlocks
    }

    fun committedBlocksFor(markdown: String): List<MdBlock>? =
        if (
            committedBlocks.isNotEmpty() &&
                (markdown === committedMarkdown || markdown == committedMarkdown)
        ) {
            committedBlocks
        } else {
            null
        }

    fun isCommittedAndIdle(markdown: String, isStreaming: Boolean): Boolean {
        if (workerActive || pendingRequest.get() != null) return false
        return isStreaming == committedStreaming &&
            (markdown === committedMarkdown || markdown == committedMarkdown)
    }

    private fun hasMatchingInFlightRequest(markdown: String, isStreaming: Boolean): Boolean {
        if (!workerActive && pendingRequest.get() == null) return false
        if (requestedRevision != latestRevision.get()) return false
        return requestedStreaming == isStreaming &&
            (requestedMarkdown === markdown || requestedMarkdown == markdown)
    }

    /**
     * Launches the single drain worker if [requestBlocks] queued async work.
     *
     * Standalone Compose callers invoke this from [SideEffect]; non-Compose pipelines invoke it
     * directly outside composition.
     */
    fun launchIfNeeded() {
        if (!needsWorkerLaunch || workerActive) return
        needsWorkerLaunch = false
        workerActive = true
        asyncDispatchCount++
        workerJob =
            scope.launch(ownerDispatcher ?: EmptyCoroutineContext) {
                var clearedActive = false
                try {
                    clearedActive = drainPendingRequests()
                } finally {
                    if (!clearedActive) {
                        workerActive = false
                    }
                    if (!workerActive && pendingRequest.get() != null) {
                        needsWorkerLaunch = true
                    }
                }
            }
    }

    private suspend fun drainPendingRequests(): Boolean {
        while (true) {
            val request = pendingRequest.getAndSet(null) ?: return false
            if (request.revision < latestRevision.get()) continue
            val parsed = parseOnWorker(request) ?: continue
            if (request.revision >= committedRevision && commitParsedResult(request, parsed)) {
                return true
            }
        }
    }

    private suspend fun parseOnWorker(request: MarkdownParseRequest): List<MdBlock>? =
        withContext(parseDispatcher) {
            if (request.revision < latestRevision.get()) {
                null
            } else {
                appTrace(AppTrace.ASYNC_MARKDOWN_BG_PARSE) {
                    state.update(request.markdown, request.isStreaming)
                }
            }
        }

    private fun commitParsedResult(
        request: MarkdownParseRequest,
        parsed: List<MdBlock>,
    ): Boolean {
        committedRevision = request.revision
        committedMarkdown = request.markdown
        committedStreaming = request.isStreaming
        committedBlocks = parsed
        // Clear workerActive before the final commit callback when no newer request is queued so
        // synchronous listeners see isCommittedAndIdle() == true immediately.
        if (pendingRequest.get() != null) {
            onAsyncCommit(parsed)
            return false
        }
        workerActive = false
        onAsyncCommit(parsed)
        if (pendingRequest.get() == null || workerActive) {
            return true
        }
        needsWorkerLaunch = false
        workerActive = true
        return false
    }

    fun cancel() {
        pendingRequest.set(null)
        needsWorkerLaunch = false
        requestedRevision = -1L
        requestedMarkdown = ""
        requestedStreaming = false
        workerJob?.cancel()
        workerJob = null
    }
}

/**
 * Parses [markdown] using [AsyncMarkdownSession] so small renders complete synchronously on frame 1
 * while large documents and large streaming blocks parse on [LocalMarkdownParseDispatcher].
 */
@Composable
fun rememberParsedMarkdownBlocks(
    markdown: String,
    isStreaming: Boolean,
): List<MdBlock> {
    val scope = rememberCoroutineScope()
    val dispatcher = LocalMarkdownParseDispatcher.current
    val syncThreshold = LocalMarkdownSyncParseThreshold.current
    var asyncCommitVersion by remember { mutableLongStateOf(0L) }
    val session =
        remember(scope, dispatcher, syncThreshold) {
            AsyncMarkdownSession(
                scope = scope,
                parseDispatcher = dispatcher,
                syncThresholdChars = syncThreshold,
                onAsyncCommit = { asyncCommitVersion++ },
            )
        }
    DisposableEffect(session) {
        onDispose { session.cancel() }
    }
    // Reading asyncCommitVersion subscribes this composition to background parse completions.
    val blocks =
        remember(session, markdown, isStreaming, asyncCommitVersion) {
            session.requestBlocks(markdown, isStreaming)
        }
    SideEffect {
        session.launchIfNeeded()
    }
    return blocks
}
