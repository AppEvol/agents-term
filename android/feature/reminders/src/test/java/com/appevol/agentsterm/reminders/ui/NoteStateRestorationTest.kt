package com.appevol.agentsterm.reminders.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.Weekday
import com.appevol.agentsterm.reminders.alarm.ReminderPermissionStatus
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xhdpi")
class NoteStateRestorationTest {
    @get:Rule val composeRule = createComposeRule()

    private val nowMs = 1_780_000_000_000L

    private fun sampleNotes(): List<ReminderNote> =
        listOf(
            ReminderNote(
                id = "n_alarm",
                title = "Morning Standup",
                body = "Review sprint blockers.",
                status = NoteStatus.ACTIVE,
                schedule =
                    ReminderSchedule(
                        timezone = "America/Denver",
                        rules = listOf(ScheduleRule.Daily(times = listOf("09:00"))),
                    ),
                alert = AlertConfig(alertType = AlertType.ALARM),
                scheduleSummary = "Alarm · Daily 9:00 AM",
                updatedAt = 300L,
            ),
            ReminderNote(
                id = "n_plain",
                title = "Grocery List",
                body = "- Milk\n- Eggs",
                status = NoteStatus.ACTIVE,
                updatedAt = 100L,
            ),
        )

    @Test
    fun notesTabScreenRestoresSearchFilterExpandedNoteAndDismissedBanner() {
        val restorationTester = StateRestorationTester(composeRule)
        restorationTester.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NotesTabScreen(
                    state =
                        NotesTabState(
                            notes = sampleNotes(),
                            permissionStatus =
                                ReminderPermissionStatus(
                                    notificationsGranted = false,
                                    exactAlarmsGranted = false,
                                    fullScreenIntentGranted = false,
                                ),
                            nowMs = nowMs,
                        ),
                    callbacks = NotesTabCallbacks(),
                )
            }
        }

        composeRule.onNodeWithTag("notes_permission_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("notes_permission_dismiss").performClick()
        composeRule.onNodeWithTag("notes_permission_banner").assertDoesNotExist()

        composeRule.onNodeWithTag("notes_filter_alarms").performClick()
        composeRule.onNodeWithTag("note_row_n_alarm").assertIsDisplayed()
        composeRule.onNodeWithTag("note_row_n_plain").assertDoesNotExist()

        composeRule.onNodeWithTag("note_row_n_alarm").performClick()
        composeRule.onNodeWithTag("note_expanded_n_alarm").assertIsDisplayed()

        composeRule.onNodeWithTag("notes_search_toggle").performClick()
        composeRule.onNodeWithTag("notes_search_input").performTextInput("Standup")

        restorationTester.emulateSavedInstanceStateRestore()

        composeRule.onNodeWithTag("notes_permission_banner").assertDoesNotExist()
        composeRule.onNodeWithTag("notes_filter_alarms").assertIsSelected()
        composeRule
            .onNodeWithTag("notes_search_input")
            .assertIsDisplayed()
            .assertTextContains("Standup")
        composeRule.onNodeWithTag("note_expanded_n_alarm").assertIsDisplayed()
    }

    @Test
    fun noteFullModeScreenRestoresUnsavedTitleBodyScheduleAndPreview() {
        val restorationTester = StateRestorationTester(composeRule)
        var savedDraft: NoteDraftEdit? = null
        val existingNote = sampleNotes().first { it.id == "n_plain" }

        restorationTester.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                NoteFullModeScreen(
                    state = NoteFullModeState(note = existingNote, nowMs = nowMs),
                    callbacks = NoteFullModeCallbacks(onSave = { savedDraft = it }),
                )
            }
        }

        composeRule
            .onNodeWithTag("note_full_title_input")
            .performTextReplacement("Updated Groceries")
        composeRule
            .onNodeWithTag("note_full_body_input")
            .performTextReplacement("- Oat milk\n- Coffee")
        composeRule.onNodeWithTag("schedule_kind_weekly").performScrollTo().performClick()
        composeRule.onNodeWithTag("schedule_day_tue").performScrollTo().performClick()
        composeRule.onNodeWithTag("alert_type_alarm").performScrollTo().performClick()

        restorationTester.emulateSavedInstanceStateRestore()

        composeRule
            .onNodeWithTag("note_full_title_input")
            .performScrollTo()
            .assertTextContains("Updated Groceries")
        composeRule
            .onNodeWithTag("note_full_body_input")
            .performScrollTo()
            .assertTextContains("- Oat milk\n- Coffee")
        composeRule.onNodeWithTag("schedule_kind_weekly").performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("schedule_day_tue").performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("alert_type_alarm").performScrollTo().assertIsSelected()

        // Toggle markdown preview and verify preview state also survives restoration.
        composeRule.onNodeWithTag("note_full_preview_toggle").performClick()
        composeRule.onNodeWithTag("note_full_readonly_title").assertIsDisplayed()

        restorationTester.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("note_full_readonly_title").assertIsDisplayed()

        // Save still reads the restored unsaved edits & schedule accurately.
        composeRule.onNodeWithTag("note_full_save_button").performClick()
        val draft = savedDraft
        assertNotNull(draft)
        assertEquals("Updated Groceries", draft?.title)
        assertEquals("- Oat milk\n- Coffee", draft?.body)
        assertEquals(AlertType.ALARM, draft?.alert?.alertType)
        val weekly = draft?.schedule?.rules?.singleOrNull() as? ScheduleRule.Weekly
        assertNotNull(weekly)
        assertTrue(Weekday.TUE in weekly!!.days)
    }
}
