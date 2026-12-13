package com.appevol.agentsterm.ui.theme

import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ActivityScenario
import com.appevol.agentsterm.testing.ComposeUiDispatcherResetPlugin
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Regression tests for issue #456: verifies that [ComposeUiDispatcherResetPlugin] keeps Compose's
 * process-wide [AndroidUiDispatcher.Main] and `GlobalSnapshotManager` healthy across Robolectric
 * test boundaries, preventing downstream full-screen dialogs (such as `ChromeGoldenTest`'s
 * `message_actions_assistant`) from getting stuck at Compose's 1px probe height.
 *
 * All steps live in one `@FixMethodOrder(NAME_ASCENDING)` class so Gradle's `maxParallelForks`
 * cannot split the producer (`step2`) and consumers (`step3`, `step4`) across separate JVMs.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class ComposeUiDispatcherResetPluginTest {

    @get:Rule val composeRule = createComposeRule()

    @Test
    fun step1_unwedgesStrandedDispatcherAndRestoresMainDispatch() {
        var counter by mutableIntStateOf(0)
        composeRule.setContent { Text("count=$counter") }
        composeRule.waitForIdle()

        // Trigger a GlobalSnapshotManager dispatch without letting the main looper drain it, then
        // remove the posted Handler/Choreographer callbacks to mirror Robolectric's teardown reset.
        counter = 1
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher
        val handler =
            AndroidUiDispatcher::class
                .java
                .getDeclaredField("handler")
                .apply { isAccessible = true }
                .get(dispatcher) as Handler
        val callback =
            AndroidUiDispatcher::class
                .java
                .getDeclaredField("dispatchCallback")
                .apply { isAccessible = true }
                .get(dispatcher)
        handler.removeCallbacks(callback as Runnable)
        Choreographer.getInstance().removeFrameCallback(callback as Choreographer.FrameCallback)

        val ranWhileWedged = AtomicBoolean(false)
        dispatcher.dispatch(EmptyCoroutineContext) { ranWhileWedged.set(true) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(
            "Expected AndroidUiDispatcher.Main to be wedged after Looper/Choreographer reset",
            ranWhileWedged.get(),
        )

        assertTrue(
            "Expected ComposeUiDispatcherResetPlugin to detect and unwedge " +
                "AndroidUiDispatcher.Main",
            ComposeUiDispatcherResetPlugin.resetMainDispatcherIfWedged(),
        )
        assertTrue("Expected stranded dispatch to drain during reset", ranWhileWedged.get())
        assertFalse(
            "Expected a second reset call on an already-clean dispatcher to be a no-op",
            ComposeUiDispatcherResetPlugin.resetMainDispatcherIfWedged(),
        )

        val ranAfterReset = AtomicBoolean(false)
        dispatcher.dispatch(EmptyCoroutineContext) { ranAfterReset.set(true) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "Expected subsequent dispatches to AndroidUiDispatcher.Main to run after reset",
            ranAfterReset.get(),
        )
    }

    @Test
    fun step2_recomposerTeardownSnapshotWriteQueuesMainDispatcher() {
        var disposed by mutableIntStateOf(0)
        composeRule.setContent {
            LaunchedEffect(Unit) {
                try {
                    awaitCancellation()
                } finally {
                    disposed = 1
                }
            }
            Text("disposed=$disposed")
        }
        composeRule.waitForIdle()
        // When AndroidComposeUiTestEnvironment cancels the Recomposer during teardown (after
        // ActivityScenarioRule.after() finishes), the LaunchedEffect's finally block writes
        // `disposed = 1` -> GlobalSnapshotManager -> AndroidUiDispatcher.Main.dispatch() right
        // before Robolectric clears the Main Looper and Choreographer queues.
    }

    @Test
    fun step3_composeRuleTestWithoutSetContentRunsCleanlyAfterTeardownLeak() {
        // Mirrors the #456 repro shape: a @Test on a createComposeRule() class that never calls
        // setContent, running between a Compose UI test and a floating dialog golden.
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor] as AndroidUiDispatcher
        val dispatcherAlive = AtomicBoolean(false)
        dispatcher.dispatch(EmptyCoroutineContext) { dispatcherAlive.set(true) }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(
            "AndroidUiDispatcher.Main must be live at test start (ComposeUiDispatcherResetPlugin " +
                "should have unwedged it after step2)",
            dispatcherAlive.get(),
        )
    }

    @Test
    fun step4_messageActionOverlayMeasuresExactWindowHeightAfterTeardownLeak() {
        RuntimeEnvironment.setQualifiers("w412dp-h760dp-320dpi")
        RuntimeEnvironment.setFontScale(1f)
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                        Box(Modifier.testTag("overlay-isolation-root")) {
                            MessageActionOverlayScene(MessageActionScene.ASSISTANT)
                        }
                    }
                }
            }
            composeRule.waitForIdle()
            val roots =
                composeRule.onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes()
            assertEquals("Expected activity and dialog roots", 2, roots.size)
            assertEquals(
                "Full-screen dialog root must measure exact window height (1520px), not Compose's " +
                    "1521px probe height",
                1520,
                roots[1].size.height,
            )
        }
    }
}
