package com.appevol.agentsterm.reminders.alarm

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xhdpi")
class AlarmRingingTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val tempFolder = TemporaryFolder()

    @Test
    fun stopFromBackgroundThreadRunsOnMainLooperAndRespectsNoteId() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val controller = Robolectric.buildService(AlarmRingingService::class.java).create()
        val service = controller.get()
        try {
            service.onStartCommand(
                AlarmRingingService.startIntent(app, "note_1", 1_780_000_000_000L),
                0,
                1,
            )
            assertEquals("note_1", AlarmRingingService.currentNoteId)

            val done = CountDownLatch(1)
            Thread {
                AlarmRingingService.stop(app, "note_other")
                done.countDown()
            }
                .start()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("note_1", AlarmRingingService.currentNoteId)

            val stopMatching = CountDownLatch(1)
            Thread {
                AlarmRingingService.stop(app, "note_1")
                stopMatching.countDown()
            }
                .start()
            assertTrue(stopMatching.await(5, TimeUnit.SECONDS))
            // Not executed synchronously off the main thread.
            assertEquals("note_1", AlarmRingingService.currentNoteId)
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(null, AlarmRingingService.currentNoteId)
            assertTrue(shadowOf(service).isStoppedBySelf)
        } finally {
            AlarmRingingService.stop(app)
            shadowOf(Looper.getMainLooper()).idle()
            service.onDestroy()
            app.stopService(Intent(app, AlarmRingingService::class.java))
        }
    }

    @Test
    fun decodeScaledBitmapRotatesExifOrientedJpegsForFileAndBytes() {
        val jpegFile = TestIo.childWithin(tempFolder.root, "alarm_rot.jpg")
        jpegFile.outputStream().use { out ->
            Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
                .apply { eraseColor(Color.RED) }
                .compress(Bitmap.CompressFormat.JPEG, 90, out)
        }
        ExifInterface(jpegFile.absolutePath).apply {
            setAttribute(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_ROTATE_90.toString(),
            )
            saveAttributes()
        }
        val fromFile = checkNotNull(ReminderTriggerReceiver.decodeScaledBitmap(jpegFile, 512))
        val fromBytes =
            checkNotNull(ReminderTriggerReceiver.decodeScaledBitmap(jpegFile.readBytes(), 512))
        assertTrue("File bitmap should be rotated upright", fromFile.height > fromFile.width)
        assertTrue("ByteArray bitmap should be rotated upright", fromBytes.height > fromBytes.width)
    }

    @Test
    fun resolveSnoozeOptionsMinutesHonorsNoteConfig() {
        assertEquals(10 to 30, resolveSnoozeOptionsMinutes(null))
        assertEquals(15 to 30, resolveSnoozeOptionsMinutes(15))
        assertEquals(30 to 60, resolveSnoozeOptionsMinutes(30))
        assertEquals(1440 to null, resolveSnoozeOptionsMinutes(2000))
        assertEquals(1 to 30, resolveSnoozeOptionsMinutes(0))
    }

    @Test
    fun alarmRingingContentShowsConfiguredSnoozeInterval() {
        var snoozedMinutes: Int? = null
        val note =
            ReminderNote(
                id = "n_alarm",
                title = "Standup",
                alert = AlertConfig(alertType = AlertType.ALARM, snoozeMinutes = 15),
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                AlarmRingingContent(
                    nowMs = 1_780_000_000_000L,
                    note = note,
                    thumbnail = null,
                    onDismiss = {},
                    onSnooze = { snoozedMinutes = it },
                    onDone = {},
                    onOpenNote = {},
                )
            }
        }

        composeRule.onNodeWithText("Snooze +15m").assertIsDisplayed().performClick()
        assertEquals(15, snoozedMinutes)
        composeRule.onNodeWithText("Snooze +30m").assertIsDisplayed()
    }
}
