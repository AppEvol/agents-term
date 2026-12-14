package com.appevol.agentsterm.pbt

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.AssistantDisplayBlock
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ModelThroughput
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WorkspaceStore
import com.appevol.agentsterm.data.buildAssistantDisplayBlocks
import com.appevol.agentsterm.data.isPtyShell
import com.appevol.agentsterm.ui.chat.ActiveChatFeedState
import com.appevol.agentsterm.ui.chat.ChatFeedInput
import com.appevol.agentsterm.ui.chat.ChatFeedSnapshot
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.chat.ChatTabFeedPipeline
import com.appevol.agentsterm.ui.markdown.MarkdownParser
import com.appevol.agentsterm.ui.markdown.VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES
import com.appevol.agentsterm.ui.workspace.formatThroughputLabels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Metamorphic property-based tests for [ChatTabFeedPipeline], [ChatFeedItemCache],
 * [StreamingMessageFeed], `TabMarkdownParseStore`, and [ChatFeedStore].
 *
 * Drives seeded random sequences of streaming deltas, message edits/truncations, interleaved tool
 * segments, metadata flips, pending outgoing reconciliation, multi-tab LRU evictions, Chat ↔ PTY
 * transitions, and host switches, then asserts settled outputs match a fresh cold build with caches
 * bypassed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatFeedMetamorphicPbtTest {

    private sealed interface PipelineAction {
        data class AppendUserMessage(val replaceId: Boolean, val text: String) : PipelineAction

        data class EditUserAndTruncate(
            val targetIdx: Int,
            val newId: Boolean,
            val newText: String,
        ) : PipelineAction

        data class StartOrAppendStreamingAssistant(val deltaKind: Int, val model: String?) :
            PipelineAction

        data class MutateLastAssistantSegments(val mode: Int) : PipelineAction

        data class SetAssistantStatus(val status: MessageStatus) : PipelineAction

        data class MutateAssistantMeta(val msgIdx: Int, val fieldKind: Int) : PipelineAction

        data class MutateTabContext(val fieldKind: Int) : PipelineAction

        data class MutateThroughput(val model: String, val label: String?) : PipelineAction

        data class MutatePendingOutgoing(val mode: Int) : PipelineAction

        data class MutateTabArtifacts(val mode: Int) : PipelineAction

        data object ClearPipeline : PipelineAction
    }

    private sealed interface StoreAction {
        data class SelectTab(val tabIdx: Int) : StoreAction

        data class UpdateTabMessages(val tabIdx: Int, val deltaKind: Int) : StoreAction

        data class DeleteTab(val tabIdx: Int) : StoreAction

        data class ReviveOrCreateTab(val tabIdx: Int, val isPty: Boolean) : StoreAction

        data class SwitchHost(val hostIdx: Int) : StoreAction

        data class UpdateThroughput(val rate: Double?) : StoreAction

        data class AdvanceTime(val deltaMs: Long) : StoreAction
    }

    @Test
    fun chatTabFeedPipelineMatchesColdBuildAcrossRandomLifecycles() = runTest {
        val budgetPairs =
            listOf(
                0 to 0,
                64 to 32,
                1_000_000 to 1_000_000,
            )
        for ((syncBudget, streamBudget) in budgetPairs) {
            forAllSuspend(
                name = "ChatTabFeedPipeline($syncBudget,$streamBudget)",
                config = PropertyConfig(iterations = 24, baseSeed = 0xFEEDC0DE_10L + syncBudget),
                generate = { rng -> generatePipelineActions(rng, count = 45) },
                shrink = { actions, failing -> shrinkListSuspend(actions, isFailing = failing) },
            ) { actions ->
                runPipelineSequence(
                    scope = this,
                    actions = actions,
                    syncThresholdChars = syncBudget,
                    streamingSyncThresholdChars = streamBudget,
                )
            }
        }
    }

    @Test
    fun chatFeedStoreMatchesColdBuildAcrossTabSwitchesEvictionsPtyAndHostChanges() = runTest {
        forAllSuspend(
            name = "ChatFeedStoreMetamorphic",
            config = PropertyConfig(iterations = 28, baseSeed = 0xFEED_5704E_22L),
            generate = { rng -> generateStoreActions(rng, count = 50) },
            shrink = { actions, failing -> shrinkListSuspend(actions, isFailing = failing) },
        ) { actions ->
            runStoreSequence(scope = this, actions = actions)
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.runPipelineSequence(
        scope: CoroutineScope,
        actions: List<PipelineAction>,
        syncThresholdChars: Int,
        streamingSyncThresholdChars: Int,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val hotPipeline =
            ChatTabFeedPipeline(
                tabId = TAB_ID,
                scope = scope,
                parseDispatcher = dispatcher,
                syncThresholdChars = syncThresholdChars,
                streamingSyncThresholdChars = streamingSyncThresholdChars,
                ownerDispatcher = dispatcher,
            )
        val sim = PipelineSimState()

        try {
            for ((step, action) in actions.withIndex()) {
                val clearInvoked = sim.apply(action)
                if (clearInvoked) {
                    hotPipeline.clear()
                }
                val input = sim.toInput()
                hotPipeline.update(input)
                advanceUntilIdle()

                val hotSnapshot = hotPipeline.snapshot.value
                val coldSnapshot = coldBuildSnapshot(scope, dispatcher, input)
                assertEquals(
                    "Feed items diverged from cold build at step=$step action=$action",
                    coldSnapshot.items,
                    hotSnapshot.items,
                )
                assertSelectionLookupMatches(hotPipeline, input.messages, step)
            }
        } finally {
            hotPipeline.close()
        }
    }

    private fun coldBuildSnapshot(
        scope: CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        input: ChatFeedInput,
    ): ChatFeedSnapshot {
        val cold =
            ChatTabFeedPipeline(
                tabId = input.tabContext.tabId,
                scope = scope,
                parseDispatcher = dispatcher,
                syncThresholdChars = Int.MAX_VALUE,
                streamingSyncThresholdChars = Int.MAX_VALUE,
                ownerDispatcher = dispatcher,
            )
        return try {
            cold.update(input)
        } finally {
            cold.close()
        }
    }

    private fun assertSelectionLookupMatches(
        pipeline: ChatTabFeedPipeline,
        messages: List<ChatMessage>,
        step: Int,
    ) {
        val lookup = pipeline.selectionBlocksLookup
        for (msg in messages) {
            if (msg.role != MessageRole.ASSISTANT) continue
            val peekedDisplay = lookup.peekDisplayBlocks(msg)
            if (peekedDisplay != null) {
                assertEquals(
                    "peekDisplayBlocks stale at step=$step msg=${msg.id}",
                    buildAssistantDisplayBlocks(msg),
                    peekedDisplay,
                )
                peekedDisplay.forEachIndexed { blockIdx, block ->
                    if (block is AssistantDisplayBlock.TextBlock) {
                        val peekedMd = lookup.peekCommittedTextBlocks(msg, blockIdx, block.text)
                        if (peekedMd != null) {
                            assertEquals(
                                "peekCommittedTextBlocks stale at step=$step msg=${msg.id} block=$blockIdx",
                                MarkdownParser.parse(block.text),
                                peekedMd,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun kotlinx.coroutines.test.TestScope.runStoreSequence(
        scope: CoroutineScope,
        actions: List<StoreAction>,
    ) {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val baseTimeMs = 10_000L
        val nowMs: () -> Long = { baseTimeMs + testScheduler.currentTime }
        val feedStore =
            ChatFeedStore(
                scope = scope,
                ownerDispatcher = dispatcher,
                parseDispatcher = dispatcher,
                syncThresholdChars = 64,
                maxTabs = 3,
                streamingSyncThresholdChars = 32,
                clockMs = nowMs,
            )
        val sim = StoreSimState(nowMs = nowMs)
        var currentWs = sim.buildWorkspaceStore()
        val chromeFlow = kotlinx.coroutines.flow.MutableStateFlow(currentWs.chromeState.value)

        try {
            feedStore.observeWorkspace(
                chromeState = chromeFlow,
                tabStoreFor = { currentWs.tabStore(it) },
            )
            runCurrent()

            for ((step, action) in actions.withIndex()) {
                if (action is StoreAction.AdvanceTime) {
                    advanceTimeBy(action.deltaMs)
                } else {
                    currentWs = sim.apply(action, currentWs)
                    chromeFlow.value = currentWs.chromeState.value
                    feedStore.syncNow()
                }
                runCurrent()

                assertTrue(
                    "LRU cap exceeded at step=$step: ${feedStore.cachedTabCount}",
                    feedStore.cachedTabCount <= 3,
                )
                val activeTab = currentWs.chromeState.value.activeTab
                val actualFeed = feedStore.activeFeed.value
                if (activeTab == null || activeTab.isPtyShell) {
                    assertEquals(
                        "Expected empty feed for activeTab=$activeTab at step=$step",
                        ActiveChatFeedState.Empty,
                        actualFeed,
                    )
                } else {
                    assertEquals(activeTab.id, actualFeed.tabId)
                    val tabStore = currentWs.tabStore(activeTab.id)
                    val formattedThroughput =
                        formatThroughputLabels(
                                currentWs.chromeState.value.throughput,
                                activeTab.agent,
                                nowMs(),
                            )
                            .labels
                    val coldInput =
                        ChatFeedInput.fromTab(
                            tab = activeTab,
                            messages = tabStore?.messages?.value.orEmpty(),
                            pendingOutgoing = tabStore?.pendingOutgoing?.value.orEmpty(),
                            tabArtifacts = tabStore?.artifacts?.value.orEmpty(),
                            throughput = formattedThroughput,
                            useLiveStatusDetailFlow = true,
                        )
                    val cold = coldBuildSnapshot(scope, dispatcher, coldInput)
                    assertEquals(
                        "Store activeFeed diverged at step=$step action=$action",
                        cold.items,
                        actualFeed.snapshot.items,
                    )
                }
            }
        } finally {
            feedStore.close()
        }
    }

    private fun generatePipelineActions(rng: PbtRng, count: Int): List<PipelineAction> =
        List(count) {
            rng.weighted(
                listOf(
                    10 to
                        {
                            PipelineAction.AppendUserMessage(
                                rng.nextBoolean(),
                                rng.nextAsciiWord(3, 18),
                            )
                        },
                    6 to
                        {
                            PipelineAction.EditUserAndTruncate(
                                targetIdx = rng.nextInt(10),
                                newId = rng.nextBoolean(),
                                newText = "edited_${rng.nextAsciiWord(2, 12)}",
                            )
                        },
                    25 to
                        {
                            PipelineAction.StartOrAppendStreamingAssistant(
                                deltaKind = rng.nextInt(8),
                                model = listOf("sonnet", "opus", null).let { rng.pick(it) },
                            )
                        },
                    12 to { PipelineAction.MutateLastAssistantSegments(rng.nextInt(5)) },
                    10 to
                        {
                            PipelineAction.SetAssistantStatus(
                                rng.pick(
                                    listOf(
                                        MessageStatus.STREAMING,
                                        MessageStatus.COMPLETE,
                                        MessageStatus.INTERRUPTED,
                                        MessageStatus.ERROR,
                                    ),
                                ),
                            )
                        },
                    12 to
                        {
                            PipelineAction.MutateAssistantMeta(
                                msgIdx = rng.nextInt(10),
                                fieldKind = rng.nextInt(8),
                            )
                        },
                    8 to { PipelineAction.MutateTabContext(rng.nextInt(5)) },
                    6 to
                        {
                            PipelineAction.MutateThroughput(
                                model = rng.pick(listOf("sonnet", "opus")),
                                label = rng.pick(listOf("42 tok/s", "85 tok/s", null)),
                            )
                        },
                    10 to { PipelineAction.MutatePendingOutgoing(rng.nextInt(5)) },
                    6 to { PipelineAction.MutateTabArtifacts(rng.nextInt(3)) },
                    2 to { PipelineAction.ClearPipeline },
                ),
            )
        }

    private fun generateStoreActions(rng: PbtRng, count: Int): List<StoreAction> =
        List(count) {
            rng.weighted(
                listOf(
                    25 to { StoreAction.SelectTab(rng.nextInt(6)) },
                    30 to { StoreAction.UpdateTabMessages(rng.nextInt(6), rng.nextInt(5)) },
                    10 to { StoreAction.DeleteTab(rng.nextInt(6)) },
                    15 to { StoreAction.ReviveOrCreateTab(rng.nextInt(6), rng.chance(1, 3)) },
                    10 to { StoreAction.SwitchHost(rng.nextInt(3)) },
                    5 to
                        {
                            StoreAction.UpdateThroughput(
                                if (rng.nextBoolean()) rng.nextInt(10, 90).toDouble() else null,
                            )
                        },
                    5 to { StoreAction.AdvanceTime(rng.pick(listOf(5_000L, 25_000L))) },
                ),
            )
        }

    private class PipelineSimState {
        private var nextMsgSeq = 1
        private var nextArtifactSeq = 1
        private var nextMutSeq = 1

        private var tab =
            TabRecord(
                id = TAB_ID,
                title = "Metamorphic Tab",
                agent = AgentKind.Claude,
                cwd = "/workspace",
                permissionMode = PermissionMode.DEFAULT,
                status = TabStatus.WORKING,
                statusDetail = "Thinking...",
            )
        private val messages = ArrayList<ChatMessage>()
        private val pendingOutgoing = ArrayList<PendingOutgoingMessage>()
        private val tabArtifacts = ArrayList<HtmlArtifact>()
        private val throughput = LinkedHashMap<String, String>()

        fun apply(action: PipelineAction): Boolean =
            when (action) {
                is PipelineAction.AppendUserMessage -> appendUserMessage(action)
                is PipelineAction.EditUserAndTruncate -> editUserAndTruncate(action)
                is PipelineAction.StartOrAppendStreamingAssistant ->
                    appendStreamingAssistant(action)
                is PipelineAction.MutateLastAssistantSegments -> mutateLastAssistantSegments(action)
                is PipelineAction.SetAssistantStatus -> setLastAssistantStatus(action)
                is PipelineAction.MutateAssistantMeta -> mutateAssistantMeta(action)
                is PipelineAction.MutateTabContext -> mutateTabContext(action)
                is PipelineAction.MutateThroughput -> mutateThroughput(action)
                is PipelineAction.MutatePendingOutgoing -> mutatePendingOutgoing(action)
                is PipelineAction.MutateTabArtifacts -> mutateTabArtifacts(action)
                PipelineAction.ClearPipeline -> true
            }

        private fun appendUserMessage(action: PipelineAction.AppendUserMessage): Boolean {
            val id = "u_${nextMsgSeq++}"
            val mutId = if (action.replaceId) "mut_${nextMutSeq++}" else null
            messages.add(
                ChatMessage(
                    id = id,
                    tabId = TAB_ID,
                    role = MessageRole.USER,
                    text = action.text,
                    clientMutationId = mutId,
                ),
            )
            return false
        }

        private fun editUserAndTruncate(action: PipelineAction.EditUserAndTruncate): Boolean {
            val userIndices = messages.indices.filter { messages[it].role == MessageRole.USER }
            if (userIndices.isEmpty()) return false
            val idx = userIndices[action.targetIdx % userIndices.size]
            val old = messages[idx]
            val edited =
                old.copy(
                    id = if (action.newId) "u_${nextMsgSeq++}" else old.id,
                    text = action.newText,
                )
            messages.subList(idx, messages.size).clear()
            messages.add(edited)
            return false
        }

        private fun appendStreamingAssistant(
            action: PipelineAction.StartOrAppendStreamingAssistant,
        ): Boolean {
            val delta = sampleMarkdownChunk(action.deltaKind, nextMsgSeq)
            val last = messages.lastOrNull()
            if (last == null || last.role != MessageRole.ASSISTANT) {
                messages.add(
                    ChatMessage(
                        id = "a_${nextMsgSeq++}",
                        tabId = TAB_ID,
                        role = MessageRole.ASSISTANT,
                        text = delta,
                        status = MessageStatus.STREAMING,
                        model = action.model,
                    ),
                )
                return false
            }
            messages[messages.lastIndex] =
                last.copy(
                    text = last.text + delta,
                    segments = appendTextSegment(last.segments, delta),
                    status = MessageStatus.STREAMING,
                )
            return false
        }

        private fun appendTextSegment(
            existing: List<MessageSegment>,
            delta: String,
        ): List<MessageSegment> {
            if (existing.isEmpty()) return emptyList()
            val segs = existing.toMutableList()
            val lastSeg = segs.last()
            if (lastSeg.type == MessageSegmentType.TEXT) {
                segs[segs.lastIndex] = lastSeg.copy(text = (lastSeg.text ?: "") + delta)
            } else {
                segs.add(MessageSegment(type = MessageSegmentType.TEXT, text = delta))
            }
            return segs
        }

        private fun mutateLastAssistantSegments(
            action: PipelineAction.MutateLastAssistantSegments,
        ): Boolean {
            val idx = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (idx >= 0) messages[idx] = mutateSegments(messages[idx], action.mode)
            return false
        }

        private fun setLastAssistantStatus(action: PipelineAction.SetAssistantStatus): Boolean {
            val idx = messages.indexOfLast { it.role == MessageRole.ASSISTANT }
            if (idx >= 0) messages[idx] = messages[idx].copy(status = action.status)
            return false
        }

        private fun mutateAssistantMeta(action: PipelineAction.MutateAssistantMeta): Boolean {
            val assistantIndices =
                messages.indices.filter { messages[it].role == MessageRole.ASSISTANT }
            if (assistantIndices.isEmpty()) return false
            val idx = assistantIndices[action.msgIdx % assistantIndices.size]
            messages[idx] = mutateAssistantFields(messages[idx], action.fieldKind)
            return false
        }

        private fun mutateTabContext(action: PipelineAction.MutateTabContext): Boolean {
            tab =
                when (action.fieldKind) {
                    0 ->
                        tab.copy(
                            status =
                                if (tab.status == TabStatus.IDLE) TabStatus.WORKING
                                else TabStatus.IDLE,
                        )
                    1 ->
                        tab.copy(
                            permissionMode =
                                if (tab.permissionMode == PermissionMode.DEFAULT) {
                                    PermissionMode.FULL_ACCESS
                                } else {
                                    PermissionMode.DEFAULT
                                },
                        )
                    2 ->
                        tab.copy(
                            agent =
                                if (tab.agent == AgentKind.Claude) AgentKind.Codex
                                else AgentKind.Claude,
                        )
                    3 ->
                        tab.copy(
                            statusDetail = if (tab.statusDetail == null) "Running tool" else null,
                        )
                    else -> tab.copy(title = "Renamed ${nextMsgSeq++}")
                }
            return false
        }

        private fun mutateThroughput(action: PipelineAction.MutateThroughput): Boolean {
            if (action.label == null) throughput.remove(action.model)
            else throughput[action.model] = action.label
            return false
        }

        private fun mutatePendingOutgoing(action: PipelineAction.MutatePendingOutgoing): Boolean {
            when (action.mode) {
                0 -> addPendingOutgoing(OutgoingTarget.MESSAGE, "Pending")
                1 -> addPendingOutgoing(OutgoingTarget.QUEUE, "Queued")
                2 -> reconcileFirstPendingMessage()
                3 -> failFirstPendingOutgoing()
                else -> pendingOutgoing.clear()
            }
            return false
        }

        private fun addPendingOutgoing(target: OutgoingTarget, prefix: String) {
            val mutId = "mut_${nextMutSeq++}"
            pendingOutgoing.add(
                PendingOutgoingMessage(
                    clientMutationId = mutId,
                    tabId = TAB_ID,
                    text = "$prefix $mutId",
                    target = target,
                    deliveryState = OutgoingDeliveryState.SENDING,
                    createdAt = nextMutSeq.toLong(),
                ),
            )
        }

        private fun reconcileFirstPendingMessage() {
            val firstMsg = pendingOutgoing.firstOrNull { it.target == OutgoingTarget.MESSAGE }
            if (firstMsg != null) {
                messages.add(
                    ChatMessage(
                        id = "u_${nextMsgSeq++}",
                        tabId = TAB_ID,
                        role = MessageRole.USER,
                        text = firstMsg.text,
                        clientMutationId = firstMsg.clientMutationId,
                    ),
                )
            }
        }

        private fun failFirstPendingOutgoing() {
            if (pendingOutgoing.isEmpty()) return
            pendingOutgoing[0] =
                pendingOutgoing[0].copy(
                    deliveryState = OutgoingDeliveryState.FAILED,
                    errorMessage = "Timed out",
                    isRetryable = true,
                )
        }

        private fun mutateTabArtifacts(action: PipelineAction.MutateTabArtifacts): Boolean {
            when (action.mode) {
                0 -> {
                    val id = "tab_art_${nextArtifactSeq++}"
                    tabArtifacts.add(HtmlArtifact(id = id, tabId = TAB_ID, title = "Report $id"))
                }
                1 -> if (tabArtifacts.isNotEmpty()) tabArtifacts.removeAt(0)
                else -> tabArtifacts.clear()
            }
            return false
        }

        fun toInput(): ChatFeedInput =
            ChatFeedInput.fromTab(
                tab = tab,
                messages = messages.toList(),
                pendingOutgoing = pendingOutgoing.toList(),
                tabArtifacts = tabArtifacts.toList(),
                throughput = throughput.toMap(),
            )

        private fun mutateSegments(msg: ChatMessage, mode: Int): ChatMessage {
            val t1 =
                ToolCallItem(
                    id = "tc_1",
                    name = "Read",
                    inputSummary = "Foo.kt",
                    status = ToolCallStatus.RUNNING,
                )
            val t1Done = t1.copy(status = ToolCallStatus.DONE, durationMs = 45L)
            val t2 =
                ToolCallItem(
                    id = "tc_2",
                    name = "Bash",
                    inputSummary = "ls",
                    status = ToolCallStatus.RUNNING,
                )
            return when (mode) {
                0 ->
                    msg.copy(
                        toolCalls = listOf(t1),
                        segments =
                            listOf(
                                MessageSegment(MessageSegmentType.TEXT, text = "Lead text.\n\n"),
                                MessageSegment(MessageSegmentType.TOOL, toolCallId = "tc_1"),
                            ),
                    )
                1 ->
                    msg.copy(
                        toolCalls = listOf(t1Done, t2),
                        segments =
                            listOf(
                                MessageSegment(MessageSegmentType.TOOL, toolCallId = "tc_1"),
                                MessageSegment(MessageSegmentType.TOOL, toolCallId = "tc_2"),
                                MessageSegment(
                                    MessageSegmentType.TEXT,
                                    text = "After tool\n\nSecond block.",
                                ),
                            ),
                    )
                2 ->
                    // Swap slot 0 from TOOL to TEXT and back, exercising StreamingMessageFeed slot
                    // reuse/clearing.
                    msg.copy(
                        toolCalls = listOf(t1Done),
                        segments =
                            listOf(
                                MessageSegment(
                                    MessageSegmentType.TEXT,
                                    text = "Swapped slot zero.",
                                ),
                                MessageSegment(MessageSegmentType.TOOL, toolCallId = "tc_1"),
                            ),
                    )
                3 -> msg.copy(toolCalls = emptyList(), segments = emptyList(), text = "Shrunk.")
                else ->
                    msg.copy(
                        toolCalls = listOf(t1Done),
                        segments =
                            listOf(
                                MessageSegment(
                                    MessageSegmentType.TEXT,
                                    text = msg.text.ifBlank { "Segment text" },
                                ),
                                MessageSegment(MessageSegmentType.TOOL, toolCallId = "tc_1"),
                            ),
                    )
            }
        }

        private fun mutateAssistantFields(msg: ChatMessage, fieldKind: Int): ChatMessage =
            when (fieldKind) {
                0 -> msg.copy(pinned = !msg.pinned)
                1 ->
                    msg.copy(
                        thinking =
                            if (msg.thinking == null) "Checking constraints ${nextMsgSeq++}"
                            else null,
                    )
                2 ->
                    msg.copy(
                        artifacts =
                            if (msg.artifacts.isEmpty()) {
                                listOf(
                                    HtmlArtifact(
                                        id = "msg_art_${nextArtifactSeq++}",
                                        tabId = TAB_ID,
                                        title = "Inline Chart",
                                    ),
                                )
                            } else {
                                emptyList()
                            },
                    )
                3 ->
                    msg.copy(
                        deniedActions =
                            if (msg.deniedActions.isEmpty()) {
                                listOf(DeniedAction("bash", "Bash"))
                            } else {
                                emptyList()
                            },
                    )
                4 ->
                    msg.copy(
                        signInCommand = if (msg.signInCommand == null) "claude login" else null,
                    )
                5 ->
                    msg.copy(
                        permissionMode =
                            if (msg.permissionMode == null) PermissionMode.FULL_ACCESS else null,
                    )
                6 ->
                    msg.copy(
                        usage =
                            if (msg.usage == null) {
                                UsageStats(
                                    inputTokens = 120L,
                                    outputTokens = 80L,
                                    durationMs = 900L,
                                )
                            } else {
                                null
                            },
                    )
                else ->
                    msg.copy(
                        error = if (msg.error == null) "Process exited" else null,
                        exitCode = if (msg.exitCode == null) 1 else null,
                    )
            }
    }

    private class StoreSimState(private val nowMs: () -> Long) {
        private val hostPorts =
            listOf("vm-a.ts.net" to 7501, "vm-b.ts.net" to 7502, "vm-c.ts.net" to 7501)
        private var hostIdx = 0
        private var nextMsgId = 1

        private fun tabIdFor(idx: Int): String = "store_tab_$idx"

        fun buildWorkspaceStore(): WorkspaceStore {
            val (host, port) = hostPorts[hostIdx]
            val t0 =
                TabRecord(
                    id = tabIdFor(0),
                    title = "Agent 0",
                    agent = AgentKind.Claude,
                    cwd = "/work/0",
                    status = TabStatus.IDLE,
                )
            val t1 =
                TabRecord(
                    id = tabIdFor(1),
                    title = "PTY 1",
                    agent = AgentKind.Shell,
                    cwd = "/work/1",
                    status = TabStatus.WORKING,
                    shellMode = ShellMode.PTY,
                )
            val t2 =
                TabRecord(
                    id = tabIdFor(2),
                    title = "Agent 2",
                    agent = AgentKind.Codex,
                    cwd = "/work/2",
                    status = TabStatus.WORKING,
                )
            return WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    config = ConnectionConfig(host = host, port = port, token = "tok"),
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(t0, t1, t2),
                    selectedTabId = t0.id,
                    messagesByTab =
                        mapOf(
                            t0.id to listOf(sampleAssistant(t0.id, "Initial reply 0")),
                            t2.id to listOf(sampleAssistant(t2.id, "Initial reply 2")),
                        ),
                ),
            )
        }

        fun apply(action: StoreAction, ws: WorkspaceStore): WorkspaceStore =
            when (action) {
                is StoreAction.SelectTab -> selectTab(ws, action.tabIdx)
                is StoreAction.UpdateTabMessages -> updateTabMessages(ws, action)
                is StoreAction.DeleteTab -> deleteTab(ws, action.tabIdx)
                is StoreAction.ReviveOrCreateTab -> reviveOrCreateTab(ws, action)
                is StoreAction.SwitchHost -> {
                    hostIdx = action.hostIdx % hostPorts.size
                    buildWorkspaceStore()
                }
                is StoreAction.UpdateThroughput -> updateThroughput(ws, action.rate)
                is StoreAction.AdvanceTime -> ws
            }

        private fun selectTab(ws: WorkspaceStore, tabIdx: Int): WorkspaceStore {
            val targetId = tabIdFor(tabIdx)
            if (ws.chromeState.value.tabs.any { it.id == targetId }) {
                ws.updateChrome { it.copy(selectedTabId = targetId) }
            }
            return ws
        }

        private fun updateTabMessages(
            ws: WorkspaceStore,
            action: StoreAction.UpdateTabMessages,
        ): WorkspaceStore {
            val targetId = tabIdFor(action.tabIdx)
            if (ws.chromeState.value.tabs.any { it.id == targetId }) {
                val delta = sampleMarkdownChunk(action.deltaKind, nextMsgId++)
                ws.updateTabMessages(targetId) { prev ->
                    if (prev.isNotEmpty() && action.deltaKind % 2 == 0) {
                        val last = prev.last()
                        prev.dropLast(1) + last.copy(text = last.text + delta)
                    } else {
                        prev + sampleAssistant(targetId, delta)
                    }
                }
            }
            return ws
        }

        private fun deleteTab(ws: WorkspaceStore, tabIdx: Int): WorkspaceStore {
            val targetId = tabIdFor(tabIdx)
            ws.updateChrome { state ->
                val remaining = state.tabs.filterNot { it.id == targetId }
                val nextSel =
                    if (state.selectedTabId == targetId) remaining.firstOrNull()?.id
                    else state.selectedTabId
                state.copy(tabs = remaining, selectedTabId = nextSel)
            }
            return ws
        }

        private fun reviveOrCreateTab(
            ws: WorkspaceStore,
            action: StoreAction.ReviveOrCreateTab,
        ): WorkspaceStore {
            val targetId = tabIdFor(action.tabIdx)
            if (ws.chromeState.value.tabs.any { it.id == targetId }) return ws
            val tab =
                TabRecord(
                    id = targetId,
                    title = "Tab ${action.tabIdx}",
                    agent = if (action.isPty) AgentKind.Shell else AgentKind.Claude,
                    cwd = "/work/${action.tabIdx}",
                    status = TabStatus.IDLE,
                    shellMode = if (action.isPty) ShellMode.PTY else null,
                )
            ws.updateChrome { state ->
                state.copy(tabs = state.tabs + tab, selectedTabId = targetId)
            }
            if (!action.isPty) {
                ws.updateTabMessages(targetId) {
                    listOf(sampleAssistant(targetId, "Revived $targetId"))
                }
            }
            return ws
        }

        private fun updateThroughput(ws: WorkspaceStore, rate: Double?): WorkspaceStore {
            ws.updateChrome { state ->
                val rates =
                    if (rate == null) {
                        emptyList()
                    } else {
                        listOf(
                            ModelThroughput(
                                agent = AgentKind.Claude,
                                model = "sonnet",
                                tokensPerSecond = rate,
                                expiresAt = nowMs() + 20_000L,
                            ),
                        )
                    }
                state.copy(throughput = rates)
            }
            return ws
        }

        private fun sampleAssistant(tabId: String, text: String): ChatMessage =
            ChatMessage(
                id = "sm_${nextMsgId++}",
                tabId = tabId,
                role = MessageRole.ASSISTANT,
                text = text,
                status = MessageStatus.COMPLETE,
                model = "sonnet",
            )
    }

    private companion object {
        const val TAB_ID = "tab_metamorphic"

        fun sampleMarkdownChunk(kind: Int, seq: Int): String =
            when (kind % 8) {
                0 -> "\n\nParagraph $seq with `inline_code_$seq` and **bold**.\n\n"
                1 -> "\n\n- Item A.$seq\n- Item B.$seq\n\n"
                2 -> "\n\n| Col1 | Col2 |\n| :--- | ---: |\n| r$seq | `${seq * 10}ms` |\n\n"
                3 ->
                    buildString {
                        appendLine("\n\n```kotlin")
                        for (i in 1..(VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES + 4)) {
                            appendLine("val line_${seq}_$i = $i")
                        }
                        appendLine("```\n")
                    }
                4 -> "\n\n\\[ \\frac{a_$seq}{b_$seq} + \\sqrt{x} \\]\n\n"
                5 -> "delta_$seq "
                6 -> "\n\n## Heading $seq\n\nSee [file.kt](file:///workspace/file.kt)\n\n"
                else -> "\n\n> Quote $seq\n\n"
            }
    }
}
