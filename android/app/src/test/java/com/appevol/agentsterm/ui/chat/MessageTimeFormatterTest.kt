package com.appevol.agentsterm.ui.chat

import com.appevol.agentsterm.data.ChatMessage
import com.appevol.agentsterm.data.MessageRole
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MessageTimeFormatterTest {

    // 2026-01-15T10:05:00Z (winter: PST = UTC-8, EST = UTC-5, JST = UTC+9, IST = UTC+5:30)
    private val winterUtcMs = 1_768_471_500_000L

    // 2026-07-15T10:05:00Z (summer: PDT = UTC-7, EDT = UTC-4)
    private val summerUtcMs = 1_784_109_900_000L

    // 2026-01-15T00:05:00Z (midnight UTC)
    private val midnightUtcMs = 1_768_435_500_000L

    // 2026-01-15T12:30:00Z (noon UTC)
    private val noonUtcMs = 1_768_480_200_000L

    @Test
    fun format_convertsUtcToTargetTimeZoneAndHandlesDst() {
        val la12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = false,
            )
        assertEquals("2:05 AM", la12h.format(winterUtcMs))
        assertEquals("3:05 AM", la12h.format(summerUtcMs))

        val ny12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/New_York"),
                locale = Locale.US,
                is24Hour = false,
            )
        assertEquals("5:05 AM", ny12h.format(winterUtcMs))
        assertEquals("6:05 AM", ny12h.format(summerUtcMs))

        val tokyo12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("Asia/Tokyo"),
                locale = Locale.US,
                is24Hour = false,
            )
        assertEquals("7:05 PM", tokyo12h.format(winterUtcMs))

        val kolkata24h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("Asia/Kolkata"),
                locale = Locale.US,
                is24Hour = true,
            )
        assertEquals("15:35", kolkata24h.format(winterUtcMs))
    }

    @Test
    fun format_respects12HourAnd24HourSettingsAcrossMidnightAndNoon() {
        val utc12h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("UTC"),
                locale = Locale.US,
                is24Hour = false,
            )
        val utc24h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("UTC"),
                locale = Locale.US,
                is24Hour = true,
            )

        assertEquals("12:05 AM", utc12h.format(midnightUtcMs))
        assertEquals("00:05", utc24h.format(midnightUtcMs))

        assertEquals("12:30 PM", utc12h.format(noonUtcMs))
        assertEquals("12:30", utc24h.format(noonUtcMs))

        val tokyo24h =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("Asia/Tokyo"),
                locale = Locale.US,
                is24Hour = true,
            )
        assertEquals("19:05", tokyo24h.format(winterUtcMs))
    }

    @Test
    fun format_returnsNullForMissingOrNonPositiveTimestamps() {
        val formatter =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("UTC"),
                locale = Locale.US,
                is24Hour = false,
            )
        assertNull(formatter.format(0L))
        assertNull(formatter.format(-5_000L))
    }

    @Test
    fun resolveTimestamps_usesCreatedAtForUserAndCompletionUpdatedAtForAssistant() {
        val userMsg =
            ChatMessage(
                id = "u1",
                role = MessageRole.USER,
                createdAt = 1_700_000_000_000L,
                updatedAt = 1_700_000_060_000L,
            )
        assertEquals(1_700_000_000_000L, resolveUserMessageTimestampMs(userMsg))

        val userFallback =
            ChatMessage(
                id = "u2",
                role = MessageRole.USER,
                createdAt = 0L,
                updatedAt = 1_700_000_060_000L,
            )
        assertEquals(1_700_000_060_000L, resolveUserMessageTimestampMs(userFallback))

        val assistantMsg =
            ChatMessage(
                id = "a1",
                role = MessageRole.ASSISTANT,
                createdAt = 1_700_000_000_000L,
                updatedAt = 1_700_000_600_000L,
            )
        assertEquals(1_700_000_600_000L, resolveAssistantMessageTimestampMs(assistantMsg))

        val assistantFallback =
            ChatMessage(
                id = "a2",
                role = MessageRole.ASSISTANT,
                createdAt = 1_700_000_000_000L,
                updatedAt = 0L,
            )
        assertEquals(1_700_000_000_000L, resolveAssistantMessageTimestampMs(assistantFallback))

        assertEquals(0L, resolveUserMessageTimestampMs(ChatMessage(id = "u0")))
        assertEquals(0L, resolveAssistantMessageTimestampMs(ChatMessage(id = "a0")))
    }

    @Test
    fun equalityTracksTimeZoneClockModeAndLocale() {
        val base =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = false,
            )
        val same =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = false,
            )
        val differentTz =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/New_York"),
                locale = Locale.US,
                is24Hour = false,
            )
        val differentClock =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.US,
                is24Hour = true,
            )
        val differentLocale =
            MessageTimeFormatter.forSettings(
                timeZone = TimeZone.getTimeZone("America/Los_Angeles"),
                locale = Locale.UK,
                is24Hour = false,
            )

        assertEquals(base, same)
        assertEquals(base.hashCode(), same.hashCode())
        assertNotEquals(base, differentTz)
        assertNotEquals(base, differentClock)
        assertNotEquals(base, differentLocale)
    }

    @Test
    fun parseTimeZoneOrNull_rejectsUnknownIdsAndAcceptsValidZones() {
        assertEquals("America/Denver", parseTimeZoneOrNull("America/Denver")?.id)
        assertEquals("UTC", parseTimeZoneOrNull("UTC")?.id)
        assertEquals("GMT", parseTimeZoneOrNull("GMT")?.id)
        assertNull(parseTimeZoneOrNull(null))
        assertNull(parseTimeZoneOrNull("   "))
        assertNull(parseTimeZoneOrNull("Not/A_Real_Zone"))
    }
}
