package com.appevol.agentsterm.ui.markdown

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import com.appevol.agentsterm.data.MessageStatus
import com.appevol.agentsterm.data.TabRecord
import com.appevol.agentsterm.ui.chat.ChatFeedInput
import com.appevol.agentsterm.ui.chat.ChatFeedStore
import com.appevol.agentsterm.ui.chat.ChatTabFeedPipeline
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingMarkdownParserTest {

    private fun loadSample(name: String): String {
        val stream =
            requireNotNull(
                javaClass.classLoader?.getResourceAsStream("markdown-samples/$name.md"),
            ) {
                "Missing sample resource: $name"
            }
        return stream.bufferedReader().use { it.readText() }
    }

    private fun assertStreamingMatchesFullParse(markdown: String, chunkSizes: List<Int>) {
        for (chunkSize in chunkSizes) {
            val state = StreamingMarkdownState()
            var offset = 0
            while (offset < markdown.length) {
                offset = (offset + chunkSize).coerceAtMost(markdown.length)
                val prefix = markdown.substring(0, offset)
                val streamed = state.update(prefix, isStreaming = true)
                val full = MarkdownParser.parse(prefix)
                assertEquals(
                    "Mismatch at offset=$offset (chunkSize=$chunkSize)",
                    full,
                    streamed,
                )
            }
            assertEquals(
                "Mismatch on finalization (chunkSize=$chunkSize)",
                MarkdownParser.parse(markdown),
                state.update(markdown, isStreaming = false),
            )
        }
    }

    @Test
    fun matchesFullParseAcrossAllGoldenSamplesWhenStreamedIncrementally() {
        val samples =
            listOf(
                "headings",
                "inline_styles",
                "inline_code",
                "lists",
                "code_blocks",
                "quotes_and_rules",
                "tables",
                "chat_reply",
            )
        for (sample in samples) {
            assertStreamingMatchesFullParse(loadSample(sample), chunkSizes = listOf(1, 7, 29))
        }
    }

    @Test
    fun matchesFullParseOnTrickyLooseListsFencesAndQuotes() {
        val tricky =
            """
            Intro paragraph with `code`.

            - item 1

              continuation paragraph inside item 1

              ```kotlin
              val insideList = 1

              val stillInsideFence = 2
              ```

            - item 2

            1. ordered one

            2. ordered two

            > quote line 1
            >
            > quote line 2

            > second independent quote

            • dot bullet one

            • dot bullet two

            Setext heading
            ---

            | Col A | Col B |
            | :--- | ---: |
            | `a` | 1 |
            | `b` | 2 |

            ```bash
            echo "fence 1"

            echo "still fence 1"
            ```
            Immediately after fence without blank line.

            Final paragraph.
            """
                .trimIndent()
        assertStreamingMatchesFullParse(tricky, chunkSizes = listOf(1, 3, 11, 37))
    }

    @Test
    fun matchesFullParseOnBlockInterruptionEdgeCasesAndCrlf() {
        val edgeCases =
            listOf(
                // Backtick added to fence info string turns apparent fence back into inline code in
                // paragraph.
                "Hello\n```foo` bar\n\nAfter.\n",
                // Thematic break invalidated by trailing character merges back into preceding
                // paragraph.
                "Hello\n***not a rule\n\nAfter.\n",
                // Indented fenced code block with blank lines and partial closing fences inside.
                "Intro.\n\n  ~~~~python\n  x = 1\n\n  ~~~\n    ~~~~\n  y = 2\n  ~~~~\n\nOutro.\n",
                // CRLF line endings mixed with dot bullets and fenced code.
                "• one\r\n\r\n• two\r\n\r\n```sh\r\necho hi\r\n• literal\r\n```\r\n\r\nDone.\r\n",
                // Multi-line link reference definition and link reference inside blockquote.
                "Ref [one][a] and [two][b].\n\nMiddle.\n\n[a]:\nhttps://example.com/a\n\n> [b]: https://example.com/b\n",
            )
        for (doc in edgeCases) {
            assertStreamingMatchesFullParse(doc, chunkSizes = listOf(1, 5))
        }
    }

    @Test
    fun freezesCompletedTopLevelBlocksAndReusesExactBlockReferences() {
        val state = StreamingMarkdownState()
        val part1 = "# Summary\n\nFirst paragraph.\n\n```kotlin\nval x = 1\n```\n\nSecond line\n"
        val blocks1 = state.update(part1, isStreaming = true)
        assertTrue("Expected earlier blocks to be frozen", state.frozenLength > 0)
        assertEquals(3, state.frozenBlockCount)
        assertEquals(4, blocks1.size)

        val part2 = part1 + "growing with **more** text."
        val blocks2 = state.update(part2, isStreaming = true)
        assertEquals(4, blocks2.size)
        // Earlier completed blocks keep exact object identity so Compose skips them cleanly.
        assertSame(blocks1[0], blocks2[0])
        assertSame(blocks1[1], blocks2[1])
        assertSame(blocks1[2], blocks2[2])
        assertEquals(MarkdownParser.parse(part2), blocks2)
    }

    @Test
    fun openCodeFenceFastPathHandlesGrowingFenceInO1UntilClosingFenceArrives() {
        val state = StreamingMarkdownState()
        val sb = StringBuilder("Intro paragraph.\n\n```kotlin\n")
        assertEquals(
            MarkdownParser.parse(sb.toString()),
            state.update(sb.toString(), isStreaming = true),
        )
        assertEquals(1, state.frozenBlockCount)

        // Append 150 lines including blank lines, dot bullets, and shorter backtick runs.
        for (i in 1..150) {
            val line =
                when (i) {
                    25 -> "\n"
                    50 -> "• not a bullet\n"
                    75 -> "``not closing\n"
                    100 -> "    ```indented by four is literal\n"
                    else -> "val line$i = $i * 2\n"
                }
            sb.append(line)
            val current = sb.toString()
            // Estimated work stays proportional to the delta line, not the entire 150-line block.
            assertTrue(
                "Expected O(delta) work estimate, got ${state.estimatedWorkChars(current, true)}",
                state.estimatedWorkChars(current, isStreaming = true) <= line.length + 1,
            )
            val streamed = state.update(current, isStreaming = true)
            assertEquals(2, streamed.size)
            assertEquals(MarkdownParser.parse(current), streamed)
        }
        assertEquals(150, state.openFenceFastPathHits)

        // Stream closing fence 1 char at a time followed by trailing prose.
        for (ch in "```\n\nAfter code.\n") {
            sb.append(ch)
            val current = sb.toString()
            assertEquals(MarkdownParser.parse(current), state.update(current, isStreaming = true))
        }
        assertEquals(2, state.frozenBlockCount)
        assertEquals(
            MarkdownParser.parse(sb.toString()),
            state.update(sb.toString(), isStreaming = false),
        )
    }

    @Test
    fun invalidatesFrozenPrefixWhenLinkReferenceDefinitionArrivesLater() {
        val state = StreamingMarkdownState()
        val beforeDef = "See [the docs][d] for details.\n\nMiddle paragraph.\n\n"
        val blocksBefore = state.update(beforeDef, isStreaming = true)
        assertTrue(state.frozenLength > 0)
        assertEquals(MarkdownParser.parse(beforeDef), blocksBefore)

        val withDef = beforeDef + "[d]: https://example.com/docs\n"
        val blocksAfter = state.update(withDef, isStreaming = true)
        assertEquals(MarkdownParser.parse(withDef), blocksAfter)
        val firstPara = blocksAfter.first() as MdBlock.Paragraph
        assertTrue(
            "Expected [the docs][d] to resolve into a link once definition streamed in",
            firstPara.content.any {
                it is MdInline.Link && it.target == "https://example.com/docs"
            },
        )
    }

    @Test
    fun resetsCleanlyWhenTextIsReplacedOrEmptied() {
        val state = StreamingMarkdownState()
        state.update("Para 1.\n\nPara 2.\n\nTail", isStreaming = true)
        assertTrue(state.frozenLength > 0)

        val replaced = state.update("Completely different text", isStreaming = true)
        assertEquals(MarkdownParser.parse("Completely different text"), replaced)
        assertEquals(0, state.frozenLength)

        assertEquals(emptyList<MdBlock>(), state.update("", isStreaming = true))
        assertEquals(emptyList<MdBlock>(), state.update("", isStreaming = false))
    }

    @Test
    fun returnedBlockSnapshotsRemainImmutableAcrossSubsequentUpdatesAndReset() {
        val state = StreamingMarkdownState()
        val snapshots = mutableListOf<Pair<List<MdBlock>, List<MdBlock>>>()

        val steps =
            listOf(
                "# Title\n\nFirst para.\n",
                "# Title\n\nFirst para.\n\nSecond para.\n",
                "# Title\n\nFirst para.\n\nSecond para.\n\n```kotlin\n",
                "# Title\n\nFirst para.\n\nSecond para.\n\n```kotlin\nval a = 1\n",
                "# Title\n\nFirst para.\n\nSecond para.\n\n```kotlin\nval a = 1\nval b = 2\n",
                "# Title\n\nFirst para.\n\nSecond para.\n\n```kotlin\nval a = 1\nval b = 2\n```\n\n",
            )
        var frozenHeading: MdBlock? = null
        for (step in steps) {
            val returned = state.update(step, isStreaming = true)
            snapshots.add(returned to returned.toList())
            if (state.frozenBlockCount > 0) {
                if (frozenHeading == null) {
                    frozenHeading = returned[0]
                } else {
                    assertSame(frozenHeading, returned[0])
                }
            }
        }
        val finalized = state.update(steps.last(), isStreaming = false)
        snapshots.add(finalized to finalized.toList())
        state.update("Replacement text", isStreaming = true)
        state.update("", isStreaming = false)

        for ((index, pair) in snapshots.withIndex()) {
            val (returnedRef, expectedCopy) = pair
            assertEquals(
                "Previously returned snapshot #$index was mutated by later updates",
                expectedCopy,
                returnedRef,
            )
        }
    }

    @Test
    fun openFenceFastPathHandlesEmptyPartialAndTrailingBlankLines() {
        val state = StreamingMarkdownState()
        val prefixes =
            listOf(
                "Header\n\n```kotlin\n",
                "Header\n\n```kotlin\nval a = 1",
                "Header\n\n```kotlin\nval a = 1\n",
                "Header\n\n```kotlin\nval a = 1\n\n\n",
                "Header\n\n```kotlin\nval a = 1\n\n\nval b = 2",
                "Header\n\n```kotlin\nval a = 1\n\n\nval b = 2\n```\n",
            )
        for (prefix in prefixes) {
            assertEquals(
                MarkdownParser.parse(prefix),
                state.update(prefix, isStreaming = true),
            )
        }
        assertTrue(
            "Expected open-fence fast path hits, got ${state.openFenceFastPathHits}",
            state.openFenceFastPathHits >= 4,
        )
        assertEquals(
            MarkdownParser.parse(prefixes.last()),
            state.update(prefixes.last(), isStreaming = false),
        )
    }

    @Test
    fun asyncSessionParsesSmallDocsSyncAndCoalescesLargeBackgroundParsesWithMonotonicRevisions() =
        runTest {
            val bgDispatcher = StandardTestDispatcher(testScheduler)
            val commits = mutableListOf<List<MdBlock>>()
            val session =
                AsyncMarkdownSession(
                    scope = this,
                    parseDispatcher = bgDispatcher,
                    syncThresholdChars = 128,
                    onAsyncCommit = { commits.add(it) },
                )

            // Small static document parses synchronously on frame 1.
            val small = "# Small\n\nShort reply."
            val smallBlocks = session.requestBlocks(small, isStreaming = false)
            session.launchIfNeeded()
            assertEquals(MarkdownParser.parse(small), smallBlocks)
            assertEquals(0, session.asyncDispatchCount)
            assertTrue(commits.isEmpty())

            // Burst of large updates while background worker hasn't run yet coalesces to the latest
            // revision.
            val large1 = (1..20).joinToString("\n") { "| col$it | val$it |" }
            val large2 = "$large1\n| col21 | val21 |"
            val large3 = "| H1 | H2 |\n| --- | --- |\n$large2"

            session.requestBlocks(large1, isStreaming = true)
            session.launchIfNeeded()
            session.requestBlocks(large2, isStreaming = true)
            session.launchIfNeeded()
            session.requestBlocks(large3, isStreaming = false)
            session.launchIfNeeded()

            assertEquals(1, session.asyncDispatchCount)
            advanceUntilIdle()

            assertEquals(1, commits.size)
            assertEquals(MarkdownParser.parse(large3), session.blocks)
            assertEquals(MarkdownParser.parse(large3), commits.single())
        }

    @Test
    fun asyncSessionCommitsOnOwnerScopeDispatcher() {
        val ownerThreadRef = AtomicReference<Thread?>(null)
        val ownerExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-markdown-owner-main").also { ownerThreadRef.set(it) }
        }
        val ownerDispatcher = ownerExecutor.asCoroutineDispatcher()
        val ownerScope = CoroutineScope(SupervisorJob() + ownerDispatcher)
        val observedCommitThread = AtomicReference<Thread?>(null)
        val committed = CountDownLatch(1)
        val largeDoc = (1..20).joinToString("\n\n") { "Paragraph $it with **bold** and `code`." }

        try {
            val session =
                AsyncMarkdownSession(
                    scope = ownerScope,
                    parseDispatcher = Dispatchers.Default,
                    syncThresholdChars = 0,
                    onAsyncCommit = {
                        observedCommitThread.set(Thread.currentThread())
                        committed.countDown()
                    },
                )

            // Queue and launch on the owner thread (matching Compose UI thread ownership).
            ownerExecutor
                .submit {
                    session.requestBlocks(largeDoc, isStreaming = false)
                    session.launchIfNeeded()
                }
                .get(5, TimeUnit.SECONDS)

            assertTrue(
                "Timed out waiting for async markdown commit",
                committed.await(5, TimeUnit.SECONDS),
            )
            assertSame(ownerThreadRef.get(), observedCommitThread.get())
            assertEquals(MarkdownParser.parse(largeDoc), session.blocks)
        } finally {
            ownerScope.cancel()
            ownerDispatcher.close()
            ownerExecutor.shutdownNow()
        }
    }

    @Test
    fun chatTabFeedPipelinePrepareFrameParsesNewestWithinBudgetAndDefersOlderOffUiThread() =
        runTest {
            val bgDispatcher = StandardTestDispatcher(testScheduler)
            val tab =
                TabRecord(id = "tab1", title = "Tab 1", agent = AgentKind.Claude, cwd = "/tmp")
            val pipeline =
                ChatTabFeedPipeline(
                    tabId = tab.id,
                    scope = this,
                    parseDispatcher = bgDispatcher,
                    syncThresholdChars = 220,
                )
            val messages =
                (1..5).map { idx ->
                    ChatMessage(
                        id = "m$idx",
                        tabId = "tab1",
                        role = MessageRole.ASSISTANT,
                        text = "Message $idx: " + "a".repeat(88),
                        status = MessageStatus.COMPLETE,
                    )
                }

            // Total ~500 chars across 5 messages; budget=220 should sync-parse newest two (m5, m4)
            // only and immediately launch off-UI parses for m1..m3.
            pipeline.update(ChatFeedInput.fromTab(tab = tab, messages = messages))

            assertTrue(
                "Newest message m5 should parse synchronously",
                pipeline
                    .textBlocksFor(messages[4], 0, messages[4].text, isStreaming = false)
                    .isNotEmpty(),
            )
            assertTrue(
                "Second newest message m4 should fit in remaining sync budget",
                pipeline
                    .textBlocksFor(messages[3], 0, messages[3].text, isStreaming = false)
                    .isNotEmpty(),
            )
            for (idx in 0..2) {
                assertTrue(
                    "Older message m${idx + 1} should defer off-UI until background dispatcher drains",
                    pipeline
                        .textBlocksFor(messages[idx], 0, messages[idx].text, isStreaming = false)
                        .isEmpty(),
                )
            }

            val commitBefore = pipeline.commitVersion
            advanceUntilIdle()

            assertTrue(
                "Background commits should bump commitVersion",
                pipeline.commitVersion > commitBefore,
            )
            for (idx in messages.indices) {
                assertEquals(
                    MarkdownParser.parse(messages[idx].text),
                    pipeline.textBlocksFor(
                        messages[idx],
                        0,
                        messages[idx].text,
                        isStreaming = false,
                    ),
                )
            }
        }

    @Test
    fun chatFeedStoreRetainsLruTabsAndClearsEvictedOrClosedTabs() = runTest {
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val store =
            ChatFeedStore(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 0,
                maxTabs = 3,
            )
        val inlineStyle = InlineTextStyle(codeColor = Color.Blue, linkColor = Color.Blue)
        val sampleInlines =
            (MarkdownParser.parse("Check `token`").single() as MdBlock.Paragraph).content
        val sampleTable =
            MarkdownParser.parse("| A | B |\n| --- | --- |\n| 1 | 2 |").single() as MdBlock.Table
        val tableStyle =
            MarkdownTableStyle(
                headerTextStyle = TextStyle(fontSize = 14.sp),
                bodyTextStyle = TextStyle(fontSize = 14.sp),
                headerBackground = Color.DarkGray,
                borderColor = Color.Gray,
            )

        val entry1 = store.entryFor("t1")
        val entry2 = store.entryFor("t2")
        val entry3 = store.entryFor("t3")
        assertEquals(3, store.cachedTabCount)

        // Populate all sub-caches in entry2's renderCache and touch t1 so t2 becomes LRU.
        val builtBeforeEvict =
            entry2.renderCache.inlineTextCache.getOrBuild(sampleInlines, inlineStyle)
        entry2.renderCache.tableColumnWidthCache.getOrCompute(
            table = sampleTable,
            availableWidthPx = 800,
            density = 2f,
            fontScale = 1f,
            tableStyle = tableStyle,
        ) {
            intArrayOf(100, 120)
        }
        entry2.renderCache.horizontalScrollStore.stateFor("table_1").apply {
            updateBounds(contentWidthPx = 600, viewportWidthPx = 300)
            scrollToPx(120f)
        }
        entry2.renderCache.linkRouter.attach(MarkdownLinkHandler { _, _ -> })
        assertSame(entry1, store.entryFor("t1"))

        // Adding t4 evicts t2 and clears its entire renderCache deterministically.
        val entry4 = store.entryFor("t4")
        assertEquals(3, store.cachedTabCount)
        assertEquals(0, entry2.renderCache.tableColumnWidthCache.size)
        assertEquals(0, entry2.renderCache.horizontalScrollStore.entryCount)
        assertFalse(entry2.renderCache.linkRouter.isAttached)
        assertNotSame(
            builtBeforeEvict,
            entry2.renderCache.inlineTextCache.getOrBuild(sampleInlines, inlineStyle),
        )
        assertSame(entry1, store.entryFor("t1"))
        assertSame(entry3, store.entryFor("t3"))
        assertSame(entry4, store.entryFor("t4"))

        // Requesting t2 again allocates a fresh entry (evicting t1, now LRU).
        val entry2Reloaded = store.entryFor("t2")
        assertNotSame(entry2, entry2Reloaded)

        // retainTabs drops closed tabs; close() clears everything.
        entry4.renderCache.horizontalScrollStore.stateFor("table_4")
        store.retainTabs(setOf("t4"))
        assertEquals(1, store.cachedTabCount)
        assertSame(entry4, store.entryFor("t4"))
        assertEquals(1, entry4.renderCache.horizontalScrollStore.entryCount)

        store.close()
        assertEquals(0, store.cachedTabCount)
        assertEquals(0, entry4.renderCache.horizontalScrollStore.entryCount)
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        val pending = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending.addLast(block)
        }

        fun drainAll() {
            while (pending.isNotEmpty()) {
                pending.removeFirst().run()
            }
        }
    }

    @Test
    fun asyncSessionDedupsRecompositionWhilePoppedRequestIsInFlight() = runTest {
        val bgDispatcher = ManualDispatcher()
        val commits = mutableListOf<List<MdBlock>>()
        val session =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 0,
                onAsyncCommit = { commits.add(it) },
            )
        val doc1 = (1..10).joinToString("\n\n") { "Paragraph $it with **bold** and `code_$it`." }

        // Enqueue and advance owner scope so drainPendingRequests pops pendingRequest via
        // getAndSet(null)
        // and dispatches onto bgDispatcher (workerActive == true, pendingRequest == null).
        session.requestBlocks(doc1, isStreaming = false)
        session.launchIfNeeded()
        runCurrent()
        assertEquals(1, bgDispatcher.pending.size)

        // Repeated recompositions requesting the same (doc1, false) while in flight must not
        // bump latestRevision, cancel/restart the in-flight parse, or trigger extra commits.
        repeat(4) {
            assertEquals(emptyList<MdBlock>(), session.requestBlocks(doc1, isStreaming = false))
            session.launchIfNeeded()
        }
        assertEquals(1, session.asyncDispatchCount)
        assertEquals(1, bgDispatcher.pending.size)

        bgDispatcher.drainAll()
        runCurrent()

        assertEquals(1, commits.size)
        assertEquals(1, session.asyncDispatchCount)
        assertEquals(MarkdownParser.parse(doc1), session.blocks)

        // A genuinely different doc arriving while a request is popped & in flight supersedes
        // the in-flight revision and commits only the latest document.
        val doc2 = "$doc1\n\nSecond revision."
        val doc3 = "$doc2\n\nThird revision."
        session.requestBlocks(doc2, isStreaming = true)
        session.launchIfNeeded()
        runCurrent() // pops doc2 onto bgDispatcher
        assertEquals(1, bgDispatcher.pending.size)

        session.requestBlocks(doc3, isStreaming = false)
        session.launchIfNeeded()
        // Drain doc2 (discarded as stale) -> owner loop pops doc3 -> drain doc3 -> commits doc3.
        while (bgDispatcher.pending.isNotEmpty()) {
            bgDispatcher.drainAll()
            runCurrent()
        }

        assertEquals(2, commits.size)
        assertEquals(MarkdownParser.parse(doc3), session.blocks)
        assertEquals(MarkdownParser.parse(doc3), commits.last())
    }

    @Test
    fun turnCompletionWithSameTextReusesExactBlockReferencesAndZeroEstimatedWork() = runTest {
        val doc =
            """
            ## Summary

            Paragraph with `inline_code` and **bold** text.

            - Item one with `chip_1`
            - Item two with `chip_2`

            | Metric | Before | After |
            | :--- | ---: | ---: |
            | P50 | 12 ms | 3 ms |
            | P95 | 24 ms | 6 ms |

            ```kotlin
            val finalized = true
            ```

            Closing paragraph with `final_chip`.
            """
                .trimIndent()

        val state = StreamingMarkdownState()
        val mid = doc.length / 2
        state.update(doc.substring(0, mid), isStreaming = true)
        val streamed = state.update(doc, isStreaming = true)
        assertTrue("Expected frozen prefix blocks before completion", state.frozenBlockCount >= 4)
        assertEquals(0, state.estimatedWorkChars(doc, isStreaming = false))

        val finalized = state.update(doc, isStreaming = false)
        assertEquals(MarkdownParser.parse(doc), finalized)
        assertSame(
            "Expected exact block list reuse on unchanged turn completion",
            streamed,
            finalized,
        )
        for (i in streamed.indices) {
            assertSame(
                "Block #$i should preserve identity for downstream caches",
                streamed[i],
                finalized[i],
            )
        }

        // AsyncMarkdownSession should also finalize synchronously with 0 background dispatches
        // even when the document is larger than syncThresholdChars.
        val bgDispatcher = StandardTestDispatcher(testScheduler)
        val session =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = 10_000,
                streamingSyncThresholdChars = 10_000,
            )
        session.requestBlocks(doc.substring(0, mid), isStreaming = true)
        val sessionStreamed = session.requestBlocks(doc, isStreaming = true)
        val sessionFinalized = session.requestBlocks(doc, isStreaming = false, maxSyncChars = 16)
        assertEquals(0, session.asyncDispatchCount)
        assertEquals(0, session.lastSyncWorkChars)
        assertSame(sessionStreamed, sessionFinalized)
    }

    @Test
    fun turnCompletionWithTrailingDeltaOrOpenFenceReusesFrozenPrefixAndHandlesLinkRefDefs() {
        // 1. Trailing delta arriving simultaneously with isStreaming = false re-parses only tail.
        val state = StreamingMarkdownState()
        val prefix =
            "# Header\n\nFirst para with `code`.\n\n| A | B |\n| --- | --- |\n| 1 | 2 |\n\nTail line 1\n"
        val streamed = state.update(prefix, isStreaming = true)
        val frozenCount = state.frozenBlockCount
        assertTrue("Expected header, para, and table to be frozen", frozenCount >= 3)

        val finalDoc = prefix + "completed with `tail_chip`."
        val expectedTailChars = finalDoc.length - state.frozenLength
        assertEquals(expectedTailChars, state.estimatedWorkChars(finalDoc, isStreaming = false))

        val finalized = state.update(finalDoc, isStreaming = false)
        assertEquals(MarkdownParser.parse(finalDoc), finalized)
        for (i in 0 until frozenCount) {
            assertSame("Frozen block #$i should keep exact identity", streamed[i], finalized[i])
        }

        // 2. Finalizing while an open fenced code block fast path is active preserves frozen
        // prefix.
        val fenceState = StreamingMarkdownState()
        val fencePrefix = "Intro with `chip`.\n\n```kotlin\nval a = 1\n"
        fenceState.update(fencePrefix, isStreaming = true)
        val fenceStreamed = fenceState.update(fencePrefix + "val b = 2\n", isStreaming = true)
        assertTrue(fenceState.openFenceFastPathHits >= 1)
        assertEquals(1, fenceState.frozenBlockCount)

        val fenceFinalDoc = fencePrefix + "val b = 2\n"
        val fenceFinalized = fenceState.update(fenceFinalDoc, isStreaming = false)
        assertEquals(MarkdownParser.parse(fenceFinalDoc), fenceFinalized)
        assertSame(fenceStreamed[0], fenceFinalized[0])

        // 3. Finalizing with a trailing link reference definition falls back to full parse.
        val refState = StreamingMarkdownState()
        val refPrefix = "See [the guide][g] below.\n\nMiddle paragraph.\n\n"
        refState.update(refPrefix, isStreaming = true)
        assertTrue(refState.frozenLength > 0)

        val refFinalDoc = refPrefix + "[g]: https://example.com/guide\n"
        val refFinalized = refState.update(refFinalDoc, isStreaming = false)
        assertEquals(MarkdownParser.parse(refFinalDoc), refFinalized)
        val firstPara = refFinalized.first() as MdBlock.Paragraph
        assertTrue(
            "Expected link reference definition in final delta to resolve earlier [g] link",
            firstPara.content.any {
                it is MdInline.Link && it.target == "https://example.com/guide"
            },
        )
    }
}
