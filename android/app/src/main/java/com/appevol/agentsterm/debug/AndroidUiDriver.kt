package com.appevol.agentsterm.debug

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.core.view.SoftwareKeyboardControllerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.appevol.agentsterm.data.RawSemanticsNode
import com.appevol.agentsterm.data.UI_TREE_MAX_TEXT_CHARS
import com.appevol.agentsterm.data.UiCollectionInfo
import com.appevol.agentsterm.data.UiCollectionItemInfo
import com.appevol.agentsterm.data.UiProgressInfo
import com.appevol.agentsterm.data.UiScrollAxis
import com.appevol.agentsterm.data.UiScrollInfo
import com.appevol.agentsterm.data.computeWindowVisibility
import com.appevol.agentsterm.data.debug.sanitizeDebugText
import com.appevol.agentsterm.data.pruneSemanticsTree
import kotlin.coroutines.CoroutineContext
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The root views of every window this app shows, bottom-most first: the Activity, then dialogs,
 * bottom sheets and popup menus in the order they were opened.
 */
// minSdk 24..28 lacks WindowInspector.getGlobalWindowViews(), so fall back to WindowManagerGlobal.
@SuppressLint("PrivateApi", "DiscouragedPrivateApi")
fun appWindowRoots(activity: Activity): List<View> {
    val decorView = activity.window.decorView
    val all: List<View> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WindowInspector.getGlobalWindowViews()
        } else {
            // minSdk 24..28: the same list, read from WindowManagerGlobal.
            val global = Class.forName("android.view.WindowManagerGlobal")
            val instance = global.getMethod("getInstance").invoke(null)
            val field = global.getDeclaredField("mViews").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST") (field.get(instance) as List<View>).toList()
        }
    }
        .getOrDefault(emptyList())
    val overlays = all.filter {
        it !== decorView &&
            it.isAttachedToWindow &&
            it.isVisible &&
            it.width > 0 &&
            it.height > 0 &&
            // Another Activity's window is not part of this screen.
            (it.layoutParams as? WindowManager.LayoutParams)?.type !=
                WindowManager.LayoutParams.TYPE_BASE_APPLICATION
    }
    return listOf(decorView) + overlays
}

/**
 * [AppUiDriver] for the foreground Activity. Needs no permission: it reads the Compose semantics
 * tree and generic Android `View` focus/InputConnection APIs, and hands touch and key events to the
 * app's own windows. The system keyboard and system dialogs are out of reach.
 */
class AndroidUiDriver(
    private val activity: () -> Activity?,
    private val uiContext: CoroutineContext = Dispatchers.Main,
    private val readHeader: () -> UiHeaderMetadata = { UiHeaderMetadata() },
) : AppUiDriver {

    /** The app's windows and the mapping between screen pixels and screenshot pixels. */
    private class Screen(val activity: Activity) {
        val decorView: View = activity.window.decorView
        val origin = IntArray(2).also { decorView.getLocationOnScreen(it) }
        val scale = screenshotScale(decorView.width)

        // Same arithmetic as the screenshot's downscaling, so both agree to the pixel.
        val width = minOf(decorView.width, SCREENSHOT_MAX_WIDTH)
        val height =
            if (decorView.width > SCREENSHOT_MAX_WIDTH) {
                (decorView.height.toFloat() * SCREENSHOT_MAX_WIDTH / decorView.width)
                    .toInt()
                    .coerceAtLeast(1)
            } else {
                decorView.height
            }
        val roots: List<View> = appWindowRoots(activity)

        fun toShotX(screenX: Float): Int = ((screenX - origin[0]) * scale).roundToInt()

        fun toShotY(screenY: Float): Int = ((screenY - origin[1]) * scale).roundToInt()

        fun toScreenX(shotX: Float): Float = shotX / scale + origin[0]

        fun toScreenY(shotY: Float): Float = shotY / scale + origin[1]

        fun flags(root: View): Int = (root.layoutParams as? WindowManager.LayoutParams)?.flags ?: 0

        /**
         * A window that cannot take focus is never modal (FLAG_NOT_FOCUSABLE implies
         * FLAG_NOT_TOUCH_MODAL).
         */
        fun isModal(index: Int): Boolean = index > 0 && flags(roots[index]) and NOT_MODAL_FLAGS == 0

        fun topFocusableRoot(): View = roots.last {
            it === decorView || flags(it) and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE == 0
        }

        fun contains(root: View, screenX: Float, screenY: Float): Boolean {
            val loc = IntArray(2).also { root.getLocationOnScreen(it) }
            return screenX >= loc[0] &&
                screenX < loc[0] + root.width &&
                screenY >= loc[1] &&
                screenY < loc[1] + root.height
        }

        fun window(index: Int): UiWindow {
            val root = roots[index]
            val loc = IntArray(2).also { root.getLocationOnScreen(it) }
            val type = (root.layoutParams as? WindowManager.LayoutParams)?.type
            return UiWindow(
                index = index,
                type =
                    when {
                        index == 0 -> "activity"

                        type != null &&
                            type >= WindowManager.LayoutParams.FIRST_SUB_WINDOW &&
                            type <= WindowManager.LayoutParams.LAST_SUB_WINDOW -> "popup"

                        else -> "dialog"
                    },
                left = toShotX(loc[0].toFloat()),
                top = toShotY(loc[1].toFloat()),
                right = toShotX((loc[0] + root.width).toFloat()),
                bottom = toShotY((loc[1] + root.height).toFloat()),
                modal = isModal(index),
            )
        }
    }

    private fun screen(): Screen {
        val current =
            activity()
                ?: throw AppStateCommandException(
                    "The app is in the background; it must be on screen to read or control its UI.",
                )
        val decorView = current.window?.decorView
        if (decorView == null || decorView.width <= 0 || decorView.height <= 0) {
            throw AppStateCommandException("The app window is not laid out yet; try again.")
        }
        return Screen(current)
    }

    override suspend fun snapshot(): UiSnapshot =
        snapshot(unmerged = false, includeHidden = false, allWindows = false)

    @SuppressLint("VisibleForTests")
    override suspend fun snapshot(
        unmerged: Boolean,
        includeHidden: Boolean,
        allWindows: Boolean,
    ): UiSnapshot =
        withContext(uiContext) {
            val screen = screen()
            val windows = screen.roots.indices.map(screen::window)
            val (activeWindow, obscuredWindows) = computeWindowVisibility(windows)
            val obscuredSet = if (allWindows) emptySet() else obscuredWindows.toSet()
            val windowBounds = windows.associate { w ->
                w.index to intArrayOf(w.left, w.top, w.right, w.bottom)
            }

            val rawRoots = mutableListOf<RawSemanticsNode>()
            // Top-most window first, so selectors prefer foreground elements.
            for (index in screen.roots.indices.reversed()) {
                if (index in obscuredSet) continue
                val root = screen.roots[index]
                val loc = IntArray(2).also { root.getLocationOnScreen(it) }
                for (composeRoot in composeRoots(root)) {
                    val semRoot =
                        if (unmerged) {
                            composeRoot.semanticsOwner.unmergedRootSemanticsNode
                        } else {
                            composeRoot.semanticsOwner.rootSemanticsNode
                        }
                    rawRoots += toRawSemanticsNode(semRoot, index, loc, screen)
                }
            }

            val prunedRoots =
                pruneSemanticsTree(
                    roots = rawRoots,
                    windowBoundsByIndex = windowBounds,
                    includeHidden = includeHidden,
                    maxTextChars = UI_TREE_MAX_TEXT_CHARS,
                    sanitize = ::sanitizeDebugText,
                )
            val ime = readImeState(screen)
            val baseHeader = readHeader()
            val snapshot =
                UiSnapshot(
                    width = screen.width,
                    height = screen.height,
                    windows = windows,
                    roots = prunedRoots,
                    header = baseHeader.copy(ime = ime),
                    activeWindow = activeWindow,
                    obscuredWindows = if (allWindows) emptyList() else obscuredWindows,
                )
            val focusedId = snapshot.effectiveFocusedNodeId(allWindows = allWindows)
            if (focusedId != snapshot.header.focusedNodeId) {
                snapshot.copy(header = snapshot.header.copy(focusedNodeId = focusedId))
            } else {
                snapshot
            }
        }

    private fun readImeState(screen: Screen): UiImeState {
        val top = screen.topFocusableRoot()
        val insets = ViewCompat.getRootWindowInsets(top)
        val visible = insets?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val bottomRaw = insets?.getInsets(WindowInsetsCompat.Type.ime())?.bottom ?: 0
        val heightPx = if (visible) (bottomRaw * screen.scale).roundToInt() else 0
        return UiImeState(visible = visible, heightPx = heightPx)
    }

    // Compose only exposes the live SemanticsOwner on AndroidComposeView via ViewRootForTest.
    @SuppressLint("VisibleForTests")
    private fun composeRoots(view: View): List<ViewRootForTest> = collectComposeRoots(view)

    private fun toRawSemanticsNode(
        node: SemanticsNode,
        window: Int,
        windowLoc: IntArray,
        screen: Screen,
    ): RawSemanticsNode =
        convertSemanticsNode(
            node = node,
            window = window,
            windowLoc = windowLoc,
            toShotX = screen::toShotX,
            toShotY = screen::toShotY,
        )

    private data class StrokeTarget(val index: Int, val outsideWatchers: List<View>)

    private fun resolveStrokeTarget(screen: Screen, startX: Float, startY: Float): StrokeTarget {
        // Like the system: the top-most window under the finger gets the stroke, except that a
        // modal window in front takes it even when the finger is outside (that is how tapping
        // next to a dialog or menu dismisses it).
        var target = 0
        val outsideWatchers = mutableListOf<View>()
        for (index in screen.roots.indices.reversed()) {
            val root = screen.roots[index]
            val flags = screen.flags(root)
            if (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) continue
            if (index == 0 || screen.contains(root, startX, startY) || screen.isModal(index)) {
                target = index
                break
            }
            if (flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH != 0) {
                outsideWatchers += root
            }
        }
        return StrokeTarget(target, outsideWatchers)
    }

    private suspend fun dispatchDragMoves(
        root: View,
        downTime: Long,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        holdMs: Long,
    ) {
        val steps = (durationMs / FRAME_MS).toInt().coerceAtLeast(2)
        for (step in 1..steps) {
            delay(FRAME_MS)
            val f = step.toFloat() / steps
            send(
                root,
                downTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_MOVE,
                startX + (endX - startX) * f,
                startY + (endY - startY) * f,
            )
        }
        // Resting on the end point brings the finger's velocity to zero: no fling.
        var held = 0L
        while (held < holdMs) {
            delay(FRAME_MS)
            held += FRAME_MS
            send(
                root,
                downTime,
                SystemClock.uptimeMillis(),
                MotionEvent.ACTION_MOVE,
                endX,
                endY,
            )
        }
    }

    override suspend fun stroke(
        x1: Int,
        y1: Int,
        x2: Int,
        y2: Int,
        durationMs: Long,
        holdMs: Long,
    ): UiWindow =
        withContext(uiContext) {
            val screen = screen()
            val startX = screen.toScreenX(x1.toFloat())
            val startY = screen.toScreenY(y1.toFloat())
            val endX = screen.toScreenX(x2.toFloat())
            val endY = screen.toScreenY(y2.toFloat())

            val hit = resolveStrokeTarget(screen, startX, startY)
            val root = screen.roots[hit.index]
            val window = screen.window(hit.index)

            val downTime = SystemClock.uptimeMillis()
            for (watcher in hit.outsideWatchers) {
                send(watcher, downTime, downTime, MotionEvent.ACTION_OUTSIDE, startX, startY)
            }
            send(root, downTime, downTime, MotionEvent.ACTION_DOWN, startX, startY)
            var completed = false
            try {
                if (startX != endX || startY != endY) {
                    dispatchDragMoves(
                        root = root,
                        downTime = downTime,
                        startX = startX,
                        startY = startY,
                        endX = endX,
                        endY = endY,
                        durationMs = durationMs,
                        holdMs = holdMs,
                    )
                } else {
                    delay(durationMs)
                }
                send(root, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, endX, endY)
                completed = true
            } finally {
                if (!completed) {
                    // Never leave a finger down.
                    send(
                        root,
                        downTime,
                        SystemClock.uptimeMillis(),
                        MotionEvent.ACTION_CANCEL,
                        endX,
                        endY,
                    )
                }
            }
            window
        }

    /**
     * Dispatches one touch event at screen position ([screenX], [screenY]) to the window of [root].
     */
    private fun send(
        root: View,
        downTime: Long,
        eventTime: Long,
        action: Int,
        screenX: Float,
        screenY: Float,
    ) {
        if (!root.isAttachedToWindow)
            return // The window closed mid-stroke (e.g. a menu on finger-down).
        val properties =
            arrayOf(
                MotionEvent.PointerProperties().apply {
                    id = 0
                    toolType = MotionEvent.TOOL_TYPE_FINGER
                },
            )
        val coords =
            arrayOf(
                MotionEvent.PointerCoords().apply {
                    x = screenX
                    y = screenY
                    pressure = 1f
                    size = 1f
                },
            )
        val event =
            MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                1,
                properties,
                coords,
                0,
                0,
                1f,
                1f,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                InputDevice.SOURCE_TOUCHSCREEN,
                0,
            )
        try {
            // Built in screen coordinates and then offset, so rawX/rawY stay correct.
            val loc = IntArray(2).also { root.getLocationOnScreen(it) }
            event.offsetLocation(-loc[0].toFloat(), -loc[1].toFloat())
            root.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    private fun findNode(screen: Screen, nodeId: Int): SemanticsNode {
        val reversedRoots = screen.roots.asReversed()
        return findNodeAcrossRoots(reversedRoots, nodeId, merging = true)
            ?: findNodeAcrossRoots(reversedRoots, nodeId, merging = false)
            ?: throw AppStateCommandException("That element is no longer on screen.")
    }

    override suspend fun setText(nodeId: Int, text: String, replace: Boolean) =
        withContext(uiContext) {
            val config = findNode(screen(), nodeId).config
            config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
            val insert = config.getOrNull(SemanticsActions.InsertTextAtCursor)?.action
            val set = config.getOrNull(SemanticsActions.SetText)?.action
            val done =
                when {
                    !replace && insert != null -> insert(AnnotatedString(text))

                    set != null -> {
                        val existing =
                            if (replace) ""
                            else config.getOrNull(SemanticsProperties.EditableText)?.text.orEmpty()
                        set(AnnotatedString(existing + text))
                    }

                    else -> throw AppStateCommandException("That element is not a text field.")
                }
            if (!done)
                throw AppStateCommandException(
                    "The text field did not accept the text (is it read-only or disabled?).",
                )
        }

    override suspend fun setFocusedViewText(text: String, replace: Boolean) =
        withContext(uiContext) {
            val screen = screen()
            val top = screen.topFocusableRoot()
            val editor =
                findTextEditorView(top)
                    ?: throw AppStateCommandException(
                        "No text field has focus. Tap one first, or name it with tag, id, or field.",
                    )
            if (!editor.isFocused) {
                editor.requestFocus()
            }
            val ic =
                editor.onCreateInputConnection(EditorInfo())
                    ?: throw AppStateCommandException(
                        "Focused text view did not provide an InputConnection.",
                    )
            if (replace) {
                ic.performContextMenuAction(android.R.id.selectAll)
            }
            ic.commitText(text, 1)
            Unit
        }

    override suspend fun imeAction(nodeId: Int) =
        withContext(uiContext) {
            val screen = screen()
            val action =
                findNode(screen, nodeId).config.getOrNull(SemanticsActions.OnImeAction)?.action
            if (action == null || !action()) {
                // No keyboard action on this field: press Enter instead.
                sendKey(screen.topFocusableRoot(), KeyEvent.KEYCODE_ENTER)
            }
        }

    override suspend fun sendKey(chord: UiKeyChord) =
        withContext(uiContext) {
            val screen = screen()
            val top = screen.topFocusableRoot()
            val keyCode =
                toAndroidKeyCode(chord.key)
                    ?: throw AppStateCommandException("Unsupported key '${chord.canonical}'.")
            val metaState = toAndroidMetaState(chord)
            val textEditor = findTextEditorView(top)
            val target = top.findFocus() ?: textEditor ?: top
            var handled = sendKeyEvent(target, keyCode, metaState)
            if (!handled && textEditor != null && textEditor !== target) {
                handled = sendKeyEvent(textEditor, keyCode, metaState)
            }
            if (!handled && target !== top && textEditor !== top) {
                sendKeyEvent(top, keyCode, metaState)
            }
            Unit
        }

    override suspend fun pressBack(): BackOutcome =
        withContext(uiContext) {
            val screen = screen()
            val decorView = screen.decorView
            val top = screen.topFocusableRoot()
            if (
                ViewCompat.getRootWindowInsets(top)?.isVisible(WindowInsetsCompat.Type.ime()) ==
                    true
            ) {
                SoftwareKeyboardControllerCompat(top.findFocus() ?: top).hide()
                return@withContext BackOutcome.KEYBOARD_HIDDEN
            }

            val preWindowCount = screen.roots.size
            val preHeader = readHeader()
            val isOverlay = top !== decorView

            val dispatchKind = dispatchBack(screen, top, isOverlay)
            val outcome =
                awaitBackOutcome(
                    activity = screen.activity,
                    preTop = top,
                    preWindowCount = preWindowCount,
                    preHeader = preHeader,
                    isOverlay = isOverlay,
                )
            if (outcome != BackOutcome.NO_EFFECT) {
                return@withContext outcome
            }
            when (dispatchKind) {
                BackDispatchKind.OVERLAY_DISPATCHER,
                BackDispatchKind.OVERLAY_KEY -> BackOutcome.DISMISSED
                BackDispatchKind.ACTIVITY_DISPATCHER -> BackOutcome.NAVIGATED
                BackDispatchKind.NONE -> BackOutcome.NO_EFFECT
            }
        }

    private enum class BackDispatchKind {
        OVERLAY_DISPATCHER,
        OVERLAY_KEY,
        ACTIVITY_DISPATCHER,
        NONE,
    }

    private fun dispatchBack(screen: Screen, top: View, isOverlay: Boolean): BackDispatchKind {
        if (isOverlay) {
            val overlayDispatcher =
                top.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher
            if (overlayDispatcher != null) {
                if (overlayDispatcher.hasEnabledCallbacks()) {
                    overlayDispatcher.onBackPressed()
                    return BackDispatchKind.OVERLAY_DISPATCHER
                }
                sendKey(top, KeyEvent.KEYCODE_BACK)
                return BackDispatchKind.NONE
            }
            val keyHandled = sendKey(top, KeyEvent.KEYCODE_BACK)
            return if (keyHandled) BackDispatchKind.OVERLAY_KEY else BackDispatchKind.NONE
        }
        val activityDispatcher = (screen.activity as? ComponentActivity)?.onBackPressedDispatcher
        if (activityDispatcher != null && activityDispatcher.hasEnabledCallbacks()) {
            activityDispatcher.onBackPressed()
            return BackDispatchKind.ACTIVITY_DISPATCHER
        }
        if (sendKey(top, KeyEvent.KEYCODE_BACK)) return BackDispatchKind.NONE
        if (activityDispatcher != null) {
            activityDispatcher.onBackPressed()
        } else {
            @Suppress("DEPRECATION") screen.activity.onBackPressed()
        }
        return BackDispatchKind.NONE
    }

    private suspend fun awaitBackOutcome(
        activity: Activity,
        preTop: View,
        preWindowCount: Int,
        preHeader: UiHeaderMetadata,
        isOverlay: Boolean,
    ): BackOutcome {
        val maxWaitMs = if (isOverlay) OVERLAY_BACK_SETTLE_MAX_MS else ACTIVITY_BACK_SETTLE_MAX_MS
        var waitedMs = 0L
        while (true) {
            val postRoots = runCatching { appWindowRoots(activity) }.getOrDefault(emptyList())
            val postHeader = readHeader()
            val windowClosed =
                !preTop.isAttachedToWindow ||
                    postRoots.size < preWindowCount ||
                    (isOverlay && preTop !in postRoots)
            val modalClosed =
                preHeader.activeModal != null && postHeader.activeModal != preHeader.activeModal
            val navigated =
                postHeader.screen != preHeader.screen ||
                    postHeader.drawerOpen != preHeader.drawerOpen
            when {
                windowClosed || modalClosed -> return BackOutcome.DISMISSED
                navigated -> return BackOutcome.NAVIGATED
                waitedMs >= maxWaitMs -> return BackOutcome.NO_EFFECT
            }
            delay(BACK_SETTLE_STEP_MS)
            waitedMs += BACK_SETTLE_STEP_MS
        }
    }

    /**
     * Sends a key press and release to [target]; returns true if the release was handled. (Back
     * acts on release, and an Activity claims the press of Back even when it then ignores it.)
     */
    private fun sendKey(target: View, keyCode: Int): Boolean =
        sendKeyEvent(target, keyCode, metaState = 0)

    private fun sendKeyEvent(target: View, keyCode: Int, metaState: Int): Boolean {
        val downTime = SystemClock.uptimeMillis()
        target.dispatchKeyEvent(
            KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0, metaState),
        )
        return target.isAttachedToWindow &&
            target.dispatchKeyEvent(
                KeyEvent(
                    downTime,
                    SystemClock.uptimeMillis(),
                    KeyEvent.ACTION_UP,
                    keyCode,
                    0,
                    metaState,
                ),
            )
    }

    private companion object {
        const val NOT_MODAL_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        const val FRAME_MS = 16L
        const val BACK_SETTLE_STEP_MS = 25L
        const val ACTIVITY_BACK_SETTLE_MAX_MS = 350L
        const val OVERLAY_BACK_SETTLE_MAX_MS = 750L
    }
}

@SuppressLint("VisibleForTests")
private fun collectComposeRoots(view: View): List<ViewRootForTest> {
    val out = mutableListOf<ViewRootForTest>()
    fun visit(v: View) {
        if (v.visibility != View.VISIBLE) return
        if (v is ViewRootForTest) {
            out += v
        } else if (v is ViewGroup) {
            for (i in 0 until v.childCount) visit(v.getChildAt(i))
        }
    }
    visit(view)
    return out
}

@SuppressLint("VisibleForTests")
private fun findNodeAcrossRoots(
    roots: List<View>,
    nodeId: Int,
    merging: Boolean,
): SemanticsNode? {
    for (root in roots) {
        for (composeRoot in collectComposeRoots(root)) {
            val found =
                composeRoot.semanticsOwner
                    .getAllSemanticsNodes(mergingEnabled = merging)
                    .firstOrNull { it.id == nodeId }
            if (found != null) return found
        }
    }
    return null
}

@SuppressLint("VisibleForTests")
private fun findTextEditorView(root: View): View? {
    val focused = root.findFocus()
    if (focused != null && focused !is ViewRootForTest && focused.onCheckIsTextEditor()) {
        return focused
    }
    val stack = ArrayDeque<View>()
    stack.addLast(root)
    while (stack.isNotEmpty()) {
        val view = stack.removeLast()
        if (view.visibility != View.VISIBLE) continue
        if (view !is ViewRootForTest && view.onCheckIsTextEditor() && view.isFocusable) {
            return view
        }
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                stack.addLast(view.getChildAt(i))
            }
        }
    }
    return null
}

private fun convertSemanticsNode(
    node: SemanticsNode,
    window: Int,
    windowLoc: IntArray,
    toShotX: (Float) -> Int,
    toShotY: (Float) -> Int,
): RawSemanticsNode {
    val config = node.config
    val bounds = node.boundsInWindow
    val password =
        config.contains(SemanticsProperties.Password) ||
            config.getOrNull(SemanticsProperties.ContentType) == ContentType.Password
    val tag = config.getOrNull(SemanticsProperties.TestTag)
    val isAndroidViewHost = tag == AppUiController.PTY_TERMINAL_INPUT_TAG
    val scroll = extractScrollInfo(config)
    return RawSemanticsNode(
        id = node.id,
        window = window,
        left = toShotX(bounds.left + windowLoc[0]),
        top = toShotY(bounds.top + windowLoc[1]),
        right = toShotX(bounds.right + windowLoc[0]),
        bottom = toShotY(bounds.bottom + windowLoc[1]),
        role = config.getOrNull(SemanticsProperties.Role)?.toString(),
        text = config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text },
        value = if (password) null else config.getOrNull(SemanticsProperties.EditableText)?.text,
        description = config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" "),
        stateDescription = config.getOrNull(SemanticsProperties.StateDescription),
        error = config.getOrNull(SemanticsProperties.Error),
        paneTitle = config.getOrNull(SemanticsProperties.PaneTitle),
        tag = tag,
        clickable = config.contains(SemanticsActions.OnClick),
        longClickable = config.contains(SemanticsActions.OnLongClick),
        scrollable = config.contains(SemanticsActions.ScrollBy) || scroll != null,
        editable = config.contains(SemanticsActions.SetText) || isAndroidViewHost,
        focused = config.getOrNull(SemanticsProperties.Focused) == true,
        enabled = !config.contains(SemanticsProperties.Disabled),
        selected = config.getOrNull(SemanticsProperties.Selected),
        toggle = extractToggleState(config),
        heading = config.contains(SemanticsProperties.Heading),
        password = password,
        isDialog = config.contains(SemanticsProperties.IsDialog),
        isPopup = config.contains(SemanticsProperties.IsPopup),
        hiddenFromAccessibility = config.contains(SemanticsProperties.HideFromAccessibility),
        isAndroidViewHost = isAndroidViewHost,
        scroll = scroll,
        collection =
            config.getOrNull(SemanticsProperties.CollectionInfo)?.let {
                UiCollectionInfo(rows = it.rowCount, cols = it.columnCount)
            },
        collectionItem =
            config.getOrNull(SemanticsProperties.CollectionItemInfo)?.let {
                UiCollectionItemInfo(row = it.rowIndex, col = it.columnIndex)
            },
        progress = extractProgressInfo(config),
        children =
            node.children.map { child ->
                convertSemanticsNode(child, window, windowLoc, toShotX, toShotY)
            },
    )
}

private fun extractToggleState(
    config: androidx.compose.ui.semantics.SemanticsConfiguration,
): String? =
    when (config.getOrNull(SemanticsProperties.ToggleableState)) {
        ToggleableState.On -> "on"
        ToggleableState.Off -> "off"
        ToggleableState.Indeterminate -> "indeterminate"
        null -> null
    }

private fun extractScrollInfo(
    config: androidx.compose.ui.semantics.SemanticsConfiguration,
): UiScrollInfo? {
    val xAxis = extractScrollAxis(config.getOrNull(SemanticsProperties.HorizontalScrollAxisRange))
    val yAxis = extractScrollAxis(config.getOrNull(SemanticsProperties.VerticalScrollAxisRange))
    return UiScrollInfo(x = xAxis, y = yAxis).takeUnless { it.isEmpty }
}

private fun extractScrollAxis(
    range: androidx.compose.ui.semantics.ScrollAxisRange?,
): UiScrollAxis? {
    if (range == null) return null
    val v = runCatching { range.value().toDouble() }.getOrNull() ?: return null
    val m = runCatching { range.maxValue().toDouble() }.getOrNull() ?: return null
    if (!v.isFinite() || !m.isFinite()) return null
    return UiScrollAxis(value = v, max = m, reverse = range.reverseScrolling)
}

private fun extractProgressInfo(
    config: androidx.compose.ui.semantics.SemanticsConfiguration,
): UiProgressInfo? {
    val info = config.getOrNull(SemanticsProperties.ProgressBarRangeInfo) ?: return null
    return if (info == ProgressBarRangeInfo.Indeterminate) {
        UiProgressInfo(indeterminate = true)
    } else {
        UiProgressInfo(
            current = info.current.toDouble(),
            min = info.range.start.toDouble(),
            max = info.range.endInclusive.toDouble(),
        )
    }
}

private fun toAndroidKeyCode(key: String): Int? =
    when (key) {
        "back" -> KeyEvent.KEYCODE_BACK
        "enter" -> KeyEvent.KEYCODE_ENTER
        "tab" -> KeyEvent.KEYCODE_TAB
        "esc" -> KeyEvent.KEYCODE_ESCAPE
        "backspace" -> KeyEvent.KEYCODE_DEL
        "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
        "space" -> KeyEvent.KEYCODE_SPACE
        "up" -> KeyEvent.KEYCODE_DPAD_UP
        "down" -> KeyEvent.KEYCODE_DPAD_DOWN
        "left" -> KeyEvent.KEYCODE_DPAD_LEFT
        "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
        "home" -> KeyEvent.KEYCODE_MOVE_HOME
        "end" -> KeyEvent.KEYCODE_MOVE_END
        "pgup" -> KeyEvent.KEYCODE_PAGE_UP
        "pgdn" -> KeyEvent.KEYCODE_PAGE_DOWN
        else -> toAsciiKeyCode(key)
    }

private fun toAsciiKeyCode(key: String): Int? {
    if (key.length != 1) return null
    val ch = key[0]
    return when (ch) {
        in 'a'..'z' -> KeyEvent.KEYCODE_A + (ch - 'a')
        in '0'..'9' -> KeyEvent.KEYCODE_0 + (ch - '0')
        else -> null
    }
}

private fun toAndroidMetaState(chord: UiKeyChord): Int {
    var meta = 0
    if (chord.ctrl) meta = meta or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    if (chord.alt) meta = meta or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    if (chord.shift) meta = meta or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
    return meta
}
