package com.appevol.agentsterm.benchmark

import androidx.benchmark.ExperimentalBenchmarkConfigApi
import androidx.benchmark.MicrobenchmarkConfig
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentSessionRef
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.WORK_DONE_TOKEN
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WsServerEnvelope
import com.appevol.agentsterm.data.applyDeltaToMessage
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.data.computeFinishedTabIdsIncremental
import com.appevol.agentsterm.data.decodeAgentsTermJson
import com.appevol.agentsterm.data.encodeAgentsTermJson
import com.appevol.agentsterm.data.hasSameChromeAs
import com.appevol.agentsterm.data.reduceWorkspaceEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalBenchmarkConfigApi::class)
@RunWith(AndroidJUnit4::class)
class StreamingStateMicrobenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule(config = MicrobenchmarkConfig(traceAppTagEnabled = true))

    @Test
    fun pendingDeltaBufferPureText200Flushes() {
        val baseState = WORKSPACE_10_TABS
        val chunksPerFlush = PURE_TEXT_FLUSH_BATCHES
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        benchmarkRule.measureRepeated {
            val buffer = runWithMeasurementDisabled {
                PendingDeltaBuffer(scope = benchScope, flushIntervalMs = 60L, clockMs = { 0L })
            }
            var state = baseState
            for (batch in chunksPerFlush) {
                for (delta in batch) {
                    buffer.recordDelta(
                        envelope = delta,
                        activeTabId = null,
                        flushNow = {},
                        onScheduledFlush = {},
                    )
                }
                state = buffer.applyTo(state, tabId = ACTIVE_TAB_ID, consume = true)
            }
        }
    }

    @Test
    fun pendingDeltaBufferToolInterleavedFlushes() {
        val baseState = WORKSPACE_10_TABS
        val steps = TOOL_INTERLEAVED_STEPS
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        benchmarkRule.measureRepeated {
            val buffer = runWithMeasurementDisabled {
                PendingDeltaBuffer(scope = benchScope, flushIntervalMs = 60L, clockMs = { 0L })
            }
            var state = baseState
            for (step in steps) {
                for (delta in step.deltas) {
                    buffer.recordDelta(
                        envelope = delta,
                        activeTabId = null,
                        flushNow = {},
                        onScheduledFlush = {},
                    )
                }
                state = buffer.applyTo(state, tabId = ACTIVE_TAB_ID, consume = true)
                val toolEvent = step.toolEvent
                if (toolEvent != null) {
                    val prepped = buffer.prepareStateForEvent(state, toolEvent)
                    state = reduceWorkspaceEvent(prepped, toolEvent)
                }
            }
        }
    }

    @Test
    fun workspaceIncrementalFinishedTabIds10Tabs() {
        val baseState = WORKSPACE_10_TABS
        val initialFinished = baseState.finishedTabIds
        val deltas = INCREMENTAL_TAB_DELTAS
        benchmarkRule.measureRepeated {
            var prev = baseState
            var finished = initialFinished
            for (event in deltas) {
                val next = reduceWorkspaceEvent(prev, event)
                finished = computeFinishedTabIdsIncremental(prev, next, finished)
                prev = next
            }
        }
    }

    @Test
    fun buildAssistantDisplayBlocksStreaming() {
        val messages = STREAMING_DISPLAY_SNAPSHOTS
        benchmarkRule.measureRepeated {
            for (msg in messages) {
                buildAssistantDisplayBlocks(msg)
            }
        }
    }

    @Test
    fun tabStatusDetailBurst10Tabs() {
        val baseState = WORKSPACE_10_TABS
        val initialFinished = baseState.finishedTabIds
        val statusFramesJson = TAB_STATUS_BURST_JSON
        benchmarkRule.measureRepeated {
            var prev = baseState
            var finished = initialFinished
            var chromeChanges = 0
            for (raw in statusFramesJson) {
                val event = decodeAgentsTermJson<WsServerEnvelope>(raw)
                val next = reduceWorkspaceEvent(prev, event)
                val sameChrome =
                    prev.tabs.size == next.tabs.size &&
                        prev.tabs.indices.all { idx ->
                            prev.tabs[idx].hasSameChromeAs(next.tabs[idx])
                        }
                if (!sameChrome) {
                    finished = computeFinishedTabIdsIncremental(prev, next, finished)
                    chromeChanges++
                }
                prev = next
            }
            check(chromeChanges == 0)
        }
    }

    private data class InterleavedStep(
        val deltas: List<WsServerEnvelope>,
        val toolEvent: WsServerEnvelope?,
    )

    private companion object {
        const val ACTIVE_TAB_ID = "tab-9"
        const val STREAMING_MSG_ID = "msg-9-39"

        val WORKSPACE_10_TABS: WorkspaceState = buildTenTabWorkspace()

        val PURE_TEXT_FLUSH_BATCHES: List<List<WsServerEnvelope>> =
            List(200) { flushIdx ->
                List(4) { chunkIdx ->
                    WsServerEnvelope(
                        type = "message_delta",
                        tabId = ACTIVE_TAB_ID,
                        messageId = STREAMING_MSG_ID,
                        textDelta = "line_${flushIdx}_$chunkIdx: streaming payload token ",
                    )
                }
            }

        val TOOL_INTERLEAVED_STEPS: List<InterleavedStep> =
            List(120) { stepIdx ->
                val leading = if (stepIdx > 0 && stepIdx % 10 == 0) "\n\n" else ""
                val deltas =
                    listOf(
                        WsServerEnvelope(
                            type = "message_delta",
                            tabId = ACTIVE_TAB_ID,
                            messageId = STREAMING_MSG_ID,
                            textDelta =
                                "${leading}Analyzing module step $stepIdx with incremental checks. ",
                            thinkingDelta = if (stepIdx % 3 == 0) "check_$stepIdx " else null,
                        ),
                        WsServerEnvelope(
                            type = "message_delta",
                            tabId = ACTIVE_TAB_ID,
                            messageId = STREAMING_MSG_ID,
                            textDelta = "Applying update batch $stepIdx to state reducer.\n",
                        ),
                    )
                val toolEvent =
                    if (stepIdx % 10 == 9) {
                        val toolNum = stepIdx / 10
                        WsServerEnvelope(
                            type = "tool_update",
                            tabId = ACTIVE_TAB_ID,
                            messageId = STREAMING_MSG_ID,
                            toolCall =
                                ToolCallItem(
                                    id = "tc-$toolNum",
                                    name = "Bash",
                                    inputSummary = "gradle :app:testDebugUnitTest --tests '*Perf*'",
                                    status = "done",
                                    durationMs = 420L,
                                ),
                        )
                    } else {
                        null
                    }
                InterleavedStep(deltas = deltas, toolEvent = toolEvent)
            }

        val INCREMENTAL_TAB_DELTAS: List<WsServerEnvelope> =
            List(100) { idx ->
                WsServerEnvelope(
                    type = "message_delta",
                    tabId = ACTIVE_TAB_ID,
                    messageId = STREAMING_MSG_ID,
                    textDelta = "delta chunk $idx with markdown **bold** and `code` tokens.\n",
                )
            }

        val STREAMING_DISPLAY_SNAPSHOTS: List<ChatMessage> = buildStreamingDisplaySnapshots()

        val TAB_STATUS_BURST_JSON: List<String> =
            List(100) { idx ->
                val targetTabId =
                    when (idx % 3) {
                        0 -> ACTIVE_TAB_ID
                        1 -> "tab-7"
                        else -> "tab-8"
                    }
                encodeAgentsTermJson(
                    WsServerEnvelope(
                        type = "tab_status",
                        tabId = targetTabId,
                        status = "working",
                        statusDetail = "Running edit_file: WorkspaceState.kt (step $idx)",
                        updatedAt = 1_700_000_000_000L + idx * 500L,
                    ),
                )
            }

        private const val BENCH_SYSTEM_PROMPT =
            "You are responding inside AgentsTerm, a mobile app terminal/chat view on a phone or " +
                "tablet. Keep formatting mobile-friendly (concise paragraphs, short lists, avoid " +
                "overly wide tables or ASCII art).\n\n" +
                "Live app debugging: inspect the live phone app via agents_term_app_cli or check " +
                "uploaded dumps in ~/.agents-term/debug-dumps/latest/.\n\n" +
                "VM state rule: treat ~/.agents-term/ as read-only — only agentsterm-daemon " +
                "manages files in that directory."

        private fun buildTenTabWorkspace(): WorkspaceState {
            val tabs = mutableListOf<TabRecord>()
            val messagesByTab = LinkedHashMap<String, List<ChatMessage>>()
            val longBody = buildString {
                repeat(20) { line ->
                    append("Completed verification step $line across state and UI modules.\n")
                }
            }
            for (tabIdx in 0 until 10) {
                val tabId = "tab-$tabIdx"
                val isActive = tabIdx == 9
                val isWorking = tabIdx >= 7
                val isFinishedTab = tabIdx in 0..4
                val tab =
                    TabRecord(
                        id = tabId,
                        title = "Workspace Tab $tabIdx",
                        agent = "agy",
                        cwd = "/workspace/repo-$tabIdx",
                        systemPrompt = BENCH_SYSTEM_PROMPT,
                        status = if (isWorking) "working" else "idle",
                        statusDetail = if (isWorking) "Starting agy…" else null,
                        sessionRef = AgentSessionRef(kind = "agy", value = "sess-micro-$tabIdx"),
                        queuedMessages =
                            listOf(
                                QueuedMessage(
                                    id = "q-$tabIdx-0",
                                    text = "Follow up after step verification in $tabId",
                                    createdAt = 1_700_000_000_000L,
                                ),
                            ),
                    )
                tabs.add(tab)
                val msgs =
                    List(40) { msgIdx ->
                        val isLast = msgIdx == 39
                        val role = if (msgIdx % 2 == 0) "user" else "assistant"
                        val text =
                            when {
                                isActive && isLast -> ""
                                isFinishedTab && isLast -> "$longBody\n$WORK_DONE_TOKEN"
                                role == "assistant" -> longBody
                                else -> "Please run check #$msgIdx in tab $tabIdx"
                            }
                        ChatMessage(
                            id = "msg-$tabIdx-$msgIdx",
                            tabId = tabId,
                            role = role,
                            text = text,
                            segments =
                                if (role == "assistant" && text.isNotEmpty()) {
                                    listOf(MessageSegment(type = "text", text = text))
                                } else {
                                    emptyList()
                                },
                            status = if (isActive && isLast) "streaming" else "complete",
                        )
                    }
                messagesByTab[tabId] = msgs
            }
            return WorkspaceState(
                tabs = tabs,
                selectedTabId = ACTIVE_TAB_ID,
                messagesByTab = messagesByTab,
            )
        }

        private fun buildStreamingDisplaySnapshots(): List<ChatMessage> {
            val snapshots = mutableListOf<ChatMessage>()
            var pureText =
                ChatMessage(
                    id = "snap-pure",
                    tabId = ACTIVE_TAB_ID,
                    role = "assistant",
                    text = "",
                    status = "streaming",
                )
            repeat(60) { i ->
                pureText =
                    applyDeltaToMessage(
                        pureText,
                        textDelta =
                            "Paragraph $i: Verified incremental state flow updates and zero-copy segment sharing across streaming frames.\n\n",
                        thinkingDelta = null,
                    )
                snapshots.add(pureText)
            }

            val tools =
                List(6) { idx ->
                    ToolCallItem(
                        id = "snap-tc-$idx",
                        name = "ReadFile",
                        inputSummary = "WorkspaceState.kt",
                        status = "done",
                    )
                }
            var interleaved =
                ChatMessage(
                    id = "snap-interleaved",
                    tabId = ACTIVE_TAB_ID,
                    role = "assistant",
                    text = "Starting analysis across core-data modules.",
                    toolCalls = tools,
                    segments =
                        buildList {
                            add(
                                MessageSegment(
                                    type = "text",
                                    text = "Starting analysis across core-data modules.",
                                ),
                            )
                            for (tc in tools) {
                                add(MessageSegment(type = "tool", toolCallId = tc.id))
                                add(
                                    MessageSegment(
                                        type = "text",
                                        text = "Inspected result of ${tc.id} with clean diff.",
                                    ),
                                )
                            }
                        },
                    status = "streaming",
                )
            repeat(20) { i ->
                interleaved =
                    applyDeltaToMessage(
                        interleaved,
                        textDelta = "Tail streaming summary sentence $i.\n",
                        thinkingDelta = null,
                    )
                snapshots.add(interleaved)
            }
            return snapshots
        }
    }
}
