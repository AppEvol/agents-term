package com.appevol.agentsterm.ui.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.DateFormat as AndroidDateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.appevol.agentsterm.data.ChatMessage
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

// Matches Intent.EXTRA_TIMEZONE (API 30+), kept as a string literal for minSdk 24 compatibility.
private const val EXTRA_TIMEZONE = "time-zone"

/**
 * Formats message UTC epoch-millisecond timestamps into short local time strings (e.g. `2:05 AM` or
 * `14:05`) according to the phone's timezone, locale, and 12/24-hour clock setting.
 */
@Immutable
internal class MessageTimeFormatter
private constructor(
    val timeZoneId: String,
    private val rawOffsetMs: Int,
    private val dstSavingsMs: Int,
    val is24Hour: Boolean,
    val locale: Locale,
    private val dateFormat: DateFormat,
) {
    private val formatLock = Any()

    fun format(timestampMs: Long): String? {
        if (timestampMs <= 0L) return null
        val formatted = synchronized(formatLock) { dateFormat.format(Date(timestampMs)) }
        return normalizeTimeSpaces(formatted)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is MessageTimeFormatter) return false
        return timeZoneId == other.timeZoneId &&
            rawOffsetMs == other.rawOffsetMs &&
            dstSavingsMs == other.dstSavingsMs &&
            is24Hour == other.is24Hour &&
            locale == other.locale
    }

    override fun hashCode(): Int {
        var result = timeZoneId.hashCode()
        result = 31 * result + rawOffsetMs
        result = 31 * result + dstSavingsMs
        result = 31 * result + is24Hour.hashCode()
        result = 31 * result + locale.hashCode()
        return result
    }

    companion object {
        fun fromContext(
            context: Context,
            timeZoneOverride: TimeZone? = null,
        ): MessageTimeFormatter {
            val timeZone = (timeZoneOverride ?: TimeZone.getDefault()).clone() as TimeZone
            val locale = resolveContextLocale(context)
            val is24Hour = AndroidDateFormat.is24HourFormat(context)
            val format = AndroidDateFormat.getTimeFormat(context).apply { this.timeZone = timeZone }
            return MessageTimeFormatter(
                timeZoneId = timeZone.id,
                rawOffsetMs = timeZone.rawOffset,
                dstSavingsMs = timeZone.dstSavings,
                is24Hour = is24Hour,
                locale = locale,
                dateFormat = format,
            )
        }

        fun forSettings(
            timeZone: TimeZone = TimeZone.getDefault(),
            locale: Locale = Locale.getDefault(),
            is24Hour: Boolean = false,
        ): MessageTimeFormatter {
            val tz = timeZone.clone() as TimeZone
            val pattern = if (is24Hour) "HH:mm" else "h:mm a"
            val format = SimpleDateFormat(pattern, locale).apply { this.timeZone = tz }
            return MessageTimeFormatter(
                timeZoneId = tz.id,
                rawOffsetMs = tz.rawOffset,
                dstSavingsMs = tz.dstSavings,
                is24Hour = is24Hour,
                locale = locale,
                dateFormat = format,
            )
        }
    }
}

/**
 * Bundled fonts (`Plus Jakarta Sans`, `JetBrains Mono`, `Comic Neue`) do not ship a glyph for ICU's
 * narrow no-break space (`\u202F`). Replace ICU/NBSP spaces with a normal space so timestamps
 * render natively in every theme without font fallback; wrapping is prevented by `softWrap =
 * false`.
 */
private fun normalizeTimeSpaces(raw: String): String =
    raw.replace('\u202F', ' ').replace('\u00A0', ' ')

private fun resolveContextLocale(context: Context): Locale {
    val locales = context.resources.configuration.locales
    return if (!locales.isEmpty) locales[0] ?: Locale.getDefault() else Locale.getDefault()
}

internal fun parseTimeZoneOrNull(rawId: String?): TimeZone? {
    val trimmed = rawId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val tz = TimeZone.getTimeZone(trimmed)
    val explicitlyGmt =
        trimmed.equals("GMT", ignoreCase = true) ||
            trimmed.equals("UTC", ignoreCase = true) ||
            trimmed.startsWith("GMT+", ignoreCase = true) ||
            trimmed.startsWith("GMT-", ignoreCase = true)
    return if (tz.id == "GMT" && !explicitlyGmt) null else tz
}

internal fun resolveUserMessageTimestampMs(message: ChatMessage): Long =
    message.createdAt.takeIf { it > 0L } ?: message.updatedAt.takeIf { it > 0L } ?: 0L

internal fun resolveAssistantMessageTimestampMs(message: ChatMessage): Long =
    message.updatedAt.takeIf { it > 0L } ?: message.createdAt.takeIf { it > 0L } ?: 0L

/**
 * Workspace-scoped [MessageTimeFormatter] provided by [ChatWorkspaceContent].
 *
 * Uses [compositionLocalOf] so timezone or 12/24-hour clock changes only recompose message
 * timestamp leaves rather than the entire chat feed subtree.
 */
internal val LocalMessageTimeFormatter = compositionLocalOf<MessageTimeFormatter?> { null }

@Composable
internal fun rememberMessageTimeFormatter(): MessageTimeFormatter {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isInspection = LocalInspectionMode.current

    val formatterState =
        remember(context) { mutableStateOf(MessageTimeFormatter.fromContext(context)) }
    val refresh: (TimeZone?) -> Unit =
        remember(context, formatterState) {
            { timeZoneOverride ->
                val next = MessageTimeFormatter.fromContext(context, timeZoneOverride)
                if (next != formatterState.value) {
                    formatterState.value = next
                }
            }
        }

    LaunchedEffect(configuration, refresh) { refresh(null) }

    if (!isInspection) {
        DisposableEffect(context, lifecycleOwner, refresh) {
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context?, intent: Intent?) {
                        val tzOverride =
                            if (intent?.action == Intent.ACTION_TIMEZONE_CHANGED) {
                                parseTimeZoneOrNull(intent.getStringExtra(EXTRA_TIMEZONE))
                            } else {
                                null
                            }
                        refresh(tzOverride)
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_TIMEZONE_CHANGED)
                    addAction(Intent.ACTION_TIME_CHANGED)
                    addAction(Intent.ACTION_LOCALE_CHANGED)
                }
            val receiverRegistered = runCatching {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                true
            }
                .getOrDefault(false)

            val timeFormatUri = Settings.System.getUriFor(Settings.System.TIME_12_24)
            val contentObserver =
                object : ContentObserver(Handler(Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        refresh(null)
                    }
                }
            val observerRegistered =
                if (timeFormatUri != null) {
                    runCatching {
                            context.contentResolver.registerContentObserver(
                                timeFormatUri,
                                false,
                                contentObserver,
                            )
                            true
                        }
                        .getOrDefault(false)
                } else {
                    false
                }

            val lifecycleObserver = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    refresh(null)
                }
            }
            lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

            onDispose {
                lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
                if (observerRegistered) {
                    runCatching {
                        context.contentResolver.unregisterContentObserver(contentObserver)
                    }
                }
                if (receiverRegistered) {
                    runCatching { context.unregisterReceiver(receiver) }
                }
            }
        }
    }

    return formatterState.value
}
