package com.appevol.agentsterm.data

import java.util.Locale

fun formatUsagePercent(percent: Double): String {
    val clamped = percent.coerceIn(0.0, 100.0)
    if (clamped > 0.0 && clamped < 1.0) return "<1%"
    return "${kotlin.math.round(clamped).toInt()}%"
}

fun formatTimeUntilReset(
    resetsAtMs: Long?,
    nowMs: Long = System.currentTimeMillis(),
): String? {
    if (resetsAtMs == null || resetsAtMs <= 0L) return null
    val diffMs = resetsAtMs - nowMs
    if (diffMs <= 0L) return "Resets soon"
    val totalMinutes = diffMs / 60_000L
    if (totalMinutes < 1L) return "Resets in <1m"
    val days = totalMinutes / (60L * 24L)
    val hours = (totalMinutes % (60L * 24L)) / 60L
    val minutes = totalMinutes % 60L
    return when {
        days > 0L && hours > 0L -> "Resets in ${days}d ${hours}h"
        days > 0L -> "Resets in ${days}d"
        hours > 0L && minutes > 0L -> "Resets in ${hours}h ${minutes}m"
        hours > 0L -> "Resets in ${hours}h"
        else -> "Resets in ${minutes}m"
    }
}

fun findUsageForModel(
    modelId: String,
    items: List<AgentUsageItem>,
): AgentUsageItem? {
    val trimmed = modelId.trim()
    if (trimmed.isEmpty() || items.isEmpty()) return null
    items
        .firstOrNull { item ->
            item.modelIds.any { it.equals(trimmed, ignoreCase = true) }
        }
        ?.let {
            return it
        }
    return items.firstOrNull { item ->
        item.modelPrefixes.any { prefix ->
            prefix.isNotBlank() && trimmed.startsWith(prefix, ignoreCase = true)
        }
    }
}

/** Attachments can be sent when a daemon is connected and the tab runs an agent, not a shell. */
fun attachmentLimitsForTab(serverInfo: ServerInfo?, tab: TabRecord?): AttachmentLimits? {
    if (tab == null || tab.agent.isShell) return null
    return serverInfo?.attachments
}

fun formatAttachmentCount(count: Int): String =
    if (count == 1) "1 attachment" else "$count attachments"

fun formatAttachmentCount(attachments: List<MessageAttachment>): String {
    val count = attachments.size
    if (count == 0) return "0 attachments"
    val imageCount = attachments.count { it.isPreviewableImage }
    return when {
        imageCount == count -> if (count == 1) "1 image" else "$count images"
        imageCount == 0 -> if (count == 1) "1 file" else "$count files"
        else -> formatAttachmentCount(count)
    }
}

private const val BYTES_PER_KB = 1024L
private const val BYTES_PER_MB = 1024L * 1024L

fun formatAttachmentBytes(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return when {
        safe < BYTES_PER_KB -> "$safe B"
        safe < BYTES_PER_MB ->
            "${"%.1f".format(Locale.US, safe / BYTES_PER_KB.toDouble()).removeSuffix(".0")} KB"
        else -> "${"%.1f".format(Locale.US, safe / BYTES_PER_MB.toDouble()).removeSuffix(".0")} MB"
    }
}

fun formatRelativeClosedTime(
    closedAtMs: Long?,
    nowMs: Long = System.currentTimeMillis(),
): String {
    if (closedAtMs == null || closedAtMs <= 0L) return "recently"
    val elapsedMs = (nowMs - closedAtMs).coerceAtLeast(0L)
    return when {
        elapsedMs < 60_000L -> "just now"
        elapsedMs < 3_600_000L -> "${elapsedMs / 60_000L}m ago"
        elapsedMs < 86_400_000L -> "${elapsedMs / 3_600_000L}h ago"
        else -> "${elapsedMs / 86_400_000L}d ago"
    }
}

fun normalizeFsPath(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (trimmed == "/") return "/"
    val stripped = trimmed.trimEnd('/')
    return if (stripped.isEmpty() && trimmed.startsWith("/")) "/" else stripped
}

fun resolvePreferredNewTabCwd(
    lastCwd: String?,
    activeTabCwd: String?,
    homeCwd: String?,
): String =
    lastCwd?.trim()?.takeIf { it.isNotEmpty() }
        ?: activeTabCwd?.trim()?.takeIf { it.isNotEmpty() }
        ?: homeCwd?.trim()?.takeIf { it.isNotEmpty() }
        ?: "/home"
