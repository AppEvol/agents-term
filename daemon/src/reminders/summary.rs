//! Concise, mobile-friendly human-readable summary formatter for [`ReminderSchedule`].

use std::collections::BTreeSet;

use crate::protocol::{AlertType, LocalDateTimeEntry, ReminderSchedule, ScheduleRule, Weekday};

use super::schedule::{parse_local_date, parse_local_time};

const MONTH_SHORT: [&str; 12] = [
    "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
];

const MAX_RULES_IN_SUMMARY: usize = 3;
const MAX_TIMES_IN_SUMMARY: usize = 3;

/// Formats a compact, mobile-friendly summary of a reminder's alert style and schedule,
/// e.g. `"Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM (Jun 15 – Aug 14)"`.
pub fn format_schedule_summary(schedule: &ReminderSchedule, alert_type: AlertType) -> String {
    let prefix = match alert_type {
        AlertType::Alarm => "Alarm",
        AlertType::Notification => "Reminder",
    };

    if schedule.rules.is_empty() {
        return prefix.to_string();
    }

    let rules_text = format_rules(&schedule.rules);
    let bounds_suffix = format_bounds_suffix(schedule);

    if bounds_suffix.is_empty() {
        format!("{prefix} · {rules_text}")
    } else {
        format!("{prefix} · {rules_text} ({bounds_suffix})")
    }
}

fn format_rules(rules: &[ScheduleRule]) -> String {
    if rules.len() <= MAX_RULES_IN_SUMMARY {
        return rules.iter().map(format_rule).collect::<Vec<_>>().join("; ");
    }

    let mut parts: Vec<String> = rules.iter().take(2).map(format_rule).collect();
    parts.push(format!("+{} more", rules.len() - 2));
    parts.join("; ")
}

fn format_rule(rule: &ScheduleRule) -> String {
    match rule {
        ScheduleRule::Once { date, time } => {
            format!(
                "{} {}",
                format_short_date(date, true),
                format_time_12h(time)
            )
        }
        ScheduleRule::Dates { entries } => format_dates_rule(entries),
        ScheduleRule::Daily { interval, times } => {
            let t = format_times(times);
            if *interval <= 1 {
                format!("Daily {t}")
            } else {
                format!("Every {interval} days {t}")
            }
        }
        ScheduleRule::Weekly {
            interval,
            days,
            times,
        } => {
            let days_str = format_weekdays(days, *interval);
            let t = format_times(times);
            if *interval <= 1 {
                format!("{days_str} {t}")
            } else {
                format!("Every {interval} weeks {days_str} {t}")
            }
        }
        ScheduleRule::MonthlyDay {
            interval,
            days_of_month,
            times,
        } => {
            let days_str = format_days_of_month(days_of_month);
            let t = format_times(times);
            if *interval <= 1 {
                format!("Monthly {days_str} {t}")
            } else {
                format!("Every {interval} months {days_str} {t}")
            }
        }
        ScheduleRule::MonthlyNthWeekday {
            interval,
            nth,
            weekday,
            times,
        } => {
            let nth_str = format_nth(*nth);
            let wd = weekday.display_short();
            let t = format_times(times);
            if *interval <= 1 {
                format!("Monthly {nth_str} {wd} {t}")
            } else {
                format!("Every {interval} months {nth_str} {wd} {t}")
            }
        }
        ScheduleRule::Yearly {
            interval,
            month,
            day,
            times,
        } => {
            let mon = month_short_name(*month);
            let t = format_times(times);
            if *interval <= 1 {
                format!("Yearly {mon} {day} {t}")
            } else {
                format!("Every {interval} years {mon} {day} {t}")
            }
        }
    }
}

fn format_dates_rule(entries: &[LocalDateTimeEntry]) -> String {
    if entries.is_empty() {
        return "Custom dates".to_string();
    }
    let mut sorted: Vec<&LocalDateTimeEntry> = entries.iter().collect();
    sorted.sort();
    sorted.dedup();

    match sorted.as_slice() {
        [only] => format!(
            "{} {}",
            format_short_date(&only.date, true),
            format_time_12h(&only.time)
        ),
        [first, second] => {
            let same_year = same_year_str(&first.date, &second.date);
            format!(
                "{} {}, {} {}",
                format_short_date(&first.date, !same_year),
                format_time_12h(&first.time),
                format_short_date(&second.date, !same_year),
                format_time_12h(&second.time)
            )
        }
        [first, .., last] => {
            let same_year = same_year_str(&first.date, &last.date);
            format!(
                "{} dates ({} – {})",
                sorted.len(),
                format_short_date(&first.date, !same_year),
                format_short_date(&last.date, !same_year)
            )
        }
        [] => "Custom dates".to_string(),
    }
}

fn format_weekdays(days: &[Weekday], interval: u32) -> String {
    let unique: Vec<Weekday> = days
        .iter()
        .copied()
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();

    if unique
        == [
            Weekday::Mon,
            Weekday::Tue,
            Weekday::Wed,
            Weekday::Thu,
            Weekday::Fri,
        ]
    {
        return "Weekdays".to_string();
    }
    if unique == [Weekday::Sat, Weekday::Sun] {
        return "Weekends".to_string();
    }
    if unique.len() == 7 {
        return if interval <= 1 {
            "Every day".to_string()
        } else {
            "Mon–Sun".to_string()
        };
    }

    unique
        .iter()
        .map(|d| d.display_short())
        .collect::<Vec<_>>()
        .join(", ")
}

fn format_days_of_month(days: &[i32]) -> String {
    let mut pos: BTreeSet<i32> = BTreeSet::new();
    let mut has_last = false;
    for &d in days {
        if d == -1 {
            has_last = true;
        } else {
            pos.insert(d);
        }
    }

    let mut parts: Vec<String> = pos.into_iter().map(format_ordinal).collect();
    if has_last {
        parts.push("last day".to_string());
    }
    parts.join(", ")
}

fn format_times(times: &[String]) -> String {
    let mut sorted: Vec<String> = times
        .iter()
        .cloned()
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect();

    if sorted.len() <= MAX_TIMES_IN_SUMMARY {
        return sorted
            .iter()
            .map(|t| format_time_12h(t))
            .collect::<Vec<_>>()
            .join(", ");
    }

    let extra = sorted.len() - 2;
    sorted.truncate(2);
    let mut parts: Vec<String> = sorted.iter().map(|t| format_time_12h(t)).collect();
    parts.push(format!("+{extra} more"));
    parts.join(", ")
}

fn format_time_12h(raw: &str) -> String {
    let Ok(time) = parse_local_time(raw, "time") else {
        return raw.to_string();
    };
    let h24 = time.hour();
    let minute = time.minute();
    let (h12, meridiem) = match h24 {
        0 => (12, "AM"),
        1..=11 => (h24, "AM"),
        12 => (12, "PM"),
        _ => (h24 - 12, "PM"),
    };
    format!("{h12}:{minute:02} {meridiem}")
}

fn format_short_date(raw: &str, include_year: bool) -> String {
    let Ok(date) = parse_local_date(raw, "date") else {
        return raw.to_string();
    };
    let mon = month_short_name(date.month() as u32);
    if include_year {
        format!("{mon} {}, {}", date.day(), date.year())
    } else {
        format!("{mon} {}", date.day())
    }
}

fn same_year_str(a: &str, b: &str) -> bool {
    match (parse_local_date(a, "a"), parse_local_date(b, "b")) {
        (Ok(da), Ok(db)) => da.year() == db.year(),
        _ => false,
    }
}

fn format_bounds_suffix(schedule: &ReminderSchedule) -> String {
    let mut parts = Vec::new();
    match (schedule.start_date.as_deref(), schedule.end_date.as_deref()) {
        (Some(start), Some(end)) => {
            let same_year = same_year_str(start, end);
            parts.push(format!(
                "{} – {}",
                format_short_date(start, !same_year),
                format_short_date(end, !same_year)
            ));
        }
        (Some(start), None) => {
            parts.push(format!("from {}", format_short_date(start, true)));
        }
        (None, Some(end)) => {
            parts.push(format!("until {}", format_short_date(end, true)));
        }
        (None, None) => {}
    }

    if let Some(max_occ) = schedule.max_occurrences {
        if max_occ > 1 {
            parts.push(format!("{max_occ}x"));
        }
    }

    parts.join(", ")
}

fn format_nth(nth: i32) -> &'static str {
    match nth {
        1 => "1st",
        2 => "2nd",
        3 => "3rd",
        4 => "4th",
        5 => "5th",
        -1 => "last",
        _ => "nth",
    }
}

fn format_ordinal(day: i32) -> String {
    let suffix = match (day % 10, day % 100) {
        (_, 11..=13) => "th",
        (1, _) => "st",
        (2, _) => "nd",
        (3, _) => "rd",
        _ => "th",
    };
    format!("{day}{suffix}")
}

fn month_short_name(month: u32) -> &'static str {
    month
        .checked_sub(1)
        .and_then(|idx| MONTH_SHORT.get(idx as usize))
        .copied()
        .unwrap_or("???")
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sched(rules: Vec<ScheduleRule>) -> ReminderSchedule {
        ReminderSchedule {
            timezone: "America/Denver".to_string(),
            rules,
            start_date: None,
            end_date: None,
            max_occurrences: None,
            exclude_dates: Vec::new(),
        }
    }

    #[test]
    fn formats_summer_camp_multi_rule_alarm() {
        let mut s = sched(vec![
            ScheduleRule::Weekly {
                interval: 1,
                days: vec![Weekday::Thu, Weekday::Tue],
                times: vec!["15:00".to_string()],
            },
            ScheduleRule::Weekly {
                interval: 1,
                days: vec![Weekday::Fri],
                times: vec!["17:00".to_string()],
            },
        ]);
        s.start_date = Some("2026-06-15".to_string());
        s.end_date = Some("2026-08-14".to_string());

        assert_eq!(
            format_schedule_summary(&s, AlertType::Alarm),
            "Alarm · Tue, Thu 3:00 PM; Fri 5:00 PM (Jun 15 – Aug 14)"
        );
    }

    #[test]
    fn formats_weekdays_and_weekends_shorthand() {
        let weekdays = sched(vec![ScheduleRule::Weekly {
            interval: 1,
            days: vec![
                Weekday::Mon,
                Weekday::Tue,
                Weekday::Wed,
                Weekday::Thu,
                Weekday::Fri,
            ],
            times: vec!["08:30".to_string()],
        }]);
        assert_eq!(
            format_schedule_summary(&weekdays, AlertType::Notification),
            "Reminder · Weekdays 8:30 AM"
        );

        let weekends = sched(vec![ScheduleRule::Weekly {
            interval: 2,
            days: vec![Weekday::Sun, Weekday::Sat],
            times: vec!["10:00".to_string()],
        }]);
        assert_eq!(
            format_schedule_summary(&weekends, AlertType::Notification),
            "Reminder · Every 2 weeks Weekends 10:00 AM"
        );
    }

    #[test]
    fn formats_once_dates_monthly_and_yearly_variants() {
        let once = sched(vec![ScheduleRule::Once {
            date: "2026-06-15".to_string(),
            time: "00:05".to_string(),
        }]);
        assert_eq!(
            format_schedule_summary(&once, AlertType::Alarm),
            "Alarm · Jun 15, 2026 12:05 AM"
        );

        let dates = sched(vec![ScheduleRule::Dates {
            entries: vec![
                LocalDateTimeEntry {
                    date: "2026-06-20".to_string(),
                    time: "12:00".to_string(),
                },
                LocalDateTimeEntry {
                    date: "2026-06-15".to_string(),
                    time: "09:00".to_string(),
                },
                LocalDateTimeEntry {
                    date: "2026-06-18".to_string(),
                    time: "15:00".to_string(),
                },
            ],
        }]);
        assert_eq!(
            format_schedule_summary(&dates, AlertType::Notification),
            "Reminder · 3 dates (Jun 15 – Jun 20)"
        );

        let monthly = sched(vec![ScheduleRule::MonthlyDay {
            interval: 1,
            days_of_month: vec![1, -1],
            times: vec!["09:00".to_string()],
        }]);
        assert_eq!(
            format_schedule_summary(&monthly, AlertType::Notification),
            "Reminder · Monthly 1st, last day 9:00 AM"
        );

        let nth = sched(vec![ScheduleRule::MonthlyNthWeekday {
            interval: 1,
            nth: -1,
            weekday: Weekday::Fri,
            times: vec!["16:00".to_string()],
        }]);
        assert_eq!(
            format_schedule_summary(&nth, AlertType::Notification),
            "Reminder · Monthly last Fri 4:00 PM"
        );

        let mut yearly = sched(vec![ScheduleRule::Yearly {
            interval: 1,
            month: 2,
            day: 29,
            times: vec!["09:00".to_string()],
        }]);
        yearly.max_occurrences = Some(4);
        assert_eq!(
            format_schedule_summary(&yearly, AlertType::Notification),
            "Reminder · Yearly Feb 29 9:00 AM (4x)"
        );
    }

    #[test]
    fn formats_cross_year_bounds_and_truncates_many_rules() {
        let mut s = sched(vec![
            ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            },
            ScheduleRule::Daily {
                interval: 2,
                times: vec!["12:00".to_string()],
            },
            ScheduleRule::Daily {
                interval: 3,
                times: vec!["15:00".to_string()],
            },
            ScheduleRule::Daily {
                interval: 4,
                times: vec!["18:00".to_string()],
            },
        ]);
        s.start_date = Some("2026-12-20".to_string());
        s.end_date = Some("2027-01-05".to_string());

        assert_eq!(
            format_schedule_summary(&s, AlertType::Notification),
            "Reminder · Daily 9:00 AM; Every 2 days 12:00 PM; +2 more (Dec 20, 2026 – Jan 5, 2027)"
        );
    }
}
