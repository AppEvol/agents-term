package com.appevol.agentsterm.ui.chat

import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.DeniedAction
import com.appevol.agentsterm.data.HtmlArtifact
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageSegment
import com.appevol.agentsterm.data.MessageSegmentType
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.PermissionMode
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.data.TabStatus
import com.appevol.agentsterm.data.ToolCallItem
import com.appevol.agentsterm.data.ToolCallStatus
import com.appevol.agentsterm.data.UsageStats
import com.appevol.agentsterm.ui.markdown.ChatMarkdownCache
import com.appevol.agentsterm.ui.markdown.VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ChatFeedCacheTest {

    private val defaultTab =
        TabRecord(
            id = "tab_cache_test",
            title = "Claude · agents-term",
            agent = AgentKind.Claude,
            cwd = "/home/ned/projects/agents-term",
            permissionMode = PermissionMode.DEFAULT,
            status = TabStatus.WORKING,
        )

    @Test
    fun historicalMessagesAndFrozenStreamingBlocksKeepExactReferencesAcrossDeltas() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache =
            ChatMarkdownCache(
                scope = this,
                parseDispatcher = dispatcher,
                syncThresholdChars = 1_000_000,
                streamingSyncThresholdChars = 1_000_000,
            )

        val historical = buildHistoricalMessages(count = 40)
        assertEquals(40, historical.size)

        val streamingId = "m_stream"
        val throughput = mapOf("sonnet" to "48 tok/s")
        val deltas = buildStreamingDeltas()
        assertTrue("Expected at least 50 streaming deltas, got ${deltas.size}", deltas.size >= 50)

        var streamingText = deltas[0]
        var currentMessages =
            historical +
                ChatMessage(
                    id = streamingId,
                    tabId = defaultTab.id,
                    role = MessageRole.ASSISTANT,
                    text = streamingText,
                    thinking = "Planning the response carefully.",
                    status = MessageStatus.STREAMING,
                    model = "sonnet",
                )

        val initialFeed =
            buildChatFeedItems(
                tab = defaultTab,
                messages = currentMessages,
                tabArtifacts = emptyList(),
                throughput = throughput,
                markdownCache = cache,
            )
        cache.flushPending(currentMessages)

        val historicalPrefixSize = initialFeed.indexOfFirst { it.key == "$streamingId:header" }
        assertTrue("Expected historical items before streaming header", historicalPrefixSize > 80)
        val baselineHistorical = initialFeed.subList(0, historicalPrefixSize).toList()
        val baselineStreamHeader = initialFeed[historicalPrefixSize]
        val baselineStreamThinking = initialFeed[historicalPrefixSize + 1]
        assertTrue(baselineHistorical.any { it is ChatFeedItem.UserMessage })
        assertTrue(baselineHistorical.any { it is ChatFeedItem.MarkdownListItem })
        assertTrue(baselineHistorical.any { it is ChatFeedItem.MarkdownTableRow })
        assertTrue(baselineHistorical.any { it is ChatFeedItem.CodeBlockHeader })
        assertTrue(baselineHistorical.any { it is ChatFeedItem.CodeBlockChunk })
        assertTrue(baselineHistorical.any { it is ChatFeedItem.AssistantFooter })

        val evictionsAfterInitial = cache.flushPendingEvictionCount

        var frozenTableItems: List<ChatFeedItem>? = null
        var frozenCodeItems: List<ChatFeedItem>? = null
        var tableFrozenChecks = 0
        var codeFrozenChecks = 0

        for (deltaIndex in 1 until deltas.size) {
            streamingText += deltas[deltaIndex]
            currentMessages =
                historical +
                    ChatMessage(
                        id = streamingId,
                        tabId = defaultTab.id,
                        role = MessageRole.ASSISTANT,
                        text = streamingText,
                        thinking = "Planning the response carefully.",
                        status = MessageStatus.STREAMING,
                        model = "sonnet",
                    )

            val feed =
                buildChatFeedItems(
                    tab = defaultTab,
                    messages = currentMessages,
                    tabArtifacts = emptyList(),
                    throughput = throughput,
                    markdownCache = cache,
                )
            cache.flushPending(currentMessages)

            // Every single ChatFeedItem for all 40 historical messages must keep exact identity.
            assertEquals(
                "Historical prefix length changed at delta $deltaIndex",
                "$streamingId:header",
                feed[historicalPrefixSize].key,
            )
            for (i in baselineHistorical.indices) {
                assertSame(
                    "Historical item $i (${baselineHistorical[i].key}) re-allocated at delta $deltaIndex",
                    baselineHistorical[i],
                    feed[i],
                )
            }

            // Streaming header and unchanged thinking accordion also reuse exact references.
            assertSame(baselineStreamHeader, feed[historicalPrefixSize])
            assertSame(baselineStreamThinking, feed[historicalPrefixSize + 1])

            // Zero HashSet evictions on unchanged message ID list across streaming deltas.
            assertEquals(
                "flushPending should fast-skip unchanged ID list at delta $deltaIndex",
                evictionsAfterInitial,
                cache.flushPendingEvictionCount,
            )

            val streamItems = feed.subList(historicalPrefixSize, feed.size)

            // Once the paragraph following the table has started, the table MdBlock is frozen:
            // every table row ChatFeedItem must keep exact reference identity across all later
            // deltas.
            if (streamingText.contains("After the table we stream a large code block.")) {
                val currentTableItems =
                    streamItems.filterIsInstance<ChatFeedItem.MarkdownTableRow>()
                assertEquals(5, currentTableItems.size)
                val captured = frozenTableItems
                if (captured == null) {
                    frozenTableItems = currentTableItems
                } else {
                    tableFrozenChecks++
                    assertEquals(captured.size, currentTableItems.size)
                    for (i in captured.indices) {
                        assertSame(
                            "Frozen table row $i re-allocated at delta $deltaIndex",
                            captured[i],
                            currentTableItems[i],
                        )
                    }
                }
            }

            // Once the closing fence and following paragraph arrive, the 30-line code block is
            // frozen: its CodeBlockHeader and every CodeBlockChunk must keep exact references.
            if (streamingText.contains("After the first code block, we stream a second fence.")) {
                val firstCodeHeaderIdx = streamItems.indexOfFirst {
                    it is ChatFeedItem.CodeBlockHeader
                }
                assertTrue(firstCodeHeaderIdx >= 0)
                val firstCodePrefix =
                    streamItems[firstCodeHeaderIdx].key.substringBefore(":code:hdr")
                val currentCodeItems = streamItems.filter {
                    it.key.startsWith("$firstCodePrefix:code:")
                }
                assertTrue(
                    "Expected header + >=2 chunks for 30-line code block, got ${currentCodeItems.size}",
                    currentCodeItems.size >= 3,
                )
                val captured = frozenCodeItems
                if (captured == null) {
                    frozenCodeItems = currentCodeItems
                } else {
                    codeFrozenChecks++
                    assertEquals(captured.size, currentCodeItems.size)
                    for (i in captured.indices) {
                        assertSame(
                            "Frozen code block item $i re-allocated at delta $deltaIndex",
                            captured[i],
                            currentCodeItems[i],
                        )
                    }
                }
            }
        }

        assertTrue("Expected repeated frozen table reuse checks", tableFrozenChecks >= 20)
        assertTrue("Expected repeated frozen code block reuse checks", codeFrozenChecks >= 10)

        // Cached output must match a cold cache item-for-item.
        val coldCache =
            ChatMarkdownCache(
                scope = this,
                parseDispatcher = dispatcher,
                syncThresholdChars = 1_000_000,
                streamingSyncThresholdChars = 1_000_000,
            )
        val cachedFinalStreaming =
            buildChatFeedItems(
                tab = defaultTab,
                messages = currentMessages,
                tabArtifacts = emptyList(),
                throughput = throughput,
                markdownCache = cache,
            )
        val coldFinalStreaming =
            buildChatFeedItems(
                tab = defaultTab,
                messages = currentMessages,
                tabArtifacts = emptyList(),
                throughput = throughput,
                markdownCache = coldCache,
            )
        assertEquals(coldFinalStreaming, cachedFinalStreaming)

        // Finalizing the streaming message transitions cleanly to settled per-message caching.
        val finalizedMessages =
            historical +
                currentMessages
                    .last()
                    .copy(
                        status = MessageStatus.COMPLETE,
                        usage = UsageStats(inputTokens = 1200, outputTokens = 850),
                    )
        val idleTab = defaultTab.copy(status = TabStatus.IDLE)
        val finalizedFeed1 =
            buildChatFeedItems(
                tab = idleTab,
                messages = finalizedMessages,
                tabArtifacts = emptyList(),
                throughput = throughput,
                markdownCache = cache,
            )
        assertTrue(finalizedFeed1.last() is ChatFeedItem.AssistantFooter)
        val finalizedFeed2 =
            buildChatFeedItems(
                tab = idleTab,
                messages = finalizedMessages,
                tabArtifacts = emptyList(),
                throughput = throughput,
                markdownCache = cache,
            )
        assertEquals(finalizedFeed1.size, finalizedFeed2.size)
        for (i in finalizedFeed1.indices) {
            assertSame(
                "Settled item $i should be reused after finalization",
                finalizedFeed1[i],
                finalizedFeed2[i],
            )
        }
    }

    @Test
    fun streamingMultiSegmentInterleavedToolRunReusesEarlierBlocksAndHandlesShrink() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache =
            ChatMarkdownCache(
                scope = this,
                parseDispatcher = dispatcher,
                syncThresholdChars = 1_000_000,
            )

        val toolRunning =
            ToolCallItem(
                id = "tool_1",
                name = "Read",
                inputSummary = "ChatScreen.kt",
                status = ToolCallStatus.RUNNING,
            )
        val msg1 =
            ChatMessage(
                id = "m_multi",
                tabId = defaultTab.id,
                role = MessageRole.ASSISTANT,
                text = "Checking files first.",
                toolCalls = listOf(toolRunning),
                segments =
                    listOf(
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "Checking files first.",
                        ),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tool_1"),
                    ),
                status = MessageStatus.STREAMING,
            )

        val feed1 = buildChatFeedItems(defaultTab, listOf(msg1), emptyList(), emptyMap(), cache)
        val seg0Block1 = feed1.first { it is ChatFeedItem.MarkdownBlock }
        val toolItem1 = feed1.first { it is ChatFeedItem.ToolRun } as ChatFeedItem.ToolRun
        assertTrue(toolItem1.isLive)

        // Same message on next frame: both TextBlock(0) and running ToolRunBlock(1) keep identity.
        val feed1Repeat =
            buildChatFeedItems(defaultTab, listOf(msg1), emptyList(), emptyMap(), cache)
        assertSame(seg0Block1, feed1Repeat.first { it is ChatFeedItem.MarkdownBlock })
        assertSame(toolItem1, feed1Repeat.first { it is ChatFeedItem.ToolRun })

        // Tool completes and post-tool TextBlock(2) starts streaming.
        val toolDone = toolRunning.copy(status = ToolCallStatus.DONE, durationMs = 120L)
        val msg2 =
            msg1.copy(
                text = "Checking files first.\n\nFirst post-tool paragraph.\n\nSecond\n",
                toolCalls = listOf(toolDone),
                segments =
                    listOf(
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "Checking files first.",
                        ),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tool_1"),
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "First post-tool paragraph.\n\nSecond\n",
                        ),
                    ),
            )
        val feed2 = buildChatFeedItems(defaultTab, listOf(msg2), emptyList(), emptyMap(), cache)
        val toolItem2 = feed2.first { it is ChatFeedItem.ToolRun } as ChatFeedItem.ToolRun
        assertFalse(toolItem2.isLive)
        assertNotSame(toolItem1, toolItem2)
        assertSame(seg0Block1, feed2.first { it is ChatFeedItem.MarkdownBlock })

        // Next streaming delta on TextBlock(2) reuses TextBlock(0), ToolRunBlock(1), and the
        // frozen first paragraph of TextBlock(2).
        val msg3 =
            msg2.copy(
                text =
                    "Checking files first.\n\nFirst post-tool paragraph.\n\nSecond\ngrowing tail",
                segments =
                    listOf(
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "Checking files first.",
                        ),
                        MessageSegment(type = MessageSegmentType.TOOL, toolCallId = "tool_1"),
                        MessageSegment(
                            type = MessageSegmentType.TEXT,
                            text = "First post-tool paragraph.\n\nSecond\ngrowing tail",
                        ),
                    ),
            )
        val feed3 = buildChatFeedItems(defaultTab, listOf(msg3), emptyList(), emptyMap(), cache)
        val mdBlocks2 = feed2.filterIsInstance<ChatFeedItem.MarkdownBlock>()
        val mdBlocks3 = feed3.filterIsInstance<ChatFeedItem.MarkdownBlock>()
        assertEquals(3, mdBlocks2.size)
        assertEquals(3, mdBlocks3.size)
        assertSame(seg0Block1, mdBlocks3[0])
        assertSame(toolItem2, feed3.first { it is ChatFeedItem.ToolRun })
        assertSame(mdBlocks2[1], mdBlocks3[1])
        assertNotSame(mdBlocks2[2], mdBlocks3[2])

        // Shrinking the streaming message back to a single paragraph must trim cached slots
        // cleanly.
        val msgShrunk =
            msg3.copy(
                text = "Single short paragraph.",
                toolCalls = emptyList(),
                segments = emptyList(),
            )
        val feedShrunk =
            buildChatFeedItems(defaultTab, listOf(msgShrunk), emptyList(), emptyMap(), cache)
        assertEquals(2, feedShrunk.size)
        assertTrue(feedShrunk[0] is ChatFeedItem.AssistantHeader)
        assertTrue(feedShrunk[1] is ChatFeedItem.MarkdownBlock)
    }

    @Test
    fun invalidatesSignInAndBlockedPermissionsOnLatestStatusAndPermissionModeChanges() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = ChatMarkdownCache(scope = this, parseDispatcher = dispatcher)
        val idleTab =
            defaultTab.copy(status = TabStatus.IDLE, permissionMode = PermissionMode.DEFAULT)

        val normalHistorical =
            ChatMessage(
                id = "m_normal",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = "Ordinary reply.",
                status = MessageStatus.COMPLETE,
            )
        val signInMsg =
            ChatMessage(
                id = "m_sign_in",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = "",
                status = MessageStatus.ERROR,
                signInCommand = "claude login",
            )

        // 1. SignInRequired latest + idle -> canAct = true.
        val feedSignInIdle =
            buildChatFeedItems(
                idleTab,
                listOf(normalHistorical, signInMsg),
                emptyList(),
                emptyMap(),
                cache,
            )
        val normalBaseline = feedSignInIdle.filter { it.key.startsWith("m_normal:") }
        val signInCardIdle =
            feedSignInIdle.first { it is ChatFeedItem.SignInRequired }
                as ChatFeedItem.SignInRequired
        assertTrue(signInCardIdle.canAct)

        // tab.status changes to "working" -> SignInRequired invalidates (canAct = false),
        // while normalHistorical stays exact same reference.
        val workingTab = idleTab.copy(status = TabStatus.WORKING)
        val feedSignInWorking =
            buildChatFeedItems(
                workingTab,
                listOf(normalHistorical, signInMsg),
                emptyList(),
                emptyMap(),
                cache,
            )
        val signInCardWorking =
            feedSignInWorking.first { it is ChatFeedItem.SignInRequired }
                as ChatFeedItem.SignInRequired
        assertFalse(signInCardWorking.canAct)
        assertNotSame(signInCardIdle, signInCardWorking)
        val normalWhileWorking = feedSignInWorking.filter { it.key.startsWith("m_normal:") }
        for (i in normalBaseline.indices) {
            assertSame(normalBaseline[i], normalWhileWorking[i])
        }

        // Back to idle, then append a user message -> signInMsg is no longer latest -> canAct =
        // false.
        val followUpUser =
            ChatMessage(
                id = "u_follow",
                tabId = idleTab.id,
                role = MessageRole.USER,
                text = "Retry",
            )
        val feedAfterAppend =
            buildChatFeedItems(
                idleTab,
                listOf(normalHistorical, signInMsg, followUpUser),
                emptyList(),
                emptyMap(),
                cache,
            )
        val signInCardNotLatest =
            feedAfterAppend.first { it is ChatFeedItem.SignInRequired }
                as ChatFeedItem.SignInRequired
        assertFalse(signInCardNotLatest.canAct)

        // 2. BlockedPermissions with message.permissionMode == null depends on tab.permissionMode,
        // tab.status, and isLatestMessage.
        val deniedMsg =
            ChatMessage(
                id = "m_denied",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = "Blocked tool.",
                status = MessageStatus.COMPLETE,
                deniedActions = listOf(DeniedAction(action = "bash", displayName = "Bash")),
                permissionMode = null,
            )
        val feedDeniedDefault =
            buildChatFeedItems(
                idleTab,
                listOf(normalHistorical, deniedMsg),
                emptyList(),
                emptyMap(),
                cache,
            )
        val deniedDefault =
            feedDeniedDefault.first { it is ChatFeedItem.BlockedPermissions }
                as ChatFeedItem.BlockedPermissions
        assertFalse(deniedDefault.deniedUnderFullAccess)
        assertTrue(deniedDefault.canRetryWithFullAccess)

        // Change tab.permissionMode -> "full-access" -> invalidates BlockedPermissions only.
        val fullAccessTab = idleTab.copy(permissionMode = PermissionMode.FULL_ACCESS)
        val feedDeniedFullAccess =
            buildChatFeedItems(
                fullAccessTab,
                listOf(normalHistorical, deniedMsg),
                emptyList(),
                emptyMap(),
                cache,
            )
        val deniedFull =
            feedDeniedFullAccess.first { it is ChatFeedItem.BlockedPermissions }
                as ChatFeedItem.BlockedPermissions
        assertTrue(deniedFull.deniedUnderFullAccess)
        assertFalse(deniedFull.canRetryWithFullAccess)
        val normalAfterPermChange = feedDeniedFullAccess.filter { it.key.startsWith("m_normal:") }
        for (i in normalBaseline.indices) {
            assertSame(normalBaseline[i], normalAfterPermChange[i])
        }

        // Back to default mode + append newer message -> canRetryWithFullAccess becomes false.
        val feedDeniedNotLatest =
            buildChatFeedItems(
                idleTab,
                listOf(normalHistorical, deniedMsg, followUpUser),
                emptyList(),
                emptyMap(),
                cache,
            )
        val deniedNotLatest =
            feedDeniedNotLatest.first { it is ChatFeedItem.BlockedPermissions }
                as ChatFeedItem.BlockedPermissions
        assertFalse(deniedNotLatest.deniedUnderFullAccess)
        assertFalse(deniedNotLatest.canRetryWithFullAccess)
    }

    @Test
    fun invalidatesWhenThroughputChangesForMatchingModelOnly() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache = ChatMarkdownCache(scope = this, parseDispatcher = dispatcher)
        val idleTab = defaultTab.copy(status = TabStatus.IDLE)

        val sonnetMsg =
            ChatMessage(
                id = "m_sonnet",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = "Sonnet answer.",
                status = MessageStatus.COMPLETE,
                model = "sonnet",
                usage = UsageStats(inputTokens = 100, outputTokens = 50),
            )
        val opusMsg =
            ChatMessage(
                id = "m_opus",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = "Opus answer.",
                status = MessageStatus.COMPLETE,
                model = "opus",
                usage = UsageStats(inputTokens = 200, outputTokens = 80),
            )
        val messages = listOf(sonnetMsg, opusMsg)

        val feed1 =
            buildChatFeedItems(
                tab = idleTab,
                messages = messages,
                tabArtifacts = emptyList(),
                throughput = mapOf("sonnet" to "40 tok/s", "opus" to "25 tok/s"),
                markdownCache = cache,
            )
        val sonnetFooter1 =
            feed1.first { it.key == "m_sonnet:footer" } as ChatFeedItem.AssistantFooter
        val opusItems1 = feed1.filter { it.key.startsWith("m_opus:") }
        assertTrue(sonnetFooter1.usageSummary!!.contains("40 tok/s"))

        val feed2 =
            buildChatFeedItems(
                tab = idleTab,
                messages = messages,
                tabArtifacts = emptyList(),
                throughput = mapOf("sonnet" to "62 tok/s", "opus" to "25 tok/s"),
                markdownCache = cache,
            )
        val sonnetFooter2 =
            feed2.first { it.key == "m_sonnet:footer" } as ChatFeedItem.AssistantFooter
        val opusItems2 = feed2.filter { it.key.startsWith("m_opus:") }
        assertTrue(sonnetFooter2.usageSummary!!.contains("62 tok/s"))
        assertNotSame(sonnetFooter1, sonnetFooter2)
        assertEquals(opusItems1.size, opusItems2.size)
        for (i in opusItems1.indices) {
            assertSame(
                "Unchanged model message item $i should keep identity",
                opusItems1[i],
                opusItems2[i],
            )
        }
    }

    @Test
    fun settledMessageIgnoresUnrelatedCommitVersionWhileUnsettledRebuildsOnAsyncCommit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val cache =
            ChatMarkdownCache(
                scope = this,
                parseDispatcher = dispatcher,
                syncThresholdChars = 120,
                streamingSyncThresholdChars = 120,
            )
        val idleTab = defaultTab.copy(status = TabStatus.IDLE)

        // prepareFrame iterates newest -> oldest: m_small parses synchronously within the 120-char
        // budget while m_large overflows onto parseDispatcher.
        val largeText = (1..10).joinToString("\n\n") { "Deferred paragraph $it " + "z".repeat(40) }
        assertTrue(largeText.length > 400)
        val largeMsg =
            ChatMessage(
                id = "m_large",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = largeText,
                status = MessageStatus.COMPLETE,
            )
        val smallMsg =
            ChatMessage(
                id = "m_small",
                tabId = idleTab.id,
                role = MessageRole.ASSISTANT,
                text = "Small immediate paragraph.",
                status = MessageStatus.COMPLETE,
            )
        val messages = listOf(largeMsg, smallMsg)

        val feedBeforeCommit = buildChatFeedItems(idleTab, messages, emptyList(), emptyMap(), cache)
        cache.flushPending(messages)

        assertEquals(0L, cache.commitVersion)
        assertTrue(cache.isMessagePreparedComplete(smallMsg))
        assertFalse(cache.isMessagePreparedComplete(largeMsg))
        assertTrue(
            "Unsettled large message should have no MarkdownBlocks yet",
            feedBeforeCommit.none { it.key.startsWith("m_large:text:") },
        )
        val smallItemsBefore = feedBeforeCommit.filter { it.key.startsWith("m_small:") }
        assertTrue(smallItemsBefore.any { it is ChatFeedItem.MarkdownBlock })

        // Let the background parse finish and bump commitVersion.
        advanceUntilIdle()
        assertTrue("Expected commitVersion bump after async parse", cache.commitVersion > 0L)

        val feedAfterCommit = buildChatFeedItems(idleTab, messages, emptyList(), emptyMap(), cache)
        cache.flushPending(messages)

        assertTrue(cache.isMessagePreparedComplete(largeMsg))
        val largeBlocksAfter = feedAfterCommit.filter { it.key.startsWith("m_large:text:") }
        assertEquals(10, largeBlocksAfter.size)

        // Settled m_small must keep exact same ChatFeedItem references despite commitVersion bump.
        val smallItemsAfter = feedAfterCommit.filter { it.key.startsWith("m_small:") }
        assertEquals(smallItemsBefore.size, smallItemsAfter.size)
        for (i in smallItemsBefore.indices) {
            assertSame(
                "Settled message item $i should ignore unrelated commitVersion bump",
                smallItemsBefore[i],
                smallItemsAfter[i],
            )
        }
    }

    @Test
    fun evictsRemovedMessagesViaFlushPendingClearsOnCancelAllAndDeduplicatesTabArtifacts() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            val cache = ChatMarkdownCache(scope = this, parseDispatcher = dispatcher)
            val idleTab = defaultTab.copy(status = TabStatus.IDLE)

            val embeddedArtifact = HtmlArtifact(id = "art_1", tabId = idleTab.id, title = "Chart 1")
            val standaloneArtifact =
                HtmlArtifact(id = "art_2", tabId = idleTab.id, title = "Chart 2")

            val u1 =
                ChatMessage(
                    id = "u1",
                    tabId = idleTab.id,
                    role = MessageRole.USER,
                    text = "Show chart",
                )
            val a1 =
                ChatMessage(
                    id = "a1",
                    tabId = idleTab.id,
                    role = MessageRole.ASSISTANT,
                    text = "Here is the chart.",
                    status = MessageStatus.COMPLETE,
                    artifacts = listOf(embeddedArtifact),
                )
            val messages = listOf(u1, a1)
            val tabArtifacts = listOf(embeddedArtifact, standaloneArtifact)

            val feed1 = buildChatFeedItems(idleTab, messages, tabArtifacts, emptyMap(), cache)
            cache.flushPending(messages)
            val feed2 = buildChatFeedItems(idleTab, messages, tabArtifacts, emptyMap(), cache)
            cache.flushPending(messages)

            // Embedded artifact is deduplicated against tabArtifacts even on cache-hit frames.
            val artifactKeys = feed2.filterIsInstance<ChatFeedItem.ArtifactCard>().map { it.key }
            assertEquals(listOf("a1:artifact:art_1", "tab_artifact:art_2"), artifactKeys)
            assertSame(feed1[0], feed2[0])
            assertSame(feed1[1], feed2[1])
            assertTrue(cache.feedItemCache.containsMessage("u1"))
            assertTrue(cache.feedItemCache.containsMessage("a1"))

            // Evict a1 via flushPending(messages).
            cache.flushPending(listOf(u1))
            assertTrue(cache.feedItemCache.containsMessage("u1"))
            assertFalse(cache.feedItemCache.containsMessage("a1"))

            // Rebuilding with a1 back allocates fresh ChatFeedItems for a1 while reusing u1.
            val feedAfterEvict =
                buildChatFeedItems(idleTab, messages, tabArtifacts, emptyMap(), cache)
            assertSame(feed1[0], feedAfterEvict[0])
            assertNotSame(feed1[1], feedAfterEvict[1])

            // cancelAll clears the entire feed item cache.
            cache.cancelAll()
            assertEquals(0, cache.feedItemCache.cachedMessageCount)
            val feedAfterCancel =
                buildChatFeedItems(idleTab, messages, tabArtifacts, emptyMap(), cache)
            assertNotSame(feedAfterEvict[0], feedAfterCancel[0])
            assertNotSame(feedAfterEvict[1], feedAfterCancel[1])
        }

    private fun buildHistoricalMessages(count: Int): List<ChatMessage> =
        (0 until count).map { idx ->
            if (idx % 2 == 0) {
                ChatMessage(
                    id = "m_hist_${idx.toString().padStart(2, '0')}",
                    tabId = defaultTab.id,
                    role = MessageRole.USER,
                    text = "Historical prompt $idx",
                )
            } else {
                val body =
                    when ((idx / 2) % 4) {
                        0 -> "Prose reply $idx with `inline_code_$idx` and **bold** text."
                        1 ->
                            "Checklist $idx:\n\n- Alpha item $idx\n- Beta item $idx\n- Gamma item $idx"
                        2 ->
                            """
                            Summary table $idx:

                            | Metric | Value | Notes |
                            | :--- | ---: | :--- |
                            | p50 | ${idx}ms | ok |
                            | p95 | ${idx * 2}ms | ok |
                            """
                                .trimIndent()
                        else ->
                            buildString {
                                appendLine("Code sample $idx:")
                                appendLine()
                                appendLine("```kotlin")
                                for (line in 1..(VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES + 6)) {
                                    appendLine("val sample_${idx}_$line = $line")
                                }
                                appendLine("```")
                            }
                    }
                ChatMessage(
                    id = "m_hist_${idx.toString().padStart(2, '0')}",
                    tabId = defaultTab.id,
                    role = MessageRole.ASSISTANT,
                    text = body,
                    status = MessageStatus.COMPLETE,
                    model = "sonnet",
                    usage =
                        UsageStats(
                            inputTokens = 500L + idx * 10L,
                            outputTokens = 250L + idx * 5L,
                            durationMs = 1_200L,
                        ),
                )
            }
        }

    private fun buildStreamingDeltas(): List<String> = buildList {
        add("## Live Streaming Report\n\n")
        add("Opening paragraph explaining the root cause ")
        add("and how `ChatFeedItemCache` avoids redundant allocations.\n\n")
        add("- First bullet point\n")
        add("- Second bullet point\n")
        add("- Third bullet point\n\n")
        add("| Stage | Before | After |\n")
        add("| :--- | ---: | ---: |\n")
        add("| Feed build | 8.2ms | 0.4ms |\n")
        add("| Table rows | 3.1ms | 0.1ms |\n")
        add("| Code chunks | 4.5ms | 0.1ms |\n")
        add("| HashSet | 1.0ms | 0.0ms |\n\n")
        add("After the table we stream a large code block.\n\n")
        add("```kotlin\n")
        for (line in 1..(VIRTUALIZED_CODE_BLOCK_THRESHOLD_LINES + 6)) {
            add("val chunkedLine$line = \"payload_$line\"\n")
        }
        add("```\n\n")
        add("After the first code block, we stream a second fence.\n\n")
        add("```kotlin\n")
        for (line in 1..15) {
            add("val tailLine$line = $line * 2\n")
        }
        add("```\n\n")
        add("Final summary sentence.")
    }
}
