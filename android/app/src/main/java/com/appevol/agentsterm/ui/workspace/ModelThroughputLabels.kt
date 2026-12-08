package com.appevol.agentsterm.ui.workspace

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.appevol.agentsterm.data.AgentKind
import com.appevol.agentsterm.data.ModelThroughput
import java.text.NumberFormat
import kotlinx.coroutines.delay

internal data class ModelThroughputLabels(
    val labels: Map<String, String>,
    val nextExpiryMs: Long?,
)

/**
 * Formats active throughput badges for [agent] at [nowMs], returning [emptyMap] with zero
 * allocations when no active rate matches.
 */
internal fun formatThroughputLabels(
    rates: List<ModelThroughput>,
    agent: AgentKind,
    nowMs: Long,
): ModelThroughputLabels {
    if (rates.isEmpty()) return ModelThroughputLabels(emptyMap(), null)
    var nextExpiry: Long? = null
    var labels: LinkedHashMap<String, String>? = null
    var numberFormat: NumberFormat? = null
    for (i in rates.indices) {
        val rate = rates[i]
        if (rate.agent != agent || rate.expiresAt <= nowMs) continue
        if (nextExpiry == null || rate.expiresAt < nextExpiry) {
            nextExpiry = rate.expiresAt
        }
        val formatter =
            numberFormat
                ?: NumberFormat.getNumberInstance()
                    .apply { maximumFractionDigits = 1 }
                    .also { numberFormat = it }
        val map = labels ?: LinkedHashMap<String, String>().also { labels = it }
        map[rate.model] = "${formatter.format(rate.tokensPerSecond)} tokens/s"
    }
    return ModelThroughputLabels(labels = labels ?: emptyMap(), nextExpiryMs = nextExpiry)
}

@Composable
internal fun rememberThroughputLabels(
    rates: List<ModelThroughput>,
    agent: AgentKind,
): Map<String, String> {
    var now by remember(rates, agent) { mutableLongStateOf(System.currentTimeMillis()) }
    val formatted = remember(rates, agent, now) { formatThroughputLabels(rates, agent, now) }
    val nextExpiry = formatted.nextExpiryMs
    LaunchedEffect(nextExpiry) {
        if (nextExpiry != null) {
            delay((nextExpiry - System.currentTimeMillis()).coerceAtLeast(0L))
            now = maxOf(System.currentTimeMillis(), nextExpiry)
        }
    }
    return formatted.labels
}
