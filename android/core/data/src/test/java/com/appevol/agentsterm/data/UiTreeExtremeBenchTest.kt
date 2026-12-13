package com.appevol.agentsterm.data

import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Types
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM extreme-case verification and timing benchmark for [UiTree] operations.
 *
 * Asserts deterministic correctness invariants only (no brittle wall-clock thresholds that flake on
 * shared CI runners) and prints warmup + median/p95 timing summaries to stdout.
 */
class UiTreeExtremeBenchTest {

    @Test
    fun extremeWorkloadsMaintainInvariantsAndReportJvmTimings() {
        val rawFeed = buildHugeChatFeedRawTree()
        assertEquals(5_000, countRawNodes(rawFeed))

        val feedBounds = mapOf(0 to intArrayOf(0, 0, 1080, 60_000))
        val (prunedFeed, pruneFeedStats) =
            measureJvm(warmup = 5, iterations = 25) {
                pruneSemanticsTree(
                    roots = rawFeed,
                    windowBoundsByIndex = feedBounds,
                    includeHidden = false,
                    maxTextChars = UI_TREE_MAX_TEXT_CHARS,
                    sanitize = ::redactBenchSecrets,
                )
            }
        val flatPrunedFeed = flattenUiNodes(prunedFeed)
        assertEquals(1, prunedFeed.size)
        // 1 root + (499 * 6 - 10 hidden) message nodes + 5 composer nodes = 2,990 kept nodes.
        assertEquals(2_990, flatPrunedFeed.size)
        assertTrue(flatPrunedFeed.none { it.text.orEmpty().contains("sk-bench-secret-") })
        assertTrue(flatPrunedFeed.none { it.text.orEmpty().contains("tok_live_") })
        val passwordNodes = flatPrunedFeed.filter { it.password }
        assertEquals(2, passwordNodes.size)
        assertTrue(passwordNodes.all { it.value == null && !it.toMap().containsKey("value") })
        val truncatedNodes = flatPrunedFeed.filter { it.truncated }
        assertEquals(10, truncatedNodes.size)
        assertTrue(
            truncatedNodes.all {
                it.text?.length == UI_TREE_MAX_TEXT_CHARS &&
                    (it.originalLength ?: 0) > UI_TREE_MAX_TEXT_CHARS
            },
        )

        val rawDeep = buildDeeplyNestedRawTree()
        assertEquals(2_000, countRawNodes(rawDeep))
        assertEquals(151, maxRawDepth(rawDeep))

        val screenBounds = mapOf(0 to intArrayOf(0, 0, 1080, 2400))
        val (prunedDeep, pruneDeepStats) =
            measureJvm(warmup = 5, iterations = 25) {
                pruneSemanticsTree(
                    roots = rawDeep,
                    windowBoundsByIndex = screenBounds,
                    includeHidden = false,
                    maxTextChars = UI_TREE_MAX_TEXT_CHARS,
                    sanitize = ::redactBenchSecrets,
                )
            }
        assertEquals(1, prunedDeep.size)
        // 15 tagged spine levels + 150 * 6 semantic side leaves + 25 bottom semantic leaves = 940.
        val flatDeep = flattenUiNodes(prunedDeep)
        assertEquals(940, flatDeep.size)
        assertEquals(15, maxUiDepth(prunedDeep))
        val deepSnap =
            UiSnapshot(
                width = 1080,
                height = 2400,
                windows = listOf(ACTIVITY_WINDOW_SCREEN),
                roots = prunedDeep,
            )
        val deepLeaf = UiSelector(tag = "deep_leaf").find(deepSnap)
        assertEquals("Deepest Action", deepLeaf.text)
        assertTrue(deepLeaf.clickable)

        val beforeSnap = buildDiffBeforeSnapshot()
        val afterSnap = buildDiffAfterSnapshot(beforeSnap)
        assertEquals(5_000, beforeSnap.allNodes().size)
        assertEquals(5_000, afterSnap.allNodes().size)
        val (diff, diffStats) =
            measureJvm(warmup = 5, iterations = 25) {
                computeUiDiff(beforeSnap, afterSnap, allWindows = false)
            }
        assertTrue(diff.changed)
        assertEquals(200, diff.mutated.size)
        assertEquals(100, diff.added.size)
        assertEquals(100, diff.removed.size)
        assertTrue(
            diff.mutated.none { mutation ->
                mutation.changes.containsKey("value") ||
                    mutation.changes.values.any {
                        it.before.toString().contains("secret-") ||
                            it.after.toString().contains("secret-")
                    }
            },
        )

        val wideSnap = buildWideSnapshot10000()
        assertEquals(10_000, wideSnap.allNodes().size)
        val selector = UiSelector(withinTag = "section_499", text = "Target Action 499")
        val (selectorAndFilter, selectorFilterStats) =
            measureJvm(warmup = 5, iterations = 25) {
                val found = selector.find(wideSnap)
                val filtered = wideSnap.filterTree(interactiveOnly = true, maxDepth = 4)
                found to filtered
            }
        val (foundNode, filteredTree) = selectorAndFilter
        assertEquals("Target Action 499", foundNode.text)
        assertTrue(foundNode.clickable)
        assertEquals(500, filteredTree.size)
        assertEquals(4, maxUiDepth(filteredTree))
        // Per section: 5 interactive chain nodes (depths 0..4; depth-5 trimmed) + 1 target button.
        assertEquals(3_000, flattenUiNodes(filteredTree).size)

        val (serialized, serializeStats) =
            measureJvm(warmup = 5, iterations = 20) {
                val map = beforeSnap.toMap(flat = false)
                val json = MAP_JSON_ADAPTER.toJson(map)
                map to json
            }
        val (snapshotMap, snapshotJson) = serialized
        assertEquals(5_000, snapshotMap["nodeCount"])
        assertNotNull(snapshotMap["roots"])
        assertNull(snapshotMap["nodes"])
        assertTrue(snapshotJson.contains("\"nodeCount\":5000"))
        assertFalse(snapshotJson.contains("secret-before-"))

        println("=== UiTree JVM Extreme-Case Timings ===")
        println(formatStats("pruneHugeChatFeed5000Nodes", pruneFeedStats))
        println(formatStats("pruneDeeplyNestedWrappers150Depth", pruneDeepStats))
        println(formatStats("diffLargeUiTree5000Nodes200Mutations", diffStats))
        println(formatStats("selectorWithinAndFilter10000Nodes", selectorFilterStats))
        println(formatStats("serializeHugeUiTree5000Nodes", serializeStats))
    }

    private data class TimingStats(
        val warmup: Int,
        val iterations: Int,
        val medianMs: Double,
        val p95Ms: Double,
        val minMs: Double,
    )

    private fun <T> measureJvm(
        warmup: Int,
        iterations: Int,
        block: () -> T,
    ): Pair<T, TimingStats> {
        var lastResult: T? = null
        repeat(warmup) { lastResult = block() }
        val samplesNs = LongArray(iterations)
        for (i in 0 until iterations) {
            val start = System.nanoTime()
            lastResult = block()
            samplesNs[i] = System.nanoTime() - start
        }
        samplesNs.sort()
        val medianNs = samplesNs[iterations / 2]
        val p95Idx = ((iterations - 1) * 95) / 100
        val stats =
            TimingStats(
                warmup = warmup,
                iterations = iterations,
                medianMs = medianNs / 1_000_000.0,
                p95Ms = samplesNs[p95Idx] / 1_000_000.0,
                minMs = samplesNs[0] / 1_000_000.0,
            )
        return checkNotNull(lastResult) to stats
    }

    private fun formatStats(name: String, stats: TimingStats): String =
        String.format(
            Locale.US,
            "%-38s warmup=%d iters=%d min=%.2fms median=%.2fms p95=%.2fms",
            name,
            stats.warmup,
            stats.iterations,
            stats.minMs,
            stats.medianMs,
            stats.p95Ms,
        )

    private fun countRawNodes(roots: List<RawSemanticsNode>): Int {
        var count = 0
        val stack = ArrayDeque(roots)
        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            count++
            for (child in node.children) stack.addLast(child)
        }
        return count
    }

    private fun maxRawDepth(roots: List<RawSemanticsNode>): Int {
        var maxDepth = -1
        val stack = ArrayDeque<Pair<RawSemanticsNode, Int>>()
        for (root in roots) stack.addLast(root to 0)
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            if (depth > maxDepth) maxDepth = depth
            for (child in node.children) stack.addLast(child to (depth + 1))
        }
        return maxDepth
    }

    private fun maxUiDepth(roots: List<UiNode>): Int {
        var maxDepth = -1
        val stack = ArrayDeque<Pair<UiNode, Int>>()
        for (root in roots) stack.addLast(root to 0)
        while (stack.isNotEmpty()) {
            val (node, depth) = stack.removeLast()
            if (depth > maxDepth) maxDepth = depth
            for (child in node.children) stack.addLast(child to (depth + 1))
        }
        return maxDepth
    }

    private companion object {
        private val SECRET_BEARER_REGEX = Regex("""Bearer\s+[A-Za-z0-9._-]+""")
        private val ACTIVITY_WINDOW_SCREEN =
            UiWindow(0, "activity", 0, 0, 1080, 2400, modal = false)
        private val ACTIVITY_WINDOW_FEED =
            UiWindow(0, "activity", 0, 0, 1080, 60_000, modal = false)

        val MAP_JSON_ADAPTER: JsonAdapter<Map<String, Any?>> =
            AgentsTermMoshi.adapter(
                Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
            )

        private fun redactBenchSecrets(raw: String): String =
            if (raw.contains("Bearer ")) {
                SECRET_BEARER_REGEX.replace(raw, "Bearer [REDACTED]")
            } else {
                raw
            }

        private fun buildHugeChatFeedRawTree(): List<RawSemanticsNode> {
            var nextId = 1
            val longSuffix = "x".repeat(UI_TREE_MAX_TEXT_CHARS + 64)
            val feedChildren = ArrayList<RawSemanticsNode>(500)

            for (msgIdx in 0 until 499) {
                val top = msgIdx * 110
                val bodyText =
                    when {
                        msgIdx % 50 == 0 -> "Bearer sk-bench-secret-$msgIdx $longSuffix"
                        msgIdx % 25 == 0 -> "Authorization: Bearer tok_live_$msgIdx applied cleanly"
                        else -> "Assistant step $msgIdx completed verification across modules."
                    }
                val author =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 24,
                        top = top + 4,
                        right = 420,
                        bottom = top + 28,
                        text = if (msgIdx % 2 == 0) "Assistant #$msgIdx" else "User #$msgIdx",
                        heading = true,
                    )
                val timestamp =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 860,
                        top = top + 4,
                        right = 1040,
                        bottom = top + 28,
                        text = "12:${(msgIdx % 60).toString().padStart(2, '0')}",
                    )
                val headerWrapper =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 24,
                        top = top + 4,
                        right = 1040,
                        bottom = top + 28,
                        children = listOf(author, timestamp),
                    )
                val body =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 24,
                        top = top + 32,
                        right = 1040,
                        bottom = top + 72,
                        text = bodyText,
                    )
                val copyBtn =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 24,
                        top = top + 76,
                        right = 180,
                        bottom = top + 104,
                        text = "Copy",
                        role = "Button",
                        clickable = true,
                    )
                val pinOrHidden =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 200,
                        top = top + 76,
                        right = 360,
                        bottom = top + 104,
                        text = "Pin",
                        role = "Button",
                        clickable = true,
                        hiddenFromAccessibility = msgIdx % 50 == 0,
                    )
                val actionBarWrapper =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 24,
                        top = top + 76,
                        right = 1040,
                        bottom = top + 104,
                        children = listOf(copyBtn, pinOrHidden),
                    )
                val bodyColWrapper =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 16,
                        top = top + 4,
                        right = 1064,
                        bottom = top + 104,
                        children = listOf(headerWrapper, body, actionBarWrapper),
                    )
                val card =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 16,
                        top = top,
                        right = 1064,
                        bottom = top + 108,
                        tag = "chat_msg_$msgIdx",
                        collectionItem = UiCollectionItemInfo(row = msgIdx, col = 0),
                        children = listOf(bodyColWrapper),
                    )
                val outerWrapper =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 0,
                        top = top,
                        right = 1080,
                        bottom = top + 110,
                        children = listOf(card),
                    )
                feedChildren.add(outerWrapper)
            }

            val composerBaseTop = 55_000
            val promptField =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 24,
                    top = composerBaseTop + 10,
                    right = 800,
                    bottom = composerBaseTop + 90,
                    tag = "composer_input",
                    value = "Run benchmark suite",
                    editable = true,
                    focused = true,
                )
            val apiKeyField =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 24,
                    top = composerBaseTop + 100,
                    right = 800,
                    bottom = composerBaseTop + 180,
                    tag = "api_key_input",
                    text = "API Key",
                    value = "super-secret-api-key-999",
                    editable = true,
                    password = true,
                )
            val passphraseField =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 24,
                    top = composerBaseTop + 190,
                    right = 800,
                    bottom = composerBaseTop + 270,
                    tag = "ssh_passphrase",
                    text = "Passphrase",
                    value = "ssh-secret-passphrase-42",
                    editable = true,
                    password = true,
                )
            val sendBtn =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 820,
                    top = composerBaseTop + 10,
                    right = 1056,
                    bottom = composerBaseTop + 90,
                    tag = "send_button",
                    text = "Send",
                    role = "Button",
                    clickable = true,
                )
            val hiddenDebug =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 24,
                    top = composerBaseTop + 280,
                    right = 400,
                    bottom = composerBaseTop + 320,
                    text = "Internal hidden debug",
                    hiddenFromAccessibility = true,
                )
            val offscreenBanner =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 0,
                    top = 70_000,
                    right = 1080,
                    bottom = 70_100,
                    text = "Offscreen banner",
                )
            val inputRowWrapper =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 24,
                    top = composerBaseTop,
                    right = 1056,
                    bottom = composerBaseTop + 320,
                    children =
                        listOf(
                            promptField,
                            apiKeyField,
                            passphraseField,
                            sendBtn,
                            hiddenDebug,
                            offscreenBanner,
                        ),
                )
            val composerRegion =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 0,
                    top = composerBaseTop,
                    right = 1080,
                    bottom = composerBaseTop + 340,
                    tag = "chat_composer",
                    paneTitle = "Composer",
                    children = listOf(inputRowWrapper),
                )
            val composerWrapper =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 0,
                    top = composerBaseTop,
                    right = 1080,
                    bottom = composerBaseTop + 340,
                    children = listOf(composerRegion),
                )
            feedChildren.add(composerWrapper)

            val feedRoot =
                RawSemanticsNode(
                    id = nextId,
                    window = 0,
                    left = 0,
                    top = 0,
                    right = 1080,
                    bottom = 60_000,
                    tag = "chat_feed",
                    scrollable = true,
                    scroll = UiScrollInfo(y = UiScrollAxis(value = 12_400.0, max = 48_000.0)),
                    collection = UiCollectionInfo(rows = 499, cols = 1),
                    children = feedChildren,
                )
            return listOf(feedRoot)
        }

        private fun buildDeeplyNestedRawTree(): List<RawSemanticsNode> {
            var nextId = 1
            val bottomLeaves = ArrayList<RawSemanticsNode>(49)
            bottomLeaves.add(
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 40,
                    top = 40,
                    right = 400,
                    bottom = 120,
                    tag = "deep_leaf",
                    text = "Deepest Action",
                    role = "Button",
                    clickable = true,
                ),
            )
            for (i in 1 until 49) {
                bottomLeaves.add(
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 40,
                        top = 120 + i * 20,
                        right = 400,
                        bottom = 140 + i * 20,
                        text = if (i % 2 == 0) "Bottom item $i" else null,
                    ),
                )
            }
            var current =
                RawSemanticsNode(
                    id = nextId++,
                    window = 0,
                    left = 0,
                    top = 0,
                    right = 1080,
                    bottom = 2400,
                    children = bottomLeaves,
                )

            for (depth in 149 downTo 0) {
                val sideLeaves =
                    List(11) { idx ->
                        val isSemantic = idx < 6
                        RawSemanticsNode(
                            id = nextId++,
                            window = 0,
                            left = 10,
                            top = (depth % 20) * 100 + idx * 8,
                            right = 500,
                            bottom = (depth % 20) * 100 + idx * 8 + 8,
                            text = if (isSemantic) "Level $depth item $idx" else null,
                            clickable = idx == 0,
                        )
                    }
                val sideWrapper =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 0,
                        top = 0,
                        right = 1080,
                        bottom = 2400,
                        children = sideLeaves,
                    )
                current =
                    RawSemanticsNode(
                        id = nextId++,
                        window = 0,
                        left = 0,
                        top = 0,
                        right = 1080,
                        bottom = 2400,
                        tag = if (depth % 10 == 0) "nest_level_$depth" else null,
                        children = listOf(sideWrapper, current),
                    )
            }
            return listOf(current)
        }

        private fun buildDiffCard(cardIdx: Int, startId: Int): UiNode {
            val top = cardIdx * 100
            val children =
                List(9) { childIdx ->
                    val isPassword = cardIdx < 5 && childIdx == 7
                    UiNode(
                        id = startId + 1 + childIdx,
                        window = 0,
                        left = 16,
                        top = top + childIdx * 10,
                        right = 1040,
                        bottom = top + childIdx * 10 + 10,
                        kind =
                            if (isPassword) "textfield"
                            else if (childIdx == 8) "button" else "text",
                        text = if (isPassword) "Secret" else "Card $cardIdx line $childIdx",
                        value = if (isPassword) "secret-before-$cardIdx" else null,
                        tag = if (childIdx == 0) "card_title_$cardIdx" else null,
                        clickable = childIdx == 8,
                        editable = isPassword,
                        password = isPassword,
                        selected = if (childIdx == 1) false else null,
                        scroll =
                            if (childIdx == 2) {
                                UiScrollInfo(y = UiScrollAxis(value = 0.0, max = 500.0))
                            } else {
                                null
                            },
                    )
                }
            return UiNode(
                id = startId,
                window = 0,
                left = 0,
                top = top,
                right = 1080,
                bottom = top + 100,
                kind = "region",
                tag = "diff_card_$cardIdx",
                collectionItem = UiCollectionItemInfo(row = cardIdx, col = 0),
                children = children,
            )
        }

        private fun buildDiffBeforeSnapshot(): UiSnapshot {
            val cards = List(500) { idx -> buildDiffCard(cardIdx = idx, startId = idx * 10 + 1) }
            return UiSnapshot(
                width = 1080,
                height = 60_000,
                windows = listOf(ACTIVITY_WINDOW_FEED),
                roots = cards,
                header =
                    UiHeaderMetadata(
                        screen = "workspace",
                        drawerOpen = false,
                        selectedTabId = "tab-1",
                        connectionState = "CONNECTED",
                        ime = UiImeState(visible = false, heightPx = 0),
                    ),
            )
        }

        private fun buildDiffAfterSnapshot(before: UiSnapshot): UiSnapshot {
            val updated = ArrayList<UiNode>(500)
            for (cardIdx in 0 until 490) {
                val card = before.roots[cardIdx]
                val nextCard =
                    if (cardIdx < 200) {
                        val nextChildren =
                            card.children.mapIndexed { childIdx, child ->
                                when {
                                    childIdx == 1 ->
                                        child.copy(
                                            text = "Card $cardIdx line 1 (updated)",
                                            selected = true,
                                        )
                                    cardIdx < 5 && childIdx == 7 ->
                                        child.copy(value = "secret-after-$cardIdx")
                                    else -> child
                                }
                            }
                        card.copy(children = nextChildren)
                    } else {
                        card
                    }
                updated.add(nextCard)
            }
            for (newIdx in 500 until 510) {
                updated.add(buildDiffCard(cardIdx = newIdx, startId = newIdx * 10 + 1))
            }
            return before.copy(roots = updated)
        }

        private fun buildWideSnapshot10000(): UiSnapshot {
            var nextId = 1
            val sections = ArrayList<UiNode>(500)
            for (s in 0 until 500) {
                val top = s * 100
                val deepBadge =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 60,
                        top = top + 60,
                        right = 200,
                        bottom = top + 90,
                        kind = "button",
                        text = "Deep Badge $s",
                        clickable = true,
                    )
                val chip =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 50,
                        top = top + 50,
                        right = 220,
                        bottom = top + 92,
                        kind = "button",
                        clickable = true,
                        children = listOf(deepBadge),
                    )
                val row =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 40,
                        top = top + 40,
                        right = 400,
                        bottom = top + 94,
                        kind = "button",
                        clickable = true,
                        children = listOf(chip),
                    )
                val card =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 30,
                        top = top + 30,
                        right = 500,
                        bottom = top + 96,
                        kind = "button",
                        clickable = true,
                        children = listOf(row),
                    )
                val interactiveGroup =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 20,
                        top = top + 20,
                        right = 520,
                        bottom = top + 98,
                        kind = "button",
                        clickable = true,
                        children = listOf(card),
                    )
                val targetBtn =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 600,
                        top = top + 20,
                        right = 1040,
                        bottom = top + 80,
                        kind = "button",
                        text = "Target Action $s",
                        clickable = true,
                    )
                val targetContainer =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 580,
                        top = top + 10,
                        right = 1060,
                        bottom = top + 90,
                        kind = "region",
                        children = listOf(targetBtn),
                    )
                val labels =
                    List(12) { idx ->
                        UiNode(
                            id = nextId++,
                            window = 0,
                            left = 20,
                            top = top + idx * 6,
                            right = 560,
                            bottom = top + idx * 6 + 6,
                            kind = "text",
                            text = "Section $s metadata $idx",
                        )
                    }
                val section =
                    UiNode(
                        id = nextId++,
                        window = 0,
                        left = 0,
                        top = top,
                        right = 1080,
                        bottom = top + 100,
                        kind = "list",
                        tag = "section_$s",
                        scrollable = true,
                        children = listOf(interactiveGroup, targetContainer) + labels,
                    )
                sections.add(section)
            }
            return UiSnapshot(
                width = 1080,
                height = 60_000,
                windows = listOf(ACTIVITY_WINDOW_FEED),
                roots = sections,
                header = UiHeaderMetadata(screen = "workspace"),
            )
        }
    }
}
