package com.appevol.agentsterm.benchmark

import androidx.benchmark.ExperimentalBenchmarkConfigApi
import androidx.benchmark.MicrobenchmarkConfig
import androidx.benchmark.junit4.BenchmarkRule
import androidx.benchmark.junit4.measureRepeated
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.RawSemanticsNode
import com.appevol.agentsterm.data.UI_TREE_MAX_TEXT_CHARS
import com.appevol.agentsterm.data.UiCollectionInfo
import com.appevol.agentsterm.data.UiCollectionItemInfo
import com.appevol.agentsterm.data.UiHeaderMetadata
import com.appevol.agentsterm.data.UiImeState
import com.appevol.agentsterm.data.UiNode
import com.appevol.agentsterm.data.UiScrollAxis
import com.appevol.agentsterm.data.UiScrollInfo
import com.appevol.agentsterm.data.UiSelector
import com.appevol.agentsterm.data.UiSnapshot
import com.appevol.agentsterm.data.UiWindow
import com.appevol.agentsterm.data.computeUiDiff
import com.appevol.agentsterm.data.pruneSemanticsTree
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.Types
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@OptIn(ExperimentalBenchmarkConfigApi::class)
@RunWith(AndroidJUnit4::class)
class UiTreeMicrobenchmark {

    @get:Rule
    val benchmarkRule = BenchmarkRule(config = MicrobenchmarkConfig(traceAppTagEnabled = true))

    @Test
    fun pruneHugeChatFeed5000Nodes() {
        val rawRoots = RAW_CHAT_FEED_5000
        val bounds = WINDOW_BOUNDS_FEED
        benchmarkRule.measureRepeated {
            val pruned =
                pruneSemanticsTree(
                    roots = rawRoots,
                    windowBoundsByIndex = bounds,
                    includeHidden = false,
                    maxTextChars = UI_TREE_MAX_TEXT_CHARS,
                    sanitize = ::redactBenchSecrets,
                )
            check(pruned.size == 1)
        }
    }

    @Test
    fun pruneDeeplyNestedWrappers150Depth() {
        val rawRoots = RAW_DEEP_WRAPPERS_150
        val bounds = WINDOW_BOUNDS_SCREEN
        benchmarkRule.measureRepeated {
            val pruned =
                pruneSemanticsTree(
                    roots = rawRoots,
                    windowBoundsByIndex = bounds,
                    includeHidden = false,
                    maxTextChars = UI_TREE_MAX_TEXT_CHARS,
                    sanitize = ::redactBenchSecrets,
                )
            check(pruned.size == 1)
        }
    }

    @Test
    fun diffLargeUiTree5000Nodes200Mutations() {
        val before = DIFF_BEFORE_5000
        val after = DIFF_AFTER_5000
        benchmarkRule.measureRepeated {
            val diff = computeUiDiff(before, after, allWindows = false)
            check(
                diff.mutated.size == 200 && diff.added.size == 100 && diff.removed.size == 100,
            )
        }
    }

    @Test
    fun selectorWithinAndFilter10000Nodes() {
        val snapshot = WIDE_SNAPSHOT_10000
        val selector = UiSelector(withinTag = "section_499", text = "Target Action 499")
        benchmarkRule.measureRepeated {
            val found = selector.find(snapshot)
            val filtered = snapshot.filterTree(interactiveOnly = true, maxDepth = 4)
            check(found.clickable && filtered.size == 500)
        }
    }

    @Test
    fun serializeHugeUiTree5000Nodes() {
        val snapshot = DIFF_BEFORE_5000
        val adapter = MAP_JSON_ADAPTER
        benchmarkRule.measureRepeated {
            val map = snapshot.toMap(flat = false)
            val json = adapter.toJson(map)
            check(json.isNotEmpty())
        }
    }

    private companion object {
        private val SECRET_BEARER_REGEX = Regex("""Bearer\s+[A-Za-z0-9._-]+""")
        private val ACTIVITY_WINDOW_FEED =
            UiWindow(0, "activity", 0, 0, 1080, 60_000, modal = false)

        val WINDOW_BOUNDS_SCREEN: Map<Int, IntArray> = mapOf(0 to intArrayOf(0, 0, 1080, 2400))
        val WINDOW_BOUNDS_FEED: Map<Int, IntArray> = mapOf(0 to intArrayOf(0, 0, 1080, 60_000))

        val MAP_JSON_ADAPTER: JsonAdapter<Map<String, Any?>> =
            AgentsTermMoshi.adapter(
                Types.newParameterizedType(Map::class.java, String::class.java, Any::class.java),
            )

        val RAW_CHAT_FEED_5000: List<RawSemanticsNode> = buildHugeChatFeedRawTree()
        val RAW_DEEP_WRAPPERS_150: List<RawSemanticsNode> = buildDeeplyNestedRawTree()
        val DIFF_BEFORE_5000: UiSnapshot = buildDiffBeforeSnapshot()
        val DIFF_AFTER_5000: UiSnapshot = buildDiffAfterSnapshot(DIFF_BEFORE_5000)
        val WIDE_SNAPSHOT_10000: UiSnapshot = buildWideSnapshot10000()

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

            // 9 composer & credential nodes bring total raw nodes to exactly 5,000.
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
            // Bottom of 150-level wrapper chain: 1 wrapper + 49 leaves = 50 raw nodes.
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

            // 150 levels x 13 nodes (1 spine + 1 side wrapper + 11 side nodes) = 1,950 raw nodes.
            // Total raw nodes = 50 + 1,950 = 2,000.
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
            // Keep first 490 cards (4,900 nodes -> 100 removed from cards 490..499).
            // Mutate 1 child in each of the first 200 cards (200 mutations).
            // Also rotate password values on cards 0..4 (must NOT produce mutations).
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
            // Append 10 new cards (100 added nodes, IDs 5001..5100).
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
                // 6-deep interactive chain (depths 0..5) so maxDepth = 4 trims depth-5 badges.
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
                // Target action branch (2 nodes) + 12 non-interactive labels = 20 nodes/section.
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
