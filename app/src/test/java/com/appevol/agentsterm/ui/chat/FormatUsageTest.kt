package com.appevol.agentsterm.ui.chat

import com.appevol.agentsterm.data.UsageStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FormatUsageTest {
    @Test
    fun formatCompactTokenCount_formatsSmallExactAndLargeCompact() {
        assertEquals("0", formatCompactTokenCount(0L))
        assertEquals("110", formatCompactTokenCount(110L))
        assertEquals("999", formatCompactTokenCount(999L))
        assertEquals("1k", formatCompactTokenCount(1_000L))
        assertEquals("4.5k", formatCompactTokenCount(4_500L))
        assertEquals("10k", formatCompactTokenCount(9_950L))
        assertEquals("412k", formatCompactTokenCount(412_000L))
        assertEquals("1M", formatCompactTokenCount(999_500L))
        assertEquals("1M", formatCompactTokenCount(1_000_000L))
        assertEquals("1.3M", formatCompactTokenCount(1_250_000L))
    }

    @Test
    fun formatUsage_showsPerMessageCostAndCachedTokens() {
        val summary =
            formatUsage(
                UsageStats(
                    inputTokens = 8L,
                    cachedInputTokens = 412_000L,
                    outputTokens = 2_129L,
                    costUsd = 0.02,
                    sessionCostUsd = 19.9784,
                    durationMs = 27_700L,
                ),
            )
        assertEquals("8 in + 412k cached · 2129 out · $0.0200 · 27.7s", summary)
    }

    @Test
    fun formatUsage_labelsSessionTotalWhenPerMessageCostIsUnavailable() {
        val summary =
            formatUsage(
                UsageStats(
                    inputTokens = 8L,
                    cachedInputTokens = 412_000L,
                    outputTokens = 2_129L,
                    costUsd = null,
                    sessionCostUsd = 19.9784,
                    durationMs = 27_700L,
                ),
            )
        assertEquals("8 in + 412k cached · 2129 out · $19.9784 total · 27.7s", summary)
    }

    @Test
    fun formatUsage_omitsZeroCachedTokensAndHandlesMinimalStats() {
        assertEquals(
            "120 in · 45 out · 450ms",
            formatUsage(
                UsageStats(
                    inputTokens = 120L,
                    cachedInputTokens = 0L,
                    outputTokens = 45L,
                    durationMs = 450L,
                ),
            ),
        )
        assertEquals(
            "2 in + 110 cached · 50 out · $0.0100",
            formatUsage(
                UsageStats(
                    inputTokens = 2L,
                    cachedInputTokens = 110L,
                    outputTokens = 50L,
                    costUsd = 0.01,
                ),
            ),
        )
        assertEquals("18ms", formatUsage(UsageStats(durationMs = 18L)))
        assertNull(formatUsage(UsageStats()))
        assertNull(formatUsage(null))
    }
}
