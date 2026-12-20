package com.appevol.agentsterm.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectBackoffTest {

    @Test
    fun defaultConstantsMatchFastJitteredSchedule() {
        assertEquals(300L, DEFAULT_RECONNECT_BASE_DELAY_MS)
        assertEquals(15_000L, DEFAULT_RECONNECT_MAX_DELAY_MS)
        assertEquals(0.25, DEFAULT_RECONNECT_JITTER_FRACTION, 0.0)
    }

    @Test
    fun midpointRandomUnitProducesExactExponentialSchedule() {
        val delays =
            (0..7).map { attempt ->
                computeReconnectBackoffDelayMs(
                    baseDelayMs = DEFAULT_RECONNECT_BASE_DELAY_MS,
                    maxDelayMs = DEFAULT_RECONNECT_MAX_DELAY_MS,
                    attempt = attempt,
                    randomUnit = { 0.5 },
                )
            }
        assertEquals(
            listOf(300L, 600L, 1_200L, 2_400L, 4_800L, 9_600L, 15_000L, 15_000L),
            delays,
        )
    }

    @Test
    fun symmetricJitterStaysWithinBoundsAndCapsAtMaxDelay() {
        val minFirst =
            computeReconnectBackoffDelayMs(
                baseDelayMs = 300L,
                maxDelayMs = 15_000L,
                attempt = 0,
                randomUnit = { 0.0 },
            )
        val maxFirst =
            computeReconnectBackoffDelayMs(
                baseDelayMs = 300L,
                maxDelayMs = 15_000L,
                attempt = 0,
                randomUnit = { 1.0 },
            )
        val minCapped =
            computeReconnectBackoffDelayMs(
                baseDelayMs = 300L,
                maxDelayMs = 15_000L,
                attempt = 10,
                randomUnit = { 0.0 },
            )
        val maxCapped =
            computeReconnectBackoffDelayMs(
                baseDelayMs = 300L,
                maxDelayMs = 15_000L,
                attempt = 10,
                randomUnit = { 1.0 },
            )
        assertEquals(225L, minFirst)
        assertEquals(375L, maxFirst)
        assertEquals(11_250L, minCapped)
        assertEquals(15_000L, maxCapped)
        assertTrue(minFirst < maxFirst)
    }

    @Test
    fun zeroOrNegativeInputsReturnZero() {
        assertEquals(0L, computeReconnectBackoffDelayMs(0L, 15_000L, attempt = 2))
        assertEquals(0L, computeReconnectBackoffDelayMs(300L, 0L, attempt = 2))
        assertEquals(0L, computeReconnectBackoffDelayMs(-5L, 15_000L, attempt = 0))
    }

    @Test
    fun outOfRangeRandomAndAttemptAreSafelyClamped() {
        val low =
            computeReconnectBackoffDelayMs(
                baseDelayMs = 300L,
                maxDelayMs = 15_000L,
                attempt = -3,
                randomUnit = { -10.0 },
            )
        val high =
            computeReconnectBackoffDelayMs(
                baseDelayMs = 300L,
                maxDelayMs = 15_000L,
                attempt = 500,
                randomUnit = { 10.0 },
            )
        assertEquals(225L, low)
        assertEquals(15_000L, high)
    }
}
