package com.appevol.agentsterm.pbt

import com.appevol.agentsterm.ui.markdown.AsyncMarkdownSession
import com.appevol.agentsterm.ui.markdown.MarkdownParser
import com.appevol.agentsterm.ui.markdown.MdBlock
import com.appevol.agentsterm.ui.markdown.StreamingMarkdownState
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamingMarkdownPbtTest {

    private data class StreamingCase(
        val document: String,
        val chunkSizes: List<Int>,
        val finalizeWithTrailingChunk: Boolean,
    )

    private sealed interface EditOp {
        data class Append(val delta: String, val isStreaming: Boolean) : EditOp

        data class Replace(val text: String, val isStreaming: Boolean) : EditOp

        data class FinalizeSame(val unused: Boolean = true) : EditOp

        data class ResetEmpty(val isStreaming: Boolean) : EditOp
    }

    private sealed interface AsyncOp {
        data class Request(val docIdx: Int, val isStreaming: Boolean, val maxSyncChars: Int) :
            AsyncOp

        data object Launch : AsyncOp

        data object DrainOne : AsyncOp

        data object DrainAll : AsyncOp
    }

    private data class AsyncCase(
        val docs: List<String>,
        val syncThreshold: Int,
        val ops: List<AsyncOp>,
    )

    private class ManualDispatcher : CoroutineDispatcher() {
        val pending = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            pending.addLast(block)
        }

        fun drainOne(): Boolean {
            val next = pending.removeFirstOrNull() ?: return false
            next.run()
            return true
        }

        fun drainAll() {
            while (pending.isNotEmpty()) {
                pending.removeFirst().run()
            }
        }
    }

    @Test
    fun streamingParseMatchesFullParseAcrossRandomDocsAndChunkSplits() {
        forAll(
            name = "streaming_markdown_chunk_equivalence",
            config = PropertyConfig(iterations = 150, baseSeed = 0x4D44_5042_5401L),
            generate = ::generateStreamingCase,
            shrink = ::shrinkStreamingCase,
            check = ::verifyStreamingCase,
        )
    }

    @Test
    fun streamingStateHandlesEditsReplacementsResetsAndStreamingFlips() {
        forAll(
            name = "streaming_markdown_state_transitions",
            config = PropertyConfig(iterations = 100, baseSeed = 0x4D44_5042_5402L),
            generate = ::generateEditOps,
            shrink = { ops, isFailing -> shrinkList(ops, maxSteps = 200, isFailing = isFailing) },
            check = ::verifyEditOps,
        )
    }

    @Test
    fun asyncMarkdownSessionConvergesToLatestRevisionWithMonotonicCommits() = runTest {
        forAllSuspend(
            name = "async_markdown_session_coalescing",
            config = PropertyConfig(iterations = 100, baseSeed = 0x4D44_5042_5403L),
            generate = ::generateAsyncCase,
            shrink = { case, isFailing ->
                val shrunkOps =
                    shrinkListSuspend(case.ops, maxSteps = 180) { candidateOps ->
                        isFailing(case.copy(ops = candidateOps))
                    }
                case.copy(ops = shrunkOps)
            },
            check = { case -> verifyAsyncCase(case) },
        )
    }

    private fun verifyStreamingCase(case: StreamingCase) {
        val doc = case.document
        val state = StreamingMarkdownState()
        val snapshots = ArrayList<Pair<List<MdBlock>, List<MdBlock>>>()
        var previousBlocks: List<MdBlock> = emptyList()
        var previousFrozenCount = 0
        var offset = 0
        var stepIdx = 0

        val streamTargetLen =
            if (case.finalizeWithTrailingChunk && doc.length > 2) {
                doc.length - (case.chunkSizes.lastOrNull()?.coerceIn(1, doc.length - 1) ?: 1)
            } else {
                doc.length
            }

        while (offset < streamTargetLen) {
            val step = case.chunkSizes[stepIdx % case.chunkSizes.size].coerceAtLeast(1)
            stepIdx++
            offset = (offset + step).coerceAtMost(streamTargetLen)
            val prefix = doc.substring(0, offset)
            val est = state.estimatedWorkChars(prefix, isStreaming = true)
            assertTrue(
                "estimatedWorkChars out of bounds: $est for len=${prefix.length}",
                est in 0..prefix.length,
            )

            val streamed = state.update(prefix, isStreaming = true)
            val expected = MarkdownParser.parse(prefix)
            assertEquals(
                "Streaming mismatch at offset=$offset/${doc.length}",
                expected,
                streamed,
            )
            snapshots.add(streamed to streamed.toList())

            // When frozen prefix stays intact (no link-ref-def reset), frozen blocks keep identity.
            val frozenNow = state.frozenBlockCount
            if (previousFrozenCount > 0 && frozenNow >= previousFrozenCount) {
                for (i in 0 until previousFrozenCount) {
                    assertSame(
                        "Frozen block #$i lost object identity at offset=$offset",
                        previousBlocks[i],
                        streamed[i],
                    )
                }
            }
            previousBlocks = streamed
            previousFrozenCount = frozenNow
        }

        // Verify idempotent re-query while streaming.
        if (offset > 0) {
            val currentPrefix = doc.substring(0, offset)
            assertEquals(0, state.estimatedWorkChars(currentPrefix, isStreaming = true))
            assertSame(previousBlocks, state.update(currentPrefix, isStreaming = true))
        }

        // Finalize (either exact same text or with a trailing delta arriving on completion).
        val finalized = state.update(doc, isStreaming = false)
        assertEquals("Mismatch on static finalization", MarkdownParser.parse(doc), finalized)
        assertEquals(0, state.estimatedWorkChars(doc, isStreaming = false))
        assertSame(finalized, state.update(doc, isStreaming = false))

        // Verify no earlier returned list was mutated in place by later updates.
        for ((idx, pair) in snapshots.withIndex()) {
            assertEquals(
                "Returned snapshot #$idx was mutated after subsequent updates",
                pair.second,
                pair.first,
            )
        }
    }

    private fun verifyEditOps(ops: List<EditOp>) {
        val state = StreamingMarkdownState()
        var current = ""
        for ((idx, op) in ops.withIndex()) {
            val isStreaming: Boolean
            when (op) {
                is EditOp.Append -> {
                    current += op.delta
                    isStreaming = op.isStreaming
                }

                is EditOp.Replace -> {
                    current = op.text
                    isStreaming = op.isStreaming
                }

                is EditOp.FinalizeSame -> {
                    isStreaming = false
                }

                is EditOp.ResetEmpty -> {
                    current = ""
                    isStreaming = op.isStreaming
                }
            }
            val actual = state.update(current, isStreaming = isStreaming)
            val expected = MarkdownParser.parse(current)
            assertEquals("Mismatch at op #$idx ($op)", expected, actual)
        }
    }

    private suspend fun verifyAsyncCase(case: AsyncCase) = runTest {
        val bgDispatcher = ManualDispatcher()
        val commits = ArrayList<List<MdBlock>>()
        val session =
            AsyncMarkdownSession(
                scope = this,
                parseDispatcher = bgDispatcher,
                syncThresholdChars = case.syncThreshold,
                onAsyncCommit = { commits.add(it) },
            )
        var lastRequestedDoc = ""
        var hasRequested = false
        val requestedSets = HashSet<List<MdBlock>>()

        for (op in case.ops) {
            when (op) {
                is AsyncOp.Request -> {
                    val doc = case.docs[op.docIdx % case.docs.size]
                    lastRequestedDoc = doc
                    hasRequested = true
                    requestedSets.add(MarkdownParser.parse(doc))
                    session.requestBlocks(doc, op.isStreaming, maxSyncChars = op.maxSyncChars)
                }

                AsyncOp.Launch -> {
                    session.launchIfNeeded()
                    runCurrent()
                }

                AsyncOp.DrainOne -> {
                    if (bgDispatcher.drainOne()) {
                        runCurrent()
                    }
                }

                AsyncOp.DrainAll -> {
                    while (bgDispatcher.pending.isNotEmpty() || session.hasPendingLaunch) {
                        session.launchIfNeeded()
                        runCurrent()
                        bgDispatcher.drainAll()
                        runCurrent()
                    }
                }
            }
        }

        // Quiesce any pending work.
        while (bgDispatcher.pending.isNotEmpty() || session.hasPendingLaunch) {
            session.launchIfNeeded()
            runCurrent()
            bgDispatcher.drainAll()
            runCurrent()
        }

        if (hasRequested) {
            assertEquals(MarkdownParser.parse(lastRequestedDoc), session.blocks)
        }
        for (committed in commits) {
            assertTrue(
                "Committed blocks did not match any requested doc",
                committed in requestedSets,
            )
        }
    }

    private fun generateStreamingCase(rng: PbtRng): StreamingCase {
        val doc = generateMarkdownDocument(rng, blockCount = rng.nextInt(2, 9))
        val chunkCount = rng.nextInt(1, 8)
        val chunkSizes =
            List(chunkCount) {
                rng.weighted(
                    listOf(
                        4 to { 1 },
                        3 to { rng.nextInt(2, 6) },
                        2 to { rng.nextInt(6, 25) },
                        1 to { rng.nextInt(25, 80) },
                    ),
                )
            }
        return StreamingCase(
            document = doc,
            chunkSizes = chunkSizes,
            finalizeWithTrailingChunk = rng.nextBoolean(),
        )
    }

    private fun shrinkStreamingCase(
        case: StreamingCase,
        isFailing: (StreamingCase) -> Boolean,
    ): StreamingCase {
        var best = case
        // Try simplifying chunking to 1-char splits first if that still reproduces.
        val singleChar = best.copy(chunkSizes = listOf(1), finalizeWithTrailingChunk = false)
        if (isFailing(singleChar)) {
            best = singleChar
        } else {
            val shrunkChunks =
                shrinkList(best.chunkSizes, maxSteps = 40) { chunks ->
                    isFailing(best.copy(chunkSizes = chunks))
                }
            best = best.copy(chunkSizes = shrunkChunks)
        }
        val shrunkDoc =
            shrinkMarkdownString(best.document, maxSteps = 220) { doc ->
                isFailing(best.copy(document = doc))
            }
        return best.copy(document = shrunkDoc)
    }

    private fun generateEditOps(rng: PbtRng): List<EditOp> {
        val count = rng.nextInt(3, 18)
        val out = ArrayList<EditOp>(count)
        repeat(count) {
            out.add(
                rng.weighted(
                    listOf(
                        5 to { EditOp.Append(generateMarkdownBlock(rng, "\n"), rng.nextBoolean()) },
                        2 to
                            {
                                EditOp.Replace(
                                    generateMarkdownDocument(rng, rng.nextInt(1, 4)),
                                    rng.nextBoolean(),
                                )
                            },
                        2 to { EditOp.FinalizeSame() },
                        1 to { EditOp.ResetEmpty(rng.nextBoolean()) },
                    ),
                ),
            )
        }
        return out
    }

    private fun generateAsyncCase(rng: PbtRng): AsyncCase {
        val base = generateMarkdownDocument(rng, rng.nextInt(2, 6))
        val docs =
            listOf(
                "",
                base.take((base.length / 3).coerceAtLeast(1)),
                base.take((base.length * 2 / 3).coerceAtLeast(1)),
                base,
                base + "\n\nTail " + rng.nextAsciiWord(),
                generateMarkdownDocument(rng, rng.nextInt(1, 4)),
            )
        val syncThreshold = rng.pick(listOf(0, 16, 64, 512))
        val opCount = rng.nextInt(4, 24)
        val ops =
            List(opCount) {
                rng.weighted(
                    listOf(
                        5 to
                            {
                                AsyncOp.Request(
                                    docIdx = rng.nextInt(docs.size),
                                    isStreaming = rng.nextBoolean(),
                                    maxSyncChars = rng.pick(listOf(0, 16, 128, 4096)),
                                )
                            },
                        3 to { AsyncOp.Launch },
                        2 to { AsyncOp.DrainOne },
                        1 to { AsyncOp.DrainAll },
                    ),
                )
            }
        return AsyncCase(docs = docs, syncThreshold = syncThreshold, ops = ops)
    }

    private fun generateMarkdownDocument(rng: PbtRng, blockCount: Int): String {
        val eol = if (rng.chance(1, 4)) "\r\n" else "\n"
        val sb = StringBuilder()
        repeat(blockCount) { idx ->
            if (idx > 0) {
                sb.append(if (rng.chance(3, 4)) "$eol$eol" else eol)
            }
            sb.append(generateMarkdownBlock(rng, eol))
        }
        if (rng.chance(1, 5)) {
            sb.append("$eol$eol")
            sb.append(generateLinkRefDef(rng, eol))
        }
        if (rng.nextBoolean()) {
            sb.append(eol)
        }
        return sb.toString()
    }

    private fun generateMarkdownBlock(rng: PbtRng, eol: String): String =
        rng.weighted(
            listOf(
                4 to { generateParagraph(rng, eol) },
                2 to { generateHeading(rng, eol) },
                3 to { generateList(rng, eol) },
                4 to { generateFencedCodeBlock(rng, eol) },
                2 to { generateBlockQuote(rng, eol) },
                2 to { generateTable(rng, eol) },
                2 to { generateDotBulletList(rng, eol) },
                2 to { generateMathBlock(rng, eol) },
                2 to { generateTrickyLineBlock(rng, eol) },
            ),
        )

    private fun generateInlineText(rng: PbtRng): String {
        val pieces = rng.nextInt(1, 5)
        return (0 until pieces).joinToString(" ") {
            rng.weighted(
                listOf(
                    4 to { rng.nextAsciiWord(2, 8) },
                    2 to { "`${rng.nextAsciiWord(1, 6)}`" },
                    1 to { "**${rng.nextAsciiWord(2, 6)}**" },
                    1 to { "*${rng.nextAsciiWord(2, 6)}*" },
                    1 to { "~~${rng.nextAsciiWord(2, 6)}~~" },
                    1 to { "\$\\alpha^2 + \\beta_1\$" },
                    1 to { "\\(x^2 + y^2\\)" },
                    1 to { "\$50 and \$100" },
                    1 to { "[${rng.nextAsciiWord(2, 5)}][r1]" },
                    1 to
                        {
                            "[${rng.nextAsciiWord(2, 5)}](https://example.com/${rng.nextAsciiWord()})"
                        },
                    1 to { "https://example.com/${rng.nextAsciiWord()}" },
                ),
            )
        }
    }

    private fun generateParagraph(rng: PbtRng, eol: String): String {
        val lines = rng.nextInt(1, 4)
        return (0 until lines).joinToString(eol) { generateInlineText(rng) }
    }

    private fun generateHeading(rng: PbtRng, eol: String): String =
        if (rng.chance(3, 4)) {
            "${"#".repeat(rng.nextInt(1, 5))} ${generateInlineText(rng)}"
        } else {
            val underline = if (rng.nextBoolean()) "---" else "==="
            "${generateInlineText(rng)}$eol$underline"
        }

    private fun generateList(rng: PbtRng, eol: String): String {
        val ordered = rng.nextBoolean()
        val loose = rng.nextBoolean()
        val count = rng.nextInt(1, 4)
        val sep = if (loose) "$eol$eol" else eol
        return (1..count).joinToString(sep) { i ->
            val marker =
                when {
                    ordered -> "$i. "
                    rng.chance(1, 3) -> if (rng.nextBoolean()) "- [x] " else "- [ ] "
                    else -> rng.pick(listOf("- ", "* ", "+ "))
                }
            val body = generateInlineText(rng)
            if (loose && rng.chance(1, 3)) {
                "$marker$body$eol$eol  continuation ${rng.nextAsciiWord()}"
            } else {
                "$marker$body"
            }
        }
    }

    private fun generateMathBlock(rng: PbtRng, eol: String): String =
        when (rng.nextInt(6)) {
            0 -> "$$$eol\\frac{${rng.nextAsciiWord(1, 4)}}{${rng.nextAsciiWord(1, 4)}}$eol$$"
            1 -> "\\[$eol\\alpha^2 + \\beta_1 = \\gamma$eol\\]"
            2 -> "echo \$\$$eol${generateInlineText(rng)}"
            3 ->
                "\\[$eol\\boxed{\\begin{aligned}x &= \\frac{1}{2} \\\\ y &= z^2\\end{aligned}}$eol\\]"
            4 -> "> $$ $eol> \\int_0^1 x^2\\,dx = \\frac{1}{3}$eol> $$"
            else -> "$$$eol\\text{Target} = \\$15,995 + \\$3,000$eol$$"
        }

    private fun generateDotBulletList(rng: PbtRng, eol: String): String {
        val indent = " ".repeat(rng.nextInt(0, 3))
        val count = rng.nextInt(1, 4)
        val sep = if (rng.nextBoolean()) "$eol$eol" else eol
        return (1..count).joinToString(sep) { "$indent• ${generateInlineText(rng)}" }
    }

    private fun generateFencedCodeBlock(rng: PbtRng, eol: String): String {
        val useTilde = rng.nextBoolean()
        val fenceChar = if (useTilde) '~' else '`'
        val fenceLen = rng.nextInt(3, 6)
        val indent = " ".repeat(rng.nextInt(0, 4))
        val fence = fenceChar.toString().repeat(fenceLen)
        val info =
            rng.weighted(
                listOf(
                    3 to { "" },
                    3 to { rng.pick(listOf("kotlin", "rust", "sh", "python")) },
                    2 to { if (!useTilde) "foo` bar" else "info ~text" },
                ),
            )
        val lineCount = rng.nextInt(0, 5)
        val bodyLines =
            List(lineCount) {
                rng.weighted(
                    listOf(
                        4 to { "$indent${rng.nextAsciiWord()} = ${rng.nextInt(100)}" },
                        2 to { "" },
                        2 to { "$indent• dot inside fence" },
                        2 to { "$indent${if (useTilde) "```" else "~~~"}" },
                        1 to { "$indent${fenceChar.toString().repeat(fenceLen - 1)} shorter" },
                        1 to { "    $fence indented4" },
                        1 to { "$indent$fence trailingInfo" },
                    ),
                )
            }
        val sb = StringBuilder()
        sb.append("$indent$fence$info")
        for (line in bodyLines) {
            sb.append(eol).append(line)
        }
        // Leave some fences unclosed or properly closed.
        if (rng.chance(4, 5)) {
            val closeIndent = " ".repeat(rng.nextInt(0, 4))
            val closeFence = fenceChar.toString().repeat(fenceLen + rng.nextInt(0, 2))
            sb.append(eol).append(closeIndent).append(closeFence)
        }
        return sb.toString()
    }

    private fun generateBlockQuote(rng: PbtRng, eol: String): String {
        val lines = rng.nextInt(1, 4)
        return (0 until lines).joinToString(eol) {
            if (rng.chance(1, 4)) ">" else "> ${generateInlineText(rng)}"
        }
    }

    private fun generateTable(rng: PbtRng, eol: String): String {
        val cols = rng.nextInt(2, 4)
        val header = (1..cols).joinToString(" | ", "| ", " |") { "H$it" }
        val divider =
            (1..cols).joinToString(" | ", "| ", " |") {
                rng.pick(listOf("---", ":---", "---:", ":---:"))
            }
        val rows =
            (1..rng.nextInt(1, 4)).joinToString(eol) { r ->
                (1..cols).joinToString(" | ", "| ", " |") { c ->
                    if (rng.nextBoolean()) "`c${r}_$c`" else rng.nextAsciiWord(1, 5)
                }
            }
        return "$header$eol$divider$eol$rows"
    }

    private fun generateTrickyLineBlock(rng: PbtRng, eol: String): String =
        rng.pick(
            listOf(
                "***",
                "---",
                "Hello${eol}***not a rule",
                "Hello${eol}```foo` bar",
                "    ```four_spaces_not_fence",
                "    ~~~four_spaces_tilde",
                "Line with <br> break",
                "Line with <br /> break",
            ),
        )

    private fun generateLinkRefDef(rng: PbtRng, eol: String): String =
        if (rng.nextBoolean()) {
            "[r1]: https://example.com/ref"
        } else {
            "[r1]:${eol}https://example.com/multiline"
        }
}
