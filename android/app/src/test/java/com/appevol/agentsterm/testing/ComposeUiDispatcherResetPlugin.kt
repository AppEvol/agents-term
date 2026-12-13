package com.appevol.agentsterm.testing

import android.view.Choreographer
import androidx.compose.ui.platform.AndroidUiDispatcher
import java.lang.reflect.Field
import kotlin.coroutines.ContinuationInterceptor
import org.robolectric.pluginapi.TestEnvironmentLifecyclePlugin

/**
 * Unwedges Compose's process-wide [AndroidUiDispatcher.Main] singleton between Robolectric tests.
 *
 * Compose's `GlobalSnapshotManager` runs a permanent coroutine on [AndroidUiDispatcher.Main]. When
 * a test (or its Activity/Compose teardown) triggers a snapshot write after its last `waitForIdle`,
 * [AndroidUiDispatcher.Main] sets `scheduledTrampolineDispatch = true` and `scheduledFrameDispatch
 * = true`, queues the `GlobalSnapshotManager` continuation in `toRunTrampolined`, and posts
 * `dispatchCallback` to the main `Handler` and `Choreographer`.
 *
 * Robolectric's end-of-test reset clears both the main `Looper` queue and `Choreographer` callbacks
 * without running that callback, leaving `AndroidUiDispatcher.Main` permanently wedged across every
 * subsequent test in the same sandbox: `GlobalSnapshotManager` never drains
 * `Snapshot.sendApplyNotifications()`, and downstream `DialogLayout` measure passes (such as
 * `ChromeGoldenTest`'s `message_actions_assistant`) stay stuck on Compose's 1px probe height.
 *
 * Running `dispatchCallback.run()` at the start of each test (only when `AndroidUiDispatcher.Main`
 * was already initialized and left dirty) drains the stranded trampoline queue, resumes
 * `GlobalSnapshotManager` back to its idle wait state, and resets the scheduled flags.
 */
class ComposeUiDispatcherResetPlugin : TestEnvironmentLifecyclePlugin {

    override fun onSetupApplicationState() {
        resetMainDispatcherIfWedged()
    }

    companion object {
        private const val MAX_DRAIN_ATTEMPTS = 64

        /**
         * Drains and resets [AndroidUiDispatcher.Main] if a previous Robolectric test left it with
         * stranded work or stuck dispatch flags. Returns `true` if a reset was needed.
         */
        fun resetMainDispatcherIfWedged(): Boolean {
            val mainLazy = mainDelegateField.get(null) as Lazy<*>
            if (!mainLazy.isInitialized()) return false

            val dispatcher =
                AndroidUiDispatcher.Main[ContinuationInterceptor] as? AndroidUiDispatcher
                    ?: return false

            val lock = lockField.get(dispatcher) ?: return false
            if (!isDispatcherDirty(dispatcher, lock)) return false

            val callback = dispatchCallbackField.get(dispatcher) as Runnable
            drainTrampolineQueue(dispatcher, lock, callback)
            drainPendingFrames(dispatcher, lock, callback)
            return true
        }

        private fun isDispatcherDirty(dispatcher: AndroidUiDispatcher, lock: Any): Boolean =
            synchronized(lock) {
                scheduledTrampolineField.getBoolean(dispatcher) ||
                    scheduledFrameField.getBoolean(dispatcher) ||
                    hasEntries(toRunTrampolinedField, dispatcher) ||
                    hasEntries(toRunOnFrameField, dispatcher)
            }

        private fun hasEntries(field: Field, dispatcher: AndroidUiDispatcher): Boolean =
            (field.get(dispatcher) as? Collection<*>)?.isNotEmpty() == true

        private fun drainTrampolineQueue(
            dispatcher: AndroidUiDispatcher,
            lock: Any,
            callback: Runnable,
        ) {
            var attempts = 0
            while (attempts < MAX_DRAIN_ATTEMPTS) {
                attempts++
                val thrown = runCatching { callback.run() }.exceptionOrNull()
                val stillDirty =
                    synchronized(lock) {
                        scheduledTrampolineField.getBoolean(dispatcher) ||
                            hasEntries(toRunTrampolinedField, dispatcher)
                    }
                if (!stillDirty || thrown == null) break
            }
            synchronized(lock) {
                if (!hasEntries(toRunTrampolinedField, dispatcher)) {
                    scheduledTrampolineField.setBoolean(dispatcher, false)
                }
            }
        }

        private fun drainPendingFrames(
            dispatcher: AndroidUiDispatcher,
            lock: Any,
            callback: Runnable,
        ) {
            val hasPendingFrames =
                synchronized(lock) {
                    val pending = hasEntries(toRunOnFrameField, dispatcher)
                    if (!pending) {
                        scheduledFrameField.setBoolean(dispatcher, false)
                    }
                    pending
                }
            val frameCallback = callback as? Choreographer.FrameCallback ?: return
            if (hasPendingFrames) {
                runCatching { frameCallback.doFrame(System.nanoTime()) }
                synchronized(lock) {
                    if (!hasEntries(toRunOnFrameField, dispatcher)) {
                        scheduledFrameField.setBoolean(dispatcher, false)
                    }
                }
            }
        }

        private val mainDelegateField: Field by lazy { declaredField("Main\$delegate") }
        private val lockField: Field by lazy { declaredField("lock") }
        private val toRunTrampolinedField: Field by lazy { declaredField("toRunTrampolined") }
        private val toRunOnFrameField: Field by lazy { declaredField("toRunOnFrame") }
        private val scheduledTrampolineField: Field by lazy {
            declaredField("scheduledTrampolineDispatch")
        }
        private val scheduledFrameField: Field by lazy { declaredField("scheduledFrameDispatch") }
        private val dispatchCallbackField: Field by lazy { declaredField("dispatchCallback") }

        private fun declaredField(name: String): Field =
            AndroidUiDispatcher::class.java.getDeclaredField(name).apply { isAccessible = true }
    }
}
