package com.appevol.agentsterm.data

/** Maximum characters retained per text field before explicit truncation metadata is emitted. */
const val UI_TREE_MAX_TEXT_CHARS = 500

/**
 * One of the app's windows (the Activity, a dialog/bottom sheet, or a popup menu), bottom-most
 * first.
 */
data class UiWindow(
    val index: Int,
    /** "activity", "dialog" or "popup". */
    val type: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    /** True if this window takes the taps that land outside of it (a dialog or a focused popup). */
    val modal: Boolean,
) {
    fun toMap(): Map<String, Any?> =
        mapOf(
            "index" to index,
            "type" to type,
            "bounds" to listOf(left, top, right, bottom),
            "modal" to modal,
        )
}

/** Scroll position along a single axis, extracted from Compose `ScrollAxisRange`. */
data class UiScrollAxis(
    val value: Double,
    val max: Double,
    val reverse: Boolean = false,
) {
    fun toMap(): Map<String, Any?> = buildMap {
        put("value", value)
        put("max", max)
        if (reverse) put("reverse", true)
    }
}

/** Combined horizontal/vertical scroll state for a scrollable node. */
data class UiScrollInfo(
    val x: UiScrollAxis? = null,
    val y: UiScrollAxis? = null,
) {
    val isEmpty: Boolean
        get() = x == null && y == null

    fun toMap(): Map<String, Any?> = buildMap {
        x?.let { put("x", it.toMap()) }
        y?.let { put("y", it.toMap()) }
    }
}

data class UiCollectionInfo(val rows: Int, val cols: Int) {
    fun toMap(): Map<String, Any?> = mapOf("rows" to rows, "cols" to cols)
}

data class UiCollectionItemInfo(val row: Int, val col: Int) {
    fun toMap(): Map<String, Any?> = mapOf("row" to row, "col" to col)
}

data class UiProgressInfo(
    val current: Double? = null,
    val min: Double? = null,
    val max: Double? = null,
    val indeterminate: Boolean = false,
) {
    fun toMap(): Map<String, Any?> = buildMap {
        if (indeterminate) {
            put("indeterminate", true)
        } else {
            current?.let { put("current", it) }
            min?.let { put("min", it) }
            max?.let { put("max", it) }
        }
    }
}

data class UiImeState(val visible: Boolean, val heightPx: Int) {
    fun toMap(): Map<String, Any?> = mapOf("visible" to visible, "heightPx" to heightPx)
}

/** Lightweight screen/app context attached to the root of a [UiSnapshot]. */
data class UiHeaderMetadata(
    val screen: String? = null,
    val activeModal: String? = null,
    val drawerOpen: Boolean? = null,
    val selectedTabId: String? = null,
    val connectionState: String? = null,
    val ime: UiImeState? = null,
    val focusedNodeId: Int? = null,
)

/** One semantic element in the pruned hierarchical UI tree. */
data class UiNode(
    val id: Int,
    val window: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val kind: String? = null,
    val role: String? = null,
    val text: String? = null,
    /** Current content of a text field. Always null for password fields. */
    val value: String? = null,
    val description: String? = null,
    val stateDescription: String? = null,
    val error: String? = null,
    val paneTitle: String? = null,
    val tag: String? = null,
    val truncated: Boolean = false,
    val originalLength: Int? = null,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val selected: Boolean? = null,
    /** "on", "off" or "indeterminate" for switches and checkboxes. */
    val toggle: String? = null,
    val heading: Boolean = false,
    val password: Boolean = false,
    val scroll: UiScrollInfo? = null,
    val collection: UiCollectionInfo? = null,
    val collectionItem: UiCollectionItemInfo? = null,
    val progress: UiProgressInfo? = null,
    val children: List<UiNode> = emptyList(),
) {
    val centerX: Int
        get() = (left + right) / 2

    val centerY: Int
        get() = (top + bottom) / 2

    val area: Long
        get() = (right - left).toLong() * (bottom - top)

    val isInteractive: Boolean
        get() = clickable || longClickable || scrollable || editable

    /** Defense-in-depth: never expose [value] when [password] is true. */
    fun safeValue(): String? = if (password) null else value

    /**
     * Compact JSON form: null values, false flags, `enabled=true`, and empty children are omitted.
     */
    fun toMap(includeChildren: Boolean = true): Map<String, Any?> = buildMap {
        put("id", id)
        put("window", window)
        put("bounds", listOf(left, top, right, bottom))
        put("center", listOf(centerX, centerY))
        putNonNullEntries(
            "kind" to kind,
            "role" to role,
            "text" to text,
            "value" to safeValue(),
            "description" to description,
            "stateDescription" to stateDescription,
            "error" to error,
            "paneTitle" to paneTitle,
            "tag" to tag,
            "originalLength" to originalLength,
            "selected" to selected,
            "toggle" to toggle,
            "scroll" to scroll?.takeUnless { it.isEmpty }?.toMap(),
            "collection" to collection?.toMap(),
            "collectionItem" to collectionItem?.toMap(),
            "progress" to progress?.toMap(),
        )
        putTrueFlags(
            "truncated" to truncated,
            "clickable" to clickable,
            "longClickable" to longClickable,
            "scrollable" to scrollable,
            "editable" to editable,
            "focused" to focused,
            "heading" to heading,
            "password" to password,
        )
        if (!enabled) put("enabled", false)
        if (includeChildren && children.isNotEmpty()) {
            put("children", children.map { it.toMap(includeChildren = true) })
        }
    }

    /** Compact identity + label summary used in [UiDiff] added/removed entries. */
    fun toSummaryMap(): Map<String, Any?> = buildMap {
        put("id", id)
        put("window", window)
        putNonNullEntries(
            "kind" to kind,
            "role" to role,
            "tag" to tag,
            "text" to text,
            "value" to safeValue(),
            "description" to description,
            "stateDescription" to stateDescription,
            "error" to error,
            "selected" to selected,
            "toggle" to toggle,
        )
        if (!enabled) put("enabled", false)
    }

    private fun MutableMap<String, Any?>.putNonNullEntries(vararg entries: Pair<String, Any?>) {
        for ((key, entryValue) in entries) {
            if (entryValue != null) put(key, entryValue)
        }
    }

    private fun MutableMap<String, Any?>.putTrueFlags(vararg flags: Pair<String, Boolean>) {
        for ((key, isSet) in flags) {
            if (isSet) put(key, true)
        }
    }
}

/**
 * Computes `(activeWindow, obscuredWindows)` from [windows] (ordered bottom-most first).
 *
 * When a modal window is open, every lower-indexed window behind the top-most modal window is
 * considered obscured.
 */
fun computeWindowVisibility(windows: List<UiWindow>): Pair<Int?, List<Int>> {
    val topModal = windows.lastOrNull { it.modal }?.index
    val active = topModal ?: windows.lastOrNull()?.index
    val obscured =
        if (topModal != null) {
            windows.filter { it.index < topModal }.map { it.index }
        } else {
            emptyList()
        }
    return active to obscured
}

/** Iterative pre-order flatten of [roots] so arbitrarily deep trees never overflow the stack. */
fun flattenUiNodes(roots: List<UiNode>): List<UiNode> {
    if (roots.isEmpty()) return emptyList()
    val out = ArrayList<UiNode>(roots.size * 2)
    val stack = ArrayDeque<UiNode>(roots.size * 2)
    for (i in roots.lastIndex downTo 0) {
        stack.addLast(roots[i])
    }
    while (stack.isNotEmpty()) {
        val node = stack.removeLast()
        out.add(node)
        val kids = node.children
        for (i in kids.lastIndex downTo 0) {
            stack.addLast(kids[i])
        }
    }
    return out
}

/** Thrown when a [UiSelector] has invalid arguments or matches no on-screen node. */
class UiSelectorException(message: String) : IllegalArgumentException(message)

/** Picks nodes by ID, test tag, text, index, and/or descendant `--within` scope. */
data class UiSelector(
    val id: Int? = null,
    val tag: String? = null,
    val text: String? = null,
    val exact: Boolean = false,
    val index: Int? = null,
    val withinTag: String? = null,
    val withinId: Int? = null,
    val allWindows: Boolean = false,
) {
    val hasNodePredicate: Boolean
        get() = id != null || tag != null || text != null

    val hasWithinScope: Boolean
        get() = withinTag != null || withinId != null

    fun matches(node: UiNode): Boolean {
        if (id != null && node.id != id) return false
        if (tag != null && node.tag != tag) return false
        if (text != null) {
            val candidates =
                listOfNotNull(node.text, node.safeValue(), node.description, node.stateDescription)
            val hit =
                if (exact) {
                    candidates.any { it == text }
                } else {
                    candidates.any { it.contains(text, ignoreCase = true) }
                }
            if (!hit) return false
        }
        return true
    }

    fun matchesWithin(node: UiNode): Boolean {
        if (withinId != null && node.id != withinId) return false
        if (withinTag != null && node.tag != withinTag) return false
        return true
    }

    fun describe(): String =
        listOfNotNull(
                id?.let { "id @$it" },
                tag?.let { "tag '$it'" },
                text?.let { (if (exact) "exact text '" else "text '") + it + "'" },
                withinId?.let { "within id @$it" },
                withinTag?.let { "within tag '$it'" },
                index?.let { "index $it" },
            )
            .joinToString(", ")

    /**
     * Returns the [index]-th match (default first) within unobscured windows unless [allWindows].
     */
    fun find(snapshot: UiSnapshot): UiNode {
        val scopedRoots = snapshot.visibleRoots(allWindows = allWindows)
        val matches = collectMatches(scopedRoots)
        if (matches.isEmpty()) {
            throw notFoundException(snapshot)
        }
        val i = index ?: 0
        return matches.getOrNull(i)
            ?: throw UiSelectorException(
                "Only ${matches.size} element(s) match ${describe()}; index must be below ${matches.size}.",
            )
    }

    private fun collectMatches(scopedRoots: List<UiNode>): List<UiNode> {
        if (!hasWithinScope) {
            return flattenUiNodes(scopedRoots).filter(::matches)
        }
        val containers = flattenUiNodes(scopedRoots).filter(::matchesWithin)
        if (containers.isEmpty()) return emptyList()
        return if (hasNodePredicate) {
            flattenUiNodes(containers.flatMap { it.children }).filter(::matches)
        } else {
            containers
        }
    }

    private fun notFoundException(snapshot: UiSnapshot): UiSelectorException {
        val obscuredHint =
            if (!allWindows && snapshot.effectiveObscuredWindows.isNotEmpty()) {
                " Obscured background window(s) ${snapshot.effectiveObscuredWindows} were skipped; pass --all-windows to include them."
            } else {
                ""
            }
        return UiSelectorException(
            "No on-screen element matches ${describe()}. Run 'ui' to list what is on screen; " +
                "elements scrolled out of view are not listed (use 'scroll').$obscuredHint",
        )
    }

    companion object {
        /** Parses an integer node ID from either a JSON number or a string (`42` or `@42`). */
        fun parseNodeId(raw: Any?, fieldName: String): Int? =
            when (raw) {
                null -> null

                is Number -> raw.toInt()

                is String -> {
                    val trimmed = raw.trim()
                    if (trimmed.isEmpty()) {
                        null
                    } else {
                        val stripped = trimmed.removePrefix("@")
                        stripped.toIntOrNull()
                            ?: throw UiSelectorException(
                                "$fieldName must be an integer node id (e.g. 42 or @42), got '$raw'.",
                            )
                    }
                }

                else -> throw UiSelectorException("$fieldName must be an integer node id.")
            }

        /** Null when [args] names no element or `--within` scope. */
        fun fromArgs(args: Map<String, Any?>): UiSelector? {
            val id = parseNodeId(args["id"], "id")
            val tag = (args["tag"] as? String)?.takeIf { it.isNotEmpty() }
            val text = (args["text"] as? String)?.takeIf { it.isNotEmpty() }
            val withinTag = (args["withinTag"] as? String)?.takeIf { it.isNotEmpty() }
            val withinId = parseNodeId(args["withinId"], "withinId")
            if (listOf(id, tag, text, withinTag, withinId).all { it == null }) {
                return null
            }
            val index = (args["index"] as? Number)?.toInt()
            if (index != null && index < 0) {
                throw UiSelectorException("index must be 0 or greater.")
            }
            return UiSelector(
                id = id,
                tag = tag,
                text = text,
                exact = args["exact"] == true,
                index = index,
                withinTag = withinTag,
                withinId = withinId,
                allWindows = args["allWindows"] == true,
            )
        }
    }
}

/** Hierarchical snapshot of the app's on-screen UI tree and document header metadata. */
data class UiSnapshot(
    /** Size of the screenshot space. */
    val width: Int,
    val height: Int,
    val windows: List<UiWindow>,
    /** Top-most window roots first, each tree in Compose traversal order. */
    val roots: List<UiNode>,
    val header: UiHeaderMetadata = UiHeaderMetadata(),
    val activeWindow: Int? = null,
    val obscuredWindows: List<Int> = emptyList(),
) {
    val effectiveActiveWindow: Int?
        get() = activeWindow ?: computeWindowVisibility(windows).first

    val effectiveObscuredWindows: List<Int>
        get() =
            if (obscuredWindows.isNotEmpty() || activeWindow != null) {
                obscuredWindows
            } else {
                computeWindowVisibility(windows).second
            }

    /** Convenience pre-order flat view of all nodes in [roots]. */
    val nodes: List<UiNode>
        get() = allNodes(allWindows = true)

    /** Returns roots filtered to unobscured foreground windows unless [allWindows] is true. */
    fun visibleRoots(allWindows: Boolean = false): List<UiNode> {
        if (allWindows) return roots
        val obscured = effectiveObscuredWindows.toSet()
        if (obscured.isEmpty()) return roots
        return roots.filter { it.window !in obscured }
    }

    /**
     * Pre-order traversal of nodes in [roots] (or only visible roots when [allWindows] is false).
     */
    fun allNodes(allWindows: Boolean = true): List<UiNode> =
        flattenUiNodes(visibleRoots(allWindows = allWindows))

    fun effectiveFocusedNodeId(allWindows: Boolean = false): Int? =
        header.focusedNodeId ?: allNodes(allWindows = allWindows).firstOrNull { it.focused }?.id

    /**
     * Filters [roots] by visibility, selector (`within` + node predicate), interactiveOnly, and
     * maxDepth.
     */
    fun filterTree(
        selector: UiSelector? = null,
        interactiveOnly: Boolean = false,
        maxDepth: Int? = null,
        allWindows: Boolean = false,
    ): List<UiNode> {
        val includeAll = allWindows || selector?.allWindows == true
        val scoped = scopeRoots(visibleRoots(allWindows = includeAll), selector, interactiveOnly)
        val filtered = applyNodeFilter(scoped, selector, interactiveOnly)
        val indexed = applyIndexPick(filtered, selector?.index)
        return if (maxDepth != null) trimDepth(indexed, maxDepth) else indexed
    }

    private fun scopeRoots(
        visible: List<UiNode>,
        selector: UiSelector?,
        interactiveOnly: Boolean,
    ): List<UiNode> {
        if (selector == null || !selector.hasWithinScope) return visible
        val containers = flattenUiNodes(visible).filter(selector::matchesWithin)
        return if (selector.hasNodePredicate || interactiveOnly) {
            containers.flatMap { it.children }
        } else {
            containers
        }
    }

    private fun applyNodeFilter(
        scoped: List<UiNode>,
        selector: UiSelector?,
        interactiveOnly: Boolean,
    ): List<UiNode> {
        val hasNodePred = selector != null && selector.hasNodePredicate
        if (!hasNodePred && !interactiveOnly) return scoped
        return filterSubtrees(scoped) { node ->
            val selOk = !hasNodePred || selector.matches(node)
            selOk && (!interactiveOnly || node.isInteractive)
        }
    }

    private fun applyIndexPick(filtered: List<UiNode>, index: Int?): List<UiNode> {
        if (index == null) return filtered
        return listOfNotNull(flattenUiNodes(filtered).getOrNull(index))
    }

    /**
     * Canonical JSON representation:
     * - Default (`flat == false`): emits `roots` (nested tree) + `nodeCount`.
     * - Flat mode (`flat == true`): emits `nodes` (flat pre-order list without children) +
     *   `nodeCount`.
     */
    fun toMap(
        flat: Boolean = false,
        allWindows: Boolean = false,
        selector: UiSelector? = null,
        interactiveOnly: Boolean = false,
        maxDepth: Int? = null,
    ): Map<String, Any?> {
        val includeAll = allWindows || selector?.allWindows == true
        val filteredRoots =
            filterTree(
                selector = selector,
                interactiveOnly = interactiveOnly,
                maxDepth = maxDepth,
                allWindows = includeAll,
            )
        val flatNodes = flattenUiNodes(filteredRoots)
        val focusedId = effectiveFocusedNodeId(allWindows = includeAll)
        val obscured = if (includeAll) emptyList() else effectiveObscuredWindows
        return buildMap {
            put("width", width)
            put("height", height)
            header.screen?.let { put("screen", it) }
            header.activeModal?.let { put("activeModal", it) }
            header.drawerOpen?.let { put("drawerOpen", it) }
            header.selectedTabId?.let { put("selectedTabId", it) }
            header.connectionState?.let { put("connectionState", it) }
            header.ime?.let { put("ime", it.toMap()) }
            focusedId?.let { put("focusedNodeId", it) }
            effectiveActiveWindow?.let { put("activeWindow", it) }
            if (obscured.isNotEmpty()) put("obscuredWindows", obscured)
            put("windows", windows.map { it.toMap() })
            put("nodeCount", flatNodes.size)
            if (flat) {
                put("nodes", flatNodes.map { it.toMap(includeChildren = false) })
            } else {
                put("roots", filteredRoots.map { it.toMap(includeChildren = true) })
            }
        }
    }
}

private fun filterSubtrees(roots: List<UiNode>, predicate: (UiNode) -> Boolean): List<UiNode> {
    if (roots.isEmpty()) return emptyList()
    // Iterative post-order traversal to avoid stack overflow on deeply nested trees.
    val resultByNode = IdentityHashMapWrapper<UiNode, List<UiNode>>()
    val stack = ArrayDeque<Pair<UiNode, Boolean>>()
    pushReversed(stack, roots) { it to false }
    while (stack.isNotEmpty()) {
        val (node, visited) = stack.removeLast()
        if (!visited) {
            stack.addLast(node to true)
            pushReversed(stack, node.children) { it to false }
            continue
        }
        val keptChildren = mergeChildResults(node.children, resultByNode)
        resultByNode[node] =
            if (predicate(node)) {
                val updated =
                    if (keptChildren == node.children) node else node.copy(children = keptChildren)
                listOf(updated)
            } else {
                keptChildren
            }
    }
    return mergeChildResults(roots, resultByNode)
}

private fun <T, E> pushReversed(stack: ArrayDeque<E>, items: List<T>, wrap: (T) -> E) {
    for (i in items.lastIndex downTo 0) {
        stack.addLast(wrap(items[i]))
    }
}

private fun <K : Any> mergeChildResults(
    children: List<K>,
    resultByNode: IdentityHashMapWrapper<K, List<UiNode>>,
): List<UiNode> {
    if (children.isEmpty()) return emptyList()
    val merged = ArrayList<UiNode>()
    for (child in children) {
        resultByNode[child]?.let(merged::addAll)
    }
    return merged
}

private fun trimDepth(roots: List<UiNode>, maxDepth: Int): List<UiNode> {
    if (roots.isEmpty() || maxDepth < 0) return emptyList()
    val resultByNode = IdentityHashMapWrapper<UiNode, UiNode>()
    val stack = ArrayDeque<Triple<UiNode, Int, Boolean>>()
    pushReversed(stack, roots) { Triple(it, 0, false) }
    while (stack.isNotEmpty()) {
        val (node, depth, visited) = stack.removeLast()
        if (!visited) {
            stack.addLast(Triple(node, depth, true))
            if (depth < maxDepth) {
                pushReversed(stack, node.children) { Triple(it, depth + 1, false) }
            }
            continue
        }
        val trimmedChildren =
            if (depth >= maxDepth || node.children.isEmpty()) {
                emptyList()
            } else {
                node.children.mapNotNull { resultByNode[it] }
            }
        resultByNode[node] =
            if (trimmedChildren == node.children) node else node.copy(children = trimmedChildren)
    }
    return roots.mapNotNull { resultByNode[it] }
}

private class IdentityHashMapWrapper<K : Any, V> {
    private val delegate = java.util.IdentityHashMap<K, V>()

    operator fun get(key: K): V? = delegate[key]

    operator fun set(key: K, value: V) {
        delegate[key] = value
    }
}

/** Platform-free semantics node input for [pruneSemanticsTree] (unit-testable & benchmarkable). */
data class RawSemanticsNode(
    val id: Int,
    val window: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val role: String? = null,
    val text: String? = null,
    val value: String? = null,
    val description: String? = null,
    val stateDescription: String? = null,
    val error: String? = null,
    val paneTitle: String? = null,
    val tag: String? = null,
    val clickable: Boolean = false,
    val longClickable: Boolean = false,
    val scrollable: Boolean = false,
    val editable: Boolean = false,
    val focused: Boolean = false,
    val enabled: Boolean = true,
    val selected: Boolean? = null,
    val toggle: String? = null,
    val heading: Boolean = false,
    val password: Boolean = false,
    val isDialog: Boolean = false,
    val isPopup: Boolean = false,
    val hiddenFromAccessibility: Boolean = false,
    val isAndroidViewHost: Boolean = false,
    val scroll: UiScrollInfo? = null,
    val collection: UiCollectionInfo? = null,
    val collectionItem: UiCollectionItemInfo? = null,
    val progress: UiProgressInfo? = null,
    val children: List<RawSemanticsNode> = emptyList(),
)

/**
 * Pure-Kotlin post-order pruner and layout-wrapper collapser:
 * - Drops subtrees hidden from accessibility unless [includeHidden] is true.
 * - Clips bounds to the window rect (if supplied) and drops empty offscreen subtrees.
 * - Redacts password values, runs [sanitize] on all string fields, and caps strings at
 *   [maxTextChars] while recording `truncated = true` and `originalLength`.
 * - Collapses unnamed non-interactive layout wrappers by hoisting their kept children.
 */
fun pruneSemanticsTree(
    roots: List<RawSemanticsNode>,
    windowBoundsByIndex: Map<Int, IntArray> = emptyMap(),
    includeHidden: Boolean = false,
    maxTextChars: Int = UI_TREE_MAX_TEXT_CHARS,
    sanitize: (String) -> String = { it },
): List<UiNode> {
    if (roots.isEmpty()) return emptyList()
    val resultByNode = IdentityHashMapWrapper<RawSemanticsNode, List<UiNode>>()
    val stack = ArrayDeque<Pair<RawSemanticsNode, Boolean>>(roots.size * 4)
    pushVisibleRaw(stack, roots, includeHidden)
    while (stack.isNotEmpty()) {
        val (raw, visited) = stack.removeLast()
        if (!visited) {
            stack.addLast(raw to true)
            pushVisibleRaw(stack, raw.children, includeHidden)
            continue
        }
        val keptChildren = mergeChildResults(raw.children, resultByNode)
        resultByNode[raw] =
            pruneSingleNode(
                raw = raw,
                keptChildren = keptChildren,
                windowBounds = windowBoundsByIndex[raw.window],
                maxTextChars = maxTextChars,
                sanitize = sanitize,
            )
    }
    return mergeChildResults(roots, resultByNode)
}

private fun pushVisibleRaw(
    stack: ArrayDeque<Pair<RawSemanticsNode, Boolean>>,
    nodes: List<RawSemanticsNode>,
    includeHidden: Boolean,
) {
    for (i in nodes.lastIndex downTo 0) {
        val item = nodes[i]
        if (includeHidden || !item.hiddenFromAccessibility) {
            stack.addLast(item to false)
        }
    }
}

private class TextSanitizer(
    private val maxTextChars: Int,
    private val sanitize: (String) -> String,
) {
    var truncated: Boolean = false
        private set

    var originalLength: Int? = null
        private set

    fun clean(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val sanitized = sanitize(raw)
        if (sanitized.isBlank()) return null
        if (sanitized.length > maxTextChars) {
            truncated = true
            originalLength = maxOf(originalLength ?: 0, sanitized.length)
            return sanitized.take(maxTextChars)
        }
        return sanitized
    }
}

private data class ClippedRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val hasVisibleArea: Boolean
        get() = right > left && bottom > top
}

private fun clipBounds(raw: RawSemanticsNode, windowBounds: IntArray?): ClippedRect =
    if (windowBounds != null && windowBounds.size >= 4) {
        ClippedRect(
            left = maxOf(raw.left, windowBounds[0]),
            top = maxOf(raw.top, windowBounds[1]),
            right = minOf(raw.right, windowBounds[2]),
            bottom = minOf(raw.bottom, windowBounds[3]),
        )
    } else {
        ClippedRect(raw.left, raw.top, raw.right, raw.bottom)
    }

private data class CleanedFields(
    val text: String?,
    val value: String?,
    val description: String?,
    val stateDescription: String?,
    val error: String?,
    val paneTitle: String?,
    val tag: String?,
    val scroll: UiScrollInfo?,
    val truncated: Boolean,
    val originalLength: Int?,
) {
    fun hasContent(progress: UiProgressInfo?): Boolean =
        listOf(text, value, description, stateDescription, error, progress).any { it != null }

    fun hasLabelOrTag(progress: UiProgressInfo?): Boolean =
        hasContent(progress) || tag != null || paneTitle != null
}

private fun cleanRawFields(
    raw: RawSemanticsNode,
    maxTextChars: Int,
    sanitize: (String) -> String,
): CleanedFields {
    val cleaner = TextSanitizer(maxTextChars, sanitize)
    return CleanedFields(
        text = cleaner.clean(raw.text),
        value = if (raw.password) null else cleaner.clean(raw.value),
        description = cleaner.clean(raw.description),
        stateDescription = cleaner.clean(raw.stateDescription),
        error = cleaner.clean(raw.error),
        paneTitle = cleaner.clean(raw.paneTitle),
        tag = raw.tag?.takeIf { it.isNotBlank() },
        scroll = raw.scroll?.takeUnless { it.isEmpty },
        truncated = cleaner.truncated,
        originalLength = cleaner.originalLength,
    )
}

private fun shouldKeepRawNode(raw: RawSemanticsNode, fields: CleanedFields): Boolean =
    fields.hasContent(raw.progress) ||
        raw.isAndroidViewHost ||
        hasInteractiveOrState(raw, fields) ||
        hasLandmark(raw, fields)

private fun hasInteractiveOrState(raw: RawSemanticsNode, fields: CleanedFields): Boolean =
    raw.clickable ||
        raw.longClickable ||
        raw.scrollable ||
        raw.editable ||
        raw.focused ||
        raw.toggle != null ||
        raw.selected != null ||
        (!raw.enabled && fields.hasLabelOrTag(raw.progress))

private fun hasLandmark(raw: RawSemanticsNode, fields: CleanedFields): Boolean =
    fields.tag != null ||
        raw.role != null ||
        raw.heading ||
        fields.paneTitle != null ||
        raw.isDialog ||
        raw.isPopup ||
        raw.collection != null ||
        fields.scroll != null

private fun pruneSingleNode(
    raw: RawSemanticsNode,
    keptChildren: List<UiNode>,
    windowBounds: IntArray?,
    maxTextChars: Int,
    sanitize: (String) -> String,
): List<UiNode> {
    val clipped = clipBounds(raw, windowBounds)
    if (!clipped.hasVisibleArea) return keptChildren
    val fields = cleanRawFields(raw, maxTextChars, sanitize)
    if (!shouldKeepRawNode(raw, fields)) return keptChildren
    val kind =
        inferUiNodeKind(
            raw = raw,
            tag = fields.tag,
            text = fields.text,
            description = fields.description,
            paneTitle = fields.paneTitle,
            hasChildren = keptChildren.isNotEmpty(),
        )
    return listOf(
        UiNode(
            id = raw.id,
            window = raw.window,
            left = clipped.left,
            top = clipped.top,
            right = clipped.right,
            bottom = clipped.bottom,
            kind = kind,
            role = raw.role,
            text = fields.text,
            value = fields.value,
            description = fields.description,
            stateDescription = fields.stateDescription,
            error = fields.error,
            paneTitle = fields.paneTitle,
            tag = fields.tag,
            truncated = fields.truncated,
            originalLength = fields.originalLength,
            clickable = raw.clickable,
            longClickable = raw.longClickable,
            scrollable = raw.scrollable,
            editable = raw.editable,
            focused = raw.focused,
            enabled = raw.enabled,
            selected = raw.selected,
            toggle = raw.toggle,
            heading = raw.heading,
            password = raw.password,
            scroll = fields.scroll,
            collection = raw.collection,
            collectionItem = raw.collectionItem,
            progress = raw.progress,
            children = keptChildren,
        ),
    )
}

private fun inferUiNodeKind(
    raw: RawSemanticsNode,
    tag: String?,
    text: String?,
    description: String?,
    paneTitle: String?,
    hasChildren: Boolean,
): String =
    when {
        raw.isDialog -> "dialog"
        raw.isPopup -> "popup"
        tag == "pty_terminal_input" -> "terminal"
        raw.isAndroidViewHost && tag?.contains("webview", ignoreCase = true) == true -> "webview"
        raw.editable -> "textfield"
        raw.heading -> "heading"
        raw.role != null -> raw.role.lowercase()
        raw.collection != null || raw.scrollable -> "list"
        paneTitle != null || (tag != null && hasChildren) -> "region"
        raw.clickable || raw.longClickable -> "button"
        text != null || description != null -> "text"
        else -> "region"
    }

/** One before/after field transition in [UiDiff]. */
data class UiFieldChange(val before: Any?, val after: Any?) {
    fun toMap(): Map<String, Any?> = mapOf("before" to before, "after" to after)
}

/** One mutated node entry in [UiDiff]. */
data class UiNodeMutation(
    val id: Int,
    val window: Int,
    val tag: String?,
    val kind: String?,
    val changes: Map<String, UiFieldChange>,
) {
    fun toMap(): Map<String, Any?> = buildMap {
        put("id", id)
        put("window", window)
        tag?.let { put("tag", it) }
        kind?.let { put("kind", it) }
        put("changes", changes.mapValues { it.value.toMap() })
    }
}

/** Pure-Kotlin structural diff between two [UiSnapshot] instances. */
data class UiDiff(
    val headerChanges: Map<String, UiFieldChange>,
    val windowsAdded: List<UiWindow>,
    val windowsRemoved: List<UiWindow>,
    val added: List<UiNode>,
    val removed: List<UiNode>,
    val mutated: List<UiNodeMutation>,
) {
    val changed: Boolean
        get() =
            headerChanges.isNotEmpty() ||
                windowsAdded.isNotEmpty() ||
                windowsRemoved.isNotEmpty() ||
                added.isNotEmpty() ||
                removed.isNotEmpty() ||
                mutated.isNotEmpty()

    fun toMap(): Map<String, Any?> =
        mapOf(
            "changed" to changed,
            "headerChanges" to headerChanges.mapValues { it.value.toMap() },
            "windowsAdded" to windowsAdded.map { it.toMap() },
            "windowsRemoved" to windowsRemoved.map { it.toMap() },
            "added" to added.map { it.toSummaryMap() },
            "removed" to removed.map { it.toSummaryMap() },
            "mutated" to mutated.map { it.toMap() },
        )
}

/**
 * Computes a structural diff between [before] and [after] without ever exposing password values.
 */
fun computeUiDiff(before: UiSnapshot, after: UiSnapshot, allWindows: Boolean = false): UiDiff {
    val headerChanges = diffHeaders(before, after, allWindows)
    val (windowsAdded, windowsRemoved) = diffWindows(before.windows, after.windows)
    val beforeNodes = before.allNodes(allWindows = allWindows)
    val afterNodes = after.allNodes(allWindows = allWindows)
    val beforeById = beforeNodes.associateBy { it.id }
    val afterById = afterNodes.associateBy { it.id }
    val added = afterNodes.filter { it.id !in beforeById }
    val removed = beforeNodes.filter { it.id !in afterById }
    val mutated = collectNodeMutations(beforeById, afterNodes)
    return UiDiff(
        headerChanges = headerChanges,
        windowsAdded = windowsAdded,
        windowsRemoved = windowsRemoved,
        added = added,
        removed = removed,
        mutated = mutated,
    )
}

private fun diffHeaders(
    before: UiSnapshot,
    after: UiSnapshot,
    allWindows: Boolean,
): Map<String, UiFieldChange> {
    val headerChanges = LinkedHashMap<String, UiFieldChange>()
    fun compareHeader(name: String, b: Any?, a: Any?) {
        if (b != a) headerChanges[name] = UiFieldChange(b, a)
    }
    compareHeader("screen", before.header.screen, after.header.screen)
    compareHeader("activeModal", before.header.activeModal, after.header.activeModal)
    compareHeader("drawerOpen", before.header.drawerOpen, after.header.drawerOpen)
    compareHeader("imeVisible", before.header.ime?.visible, after.header.ime?.visible)
    compareHeader(
        "focusedNodeId",
        before.effectiveFocusedNodeId(allWindows),
        after.effectiveFocusedNodeId(allWindows),
    )
    compareHeader("activeWindow", before.effectiveActiveWindow, after.effectiveActiveWindow)
    return headerChanges
}

private fun diffWindows(
    before: List<UiWindow>,
    after: List<UiWindow>,
): Pair<List<UiWindow>, List<UiWindow>> {
    val beforeMap = before.associateBy { it.index }
    val afterMap = after.associateBy { it.index }
    val added = after.filter { w ->
        val prev = beforeMap[w.index]
        prev == null || prev.type != w.type || prev.modal != w.modal
    }
    val removed = before.filter { w ->
        val next = afterMap[w.index]
        next == null || next.type != w.type || next.modal != w.modal
    }
    return added to removed
}

private fun collectNodeMutations(
    beforeById: Map<Int, UiNode>,
    afterNodes: List<UiNode>,
): List<UiNodeMutation> {
    val mutated = ArrayList<UiNodeMutation>()
    for (afterNode in afterNodes) {
        val beforeNode = beforeById[afterNode.id] ?: continue
        val changes = diffNodeFields(beforeNode, afterNode)
        if (changes.isNotEmpty()) {
            mutated +=
                UiNodeMutation(
                    id = afterNode.id,
                    window = afterNode.window,
                    tag = afterNode.tag ?: beforeNode.tag,
                    kind = afterNode.kind ?: beforeNode.kind,
                    changes = changes,
                )
        }
    }
    return mutated
}

private fun diffNodeFields(before: UiNode, after: UiNode): Map<String, UiFieldChange> {
    val changes = LinkedHashMap<String, UiFieldChange>()
    fun cmp(name: String, b: Any?, a: Any?) {
        if (b != a) changes[name] = UiFieldChange(b, a)
    }
    cmp("text", before.text, after.text)
    cmp("value", before.safeValue(), after.safeValue())
    cmp("description", before.description, after.description)
    cmp("stateDescription", before.stateDescription, after.stateDescription)
    cmp("error", before.error, after.error)
    cmp("selected", before.selected, after.selected)
    cmp("toggle", before.toggle, after.toggle)
    cmp("enabled", before.enabled, after.enabled)
    cmp("focused", before.focused, after.focused)
    cmp(
        "scroll",
        before.scroll?.takeUnless { it.isEmpty }?.toMap(),
        after.scroll?.takeUnless { it.isEmpty }?.toMap(),
    )
    return changes
}

/** Parsed key or modifier chord for the `key` control command. */
data class UiKeyChord(
    val key: String,
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
) {
    val hasModifiers: Boolean
        get() = ctrl || alt || shift

    val canonical: String
        get() = buildString {
            if (ctrl) append("ctrl+")
            if (alt) append("alt+")
            if (shift) append("shift+")
            append(key)
        }

    companion object {
        val NAMED_KEYS: Set<String> =
            linkedSetOf(
                "back",
                "enter",
                "tab",
                "esc",
                "backspace",
                "delete",
                "space",
                "up",
                "down",
                "left",
                "right",
                "home",
                "end",
                "pgup",
                "pgdn",
            )

        private val KEY_ALIASES: Map<String, String> =
            mapOf(
                "return" to "enter",
                "escape" to "esc",
                "del" to "delete",
                "pageup" to "pgup",
                "pagedown" to "pgdn",
            )

        /**
         * Parses a named key (`back`, `enter`, `tab`, `esc`, `backspace`, `delete`, `space`, `up`,
         * `down`, `left`, `right`, `home`, `end`, `pgup`, `pgdn`) or a modifier chord (`ctrl+<k>`,
         * `alt+<k>`, `shift+<k>` where `<k>` is a single ASCII letter/digit or a named key other
         * than `back`). Returns null for invalid input.
         */
        fun parse(raw: String): UiKeyChord? {
            val trimmed = raw.trim().lowercase()
            if (trimmed.isEmpty()) return null
            val parts = trimmed.split('+')
            if (parts.any { it.isEmpty() }) return null
            val mods = parseModifiers(parts.subList(0, parts.lastIndex)) ?: return null
            val normalizedKey = KEY_ALIASES[parts.last()] ?: parts.last()
            val hasMods = mods.first || mods.second || mods.third
            if (!isValidChordKey(normalizedKey, hasMods)) return null
            return UiKeyChord(
                key = normalizedKey,
                ctrl = mods.first,
                alt = mods.second,
                shift = mods.third,
            )
        }

        private fun parseModifiers(tokens: List<String>): Triple<Boolean, Boolean, Boolean>? {
            var ctrl = false
            var alt = false
            var shift = false
            for (token in tokens) {
                when (token) {
                    "ctrl" -> if (ctrl) return null else ctrl = true
                    "alt" -> if (alt) return null else alt = true
                    "shift" -> if (shift) return null else shift = true
                    else -> return null
                }
            }
            return Triple(ctrl, alt, shift)
        }

        private fun isValidChordKey(key: String, hasMods: Boolean): Boolean =
            when {
                key == "back" -> !hasMods
                key in NAMED_KEYS -> true
                key.length == 1 -> hasMods && (key[0] in 'a'..'z' || key[0] in '0'..'9')
                else -> false
            }
    }
}
