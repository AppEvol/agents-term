package com.appevol.agentsterm.reminders

import com.appevol.agentsterm.data.AlertType
import com.appevol.agentsterm.data.LocalDateTimeEntry
import com.appevol.agentsterm.data.NoteStatus
import com.appevol.agentsterm.data.ReminderNote
import com.appevol.agentsterm.data.ReminderSchedule
import com.appevol.agentsterm.data.ScheduleRule
import com.appevol.agentsterm.data.Weekday
import java.util.TimeZone
import java.util.TreeSet

private const val MAX_SCHEDULE_RULES = 32
private const val MAX_INTERVAL = 366
private const val MS_PER_HOUR = 3_600_000L
private const val MS_PER_DAY = 86_400_000L
private const val NEXT_TRIGGER_SEARCH_DAYS = 5L * 366L
private const val MAX_TIMESTAMP_MS = 253_402_300_799_999L
private const val MAX_RULES_IN_SUMMARY = 3
private const val MAX_TIMES_IN_SUMMARY = 3

private val DEFAULT_ANCHOR_DATE = LocalYmd(2026, 1, 1)
private val VALID_TIMEZONE_IDS: Set<String> = TimeZone.getAvailableIDs().toHashSet()
private val MONTH_SHORT =
    arrayOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/**
 * Deterministic, API 24+ offline recurrence evaluator and summary formatter matching the Rust
 * daemon's `daemon/src/reminders/schedule.rs` and `summary.rs` semantics.
 */
object ReminderScheduleEngine {
    const val MAX_EXPANDED_OCCURRENCES = 512

    fun isOneShot(schedule: ReminderSchedule): Boolean {
        if (schedule.maxOccurrences == 1) return true
        if (schedule.rules.isEmpty()) return false
        val distinct = HashSet<Pair<String, String>>()
        for (rule in schedule.rules) {
            when (rule) {
                is ScheduleRule.Once -> distinct.add(rule.date to rule.time)
                is ScheduleRule.Dates -> rule.entries.forEach { distinct.add(it.date to it.time) }
                is ScheduleRule.Daily,
                is ScheduleRule.Weekly,
                is ScheduleRule.MonthlyDay,
                is ScheduleRule.MonthlyNthWeekday,
                is ScheduleRule.Yearly -> return false
            }
            if (distinct.size > 1) return false
        }
        return distinct.isNotEmpty()
    }

    fun nextTriggerAfter(
        schedule: ReminderSchedule,
        afterMs: Long,
        emittedCount: Int = 0,
    ): Long? {
        if (!isValidSchedule(schedule) || afterMs >= MAX_TIMESTAMP_MS) return null
        val fromMs = if (afterMs == Long.MAX_VALUE) MAX_TIMESTAMP_MS else afterMs + 1L
        val span = NEXT_TRIGGER_SEARCH_DAYS * MS_PER_DAY
        val toMs = if (fromMs > MAX_TIMESTAMP_MS - span) MAX_TIMESTAMP_MS else fromMs + span
        return expandWindow(schedule, fromMs, toMs, emittedCount, maxItems = 1).firstOrNull()
    }

    fun expandWindow(
        schedule: ReminderSchedule,
        fromMs: Long,
        toMs: Long,
        emittedCount: Int = 0,
        maxItems: Int = MAX_EXPANDED_OCCURRENCES,
    ): List<Long> {
        if (!isValidSchedule(schedule) || maxItems <= 0 || fromMs > toMs) return emptyList()
        val cap = maxItems.coerceAtMost(MAX_EXPANDED_OCCURRENCES)
        val effectiveCap =
            when (val maxOcc = schedule.maxOccurrences) {
                null -> cap
                else -> {
                    val remaining = (maxOcc - emittedCount).coerceAtLeast(0)
                    if (remaining == 0) return emptyList()
                    cap.coerceAtMost(remaining)
                }
            }
        val ctx = buildContext(schedule, fromMs, toMs, effectiveCap) ?: return emptyList()
        val merged = TreeSet<Long>()
        for (rule in schedule.rules) {
            expandRule(rule, ctx, merged)
        }
        return merged.take(ctx.effectiveCap)
    }

    fun nextEffectiveTriggerMs(note: ReminderNote, nowMs: Long): Long? {
        if (note.status != NoteStatus.ACTIVE) return null
        val activeSnooze = note.snoozedUntilMs?.takeIf { it > nowMs }
        val sched = note.schedule ?: return activeSnooze
        val anchor = note.lastDismissedAtMs?.let { maxOf(it, nowMs) } ?: nowMs
        val schedNext = nextTriggerAfter(sched, anchor, note.occurrenceCount)
        return when {
            schedNext != null && activeSnooze != null -> minOf(schedNext, activeSnooze)
            else -> schedNext ?: activeSnooze
        }
    }

    fun formatSummary(schedule: ReminderSchedule, alertType: AlertType): String =
        ReminderSummaryFormatter.format(schedule, alertType)
}

private data class LocalYmd(val year: Int, val month: Int, val day: Int) : Comparable<LocalYmd> {
    override fun compareTo(other: LocalYmd): Int =
        compareValuesBy(this, other, LocalYmd::year, LocalYmd::month, LocalYmd::day)

    fun toEpochDay(): Long {
        val y = year.toLong() - if (month <= 2) 1L else 0L
        val era = (if (y >= 0L) y else y - 399L) / 400L
        val yoe = y - era * 400L
        val m = month.toLong()
        val doy = (153L * (m + if (m > 2L) -3L else 9L) + 2L) / 5L + day.toLong() - 1L
        val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
        return era * 146_097L + doe - 719_468L
    }

    fun plusDays(days: Long): LocalYmd? {
        val res = fromEpochDay(toEpochDay() + days)
        return res.takeIf { it.year in 1..9999 }
    }

    fun mondayZeroOffset(): Int = remEuclid(toEpochDay() + 3L, 7L).toInt()

    companion object {
        fun fromEpochDay(epochDay: Long): LocalYmd {
            val z = epochDay + 719_468L
            val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
            val doe = z - era * 146_097L
            val yoe = (doe - doe / 1460L + doe / 36_524L - doe / 146_096L) / 365L
            val y = yoe + era * 400L
            val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
            val mp = (5L * doy + 2L) / 153L
            val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
            val m = (mp + if (mp < 10L) 3L else -9L).toInt()
            val finalYear = (y + if (m <= 2) 1L else 0L).toInt()
            return LocalYmd(finalYear, m, d)
        }
    }
}

private data class LocalHm(val hour: Int, val minute: Int) : Comparable<LocalHm> {
    override fun compareTo(other: LocalHm): Int =
        compareValuesBy(this, other, LocalHm::hour, LocalHm::minute)
}

private data class ScheduleBounds(
    val startDate: LocalYmd?,
    val endDate: LocalYmd?,
    val anchorDate: LocalYmd,
    val excludeDates: Set<LocalYmd>,
)

private class ExpansionContext(
    val tz: TimeZone,
    val bounds: ScheduleBounds,
    val searchStart: LocalYmd,
    val searchEnd: LocalYmd,
    val fromMs: Long,
    val toMs: Long,
    val effectiveCap: Int,
)

private fun isValidTimezone(tzName: String): Boolean =
    tzName.isNotEmpty() && tzName.trim() == tzName && tzName in VALID_TIMEZONE_IDS

private fun isValidDateBounds(schedule: ReminderSchedule): Boolean {
    val start = schedule.startDate?.let { parseLocalDate(it) ?: return false }
    val end = schedule.endDate?.let { parseLocalDate(it) ?: return false }
    if (start != null && end != null && start > end) return false
    return schedule.excludeDates.all { parseLocalDate(it) != null }
}

private fun isValidSchedule(schedule: ReminderSchedule): Boolean {
    val maxOcc = schedule.maxOccurrences
    val validCap = maxOcc == null || maxOcc > 0
    return isValidTimezone(schedule.timezone) &&
        schedule.rules.size in 1..MAX_SCHEDULE_RULES &&
        validCap &&
        isValidDateBounds(schedule) &&
        schedule.rules.all(::isValidRule)
}

private fun isValidRule(rule: ScheduleRule): Boolean =
    when (rule) {
        is ScheduleRule.Once ->
            parseLocalDate(rule.date) != null && parseLocalTime(rule.time) != null
        is ScheduleRule.Dates -> isValidDatesRule(rule.entries)
        is ScheduleRule.Daily -> rule.interval in 1..MAX_INTERVAL && areValidTimes(rule.times)
        is ScheduleRule.Weekly -> isValidWeeklyRule(rule)
        is ScheduleRule.MonthlyDay -> isValidMonthlyDayRule(rule)
        is ScheduleRule.MonthlyNthWeekday -> isValidMonthlyNthRule(rule)
        is ScheduleRule.Yearly -> isValidYearlyRule(rule)
    }

private fun isValidDatesRule(entries: List<LocalDateTimeEntry>): Boolean =
    entries.isNotEmpty() &&
        entries.all { parseLocalDate(it.date) != null && parseLocalTime(it.time) != null }

private fun isValidWeeklyRule(rule: ScheduleRule.Weekly): Boolean =
    rule.interval in 1..MAX_INTERVAL && rule.days.isNotEmpty() && areValidTimes(rule.times)

private fun isValidMonthlyDayRule(rule: ScheduleRule.MonthlyDay): Boolean =
    rule.interval in 1..MAX_INTERVAL &&
        rule.daysOfMonth.isNotEmpty() &&
        rule.daysOfMonth.all { it in 1..31 || it == -1 } &&
        areValidTimes(rule.times)

private fun isValidMonthlyNthRule(rule: ScheduleRule.MonthlyNthWeekday): Boolean =
    rule.interval in 1..MAX_INTERVAL &&
        (rule.nth in 1..5 || rule.nth == -1) &&
        areValidTimes(rule.times)

private fun isValidYearlyRule(rule: ScheduleRule.Yearly): Boolean =
    rule.interval in 1..MAX_INTERVAL &&
        rule.month in 1..12 &&
        rule.day in 1..31 &&
        areValidTimes(rule.times)

private fun areValidTimes(times: List<String>): Boolean =
    times.isNotEmpty() && times.all { parseLocalTime(it) != null }

private fun buildContext(
    schedule: ReminderSchedule,
    fromMs: Long,
    toMs: Long,
    effectiveCap: Int,
): ExpansionContext? {
    val tz = TimeZone.getTimeZone(schedule.timezone)
    val startDate = schedule.startDate?.let(::parseLocalDate)
    val endDate = schedule.endDate?.let(::parseLocalDate)
    val excludeDates = schedule.excludeDates.mapNotNullTo(HashSet()) { parseLocalDate(it) }
    val fromLocal = epochMsToLocalDate(fromMs, tz)
    val toLocal = epochMsToLocalDate(toMs, tz)
    var searchStart = fromLocal.plusDays(-1L) ?: fromLocal
    var searchEnd = toLocal.plusDays(1L) ?: toLocal
    if (startDate != null && startDate > searchStart) searchStart = startDate
    if (endDate != null && endDate < searchEnd) searchEnd = endDate
    if (searchStart > searchEnd) return null
    val bounds =
        ScheduleBounds(
            startDate = startDate,
            endDate = endDate,
            anchorDate = startDate ?: DEFAULT_ANCHOR_DATE,
            excludeDates = excludeDates,
        )
    return ExpansionContext(tz, bounds, searchStart, searchEnd, fromMs, toMs, effectiveCap)
}

private fun expandRule(rule: ScheduleRule, ctx: ExpansionContext, merged: TreeSet<Long>) {
    val ruleHits = TreeSet<Long>()
    when (rule) {
        is ScheduleRule.Once -> {
            val d = parseLocalDate(rule.date) ?: return
            val t = parseLocalTime(rule.time) ?: return
            recordCandidate(d, t, ctx, ruleHits)
        }
        is ScheduleRule.Dates -> {
            for (entry in rule.entries) {
                val d = parseLocalDate(entry.date) ?: continue
                val t = parseLocalTime(entry.time) ?: continue
                recordCandidate(d, t, ctx, ruleHits)
            }
        }
        is ScheduleRule.Daily -> expandDaily(rule.interval, rule.times, ctx, ruleHits)
        is ScheduleRule.Weekly -> expandWeekly(rule.interval, rule.days, rule.times, ctx, ruleHits)
        is ScheduleRule.MonthlyDay ->
            expandMonthlyDay(rule.interval, rule.daysOfMonth, rule.times, ctx, ruleHits)
        is ScheduleRule.MonthlyNthWeekday ->
            expandMonthlyNthWeekday(
                rule.interval,
                rule.nth,
                rule.weekday,
                rule.times,
                ctx,
                ruleHits,
            )
        is ScheduleRule.Yearly ->
            expandYearly(rule.interval, rule.month, rule.day, rule.times, ctx, ruleHits)
    }
    merged.addAll(ruleHits)
}

private fun expandDaily(
    interval: Int,
    times: List<String>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    val parsedTimes = parseSortedUniqueTimes(times)
    val intervalL = interval.toLong()
    val diff = ctx.searchStart.toEpochDay() - ctx.bounds.anchorDate.toEpochDay()
    val rem = remEuclid(diff, intervalL)
    val offset = if (rem == 0L) 0L else intervalL - rem
    var current = ctx.searchStart.plusDays(offset) ?: return
    var stopAfter: LocalYmd? = null

    while (current <= ctx.searchEnd) {
        recordDayTimes(current, parsedTimes, ctx, hits)
        val stop = checkStopAfterDay(current, hits.size, ctx.effectiveCap, stopAfter)
        stopAfter = stop.second
        if (stop.first) break
        current = current.plusDays(intervalL) ?: break
    }
}

private fun expandWeekly(
    interval: Int,
    days: List<Weekday>,
    times: List<String>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    val parsedTimes = parseSortedUniqueTimes(times)
    val sortedDays = days.distinct().sortedBy(::weekdayMondayOffset)
    val intervalL = interval.toLong()
    val anchorMonday = mondayOfWeek(ctx.bounds.anchorDate) ?: return
    val startMonday = mondayOfWeek(ctx.searchStart) ?: return
    val weekDiff = (startMonday.toEpochDay() - anchorMonday.toEpochDay()) / 7L
    val rem = remEuclid(weekDiff, intervalL)
    val weekOffset = if (rem == 0L) 0L else intervalL - rem
    var weekMonday = startMonday.plusDays(weekOffset * 7L) ?: return
    var stopAfter: LocalYmd? = null

    while (weekMonday <= ctx.searchEnd) {
        val stop = recordWeekHits(weekMonday, sortedDays, parsedTimes, ctx, hits, stopAfter)
        stopAfter = stop.second
        if (stop.first) break
        weekMonday = weekMonday.plusDays(intervalL * 7L) ?: break
    }
}

private fun recordWeekHits(
    weekMonday: LocalYmd,
    sortedDays: List<Weekday>,
    parsedTimes: List<LocalHm>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
    initialStopAfter: LocalYmd?,
): Pair<Boolean, LocalYmd?> {
    var stopAfter = initialStopAfter
    for (wd in sortedDays) {
        val date = weekMonday.plusDays(weekdayMondayOffset(wd).toLong()) ?: continue
        if (date > ctx.searchEnd) break
        if (date >= ctx.searchStart) {
            recordDayTimes(date, parsedTimes, ctx, hits)
            val stop = checkStopAfterDay(date, hits.size, ctx.effectiveCap, stopAfter)
            stopAfter = stop.second
            if (stop.first) return true to stopAfter
        }
    }
    return false to stopAfter
}

private fun expandMonthlyDay(
    interval: Int,
    daysOfMonth: List<Int>,
    times: List<String>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    val parsedTimes = parseSortedUniqueTimes(times)
    val anchorM = yearMonthIndex(ctx.bounds.anchorDate.year, ctx.bounds.anchorDate.month)
    val startM = yearMonthIndex(ctx.searchStart.year, ctx.searchStart.month)
    val endM = yearMonthIndex(ctx.searchEnd.year, ctx.searchEnd.month)
    val rem = remEuclid((startM - anchorM).toLong(), interval.toLong()).toInt()
    var m = startM + if (rem == 0) 0 else interval - rem
    var stopAfter: LocalYmd? = null

    while (m <= endM) {
        val ym = yearMonthFromIndex(m) ?: break
        val dim = daysInMonth(ym.first, ym.second)
        val resolvedDays =
            daysOfMonth.mapTo(TreeSet()) { dom -> if (dom == -1) dim else dom.coerceAtMost(dim) }
        val stop =
            recordMonthDays(ym.first, ym.second, resolvedDays, parsedTimes, ctx, hits, stopAfter)
        stopAfter = stop.second
        if (stop.first) break
        m += interval
    }
}

private fun recordMonthDays(
    year: Int,
    month: Int,
    resolvedDays: TreeSet<Int>,
    parsedTimes: List<LocalHm>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
    initialStopAfter: LocalYmd?,
): Pair<Boolean, LocalYmd?> {
    var stopAfter = initialStopAfter
    for (day in resolvedDays) {
        val date = LocalYmd(year, month, day)
        if (date >= ctx.searchStart && date <= ctx.searchEnd) {
            recordDayTimes(date, parsedTimes, ctx, hits)
            val stop = checkStopAfterDay(date, hits.size, ctx.effectiveCap, stopAfter)
            stopAfter = stop.second
            if (stop.first) return true to stopAfter
        }
    }
    return false to stopAfter
}

private fun expandMonthlyNthWeekday(
    interval: Int,
    nth: Int,
    weekday: Weekday,
    times: List<String>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    val parsedTimes = parseSortedUniqueTimes(times)
    val anchorM = yearMonthIndex(ctx.bounds.anchorDate.year, ctx.bounds.anchorDate.month)
    val startM = yearMonthIndex(ctx.searchStart.year, ctx.searchStart.month)
    val endM = yearMonthIndex(ctx.searchEnd.year, ctx.searchEnd.month)
    val rem = remEuclid((startM - anchorM).toLong(), interval.toLong()).toInt()
    var m = startM + if (rem == 0) 0 else interval - rem
    var stopAfter: LocalYmd? = null

    while (m <= endM) {
        val ym = yearMonthFromIndex(m) ?: break
        val date = nthWeekdayOfMonth(ym.first, ym.second, nth, weekday)
        if (date != null && date >= ctx.searchStart && date <= ctx.searchEnd) {
            recordDayTimes(date, parsedTimes, ctx, hits)
            val stop = checkStopAfterDay(date, hits.size, ctx.effectiveCap, stopAfter)
            stopAfter = stop.second
            if (stop.first) break
        }
        m += interval
    }
}

private fun expandYearly(
    interval: Int,
    month: Int,
    day: Int,
    times: List<String>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    val parsedTimes = parseSortedUniqueTimes(times)
    val anchorY = ctx.bounds.anchorDate.year
    val startY = ctx.searchStart.year
    val endY = ctx.searchEnd.year
    val rem = remEuclid((startY - anchorY).toLong(), interval.toLong()).toInt()
    var y = startY + if (rem == 0) 0 else interval - rem
    var stopAfter: LocalYmd? = null

    while (y <= endY && y <= 9999) {
        val clampedDay = day.coerceAtMost(daysInMonth(y, month))
        val date = LocalYmd(y, month, clampedDay)
        if (date >= ctx.searchStart && date <= ctx.searchEnd) {
            recordDayTimes(date, parsedTimes, ctx, hits)
            val stop = checkStopAfterDay(date, hits.size, ctx.effectiveCap, stopAfter)
            stopAfter = stop.second
            if (stop.first) break
        }
        y += interval
    }
}

private fun nthWeekdayOfMonth(year: Int, month: Int, nth: Int, weekday: Weekday): LocalYmd? {
    val dim = daysInMonth(year, month)
    val targetWd = weekdayMondayOffset(weekday)
    val day =
        if (nth > 0) {
            val firstWd = LocalYmd(year, month, 1).mondayZeroOffset()
            val delta = remEuclid((targetWd - firstWd).toLong(), 7L).toInt()
            val candidate = 1 + delta + (nth - 1) * 7
            if (candidate > dim) return null
            candidate
        } else {
            val lastWd = LocalYmd(year, month, dim).mondayZeroOffset()
            val delta = remEuclid((lastWd - targetWd).toLong(), 7L).toInt()
            dim - delta
        }
    return LocalYmd(year, month, day)
}

private fun recordDayTimes(
    date: LocalYmd,
    times: List<LocalHm>,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    if (!isDateAllowed(date, ctx.bounds)) return
    for (time in times) {
        val ms = resolveLocalDateTimeMs(date, time, ctx.tz)
        if (ms in ctx.fromMs..ctx.toMs) hits.add(ms)
    }
}

private fun recordCandidate(
    date: LocalYmd,
    time: LocalHm,
    ctx: ExpansionContext,
    hits: TreeSet<Long>,
) {
    if (!isDateAllowed(date, ctx.bounds)) return
    val ms = resolveLocalDateTimeMs(date, time, ctx.tz)
    if (ms in ctx.fromMs..ctx.toMs) hits.add(ms)
}

private fun isDateAllowed(date: LocalYmd, bounds: ScheduleBounds): Boolean {
    if (bounds.startDate != null && date < bounds.startDate) return false
    if (bounds.endDate != null && date > bounds.endDate) return false
    return date !in bounds.excludeDates
}

private fun checkStopAfterDay(
    date: LocalYmd,
    hitCount: Int,
    effectiveCap: Int,
    stopAfter: LocalYmd?,
): Pair<Boolean, LocalYmd?> {
    if (stopAfter != null) return (date >= stopAfter) to stopAfter
    if (hitCount >= effectiveCap) return false to (date.plusDays(1L) ?: date)
    return false to null
}

/**
 * Resolves a civil date + wall-clock time in [tz] using compatible DST disambiguation:
 * - Fall-back fold: selects the earlier UTC instant (pre-transition offset).
 * - Spring-forward gap: shifts forward by the gap duration (`localMs - offBefore`).
 */
private fun resolveLocalDateTimeMs(date: LocalYmd, time: LocalHm, tz: TimeZone): Long {
    val localMs = date.toEpochDay() * MS_PER_DAY + (time.hour * 60L + time.minute) * 60_000L
    val base = localMs - tz.rawOffset.toLong()
    val sampledOffsets =
        longArrayOf(
                tz.getOffset(base - 3L * MS_PER_HOUR).toLong(),
                tz.getOffset(base - MS_PER_HOUR).toLong(),
                tz.getOffset(base).toLong(),
                tz.getOffset(base + MS_PER_HOUR).toLong(),
                tz.getOffset(base + 3L * MS_PER_HOUR).toLong(),
            )
            .distinct()
    var earliestValid: Long? = null
    var maxOffset = Long.MIN_VALUE
    for (off in sampledOffsets) {
        if (off > maxOffset) maxOffset = off
        val candidate = localMs - off
        if (tz.getOffset(candidate).toLong() == off) {
            if (earliestValid == null || candidate < earliestValid) earliestValid = candidate
        }
    }
    if (earliestValid != null) return earliestValid
    val offBefore = tz.getOffset(localMs - maxOffset).toLong()
    return localMs - offBefore
}

private fun epochMsToLocalDate(epochMs: Long, tz: TimeZone): LocalYmd {
    val localMs = epochMs + tz.getOffset(epochMs).toLong()
    return LocalYmd.fromEpochDay(floorDiv(localMs, MS_PER_DAY))
}

private fun parseSortedUniqueTimes(times: List<String>): List<LocalHm> =
    times.mapNotNullTo(TreeSet()) { parseLocalTime(it) }.toList()

private fun parseLocalDate(raw: String): LocalYmd? {
    if (raw.length != 10 || raw[4] != '-' || raw[7] != '-') return null
    val y = parseUnsignedDigits(raw, 0, 4) ?: return null
    val m = parseUnsignedDigits(raw, 5, 7) ?: return null
    val d = parseUnsignedDigits(raw, 8, 10) ?: return null
    if (y < 1 || m !in 1..12) return null
    val dim = daysInMonth(y, m)
    return if (d in 1..dim) LocalYmd(y, m, d) else null
}

private fun parseLocalTime(raw: String): LocalHm? {
    if (raw.length != 5 || raw[2] != ':') return null
    val h = parseUnsignedDigits(raw, 0, 2) ?: return null
    val m = parseUnsignedDigits(raw, 3, 5) ?: return null
    return if (h in 0..23 && m in 0..59) LocalHm(h, m) else null
}

private fun parseUnsignedDigits(raw: String, start: Int, end: Int): Int? {
    var acc = 0
    for (i in start until end) {
        val c = raw[i]
        if (c !in '0'..'9') return null
        acc = acc * 10 + (c - '0')
    }
    return acc
}

private fun daysInMonth(year: Int, month: Int): Int =
    when (month) {
        1,
        3,
        5,
        7,
        8,
        10,
        12 -> 31
        4,
        6,
        9,
        11 -> 30
        2 -> if (isLeapYear(year)) 29 else 28
        else -> 0
    }

private fun isLeapYear(year: Int): Boolean = (year % 4 == 0 && year % 100 != 0) || year % 400 == 0

private fun mondayOfWeek(date: LocalYmd): LocalYmd? =
    date.plusDays(-date.mondayZeroOffset().toLong())

private fun weekdayMondayOffset(wd: Weekday): Int =
    when (wd) {
        Weekday.MON -> 0
        Weekday.TUE -> 1
        Weekday.WED -> 2
        Weekday.THU -> 3
        Weekday.FRI -> 4
        Weekday.SAT -> 5
        Weekday.SUN -> 6
    }

private fun yearMonthIndex(year: Int, month: Int): Int = year * 12 + (month - 1)

private fun yearMonthFromIndex(idx: Int): Pair<Int, Int>? {
    val year = floorDiv(idx.toLong(), 12L).toInt()
    val month = remEuclid(idx.toLong(), 12L).toInt() + 1
    return if (year in 1..9999) year to month else null
}

private fun floorDiv(a: Long, b: Long): Long {
    val q = a / b
    return if ((a xor b) < 0L && q * b != a) q - 1L else q
}

private fun remEuclid(a: Long, b: Long): Long {
    val r = a % b
    return if (r < 0L) r + b else r
}

private object ReminderSummaryFormatter {
    fun format(schedule: ReminderSchedule, alertType: AlertType): String {
        val prefix = if (alertType == AlertType.ALARM) "Alarm" else "Reminder"
        if (schedule.rules.isEmpty()) return prefix
        val rulesText = formatRules(schedule.rules)
        val boundsSuffix = formatBoundsSuffix(schedule)
        return if (boundsSuffix.isEmpty()) {
            "$prefix · $rulesText"
        } else {
            "$prefix · $rulesText ($boundsSuffix)"
        }
    }

    private fun formatRules(rules: List<ScheduleRule>): String {
        if (rules.size <= MAX_RULES_IN_SUMMARY) {
            return rules.joinToString("; ", transform = ::formatRule)
        }
        val head = rules.take(2).map(::formatRule)
        return (head + "+${rules.size - 2} more").joinToString("; ")
    }

    private fun formatRule(rule: ScheduleRule): String =
        when (rule) {
            is ScheduleRule.Once ->
                "${formatShortDate(rule.date, true)} ${formatTime12h(rule.time)}"
            is ScheduleRule.Dates -> formatDatesRule(rule.entries)
            is ScheduleRule.Daily -> {
                val t = formatTimes(rule.times)
                if (rule.interval <= 1) "Daily $t" else "Every ${rule.interval} days $t"
            }
            is ScheduleRule.Weekly -> {
                val daysStr = formatWeekdays(rule.days, rule.interval)
                val t = formatTimes(rule.times)
                if (rule.interval <= 1) "$daysStr $t"
                else "Every ${rule.interval} weeks $daysStr $t"
            }
            is ScheduleRule.MonthlyDay -> {
                val daysStr = formatDaysOfMonth(rule.daysOfMonth)
                val t = formatTimes(rule.times)
                if (rule.interval <= 1) "Monthly $daysStr $t"
                else "Every ${rule.interval} months $daysStr $t"
            }
            is ScheduleRule.MonthlyNthWeekday -> {
                val nthStr = formatNth(rule.nth)
                val wd = weekdayShort(rule.weekday)
                val t = formatTimes(rule.times)
                if (rule.interval <= 1) "Monthly $nthStr $wd $t"
                else "Every ${rule.interval} months $nthStr $wd $t"
            }
            is ScheduleRule.Yearly -> {
                val mon = monthShortName(rule.month)
                val t = formatTimes(rule.times)
                if (rule.interval <= 1) "Yearly $mon ${rule.day} $t"
                else "Every ${rule.interval} years $mon ${rule.day} $t"
            }
        }

    private fun formatDatesRule(entries: List<LocalDateTimeEntry>): String {
        if (entries.isEmpty()) return "Custom dates"
        val sorted =
            entries
                .sortedWith(compareBy(LocalDateTimeEntry::date, LocalDateTimeEntry::time))
                .distinct()
        return when (sorted.size) {
            1 -> "${formatShortDate(sorted[0].date, true)} ${formatTime12h(sorted[0].time)}"
            2 -> {
                val sameYear = sameYearStr(sorted[0].date, sorted[1].date)
                "${formatShortDate(sorted[0].date, !sameYear)} ${formatTime12h(sorted[0].time)}, " +
                    "${formatShortDate(sorted[1].date, !sameYear)} ${formatTime12h(sorted[1].time)}"
            }
            else -> {
                val sameYear = sameYearStr(sorted.first().date, sorted.last().date)
                "${sorted.size} dates (${formatShortDate(sorted.first().date, !sameYear)} – " +
                    "${formatShortDate(sorted.last().date, !sameYear)})"
            }
        }
    }

    private fun formatWeekdays(days: List<Weekday>, interval: Int): String {
        val unique = days.distinct().sortedBy(::weekdayMondayOffset)
        val weekdays = listOf(Weekday.MON, Weekday.TUE, Weekday.WED, Weekday.THU, Weekday.FRI)
        val weekends = listOf(Weekday.SAT, Weekday.SUN)
        return when {
            unique == weekdays -> "Weekdays"
            unique == weekends -> "Weekends"
            unique.size == 7 -> if (interval <= 1) "Every day" else "Mon–Sun"
            else -> unique.joinToString(", ", transform = ::weekdayShort)
        }
    }

    private fun formatDaysOfMonth(days: List<Int>): String {
        val pos = TreeSet<Int>()
        var hasLast = false
        for (d in days) {
            if (d == -1) hasLast = true else pos.add(d)
        }
        val parts = pos.mapTo(ArrayList(pos.size + 1), ::formatOrdinal)
        if (hasLast) parts.add("last day")
        return parts.joinToString(", ")
    }

    private fun formatTimes(times: List<String>): String {
        val sorted = times.toSortedSet().toList()
        if (sorted.size <= MAX_TIMES_IN_SUMMARY) {
            return sorted.joinToString(", ", transform = ::formatTime12h)
        }
        val extra = sorted.size - 2
        return (sorted.take(2).map(::formatTime12h) + "+$extra more").joinToString(", ")
    }

    private fun formatTime12h(raw: String): String {
        val hm = parseLocalTime(raw) ?: return raw
        val (h12, meridiem) =
            when (hm.hour) {
                0 -> 12 to "AM"
                in 1..11 -> hm.hour to "AM"
                12 -> 12 to "PM"
                else -> (hm.hour - 12) to "PM"
            }
        val minStr = if (hm.minute < 10) "0${hm.minute}" else hm.minute.toString()
        return "$h12:$minStr $meridiem"
    }

    private fun formatShortDate(raw: String, includeYear: Boolean): String {
        val d = parseLocalDate(raw) ?: return raw
        val mon = monthShortName(d.month)
        return if (includeYear) "$mon ${d.day}, ${d.year}" else "$mon ${d.day}"
    }

    private fun sameYearStr(a: String, b: String): Boolean {
        val da = parseLocalDate(a) ?: return false
        val db = parseLocalDate(b) ?: return false
        return da.year == db.year
    }

    private fun formatBoundsSuffix(schedule: ReminderSchedule): String {
        val parts = ArrayList<String>(2)
        val start = schedule.startDate
        val end = schedule.endDate
        when {
            start != null && end != null -> {
                val sameYear = sameYearStr(start, end)
                parts.add(
                    "${formatShortDate(start, !sameYear)} – ${formatShortDate(end, !sameYear)}",
                )
            }
            start != null -> parts.add("from ${formatShortDate(start, true)}")
            end != null -> parts.add("until ${formatShortDate(end, true)}")
        }
        val maxOcc = schedule.maxOccurrences
        if (maxOcc != null && maxOcc > 1) parts.add("${maxOcc}x")
        return parts.joinToString(", ")
    }

    private fun formatNth(nth: Int): String =
        when (nth) {
            1 -> "1st"
            2 -> "2nd"
            3 -> "3rd"
            4 -> "4th"
            5 -> "5th"
            -1 -> "last"
            else -> "nth"
        }

    private fun formatOrdinal(day: Int): String {
        val suffix =
            when {
                day % 100 in 11..13 -> "th"
                day % 10 == 1 -> "st"
                day % 10 == 2 -> "nd"
                day % 10 == 3 -> "rd"
                else -> "th"
            }
        return "$day$suffix"
    }

    private fun monthShortName(month: Int): String = MONTH_SHORT.getOrNull(month - 1) ?: "???"

    private fun weekdayShort(wd: Weekday): String =
        when (wd) {
            Weekday.MON -> "Mon"
            Weekday.TUE -> "Tue"
            Weekday.WED -> "Wed"
            Weekday.THU -> "Thu"
            Weekday.FRI -> "Fri"
            Weekday.SAT -> "Sat"
            Weekday.SUN -> "Sun"
        }
}
