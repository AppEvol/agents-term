package com.appevol.agentsterm.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UiTreeTest {

    private val activityWindow = UiWindow(0, "activity", 0, 0, 1080, 2400, modal = false)
    private val sheetWindow = UiWindow(1, "dialog", 0, 420, 1080, 2400, modal = true)

    @Test
    fun pruneSemanticsTreeCollapsesWrappersPreservesLandmarksAndClipsBounds() {
        val raw =
            RawSemanticsNode(
                id = 1,
                window = 0,
                left = 0,
                top = 0,
                right = 1080,
                bottom = 2400,
                children =
                    listOf(
                        // Unnamed layout wrapper -> collapsed
                        RawSemanticsNode(
                            id = 2,
                            window = 0,
                            left = 0,
                            top = 0,
                            right = 1080,
                            bottom = 2400,
                            children =
                                listOf(
                                    // Named region landmark -> kept
                                    RawSemanticsNode(
                                        id = 10,
                                        window = 0,
                                        left = -20,
                                        top = 100,
                                        right = 1120,
                                        bottom = 500,
                                        tag = "new_tab_sheet",
                                        scroll =
                                            UiScrollInfo(
                                                y = UiScrollAxis(value = 0.0, max = 1420.0),
                                            ),
                                        scrollable = true,
                                        children =
                                            listOf(
                                                // Offscreen empty node -> dropped
                                                RawSemanticsNode(
                                                    id = 11,
                                                    window = 0,
                                                    left = 0,
                                                    top = 2500,
                                                    right = 1080,
                                                    bottom = 2600,
                                                    text = "Offscreen",
                                                ),
                                                // Hidden subtree -> dropped by default
                                                RawSemanticsNode(
                                                    id = 12,
                                                    window = 0,
                                                    left = 10,
                                                    top = 120,
                                                    right = 200,
                                                    bottom = 180,
                                                    text = "Hidden label",
                                                    hiddenFromAccessibility = true,
                                                ),
                                                // Another unnamed wrapper around a button ->
                                                // collapsed
                                                RawSemanticsNode(
                                                    id = 13,
                                                    window = 0,
                                                    left = 10,
                                                    top = 200,
                                                    right = 400,
                                                    bottom = 280,
                                                    children =
                                                        listOf(
                                                            RawSemanticsNode(
                                                                id = 14,
                                                                window = 0,
                                                                left = 10,
                                                                top = 200,
                                                                right = 400,
                                                                bottom = 280,
                                                                text = "Create Tab",
                                                                tag = "create_tab_button",
                                                                role = "Button",
                                                                clickable = true,
                                                                selected = true,
                                                            ),
                                                        ),
                                                ),
                                            ),
                                    ),
                                ),
                        ),
                    ),
            )

        val windowBounds = mapOf(0 to intArrayOf(0, 0, 1080, 2400))
        val pruned = pruneSemanticsTree(listOf(raw), windowBoundsByIndex = windowBounds)
        assertEquals(1, pruned.size)
        val sheet = pruned.single()
        assertEquals(10, sheet.id)
        assertEquals(0, sheet.left)
        assertEquals(1080, sheet.right)
        assertEquals("list", sheet.kind)
        assertEquals(1, sheet.children.size)
        val btn = sheet.children.single()
        assertEquals(14, btn.id)
        assertEquals("button", btn.kind)
        assertEquals("Create Tab", btn.text)
        assertEquals(true, btn.selected)

        // includeHidden = true preserves hidden nodes.
        val withHidden =
            pruneSemanticsTree(
                listOf(raw),
                windowBoundsByIndex = windowBounds,
                includeHidden = true,
            )
        assertEquals(listOf(12, 14), withHidden.single().children.map { it.id })
    }

    @Test
    fun pruneSemanticsTreeRedactsPasswordsAndReportsTruncationMetadata() {
        val longText = "x".repeat(UI_TREE_MAX_TEXT_CHARS + 123)
        val rawNodes =
            listOf(
                RawSemanticsNode(
                    id = 1,
                    window = 0,
                    left = 0,
                    top = 0,
                    right = 500,
                    bottom = 100,
                    text = "Bearer secret-abc $longText",
                    stateDescription = "state",
                    error = "invalid",
                    paneTitle = "Dialog",
                    heading = true,
                    progress = UiProgressInfo(current = 0.5, min = 0.0, max = 1.0),
                    collection = UiCollectionInfo(rows = 3, cols = 1),
                    collectionItem = UiCollectionItemInfo(row = 1, col = 0),
                ),
                RawSemanticsNode(
                    id = 2,
                    window = 0,
                    left = 0,
                    top = 100,
                    right = 500,
                    bottom = 200,
                    tag = "token_input",
                    text = "Token",
                    value = "super-secret-password",
                    editable = true,
                    password = true,
                ),
            )
        val pruned =
            pruneSemanticsTree(
                rawNodes,
                sanitize = { it.replace("Bearer secret-abc", "Bearer [REDACTED]") },
            )
        val first = pruned[0]
        assertTrue(first.truncated)
        assertEquals(
            "Bearer [REDACTED] ".length + longText.length,
            first.originalLength,
        )
        assertEquals(UI_TREE_MAX_TEXT_CHARS, first.text?.length)
        assertTrue(first.text.orEmpty().startsWith("Bearer [REDACTED] "))
        assertFalse(first.text.orEmpty().contains("secret-abc"))
        assertEquals("heading", first.kind)

        val map = first.toMap()
        assertEquals(true, map["truncated"])
        assertEquals(first.originalLength, map["originalLength"])
        assertEquals("state", map["stateDescription"])
        assertEquals("invalid", map["error"])
        assertEquals("Dialog", map["paneTitle"])
        assertEquals(true, map["heading"])
        assertEquals(mapOf("rows" to 3, "cols" to 1), map["collection"])
        assertEquals(mapOf("row" to 1, "col" to 0), map["collectionItem"])
        assertEquals(mapOf("current" to 0.5, "min" to 0.0, "max" to 1.0), map["progress"])
        assertFalse("enabled=true must be omitted", map.containsKey("enabled"))

        val passwordNode = pruned[1]
        assertTrue(passwordNode.password)
        assertNull(passwordNode.value)
        assertFalse(passwordNode.toMap().containsKey("value"))
        assertFalse(passwordNode.toSummaryMap().containsKey("value"))
    }

    @Test
    fun modalWindowFilteringCanonicalJsonAndFlatMode() {
        val bgNode =
            UiNode(id = 10, window = 0, left = 0, top = 0, right = 100, bottom = 100, text = "Chat")
        val modalChild =
            UiNode(
                id = 21,
                window = 1,
                left = 40,
                top = 500,
                right = 400,
                bottom = 600,
                text = "Shell",
                tag = "agent_option_shell",
                clickable = true,
                selected = false,
            )
        val modalRoot =
            UiNode(
                id = 20,
                window = 1,
                left = 0,
                top = 420,
                right = 1080,
                bottom = 2400,
                tag = "new_tab_sheet",
                kind = "dialog",
                children = listOf(modalChild),
            )
        val snap =
            UiSnapshot(
                width = 1080,
                height = 2400,
                windows = listOf(activityWindow, sheetWindow),
                roots = listOf(modalRoot, bgNode),
                header =
                    UiHeaderMetadata(
                        screen = "workspace",
                        activeModal = "new_tab",
                        drawerOpen = false,
                        selectedTabId = "tab_1",
                        connectionState = "CONNECTED",
                        ime = UiImeState(visible = true, heightPx = 740),
                        focusedNodeId = 21,
                    ),
            )

        val canonical = snap.toMap()
        assertEquals("workspace", canonical["screen"])
        assertEquals("new_tab", canonical["activeModal"])
        assertEquals(false, canonical["drawerOpen"])
        assertEquals("tab_1", canonical["selectedTabId"])
        assertEquals("CONNECTED", canonical["connectionState"])
        assertEquals(mapOf("visible" to true, "heightPx" to 740), canonical["ime"])
        assertEquals(21, canonical["focusedNodeId"])
        assertEquals(1, canonical["activeWindow"])
        assertEquals(listOf(0), canonical["obscuredWindows"])
        assertEquals(2, canonical["nodeCount"])
        assertTrue(canonical.containsKey("roots"))
        assertFalse(canonical.containsKey("nodes"))

        val flat = snap.toMap(flat = true)
        assertTrue(flat.containsKey("nodes"))
        assertFalse(flat.containsKey("roots"))
        @Suppress("UNCHECKED_CAST") val flatNodes = flat["nodes"] as List<Map<String, Any?>>
        assertEquals(listOf(20, 21), flatNodes.map { it["id"] })
        assertTrue(flatNodes.none { it.containsKey("children") })

        val allWin = snap.toMap(allWindows = true)
        assertFalse(allWin.containsKey("obscuredWindows"))
        assertEquals(3, allWin["nodeCount"])
    }

    @Test
    fun selectorsSupportIdWithinScopingAndModalObscuring() {
        val row1Close =
            UiNode(
                id = 102,
                window = 0,
                left = 800,
                top = 100,
                right = 900,
                bottom = 150,
                text = "Close",
                clickable = true,
            )
        val row1 =
            UiNode(
                id = 101,
                window = 0,
                left = 0,
                top = 100,
                right = 1000,
                bottom = 150,
                tag = "tab_row_1",
                children = listOf(row1Close),
            )
        val row2Close =
            UiNode(
                id = 202,
                window = 0,
                left = 800,
                top = 200,
                right = 900,
                bottom = 250,
                text = "Close",
                clickable = true,
            )
        val row2 =
            UiNode(
                id = 201,
                window = 0,
                left = 0,
                top = 200,
                right = 1000,
                bottom = 250,
                tag = "tab_row_2",
                children = listOf(row2Close),
            )
        val modalOk =
            UiNode(
                id = 301,
                window = 1,
                left = 100,
                top = 500,
                right = 300,
                bottom = 600,
                text = "OK",
                clickable = true,
            )
        val snap =
            UiSnapshot(
                width = 1080,
                height = 2400,
                windows = listOf(activityWindow, sheetWindow),
                roots = listOf(modalOk, row1, row2),
            )

        // Default selector skips obscured window 0.
        val err = runCatching { UiSelector(text = "Close").find(snap) }.exceptionOrNull()
        assertNotNull(err)
        assertTrue(err!!.message.orEmpty().contains("--all-windows"))

        // With allWindows + withinTag, picks exact row's Close button.
        val foundByWithinTag =
            UiSelector(withinTag = "tab_row_2", text = "Close", allWindows = true).find(snap)
        assertEquals(202, foundByWithinTag.id)

        // With withinId + text.
        val foundByWithinId =
            UiSelector(withinId = 101, text = "Close", allWindows = true).find(snap)
        assertEquals(102, foundByWithinId.id)

        // Parse @-prefixed id from args.
        val parsed = UiSelector.fromArgs(mapOf("id" to "@301"))!!
        assertEquals(301, parsed.find(snap).id)

        // Invalid id throws UiSelectorException.
        assertTrue(
            runCatching { UiSelector.fromArgs(mapOf("id" to "@abc")) }.exceptionOrNull()
                is UiSelectorException,
        )
    }

    @Test
    fun computeUiDiffDetectsHeaderWindowNodeAndFieldChangesWithoutLeakingPasswords() {
        val before =
            UiSnapshot(
                width = 1080,
                height = 2400,
                windows = listOf(activityWindow),
                roots =
                    listOf(
                        UiNode(
                            id = 1,
                            window = 0,
                            left = 0,
                            top = 0,
                            right = 500,
                            bottom = 100,
                            tag = "codex",
                            selected = true,
                            scroll = UiScrollInfo(y = UiScrollAxis(0.0, 1000.0)),
                        ),
                        UiNode(
                            id = 2,
                            window = 0,
                            left = 0,
                            top = 100,
                            right = 500,
                            bottom = 200,
                            tag = "secret_field",
                            value = "old-secret",
                            password = true,
                            editable = true,
                        ),
                        UiNode(
                            id = 3,
                            window = 0,
                            left = 0,
                            top = 200,
                            right = 500,
                            bottom = 300,
                            text = "Removed",
                        ),
                    ),
                header =
                    UiHeaderMetadata(screen = "workspace", activeModal = null, drawerOpen = false),
            )
        val after =
            UiSnapshot(
                width = 1080,
                height = 2400,
                windows = listOf(activityWindow, sheetWindow),
                roots =
                    listOf(
                        UiNode(
                            id = 1,
                            window = 0,
                            left = 0,
                            top = 0,
                            right = 500,
                            bottom = 100,
                            tag = "codex",
                            selected = false,
                            scroll = UiScrollInfo(y = UiScrollAxis(200.0, 1000.0)),
                        ),
                        UiNode(
                            id = 2,
                            window = 0,
                            left = 0,
                            top = 100,
                            right = 500,
                            bottom = 200,
                            tag = "secret_field",
                            value = "new-secret",
                            password = true,
                            editable = true,
                        ),
                        UiNode(
                            id = 4,
                            window = 1,
                            left = 0,
                            top = 500,
                            right = 500,
                            bottom = 600,
                            tag = "added_btn",
                            text = "Added",
                        ),
                    ),
                header =
                    UiHeaderMetadata(
                        screen = "workspace",
                        activeModal = "new_tab",
                        drawerOpen = false,
                        ime = UiImeState(visible = true, heightPx = 600),
                    ),
            )

        val diff = computeUiDiff(before, after, allWindows = true)
        assertTrue(diff.changed)
        assertEquals(UiFieldChange(null, "new_tab"), diff.headerChanges["activeModal"])
        assertEquals(UiFieldChange(null, true), diff.headerChanges["imeVisible"])
        assertEquals(UiFieldChange(0, 1), diff.headerChanges["activeWindow"])
        assertEquals(listOf(sheetWindow), diff.windowsAdded)
        assertTrue(diff.windowsRemoved.isEmpty())
        assertEquals(listOf(4), diff.added.map { it.id })
        assertEquals(listOf(3), diff.removed.map { it.id })
        // Node 2 (password) must NOT appear as mutated when only its password value changed!
        assertEquals(listOf(1), diff.mutated.map { it.id })
        val node1Changes = diff.mutated.single().changes
        assertEquals(UiFieldChange(true, false), node1Changes["selected"])
        assertNotNull(node1Changes["scroll"])

        val unchanged = computeUiDiff(before, before, allWindows = true)
        assertFalse(unchanged.changed)
    }

    @Test
    fun keyChordParserValidatesNamedKeysAndChords() {
        for (name in UiKeyChord.NAMED_KEYS) {
            val parsed = UiKeyChord.parse(name)
            assertNotNull("Expected $name to parse", parsed)
            assertEquals(name, parsed!!.canonical)
        }
        assertEquals(UiKeyChord("esc"), UiKeyChord.parse("ESCAPE"))
        assertEquals(UiKeyChord("c", ctrl = true), UiKeyChord.parse("CTRL+C"))
        assertEquals(UiKeyChord("b", alt = true), UiKeyChord.parse("alt+b"))
        assertEquals(UiKeyChord("tab", shift = true), UiKeyChord.parse("shift+tab"))
        assertEquals(
            UiKeyChord("left", ctrl = true, shift = true),
            UiKeyChord.parse("shift+ctrl+left"),
        )
        assertEquals(UiKeyChord("1", alt = true), UiKeyChord.parse("alt+1"))
        assertEquals(UiKeyChord("enter"), UiKeyChord.parse("return"))
        assertEquals(UiKeyChord("enter", shift = true), UiKeyChord.parse("shift+return"))

        assertNull(UiKeyChord.parse(""))
        assertNull(UiKeyChord.parse("a"))
        assertNull(UiKeyChord.parse("ctrl+"))
        assertNull(UiKeyChord.parse("ctrl+back"))
        assertNull(UiKeyChord.parse("ctrl+ctrl+c"))
        assertNull(UiKeyChord.parse("meta+c"))
        assertNull(UiKeyChord.parse("ctrl+foo"))
    }

    @Test
    fun stressTestFiveThousandNodesAndOneHundredFiftyDeepTree() {
        // 1. Wide 5,000-node tree (500 messages x 10 nodes each)
        var nextId = 1
        val messageNodes =
            List(500) { msgIdx ->
                val parentId = nextId++
                val children =
                    List(9) { childIdx ->
                        RawSemanticsNode(
                            id = nextId++,
                            window = 0,
                            left = 0,
                            top = msgIdx * 100 + childIdx * 10,
                            right = 1000,
                            bottom = msgIdx * 100 + childIdx * 10 + 10,
                            text = "Message $msgIdx part $childIdx",
                            tag = if (childIdx == 0) "msg_$msgIdx" else null,
                            clickable = childIdx == 8,
                        )
                    }
                RawSemanticsNode(
                    id = parentId,
                    window = 0,
                    left = 0,
                    top = msgIdx * 100,
                    right = 1000,
                    bottom = msgIdx * 100 + 100,
                    tag = "message_card_$msgIdx",
                    children = children,
                )
            }
        val prunedWide = pruneSemanticsTree(messageNodes)
        val snapWide =
            UiSnapshot(
                width = 1080,
                height = 60_000,
                windows = listOf(activityWindow),
                roots = prunedWide,
            )
        assertEquals(5_000, snapWide.allNodes().size)
        val found = UiSelector(withinTag = "message_card_499", text = "part 8").find(snapWide)
        assertTrue(found.clickable)
        val mutatedWide =
            snapWide.copy(
                roots =
                    snapWide.roots.mapIndexed { idx, n ->
                        if (idx == 499) n.copy(text = "Updated") else n
                    },
            )
        val wideDiff = computeUiDiff(snapWide, mutatedWide)
        assertTrue(wideDiff.changed)
        assertEquals(1, wideDiff.mutated.size)

        // 2. 150-level deeply nested tree (alternating wrappers and kept nodes)
        var current =
            RawSemanticsNode(
                id = 10_000,
                window = 0,
                left = 10,
                top = 10,
                right = 500,
                bottom = 500,
                text = "Deep Leaf",
                clickable = true,
            )
        for (depth in 149 downTo 0) {
            current =
                RawSemanticsNode(
                    id = 10_000 + depth + 1,
                    window = 0,
                    left = 0,
                    top = 0,
                    right = 1080,
                    bottom = 2400,
                    tag = if (depth % 2 == 0) "level_$depth" else null,
                    children = listOf(current),
                )
        }
        val prunedDeep = pruneSemanticsTree(listOf(current))
        // 75 tagged wrappers (even depths 0,2,...,148) + 1 leaf = 76 kept nodes.
        val snapDeep =
            UiSnapshot(
                width = 1080,
                height = 2400,
                windows = listOf(activityWindow),
                roots = prunedDeep,
            )
        assertEquals(76, snapDeep.allNodes().size)
        assertEquals(10_000, UiSelector(text = "Deep Leaf").find(snapDeep).id)
        val trimmed = snapDeep.filterTree(maxDepth = 10)
        assertEquals(11, flattenUiNodes(trimmed).size)
    }
}
