package com.appevol.agentsterm.reminders

import com.appevol.agentsterm.data.AgentsTermMoshi
import com.appevol.agentsterm.data.AlertConfig
import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.LocalDateTimeEntry
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.Weekday
import com.squareup.moshi.JsonReader
import java.io.File
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReminderScheduleContractTest {
    private data class GoldenCase(
        val name: String,
        val schedule: ReminderSchedule,
        val fromMs: Long,
        val toMs: Long,
        val emittedCount: Int,
        val maxItems: Int,
        val expectedInstantsMs: List<Long>,
        val expectedNextAfterFromMs: Long?,
        val expectedIsOneShot: Boolean,
    )

    private fun locateGoldenFile(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(8) {
            val candidate = File(dir, "contracts/wire-v1/reminder_schedule_cases.json")
            if (candidate.isFile) return candidate
            dir = dir.parentFile ?: return@repeat
        }
        error(
            "Could not locate contracts/wire-v1/reminder_schedule_cases.json from ${System.getProperty("user.dir")}",
        )
    }

    private fun loadGoldenCases(): List<GoldenCase> {
        val raw = locateGoldenFile().readText(Charsets.UTF_8)
        val scheduleAdapter = AgentsTermMoshi.adapter(ReminderSchedule::class.java)
        val reader = JsonReader.of(Buffer().writeUtf8(raw))
        val cases = mutableListOf<GoldenCase>()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "cases" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        cases.add(readCase(reader, scheduleAdapter))
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return cases
    }

    private fun readCase(
        reader: JsonReader,
        scheduleAdapter: com.squareup.moshi.JsonAdapter<ReminderSchedule>,
    ): GoldenCase {
        var name = ""
        var schedule: ReminderSchedule? = null
        var fromMs = 0L
        var toMs = 0L
        var emittedCount = 0
        var maxItems = 512
        val expectedInstants = mutableListOf<Long>()
        var expectedNext: Long? = null
        var expectedOneShot = false
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "name" -> name = reader.nextString()
                "schedule" -> schedule = scheduleAdapter.fromJson(reader)
                "fromMs" -> fromMs = reader.nextLong()
                "toMs" -> toMs = reader.nextLong()
                "emittedCount" -> emittedCount = reader.nextInt()
                "maxItems" -> maxItems = reader.nextInt()
                "expectedInstantsMs" -> {
                    reader.beginArray()
                    while (reader.hasNext()) expectedInstants.add(reader.nextLong())
                    reader.endArray()
                }
                "expectedNextAfterFromMs" -> {
                    if (reader.peek() == JsonReader.Token.NULL) {
                        reader.nextNull<Unit>()
                        expectedNext = null
                    } else {
                        expectedNext = reader.nextLong()
                    }
                }
                "expectedIsOneShot" -> expectedOneShot = reader.nextBoolean()
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return GoldenCase(
            name = name,
            schedule = requireNotNull(schedule) { "Missing schedule in case $name" },
            fromMs = fromMs,
            toMs = toMs,
            emittedCount = emittedCount,
            maxItems = maxItems,
            expectedInstantsMs = expectedInstants,
            expectedNextAfterFromMs = expectedNext,
            expectedIsOneShot = expectedOneShot,
        )
    }

    @Test
    fun all14GoldenCasesMatchRustDaemonExactly() {
        val cases = loadGoldenCases()
        assertEquals("Expected 14 golden schedule cases", 14, cases.size)
        for (c in cases) {
            val actualWindow =
                ReminderScheduleEngine.expandWindow(
                    schedule = c.schedule,
                    fromMs = c.fromMs,
                    toMs = c.toMs,
                    emittedCount = c.emittedCount,
                    maxItems = c.maxItems,
                )
            assertEquals("expandWindow mismatch for ${c.name}", c.expectedInstantsMs, actualWindow)

            val actualNext =
                ReminderScheduleEngine.nextTriggerAfter(
                    schedule = c.schedule,
                    afterMs = c.fromMs,
                    emittedCount = c.emittedCount,
                )
            assertEquals(
                "nextTriggerAfter mismatch for ${c.name}",
                c.expectedNextAfterFromMs,
                actualNext,
            )

            assertEquals(
                "isOneShot mismatch for ${c.name}",
                c.expectedIsOneShot,
                ReminderScheduleEngine.isOneShot(c.schedule),
            )
        }
    }

    @Test
    fun nextEffectiveTriggerConsidersStatusSnoozeAndLastDismissed() {
        val schedule =
            ReminderSchedule(
                timezone = "UTC",
                rules = listOf(ScheduleRule.Daily(times = listOf("09:00"), interval = 1)),
            )
        val baseNow = 1_780_272_000_000L // 2026-06-01T00:00:00Z
        val nineAmJune1 = 1_780_304_400_000L // 2026-06-01T09:00:00Z
        val nineAmJune2 = 1_780_390_800_000L // 2026-06-02T09:00:00Z

        val activeNote = ReminderNote(id = "n1", title = "Daily", schedule = schedule)
        assertEquals(
            nineAmJune1,
            ReminderScheduleEngine.nextEffectiveTriggerMs(activeNote, baseNow),
        )

        // Snooze earlier than scheduled next wins.
        val snoozedEarly = activeNote.copy(snoozedUntilMs = baseNow + 600_000L)
        assertEquals(
            baseNow + 600_000L,
            ReminderScheduleEngine.nextEffectiveTriggerMs(snoozedEarly, baseNow),
        )

        // Past snooze is ignored.
        val pastSnooze = activeNote.copy(snoozedUntilMs = baseNow - 1_000L)
        assertEquals(
            nineAmJune1,
            ReminderScheduleEngine.nextEffectiveTriggerMs(pastSnooze, baseNow),
        )

        // Dismissed after 09:00 June 1 advances to June 2.
        val dismissed = activeNote.copy(lastDismissedAtMs = nineAmJune1)
        assertEquals(
            nineAmJune2,
            ReminderScheduleEngine.nextEffectiveTriggerMs(dismissed, baseNow),
        )

        // Completed / archived notes never trigger.
        assertNull(
            ReminderScheduleEngine.nextEffectiveTriggerMs(
                activeNote.copy(status = NoteStatus.COMPLETED, snoozedUntilMs = baseNow + 60_000L),
                baseNow,
            ),
        )
        assertNull(
            ReminderScheduleEngine.nextEffectiveTriggerMs(
                activeNote.copy(status = NoteStatus.ARCHIVED),
                baseNow,
            ),
        )

        // Unscheduled note with future snooze still triggers at snooze time.
        val snoozedPlainNote =
            ReminderNote(
                id = "n2",
                title = "Note",
                schedule = null,
                snoozedUntilMs = baseNow + 5_000L,
            )
        assertEquals(
            baseNow + 5_000L,
            ReminderScheduleEngine.nextEffectiveTriggerMs(snoozedPlainNote, baseNow),
        )
    }

    @Test
    fun invalidSchedulesReturnEmptyAndNullSafely() {
        val badTz =
            ReminderSchedule(
                timezone = "Mars/Olympus_Mons",
                rules = listOf(ScheduleRule.Daily(times = listOf("09:00"), interval = 1)),
            )
        assertNull(ReminderScheduleEngine.nextTriggerAfter(badTz, 1_780_272_000_000L))
        assertTrue(
            ReminderScheduleEngine.expandWindow(badTz, 1_780_272_000_000L, 1_780_400_000_000L)
                .isEmpty(),
        )

        val badLeapOnce =
            ReminderSchedule(
                timezone = "UTC",
                rules = listOf(ScheduleRule.Once(date = "2026-02-29", time = "09:00")),
            )
        assertNull(ReminderScheduleEngine.nextTriggerAfter(badLeapOnce, 1_767_225_600_000L))

        val invertedBounds =
            ReminderSchedule(
                timezone = "UTC",
                rules = listOf(ScheduleRule.Daily(times = listOf("09:00"), interval = 1)),
                startDate = "2026-08-14",
                endDate = "2026-06-15",
            )
        assertNull(ReminderScheduleEngine.nextTriggerAfter(invertedBounds, 1_767_225_600_000L))
        assertFalse(ReminderScheduleEngine.isOneShot(ReminderSchedule(timezone = "UTC")))
    }

    @Test
    fun formatSummaryMatchesRustSummaryParity() {
        val camp =
            ReminderSchedule(
                timezone = "America/Denver",
                rules =
                    listOf(
                        ScheduleRule.Weekly(
                            days = listOf(Weekday.THU, Weekday.TUE),
                            times = listOf("15:00"),
                            interval = 1,
                        ),
                        ScheduleRule.Weekly(
                            days = listOf(Weekday.FRI),
                            times = listOf("17:00"),
                            interval = 1,
                        ),
                    ),
                startDate = "2026-06-15",
                endDate = "2026-08-14",
            )
        assertEquals(
            "Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM (Jun 15 – Aug 14)",
            ReminderScheduleEngine.formatSummary(camp, AlertType.ALARM),
        )

        val weekdays =
            ReminderSchedule(
                timezone = "America/Denver",
                rules =
                    listOf(
                        ScheduleRule.Weekly(
                            days =
                                listOf(
                                    Weekday.MON,
                                    Weekday.TUE,
                                    Weekday.WED,
                                    Weekday.THU,
                                    Weekday.FRI,
                                ),
                            times = listOf("08:30"),
                            interval = 1,
                        ),
                    ),
            )
        assertEquals(
            "Reminder · Weekdays 8:30 AM",
            ReminderScheduleEngine.formatSummary(weekdays, AlertType.NOTIFICATION),
        )

        val dates =
            ReminderSchedule(
                timezone = "UTC",
                rules =
                    listOf(
                        ScheduleRule.Dates(
                            entries =
                                listOf(
                                    LocalDateTimeEntry(date = "2026-06-20", time = "12:00"),
                                    LocalDateTimeEntry(date = "2026-06-15", time = "09:00"),
                                    LocalDateTimeEntry(date = "2026-06-18", time = "15:00"),
                                ),
                        ),
                    ),
            )
        assertEquals(
            "Reminder · 3 dates (Jun 15 – Jun 20)",
            ReminderScheduleEngine.formatSummary(dates, AlertType.NOTIFICATION),
        )

        val monthly =
            ReminderSchedule(
                timezone = "UTC",
                rules =
                    listOf(
                        ScheduleRule.MonthlyDay(
                            daysOfMonth = listOf(1, -1),
                            times = listOf("09:00"),
                            interval = 1,
                        ),
                    ),
            )
        assertEquals(
            "Reminder · Monthly 1st, last day 9:00 AM",
            ReminderScheduleEngine.formatSummary(monthly, AlertType.NOTIFICATION),
        )

        val yearly =
            ReminderSchedule(
                timezone = "UTC",
                rules =
                    listOf(
                        ScheduleRule.Yearly(
                            month = 2,
                            day = 29,
                            times = listOf("09:00"),
                            interval = 1,
                        ),
                    ),
                maxOccurrences = 4,
            )
        assertEquals(
            "Reminder · Yearly Feb 29 9:00 AM (4x)",
            ReminderScheduleEngine.formatSummary(yearly, AlertType.NOTIFICATION),
        )

        val alertConfig = AlertConfig(alertType = AlertType.ALARM)
        assertEquals(AlertType.ALARM, alertConfig.alertType)
    }
}
