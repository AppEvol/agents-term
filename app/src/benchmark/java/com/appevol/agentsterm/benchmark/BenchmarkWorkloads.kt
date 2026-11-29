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

/**
 * Deterministic, zero-network chat workspace fixtures for Jetpack Macrobenchmark.
 *
 * Covers the primary UI scrolling hotspots: dense inline code chips, long bullet/task lists, GFM
 * tables, fenced code blocks, thinking accordions, collapsed/expanded tool call runs with large
 * JSON inputs, and multi-tab switching across distinct heavy transcripts.
 */
internal object BenchmarkWorkloads {
    const val TAB_SCROLL_AUDIT_ID = "bench-tab-1"
    const val TAB_DAEMON_REFACTOR_ID = "bench-tab-2"
    const val TAB_CI_PIPELINE_ID = "bench-tab-3"

    private const val BASE_TIMESTAMP_MS = 1_764_374_400_000L

    fun heavyWorkspace(): WorkspaceState {
        val tabs =
            listOf(
                TabRecord(
                    id = TAB_SCROLL_AUDIT_ID,
                    title = "Scroll Audit",
                    agent = "agy",
                    cwd = "/workspace/agents-term",
                    model = "gemini-4-neon-high",
                    status = "idle",
                    createdAt = BASE_TIMESTAMP_MS,
                    updatedAt = BASE_TIMESTAMP_MS + 60_000L,
                ),
                TabRecord(
                    id = TAB_DAEMON_REFACTOR_ID,
                    title = "Daemon Refactor",
                    agent = "claude",
                    cwd = "/workspace/agents-term/daemon-rs",
                    model = "opus",
                    status = "idle",
                    createdAt = BASE_TIMESTAMP_MS + 1_000L,
                    updatedAt = BASE_TIMESTAMP_MS + 55_000L,
                ),
                TabRecord(
                    id = TAB_CI_PIPELINE_ID,
                    title = "CI Pipeline",
                    agent = "codex",
                    cwd = "/workspace/agents-term/infra",
                    model = "gpt-6.2-sol",
                    status = "idle",
                    createdAt = BASE_TIMESTAMP_MS + 2_000L,
                    updatedAt = BASE_TIMESTAMP_MS + 50_000L,
                ),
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
            appendLine(buildMetricsTable(index, rows = 12))
            appendLine()
            appendLine(buildKotlinCodeBlock(index, lines = 28))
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
