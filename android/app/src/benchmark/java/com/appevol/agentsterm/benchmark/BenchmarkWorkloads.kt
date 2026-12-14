package com.appevol.agentsterm.benchmark

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.FsDirectoryEntry
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEvent

/**
 * Deterministic sequence of synthetic WebSocket envelopes replayed on the repository's 60 ms delta
 * flush cadence for the offline streaming-reply macrobenchmark.
 */
internal data class StreamingReplyPlan(
    val tabId: String,
    val messageId: String,
    val deltaIntervalMs: Long,
    val tabWorkingEvent: WsServerEvent,
    val messageCreatedEvent: WsServerEvent,
    val deltaEvents: List<WsServerEvent>,
    val messageUpdatedEvent: WsServerEvent,
    val tabIdleEvent: WsServerEvent,
)

/**
 * Deterministic sequence of synthetic VT output bursts replayed at ~50–60 Hz into an offline
 * [com.appevol.agentsterm.terminal.PtyTabSession] for the interactive PTY macrobenchmark.
 */
internal data class PtyOutputPlan(
    val tabId: String,
    val chunkIntervalMs: Long,
    val initialVtOutput: ByteArray,
    val outputChunks: List<ByteArray>,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PtyOutputPlan) return false
        return tabId == other.tabId &&
            chunkIntervalMs == other.chunkIntervalMs &&
            initialVtOutput.contentEquals(other.initialVtOutput) &&
            outputChunks.size == other.outputChunks.size &&
            outputChunks.indices.all { outputChunks[it].contentEquals(other.outputChunks[it]) }
    }

    override fun hashCode(): Int {
        var result = tabId.hashCode()
        result = 31 * result + chunkIntervalMs.hashCode()
        result = 31 * result + initialVtOutput.contentHashCode()
        result = 31 * result + outputChunks.size
        return result
    }
}

/**
 * Deterministic, zero-network chat & PTY workspace fixtures for Jetpack Macrobenchmark.
 *
 * Covers the primary UI hotspots: dense inline code chips, long bullet/task lists, large GFM
 * tables, long fenced code blocks, thinking accordions, collapsed/expanded tool call runs with
 * large JSON inputs, multi-tab Chat↔PTY switching, live 60 ms-batched streaming replies, and
 * high-throughput interactive PTY terminal output.
 */
internal object BenchmarkWorkloads {
    const val MODE_HEAVY_SCROLL = "heavy_scroll"
    const val MODE_STREAMING_REPLY = "streaming_reply"
    const val MODE_STREAMING_HEAVY = "streaming_reply_heavy"
    const val MODE_STREAMING_STATUS_CHURN = "streaming_status_churn"
    const val MODE_PTY_TERMINAL = "pty_terminal"

    const val TAB_SCROLL_AUDIT_ID = "bench-tab-1"
    const val TAB_DAEMON_REFACTOR_ID = "bench-tab-2"
    const val TAB_CI_PIPELINE_ID = "bench-tab-3"
    const val TAB_PTY_SHELL_ID = "bench-tab-pty"

    const val STREAMING_MESSAGE_ID = "bench-tab-1-stream-reply"
    const val STREAMING_HEAVY_MESSAGE_ID = "bench-tab-1-stream-heavy-reply"
    const val STREAMING_STATUS_CHURN_MESSAGE_ID = "bench-tab-1-status-churn-reply"
    const val STREAMING_DELTA_INTERVAL_MS = 60L
    const val PTY_CHUNK_INTERVAL_MS = 20L
    const val BENCHMARK_DEFAULT_CWD = "/workspace/agents-term"
    private const val PTY_BURST_COUNT = 60

    val BENCHMARK_WORKSPACE_SUBDIRECTORIES: List<String> =
        listOf(
            "android",
            "benchmarks",
            "build-logic",
            "config",
            "contracts",
            "daemon",
            "docs",
            "e2e",
            "fixtures",
            "gradle",
            "infra",
            "scripts",
            "specs",
            "tools",
        )

    fun workspaceDirectoryEntries(basePath: String): List<FsDirectoryEntry> {
        val normalized = if (basePath == "/") "/" else basePath.trimEnd('/')
        return BENCHMARK_WORKSPACE_SUBDIRECTORIES.map { name ->
            FsDirectoryEntry(
                name = name,
                path = if (normalized == "/") "/$name" else "$normalized/$name",
            )
        }
    }

    private const val BASE_TIMESTAMP_MS = 1_764_374_400_000L
    private const val STREAM_TIMESTAMP_MS = BASE_TIMESTAMP_MS + 120_000L

    private fun scrollAuditTab(): TabRecord =
        TabRecord(
            id = TAB_SCROLL_AUDIT_ID,
            title = "Scroll Audit",
            agent = AgentKind.Agy,
            cwd = "/workspace/agents-term",
            model = "gemini-4-neon-high",
            status = TabStatus.IDLE,
            createdAt = BASE_TIMESTAMP_MS,
            updatedAt = BASE_TIMESTAMP_MS + 60_000L,
        )

    private fun ptyShellTab(): TabRecord =
        TabRecord(
            id = TAB_PTY_SHELL_ID,
            title = "PTY",
            agent = AgentKind.Shell,
            shellMode = ShellMode.PTY,
            cwd = "/workspace/agents-term",
            status = TabStatus.IDLE,
            createdAt = BASE_TIMESTAMP_MS + 3_000L,
            updatedAt = BASE_TIMESTAMP_MS + 45_000L,
        )

    fun heavyWorkspace(): WorkspaceState {
        val tabs =
            listOf(
                scrollAuditTab(),
                TabRecord(
                    id = TAB_DAEMON_REFACTOR_ID,
                    title = "Daemon",
                    agent = AgentKind.Claude,
                    cwd = "/workspace/agents-term/daemon-rs",
                    model = "opus",
                    status = TabStatus.IDLE,
                    createdAt = BASE_TIMESTAMP_MS + 1_000L,
                    updatedAt = BASE_TIMESTAMP_MS + 55_000L,
                ),
                TabRecord(
                    id = TAB_CI_PIPELINE_ID,
                    title = "CI",
                    agent = AgentKind.Codex,
                    cwd = "/workspace/agents-term/infra",
                    model = "gpt-6.2-sol",
                    status = TabStatus.IDLE,
                    createdAt = BASE_TIMESTAMP_MS + 2_000L,
                    updatedAt = BASE_TIMESTAMP_MS + 50_000L,
                ),
                ptyShellTab(),
            )

        return WorkspaceState(
            // Intentionally invalid config so repository network helpers remain complete no-ops.
            config = ConnectionConfig(),
            connectionState = ConnectionState.CONNECTED,
            serverInfo =
                ServerInfo(
                    version = "0.3.0-benchmark",
                    protocolVersion = 1,
                    hostname = "benchmark-offline",
                    defaultCwd = "/workspace/agents-term",
                    agents =
                        listOf(
                            AvailableAgentInfo(
                                type = AgentKind.Agy,
                                name = "Antigravity",
                                label = "Antigravity",
                                available = true,
                            ),
                            AvailableAgentInfo(
                                type = AgentKind.Claude,
                                name = "Claude",
                                label = "Claude",
                                available = true,
                            ),
                            AvailableAgentInfo(
                                type = AgentKind.Codex,
                                name = "Codex",
                                label = "Codex",
                                available = true,
                            ),
                            AvailableAgentInfo(
                                type = AgentKind.Shell,
                                name = "Shell",
                                label = "Shell",
                                available = true,
                            ),
                        ),
                ),
            tabs = tabs,
            selectedTabId = TAB_SCROLL_AUDIT_ID,
            lastCwd = "/workspace/agents-term",
            messagesByTab =
                mapOf(
                    TAB_SCROLL_AUDIT_ID to buildScrollAuditTranscript(TAB_SCROLL_AUDIT_ID),
                    TAB_DAEMON_REFACTOR_ID to buildDaemonRefactorTranscript(TAB_DAEMON_REFACTOR_ID),
                    TAB_CI_PIPELINE_ID to buildCiPipelineTranscript(TAB_CI_PIPELINE_ID),
                ),
        )
    }

    /** Seeds [heavyWorkspace] with [TAB_PTY_SHELL_ID] selected for interactive PTY benchmarks. */
    fun ptyWorkspace(): WorkspaceState = heavyWorkspace().copy(selectedTabId = TAB_PTY_SHELL_ID)

    /** Initial ANSI-colored shell screen seeded before a PTY tab is displayed. */
    fun ptyInitialScreenBytes(): ByteArray = buildString {
        append("\u001B[1;36mned@vm\u001B[0m:\u001B[1;34m~/projects/agents-term\u001B[0m\$ ")
        append(
            "cargo test --manifest-path daemon-rs/Cargo.toml && gradle :app:assembleBenchmark\r\n",
        )
        for (i in 1..28) {
            append(
                "\u001B[32m   Compiling\u001B[0m agentsterm_crate_$i v0.4.$i " +
                    "(\u001B[2m/workspace/agents-term/daemon-rs/src/mod_$i.rs\u001B[0m)\r\n",
            )
        }
        append(
            "\u001B[33minfo:\u001B[0m dashboard published at https://appevol.github.io/agents-term/benchmarks/\r\n",
        )
    }
        .encodeToByteArray()

    /**
     * Builds a deterministic high-throughput PTY output burst exercising ANSI SGR color runs,
     * scrolling full-viewport refreshes, diffs, and occasional URLs at ~50 Hz.
     */
    fun ptyHighThroughputPlan(): PtyOutputPlan {
        val chunks =
            List(PTY_BURST_COUNT) { idx ->
                buildString {
                    val step = idx + 1
                    append(
                        "\u001B[1;32m[frame %02d/%02d]\u001B[0m ".format(step, PTY_BURST_COUNT),
                    )
                    append(
                        "\u001B[36mCompiling\u001B[0m \u001B[1mmodule_$step\u001B[0m " +
                            "(src/worker_$step.rs:${step * 17}:9) \u001B[33m${12 + (step % 9)}ms\u001B[0m\r\n",
                    )
                    append(
                        "\u001B[31m-   val prev = renderFrame(cols = 100, rows = 40, rev = ${step - 1})\u001B[0m\r\n",
                    )
                    append(
                        "\u001B[32m+   val next = renderFrame(cols = 100, rows = 40, rev = $step)\u001B[0m\r\n",
                    )
                    append(
                        "    \u001B[2mbench_metric{iter=$step,cells=4000,dirty=40,allocs=${step * 310}}\u001B[0m " +
                            "\u001B[35mok\u001B[0m\r\n",
                    )
                    if (step % 6 == 0) {
                        append(
                            "\u001B[34mtrace:\u001B[0m https://ui.perfetto.dev/#!/?url=https://example.com/pty-$step.pftrace\r\n",
                        )
                    }
                }
                    .encodeToByteArray()
            }
        return PtyOutputPlan(
            tabId = TAB_PTY_SHELL_ID,
            chunkIntervalMs = PTY_CHUNK_INTERVAL_MS,
            initialVtOutput = ptyInitialScreenBytes(),
            outputChunks = chunks,
        )
    }

    /**
     * Seeds [heavyWorkspace] with an additional user turn at the tail of [TAB_SCROLL_AUDIT_ID] so
     * live streaming deltas rebuild a realistic multi-message feed in `buildChatFeedItems`.
     */
    fun streamingWorkspace(): WorkspaceState {
        val base = heavyWorkspace()
        val existing = base.messagesByTab[TAB_SCROLL_AUDIT_ID].orEmpty()
        val prompt =
            ChatMessage(
                id = "$TAB_SCROLL_AUDIT_ID-u-stream",
                tabId = TAB_SCROLL_AUDIT_ID,
                role = MessageRole.USER,
                text =
                    "Stream a live frame-timing audit covering `buildChatFeedItems`, `ChatMarkdownCache`, " +
                        "`StreamingMarkdownState`, and a reference Kotlin streaming patch.",
                createdAt = STREAM_TIMESTAMP_MS - 1_000L,
                updatedAt = STREAM_TIMESTAMP_MS - 1_000L,
            )
        return base.copy(
            messagesByTab = base.messagesByTab + (TAB_SCROLL_AUDIT_ID to (existing + prompt)),
        )
    }

    /**
     * Builds a deterministic 60 ms-batched streaming reply sequence (`tab_updated` ->
     * `message_created` -> `message_delta` chunks across thinking, completed paragraphs, inline
     * code spans, a bullet/task list, and a growing open fenced code block -> `message_updated`
     * complete -> `tab_updated` idle).
     */
    fun streamingReplyPlan(): StreamingReplyPlan {
        val baseTab = scrollAuditTab()
        val thinkingChunks =
            listOf(
                "Collecting frame timeline across seeded history (`buildChatFeedItems`, `ChatMarkdownCache`, `LazyColumn`). ",
                "Tracing 60 ms delta flushes through `AsyncMarkdownSession` and `ChatAutoScrollState`.",
            )
        val textChunks = buildStreamingTextChunks()
        val deltaEvents = buildStreamingDeltaEvents(thinkingChunks, textChunks)
        val durationMs = deltaEvents.size * STREAMING_DELTA_INTERVAL_MS
        val initialMessage = streamingInitialMessage()
        val fullText = textChunks.joinToString("")
        val completedMessage =
            initialMessage.copy(
                text = fullText,
                thinking = thinkingChunks.joinToString(""),
                segments = listOf(MessageSegment(type = MessageSegmentType.TEXT, text = fullText)),
                status = MessageStatus.COMPLETE,
                usage =
                    UsageStats(
                        inputTokens = 18_420L,
                        outputTokens = 1_640L,
                        durationMs = durationMs,
                    ),
                updatedAt = STREAM_TIMESTAMP_MS + durationMs,
            )
        return StreamingReplyPlan(
            tabId = TAB_SCROLL_AUDIT_ID,
            messageId = STREAMING_MESSAGE_ID,
            deltaIntervalMs = STREAMING_DELTA_INTERVAL_MS,
            tabWorkingEvent =
                tabStatusEvent(
                    baseTab,
                    status = TabStatus.WORKING,
                    detail = "Streaming frame audit…",
                    atMs = STREAM_TIMESTAMP_MS,
                ),
            messageCreatedEvent =
                WsServerEvent.MessageCreated(
                    tabId = TAB_SCROLL_AUDIT_ID,
                    message = initialMessage,
                ),
            deltaEvents = deltaEvents,
            messageUpdatedEvent =
                WsServerEvent.MessageUpdated(
                    tabId = TAB_SCROLL_AUDIT_ID,
                    message = completedMessage,
                ),
            tabIdleEvent =
                tabStatusEvent(
                    baseTab,
                    status = TabStatus.IDLE,
                    detail = null,
                    atMs = STREAM_TIMESTAMP_MS + durationMs,
                ),
        )
    }

    /**
     * Builds a 9-tab workspace (active streaming tab [TAB_SCROLL_AUDIT_ID] with full seeded
     * transcript + 7 completed/idle chat tabs + 1 PTY shell tab) to stress idle-tab chrome scanning
     * and `PtySessionManager.observeWorkspace`.
     */
    fun streamingHeavyWorkspace(): WorkspaceState =
        HeavyStreamingWorkload.workspace(streamingWorkspace())

    /**
     * Builds a ~16–20 KB deterministic 60 ms-batched streaming reply across ~110–130 ticks with
     * thinking chunks, pre-tool prose, an interleaved running -> done [ToolCallItem] phase,
     * post-tool multi-segment text, a bullet/task list, a 12-row GFM table, and a 60-line fenced
     * Kotlin code block.
     */
    fun streamingHeavyReplyPlan(): StreamingReplyPlan =
        HeavyStreamingWorkload.replyPlan(scrollAuditTab())

    /**
     * Builds a 9-tab workspace with 3 concurrently working tabs (active [TAB_SCROLL_AUDIT_ID] plus
     * background [TAB_DAEMON_REFACTOR_ID] and [TAB_CI_PIPELINE_ID]) to stress multi-tab
     * `tab_status` progress churn without invalidating chrome or background-tab observers (#186).
     */
    fun streamingStatusChurnWorkspace(): WorkspaceState =
        StatusChurnStreamingWorkload.workspace(streamingHeavyWorkspace())

    /**
     * Builds a deterministic 60 ms-paced multi-tab reply stream interleaving active-tab deltas,
     * tool updates, and 60+ `tab_status` progress frames across the active tab and two working
     * background tabs.
     */
    fun streamingStatusChurnReplyPlan(): StreamingReplyPlan =
        StatusChurnStreamingWorkload.replyPlan(scrollAuditTab())

    private fun streamingInitialMessage(): ChatMessage =
        ChatMessage(
            id = STREAMING_MESSAGE_ID,
            tabId = TAB_SCROLL_AUDIT_ID,
            role = MessageRole.ASSISTANT,
            text = "",
            status = MessageStatus.STREAMING,
            model = "gemini-4-neon-high",
            createdAt = STREAM_TIMESTAMP_MS,
            updatedAt = STREAM_TIMESTAMP_MS,
        )

    private fun tabStatusEvent(
        baseTab: TabRecord,
        status: TabStatus,
        detail: String?,
        atMs: Long,
    ): WsServerEvent =
        WsServerEvent.TabUpdated(
            tab = baseTab.copy(status = status, statusDetail = detail, updatedAt = atMs),
        )

    private fun buildStreamingDeltaEvents(
        thinkingChunks: List<String>,
        textChunks: List<String>,
    ): List<WsServerEvent> = buildList {
        for (chunk in thinkingChunks) {
            add(
                WsServerEvent.MessageDelta(
                    tabId = TAB_SCROLL_AUDIT_ID,
                    messageId = STREAMING_MESSAGE_ID,
                    thinkingDelta = chunk,
                ),
            )
        }
        for (chunk in textChunks) {
            add(
                WsServerEvent.MessageDelta(
                    tabId = TAB_SCROLL_AUDIT_ID,
                    messageId = STREAMING_MESSAGE_ID,
                    textDelta = chunk,
                ),
            )
        }
    }

    private fun buildStreamingTextChunks(): List<String> = buildList {
        // Completed heading + dense inline-code paragraphs crossing multiple block boundaries.
        add("## Live Streaming Frame Audit\n\n")
        add("Inspecting `ChatScreen.kt`, `ChatAutoScrollState.kt`, and `AsyncMarkdownParser.kt` ")
        add(
            "while deltas arrive on the repository's **60 ms** `PendingDeltaBuffer` flush cadence. ",
        )
        add("Every flush emits a fresh `activeMessages` list to `ChatWorkspace`.\n\n")
        add(
            "During active streaming, `buildChatFeedItems` iterates over the full seeded transcript ",
        )
        add("(`12` historical messages plus the live reply) and resolves cached blocks through ")
        add("`ChatMarkdownCache.displayBlocksFor` and `StreamingMarkdownState`. ")
        add(
            "Completed paragraphs freeze once a trailing newline lands, keeping *incremental parses* bounded.\n\n",
        )
        add("Inline rendering hits `buildInlineText`, `InlineTextCache`, `CodeChipCache`, and ")
        add(
            "`VirtualizedMarkdownBlock` while `LazyColumn` pins the viewport via `ChatAutoScrollState`. ",
        )
        add(
            "See [Jetpack Macrobenchmark](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview) ",
        )
        add("for `FrameTimingMetric` P50/P90/P95/P99 interpretation.\n\n")

        // Incremental bullet & task list items with inline code spans.
        add("### Streaming Pipeline Checklist\n\n")
        for (item in 1..16) {
            val marker = if (item % 4 == 0) "[ ]" else "[x]"
            add(
                "- $marker Check #$item: verify `FeedSlice$item`, `InlineTextCache`, and " +
                    "`scrollToItem(sentinelIndex)` stay within the 16.6 ms budget for `chunk_$item`\n",
            )
        }
        add("\n")

        // Growing GFM table with inline code spans (exercises streaming table parse and
        // turn-completion table/chip cache invalidation).
        add("### Streaming Frame Budget Breakdown\n\n")
        add("| Stage | Path | P50 | P95 | Status |\n")
        add("| :--- | :--- | ---: | ---: | :---: |\n")
        for (row in 1..8) {
            add(
                "| Phase $row | `ui/markdown/Stage$row.kt` | ${row * 2}.1 ms | ${row * 4}.3 ms | `ok` |\n",
            )
        }
        add("\n")

        // Transition prose + growing open fenced Kotlin code block (exercises O(1) open-fence fast
        // path).
        add("### Streaming Boundary Prototype\n\n")
        add("Below is a candidate streaming feed helper that keeps `frozenPrefix` items untouched ")
        add("while appending live tail blocks for `StreamingMarkdownState`:\n\n")
        add("```kotlin\n")
        add("internal class StreamingFeedSnapshot(\n")
        add("    val frozenPrefix: List<String>,\n")
        add("    val liveTail: List<String>,\n")
        add(") {\n")
        add("    val totalCount: Int get() = frozenPrefix.size + liveTail.size\n\n")
        for (line in 1..20) {
            add(
                "    fun evaluateChunk$line(deltaChars: Int, blockCount: Int): Int = " +
                    "(deltaChars * $line + blockCount).coerceAtLeast(0)\n",
            )
        }
        add("}\n")
        add("```\n\n")

        // Concluding summary paragraph with deterministic completion text.
        add(
            "All 60 ms-batched paragraphs, bullet lists, inline code spans, and open fenced code lines ",
        )
        add("finished streaming cleanly across the seeded multi-message chat history. ")
        add("Streaming frame audit complete.")
    }

    private fun buildScrollAuditTranscript(tabId: String): List<ChatMessage> = buildList {
        var turn = 0
        fun nextTs(): Long = BASE_TIMESTAMP_MS + (++turn * 4_000L)

        for (round in 1..6) {
            add(
                ChatMessage(
                    id = "$tabId-u-$round",
                    tabId = tabId,
                    role = MessageRole.USER,
                    text =
                        "Audit round #$round: inspect `ChatScreen.kt`, `MarkdownInline.kt`, `CodeChip.kt`, " +
                            "`MarkdownTable.kt`, and `ChatToolCalls.kt` for frame drops during fast flings.",
                    createdAt = nextTs(),
                    updatedAt = nextTs(),
                ),
            )
            add(buildHeavyAssistantMessage(tabId = tabId, index = round, timestampMs = nextTs()))
        }
    }

    private fun buildDaemonRefactorTranscript(tabId: String): List<ChatMessage> = buildList {
        var turn = 0
        fun nextTs(): Long = BASE_TIMESTAMP_MS + (++turn * 5_000L)

        for (round in 1..5) {
            add(
                ChatMessage(
                    id = "$tabId-u-$round",
                    tabId = tabId,
                    role = MessageRole.USER,
                    text =
                        "Review Rust daemon module batch #$round across `daemon-rs/src/ws.rs`, " +
                            "`daemon-rs/src/pty.rs`, and `daemon-rs/src/state.rs`.",
                    createdAt = nextTs(),
                    updatedAt = nextTs(),
                ),
            )
            add(buildDaemonAssistantMessage(tabId = tabId, index = round, timestampMs = nextTs()))
        }
    }

    private fun buildCiPipelineTranscript(tabId: String): List<ChatMessage> = buildList {
        var turn = 0
        fun nextTs(): Long = BASE_TIMESTAMP_MS + (++turn * 5_000L)

        for (round in 1..5) {
            add(
                ChatMessage(
                    id = "$tabId-u-$round",
                    tabId = tabId,
                    role = MessageRole.USER,
                    text =
                        "Summarize CI workflow shard #$round in `.github/workflows/ci.yml`, " +
                            "`infra/ci/benchmarks.py`, and `scripts/ci/stage_pages_site.sh`.",
                    createdAt = nextTs(),
                    updatedAt = nextTs(),
                ),
            )
            add(buildCiAssistantMessage(tabId = tabId, index = round, timestampMs = nextTs()))
        }
    }

    private fun buildHeavyAssistantMessage(
        tabId: String,
        index: Int,
        timestampMs: Long,
    ): ChatMessage {
        val toolCalls = buildToolCallRun(prefix = "$tabId-m$index", count = 4)
        val introText = buildInlineChipParagraphs(index)
        val bodyText = buildString {
            appendLine(buildLongBulletList(index, itemCount = 24))
            appendLine()
            // Include a larger monolithic table and code block on even rounds so heavyChatScroll
            // reliably captures per-frame spikes (#323) and >512-entry InlineTextCache churn
            // (#324).
            val tableRows = if (index % 2 == 0) 24 else 12
            val codeLines = if (index % 2 == 0) 80 else 28
            appendLine(buildMetricsTable(index, rows = tableRows))
            appendLine()
            appendLine(buildKotlinCodeBlock(index, lines = codeLines))
        }
        val segments = buildList {
            add(MessageSegment(type = MessageSegmentType.TEXT, text = introText))
            toolCalls.forEach {
                add(MessageSegment(type = MessageSegmentType.TOOL, toolCallId = it.id))
            }
            add(MessageSegment(type = MessageSegmentType.TEXT, text = bodyText))
        }
        return ChatMessage(
            id = "$tabId-a-$index",
            tabId = tabId,
            role = MessageRole.ASSISTANT,
            text = "$introText\n\n$bodyText",
            thinking =
                "Tracing frame timeline for round $index: inspecting LazyColumn item measure counts, " +
                    "TextLayoutResult invalidations, inline code chip path allocations, and table cell measurements.",
            toolCalls = toolCalls,
            segments = segments,
            model = "gemini-4-neon-high",
            usage =
                UsageStats(
                    inputTokens = 14_200L + index * 512L,
                    outputTokens = 2_480L + index * 140L,
                    durationMs = 3_420L + index * 190L,
                ),
            createdAt = timestampMs,
            updatedAt = timestampMs,
        )
    }

    private fun buildDaemonAssistantMessage(
        tabId: String,
        index: Int,
        timestampMs: Long,
    ): ChatMessage {
        val toolCalls = buildToolCallRun(prefix = "$tabId-m$index", count = 3)
        val introText = buildString {
            appendLine("### Daemon Concurrency Audit #$index")
            appendLine()
            appendLine(
                "Audited `daemon-rs/src/server.rs`, `daemon-rs/src/ws.rs`, `daemon-rs/src/store.rs`, " +
                    "`daemon-rs/src/pty.rs`, and `daemon-rs/src/updater.rs` for lock contention across " +
                    "`tokio::sync::RwLock`, `broadcast::Sender`, and `AtomicU64` sequence counters.",
            )
        }
        val bodyText = buildString {
            appendLine(buildLongBulletList(index + 10, itemCount = 16))
            appendLine()
            appendLine(buildMetricsTable(index + 10, rows = 10))
            appendLine()
            appendLine("```rust")
            for (line in 1..24) {
                appendLine(
                    "pub fn apply_event_${index}_$line(seq: u64, tab_id: &str) -> Result<usize, DaemonError> " +
                        "{ Ok(tab_id.len() + seq as usize + $line) }",
                )
            }
            appendLine("```")
        }
        val segments = buildList {
            add(MessageSegment(type = MessageSegmentType.TEXT, text = introText))
            toolCalls.forEach {
                add(MessageSegment(type = MessageSegmentType.TOOL, toolCallId = it.id))
            }
            add(MessageSegment(type = MessageSegmentType.TEXT, text = bodyText))
        }
        return ChatMessage(
            id = "$tabId-a-$index",
            tabId = tabId,
            role = MessageRole.ASSISTANT,
            text = "$introText\n\n$bodyText",
            toolCalls = toolCalls,
            segments = segments,
            model = "opus",
            usage = UsageStats(inputTokens = 11_100L, outputTokens = 1_890L, durationMs = 2_810L),
            createdAt = timestampMs,
            updatedAt = timestampMs,
        )
    }

    private fun buildCiAssistantMessage(
        tabId: String,
        index: Int,
        timestampMs: Long,
    ): ChatMessage {
        val toolCalls = buildToolCallRun(prefix = "$tabId-m$index", count = 3)
        val introText = buildString {
            appendLine("### CI Pipeline Verification #$index")
            appendLine()
            appendLine(
                "Checked `.github/workflows/ci.yml`, `infra/ci/benchmarks.py`, " +
                    "`infra/reporters/benchmarks_page.py`, `scripts/ci/ci_gate.sh`, and " +
                    "`scripts/ci/stage_pages_site.sh` for artifact propagation and `ci-gate` enforcement.",
            )
        }
        val bodyText = buildString {
            appendLine(buildLongBulletList(index + 20, itemCount = 16))
            appendLine()
            appendLine(buildMetricsTable(index + 20, rows = 10))
            appendLine()
            appendLine("```bash")
            for (line in 1..20) {
                appendLine(
                    "echo \"shard=$index step=$line status=verified artifact=macrobenchmarks.json\"",
                )
            }
            appendLine("```")
        }
        val segments = buildList {
            add(MessageSegment(type = MessageSegmentType.TEXT, text = introText))
            toolCalls.forEach {
                add(MessageSegment(type = MessageSegmentType.TOOL, toolCallId = it.id))
            }
            add(MessageSegment(type = MessageSegmentType.TEXT, text = bodyText))
        }
        return ChatMessage(
            id = "$tabId-a-$index",
            tabId = tabId,
            role = MessageRole.ASSISTANT,
            text = "$introText\n\n$bodyText",
            toolCalls = toolCalls,
            segments = segments,
            model = "gpt-6.2-sol",
            usage = UsageStats(inputTokens = 9_400L, outputTokens = 1_620L, durationMs = 2_150L),
            createdAt = timestampMs,
            updatedAt = timestampMs,
        )
    }

    private fun buildInlineChipParagraphs(index: Int): String = buildString {
        appendLine("## Frame Timing Investigation #$index")
        appendLine()
        appendLine(
            "Inspected `app/src/main/java/com/appevol/agentsterm/ui/chat/ChatScreen.kt`, " +
                "`app/src/main/java/com/appevol/agentsterm/ui/markdown/MarkdownInline.kt`, " +
                "`app/src/main/java/com/appevol/agentsterm/ui/markdown/CodeChip.kt`, " +
                "`app/src/main/java/com/appevol/agentsterm/ui/markdown/MarkdownTable.kt`, and " +
                "`app/src/main/java/com/appevol/agentsterm/ui/markdown/AsyncMarkdownParser.kt`.",
        )
        appendLine()
        appendLine(
            "Hot symbols verified: `buildInlineText`, `InlineTextCache`, `CodeChipCache`, " +
                "`drawRoundRect`, `VirtualizedMarkdownBlock`, `ChatMarkdownCacheStore`, " +
                "`formatToolCallSummary`, `ChatAutoScrollState`, and `LazyColumn` item recycling " +
                "with **bold emphasis**, *italic notes*, ~~deprecated paths~~, and " +
                "[Android Macrobenchmark docs](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview).",
        )
    }

    private fun buildLongBulletList(seed: Int, itemCount: Int): String = buildString {
        appendLine("### Virtualized Checklist #$seed")
        appendLine()
        for (item in 1..itemCount) {
            val check = if (item % 3 == 0) "[ ]" else "[x]"
            appendLine(
                "- $check Step $seed.$item: verify `Component$item.kt` and `renderPass$item()` " +
                    "avoid per-frame `Path` allocations inside `drawBehind` for `chip_$seed`",
            )
        }
    }

    private fun buildMetricsTable(seed: Int, rows: Int): String = buildString {
        appendLine("| Stage | Path | P50 | P95 | Status |")
        appendLine("| :--- | :--- | ---: | ---: | :---: |")
        for (row in 1..rows) {
            val p50 = (row * 7 + seed) % 14 + 2
            val p95 = p50 + (row % 5) + 3
            appendLine(
                "| Pass $seed.$row | `ui/markdown/Pass$row.kt` | $p50.4 ms | $p95.8 ms | `ok` |",
            )
        }
    }

    private fun buildKotlinCodeBlock(seed: Int, lines: Int): String = buildString {
        appendLine("```kotlin")
        appendLine("internal fun measureScrollPass$seed(items: List<String>): Int {")
        appendLine("    var total = 0")
        for (line in 1..lines) {
            appendLine("    total += items.getOrElse($line) { \"segment-$seed-$line\" }.length")
        }
        appendLine("    return total")
        appendLine("}")
        appendLine("```")
    }

    private fun buildToolCallRun(prefix: String, count: Int): List<ToolCallItem> {
        val largePayload =
            "line of generated diff payload for benchmark stress testing; ".repeat(64)
        return (1..count).map { idx ->
            val toolName =
                when (idx % 4) {
                    1 -> "read_file"
                    2 -> "edit_file"
                    3 -> "run_command"
                    else -> "write_file"
                }
            val filePath = "app/src/main/java/com/appevol/agentsterm/ui/markdown/Module$idx.kt"
            val inputJson =
                when (toolName) {
                    "run_command" ->
                        """{"CommandLine":"gradle :app:testDebugUnitTest --tests '*Pass$idx*'"}"""
                    "write_file" -> """{"Path":"$filePath","Content":"$largePayload"}"""
                    else -> """{"Path":"$filePath","StartLine":1,"EndLine":200}"""
                }
            ToolCallItem(
                id = "$prefix-tc-$idx",
                name = toolName,
                inputSummary = filePath,
                inputJson = inputJson,
                output = "Completed $toolName #$idx cleanly in ${42 + idx * 17} ms",
                status = ToolCallStatus.DONE,
                durationMs = 42L + idx * 17L,
            )
        }
    }
}

private object HeavyStreamingWorkload {
    private const val BASE_TIMESTAMP_MS = 1_764_374_400_000L
    private const val STREAM_TIMESTAMP_MS = BASE_TIMESTAMP_MS + 120_000L
    private const val IDLE_TAB_ROUNDS = 5
    private const val RUNNING_TOOL_THINKING_TICKS = 4
    private const val RUNNING_TOOL_PROGRESS_TICKS = 4
    private const val HEAVY_LIST_ITEMS = 19
    private const val HEAVY_TABLE_ROWS = 12
    private const val HEAVY_CODE_CHUNK_PAIRS = 30

    private data class IdleTabSpec(
        val id: String,
        val title: String,
        val agent: AgentKind,
        val model: String,
        val cwd: String,
        val topic: String,
        val isDone: Boolean,
    )

    private val extraIdleTabSpecs =
        listOf(
            IdleTabSpec(
                id = "bench-tab-4",
                title = "Markdown",
                agent = AgentKind.Agy,
                model = "gemini-4-neon-high",
                cwd = "/workspace/agents-term/core-markdown",
                topic = "incremental parser cache and inline code chip path reuse",
                isDone = true,
            ),
            IdleTabSpec(
                id = "bench-tab-5",
                title = "Benchmarks",
                agent = AgentKind.Claude,
                model = "opus",
                cwd = "/workspace/agents-term/macrobenchmark",
                topic = "Perfetto frame-timing slices and Recomposer recomposition metrics",
                isDone = false,
            ),
            IdleTabSpec(
                id = "bench-tab-6",
                title = "Auth",
                agent = AgentKind.Codex,
                model = "gpt-6.2-sol",
                cwd = "/workspace/agents-term/app",
                topic = "WebSocket reconnect backoff, token headers, and SSH bootstrap flow",
                isDone = true,
            ),
            IdleTabSpec(
                id = "bench-tab-7",
                title = "Terminal",
                agent = AgentKind.Agy,
                model = "gemini-4-neon-high",
                cwd = "/workspace/agents-term/app/src/main/java/com/appevol/agentsterm/terminal",
                topic = "Ghostty VT dirty-row invalidation and PtySessionManager lifecycle",
                isDone = false,
            ),
            IdleTabSpec(
                id = "bench-tab-8",
                title = "Release",
                agent = AgentKind.Claude,
                model = "opus",
                cwd = "/workspace/agents-term/infra",
                topic = "APK and daemon release tag pinning, baseline profiles, and CI gates",
                isDone = true,
            ),
        )

    fun workspace(base: WorkspaceState): WorkspaceState {
        val chatTabs =
            base.tabs
                .filterNot { it.id == BenchmarkWorkloads.TAB_PTY_SHELL_ID }
                .map { tab ->
                    if (tab.id == BenchmarkWorkloads.TAB_DAEMON_REFACTOR_ID) {
                        tab.copy(status = TabStatus.DONE)
                    } else {
                        tab
                    }
                }
        val ptyTab = base.tabs.first { it.id == BenchmarkWorkloads.TAB_PTY_SHELL_ID }
        val extraTabs = extraIdleTabSpecs.mapIndexed { idx, spec ->
            TabRecord(
                id = spec.id,
                title = spec.title,
                agent = spec.agent,
                cwd = spec.cwd,
                model = spec.model,
                status = if (spec.isDone) TabStatus.DONE else TabStatus.IDLE,
                createdAt = BASE_TIMESTAMP_MS + (idx + 4) * 1_000L,
                updatedAt = BASE_TIMESTAMP_MS + 40_000L - idx * 2_000L,
            )
        }
        val messagesByTab = base.messagesByTab.toMutableMap()
        messagesByTab[BenchmarkWorkloads.TAB_DAEMON_REFACTOR_ID]?.let { daemonMessages ->
            messagesByTab[BenchmarkWorkloads.TAB_DAEMON_REFACTOR_ID] =
                appendCompletedNoteToLastAssistant(daemonMessages)
        }
        extraIdleTabSpecs.forEachIndexed { idx, spec ->
            messagesByTab[spec.id] = buildIdleChatTranscript(spec, seed = idx + 30)
        }
        return base.copy(
            tabs = chatTabs + extraTabs + ptyTab,
            messagesByTab = messagesByTab,
        )
    }

    fun replyPlan(baseTab: TabRecord): StreamingReplyPlan {
        val initialThinking = buildInitialThinkingChunks()
        val preToolChunks = buildPreToolTextChunks()
        val toolPhase = buildToolPhase()
        val postToolChunks = buildPostToolTextChunks()
        val deltaEvents =
            buildHeavyStreamEvents(
                initialThinking = initialThinking,
                preToolChunks = preToolChunks,
                toolPhaseEvents = toolPhase.events,
                postToolChunks = postToolChunks,
            )
        val durationMs = deltaEvents.size * BenchmarkWorkloads.STREAMING_DELTA_INTERVAL_MS
        val initialMessage = heavyInitialMessage()
        val completedMessage =
            buildCompletedMessage(
                initialMessage = initialMessage,
                preToolText = preToolChunks.joinToString(""),
                postToolText = postToolChunks.joinToString(""),
                thinking = (initialThinking + toolPhase.thinkingChunks).joinToString(""),
                toolCalls = toolPhase.completedToolCalls,
                durationMs = durationMs,
            )
        return StreamingReplyPlan(
            tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID,
            messageId = BenchmarkWorkloads.STREAMING_HEAVY_MESSAGE_ID,
            deltaIntervalMs = BenchmarkWorkloads.STREAMING_DELTA_INTERVAL_MS,
            tabWorkingEvent =
                tabStatusEvent(
                    baseTab = baseTab,
                    status = TabStatus.WORKING,
                    detail = "Streaming heavy workspace audit…",
                    atMs = STREAM_TIMESTAMP_MS,
                ),
            messageCreatedEvent =
                WsServerEvent.MessageCreated(
                    tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID,
                    message = initialMessage,
                ),
            deltaEvents = deltaEvents,
            messageUpdatedEvent =
                WsServerEvent.MessageUpdated(
                    tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID,
                    message = completedMessage,
                ),
            tabIdleEvent =
                tabStatusEvent(
                    baseTab = baseTab,
                    status = TabStatus.IDLE,
                    detail = null,
                    atMs = STREAM_TIMESTAMP_MS + durationMs,
                ),
        )
    }

    private fun buildCompletedMessage(
        initialMessage: ChatMessage,
        preToolText: String,
        postToolText: String,
        thinking: String,
        toolCalls: List<ToolCallItem>,
        durationMs: Long,
    ): ChatMessage =
        initialMessage.copy(
            text = preToolText + postToolText,
            thinking = thinking,
            toolCalls = toolCalls,
            segments =
                buildList {
                    add(MessageSegment(type = MessageSegmentType.TEXT, text = preToolText))
                    toolCalls.forEach {
                        add(MessageSegment(type = MessageSegmentType.TOOL, toolCallId = it.id))
                    }
                    add(MessageSegment(type = MessageSegmentType.TEXT, text = postToolText))
                },
            status = MessageStatus.COMPLETE,
            usage =
                UsageStats(
                    inputTokens = 28_640L,
                    outputTokens = 4_120L,
                    durationMs = durationMs,
                ),
            updatedAt = STREAM_TIMESTAMP_MS + durationMs,
        )

    private fun tabStatusEvent(
        baseTab: TabRecord,
        status: TabStatus,
        detail: String?,
        atMs: Long,
    ): WsServerEvent =
        WsServerEvent.TabUpdated(
            tab = baseTab.copy(status = status, statusDetail = detail, updatedAt = atMs),
        )

    private fun appendCompletedNoteToLastAssistant(messages: List<ChatMessage>): List<ChatMessage> {
        val lastIdx = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
        if (lastIdx < 0) return messages
        val last = messages[lastIdx]
        val suffix = "\n\nAll audit checks verified and archived."
        val updatedSegments =
            if (last.segments.lastOrNull()?.type == MessageSegmentType.TEXT) {
                val tail = last.segments.last()
                last.segments.dropLast(1) + tail.copy(text = tail.text.orEmpty() + suffix)
            } else {
                last.segments +
                    MessageSegment(type = MessageSegmentType.TEXT, text = suffix.trimStart())
            }
        val updated = last.copy(text = last.text + suffix, segments = updatedSegments)
        return messages.mapIndexed { idx, msg -> if (idx == lastIdx) updated else msg }
    }

    private fun buildIdleChatTranscript(spec: IdleTabSpec, seed: Int): List<ChatMessage> =
        buildList {
            var turn = 0
            fun nextTs(): Long = BASE_TIMESTAMP_MS + (++turn * 4_500L)

            for (round in 1..IDLE_TAB_ROUNDS) {
                add(
                    ChatMessage(
                        id = "${spec.id}-u-$round",
                        tabId = spec.id,
                        role = MessageRole.USER,
                        text =
                            "Pass #$round on ${spec.title}: verify ${spec.topic} across " +
                                "`${spec.cwd}` and capture regressions in `StreamingPerfTest.kt`.",
                        createdAt = nextTs(),
                        updatedAt = nextTs(),
                    ),
                )
                val isFinalRound = round == IDLE_TAB_ROUNDS
                add(
                    buildIdleAssistantMessage(
                        spec = spec,
                        round = round,
                        seed = seed,
                        timestampMs = nextTs(),
                        appendCompletionNote = isFinalRound && spec.isDone,
                    ),
                )
            }
        }

    private fun buildIdleAssistantMessage(
        spec: IdleTabSpec,
        round: Int,
        seed: Int,
        timestampMs: Long,
        appendCompletionNote: Boolean,
    ): ChatMessage {
        val tc =
            ToolCallItem(
                id = "${spec.id}-m$round-tc-1",
                name = if (round % 2 == 0) "run_command" else "read_file",
                inputSummary = "${spec.cwd}/Pass$round.kt",
                inputJson = """{"Path":"${spec.cwd}/Pass$round.kt","StartLine":1,"EndLine":180}""",
                output = "Verified pass $round for ${spec.title} with zero frame drops.",
                status = ToolCallStatus.DONE,
                durationMs = 64L + round * 19L,
            )
        val intro =
            "### ${spec.title} Verification #$round\n\n" +
                "Reviewed `${spec.cwd}/Pass$round.kt` focusing on ${spec.topic}. " +
                "Checked `WorkspaceChromeState`, `ChatFeed.buildItems`, and `InlineTextCache`."
        val body = buildString {
            for (item in 1..6) {
                appendLine(
                    "- [x] Item $seed.$round.$item: validated `Stage${round}_$item` and " +
                        "confirmed zero spurious recompositions for `${spec.id}`",
                )
            }
            appendLine()
            appendLine("```kotlin")
            for (line in 1..10) {
                appendLine(
                    "private fun verify${spec.title}Step${round}_$line(count: Int): Int = count + $line",
                )
            }
            appendLine("```")
            if (appendCompletionNote) {
                appendLine()
                appendLine("Verification suite complete for `${spec.title}`.")
            }
        }
        return ChatMessage(
            id = "${spec.id}-a-$round",
            tabId = spec.id,
            role = MessageRole.ASSISTANT,
            text = "$intro\n\n$body",
            toolCalls = listOf(tc),
            segments =
                listOf(
                    MessageSegment(type = MessageSegmentType.TEXT, text = intro),
                    MessageSegment(type = MessageSegmentType.TOOL, toolCallId = tc.id),
                    MessageSegment(type = MessageSegmentType.TEXT, text = body),
                ),
            model = spec.model,
            usage =
                UsageStats(
                    inputTokens = 10_200L + round * 420L,
                    outputTokens = 1_450L + round * 110L,
                    durationMs = 2_240L + round * 160L,
                ),
            createdAt = timestampMs,
            updatedAt = timestampMs,
        )
    }

    private data class ToolPhaseScript(
        val events: List<WsServerEvent>,
        val thinkingChunks: List<String>,
        val completedToolCalls: List<ToolCallItem>,
    )

    private fun heavyInitialMessage(): ChatMessage =
        ChatMessage(
            id = BenchmarkWorkloads.STREAMING_HEAVY_MESSAGE_ID,
            tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID,
            role = MessageRole.ASSISTANT,
            text = "",
            status = MessageStatus.STREAMING,
            model = "gemini-4-neon-high",
            createdAt = STREAM_TIMESTAMP_MS,
            updatedAt = STREAM_TIMESTAMP_MS,
        )

    private fun buildInitialThinkingChunks(): List<String> =
        listOf(
            "Inspecting 9-tab workspace chrome isolation across 7 idle completed chat tabs and 1 PTY shell tab. ",
            "Checking `WorkspaceState.toChromeState`, `WORK_DONE_TOKEN` scanning, and `PtySessionManager.observeWorkspace`. ",
            "Tracing 60 ms `PendingDeltaBuffer` flushes into `ChatFeed.buildItems` and `Recomposer:recompose`. ",
            "Preparing interleaved running-to-done tool call run followed by multi-segment markdown streaming.",
        )

    private fun buildPreToolTextChunks(): List<String> =
        listOf(
            "## Heavy Multi-Tab Streaming Performance Audit\n\n",
            "Evaluating sustained 60 ms streaming throughput inside a **9-tab workspace** containing " +
                "the active `Scroll Audit` transcript, seven idle completed chat tabs (four carrying " +
                "completion markers), and an active Ghostty PTY shell session. ",
            "Every unisolated emission on `AgentsTermRepository.state` forces `Workspace.toChromeState`, " +
                "`PtySessionManager.observeWorkspace`, and `DaemonUpdateController` to wake on the main thread " +
                "during live reply delivery.\n\n",
            "Before collecting tool diagnostics, we capture baseline recomposition counts via " +
                "`Recomposer:recompose` and `Compose:recompose` alongside `ChatFeed.buildItems`, " +
                "`ChatMarkdownCache.prepareFrame`, `StreamingMarkdown.update`, and `Ws.flushDeltas`. ",
            "See the [Jetpack Macrobenchmark guide](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-overview) " +
                "and [Compose tracing reference](https://developer.android.com/develop/ui/compose/tooling/tracing) " +
                "for interpreting trace section sums across iterations.\n\n",
            "In addition to chrome churn, pure-text and tool-interleaved messages allocate fresh " +
                "`String` and `List<MessageSegment>` copies on every `message_delta` flush unless " +
                "`PendingDeltaBuffer` shares immutable text references and updates the trailing segment " +
                "in a single pre-sized buffer. ",
            "Meanwhile, `ChatScreen` must keep `LazyColumn` scroll anchoring pinned via " +
                "`ChatAutoScrollState` without invalidating historical message cards or recalculating " +
                "frozen markdown blocks.\n\n",
            "To mirror production agent turns, we first run a multi-step tool inspection phase while " +
                "`SandclockIndicator` animates in the active `ToolRun` header, then transition both tool " +
                "calls to `done` and stream a large multi-segment report below the completed tool run. ",
            "That exercises `appendTextDeltaToSegments` across non-text segment boundaries as well as " +
                "`ToolRun` feed item reuse during subsequent post-tool deltas.\n\n",
            "Starting live file and benchmark profiler checks across `AgentsTermRepository.kt`, " +
                "`PendingDeltaBuffer.kt`, `ChatScreen.kt`, and `AsyncMarkdownParser.kt` now. ",
            "Each tool update will stream status transitions cleanly before we emit the checklist, " +
                "12-row frame budget table, and 60-line virtualized Kotlin patch.\n\n",
            "Running workspace chrome and recomposition probes…\n\n",
        )

    private data class HeavyToolFixtures(
        val tc1Running: ToolCallItem,
        val tc1Done: ToolCallItem,
        val tc2Running: ToolCallItem,
        val tc2Done: ToolCallItem,
    )

    private fun buildToolFixtures(messageId: String): HeavyToolFixtures {
        val tc1Running =
            ToolCallItem(
                id = "$messageId-tc-1",
                name = "read_file",
                inputSummary = "app/src/main/java/com/appevol/agentsterm/ui/chat/ChatScreen.kt",
                inputJson =
                    """{"Path":"app/src/main/java/com/appevol/agentsterm/ui/chat/ChatScreen.kt","StartLine":1,"EndLine":260}""",
                status = ToolCallStatus.RUNNING,
            )
        val tc1Done =
            tc1Running.copy(
                output =
                    "Read 260 lines from ChatScreen.kt: verified LazyColumn keys, " +
                        "ChatAutoScrollState pin behavior, and ToolRun feed reuse.",
                status = ToolCallStatus.DONE,
                durationMs = 310L,
            )
        val tc2Running =
            ToolCallItem(
                id = "$messageId-tc-2",
                name = "run_command",
                inputSummary = "gradle :app:testDebugUnitTest --tests '*StreamingPerfTest*'",
                inputJson =
                    """{"CommandLine":"gradle :app:testDebugUnitTest --tests '*StreamingPerfTest*'"}""",
                output = "Executing StreamingPerfTest across 9-tab workspace fixture…",
                status = ToolCallStatus.RUNNING,
            )
        val tc2Done =
            tc2Running.copy(
                output =
                    "StreamingPerfTest PASSED (0 chrome emissions across 120 deltas; " +
                        "multi-segment append verified; SandclockIndicator stayed active for 11 ticks).",
                status = ToolCallStatus.DONE,
                durationMs = 420L,
            )
        return HeavyToolFixtures(tc1Running, tc1Done, tc2Running, tc2Done)
    }

    private fun buildToolPhase(): ToolPhaseScript {
        val tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID
        val messageId = BenchmarkWorkloads.STREAMING_HEAVY_MESSAGE_ID
        val fixtures = buildToolFixtures(messageId)
        val runningThinking =
            List(RUNNING_TOOL_THINKING_TICKS) { idx ->
                " Inspecting tool trace slice #${idx + 1}: verifying `SandclockIndicator` frame " +
                    "pacing and zero `Workspace.toChromeState` recomputations while tools run."
            }
        val events = buildList {
            // Tick 1: start tc1 ("running")
            add(toolUpdateEnvelope(tabId, messageId, fixtures.tc1Running))
            // Ticks 2..5: thinking deltas while tc1 remains "running"
            runningThinking.forEach { chunk ->
                add(
                    WsServerEvent.MessageDelta(
                        tabId = tabId,
                        messageId = messageId,
                        thinkingDelta = chunk,
                    ),
                )
            }
            // Tick 6: start tc2 ("running") before tc1 finishes so ToolRun stays continuously
            // active
            add(toolUpdateEnvelope(tabId, messageId, fixtures.tc2Running))
            // Tick 7: finish tc1 ("done") while tc2 continues running
            add(toolUpdateEnvelope(tabId, messageId, fixtures.tc1Done))
            // Ticks 8..11: progressive stdout updates while tc2 stays "running"
            repeat(RUNNING_TOOL_PROGRESS_TICKS) { step ->
                add(
                    toolUpdateEnvelope(
                        tabId,
                        messageId,
                        fixtures.tc2Running.copy(
                            output =
                                "StreamingPerfTest stage ${step + 1}/$RUNNING_TOOL_PROGRESS_TICKS: " +
                                    "chromeEmissions=0, activeDeltas=${(step + 1) * 30}, " +
                                    "recomposeSlices=${step + 2}",
                        ),
                    ),
                )
            }
            // Tick 12: finish tc2 ("done") -> ToolRun transitions cleanly from running to completed
            add(toolUpdateEnvelope(tabId, messageId, fixtures.tc2Done))
        }
        return ToolPhaseScript(
            events = events,
            thinkingChunks = runningThinking,
            completedToolCalls = listOf(fixtures.tc1Done, fixtures.tc2Done),
        )
    }

    private fun toolUpdateEnvelope(
        tabId: String,
        messageId: String,
        toolCall: ToolCallItem,
    ): WsServerEvent =
        WsServerEvent.ToolUpdate(
            tabId = tabId,
            messageId = messageId,
            toolCall = toolCall,
        )

    private fun buildHeavyStreamEvents(
        initialThinking: List<String>,
        preToolChunks: List<String>,
        toolPhaseEvents: List<WsServerEvent>,
        postToolChunks: List<String>,
    ): List<WsServerEvent> = buildList {
        val tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID
        val messageId = BenchmarkWorkloads.STREAMING_HEAVY_MESSAGE_ID
        initialThinking.forEach { chunk ->
            add(
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    messageId = messageId,
                    thinkingDelta = chunk,
                ),
            )
        }
        preToolChunks.forEach { chunk ->
            add(
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    messageId = messageId,
                    textDelta = chunk,
                ),
            )
        }
        addAll(toolPhaseEvents)
        postToolChunks.forEach { chunk ->
            add(
                WsServerEvent.MessageDelta(
                    tabId = tabId,
                    messageId = messageId,
                    textDelta = chunk,
                ),
            )
        }
    }

    private fun buildPostToolTextChunks(): List<String> = buildList {
        addAll(buildPostToolProseChunks())
        addAll(buildPostToolListChunks())
        addAll(buildPostToolTableChunks())
        addAll(buildPostToolCodeBlockChunks())
        addAll(buildPostToolSummaryChunks())
    }

    private fun buildPostToolProseChunks(): List<String> =
        listOf(
            "### Post-Tool Recomposition & State Isolation Findings\n\n",
            "Both tool checks finished cleanly and transitioned the interleaved `ToolRun` from " +
                "`running` to `done` while preserving the pre-tool `MessageSegment` prefix. ",
            "Every text delta emitted from this point forward exercises the multi-segment branch of " +
                "`appendTextDeltaToSegments`, updating only the trailing text segment without copying " +
                "earlier tool call entries or invalidating the completed `ToolRun` feed item.\n\n",
            "Across the 9-tab workspace, isolating `_chromeState` inside `AgentsTermRepository` " +
                "prevents `Workspace.toChromeState` from scanning the seven idle completed chat tabs " +
                "for `WORK_DONE_TOKEN` during active streaming ticks. ",
            "Because `PtySessionManager.observeWorkspace` and `DaemonUpdateController` collect " +
                "`repo.chromeState` instead of raw `repo.state`, neither collector wakes on 60 ms " +
                "message delta flushes.\n\n",
            "On the rendering side, `ChatMarkdownCache.prepareFrame` pairs with " +
                "`StreamingMarkdownState` so completed paragraphs, lists, tables, and 20-line " +
                "`VirtualizedCodeBlock` chunks freeze into stable `ChatFeedItem` keys. ",
            "Only the live tail item recomposes as new chunks land, keeping `Recomposer:recompose` " +
                "and `Compose:recompose` bounded even as the total reply crosses 18 KB.\n\n",
            "We also verified that `ChatAutoScrollState` maintains bottom-pin tracking without " +
                "triggering redundant scroll animations or full-viewport `LazyColumn` relayouts when " +
                "individual streaming lines wrap inside the active tail block. ",
            "Refer to [Android Compose performance best practices](https://developer.android.com/develop/ui/compose/performance) " +
                "and [Lazy layouts guidance](https://developer.android.com/develop/ui/compose/lists) " +
                "for stability and key design details.\n\n",
            "Finally, `MessagePresentation.buildAssistantDisplayBlocks` defers `cleanAssistantText` " +
                "until fallback paths actually need it and guards `stripLeadingTaskSummaryTag` with an " +
                "O(1) leading-`<` check. ",
            "Combined with `PendingDeltaBuffer` single-allocation `StringBuilder` merges, this cuts " +
                "per-flush heap churn dramatically across long multi-segment replies.\n\n",
            "Below is the full verification checklist, 12-stage timing breakdown, and 60-line Kotlin " +
                "streaming reducer reference.\n\n",
        )

    private fun buildPostToolListChunks(): List<String> = buildList {
        add("### Heavy Workspace Streaming Verification Checklist\n\n")
        for (item in 1..HEAVY_LIST_ITEMS) {
            val check = if (item % 5 == 0) "[ ]" else "[x]"
            val stage = "Stage${item.toString().padStart(2, '0')}"
            add(
                "- $check Check #$item (`$stage`): verify `ChatFeed.buildItems`, " +
                    "`ChatMarkdownCache.prepareFrame`, and `InlineTextCache` keep frozen " +
                    "prefix stability on tick `$item`\n",
            )
        }
        add("\n")
    }

    private fun buildPostToolTableChunks(): List<String> = buildList {
        add("### 12-Stage Streaming Frame Budget Breakdown\n\n")
        add(
            "| Stage | Trace Section | Module Path | P50 Budget | P95 Budget | Target |\n" +
                "| :--- | :--- | :--- | ---: | ---: | :---: |\n",
        )
        val rows =
            listOf(
                Triple("01", "Ws.flushDeltas", "core-data/PendingDeltaBuffer.kt"),
                Triple("02", "Ws.reduceEvent", "core-data/WorkspaceState.kt"),
                Triple("03", "Workspace.toChromeState", "data/AgentsTermRepository.kt"),
                Triple("04", "ChatFeed.buildItems", "ui/chat/ChatScreen.kt"),
                Triple(
                    "05",
                    "ChatMarkdownCache.prepareFrame",
                    "ui/markdown/AsyncMarkdownParser.kt",
                ),
                Triple("06", "StreamingMarkdown.update", "ui/markdown/StreamingMarkdown.kt"),
                Triple("07", "MarkdownParser.parseDocument", "core-markdown/MarkdownParser.kt"),
                Triple("08", "MarkdownInline.build", "ui/markdown/MarkdownInline.kt"),
                Triple("09", "Markdown.inlineCodeChips", "ui/markdown/CodeChip.kt"),
                Triple("10", "MarkdownTable.measure", "ui/markdown/MarkdownTable.kt"),
                Triple("11", "Recomposer:recompose", "androidx/compose/runtime/Recomposer.kt"),
                Triple("12", "Compose:recompose", "androidx/compose/runtime/Composer.kt"),
            )
        rows.take(HEAVY_TABLE_ROWS).forEachIndexed { idx, (id, trace, path) ->
            val p50 = (idx % 4) + 1
            val p95 = p50 + (idx % 3) + 2
            add(
                "| Phase $id | `$trace` | `$path` | $p50.${(idx + 3) % 9} ms | " +
                    "$p95.${(idx + 5) % 9} ms | `pass` |\n",
            )
        }
        add("\n")
    }

    private fun buildPostToolCodeBlockChunks(): List<String> = buildList {
        add(
            "### Virtualized 60-Line Kotlin Streaming Snapshot\n\n" +
                "The following 60-line Kotlin block crosses three `CODE_BLOCK_CHUNK_LINES` (20-line) " +
                "virtualization boundaries so `splitCodeBlockIntoChunks` freezes completed chunks into " +
                "stable `ChatFeedItem` rows while only the tail chunk updates:\n\n",
        )
        add("```kotlin\n")
        for (pair in 1..HEAVY_CODE_CHUNK_PAIRS) {
            val lineA = (pair - 1) * 2 + 1
            val lineB = lineA + 1
            add(
                "internal fun evaluateSlice$lineA(tabs: Int, deltaBytes: Int, frozen: Int): Int = " +
                    "(tabs * 7 + deltaBytes + frozen * $pair).coerceAtLeast(0)\n" +
                    "internal fun recordSlice$lineB(id: Int, recomposeUs: Long, chrome: Int): String = " +
                    "\"slice=\$id us=\$recomposeUs chrome=\$chrome\"\n",
            )
        }
        add("```\n\n")
    }

    private fun buildPostToolSummaryChunks(): List<String> =
        listOf(
            "### Heavy Workspace Streaming Summary\n\n",
            "Across the full 60 ms deterministic replay, the heavy workspace scenario validated " +
                "thinking updates, dense inline code paragraphs, an 11-tick running-to-done " +
                "`ToolCallItem` run with live `SandclockIndicator` rendering, ",
            "multi-segment post-tool text appending, a 19-item checklist, a 12-row GFM metrics " +
                "table, and a 60-line virtualized Kotlin code block inside a 9-tab workspace.\n\n",
            "With `Recomposer:recompose`, `Compose:recompose`, `Workspace.toChromeState`, " +
                "`ChatFeed.buildItems`, `ChatMarkdownCache.prepareFrame`, and `Ws.flushDeltas` " +
                "captured together in Perfetto traces, ",
            "regressions in state derivation, string allocation, feed reuse, or recomposition " +
                "scope isolation surface immediately on the macrobenchmark dashboard.\n\n",
            "Confirming final token usage metadata (`inputTokens = 28640`, `outputTokens = 4120`) " +
                "and reconciling multi-segment message state prior to `message_updated` (`complete`). ",
            "All seven idle background chat tabs and the seeded Ghostty PTY shell tab remain " +
                "untouched while the active streaming tab transitions cleanly back to `idle`.\n\n",
            "Benchmark trace artifacts are ready for P50/P90/P95/P99 frame-timing and sum-duration " +
                "comparison against the baseline `streamingReply` curve. ",
            "See [Android Perfetto tracing](https://ui.perfetto.dev) to inspect individual frame " +
                "slices and recomposition counts end-to-end. ",
            "Heavy workspace streaming frame audit complete.",
        )
}

private object StatusChurnStreamingWorkload {
    private const val STREAM_TIMESTAMP_MS = 1_764_374_520_000L
    private const val STATUS_CHURN_ROUNDS = 24

    fun workspace(heavyBase: WorkspaceState): WorkspaceState {
        val workingBgIds =
            setOf(
                BenchmarkWorkloads.TAB_DAEMON_REFACTOR_ID,
                BenchmarkWorkloads.TAB_CI_PIPELINE_ID,
            )
        val updatedTabs =
            heavyBase.tabs.map { tab ->
                if (tab.id in workingBgIds) {
                    tab.copy(
                        status = TabStatus.WORKING,
                        statusDetail = "Running background checks…",
                    )
                } else {
                    tab
                }
            }
        return heavyBase.copy(tabs = updatedTabs)
    }

    fun replyPlan(baseTab: TabRecord): StreamingReplyPlan {
        val tabId = BenchmarkWorkloads.TAB_SCROLL_AUDIT_ID
        val messageId = BenchmarkWorkloads.STREAMING_STATUS_CHURN_MESSAGE_ID
        val initialMessage =
            ChatMessage(
                id = messageId,
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.STREAMING,
                model = "gemini-4-neon-high",
                createdAt = STREAM_TIMESTAMP_MS,
                updatedAt = STREAM_TIMESTAMP_MS,
            )

        val (events, fullText) = buildStatusChurnEvents(tabId = tabId, messageId = messageId)
        val durationMs = events.size * BenchmarkWorkloads.STREAMING_DELTA_INTERVAL_MS
        val completedMessage =
            initialMessage.copy(
                text = fullText,
                segments = listOf(MessageSegment(type = MessageSegmentType.TEXT, text = fullText)),
                status = MessageStatus.COMPLETE,
                usage =
                    UsageStats(
                        inputTokens = 14_200L,
                        outputTokens = 1_180L,
                        durationMs = durationMs,
                    ),
                updatedAt = STREAM_TIMESTAMP_MS + durationMs,
            )
        return StreamingReplyPlan(
            tabId = tabId,
            messageId = messageId,
            deltaIntervalMs = BenchmarkWorkloads.STREAMING_DELTA_INTERVAL_MS,
            tabWorkingEvent =
                WsServerEvent.TabUpdated(
                    tab =
                        baseTab.copy(
                            status = TabStatus.WORKING,
                            statusDetail = "Starting multi-tab status churn audit…",
                            updatedAt = STREAM_TIMESTAMP_MS,
                        ),
                ),
            messageCreatedEvent =
                WsServerEvent.MessageCreated(
                    tabId = tabId,
                    message = initialMessage,
                ),
            deltaEvents = events,
            messageUpdatedEvent =
                WsServerEvent.MessageUpdated(
                    tabId = tabId,
                    message = completedMessage,
                ),
            tabIdleEvent =
                WsServerEvent.TabUpdated(
                    tab =
                        baseTab.copy(
                            status = TabStatus.IDLE,
                            statusDetail = null,
                            updatedAt = STREAM_TIMESTAMP_MS + durationMs,
                        ),
                ),
        )
    }

    private fun buildStatusChurnEvents(
        tabId: String,
        messageId: String,
    ): Pair<List<WsServerEvent>, String> {
        val bgTabA = BenchmarkWorkloads.TAB_DAEMON_REFACTOR_ID
        val bgTabB = BenchmarkWorkloads.TAB_CI_PIPELINE_ID
        val text = StringBuilder()
        val events = buildList {
            for (round in 1..STATUS_CHURN_ROUNDS) {
                val atMs = STREAM_TIMESTAMP_MS + round * 180L
                add(
                    statusEvent(
                        tabId = bgTabA,
                        detail = "Running cargo test --manifest-path daemon/Cargo.toml ($round)",
                        atMs = atMs,
                    ),
                )
                val chunk =
                    if (round == 1) {
                        "## Multi-Tab Status Churn Benchmark\n\n" +
                            "Streaming reply while two background tabs emit rapid `tab_status` updates. "
                    } else {
                        "Step $round: verified `WorkspaceChromeState` skips progress-only updates " +
                            "while `activeStatusDetail` updates the composer leaf.\n"
                    }
                text.append(chunk)
                add(
                    WsServerEvent.MessageDelta(
                        tabId = tabId,
                        messageId = messageId,
                        textDelta = chunk,
                    ),
                )
                val activeDetail =
                    if (round % 2 == 0) {
                        "Antigravity is thinking…"
                    } else {
                        "Running edit_file: WorkspaceChrome.kt (pass $round)"
                    }
                add(statusEvent(tabId = tabId, detail = activeDetail, atMs = atMs + 60L))
                add(
                    statusEvent(
                        tabId = bgTabB,
                        detail = "Running gradle :app:testDebugUnitTest (step $round)",
                        atMs = atMs + 120L,
                    ),
                )
            }
        }
        return events to text.toString()
    }

    private fun statusEvent(tabId: String, detail: String, atMs: Long): WsServerEvent =
        WsServerEvent.TabStatus(
            tabId = tabId,
            status = TabStatus.WORKING,
            statusDetail = detail,
            updatedAt = atMs,
        )
}
