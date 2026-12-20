package com.appevol.agentsterm.benchmark

import androidx.benchmark.ExperimentalBenchmarkConfigApi
import androidx.benchmark.MicrobenchmarkConfig
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AgentSessionRef
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PendingDeltaBuffer
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WorkspaceStore
import com.appevol.agentsterm.data.WsServerEvent
import com.appevol.agentsterm.data.applyDeltaToMessage
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.data.decodeWsServerEvent
import com.appevol.agentsterm.data.encodeAgentsTermJson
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
            val (store, buffer) =
                runWithMeasurementDisabled {
                    WorkspaceStore.fromSnapshot(baseState) to
                        PendingDeltaBuffer(
                            scope = benchScope,
                            flushIntervalMs = 60L,
                            clockMs = { 0L },
                        )
                }
            for (batch in chunksPerFlush) {
                for (delta in batch) {
                    buffer.recordDelta(
                        event = delta,
                        activeTabId = null,
                        flushNow = {},
                        onScheduledFlush = {},
                    )
                }
                buffer.applyToStore(store, tabId = ACTIVE_TAB_ID, consume = true)
            }
        }
    }

    @Test
    fun pendingDeltaBufferToolInterleavedFlushes() {
        val baseState = WORKSPACE_10_TABS
        val steps = TOOL_INTERLEAVED_STEPS
        val benchScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        benchmarkRule.measureRepeated {
            val (store, buffer) =
                runWithMeasurementDisabled {
                    WorkspaceStore.fromSnapshot(baseState) to
                        PendingDeltaBuffer(
                            scope = benchScope,
                            flushIntervalMs = 60L,
                            clockMs = { 0L },
                        )
                }
            for (step in steps) {
                for (delta in step.deltas) {
                    buffer.recordDelta(
                        event = delta,
                        activeTabId = null,
                        flushNow = {},
                        onScheduledFlush = {},
                    )
                }
                buffer.applyToStore(store, tabId = ACTIVE_TAB_ID, consume = true)
                val toolEvent = step.toolEvent
                if (toolEvent != null) {
                    buffer.prepareStoreForEvent(store, toolEvent)
                    store.applyEvent(toolEvent)
                }
            }
        }
    }

    @Test
    fun workspaceFinishedTabIds10Tabs() {
        val baseState = WORKSPACE_10_TABS
        val deltas = INCREMENTAL_TAB_DELTAS
        benchmarkRule.measureRepeated {
            val store = runWithMeasurementDisabled { WorkspaceStore.fromSnapshot(baseState) }
            val chromeBefore = store.chromeState.value
            for (event in deltas) {
                store.applyEvent(event)
            }
            check(store.chromeState.value === chromeBefore)
            check(store.chromeState.value.finishedTabIds.size == 5)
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
        val statusFramesJson = TAB_STATUS_BURST_JSON
        benchmarkRule.measureRepeated {
            val store = runWithMeasurementDisabled { WorkspaceStore.fromSnapshot(baseState) }
            val initialChrome = store.chromeState.value
            var chromeChanges = 0
            for (raw in statusFramesJson) {
                val event = decodeWsServerEvent(raw)
                store.applyEvent(event)
                if (store.chromeState.value !== initialChrome) {
                    chromeChanges++
                }
            }
            check(chromeChanges == 0)
        }
    }

    private data class InterleavedStep(
        val deltas: List<WsServerEvent.MessageDelta>,
        val toolEvent: WsServerEvent.ToolUpdate?,
    )

    private companion object {
        const val ACTIVE_TAB_ID = "tab-9"
        const val STREAMING_MSG_ID = "msg-9-39"

        val WORKSPACE_10_TABS: WorkspaceState = buildTenTabWorkspace()

        val PURE_TEXT_FLUSH_BATCHES: List<List<WsServerEvent.MessageDelta>> =
            List(200) { flushIdx ->
                List(4) { chunkIdx ->
                    WsServerEvent.MessageDelta(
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
                        WsServerEvent.MessageDelta(
                            tabId = ACTIVE_TAB_ID,
                            messageId = STREAMING_MSG_ID,
                            textDelta =
                                "${leading}Analyzing module step $stepIdx with incremental checks. ",
                            thinkingDelta = if (stepIdx % 3 == 0) "check_$stepIdx " else null,
                        ),
                        WsServerEvent.MessageDelta(
                            tabId = ACTIVE_TAB_ID,
                            messageId = STREAMING_MSG_ID,
                            textDelta = "Applying update batch $stepIdx to state reducer.\n",
                        ),
                    )
                val toolEvent =
                    if (stepIdx % 10 == 9) {
                        val toolNum = stepIdx / 10
                        WsServerEvent.ToolUpdate(
                            tabId = ACTIVE_TAB_ID,
                            messageId = STREAMING_MSG_ID,
                            toolCall =
                                ToolCallItem(
                                    id = "tc-$toolNum",
                                    name = "Bash",
                                    inputSummary = "gradle :app:testDebugUnitTest --tests '*Perf*'",
                                    status = ToolCallStatus.DONE,
                                    durationMs = 420L,
                                ),
                        )
                    } else {
                        null
                    }
                InterleavedStep(deltas = deltas, toolEvent = toolEvent)
            }

        val INCREMENTAL_TAB_DELTAS: List<WsServerEvent.MessageDelta> =
            List(100) { idx ->
                WsServerEvent.MessageDelta(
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
                    WsServerEvent.TabStatus(
                        tabId = targetTabId,
                        status = TabStatus.WORKING,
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
                        agent = AgentKind.Agy,
                        cwd = "/workspace/repo-$tabIdx",
                        systemPrompt = BENCH_SYSTEM_PROMPT,
                        status =
                            when {
                                isWorking -> TabStatus.WORKING
                                isFinishedTab -> TabStatus.DONE
                                else -> TabStatus.IDLE
                            },
                        statusDetail = if (isWorking) "Starting agy…" else null,
                        sessionRef = AgentSessionRef(kind = "agy", value = "sess-micro-$tabIdx"),
                        queuedMessages =
                            if (isFinishedTab) {
                                emptyList()
                            } else {
                                listOf(
                                    QueuedMessage(
                                        id = "q-$tabIdx-0",
                                        text = "Follow up after step verification in $tabId",
                                        createdAt = 1_700_000_000_000L,
                                    ),
                                )
                            },
                    )
                tabs.add(tab)
                val msgs =
                    List(40) { msgIdx ->
                        val isLast = msgIdx == 39
                        val role = if (msgIdx % 2 == 0) MessageRole.USER else MessageRole.ASSISTANT
                        val text =
                            when {
                                isActive && isLast -> ""
                                role == MessageRole.ASSISTANT -> longBody
                                else -> "Please run check #$msgIdx in tab $tabIdx"
                            }
                        ChatMessage(
                            id = "msg-$tabIdx-$msgIdx",
                            tabId = tabId,
                            role = role,
                            text = text,
                            segments =
                                if (role == MessageRole.ASSISTANT && text.isNotEmpty()) {
                                    listOf(
                                        MessageSegment(
                                            type = MessageSegmentType.TEXT,
                                            text = text,
                                        ),
                                    )
                                } else {
                                    emptyList()
                                },
                            status =
                                if (isActive && isLast) MessageStatus.STREAMING
                                else MessageStatus.COMPLETE,
                        )
                    }
                messagesByTab[tabId] = msgs
            }
            return WorkspaceState(
                tabs = tabs,
                selectedTabId = ACTIVE_TAB_ID,
                messagesByTab = messagesByTab,
                connectionState = ConnectionState.CONNECTED,
            )
        }

        private fun buildStreamingDisplaySnapshots(): List<ChatMessage> {
            val snapshots = mutableListOf<ChatMessage>()
            var pureText =
                ChatMessage(
                    id = "snap-pure",
                    tabId = ACTIVE_TAB_ID,
                    role = MessageRole.ASSISTANT,
                    text = "",
                    status = MessageStatus.STREAMING,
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
                        status = ToolCallStatus.DONE,
                    )
                }
            var interleaved =
                ChatMessage(
                    id = "snap-interleaved",
                    tabId = ACTIVE_TAB_ID,
                    role = MessageRole.ASSISTANT,
                    text = "Starting analysis across core-data modules.",
                    toolCalls = tools,
                    segments =
                        buildList {
                            add(
                                MessageSegment(
                                    type = MessageSegmentType.TEXT,
                                    text = "Starting analysis across core-data modules.",
                                ),
                            )
                            for (tc in tools) {
                                add(
                                    MessageSegment(
                                        type = MessageSegmentType.TOOL,
                                        toolCallId = tc.id,
                                    ),
                                )
                                add(
                                    MessageSegment(
                                        type = MessageSegmentType.TEXT,
                                        text = "Inspected result of ${tc.id} with clean diff.",
                                    ),
                                )
                            }
                        },
                    status = MessageStatus.STREAMING,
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
