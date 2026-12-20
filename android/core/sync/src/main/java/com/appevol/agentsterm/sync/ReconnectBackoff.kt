package com.appevol.agentsterm.sync

import kotlin.math.roundToLong
import kotlin.random.Random

const val DEFAULT_RECONNECT_BASE_DELAY_MS = 300L
const val DEFAULT_RECONNECT_MAX_DELAY_MS = 15_000L
const val DEFAULT_RECONNECT_JITTER_FRACTION = 0.25

/**
 * Computes an exponential reconnect delay capped at [maxDelayMs] with symmetric ±[jitterFraction]
 * jitter. Inject [randomUnit] in `[0.0, 1.0]` for deterministic tests (`0.5` disables jitter).
 */
fun computeReconnectBackoffDelayMs(
    baseDelayMs: Long,
    maxDelayMs: Long,
    attempt: Int,
    jitterFraction: Double = DEFAULT_RECONNECT_JITTER_FRACTION,
    randomUnit: () -> Double = { Random.nextDouble() },
): Long {
    if (baseDelayMs <= 0L || maxDelayMs <= 0L) return 0L
    val cappedBase = baseDelayMs.coerceAtMost(maxDelayMs)
    val exp = exponentialDelayMs(cappedBase, maxDelayMs, attempt)
    val clampedJitter = jitterFraction.coerceIn(0.0, 1.0)
    if (clampedJitter == 0.0) return exp
    val unit = randomUnit().coerceIn(0.0, 1.0)
    val factor = 1.0 + (unit * 2.0 - 1.0) * clampedJitter
    return (exp.toDouble() * factor).roundToLong().coerceIn(1L, maxDelayMs)
}

private fun exponentialDelayMs(baseDelayMs: Long, maxDelayMs: Long, attempt: Int): Long {
    var delay = baseDelayMs
    val steps = attempt.coerceAtLeast(0)
    repeat(steps) {
        if (delay >= maxDelayMs) return maxDelayMs
        delay = if (delay > maxDelayMs / 2L) maxDelayMs else delay * 2L
    }
    return delay
}
