package com.appevol.agentsterm

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.ConnectionConfig
import com.appevol.agentsterm.storage.SettingsStore
import com.appevol.agentsterm.ui.AppRoute
import com.appevol.agentsterm.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Verifies `MainActivity` consumes `agentsterm://` deep links exactly once without breaking
 * `Intent.filterEquals()` (required by `ActivityScenario` on real Android devices):
 * - Cold launch consumes the URI, marks it consumed, and preserves `Intent.filterEquals()`.
 * - Subsequent configuration changes (`recreate()`) never re-fire the consumed deep link and never
 *   kick a connected user back to `ConnectScreen`.
 * - Launches from Recents (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`) ignore stale deep-link intents.
 * - Fresh `onNewIntent` deep links are handled and consumed without re-firing on config change.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class MainActivityDeepLinkTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences(SettingsStore.PREFS_NAME, Context.MODE_PRIVATE).edit(
            commit = true,
        ) {
            clear()
        }
        context.getSharedPreferences(SettingsStore.LOCAL_PREFS_NAME, Context.MODE_PRIVATE).edit(
            commit = true,
        ) {
            clear()
        }
    }

    private fun seedSavedConnection() {
        SettingsStore(context)
            .saveConnection(ConnectionConfig(host = "127.0.0.1", port = 1, token = "saved-tok"))
    }

    @Test
    fun pairingDeepLinkIsConsumedOncePreservesFilterEqualsAndDoesNotRefireOnConfigChange() {
        seedSavedConnection()
        val deepLink =
            Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("agentsterm://connect?host=127.0.0.1&port=7501&token=link-tok"),
                )
                .setClass(context, MainActivity::class.java)
        val originalLaunchIntent = Intent(deepLink)

        ActivityScenario.launch<MainActivity>(deepLink).use { scenario ->
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[MainViewModel::class.java]
                assertEquals(AppRoute.Connect(preferSsh = false), vm.route.value)
                assertTrue(
                    "Consumed deep link must preserve Intent.filterEquals() for ActivityScenario",
                    originalLaunchIntent.filterEquals(activity.intent),
                )
                assertTrue(
                    "Consumed deep link must be flagged on the intent",
                    activity.intent.getBooleanExtra(MainActivity.EXTRA_DEEP_LINK_CONSUMED, false),
                )

                // User finishes or cancels back to Workspace before rotating the device.
                vm.clearPendingPairingConfig()
                vm.closeConnectionSettingsIfConfigured()
                assertEquals(AppRoute.Workspace, vm.route.value)
            }

            // Simulate configuration change (rotation / dark mode / split-screen).
            scenario.recreate()

            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[MainViewModel::class.java]
                assertEquals(
                    "Config change must not kick connected user back to ConnectScreen",
                    AppRoute.Workspace,
                    vm.route.value,
                )
                assertNull(vm.pendingPairingConfig.value)
                assertTrue(originalLaunchIntent.filterEquals(activity.intent))
            }
        }
    }

    @Test
    fun deepLinkIgnoredWhenActivityIsLaunchedFromHistory() {
        seedSavedConnection()
        val historyIntent =
            Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse("agentsterm://connect?host=127.0.0.1&port=7501&token=stale-tok"),
                )
                .setClass(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY)

        ActivityScenario.launch<MainActivity>(historyIntent).use { scenario ->
            scenario.onActivity { activity ->
                val vm = ViewModelProvider(activity)[MainViewModel::class.java]
                assertEquals(
                    "History launch must stay on Workspace instead of re-firing deep link",
                    AppRoute.Workspace,
                    vm.route.value,
                )
                assertNull(vm.pendingPairingConfig.value)
            }
        }
    }

    @Test
    fun onNewIntentHandlesFreshDeepLinkMarksConsumedAndDoesNotRefireOnConfigChange() {
        seedSavedConnection()
        val launchIntent = Intent(context, MainActivity::class.java)
        val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        try {
            val initialActivity = controller.get()
            val vm = ViewModelProvider(initialActivity)[MainViewModel::class.java]
            assertEquals(AppRoute.Workspace, vm.route.value)

            val freshSshLink =
                Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("agentsterm://ssh?host=dev-vm.tail1234.ts.net&user=ned"),
                    )
                    .setClass(context, MainActivity::class.java)
            val originalSshIntent = Intent(freshSshLink)
            controller.newIntent(freshSshLink)

            assertEquals(AppRoute.Connect(preferSsh = true), vm.route.value)
            assertEquals("dev-vm.tail1234.ts.net", vm.pendingSshAutofill.value?.host)
            assertTrue(originalSshIntent.filterEquals(initialActivity.intent))
            assertTrue(
                initialActivity.intent.getBooleanExtra(
                    MainActivity.EXTRA_DEEP_LINK_CONSUMED,
                    false,
                ),
            )

            vm.clearPendingSshAutofill()
            vm.closeConnectionSettingsIfConfigured()
            assertEquals(AppRoute.Workspace, vm.route.value)

            // Re-delivering the already-consumed intent instance must be a no-op.
            controller.newIntent(initialActivity.intent)
            assertEquals(AppRoute.Workspace, vm.route.value)
            assertNull(vm.pendingSshAutofill.value)

            // Recreate activity for a configuration change: must stay in Workspace.
            controller.configurationChange()
            val recreatedActivity = controller.get()
            val recreatedVm = ViewModelProvider(recreatedActivity)[MainViewModel::class.java]
            assertEquals(AppRoute.Workspace, recreatedVm.route.value)
            assertNull(recreatedVm.pendingSshAutofill.value)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
