package com.appevol.agentsterm.reminders.ui

import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.NoteMediaItem
import com.appevol.agentsterm.data.NoteMediaKind
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.Weekday
import com.appevol.agentsterm.reminders.alarm.ReminderPermissionStatus
import com.appevol.agentsterm.testing.TestIo
import com.appevol.agentsterm.ui.theme.AgentsTermTheme
import com.appevol.agentsterm.ui.theme.AppThemeId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xhdpi")
class NotesTabScreenTest {
    @get:Rule val composeRule = createComposeRule()

    private val nowMs = 1_780_000_000_000L

    private fun sampleNotes(): List<ReminderNote> =
        listOf(
            ReminderNote(
                id = "n_camp",
                title = "Summer Camp Pickup",
                body = "Bring **water bottle** and sunscreen.",
                status = NoteStatus.ACTIVE,
                schedule =
                    ReminderSchedule(
                        timezone = "America/Denver",
                        rules =
                            listOf(
                                ScheduleRule.Weekly(
                                    days = listOf(Weekday.TUE, Weekday.THU),
                                    times = listOf("15:00"),
                                ),
                                ScheduleRule.Weekly(
                                    days = listOf(Weekday.FRI),
                                    times = listOf("17:00"),
                                ),
                            ),
                        startDate = "2026-06-15",
                        endDate = "2026-08-14",
                    ),
                alert = AlertConfig(alertType = AlertType.ALARM),
                scheduleSummary = "Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM",
                media =
                    listOf(
                        NoteMediaItem(
                            id = "m_html",
                            kind = NoteMediaKind.HTML_ARTIFACT,
                            name = "camp-map.html",
                            title = "Camp Pickup Map",
                            mimeType = "text/html",
                            bytes = 1024L,
                        ),
                    ),
                updatedAt = 300L,
            ),
            ReminderNote(
                id = "n_locked",
                title = "Tax Prep Checklist",
                body = "Gather W-2 and 1099 forms.",
                status = NoteStatus.ACTIVE,
                lockedByTabId = "tab_tax",
                updatedAt = 200L,
            ),
            ReminderNote(
                id = "n_plain",
                title = "Grocery List",
                body = "- Milk\n- Eggs",
                status = NoteStatus.ACTIVE,
                updatedAt = 100L,
            ),
            ReminderNote(
                id = "n_done",
                title = "Renew Passport",
                body = "Submitted renewal form.",
                status = NoteStatus.COMPLETED,
                updatedAt = 50L,
            ),
        )

    @Test
    fun collapsedRowShowsTitleOnlyThenExpandsInlineOnTap() {
        var openedFullId: String? = null
        var openedHtmlId: String? = null
        var forkedIds: List<String>? = null

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NotesTabScreen(
                    state =
                        NotesTabState(
                            notes = sampleNotes(),
                            tabTitlesById = mapOf("tab_tax" to "Tax Agent"),
                            nowMs = nowMs,
                        ),
                    callbacks =
                        NotesTabCallbacks(
                            onOpenFullMode = { openedFullId = it },
                            onForkAgent = { forkedIds = it },
                            onOpenHtmlMedia = { _, media -> openedHtmlId = media.id },
                        ),
                )
            }
        }

        // Default collapsed row shows title + cues, NOT expanded body or action buttons.
        composeRule
            .onNodeWithTag("note_row_title_n_camp", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("note_schedule_icon_n_camp", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("note_lock_icon_n_locked", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("note_expanded_n_camp").assertDoesNotExist()

        // Tap once expands inline with markdown body, HTML artifact chip, schedule, and actions.
        composeRule.onNodeWithTag("note_row_n_camp").performClick()
        composeRule.onNodeWithTag("note_expanded_n_camp").assertIsDisplayed()
        composeRule.onNodeWithTag("note_expanded_body_n_camp").assertIsDisplayed()
        composeRule.onNodeWithTag("note_schedule_summary_n_camp").assertIsDisplayed()
        composeRule.onNodeWithTag("note_media_html_m_html").performClick()
        assertEquals("m_html", openedHtmlId)

        composeRule.onNodeWithTag("note_action_full_view_n_camp").performClick()
        assertEquals("n_camp", openedFullId)

        composeRule.onNodeWithTag("note_action_fork_n_camp").assertTextEquals("Agent")
        composeRule.onNodeWithTag("note_action_fork_n_camp").performClick()
        assertEquals(listOf("n_camp"), forkedIds)
    }

    @Test
    fun lockedNoteInlineActionJumpsToOwningTab() {
        var jumpedTabId: String? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                NotesTabScreen(
                    state =
                        NotesTabState(
                            notes = sampleNotes(),
                            tabTitlesById = mapOf("tab_tax" to "Tax Agent"),
                            nowMs = nowMs,
                        ),
                    callbacks = NotesTabCallbacks(onJumpToTab = { jumpedTabId = it }),
                )
            }
        }

        composeRule.onNodeWithTag("note_row_n_locked").performClick()
        composeRule.onNodeWithTag("note_action_goto_tab_n_locked").assertIsDisplayed()
        composeRule.onNodeWithTag("note_action_fork_n_locked").assertDoesNotExist()
        composeRule.onNodeWithTag("note_action_done_n_locked").assertDoesNotExist()
        composeRule.onNodeWithTag("note_action_goto_tab_n_locked").performClick()
        assertEquals("tab_tax", jumpedTabId)
    }

    @Test
    fun multiSelectLongPressForksSelectedUnlockedNotesOnly() {
        var forkedIds: List<String>? = null
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NotesTabScreen(
                    state =
                        NotesTabState(
                            notes = sampleNotes(),
                            tabTitlesById = mapOf("tab_tax" to "Tax Agent"),
                            nowMs = nowMs,
                        ),
                    callbacks = NotesTabCallbacks(onForkAgent = { forkedIds = it }),
                )
            }
        }

        composeRule.onNodeWithTag("note_row_n_camp").performTouchInput { longClick() }
        composeRule.onNodeWithTag("notes_multi_select_bar").assertIsDisplayed()

        // Tapping another unlocked note selects it; tapping a locked note does NOT select it.
        composeRule.onNodeWithTag("note_row_n_plain").performClick()
        composeRule.onNodeWithTag("note_row_n_locked").performClick()
        composeRule.onNodeWithTag("note_row_n_camp").assertIsSelected()
        composeRule.onNodeWithTag("note_row_n_plain").assertIsSelected()

        composeRule.onNodeWithTag("notes_multi_select_fork_button").assertTextEquals("Agent (2)")
        composeRule.onNodeWithTag("notes_multi_select_fork_button").performClick()
        assertEquals(setOf("n_camp", "n_plain"), forkedIds?.toSet())
    }

    @Test
    fun filterPillsAndOfflinePermissionBannersWork() {
        var fixedPermissions = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NotesTabScreen(
                    state =
                        NotesTabState(
                            notes = sampleNotes(),
                            isConnected = false,
                            permissionStatus =
                                ReminderPermissionStatus(
                                    notificationsGranted = false,
                                    exactAlarmsGranted = false,
                                    fullScreenIntentGranted = true,
                                ),
                            nowMs = nowMs,
                        ),
                    callbacks =
                        NotesTabCallbacks(onOpenPermissionSettings = { fixedPermissions = true }),
                )
            }
        }

        composeRule.onNodeWithTag("notes_offline_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("notes_permission_banner").assertIsDisplayed()
        composeRule
            .onNodeWithTag("notes_permission_dismiss")
            .assertContentDescriptionEquals("Dismiss permissions banner")
            .assertWidthIsAtLeast(48.dp)
            .assertHeightIsAtLeast(48.dp)
        composeRule.onNodeWithTag("notes_permission_fix_button").performClick()
        assertTrue(fixedPermissions)
        composeRule.onNodeWithTag("notes_permission_dismiss").performClick()
        composeRule.onNodeWithTag("notes_permission_banner").assertDoesNotExist()

        // Filter to Alarms shows only n_camp.
        composeRule.onNodeWithTag("notes_filter_alarms").performClick()
        composeRule.onNodeWithTag("note_row_n_camp").assertIsDisplayed()
        composeRule.onNodeWithTag("note_row_n_plain").assertDoesNotExist()

        // Filter to Done shows n_done.
        composeRule.onNodeWithTag("notes_filter_done").performClick()
        composeRule.onNodeWithTag("note_row_n_done").assertIsDisplayed()
        composeRule.onNodeWithTag("note_row_n_camp").assertDoesNotExist()
    }

    @Test
    fun fullModeLockedNoteIsReadOnlyAndBannerJumpsOrDetaches() {
        var jumpedTabId: String? = null
        var detachedTabId: String? = null
        val lockedNote = sampleNotes().first { it.id == "n_locked" }

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NoteFullModeScreen(
                    state =
                        NoteFullModeState(
                            note = lockedNote,
                            lockedByTabTitle = "Tax Agent",
                            nowMs = nowMs,
                        ),
                    callbacks =
                        NoteFullModeCallbacks(
                            onJumpToLockedTab = { jumpedTabId = it },
                            onDetachFromTab = { detachedTabId = it },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("note_locked_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Working in: Tax Agent").assertIsDisplayed()
        composeRule.onNodeWithTag("note_full_readonly_title").assertIsDisplayed()
        composeRule.onNodeWithTag("note_full_title_input").assertDoesNotExist()
        composeRule.onNodeWithTag("note_full_save_button").assertDoesNotExist()
        composeRule.onNodeWithTag("note_full_preview_toggle").assertDoesNotExist()

        composeRule.onNodeWithTag("note_locked_banner").performClick()
        assertEquals("tab_tax", jumpedTabId)

        composeRule.onNodeWithTag("note_locked_detach_button").performClick()
        assertEquals("tab_tax", detachedTabId)
    }

    @Test
    fun fullModeSimpleScheduleEditorAutosavesDailyAlarmWithoutPreviewOrSaveButton() {
        var savedDraft: NoteDraftEdit? = null

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                NoteFullModeScreen(
                    state = NoteFullModeState(note = null, isNewNote = true, nowMs = nowMs),
                    callbacks = NoteFullModeCallbacks(onSave = { savedDraft = it }),
                )
            }
        }

        // Preview toggle and manual Save button are removed in favor of autosave.
        composeRule.onNodeWithTag("note_full_preview_toggle").assertDoesNotExist()
        composeRule.onNodeWithTag("note_full_save_button").assertDoesNotExist()

        composeRule.onNodeWithTag("note_full_title_input").performTextInput("Take medicine")
        composeRule.onNodeWithTag("schedule_kind_daily").performScrollTo().performClick()
        composeRule.onNodeWithTag("alert_type_alarm").performScrollTo().performClick()

        val draft = savedDraft
        assertNotNull(draft)
        assertEquals("Take medicine", draft?.title)
        assertEquals(AlertType.ALARM, draft?.alert?.alertType)
        assertTrue(draft?.schedule?.rules?.singleOrNull() is ScheduleRule.Daily)
        composeRule.onNodeWithTag("note_full_autosaved_label").assertIsDisplayed()
    }

    @Test
    fun fullModeComplexScheduleShowsEditViaAgentButton() {
        var forked = false
        val complexNote = sampleNotes().first { it.id == "n_camp" }

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NoteFullModeScreen(
                    state = NoteFullModeState(note = complexNote, nowMs = nowMs),
                    callbacks = NoteFullModeCallbacks(onForkAgent = { forked = true }),
                )
            }
        }

        assertFalse(isSimpleSchedule(complexNote.schedule))
        composeRule
            .onNodeWithTag("note_complex_schedule_summary")
            .performScrollTo()
            .assertIsDisplayed()
        composeRule
            .onNodeWithTag("note_edit_via_agent_button")
            .performScrollTo()
            .assertTextEquals("Agent")
            .performClick()
        assertTrue(forked)
    }

    @Test
    fun notePickerDisablesNotesLockedByAnotherTabAndAllowsDetachingCurrent() {
        var confirmedIds: List<String>? = null
        val notes =
            listOf(
                ReminderNote(id = "n_free", title = "Free Note", updatedAt = 300L),
                ReminderNote(
                    id = "n_mine",
                    title = "Current Tab Note",
                    lockedByTabId = "tab_cur",
                    updatedAt = 200L,
                ),
                ReminderNote(
                    id = "n_other",
                    title = "Other Tab Note",
                    lockedByTabId = "tab_other",
                    updatedAt = 100L,
                ),
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NotePickerSheetContent(
                    notes = notes,
                    initialSelectedIds = setOf("n_mine"),
                    currentTabId = "tab_cur",
                    tabTitlesById = mapOf("tab_cur" to "Current Tab", "tab_other" to "Other Tab"),
                    onConfirm = { confirmedIds = it },
                    onDismiss = {},
                )
            }
        }

        composeRule.onNodeWithTag("note_picker_item_n_other").assertIsNotEnabled()
        composeRule.onNodeWithText("Locked by Other Tab").assertIsDisplayed()
        composeRule.onNodeWithTag("note_picker_item_n_free").assertIsEnabled().performClick()
        // Uncheck currently attached note to detach it
        composeRule.onNodeWithTag("note_picker_item_n_mine").performClick()
        composeRule.onNodeWithTag("note_picker_confirm").performClick()

        assertEquals(listOf("n_free"), confirmedIds)
    }

    @Test
    fun fullModeBodyOnlyNoteDerivesNonEmptyFallbackTitleOnBackFlush() {
        var savedDraft: NoteDraftEdit? = null
        var backedOut = false
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                NoteFullModeScreen(
                    state =
                        NoteFullModeState(
                            note = null,
                            isNewNote = true,
                            isConnected = false,
                            nowMs = nowMs,
                        ),
                    callbacks =
                        NoteFullModeCallbacks(
                            onSave = { savedDraft = it },
                            onBack = { backedOut = true },
                        ),
                )
            }
        }

        // Editing works offline and flushes immediately when closing the editor.
        composeRule
            .onNodeWithTag("note_full_body_input")
            .performTextInput("# Dentist appointment\nBring insurance card")
        composeRule.onNodeWithTag("note_full_back_button").performClick()

        assertTrue(backedOut)
        val draft = savedDraft
        assertNotNull(draft)
        assertEquals("Dentist appointment", draft?.title)
    }

    @Test
    fun collapsedRowShowsDueAttachmentsAndPinAndOneShotOmitsDuplicateNext() {
        val fiveHoursLaterMs = nowMs + 5L * 3_600_000L
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = fiveHoursLaterMs }
        val ymd =
            java.text
                .SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .apply { timeZone = cal.timeZone }
                .format(cal.time)
        val hm =
            String.format(
                java.util.Locale.US,
                "%02d:%02d",
                cal.get(java.util.Calendar.HOUR_OF_DAY),
                cal.get(java.util.Calendar.MINUTE),
            )
        val oneShotNote =
            ReminderNote(
                id = "n_once",
                title = "Pay rent",
                pinned = true,
                status = NoteStatus.ACTIVE,
                schedule =
                    ReminderSchedule(
                        timezone = cal.timeZone.id,
                        rules = listOf(ScheduleRule.Once(date = ymd, time = hm)),
                    ),
                scheduleSummary = "Reminder · $ymd $hm",
                updatedAt = 400L,
            )

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.COMIC) {
                NotesTabScreen(
                    state =
                        NotesTabState(notes = listOf(oneShotNote) + sampleNotes(), nowMs = nowMs),
                    callbacks = NotesTabCallbacks(),
                )
            }
        }

        composeRule
            .onNodeWithTag("note_pin_icon_n_once", useUnmergedTree = true)
            .assertIsDisplayed()
        composeRule.onNodeWithTag("note_row_due_n_once", useUnmergedTree = true).assertIsDisplayed()
        composeRule
            .onNodeWithTag("note_row_attachments_n_camp", useUnmergedTree = true)
            .assertIsDisplayed()

        composeRule.onNodeWithTag("note_row_n_once").performClick()
        composeRule
            .onNodeWithTag("note_schedule_secondary_n_once", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextContains("In 5 hr")
    }

    @Test
    fun collapsibleSearchAndFilterChipCountsWork() {
        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NotesTabScreen(
                    state = NotesTabState(notes = sampleNotes(), nowMs = nowMs),
                    callbacks = NotesTabCallbacks(),
                )
            }
        }

        composeRule.onNodeWithTag("notes_filter_all").assertTextContains("All · 3")
        composeRule.onNodeWithTag("notes_filter_upcoming").assertTextContains("Upcoming · 1")
        composeRule.onNodeWithTag("notes_filter_alarms").assertTextContains("Alarms · 1")
        composeRule.onNodeWithTag("notes_filter_done").assertTextContains("Done · 1")
        composeRule.onNodeWithTag("notes_search_input").assertDoesNotExist()

        composeRule.onNodeWithTag("notes_search_toggle").performClick()
        composeRule
            .onNodeWithTag("notes_search_input")
            .assertIsDisplayed()
            .performTextInput("Grocery")
        composeRule.onNodeWithTag("note_row_n_plain").assertIsDisplayed()
        composeRule.onNodeWithTag("note_row_n_camp").assertDoesNotExist()

        // Tapping toggle again clears query and collapses search bar.
        composeRule.onNodeWithTag("notes_search_toggle").performClick()
        composeRule.onNodeWithTag("note_row_n_camp").assertIsDisplayed()
        composeRule.onNodeWithTag("notes_search_input").assertDoesNotExist()
    }

    @Test
    fun overflowMenuPinsCopiesAndArchivesNote() {
        var pinnedState: Pair<String, Boolean>? = null
        var copiedId: String? = null
        var archivedId: String? = null

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.DAYLIGHT) {
                NotesTabScreen(
                    state = NotesTabState(notes = sampleNotes(), nowMs = nowMs),
                    callbacks =
                        NotesTabCallbacks(
                            onTogglePinNote = { note, pinned -> pinnedState = note.id to pinned },
                            onCopyNote = { note -> copiedId = note.id },
                            onArchiveNote = { note -> archivedId = note.id },
                        ),
                )
            }
        }

        composeRule.onNodeWithTag("note_row_n_plain").performClick()
        composeRule.onNodeWithTag("note_action_more_n_plain").performClick()
        composeRule.onNodeWithTag("note_action_pin_n_plain").performClick()
        assertEquals("n_plain" to true, pinnedState)

        composeRule.onNodeWithTag("note_action_more_n_plain").performClick()
        composeRule.onNodeWithTag("note_action_copy_n_plain").performClick()
        assertEquals("n_plain", copiedId)

        composeRule.onNodeWithTag("note_action_more_n_plain").performClick()
        composeRule.onNodeWithTag("note_action_archive_n_plain").performClick()
        assertEquals("n_plain", archivedId)
    }

    @Test
    fun fullModeQuickPresetAndPickersConfigureOnceSchedule() {
        var savedDraft: NoteDraftEdit? = null
        val tomorrowCal =
            java.util.Calendar.getInstance().apply {
                timeInMillis = nowMs
                add(java.util.Calendar.DAY_OF_YEAR, 1)
            }
        val expectedTomorrow =
            java.text
                .SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
                .apply { timeZone = tomorrowCal.timeZone }
                .format(tomorrowCal.time)

        composeRule.setContent {
            AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                NoteFullModeScreen(
                    state = NoteFullModeState(note = null, isNewNote = true, nowMs = nowMs),
                    callbacks = NoteFullModeCallbacks(onSave = { savedDraft = it }),
                )
            }
        }

        composeRule.onNodeWithTag("note_full_title_input").performTextInput("Call bank")
        composeRule
            .onNodeWithTag("schedule_preset_tomorrow_morning")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("schedule_date_input").performScrollTo().performClick()
        composeRule.onNodeWithTag("schedule_date_picker_confirm").performClick()
        composeRule.onNodeWithTag("schedule_time_input").performScrollTo().performClick()
        composeRule.onNodeWithTag("schedule_time_picker_confirm").performClick()

        val once = savedDraft?.schedule?.rules?.singleOrNull() as? ScheduleRule.Once
        assertNotNull(once)
        assertEquals(expectedTomorrow, once?.date)
        assertEquals("09:00", once?.time)
    }

    @Test
    fun noteImageThumbnailFallsBackToLoadBytesWhenCachedFileIsUnreadable() {
        val unreadable = TestIo.newTempFile("note_unreadable_", ".png")
        unreadable.writeBytes(byteArrayOf(1, 2, 3))
        unreadable.setReadable(false)
        var loadCalled = false
        val media =
            NoteMediaItem(
                id = "med_unreadable",
                kind = NoteMediaKind.IMAGE,
                name = "photo.png",
                mimeType = "image/png",
            )
        try {
            composeRule.setContent {
                AgentsTermTheme(theme = AppThemeId.MIDNIGHT) {
                    NoteImageThumbnail(
                        noteId = "n_1",
                        media = media,
                        resolveFile = { unreadable },
                        loadBytes = { _, _ ->
                            loadCalled = true
                            null
                        },
                    )
                }
            }
            composeRule.waitUntil(timeoutMillis = 5_000) { loadCalled }
            assertTrue(loadCalled)
        } finally {
            unreadable.setReadable(true)
            unreadable.delete()
        }
    }
}
