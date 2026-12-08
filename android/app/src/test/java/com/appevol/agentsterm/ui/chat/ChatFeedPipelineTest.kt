package com.appevol.agentsterm.ui.chat

import androidx.compose.ui.graphics.Color
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.data.ConnectionState
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.ModelThroughput
import com.appevol.agentsterm.data.OutgoingDeliveryState
import com.appevol.agentsterm.data.OutgoingTarget
import com.appevol.agentsterm.data.PendingOutgoingMessage
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.QueuedMessage
import com.appevol.agentsterm.data.ShellMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.data.WorkspaceState
import com.appevol.agentsterm.data.WorkspaceStore
import com.appevol.agentsterm.ui.markdown.InlineTextStyle
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.MdInline
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatFeedPipelineTest {

    private fun sampleTab(
        id: String = "tab_1",
        agent: AgentKind = AgentKind.Claude,
        status: TabStatus = TabStatus.IDLE,
        shellMode: ShellMode? = null,
    ): TabRecord =
        TabRecord(
            id = id,
            title = "Tab $id",
            agent = agent,
            cwd = "/work",
            permissionMode = PermissionMode.DEFAULT,
            status = status,
            shellMode = shellMode,
        )

    private fun assistantMessage(
        id: String,
        tabId: String = "tab_1",
        text: String,
        status: MessageStatus = MessageStatus.COMPLETE,
        model: String? = "sonnet",
    ): ChatMessage =
        ChatMessage(
            id = id,
            tabId = tabId,
            role = MessageRole.ASSISTANT,
            text = text,
            status = status,
            model = model,
            usage = UsageStats(inputTokens = 100L, outputTokens = 50L),
        )

    @Test
    fun unrelatedTabChromeChurnSkipsRebuildAndQueueOnlyPendingReusesExactItemsReference() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val tab = sampleTab(status = TabStatus.WORKING)
            val pipeline =
                ChatTabFeedPipeline(tabId = tab.id, scope = this, parseDispatcher = dispatcher)
            val messages = listOf(assistantMessage("m1", text = "Stable reply with `code`."))

            val snap1 =
                pipeline.update(
                    ChatFeedInput.fromTab(
                        tab = tab.copy(title = "Original", updatedAt = 1L, statusDetail = "Step 1"),
                        messages = messages,
                        useLiveStatusDetailFlow = true,
                    ),
                )
            assertEquals(1, pipeline.feedBuildCount)

            // Mutating title, updatedAt, queuedMessages, and ephemeral statusDetail (when live flow
            // is
            // wired) must not trigger a feed rebuild.
            val snap2 =
                pipeline.update(
                    ChatFeedInput.fromTab(
                        tab =
                            tab.copy(
                                title = "Renamed",
                                updatedAt = 999L,
                                statusDetail = "Step 99",
                                queuedMessages =
                                    listOf(QueuedMessage(id = "q1", text = "Follow-up")),
                            ),
                        messages = messages,
                        useLiveStatusDetailFlow = true,
                    ),
                )
            assertEquals(1, pipeline.feedBuildCount)
            assertSame(snap1, snap2)

            // Adding a QUEUE-targeted pending outgoing message updates snapshot.pendingOutgoing
            // while
            // reusing the exact same snapshot.items list reference without rebuilding feed items.
            val queuedPending =
                listOf(
                    PendingOutgoingMessage(
                        clientMutationId = "mut-q-1",
                        tabId = tab.id,
                        text = "Queued prompt",
                        target = OutgoingTarget.QUEUE,
                        deliveryState = OutgoingDeliveryState.SENDING,
                        createdAt = 1L,
                    ),
                )
            val snap3 =
                pipeline.update(
                    ChatFeedInput.fromTab(
                        tab = tab,
                        messages = messages,
                        pendingOutgoing = queuedPending,
                        useLiveStatusDetailFlow = true,
                    ),
                )
            assertEquals(1, pipeline.feedBuildCount)
            assertSame(snap1.items, snap3.items)
            assertEquals(queuedPending, snap3.pendingOutgoing)

            // Adding a MESSAGE-targeted pending item DOES rebuild and append the optimistic bubble.
            val messagePending =
                listOf(
                    PendingOutgoingMessage(
                        clientMutationId = "mut-m-1",
                        tabId = tab.id,
                        text = "Immediate prompt",
                        target = OutgoingTarget.MESSAGE,
                        deliveryState = OutgoingDeliveryState.SENDING,
                        createdAt = 2L,
                    ),
                )
            val snap4 =
                pipeline.update(
                    ChatFeedInput.fromTab(
                        tab = tab,
                        messages = messages,
                        pendingOutgoing = messagePending,
                        useLiveStatusDetailFlow = true,
                    ),
                )
            assertEquals(2, pipeline.feedBuildCount)
            assertTrue(snap4.items.any { it.key == "mut:mut-m-1:user" })
        }

    @Test
    fun backgroundTabAsyncCommitUpdatesItsOwnSnapshotWithoutOverwritingActiveFeed() = runTest {
        val ownerDispatcher = StandardTestDispatcher(testScheduler)
        val parseDispatcher = StandardTestDispatcher(testScheduler)
        val tabA = sampleTab(id = "tab_a")
        val tabB = sampleTab(id = "tab_b")
        val largeDocA =
            (1..12).joinToString("\n\n") { "TabA deferred paragraph $it " + "x".repeat(40) }
        val msgA = assistantMessage(id = "ma1", tabId = tabA.id, text = largeDocA)
        val msgB = assistantMessage(id = "mb1", tabId = tabB.id, text = "Short Tab B reply.")

        val wsStore =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tabA, tabB),
                    selectedTabId = tabA.id,
                    messagesByTab = mapOf(tabA.id to listOf(msgA), tabB.id to listOf(msgB)),
                ),
            )
        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = ownerDispatcher,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = 64,
            )
        try {
            feedStore.observeWorkspace(
                chromeState = wsStore.chromeState,
                tabStoreFor = wsStore::tabStore,
            )
            feedStore.syncNow()

            // Tab A queued its large message off-UI and has not finished parsing yet.
            assertEquals(tabA.id, feedStore.activeFeed.value.tabId)
            val pipelineA = feedStore.pipelineFor(tabA.id)
            assertFalse(pipelineA.isMessagePreparedComplete(msgA))
            assertTrue(
                feedStore.activeFeed.value.snapshot.items.none { it.key.startsWith("ma1:text:") },
            )

            // Switch active tab to Tab B BEFORE Tab A's background parse completes.
            wsStore.updateChrome { it.copy(selectedTabId = tabB.id) }
            feedStore.syncNow()
            assertEquals(tabB.id, feedStore.activeFeed.value.tabId)
            assertTrue(
                feedStore.activeFeed.value.snapshot.items.any {
                    it is ChatFeedItem.MarkdownBlock && (it.block as? MdBlock.Paragraph) != null
                },
            )

            // Drain background parses: Tab A finishes internally without clobbering active Tab B.
            advanceUntilIdle()
            assertEquals(
                "Background commit on Tab A must not overwrite activeFeed showing Tab B",
                tabB.id,
                feedStore.activeFeed.value.tabId,
            )
            assertTrue(
                "Tab A must mark msgA preparedComplete on background commit",
                pipelineA.isMessagePreparedComplete(msgA),
            )
            assertEquals(
                12,
                pipelineA.snapshot.value.items.count { it.key.startsWith("ma1:text:") },
            )

            // Returning to Tab A immediately surfaces the committed snapshot with zero rebuilds.
            val buildsBeforeReturn = pipelineA.feedBuildCount
            wsStore.updateChrome { it.copy(selectedTabId = tabA.id) }
            feedStore.syncNow()
            assertEquals(tabA.id, feedStore.activeFeed.value.tabId)
            assertEquals(
                12,
                feedStore.activeFeed.value.snapshot.items.count { it.key.startsWith("ma1:text:") },
            )
            assertEquals(
                "Returning to already-committed Tab A should reuse snapshot without rebuilding",
                buildsBeforeReturn,
                pipelineA.feedBuildCount,
            )
        } finally {
            feedStore.close()
        }
    }

    @Test
    fun concurrentTabStoreWriteBeforeCollectorSubscribesIsNotDropped() = runTest {
        val ownerDispatcher = StandardTestDispatcher(testScheduler)
        val tab = sampleTab(id = "tab_race")
        val msg1 = assistantMessage("m1", tabId = tab.id, text = "First message.")
        val msg2 = assistantMessage("m2", tabId = tab.id, text = "Second concurrent message.")
        val wsStore =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tab),
                    selectedTabId = tab.id,
                    messagesByTab = mapOf(tab.id to listOf(msg1)),
                ),
            )
        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = ownerDispatcher,
                parseDispatcher = ownerDispatcher,
            )
        try {
            feedStore.observeWorkspace(
                chromeState = wsStore.chromeState,
                tabStoreFor = wsStore::tabStore,
            )
            // syncNow() reads msg1 and schedules the TabStore collectors on ownerDispatcher
            // (not yet subscribed because runCurrent() has not run).
            feedStore.syncNow()
            assertEquals(listOf(msg1), feedStore.activeFeed.value.snapshot.messages)

            // Concurrent IO/WS write lands BEFORE the queued collector coroutine subscribes.
            wsStore.updateTabMessages(tab.id) { listOf(msg1, msg2) }

            // When the collector subscribes, it must NOT drop the initial replay containing msg2.
            runCurrent()
            assertEquals(listOf(msg1, msg2), feedStore.activeFeed.value.snapshot.messages)
            assertTrue(feedStore.activeFeed.value.snapshot.items.any { it.key.startsWith("m2:") })
        } finally {
            feedStore.close()
        }
    }

    @Test
    fun hostEndpointChangeClearsCachesEvenWhenEmptyTabsIsConflatedAndRebindsTabStore() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tabId = "shared_tab_id"
        val tabVmA = sampleTab(id = tabId)
        val wsStoreA =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    config = ConnectionConfig(host = "vm-a.ts.net", port = 7501, token = "tok"),
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tabVmA),
                    selectedTabId = tabId,
                    messagesByTab =
                        mapOf(
                            tabId to
                                listOf(assistantMessage("m_a", tabId = tabId, text = "VM A `tok`")),
                        ),
                ),
            )
        val wsStoreB =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    config = ConnectionConfig(host = "vm-b.ts.net", port = 7501, token = "tok2"),
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tabVmA.copy(title = "VM B Tab")),
                    selectedTabId = tabId,
                    messagesByTab =
                        mapOf(
                            tabId to
                                listOf(assistantMessage("m_b", tabId = tabId, text = "VM B reply")),
                        ),
                ),
            )
        var activeWs = wsStoreA
        val chrome = MutableStateFlow(wsStoreA.chromeState.value)
        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = dispatcher,
                parseDispatcher = dispatcher,
            )
        try {
            feedStore.observeWorkspace(
                chromeState = chrome,
                tabStoreFor = { activeWs.tabStore(it) },
            )
            runCurrent()

            val entryVmA = feedStore.existingEntryOrNull(tabId)
            assertNotNull(entryVmA)
            val inlineStyle = InlineTextStyle(codeColor = Color.Blue, linkColor = Color.Blue)
            entryVmA!!
                .renderCache
                .inlineTextCache
                .getOrBuild(
                    listOf(MdInline.Text("VM A "), MdInline.Code("tok")),
                    inlineStyle,
                )
            assertEquals(1, entryVmA.renderCache.inlineTextCache.entryCount)

            // Switch directly to VM B with the same tabId (conflating any intermediate empty tabs)
            // and a brand-new TabStore instance.
            activeWs = wsStoreB
            chrome.value = wsStoreB.chromeState.value
            runCurrent()

            val entryVmB = feedStore.existingEntryOrNull(tabId)
            assertNotNull(entryVmB)
            assertNotSame("Host change must evict previous host's entry", entryVmA, entryVmB)
            assertEquals(0, entryVmA.renderCache.inlineTextCache.entryCount)
            assertEquals("m_b", feedStore.activeFeed.value.snapshot.messages.single().id)

            // Subsequent update on the NEW TabStore emits cleanly; stale VM A TabStore is ignored.
            wsStoreA.updateTabMessages(tabId) {
                listOf(assistantMessage("m_stale", tabId = tabId, text = "Stale"))
            }
            runCurrent()
            assertEquals("m_b", feedStore.activeFeed.value.snapshot.messages.single().id)

            val msgB2 = assistantMessage("m_b2", tabId = tabId, text = "VM B second reply")
            wsStoreB.updateTabMessages(tabId) { it + msgB2 }
            runCurrent()
            assertEquals(2, feedStore.activeFeed.value.snapshot.messages.size)
            assertTrue(feedStore.activeFeed.value.snapshot.items.any { it.key.startsWith("m_b2:") })
        } finally {
            feedStore.close()
        }
    }

    @Test
    fun tabStoreReplacementOnSameHostRebindsCollectorsCleanly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val tab = sampleTab(id = "bench-tab-1")
        val firstWs =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tab),
                    selectedTabId = tab.id,
                    messagesByTab =
                        mapOf(
                            tab.id to
                                listOf(assistantMessage("m1", tabId = tab.id, text = "Initial")),
                        ),
                ),
            )
        val replacedWs =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(tab),
                    selectedTabId = tab.id,
                    messagesByTab =
                        mapOf(
                            tab.id to
                                listOf(assistantMessage("m2", tabId = tab.id, text = "Reloaded")),
                        ),
                ),
            )
        var currentWs = firstWs
        val chrome = MutableStateFlow(firstWs.chromeState.value)
        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = dispatcher,
                parseDispatcher = dispatcher,
            )
        try {
            feedStore.observeWorkspace(
                chromeState = chrome,
                tabStoreFor = { currentWs.tabStore(it) },
            )
            feedStore.syncNow()
            runCurrent()
            assertEquals("m1", feedStore.activeFeed.value.snapshot.messages.single().id)

            // Simulate replaceFromSnapshot creating a new TabStore reusing the same tabId.
            currentWs = replacedWs
            feedStore.syncNow()
            runCurrent()
            assertEquals("m2", feedStore.activeFeed.value.snapshot.messages.single().id)

            // Updates on replacedStore must flow through, while firstStore is detached.
            firstWs.updateTabMessages(tab.id) {
                listOf(assistantMessage("m_old", tabId = tab.id, text = "Old"))
            }
            runCurrent()
            assertEquals("m2", feedStore.activeFeed.value.snapshot.messages.single().id)

            replacedWs.updateTabMessages(tab.id) {
                it + assistantMessage("m3", tabId = tab.id, text = "Live delta")
            }
            runCurrent()
            assertEquals(2, feedStore.activeFeed.value.snapshot.messages.size)
        } finally {
            feedStore.close()
        }
    }

    @Test
    fun throughputExpiryTimerClearsBadgesWithoutLoopingUnderStaticClockAndCancelsOnPty() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val staticClockMs = 10_000L
        val chatTab = sampleTab(id = "tab_chat", agent = AgentKind.Claude)
        val ptyTab = sampleTab(id = "tab_pty", agent = AgentKind.Shell, shellMode = ShellMode.PTY)
        val msgSonnet =
            assistantMessage("m_s", tabId = chatTab.id, text = "Sonnet", model = "sonnet")
        val msgOpus = assistantMessage("m_o", tabId = chatTab.id, text = "Opus", model = "opus")
        val wsStore =
            WorkspaceStore.fromSnapshot(
                WorkspaceState(
                    connectionState = ConnectionState.CONNECTED,
                    tabs = listOf(chatTab, ptyTab),
                    selectedTabId = chatTab.id,
                    messagesByTab = mapOf(chatTab.id to listOf(msgSonnet, msgOpus)),
                    throughput =
                        listOf(
                            ModelThroughput(
                                agent = AgentKind.Claude,
                                model = "sonnet",
                                tokensPerSecond = 42.5,
                                expiresAt = 20_000L,
                            ),
                            ModelThroughput(
                                agent = AgentKind.Claude,
                                model = "opus",
                                tokensPerSecond = 21.0,
                                expiresAt = 30_000L,
                            ),
                        ),
                ),
            )
        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = dispatcher,
                parseDispatcher = dispatcher,
                clockMs = { staticClockMs },
            )
        try {
            feedStore.observeWorkspace(
                chromeState = wsStore.chromeState,
                tabStoreFor = wsStore::tabStore,
            )
            runCurrent()

            fun footerSummary(msgId: String): String? =
                (feedStore.activeFeed.value.snapshot.items.first { it.key == "$msgId:footer" }
                        as ChatFeedItem.AssistantFooter)
                    .usageSummary

            assertTrue(footerSummary("m_s")!!.contains("42.5 tokens/s"))
            assertTrue(footerSummary("m_o")!!.contains("21 tokens/s"))

            // First expiry (t = +10s) drops sonnet while keeping opus.
            advanceTimeBy(10_000L)
            runCurrent()
            assertFalse(footerSummary("m_s")!!.contains("tokens/s"))
            assertTrue(footerSummary("m_o")!!.contains("21 tokens/s"))

            // advanceUntilIdle() drains the second expiry (t = +20s) and terminates cleanly
            // despite clockMs still returning 10_000L!
            advanceUntilIdle()
            assertFalse(footerSummary("m_s")!!.contains("tokens/s"))
            assertFalse(footerSummary("m_o")!!.contains("tokens/s"))

            // Unrelated chrome update must not resurrect already-expired throughput badges.
            wsStore.updateChrome { it.copy(bannerMessage = "hello") }
            runCurrent()
            assertFalse(footerSummary("m_o")!!.contains("tokens/s"))

            // New future rate scheduled then cancelled cleanly on PTY switch.
            wsStore.updateChrome {
                it.copy(
                    throughput =
                        listOf(
                            ModelThroughput(
                                agent = AgentKind.Claude,
                                model = "sonnet",
                                tokensPerSecond = 55.0,
                                expiresAt = 50_000L,
                            ),
                        ),
                )
            }
            runCurrent()
            assertTrue(footerSummary("m_s")!!.contains("55 tokens/s"))

            wsStore.updateChrome { it.copy(selectedTabId = ptyTab.id) }
            runCurrent()
            assertNull(feedStore.activeFeed.value.tabId)
            advanceUntilIdle()
            assertNull(feedStore.activeFeed.value.tabId)
        } finally {
            feedStore.close()
        }
    }

    @Test
    fun closeCancelsInFlightParsesClearsCachesAndIgnoresLateUpdates() = runTest {
        val ownerDispatcher = StandardTestDispatcher(testScheduler)
        val parseDispatcher = StandardTestDispatcher(testScheduler)
        val tab = sampleTab(id = "tab_close")
        val largeDoc = (1..15).joinToString("\n\n") { "Paragraph $it " + "y".repeat(40) }
        val msg = assistantMessage("m_big", tabId = tab.id, text = largeDoc)

        val feedStore =
            ChatFeedStore(
                scope = this,
                ownerDispatcher = ownerDispatcher,
                parseDispatcher = parseDispatcher,
                syncThresholdChars = 32,
            )
        val state = feedStore.updateTab(ChatFeedInput.fromTab(tab, listOf(msg)))
        assertEquals(tab.id, state.tabId)
        assertEquals(1, feedStore.cachedTabCount)
        assertFalse(feedStore.pipelineFor(tab.id).isMessagePreparedComplete(msg))

        feedStore.close()
        advanceUntilIdle()

        assertEquals(0, feedStore.cachedTabCount)
        assertEquals(ActiveChatFeedState.Empty, feedStore.activeFeed.value)
        assertEquals(
            ActiveChatFeedState.Empty,
            feedStore.updateTab(ChatFeedInput.fromTab(tab, listOf(msg))),
        )
    }
}
