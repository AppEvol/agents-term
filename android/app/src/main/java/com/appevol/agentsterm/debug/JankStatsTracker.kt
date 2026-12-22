package com.appevol.agentsterm.debug

import com.appevol.agentsterm.data.debug.DebugRecorder
import com.appevol.agentsterm.data.debug.formatIsoUtc
import java.util.Locale
import kotlin.math.roundToLong

/** A single janky frame sample retained in [JankStatsTracker]'s bounded ring buffer. */
data class JankFrameSample(
    val ts: Long,
    val isoTime: String,
    val durationMs: Double,
    val screen: String,
    val states: Map<String, String>,
)

/** Per-screen frame and jank totals. */
data class ScreenJankStats(
    val totalFrames: Long,
    val jankyFrames: Long,
    val maxDurationMs: Double,
) {
    val jankPercent: Double
        get() = if (totalFrames <= 0L) 0.0 else (jankyFrames * 100.0) / totalFrames
}

/** Point-in-time snapshot of frame jank metrics collected by AndroidX JankStats. */
data class JankStatsSnapshot(
    val totalFrames: Long,
    val jankyFrames: Long,
    val maxFrameDurationMs: Double,
    val byScreen: Map<String, ScreenJankStats>,
    val recentJank: List<JankFrameSample>,
) {
    val jankPercent: Double
        get() = if (totalFrames <= 0L) 0.0 else (jankyFrames * 100.0) / totalFrames

    fun summaryLine(): String =
        String.format(
            Locale.US,
            "frames=%d janky=%d (%.1f%%) max=%.1fms",
            totalFrames,
            jankyFrames,
            jankPercent,
            maxFrameDurationMs,
        )

    fun toMap(): Map<String, Any?> =
        mapOf(
            "totalFrames" to totalFrames,
            "jankyFrames" to jankyFrames,
            "jankPercent" to roundTenth(jankPercent),
            "maxFrameDurationMs" to roundTenth(maxFrameDurationMs),
            "byScreen" to
                byScreen.mapValues { (_, stats) ->
                    mapOf(
                        "totalFrames" to stats.totalFrames,
                        "jankyFrames" to stats.jankyFrames,
                        "jankPercent" to roundTenth(stats.jankPercent),
                        "maxDurationMs" to roundTenth(stats.maxDurationMs),
                    )
                },
            "recentJank" to
                recentJank.map { sample ->
                    mapOf(
                        "ts" to sample.ts,
                        "isoTime" to sample.isoTime,
                        "durationMs" to roundTenth(sample.durationMs),
                        "screen" to sample.screen,
                        "states" to sample.states,
                    )
                },
        )
}

/**
 * Thread-safe aggregator for AndroidX JankStats frame callbacks.
 *
 * Pure JVM (no Android framework dependencies) so it can be unit-tested directly and exposed
 * through [AppStateReporter] and debug dump uploads. Severe jank frames are also logged into
 * [debugRecorder] with rate limiting so a slow device never floods the debug buffer.
 */
class JankStatsTracker(
    private val debugRecorder: DebugRecorder? = null,
    private val maxRecentJank: Int = DEFAULT_MAX_RECENT_JANK,
    private val severeJankThresholdMs: Double = DEFAULT_SEVERE_JANK_THRESHOLD_MS,
    private val logMinIntervalMs: Long = DEFAULT_LOG_MIN_INTERVAL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private var totalFrames: Long = 0L
    private var jankyFrames: Long = 0L
    private var maxFrameDurationMs: Double = 0.0
    private val screenCounts = LinkedHashMap<String, MutableScreenCounts>()
    private val recentJank = ArrayDeque<JankFrameSample>()
    private var lastSevereLogAtMs: Long = Long.MIN_VALUE

    fun recordFrame(
        durationMs: Double,
        isJank: Boolean,
        states: Map<String, String> = emptyMap(),
        tsMs: Long = clockMs(),
    ) {
        val safeDurationMs = if (durationMs.isFinite() && durationMs >= 0.0) durationMs else 0.0
        val screen = states[STATE_KEY_SCREEN]?.takeIf { it.isNotBlank() } ?: UNKNOWN_SCREEN
        var severeLogDetail: String? = null

        synchronized(lock) {
            totalFrames++
            if (safeDurationMs > maxFrameDurationMs) {
                maxFrameDurationMs = safeDurationMs
            }
            val counts = screenCounts.getOrPut(screen) { MutableScreenCounts() }
            counts.totalFrames++
            if (safeDurationMs > counts.maxDurationMs) {
                counts.maxDurationMs = safeDurationMs
            }

            if (isJank) {
                jankyFrames++
                counts.jankyFrames++
                if (maxRecentJank > 0) {
                    if (recentJank.size >= maxRecentJank) {
                        recentJank.removeFirst()
                    }
                    recentJank.addLast(
                        JankFrameSample(
                            ts = tsMs,
                            isoTime = formatIsoUtc(tsMs),
                            durationMs = safeDurationMs,
                            screen = screen,
                            states = LinkedHashMap(states),
                        ),
                    )
                }
                val canLog =
                    debugRecorder != null &&
                        safeDurationMs >= severeJankThresholdMs &&
                        (lastSevereLogAtMs == Long.MIN_VALUE ||
                            tsMs - lastSevereLogAtMs >= logMinIntervalMs)
                if (canLog) {
                    lastSevereLogAtMs = tsMs
                    severeLogDetail =
                        String.format(
                            Locale.US,
                            "Janky frame %.1fms on %s (janky=%d/%d)",
                            safeDurationMs,
                            screen,
                            jankyFrames,
                            totalFrames,
                        )
                }
            }
        }

        if (severeLogDetail != null) {
            debugRecorder?.record(
                category = "perf",
                event = "jank_frame",
                detail = severeLogDetail,
                ts = tsMs,
            )
        }
    }

    fun snapshot(): JankStatsSnapshot =
        synchronized(lock) {
            JankStatsSnapshot(
                totalFrames = totalFrames,
                jankyFrames = jankyFrames,
                maxFrameDurationMs = maxFrameDurationMs,
                byScreen =
                    screenCounts.mapValues { (_, counts) ->
                        ScreenJankStats(
                            totalFrames = counts.totalFrames,
                            jankyFrames = counts.jankyFrames,
                            maxDurationMs = counts.maxDurationMs,
                        )
                    },
                recentJank = recentJank.toList(),
            )
        }

    fun reset() {
        synchronized(lock) {
            totalFrames = 0L
            jankyFrames = 0L
            maxFrameDurationMs = 0.0
            screenCounts.clear()
            recentJank.clear()
            lastSevereLogAtMs = Long.MIN_VALUE
        }
    }

    private class MutableScreenCounts(
        var totalFrames: Long = 0L,
        var jankyFrames: Long = 0L,
        var maxDurationMs: Double = 0.0,
    )

    companion object {
        const val STATE_KEY_SCREEN = "screen"
        private const val UNKNOWN_SCREEN = "unknown"
        private const val DEFAULT_MAX_RECENT_JANK = 25
        private const val DEFAULT_SEVERE_JANK_THRESHOLD_MS = 50.0
        private const val DEFAULT_LOG_MIN_INTERVAL_MS = 1_000L
    }
}

private fun roundTenth(value: Double): Double =
    if (!value.isFinite()) 0.0 else (value * 10.0).roundToLong() / 10.0
