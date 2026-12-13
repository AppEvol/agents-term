//! Deterministic, timezone-aware multi-rule reminder schedule validation and expansion.
//!
//! All wall-clock rules are evaluated in [`ReminderSchedule::timezone`] using
//! `jiff` compatible DST disambiguation (spring-forward gaps shift forward by
//! the gap duration; fall-back folds select the earlier offset), matching
//! `java.time.ZonedDateTime.of(localDate, localTime, zoneId)` on Android.

use std::collections::{BTreeSet, HashSet};

use jiff::civil::{Date, Time};
use jiff::tz::TimeZone;
use jiff::{SignedDuration, Timestamp};

use crate::protocol::{LocalDateTimeEntry, ReminderSchedule, ScheduleRule, Weekday};

/// Default lookahead horizon (in days) for conflict checks.
pub const DEFAULT_CONFLICT_HORIZON_DAYS: u32 = 60;
/// Maximum allowed lookahead horizon (in days) for conflict checks.
pub const MAX_CONFLICT_HORIZON_DAYS: u32 = 366;
/// Hard ceiling on expanded occurrences returned by a single window query.
pub const MAX_EXPANDED_OCCURRENCES: usize = 512;

const MAX_SCHEDULE_RULES: usize = 32;
const MAX_INTERVAL: u32 = 366;
const DEFAULT_ANCHOR_DATE: Date = Date::constant(2026, 1, 1);
const MS_PER_DAY: i64 = 86_400_000;
const SECS_PER_DAY: i64 = 86_400;
const NEXT_TRIGGER_SEARCH_DAYS: i64 = 5 * 366;

/// Validated, pre-parsed schedule metadata used during expansion.
struct ExpansionContext {
    tz: TimeZone,
    start_date: Option<Date>,
    end_date: Option<Date>,
    anchor_date: Date,
    exclude_dates: HashSet<Date>,
    search_start: Date,
    search_end: Date,
    from_ms: i64,
    to_ms: i64,
    effective_cap: usize,
}

/// Validates a [`ReminderSchedule`] before persisting or expanding it.
pub fn validate_schedule(schedule: &ReminderSchedule) -> Result<(), String> {
    let tz_name = schedule.timezone.as_str();
    if tz_name.is_empty() || tz_name.trim() != tz_name {
        return Err("schedule timezone must be a non-empty IANA timezone identifier".to_string());
    }
    TimeZone::get(tz_name).map_err(|_| format!("invalid IANA timezone '{tz_name}'"))?;

    if schedule.rules.is_empty() {
        return Err("schedule must contain at least one rule".to_string());
    }
    if schedule.rules.len() > MAX_SCHEDULE_RULES {
        return Err(format!(
            "schedule cannot contain more than {MAX_SCHEDULE_RULES} rules"
        ));
    }

    let start = match schedule.start_date.as_deref() {
        Some(raw) => Some(parse_local_date(raw, "start_date")?),
        None => None,
    };
    let end = match schedule.end_date.as_deref() {
        Some(raw) => Some(parse_local_date(raw, "end_date")?),
        None => None,
    };
    if let (Some(s), Some(e)) = (start, end) {
        if s > e {
            return Err("schedule start_date must be <= end_date".to_string());
        }
    }

    if schedule.max_occurrences == Some(0) {
        return Err("schedule max_occurrences must be >= 1".to_string());
    }

    for (idx, raw) in schedule.exclude_dates.iter().enumerate() {
        parse_local_date(raw, &format!("exclude_dates[{idx}]"))?;
    }

    for (idx, rule) in schedule.rules.iter().enumerate() {
        validate_rule(rule, idx)?;
    }

    Ok(())
}

/// Returns `true` when the schedule can only fire once (either `max_occurrences == Some(1)`,
/// or all rules are explicit `Once`/`Dates` entries resolving to at most one distinct local
/// date/time pair).
pub fn is_one_shot(schedule: &ReminderSchedule) -> bool {
    if schedule.max_occurrences == Some(1) {
        return true;
    }
    if schedule.rules.is_empty() {
        return false;
    }
    let mut distinct_entries: HashSet<(&str, &str)> = HashSet::new();
    for rule in &schedule.rules {
        match rule {
            ScheduleRule::Once { date, time } => {
                distinct_entries.insert((date.as_str(), time.as_str()));
            }
            ScheduleRule::Dates { entries } => {
                for entry in entries {
                    distinct_entries.insert((entry.date.as_str(), entry.time.as_str()));
                }
            }
            ScheduleRule::Daily { .. }
            | ScheduleRule::Weekly { .. }
            | ScheduleRule::MonthlyDay { .. }
            | ScheduleRule::MonthlyNthWeekday { .. }
            | ScheduleRule::Yearly { .. } => return false,
        }
        if distinct_entries.len() > 1 {
            return false;
        }
    }
    !distinct_entries.is_empty()
}

/// Deterministically expands all rules of `schedule` into sorted, deduplicated UTC epoch
/// millisecond instants within `[from_ms, to_ms]`.
///
/// Respects `start_date`, `end_date`, `exclude_dates`, and `max_occurrences` (accounting
/// for `emitted_count` already emitted occurrences), and caps results at
/// `max_items.min(MAX_EXPANDED_OCCURRENCES)`.
pub fn expand_schedule_window(
    schedule: &ReminderSchedule,
    from_ms: i64,
    to_ms: i64,
    emitted_count: u32,
    max_items: usize,
) -> Result<Vec<i64>, String> {
    validate_schedule(schedule)?;

    if max_items == 0 || from_ms > to_ms {
        return Ok(Vec::new());
    }

    let cap = max_items.min(MAX_EXPANDED_OCCURRENCES);
    let effective_cap = match schedule.max_occurrences {
        Some(max_occ) => {
            let remaining = max_occ.saturating_sub(emitted_count) as usize;
            if remaining == 0 {
                return Ok(Vec::new());
            }
            cap.min(remaining)
        }
        None => cap,
    };

    let Some(ctx) = build_expansion_context(schedule, from_ms, to_ms, effective_cap)? else {
        return Ok(Vec::new());
    };

    let mut merged: BTreeSet<i64> = BTreeSet::new();
    for rule in &schedule.rules {
        let rule_hits = expand_rule(rule, &ctx)?;
        merged.extend(rule_hits);
    }

    Ok(merged.into_iter().take(ctx.effective_cap).collect())
}

/// Returns the first scheduled trigger strictly greater than `after_ms` (searching up to
/// 5 years ahead to cover leap-year and multi-year rules).
pub fn next_trigger_after(
    schedule: &ReminderSchedule,
    after_ms: i64,
    emitted_count: u32,
) -> Result<Option<i64>, String> {
    validate_schedule(schedule)?;

    let max_ts_ms = Timestamp::MAX.as_millisecond();
    if after_ms >= max_ts_ms {
        return Ok(None);
    }

    let from_ms = after_ms.saturating_add(1);
    let to_ms = from_ms
        .saturating_add(NEXT_TRIGGER_SEARCH_DAYS.saturating_mul(MS_PER_DAY))
        .min(max_ts_ms);

    let hits = expand_schedule_window(schedule, from_ms, to_ms, emitted_count, 1)?;
    Ok(hits.into_iter().next())
}

fn validate_rule(rule: &ScheduleRule, idx: usize) -> Result<(), String> {
    match rule {
        ScheduleRule::Once { date, time } => {
            parse_local_date(date, &format!("rules[{idx}].date"))?;
            parse_local_time(time, &format!("rules[{idx}].time"))?;
        }
        ScheduleRule::Dates { entries } => {
            if entries.is_empty() {
                return Err(format!("rules[{idx}].entries must not be empty"));
            }
            for (e_idx, entry) in entries.iter().enumerate() {
                parse_local_date(&entry.date, &format!("rules[{idx}].entries[{e_idx}].date"))?;
                parse_local_time(&entry.time, &format!("rules[{idx}].entries[{e_idx}].time"))?;
            }
        }
        ScheduleRule::Daily { interval, times } => {
            validate_interval(*interval, idx)?;
            validate_times(times, idx)?;
        }
        ScheduleRule::Weekly {
            interval,
            days,
            times,
        } => {
            validate_interval(*interval, idx)?;
            if days.is_empty() {
                return Err(format!("rules[{idx}].days must not be empty"));
            }
            validate_times(times, idx)?;
        }
        ScheduleRule::MonthlyDay {
            interval,
            days_of_month,
            times,
        } => {
            validate_interval(*interval, idx)?;
            if days_of_month.is_empty() {
                return Err(format!("rules[{idx}].days_of_month must not be empty"));
            }
            for &dom in days_of_month {
                if !((1..=31).contains(&dom) || dom == -1) {
                    return Err(format!(
                        "rules[{idx}].days_of_month contains invalid day {dom} (expected 1..=31 or -1)"
                    ));
                }
            }
            validate_times(times, idx)?;
        }
        ScheduleRule::MonthlyNthWeekday {
            interval,
            nth,
            weekday: _,
            times,
        } => {
            validate_interval(*interval, idx)?;
            if !((1..=5).contains(nth) || *nth == -1) {
                return Err(format!("rules[{idx}].nth must be 1..=5 or -1 (got {nth})"));
            }
            validate_times(times, idx)?;
        }
        ScheduleRule::Yearly {
            interval,
            month,
            day,
            times,
        } => {
            validate_interval(*interval, idx)?;
            if !(1..=12).contains(month) {
                return Err(format!("rules[{idx}].month must be 1..=12 (got {month})"));
            }
            if !(1..=31).contains(day) {
                return Err(format!("rules[{idx}].day must be 1..=31 (got {day})"));
            }
            validate_times(times, idx)?;
        }
    }
    Ok(())
}

fn validate_interval(interval: u32, idx: usize) -> Result<(), String> {
    if !(1..=MAX_INTERVAL).contains(&interval) {
        return Err(format!(
            "rules[{idx}].interval must be between 1 and {MAX_INTERVAL} (got {interval})"
        ));
    }
    Ok(())
}

fn validate_times(times: &[String], idx: usize) -> Result<(), String> {
    if times.is_empty() {
        return Err(format!("rules[{idx}].times must not be empty"));
    }
    for (t_idx, raw) in times.iter().enumerate() {
        parse_local_time(raw, &format!("rules[{idx}].times[{t_idx}]"))?;
    }
    Ok(())
}

pub(super) fn parse_local_date(raw: &str, field: &str) -> Result<Date, String> {
    let bytes = raw.as_bytes();
    if bytes.len() != 10
        || bytes[4] != b'-'
        || bytes[7] != b'-'
        || !bytes[..4].iter().all(u8::is_ascii_digit)
        || !bytes[5..7].iter().all(u8::is_ascii_digit)
        || !bytes[8..10].iter().all(u8::is_ascii_digit)
    {
        return Err(format!("{field} must be YYYY-MM-DD (got '{raw}')"));
    }

    let year: i16 = raw[0..4]
        .parse()
        .map_err(|_| format!("{field} has invalid year in '{raw}'"))?;
    let month: i8 = raw[5..7]
        .parse()
        .map_err(|_| format!("{field} has invalid month in '{raw}'"))?;
    let day: i8 = raw[8..10]
        .parse()
        .map_err(|_| format!("{field} has invalid day in '{raw}'"))?;

    if year < 1 {
        return Err(format!("{field} year must be >= 0001 (got '{raw}')"));
    }

    Date::new(year, month, day)
        .map_err(|_| format!("{field} is not a valid calendar date: '{raw}'"))
}

pub(super) fn parse_local_time(raw: &str, field: &str) -> Result<Time, String> {
    let bytes = raw.as_bytes();
    if bytes.len() != 5
        || bytes[2] != b':'
        || !bytes[0..2].iter().all(u8::is_ascii_digit)
        || !bytes[3..5].iter().all(u8::is_ascii_digit)
    {
        return Err(format!("{field} must be HH:MM (got '{raw}')"));
    }

    let hour: i8 = raw[0..2]
        .parse()
        .map_err(|_| format!("{field} has invalid hour in '{raw}'"))?;
    let minute: i8 = raw[3..5]
        .parse()
        .map_err(|_| format!("{field} has invalid minute in '{raw}'"))?;

    if !(0..=23).contains(&hour) || !(0..=59).contains(&minute) {
        return Err(format!("{field} must be valid 24h HH:MM (got '{raw}')"));
    }

    Time::new(hour, minute, 0, 0).map_err(|_| format!("{field} is not a valid time: '{raw}'"))
}

fn build_expansion_context(
    schedule: &ReminderSchedule,
    from_ms: i64,
    to_ms: i64,
    effective_cap: usize,
) -> Result<Option<ExpansionContext>, String> {
    let tz = TimeZone::get(&schedule.timezone)
        .map_err(|_| format!("invalid IANA timezone '{}'", schedule.timezone))?;
    let start_date = match schedule.start_date.as_deref() {
        Some(raw) => Some(parse_local_date(raw, "start_date")?),
        None => None,
    };
    let end_date = match schedule.end_date.as_deref() {
        Some(raw) => Some(parse_local_date(raw, "end_date")?),
        None => None,
    };
    let mut exclude_dates = HashSet::with_capacity(schedule.exclude_dates.len());
    for (idx, raw) in schedule.exclude_dates.iter().enumerate() {
        exclude_dates.insert(parse_local_date(raw, &format!("exclude_dates[{idx}]"))?);
    }

    let from_ts = Timestamp::from_millisecond(from_ms)
        .map_err(|e| format!("invalid from_ms ({from_ms}): {e}"))?;
    let to_ts =
        Timestamp::from_millisecond(to_ms).map_err(|e| format!("invalid to_ms ({to_ms}): {e}"))?;

    let from_local_date = from_ts.to_zoned_datetime(tz.clone()).date();
    let to_local_date = to_ts.to_zoned_datetime(tz.clone()).date();

    let mut search_start = from_local_date.yesterday().unwrap_or(from_local_date);
    let mut search_end = to_local_date.tomorrow().unwrap_or(to_local_date);

    if let Some(s) = start_date {
        if s > search_start {
            search_start = s;
        }
    }
    if let Some(e) = end_date {
        if e < search_end {
            search_end = e;
        }
    }
    if search_start > search_end {
        return Ok(None);
    }

    let anchor_date = start_date.unwrap_or(DEFAULT_ANCHOR_DATE);

    Ok(Some(ExpansionContext {
        tz,
        start_date,
        end_date,
        anchor_date,
        exclude_dates,
        search_start,
        search_end,
        from_ms,
        to_ms,
        effective_cap,
    }))
}

fn expand_rule(rule: &ScheduleRule, ctx: &ExpansionContext) -> Result<BTreeSet<i64>, String> {
    match rule {
        ScheduleRule::Once { date, time } => expand_once(date, time, ctx),
        ScheduleRule::Dates { entries } => expand_dates(entries, ctx),
        ScheduleRule::Daily { interval, times } => expand_daily(*interval, times, ctx),
        ScheduleRule::Weekly {
            interval,
            days,
            times,
        } => expand_weekly(*interval, days, times, ctx),
        ScheduleRule::MonthlyDay {
            interval,
            days_of_month,
            times,
        } => expand_monthly_day(*interval, days_of_month, times, ctx),
        ScheduleRule::MonthlyNthWeekday {
            interval,
            nth,
            weekday,
            times,
        } => expand_monthly_nth_weekday(*interval, *nth, *weekday, times, ctx),
        ScheduleRule::Yearly {
            interval,
            month,
            day,
            times,
        } => expand_yearly(*interval, *month, *day, times, ctx),
    }
}

fn expand_once(date: &str, time: &str, ctx: &ExpansionContext) -> Result<BTreeSet<i64>, String> {
    let mut hits = BTreeSet::new();
    let d = parse_local_date(date, "date")?;
    let t = parse_local_time(time, "time")?;
    record_candidate(d, t, ctx, &mut hits)?;
    Ok(hits)
}

fn expand_dates(
    entries: &[LocalDateTimeEntry],
    ctx: &ExpansionContext,
) -> Result<BTreeSet<i64>, String> {
    let mut hits = BTreeSet::new();
    for entry in entries {
        let d = parse_local_date(&entry.date, "entries.date")?;
        let t = parse_local_time(&entry.time, "entries.time")?;
        record_candidate(d, t, ctx, &mut hits)?;
    }
    Ok(hits)
}

fn expand_daily(
    interval: u32,
    times: &[String],
    ctx: &ExpansionContext,
) -> Result<BTreeSet<i64>, String> {
    let parsed_times = parse_sorted_unique_times(times)?;
    let interval_i64 = i64::from(interval);
    let diff = days_since(ctx.search_start, ctx.anchor_date);
    let rem = diff.rem_euclid(interval_i64);
    let offset = if rem == 0 { 0 } else { interval_i64 - rem };
    let Some(mut current) = add_days(ctx.search_start, offset) else {
        return Ok(BTreeSet::new());
    };

    let mut hits = BTreeSet::new();
    let mut stop_after: Option<Date> = None;

    while current <= ctx.search_end {
        record_day_times(current, &parsed_times, ctx, &mut hits)?;
        if should_stop_after_day(current, hits.len(), ctx.effective_cap, &mut stop_after) {
            break;
        }
        let Some(next) = add_days(current, interval_i64) else {
            break;
        };
        current = next;
    }

    Ok(hits)
}

fn expand_weekly(
    interval: u32,
    days: &[Weekday],
    times: &[String],
    ctx: &ExpansionContext,
) -> Result<BTreeSet<i64>, String> {
    let parsed_times = parse_sorted_unique_times(times)?;
    let sorted_days: BTreeSet<Weekday> = days.iter().copied().collect();
    let interval_i64 = i64::from(interval);

    let anchor_monday = monday_of_week(ctx.anchor_date)?;
    let start_monday = monday_of_week(ctx.search_start)?;
    let week_diff = days_since(start_monday, anchor_monday) / 7;
    let rem = week_diff.rem_euclid(interval_i64);
    let week_offset = if rem == 0 { 0 } else { interval_i64 - rem };

    let Some(mut week_monday) = add_days(start_monday, week_offset.saturating_mul(7)) else {
        return Ok(BTreeSet::new());
    };

    let mut hits = BTreeSet::new();
    let mut stop_after: Option<Date> = None;

    while week_monday <= ctx.search_end {
        let mut stopped = false;
        for &wd in &sorted_days {
            let Some(date) = add_days(week_monday, weekday_monday_offset(wd)) else {
                continue;
            };
            if date < ctx.search_start {
                continue;
            }
            if date > ctx.search_end {
                break;
            }
            record_day_times(date, &parsed_times, ctx, &mut hits)?;
            if should_stop_after_day(date, hits.len(), ctx.effective_cap, &mut stop_after) {
                stopped = true;
                break;
            }
        }
        if stopped {
            break;
        }
        let Some(next_monday) = add_days(week_monday, interval_i64.saturating_mul(7)) else {
            break;
        };
        week_monday = next_monday;
    }

    Ok(hits)
}

fn expand_monthly_day(
    interval: u32,
    days_of_month: &[i32],
    times: &[String],
    ctx: &ExpansionContext,
) -> Result<BTreeSet<i64>, String> {
    let parsed_times = parse_sorted_unique_times(times)?;
    let interval_i32 = interval as i32;
    let anchor_m = year_month_index(ctx.anchor_date.year(), ctx.anchor_date.month());
    let start_m = year_month_index(ctx.search_start.year(), ctx.search_start.month());
    let end_m = year_month_index(ctx.search_end.year(), ctx.search_end.month());

    let diff = start_m - anchor_m;
    let rem = diff.rem_euclid(interval_i32);
    let mut m = start_m + if rem == 0 { 0 } else { interval_i32 - rem };

    let mut hits = BTreeSet::new();
    let mut stop_after: Option<Date> = None;

    while m <= end_m {
        let Some((year, month)) = year_month_from_index(m) else {
            break;
        };
        let dim = Date::new(year, month, 1)
            .map_err(|e| format!("failed to construct month {year}-{month}: {e}"))?
            .days_in_month();

        let mut resolved_days: BTreeSet<i8> = BTreeSet::new();
        for &dom in days_of_month {
            let day = if dom == -1 { dim } else { (dom as i8).min(dim) };
            resolved_days.insert(day);
        }

        let mut stopped = false;
        for day in resolved_days {
            let date = Date::new(year, month, day)
                .map_err(|e| format!("failed to construct date {year}-{month}-{day}: {e}"))?;
            if date < ctx.search_start || date > ctx.search_end {
                continue;
            }
            record_day_times(date, &parsed_times, ctx, &mut hits)?;
            if should_stop_after_day(date, hits.len(), ctx.effective_cap, &mut stop_after) {
                stopped = true;
                break;
            }
        }
        if stopped {
            break;
        }
        m = m.saturating_add(interval_i32);
    }

    Ok(hits)
}

fn expand_monthly_nth_weekday(
    interval: u32,
    nth: i32,
    weekday: Weekday,
    times: &[String],
    ctx: &ExpansionContext,
) -> Result<BTreeSet<i64>, String> {
    let parsed_times = parse_sorted_unique_times(times)?;
    let interval_i32 = interval as i32;
    let anchor_m = year_month_index(ctx.anchor_date.year(), ctx.anchor_date.month());
    let start_m = year_month_index(ctx.search_start.year(), ctx.search_start.month());
    let end_m = year_month_index(ctx.search_end.year(), ctx.search_end.month());

    let diff = start_m - anchor_m;
    let rem = diff.rem_euclid(interval_i32);
    let mut m = start_m + if rem == 0 { 0 } else { interval_i32 - rem };

    let mut hits = BTreeSet::new();
    let mut stop_after: Option<Date> = None;

    while m <= end_m {
        let Some((year, month)) = year_month_from_index(m) else {
            break;
        };
        if let Some(date) = nth_weekday_of_month(year, month, nth, weekday)? {
            if date >= ctx.search_start && date <= ctx.search_end {
                record_day_times(date, &parsed_times, ctx, &mut hits)?;
                if should_stop_after_day(date, hits.len(), ctx.effective_cap, &mut stop_after) {
                    break;
                }
            }
        }
        m = m.saturating_add(interval_i32);
    }

    Ok(hits)
}

fn expand_yearly(
    interval: u32,
    month: u32,
    day: u32,
    times: &[String],
    ctx: &ExpansionContext,
) -> Result<BTreeSet<i64>, String> {
    let parsed_times = parse_sorted_unique_times(times)?;
    let interval_i32 = interval as i32;
    let anchor_y = i32::from(ctx.anchor_date.year());
    let start_y = i32::from(ctx.search_start.year());
    let end_y = i32::from(ctx.search_end.year());

    let diff = start_y - anchor_y;
    let rem = diff.rem_euclid(interval_i32);
    let mut y = start_y + if rem == 0 { 0 } else { interval_i32 - rem };

    let month_i8 = month as i8;
    let day_i8 = day as i8;
    let mut hits = BTreeSet::new();
    let mut stop_after: Option<Date> = None;

    while y <= end_y && y <= 9999 {
        let year = y as i16;
        let dim = Date::new(year, month_i8, 1)
            .map_err(|e| format!("failed to construct year/month {year}-{month_i8}: {e}"))?
            .days_in_month();
        let clamped_day = day_i8.min(dim);
        let date = Date::new(year, month_i8, clamped_day).map_err(|e| {
            format!("failed to construct date {year}-{month_i8}-{clamped_day}: {e}")
        })?;

        if date >= ctx.search_start && date <= ctx.search_end {
            record_day_times(date, &parsed_times, ctx, &mut hits)?;
            if should_stop_after_day(date, hits.len(), ctx.effective_cap, &mut stop_after) {
                break;
            }
        }
        y = y.saturating_add(interval_i32);
    }

    Ok(hits)
}

fn nth_weekday_of_month(
    year: i16,
    month: i8,
    nth: i32,
    weekday: Weekday,
) -> Result<Option<Date>, String> {
    let first = Date::new(year, month, 1)
        .map_err(|e| format!("failed to construct first of month {year}-{month}: {e}"))?;
    let dim = first.days_in_month();
    let target_wd = weekday_monday_offset(weekday) as i8;

    let day = if nth > 0 {
        let first_wd = first.weekday().to_monday_zero_offset();
        let delta = (target_wd - first_wd).rem_euclid(7);
        let candidate = 1 + delta + (nth as i8 - 1) * 7;
        if candidate > dim {
            return Ok(None);
        }
        candidate
    } else {
        let last = Date::new(year, month, dim)
            .map_err(|e| format!("failed to construct last of month {year}-{month}: {e}"))?;
        let last_wd = last.weekday().to_monday_zero_offset();
        let delta = (last_wd - target_wd).rem_euclid(7);
        dim - delta
    };

    Date::new(year, month, day)
        .map(Some)
        .map_err(|e| format!("failed to construct date {year}-{month}-{day}: {e}"))
}

fn parse_sorted_unique_times(times: &[String]) -> Result<Vec<Time>, String> {
    let mut set = BTreeSet::new();
    for raw in times {
        set.insert(parse_local_time(raw, "times")?);
    }
    Ok(set.into_iter().collect())
}

fn record_day_times(
    date: Date,
    times: &[Time],
    ctx: &ExpansionContext,
    hits: &mut BTreeSet<i64>,
) -> Result<(), String> {
    if !is_date_allowed(date, ctx) {
        return Ok(());
    }
    for &time in times {
        let zdt = ctx
            .tz
            .to_ambiguous_zoned_datetime(date.to_datetime(time))
            .compatible()
            .map_err(|e| format!("failed to resolve {date} {time}: {e}"))?;
        let ms = zdt.timestamp().as_millisecond();
        if ms >= ctx.from_ms && ms <= ctx.to_ms {
            hits.insert(ms);
        }
    }
    Ok(())
}

fn record_candidate(
    date: Date,
    time: Time,
    ctx: &ExpansionContext,
    hits: &mut BTreeSet<i64>,
) -> Result<(), String> {
    if !is_date_allowed(date, ctx) {
        return Ok(());
    }
    let zdt = ctx
        .tz
        .to_ambiguous_zoned_datetime(date.to_datetime(time))
        .compatible()
        .map_err(|e| format!("failed to resolve {date} {time}: {e}"))?;
    let ms = zdt.timestamp().as_millisecond();
    if ms >= ctx.from_ms && ms <= ctx.to_ms {
        hits.insert(ms);
    }
    Ok(())
}

fn is_date_allowed(date: Date, ctx: &ExpansionContext) -> bool {
    if let Some(start) = ctx.start_date {
        if date < start {
            return false;
        }
    }
    if let Some(end) = ctx.end_date {
        if date > end {
            return false;
        }
    }
    !ctx.exclude_dates.contains(&date)
}

/// Allows one additional calendar day after reaching `effective_cap` unique hits so
/// midnight DST transitions can never drop an earlier-in-UTC instant on the next date.
fn should_stop_after_day(
    date: Date,
    hit_count: usize,
    effective_cap: usize,
    stop_after: &mut Option<Date>,
) -> bool {
    if let Some(limit) = *stop_after {
        return date >= limit;
    }
    if hit_count >= effective_cap {
        *stop_after = Some(date.tomorrow().unwrap_or(date));
    }
    false
}

fn days_since(date: Date, anchor: Date) -> i64 {
    anchor.duration_until(date).as_secs() / SECS_PER_DAY
}

fn add_days(date: Date, days: i64) -> Option<Date> {
    let hours = days.checked_mul(24)?;
    let dur = SignedDuration::try_from_hours(hours)?;
    date.checked_add(dur).ok()
}

fn monday_of_week(date: Date) -> Result<Date, String> {
    let offset = i64::from(date.weekday().to_monday_zero_offset());
    add_days(date, -offset).ok_or_else(|| format!("date underflow finding Monday of {date}"))
}

fn weekday_monday_offset(wd: Weekday) -> i64 {
    match wd {
        Weekday::Mon => 0,
        Weekday::Tue => 1,
        Weekday::Wed => 2,
        Weekday::Thu => 3,
        Weekday::Fri => 4,
        Weekday::Sat => 5,
        Weekday::Sun => 6,
    }
}

fn year_month_index(year: i16, month: i8) -> i32 {
    i32::from(year) * 12 + (i32::from(month) - 1)
}

fn year_month_from_index(idx: i32) -> Option<(i16, i8)> {
    let year = idx.div_euclid(12);
    let month = idx.rem_euclid(12) + 1;
    if !(1..=9999).contains(&year) {
        return None;
    }
    Some((year as i16, month as i8))
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::path::PathBuf;

    use proptest::prelude::*;
    use serde::{Deserialize, Serialize};

    use super::*;

    fn utc_ms(iso_utc: &str) -> i64 {
        iso_utc
            .parse::<Timestamp>()
            .expect("valid ISO-8601 UTC timestamp")
            .as_millisecond()
    }

    fn ms_to_iso_utc(ms: i64) -> String {
        Timestamp::from_millisecond(ms)
            .expect("valid epoch ms")
            .to_string()
    }

    fn base_schedule(tz: &str, rules: Vec<ScheduleRule>) -> ReminderSchedule {
        ReminderSchedule {
            timezone: tz.to_string(),
            rules,
            start_date: None,
            end_date: None,
            max_occurrences: None,
            exclude_dates: Vec::new(),
        }
    }

    #[test]
    fn validate_schedule_rejects_invalid_inputs() {
        let empty_rules = base_schedule("UTC", vec![]);
        assert!(validate_schedule(&empty_rules).is_err());

        let bad_tz = base_schedule(
            "Mars/Olympus_Mons",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(validate_schedule(&bad_tz).is_err());

        let bad_time = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["24:00".to_string()],
            }],
        );
        assert!(validate_schedule(&bad_time).is_err());

        let bad_date = base_schedule(
            "UTC",
            vec![ScheduleRule::Once {
                date: "2026-02-29".to_string(),
                time: "09:00".to_string(),
            }],
        );
        assert!(validate_schedule(&bad_date).is_err());

        let zero_interval = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 0,
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(validate_schedule(&zero_interval).is_err());

        let over_interval = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 367,
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(validate_schedule(&over_interval).is_err());

        let mut inverted_bounds = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
        );
        inverted_bounds.start_date = Some("2026-08-14".to_string());
        inverted_bounds.end_date = Some("2026-06-15".to_string());
        assert!(validate_schedule(&inverted_bounds).is_err());

        let bad_dom = base_schedule(
            "UTC",
            vec![ScheduleRule::MonthlyDay {
                interval: 1,
                days_of_month: vec![0],
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(validate_schedule(&bad_dom).is_err());

        let bad_nth = base_schedule(
            "UTC",
            vec![ScheduleRule::MonthlyNthWeekday {
                interval: 1,
                nth: 0,
                weekday: Weekday::Mon,
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(validate_schedule(&bad_nth).is_err());

        let bad_yearly = base_schedule(
            "UTC",
            vec![ScheduleRule::Yearly {
                interval: 1,
                month: 13,
                day: 1,
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(validate_schedule(&bad_yearly).is_err());

        let mut zero_max = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
        );
        zero_max.max_occurrences = Some(0);
        assert!(validate_schedule(&zero_max).is_err());

        let too_many_rules = base_schedule(
            "UTC",
            (0..33)
                .map(|_| ScheduleRule::Daily {
                    interval: 1,
                    times: vec!["09:00".to_string()],
                })
                .collect(),
        );
        assert!(validate_schedule(&too_many_rules).is_err());
    }

    #[test]
    fn is_one_shot_classifies_schedules_accurately() {
        let once = base_schedule(
            "UTC",
            vec![ScheduleRule::Once {
                date: "2026-06-15".to_string(),
                time: "15:00".to_string(),
            }],
        );
        assert!(is_one_shot(&once));

        let single_date = base_schedule(
            "UTC",
            vec![ScheduleRule::Dates {
                entries: vec![LocalDateTimeEntry {
                    date: "2026-06-15".to_string(),
                    time: "15:00".to_string(),
                }],
            }],
        );
        assert!(is_one_shot(&single_date));

        let multi_dates = base_schedule(
            "UTC",
            vec![ScheduleRule::Dates {
                entries: vec![
                    LocalDateTimeEntry {
                        date: "2026-06-15".to_string(),
                        time: "15:00".to_string(),
                    },
                    LocalDateTimeEntry {
                        date: "2026-06-18".to_string(),
                        time: "15:00".to_string(),
                    },
                ],
            }],
        );
        assert!(!is_one_shot(&multi_dates));

        let mut daily_max_one = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
        );
        assert!(!is_one_shot(&daily_max_one));
        daily_max_one.max_occurrences = Some(1);
        assert!(is_one_shot(&daily_max_one));
    }

    #[test]
    fn summer_camp_multi_rule_tue_thu_3pm_and_fri_5pm_denver() {
        let mut sched = base_schedule(
            "America/Denver",
            vec![
                ScheduleRule::Weekly {
                    interval: 1,
                    days: vec![Weekday::Tue, Weekday::Thu],
                    times: vec!["15:00".to_string()],
                },
                ScheduleRule::Weekly {
                    interval: 1,
                    days: vec![Weekday::Fri],
                    times: vec!["17:00".to_string()],
                },
            ],
        );
        sched.start_date = Some("2026-06-15".to_string());
        sched.end_date = Some("2026-08-14".to_string());

        let hits = expand_schedule_window(
            &sched,
            utc_ms("2026-06-15T00:00:00Z"),
            utc_ms("2026-06-28T23:59:59Z"),
            0,
            20,
        )
        .expect("expand");

        let iso: Vec<String> = hits.into_iter().map(ms_to_iso_utc).collect();
        // America/Denver in summer is MDT (UTC-6): 15:00 -> 21:00Z, 17:00 -> 23:00Z.
        assert_eq!(
            iso,
            vec![
                "2026-06-16T21:00:00Z", // Tue
                "2026-06-18T21:00:00Z", // Thu
                "2026-06-19T23:00:00Z", // Fri
                "2026-06-23T21:00:00Z", // Tue
                "2026-06-25T21:00:00Z", // Thu
                "2026-06-26T23:00:00Z", // Fri
            ]
        );
    }

    #[test]
    fn dst_spring_forward_and_fall_back_denver() {
        // Spring forward: 2026-03-08 02:00 MST -> 03:00 MDT.
        // 02:30 local shifts forward by 1h gap -> 03:30 MDT = 09:30Z.
        let spring = base_schedule(
            "America/Denver",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["02:30".to_string()],
            }],
        );
        let spring_hits = expand_schedule_window(
            &spring,
            utc_ms("2026-03-07T00:00:00Z"),
            utc_ms("2026-03-10T00:00:00Z"),
            0,
            10,
        )
        .expect("spring expand");
        let spring_iso: Vec<String> = spring_hits.into_iter().map(ms_to_iso_utc).collect();
        assert_eq!(
            spring_iso,
            vec![
                "2026-03-07T09:30:00Z", // 02:30 MST (-07:00)
                "2026-03-08T09:30:00Z", // 02:30 gap -> 03:30 MDT (-06:00)
                "2026-03-09T08:30:00Z", // 02:30 MDT (-06:00)
            ]
        );

        // Fall back: 2026-11-01 02:00 MDT -> 01:00 MST.
        // 01:30 local picks earlier offset (MDT, UTC-6) -> 07:30Z.
        let fall = base_schedule(
            "America/Denver",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["01:30".to_string()],
            }],
        );
        let fall_hits = expand_schedule_window(
            &fall,
            utc_ms("2026-10-31T00:00:00Z"),
            utc_ms("2026-11-03T00:00:00Z"),
            0,
            10,
        )
        .expect("fall expand");
        let fall_iso: Vec<String> = fall_hits.into_iter().map(ms_to_iso_utc).collect();
        assert_eq!(
            fall_iso,
            vec![
                "2026-10-31T07:30:00Z", // 01:30 MDT (-06:00)
                "2026-11-01T07:30:00Z", // 01:30 fold -> earlier MDT (-06:00)
                "2026-11-02T08:30:00Z", // 01:30 MST (-07:00)
            ]
        );
    }

    #[test]
    fn yearly_leap_day_clamps_non_leap_years_and_next_trigger_finds_future_year() {
        let sched = base_schedule(
            "UTC",
            vec![ScheduleRule::Yearly {
                interval: 1,
                month: 2,
                day: 29,
                times: vec!["09:00".to_string()],
            }],
        );

        let hits = expand_schedule_window(
            &sched,
            utc_ms("2026-01-01T00:00:00Z"),
            utc_ms("2030-12-31T23:59:59Z"),
            0,
            10,
        )
        .expect("leap expand");
        let iso: Vec<String> = hits.into_iter().map(ms_to_iso_utc).collect();
        assert_eq!(
            iso,
            vec![
                "2026-02-28T09:00:00Z",
                "2027-02-28T09:00:00Z",
                "2028-02-29T09:00:00Z",
                "2029-02-28T09:00:00Z",
                "2030-02-28T09:00:00Z",
            ]
        );

        // 4-year interval leap year rule: strictly after 2028-02-29T09:00Z finds 2032-02-29T09:00Z.
        let mut quad = base_schedule(
            "UTC",
            vec![ScheduleRule::Yearly {
                interval: 4,
                month: 2,
                day: 29,
                times: vec!["09:00".to_string()],
            }],
        );
        quad.start_date = Some("2028-02-29".to_string());
        let next =
            next_trigger_after(&quad, utc_ms("2028-02-29T09:00:00Z"), 0).expect("next trigger");
        assert_eq!(
            next.map(ms_to_iso_utc).as_deref(),
            Some("2032-02-29T09:00:00Z")
        );
    }

    #[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct ScheduleGoldenFixture {
        version: u32,
        cases: Vec<ScheduleGoldenCase>,
    }

    #[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct ScheduleGoldenCase {
        name: String,
        description: String,
        schedule: ReminderSchedule,
        from_ms: i64,
        to_ms: i64,
        emitted_count: u32,
        max_items: usize,
        expected_instants_ms: Vec<i64>,
        expected_iso_utc: Vec<String>,
        expected_next_after_from_ms: Option<i64>,
        expected_is_one_shot: bool,
    }

    fn build_golden_case(
        name: &str,
        description: &str,
        schedule: ReminderSchedule,
        from_iso: &str,
        to_iso: &str,
        emitted_count: u32,
        max_items: usize,
    ) -> ScheduleGoldenCase {
        let from_ms = utc_ms(from_iso);
        let to_ms = utc_ms(to_iso);
        let instants = expand_schedule_window(&schedule, from_ms, to_ms, emitted_count, max_items)
            .expect("golden case expansion must succeed");
        let iso_utc = instants.iter().copied().map(ms_to_iso_utc).collect();
        let next = next_trigger_after(&schedule, from_ms, emitted_count)
            .expect("golden case next_trigger_after must succeed");
        let one_shot = is_one_shot(&schedule);

        ScheduleGoldenCase {
            name: name.to_string(),
            description: description.to_string(),
            schedule,
            from_ms,
            to_ms,
            emitted_count,
            max_items,
            expected_instants_ms: instants,
            expected_iso_utc: iso_utc,
            expected_next_after_from_ms: next,
            expected_is_one_shot: one_shot,
        }
    }

    fn build_golden_fixture() -> ScheduleGoldenFixture {
        let mut camp = base_schedule(
            "America/Denver",
            vec![
                ScheduleRule::Weekly {
                    interval: 1,
                    days: vec![Weekday::Tue, Weekday::Thu],
                    times: vec!["15:00".to_string()],
                },
                ScheduleRule::Weekly {
                    interval: 1,
                    days: vec![Weekday::Fri],
                    times: vec!["17:00".to_string()],
                },
            ],
        );
        camp.start_date = Some("2026-06-15".to_string());
        camp.end_date = Some("2026-08-14".to_string());

        let dst_spring = base_schedule(
            "America/Denver",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["02:30".to_string()],
            }],
        );

        let dst_fall = base_schedule(
            "America/Denver",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["01:30".to_string()],
            }],
        );

        let leap_yearly = base_schedule(
            "UTC",
            vec![ScheduleRule::Yearly {
                interval: 1,
                month: 2,
                day: 29,
                times: vec!["09:00".to_string()],
            }],
        );

        let month_end_clamp = base_schedule(
            "UTC",
            vec![ScheduleRule::MonthlyDay {
                interval: 1,
                days_of_month: vec![31],
                times: vec!["09:00".to_string()],
            }],
        );

        let month_last_day = base_schedule(
            "UTC",
            vec![ScheduleRule::MonthlyDay {
                interval: 1,
                days_of_month: vec![-1],
                times: vec!["17:00".to_string()],
            }],
        );

        let nth_last_fri = base_schedule(
            "America/New_York",
            vec![ScheduleRule::MonthlyNthWeekday {
                interval: 1,
                nth: -1,
                weekday: Weekday::Fri,
                times: vec!["16:00".to_string()],
            }],
        );

        let nth_fifth_mon = base_schedule(
            "UTC",
            vec![ScheduleRule::MonthlyNthWeekday {
                interval: 1,
                nth: 5,
                weekday: Weekday::Mon,
                times: vec!["10:00".to_string()],
            }],
        );

        let mut excluded = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["08:00".to_string()],
            }],
        );
        excluded.exclude_dates = vec!["2026-06-02".to_string(), "2026-06-04".to_string()];

        let mut bounded = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["12:00".to_string()],
            }],
        );
        bounded.start_date = Some("2026-05-10".to_string());
        bounded.end_date = Some("2026-05-12".to_string());

        let mut max_occ = base_schedule(
            "UTC",
            vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
        );
        max_occ.max_occurrences = Some(5);

        let mut weekly_bi = base_schedule(
            "UTC",
            vec![ScheduleRule::Weekly {
                interval: 2,
                days: vec![Weekday::Mon, Weekday::Fri],
                times: vec!["10:00".to_string()],
            }],
        );
        weekly_bi.start_date = Some("2026-06-17".to_string());

        let mut dates_list = base_schedule(
            "America/Los_Angeles",
            vec![ScheduleRule::Dates {
                entries: vec![
                    LocalDateTimeEntry {
                        date: "2026-07-10".to_string(),
                        time: "14:00".to_string(),
                    },
                    LocalDateTimeEntry {
                        date: "2026-07-04".to_string(),
                        time: "09:30".to_string(),
                    },
                    LocalDateTimeEntry {
                        date: "2026-07-04".to_string(),
                        time: "09:30".to_string(),
                    },
                    LocalDateTimeEntry {
                        date: "2026-07-08".to_string(),
                        time: "18:15".to_string(),
                    },
                ],
            }],
        );
        dates_list.exclude_dates = vec!["2026-07-08".to_string()];

        let once_shot = base_schedule(
            "UTC",
            vec![ScheduleRule::Once {
                date: "2026-09-01".to_string(),
                time: "07:45".to_string(),
            }],
        );

        ScheduleGoldenFixture {
            version: 1,
            cases: vec![
                build_golden_case(
                    "summer_camp_multi_rule",
                    "Multi-rule Tue/Thu 15:00 + Fri 17:00 in America/Denver bounded Jun 15 - Aug 14",
                    camp,
                    "2026-06-15T00:00:00Z",
                    "2026-06-28T23:59:59Z",
                    0,
                    20,
                ),
                build_golden_case(
                    "dst_spring_forward_denver",
                    "Spring-forward gap 02:30 in America/Denver shifts forward by 1h gap to 03:30 MDT",
                    dst_spring,
                    "2026-03-07T00:00:00Z",
                    "2026-03-10T00:00:00Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "dst_fall_back_denver",
                    "Fall-back fold 01:30 in America/Denver picks earlier MDT offset",
                    dst_fall,
                    "2026-10-31T00:00:00Z",
                    "2026-11-03T00:00:00Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "yearly_leap_day_clamp",
                    "Yearly Feb 29 clamps to Feb 28 in non-leap years and fires Feb 29 in 2028",
                    leap_yearly,
                    "2026-01-01T00:00:00Z",
                    "2030-12-31T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "monthly_day_end_clamp",
                    "MonthlyDay 31 clamps to month end (Feb 28, Apr 30)",
                    month_end_clamp,
                    "2026-01-01T00:00:00Z",
                    "2026-05-31T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "monthly_last_day_minus_one",
                    "MonthlyDay -1 fires on last day of month including leap Feb 29 2028",
                    month_last_day,
                    "2028-01-01T00:00:00Z",
                    "2028-04-30T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "monthly_nth_weekday_last_friday",
                    "MonthlyNthWeekday -1 Fri in America/New_York across spring-forward",
                    nth_last_fri,
                    "2026-01-01T00:00:00Z",
                    "2026-04-30T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "monthly_nth_weekday_fifth_monday",
                    "MonthlyNthWeekday 5 Mon skips months without a 5th Monday",
                    nth_fifth_mon,
                    "2026-01-01T00:00:00Z",
                    "2026-07-31T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "exclude_dates_skip",
                    "Daily rule skips dates listed in excludeDates",
                    excluded,
                    "2026-06-01T00:00:00Z",
                    "2026-06-06T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "start_and_end_date_bounds",
                    "Inclusive startDate and endDate clip wider query windows",
                    bounded,
                    "2026-05-01T00:00:00Z",
                    "2026-05-31T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "max_occurrences_with_emitted_count",
                    "maxOccurrences=5 with emittedCount=3 yields only 2 remaining occurrences",
                    max_occ,
                    "2026-06-01T00:00:00Z",
                    "2026-06-15T23:59:59Z",
                    3,
                    10,
                ),
                build_golden_case(
                    "weekly_interval_two_anchored",
                    "Weekly interval=2 anchored to Monday of startDate week (2026-06-15)",
                    weekly_bi,
                    "2026-06-15T00:00:00Z",
                    "2026-07-12T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "dates_list_irregular_dedup",
                    "Dates list sorts, deduplicates identical entries, and respects excludeDates",
                    dates_list,
                    "2026-07-01T00:00:00Z",
                    "2026-07-31T23:59:59Z",
                    0,
                    10,
                ),
                build_golden_case(
                    "once_single_shot",
                    "Single Once rule fires once and reports isOneShot=true",
                    once_shot,
                    "2026-08-31T00:00:00Z",
                    "2026-09-02T23:59:59Z",
                    0,
                    10,
                ),
            ],
        }
    }

    #[test]
    fn reminder_schedule_golden_contract_fixture() {
        let fixture = build_golden_fixture();
        assert!(fixture.cases.len() >= 12);

        let path = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("..")
            .join("contracts")
            .join("wire-v1")
            .join("reminder_schedule_cases.json");

        if std::env::var("UPDATE_CONTRACT_FIXTURES").as_deref() == Ok("1") {
            if let Some(parent) = path.parent() {
                fs::create_dir_all(parent).expect("create contracts/wire-v1 dir");
            }
            let pretty = format!(
                "{}\n",
                serde_json::to_string_pretty(&fixture).expect("serialize golden fixture")
            );
            fs::write(&path, pretty).expect("write golden fixture");
        }

        let raw = fs::read_to_string(&path).unwrap_or_else(|e| {
            panic!(
                "missing golden fixture {}: {e} (run with UPDATE_CONTRACT_FIXTURES=1)",
                path.display()
            )
        });
        let expected: ScheduleGoldenFixture = serde_json::from_str(&raw)
            .unwrap_or_else(|e| panic!("invalid JSON in {}: {e}", path.display()));
        assert_eq!(
            fixture,
            expected,
            "schedule engine output drifted from {}",
            path.display()
        );
    }

    fn arb_weekday() -> impl Strategy<Value = Weekday> {
        prop_oneof![
            Just(Weekday::Mon),
            Just(Weekday::Tue),
            Just(Weekday::Wed),
            Just(Weekday::Thu),
            Just(Weekday::Fri),
            Just(Weekday::Sat),
            Just(Weekday::Sun),
        ]
    }

    fn arb_time_str() -> impl Strategy<Value = String> {
        (0u8..24, 0u8..60).prop_map(|(h, m)| format!("{h:02}:{m:02}"))
    }

    fn arb_rule() -> impl Strategy<Value = ScheduleRule> {
        prop_oneof![
            (1u32..=14, prop::collection::vec(arb_time_str(), 1..=3))
                .prop_map(|(interval, times)| ScheduleRule::Daily { interval, times }),
            (
                1u32..=4,
                prop::collection::vec(arb_weekday(), 1..=4),
                prop::collection::vec(arb_time_str(), 1..=2)
            )
                .prop_map(|(interval, days, times)| ScheduleRule::Weekly {
                    interval,
                    days,
                    times,
                }),
            (
                1u32..=3,
                prop::collection::vec(prop_oneof![1i32..=31, Just(-1i32)], 1..=3),
                prop::collection::vec(arb_time_str(), 1..=2)
            )
                .prop_map(|(interval, days_of_month, times)| {
                    ScheduleRule::MonthlyDay {
                        interval,
                        days_of_month,
                        times,
                    }
                }),
            (
                1u32..=3,
                prop_oneof![1i32..=5, Just(-1i32)],
                arb_weekday(),
                prop::collection::vec(arb_time_str(), 1..=2)
            )
                .prop_map(|(interval, nth, weekday, times)| {
                    ScheduleRule::MonthlyNthWeekday {
                        interval,
                        nth,
                        weekday,
                        times,
                    }
                }),
        ]
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(64))]

        #[test]
        fn prop_expansion_is_strictly_increasing_bounded_and_respects_exclusions(
            rules in prop::collection::vec(arb_rule(), 1..=3),
            tz in prop_oneof![
                Just("UTC".to_string()),
                Just("America/Denver".to_string()),
                Just("America/New_York".to_string()),
            ],
            window_days in 1i64..=90,
            max_items in 1usize..=64,
            exclude_day in 1i8..=28,
        ) {
            let excluded_str = format!("2026-06-{exclude_day:02}");
            let sched = ReminderSchedule {
                timezone: tz.clone(),
                rules,
                start_date: Some("2026-06-01".to_string()),
                end_date: Some("2026-08-31".to_string()),
                max_occurrences: None,
                exclude_dates: vec![excluded_str.clone()],
            };

            let from_ms = utc_ms("2026-06-01T00:00:00Z");
            let to_ms = from_ms + window_days * MS_PER_DAY;
            let hits = expand_schedule_window(&sched, from_ms, to_ms, 0, max_items)
                .expect("valid generated schedule expands cleanly");

            prop_assert!(hits.len() <= max_items.min(MAX_EXPANDED_OCCURRENCES));

            let tz_obj = TimeZone::get(&tz).expect("valid tz");
            let excluded_date = parse_local_date(&excluded_str, "exclude").expect("valid date");
            let start_date = parse_local_date("2026-06-01", "start").expect("valid date");
            let end_date = parse_local_date("2026-08-31", "end").expect("valid date");

            for pair in hits.windows(2) {
                prop_assert!(pair[0] < pair[1], "instants must be strictly increasing & deduped");
            }
            for &ms in &hits {
                prop_assert!(ms >= from_ms && ms <= to_ms);
                let local_date = Timestamp::from_millisecond(ms)
                    .expect("valid ts")
                    .to_zoned_datetime(tz_obj.clone())
                    .date();
                prop_assert!(local_date >= start_date && local_date <= end_date);
                prop_assert_ne!(local_date, excluded_date);
            }

            if let Some(&first) = hits.first() {
                let next = next_trigger_after(&sched, from_ms - 1, 0).expect("next_trigger_after");
                prop_assert_eq!(next, Some(first));
            }
        }
    }
}
