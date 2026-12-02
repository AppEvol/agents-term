package com.appevol.agentsterm.benchmark

import com.appevol.agentsterm.data.AvailableAgentInfo
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.ServerInfo
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEnvelope

/**
 * Deterministic sequence of synthetic WebSocket envelopes replayed on the repository's 60 ms delta
 * flush cadence for the offline streaming-reply macrobenchmark.
 */
internal data class StreamingReplyPlan(
    val tabId: String,
    val messageId: String,
    val deltaIntervalMs: Long,
    val tabWorkingEvent: WsServerEnvelope,
    val messageCreatedEvent: WsServerEnvelope,
    val deltaEvents: List<WsServerEnvelope>,
    val messageUpdatedEvent: WsServerEnvelope,
    val tabIdleEvent: WsServerEnvelope,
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
    const val MODE_PTY_TERMINAL = "pty_terminal"

    const val TAB_SCROLL_AUDIT_ID = "bench-tab-1"
    const val TAB_DAEMON_REFACTOR_ID = "bench-tab-2"
    const val TAB_CI_PIPELINE_ID = "bench-tab-3"
    const val TAB_PTY_SHELL_ID = "bench-tab-pty"

    const val STREAMING_MESSAGE_ID = "bench-tab-1-stream-reply"
    const val STREAMING_DELTA_INTERVAL_MS = 60L
    const val PTY_CHUNK_INTERVAL_MS = 20L
    private const val PTY_BURST_COUNT = 60

    private const val BASE_TIMESTAMP_MS = 1_764_374_400_000L
    private const val STREAM_TIMESTAMP_MS = BASE_TIMESTAMP_MS + 120_000L

    private fun scrollAuditTab(): TabRecord =
        TabRecord(
            id = TAB_SCROLL_AUDIT_ID,
            title = "Scroll Audit",
            agent = "agy",
            cwd = "/workspace/agents-term",
            model = "gemini-4-neon-high",
            status = "idle",
            createdAt = BASE_TIMESTAMP_MS,
            updatedAt = BASE_TIMESTAMP_MS + 60_000L,
        )

    private fun ptyShellTab(): TabRecord =
        TabRecord(
            id = TAB_PTY_SHELL_ID,
            title = "PTY",
            agent = "shell",
            shellMode = "pty",
            cwd = "/workspace/agents-term",
            status = "idle",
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
                    agent = "claude",
                    cwd = "/workspace/agents-term/daemon-rs",
                    model = "opus",
                    status = "idle",
                    createdAt = BASE_TIMESTAMP_MS + 1_000L,
                    updatedAt = BASE_TIMESTAMP_MS + 55_000L,
                ),
                TabRecord(
                    id = TAB_CI_PIPELINE_ID,
                    title = "CI",
                    agent = "codex",
                    cwd = "/workspace/agents-term/infra",
                    model = "gpt-6.2-sol",
                    status = "idle",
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
                                type = "agy",
                                name = "Antigravity",
                                available = true,
                            ),
                            AvailableAgentInfo(type = "claude", name = "Claude", available = true),
                            AvailableAgentInfo(type = "codex", name = "Codex", available = true),
                            AvailableAgentInfo(type = "shell", name = "Shell", available = true),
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
                role = "user",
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
                segments = listOf(MessageSegment(type = "text", text = fullText)),
                status = "complete",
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
                    status = "working",
                    detail = "Streaming frame audit…",
                    atMs = STREAM_TIMESTAMP_MS,
                ),
            messageCreatedEvent =
                WsServerEnvelope(
                    type = "message_created",
                    tabId = TAB_SCROLL_AUDIT_ID,
                    message = initialMessage,
                ),
            deltaEvents = deltaEvents,
            messageUpdatedEvent =
                WsServerEnvelope(
                    type = "message_updated",
                    tabId = TAB_SCROLL_AUDIT_ID,
                    message = completedMessage,
                ),
            tabIdleEvent =
                tabStatusEvent(
                    baseTab,
                    status = "idle",
                    detail = null,
                    atMs = STREAM_TIMESTAMP_MS + durationMs,
                ),
        )
    }

    private fun streamingInitialMessage(): ChatMessage =
        ChatMessage(
            id = STREAMING_MESSAGE_ID,
            tabId = TAB_SCROLL_AUDIT_ID,
            role = "assistant",
            text = "",
            status = "streaming",
            model = "gemini-4-neon-high",
            createdAt = STREAM_TIMESTAMP_MS,
            updatedAt = STREAM_TIMESTAMP_MS,
        )

    private fun tabStatusEvent(
        baseTab: TabRecord,
        status: String,
        detail: String?,
        atMs: Long,
    ): WsServerEnvelope =
        WsServerEnvelope(
            type = "tab_updated",
            tab = baseTab.copy(status = status, statusDetail = detail, updatedAt = atMs),
        )

    private fun buildStreamingDeltaEvents(
        thinkingChunks: List<String>,
        textChunks: List<String>,
    ): List<WsServerEnvelope> = buildList {
        for (chunk in thinkingChunks) {
            add(
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = TAB_SCROLL_AUDIT_ID,
                    messageId = STREAMING_MESSAGE_ID,
                    thinkingDelta = chunk,
                ),
            )
        }
        for (chunk in textChunks) {
            add(
                WsServerEnvelope(
                    type = "message_delta",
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
                    role = "user",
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
                    role = "user",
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
                    role = "user",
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
            add(MessageSegment(type = "text", text = introText))
            toolCalls.forEach { add(MessageSegment(type = "tool", toolCallId = it.id)) }
            add(MessageSegment(type = "text", text = bodyText))
        }
        return ChatMessage(
            id = "$tabId-a-$index",
            tabId = tabId,
            role = "assistant",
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
            add(MessageSegment(type = "text", text = introText))
            toolCalls.forEach { add(MessageSegment(type = "tool", toolCallId = it.id)) }
            add(MessageSegment(type = "text", text = bodyText))
        }
        return ChatMessage(
            id = "$tabId-a-$index",
            tabId = tabId,
            role = "assistant",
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
            add(MessageSegment(type = "text", text = introText))
            toolCalls.forEach { add(MessageSegment(type = "tool", toolCallId = it.id)) }
            add(MessageSegment(type = "text", text = bodyText))
        }
        return ChatMessage(
            id = "$tabId-a-$index",
            tabId = tabId,
            role = "assistant",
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
                status = "done",
                durationMs = 42L + idx * 17L,
            )
        }
    }
}
