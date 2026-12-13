package com.appevol.agentsterm.debug

import com.appevol.agentsterm.data.UiCollectionInfo as DataUiCollectionInfo
import com.appevol.agentsterm.data.UiCollectionItemInfo as DataUiCollectionItemInfo
import com.appevol.agentsterm.data.UiDiff as DataUiDiff
import com.appevol.agentsterm.data.UiHeaderMetadata as DataUiHeaderMetadata
import com.appevol.agentsterm.data.UiImeState as DataUiImeState
import com.appevol.agentsterm.data.UiKeyChord as DataUiKeyChord
import com.appevol.agentsterm.data.UiNode as DataUiNode
import com.appevol.agentsterm.data.UiProgressInfo as DataUiProgressInfo
import com.appevol.agentsterm.data.UiScrollAxis as DataUiScrollAxis
import com.appevol.agentsterm.data.UiScrollInfo as DataUiScrollInfo
import com.appevol.agentsterm.data.UiSelector as DataUiSelector
import com.appevol.agentsterm.data.UiSelectorException
import com.appevol.agentsterm.data.UiSnapshot as DataUiSnapshot
import com.appevol.agentsterm.data.UiWindow as DataUiWindow
import com.appevol.agentsterm.data.computeUiDiff
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/**
 * Remote UI control: lets agents on the VM read the on-screen hierarchical UI tree and drive the
 * app with taps, swipes, text entry, and key chords, so they can act as QA testers without repeated
 * screenshots.
 *
 * Every coordinate crossing the wire is in **screenshot pixels**: the space of the PNG returned by
 * the `screenshot` command (the app window, downscaled to at most [SCREENSHOT_MAX_WIDTH] wide).
 *
 * Pure UI tree data structures live in `:core-data` (`UiTree.kt`) and are re-exported here so
 * existing callers in `debug` and tests keep working seamlessly.
 */
const val SCREENSHOT_MAX_WIDTH = 1080

/** Factor from window pixels to screenshot pixels for a window [windowWidth] pixels wide. */
fun screenshotScale(windowWidth: Int): Float =
    if (windowWidth > SCREENSHOT_MAX_WIDTH) SCREENSHOT_MAX_WIDTH.toFloat() / windowWidth else 1f

typealias UiWindow = DataUiWindow

typealias UiScrollAxis = DataUiScrollAxis

typealias UiScrollInfo = DataUiScrollInfo

typealias UiCollectionInfo = DataUiCollectionInfo

typealias UiCollectionItemInfo = DataUiCollectionItemInfo

typealias UiProgressInfo = DataUiProgressInfo

typealias UiImeState = DataUiImeState

typealias UiHeaderMetadata = DataUiHeaderMetadata

typealias UiNode = DataUiNode

typealias UiSnapshot = DataUiSnapshot

typealias UiSelector = DataUiSelector

typealias UiDiff = DataUiDiff

typealias UiKeyChord = DataUiKeyChord

/** What actually happened on a Back press. */
enum class BackOutcome {
    KEYBOARD_HIDDEN,
    DISMISSED,
    NAVIGATED,
    NO_EFFECT,
}

/** The Android side of UI control. Coordinates are screenshot pixels. */
interface AppUiDriver {
    /** Throws [AppStateCommandException] when the app is not on screen. */
    suspend fun snapshot(): UiSnapshot

    /**
     * Snapshot with explicit traversal options. Default delegates to [snapshot] so lightweight test
     * fakes only need to implement the zero-argument overload.
     */
    suspend fun snapshot(
        unmerged: Boolean,
        includeHidden: Boolean,
        allWindows: Boolean,
    ): UiSnapshot = snapshot()

    /**
     * One finger stroke: down at (x1, y1), move to (x2, y2) over [durationMs], rest there for
     * [holdMs] (so a swipe does not fling), then up. A tap is a stroke that does not move. Returns
     * the window that received it.
     */
    suspend fun stroke(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long, holdMs: Long): UiWindow

    /** Replaces ([replace]) or inserts at the cursor the text of the editable node [nodeId]. */
    suspend fun setText(nodeId: Int, text: String, replace: Boolean)

    /**
     * Delivers text to a focused non-Compose Android `View` text editor (such as an interactive PTY
     * terminal input view) via its `InputConnection`.
     */
    suspend fun setFocusedViewText(text: String, replace: Boolean) {
        throw AppStateCommandException(
            "No text field has focus. Tap one first, or name it with tag, id, or field.",
        )
    }

    /** Runs the keyboard action (Send, Done, Search…) of the text field [nodeId]. */
    suspend fun imeAction(nodeId: Int)

    /**
     * Dispatches a named key or modifier chord (e.g. `tab`, `esc`, `ctrl+c`) to the focused view.
     */
    suspend fun sendKey(chord: UiKeyChord) {
        throw AppStateCommandException(
            "Key '${chord.canonical}' is not supported by this UI driver.",
        )
    }

    suspend fun pressBack(): BackOutcome
}

/**
 * Turns `ui` / `tap` / `long_press` / `swipe` / `scroll` / `type` / `key` commands into
 * [AppUiDriver] calls. [onControl] runs before every command that changes something.
 */
class AppUiController(
    private val driver: AppUiDriver,
    private val onControl: (command: String) -> Unit = {},
    private val delayFn: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun handle(command: String, args: Map<String, Any?>): Map<String, Any?> {
        if (command in CONTROL_COMMANDS) onControl(command)
        return when (command) {
            "ui" -> ui(args)

            "tap" -> press(args, durationMs = TAP_MS, action = "tap")

            "long_press" ->
                press(
                    args,
                    durationMs =
                        args.longArg("durationMs", DEFAULT_LONG_PRESS_MS).coerceIn(300L, 5_000L),
                    action = "long_press",
                )

            "swipe" -> swipe(args)

            "scroll" -> scroll(args)

            "type" -> type(args)

            "key" -> key(args)

            else -> throw AppStateCommandException("Unknown UI command '$command'.")
        }
    }

    private suspend fun ui(args: Map<String, Any?>): Map<String, Any?> {
        val unmerged = args["unmerged"] == true
        val includeHidden = args["includeHidden"] == true
        val allWindows = args["allWindows"] == true
        val flat = args["flat"] == true
        val interactiveOnly = args["interactiveOnly"] == true
        val maxDepth =
            args.intArgOrNull("maxDepth")?.also {
                if (it < 0) throw AppStateCommandException("maxDepth must be 0 or greater.")
            }
        val selector = parseSelector(args)
        val snap =
            driver.snapshot(
                unmerged = unmerged,
                includeHidden = includeHidden,
                allWindows = allWindows,
            )
        return snap.toMap(
            flat = flat,
            allWindows = allWindows,
            selector = selector,
            interactiveOnly = interactiveOnly,
            maxDepth = maxDepth,
        )
    }

    private suspend fun press(
        args: Map<String, Any?>,
        durationMs: Long,
        action: String,
    ): Map<String, Any?> {
        val afterSpec = parseAfterSpec(args)
        val allWindows = args["allWindows"] == true
        val snap = driver.snapshot(unmerged = false, includeHidden = false, allWindows = allWindows)
        val selector = parseSelector(args)
        val node = selector?.let { findNode(it, snap) }
        if (node != null && !node.enabled) {
            throw AppStateCommandException(
                "The element matching ${selector.describe()} is disabled.",
            )
        }
        val (x, y) =
            if (node != null) {
                node.centerX to node.centerY
            } else {
                val px = args.intArgOrNull("x")
                val py = args.intArgOrNull("y")
                if (px == null || py == null) {
                    throw AppStateCommandException(
                        "$action needs a target: x and y (screenshot pixels), id, tag, or text.",
                    )
                }
                px to py
            }
        requireOnScreen(snap, x, y)
        val window = driver.stroke(x, y, x, y, durationMs = durationMs, holdMs = 0L)
        val result = buildMap {
            put("action", action)
            put("x", x)
            put("y", y)
            put("window", window.toMap())
            node?.let { put("node", it.toMap(includeChildren = false)) }
        }
        return attachPostAction(result, snap, afterSpec, allWindows)
    }

    private data class StrokeSegment(val x1: Int, val y1: Int, val x2: Int, val y2: Int)

    private suspend fun swipe(args: Map<String, Any?>): Map<String, Any?> {
        val afterSpec = parseAfterSpec(args)
        val allWindows = args["allWindows"] == true
        val snap = driver.snapshot(unmerged = false, includeHidden = false, allWindows = allWindows)
        val coords =
            listOf("x1", "y1", "x2", "y2").map {
                args.intArgOrNull(it)
                    ?: throw AppStateCommandException(
                        "swipe needs x1, y1, x2 and y2 (screenshot pixels).",
                    )
            }
        val segment = StrokeSegment(coords[0], coords[1], coords[2], coords[3])
        requireOnScreen(snap, segment.x1, segment.y1)
        requireOnScreen(snap, segment.x2, segment.y2)
        val durationMs = args.longArg("durationMs", DEFAULT_SWIPE_MS).coerceIn(50L, 10_000L)
        val holdMs = args.longArg("holdMs", 0L).coerceIn(0L, 5_000L)
        val window =
            driver.stroke(
                segment.x1,
                segment.y1,
                segment.x2,
                segment.y2,
                durationMs = durationMs,
                holdMs = holdMs,
            )
        val result =
            mapOf(
                "action" to "swipe",
                "from" to listOf(segment.x1, segment.y1),
                "to" to listOf(segment.x2, segment.y2),
                "durationMs" to durationMs,
                "holdMs" to holdMs,
                "window" to window.toMap(),
            )
        return attachPostAction(result, snap, afterSpec, allWindows)
    }

    /**
     * Scrolls a list by dragging it (no fling, so the distance is predictable). `direction` names
     * the content to reveal: "down" shows what is further down, i.e. the finger moves up.
     */
    private suspend fun scroll(args: Map<String, Any?>): Map<String, Any?> {
        val afterSpec = parseAfterSpec(args)
        val allWindows = args["allWindows"] == true
        val snap = driver.snapshot(unmerged = false, includeHidden = false, allWindows = allWindows)
        val direction = parseScrollDirection(args)
        val amount =
            ((args["amount"] as? Number)?.toDouble() ?: DEFAULT_SCROLL_AMOUNT).coerceIn(0.05, 0.9)
        val container = resolveScrollContainer(snap, parseSelector(args), allWindows)
        val segment = computeScrollSegment(snap, container, direction, amount)
        val window =
            driver.stroke(
                segment.x1,
                segment.y1,
                segment.x2,
                segment.y2,
                durationMs = SCROLL_DRAG_MS,
                holdMs = SCROLL_HOLD_MS,
            )
        val result = buildMap {
            put("action", "scroll")
            put("direction", direction)
            put("from", listOf(segment.x1, segment.y1))
            put("to", listOf(segment.x2, segment.y2))
            put("window", window.toMap())
            container?.let { put("node", it.toMap(includeChildren = false)) }
        }
        return attachPostAction(result, snap, afterSpec, allWindows)
    }

    private fun parseScrollDirection(args: Map<String, Any?>): String {
        val direction = (args["direction"] as? String)?.lowercase() ?: "down"
        if (direction !in DIRECTIONS) {
            throw AppStateCommandException(
                "direction must be one of ${DIRECTIONS.joinToString(", ")}.",
            )
        }
        return direction
    }

    private fun resolveScrollContainer(
        snap: UiSnapshot,
        selector: UiSelector?,
        allWindows: Boolean,
    ): UiNode? {
        if (selector != null) return findNode(selector, snap)
        val visibleNodes = snap.allNodes(allWindows = allWindows)
        val top = snap.effectiveActiveWindow ?: snap.windows.lastOrNull()?.index
        return visibleNodes.filter { it.scrollable && it.window == top }.maxByOrNull { it.area }
            ?: visibleNodes.filter { it.scrollable }.maxByOrNull { it.area }
    }

    private fun computeScrollSegment(
        snap: UiSnapshot,
        container: UiNode?,
        direction: String,
        amount: Double,
    ): StrokeSegment {
        val left = container?.left ?: 0
        val topEdge = container?.top ?: 0
        val right = container?.right ?: snap.width
        val bottom = container?.bottom ?: snap.height
        val cx = (left + right) / 2
        val cy = (topEdge + bottom) / 2
        val dx = ((right - left) * amount / 2).roundToInt()
        val dy = ((bottom - topEdge) * amount / 2).roundToInt()
        return when (direction) {
            "down" -> StrokeSegment(cx, cy + dy, cx, cy - dy)
            "up" -> StrokeSegment(cx, cy - dy, cx, cy + dy)
            "right" -> StrokeSegment(cx + dx, cy, cx - dx, cy)
            else -> StrokeSegment(cx - dx, cy, cx + dx, cy)
        }
    }

    private sealed interface TypeTarget {
        data class ComposeNode(val node: UiNode) : TypeTarget

        data class FocusedView(val node: UiNode?) : TypeTarget
    }

    private fun resolveTypeTarget(
        snap: UiSnapshot,
        selector: UiSelector?,
        allWindows: Boolean,
    ): TypeTarget =
        if (selector != null) {
            resolveExplicitTypeTarget(snap, selector, allWindows)
        } else {
            resolveImplicitTypeTarget(snap, allWindows)
        }

    private fun resolveExplicitTypeTarget(
        snap: UiSnapshot,
        selector: UiSelector,
        allWindows: Boolean,
    ): TypeTarget {
        val isDirectPtyTag =
            selector.tag == PTY_TERMINAL_INPUT_TAG && selector.id == null && selector.text == null
        if (isDirectPtyTag && !selector.hasWithinScope) {
            val ptyNode =
                snap.allNodes(allWindows = allWindows).firstOrNull {
                    it.tag == PTY_TERMINAL_INPUT_TAG
                }
            return TypeTarget.FocusedView(ptyNode)
        }
        val node = findNode(selector, snap)
        if (node.tag == PTY_TERMINAL_INPUT_TAG) {
            return TypeTarget.FocusedView(node)
        }
        validateEditableNode(node, selector)
        return TypeTarget.ComposeNode(node)
    }

    private fun resolveImplicitTypeTarget(snap: UiSnapshot, allWindows: Boolean): TypeTarget {
        val visibleNodes = snap.allNodes(allWindows = allWindows)
        val focusedPty = visibleNodes.firstOrNull { it.focused && it.tag == PTY_TERMINAL_INPUT_TAG }
        if (focusedPty != null) {
            return TypeTarget.FocusedView(focusedPty)
        }
        val composeEditable = visibleNodes.filter {
            it.editable && it.tag != PTY_TERMINAL_INPUT_TAG
        }
        val chosen = composeEditable.firstOrNull { it.focused } ?: composeEditable.singleOrNull()
        if (chosen != null) {
            validateEditableNode(chosen, selector = null)
            return TypeTarget.ComposeNode(chosen)
        }
        if (composeEditable.size > 1) {
            throw AppStateCommandException(
                "No text field has focus. Tap one first, or name it with tag, id, or field.",
            )
        }
        val ptyNode = visibleNodes.firstOrNull { it.tag == PTY_TERMINAL_INPUT_TAG }
        return TypeTarget.FocusedView(ptyNode)
    }

    private fun validateEditableNode(node: UiNode, selector: UiSelector?) {
        if (!node.editable) {
            throw AppStateCommandException(
                "The element matching ${selector?.describe()} is not a text field.",
            )
        }
        if (!node.enabled) throw AppStateCommandException("That text field is disabled.")
    }

    private suspend fun type(args: Map<String, Any?>): Map<String, Any?> {
        val afterSpec = parseAfterSpec(args)
        // "text" is the text to enter here, so the field is picked by id, tag, or "field" (its
        // label/content).
        val text =
            args["text"] as? String
                ?: throw AppStateCommandException("type needs 'text': the text to enter.")
        val allWindows = args["allWindows"] == true
        val snap = driver.snapshot(unmerged = false, includeHidden = false, allWindows = allWindows)
        val selector =
            parseSelector(
                mapOf(
                    "id" to args["id"],
                    "tag" to args["tag"],
                    "text" to args["field"],
                    "exact" to args["exact"],
                    "index" to args["index"],
                    "withinTag" to args["withinTag"],
                    "withinId" to args["withinId"],
                    "allWindows" to args["allWindows"],
                ),
            )
        val target = resolveTypeTarget(snap, selector, allWindows)
        val replace = args["replace"] == true
        val submit = args["submit"] == true
        val matchedNode: UiNode? =
            when (target) {
                is TypeTarget.ComposeNode -> {
                    driver.setText(target.node.id, text, replace = replace)
                    if (submit) driver.imeAction(target.node.id)
                    target.node
                }

                is TypeTarget.FocusedView -> {
                    driver.setFocusedViewText(text, replace = replace)
                    if (submit) driver.sendKey(UiKeyChord("enter"))
                    target.node
                }
            }
        val result = buildMap {
            put("action", "type")
            put("chars", text.length)
            put("replace", replace)
            put("submitted", submit)
            matchedNode?.let { put("node", it.toMap(includeChildren = false)) }
        }
        return attachPostAction(result, snap, afterSpec, allWindows)
    }

    private suspend fun key(args: Map<String, Any?>): Map<String, Any?> {
        val afterSpec = parseAfterSpec(args)
        val rawKey = (args["key"] as? String)?.trim().orEmpty()
        val chord =
            UiKeyChord.parse(rawKey)
                ?: throw AppStateCommandException(
                    "Unknown key '$rawKey'. Supported: ${KEYS.joinToString(", ")}, or ctrl+/alt+/shift+ chords.",
                )
        val allWindows = args["allWindows"] == true
        val preSnap =
            if (afterSpec?.mode == AFTER_DIFF || (chord.key == "enter" && !chord.hasModifiers)) {
                driver.snapshot(unmerged = false, includeHidden = false, allWindows = allWindows)
            } else {
                null
            }
        val result: Map<String, Any?> =
            when {
                chord.key == "back" && !chord.hasModifiers ->
                    mapOf(
                        "action" to "key",
                        "key" to "back",
                        "outcome" to driver.pressBack().name.lowercase(),
                    )

                chord.key == "enter" && !chord.hasModifiers -> {
                    val snap = requireNotNull(preSnap)
                    val focusedCompose =
                        snap.allNodes(allWindows = allWindows).firstOrNull {
                            it.editable && it.focused && it.tag != PTY_TERMINAL_INPUT_TAG
                        }
                    if (focusedCompose != null) {
                        driver.imeAction(focusedCompose.id)
                        mapOf(
                            "action" to "key",
                            "key" to "enter",
                            "node" to focusedCompose.toMap(includeChildren = false),
                        )
                    } else {
                        driver.sendKey(chord)
                        mapOf("action" to "key", "key" to "enter")
                    }
                }

                else -> {
                    driver.sendKey(chord)
                    mapOf("action" to "key", "key" to chord.canonical)
                }
            }
        return attachPostAction(result, preSnap, afterSpec, allWindows)
    }

    private data class AfterSpec(val mode: String, val settleMs: Long)

    private fun parseAfterSpec(args: Map<String, Any?>): AfterSpec? {
        val raw =
            (args["after"] as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
                ?: return null
        if (raw != AFTER_UI && raw != AFTER_DIFF) {
            throw AppStateCommandException("after must be '$AFTER_UI' or '$AFTER_DIFF'.")
        }
        val settleMs = args.longArg("settleMs", DEFAULT_SETTLE_MS).coerceIn(0L, MAX_SETTLE_MS)
        return AfterSpec(mode = raw, settleMs = settleMs)
    }

    private suspend fun attachPostAction(
        base: Map<String, Any?>,
        preSnap: UiSnapshot?,
        afterSpec: AfterSpec?,
        allWindows: Boolean,
    ): Map<String, Any?> {
        if (afterSpec == null) return base
        if (afterSpec.settleMs > 0L) delayFn(afterSpec.settleMs)
        val postSnap =
            driver.snapshot(unmerged = false, includeHidden = false, allWindows = allWindows)
        return buildMap {
            putAll(base)
            when (afterSpec.mode) {
                AFTER_UI -> put("ui", postSnap.toMap(flat = false, allWindows = allWindows))

                AFTER_DIFF -> {
                    val before =
                        preSnap
                            ?: throw AppStateCommandException(
                                "Internal error: missing pre-action snapshot for uiDiff.",
                            )
                    put(
                        "uiDiff",
                        computeUiDiff(before, postSnap, allWindows = allWindows).toMap(),
                    )
                }
            }
        }
    }

    private fun parseSelector(args: Map<String, Any?>): UiSelector? =
        try {
            UiSelector.fromArgs(args)
        } catch (e: UiSelectorException) {
            throw AppStateCommandException(e.message ?: "Invalid UI selector.", cause = e)
        }

    private fun findNode(selector: UiSelector, snapshot: UiSnapshot): UiNode =
        try {
            selector.find(snapshot)
        } catch (e: UiSelectorException) {
            throw AppStateCommandException(e.message ?: "No matching UI element.", cause = e)
        }

    private fun requireOnScreen(snap: UiSnapshot, x: Int, y: Int) {
        if (x !in 0 until snap.width || y !in 0 until snap.height) {
            throw AppStateCommandException(
                "($x, $y) is outside the app window. Coordinates are screenshot pixels: " +
                    "0..${snap.width - 1} by 0..${snap.height - 1}.",
            )
        }
    }

    private fun Map<String, Any?>.intArgOrNull(name: String): Int? =
        (this[name] as? Number)?.toDouble()?.roundToInt()

    private fun Map<String, Any?>.longArg(name: String, default: Long): Long =
        (this[name] as? Number)?.toLong() ?: default

    companion object {
        /** Read-only; allowed with remote inspection alone. */
        val READ_COMMANDS = listOf("ui")

        /** Change something in the app; need the separate "control the app" opt-in. */
        val CONTROL_COMMANDS = listOf("tap", "long_press", "swipe", "scroll", "type", "key")

        val KEYS: List<String> = UiKeyChord.NAMED_KEYS.toList()
        private val DIRECTIONS = listOf("up", "down", "left", "right")

        const val PTY_TERMINAL_INPUT_TAG = "pty_terminal_input"
        const val AFTER_UI = "ui"
        const val AFTER_DIFF = "diff"

        const val TAP_MS = 60L
        const val DEFAULT_LONG_PRESS_MS = 800L
        const val DEFAULT_SWIPE_MS = 300L
        const val DEFAULT_SCROLL_AMOUNT = 0.6
        const val SCROLL_DRAG_MS = 400L
        const val SCROLL_HOLD_MS = 150L
        const val DEFAULT_SETTLE_MS = 600L
        const val MAX_SETTLE_MS = 10_000L
    }
}
