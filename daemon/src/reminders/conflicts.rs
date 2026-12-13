//! Deterministic overlap/proximity conflict detection and upcoming-occurrence expansion.

use crate::protocol::{
    ConflictKind, NoteStatus, ReminderNote, ReminderSchedule, ScheduleConflict, ScheduledOccurrence,
};

use super::schedule::{
    expand_schedule_window, DEFAULT_CONFLICT_HORIZON_DAYS, MAX_CONFLICT_HORIZON_DAYS,
    MAX_EXPANDED_OCCURRENCES,
};

/// Default assumed event duration (in minutes) when a note omits `duration_minutes`.
pub const DEFAULT_EVENT_DURATION_MINUTES: u32 = 30;
/// Default minimum gap (in minutes) between adjacent events before flagging a proximity warning.
pub const DEFAULT_CONFLICT_BUFFER_MINUTES: u32 = 15;

const MAX_CONFLICTS: usize = 100;
const MS_PER_MINUTE: i64 = 60_000;
const MS_PER_DAY: i64 = 86_400_000;

/// Checks `proposed` against all [`NoteStatus::Active`] scheduled notes in `existing_notes`
/// (excluding `ignore_note_id`) over `[from_ms, from_ms + horizon_days]`.
///
/// - Intervals `[s1, e1)` and `[s2, e2)` that intersect yield [`ConflictKind::Overlap`]
///   with `gap_minutes = 0`.
/// - Non-overlapping intervals whose gap is strictly less than `buffer_minutes` yield
///   [`ConflictKind::Proximity`] with `gap_minutes = gap_ms / 60_000`.
/// - Results are sorted deterministically by `(proposed_start_ms, other_note_id, other_start_ms)`
///   and capped at 100 entries.
pub fn detect_conflicts(
    proposed: &ReminderSchedule,
    proposed_duration_min: u32,
    existing_notes: &[ReminderNote],
    ignore_note_id: Option<&str>,
    from_ms: i64,
    horizon_days: u32,
    buffer_minutes: u32,
) -> Result<Vec<ScheduleConflict>, String> {
    let clamped_days = if horizon_days == 0 {
        DEFAULT_CONFLICT_HORIZON_DAYS
    } else {
        horizon_days.min(MAX_CONFLICT_HORIZON_DAYS)
    };
    let to_ms = from_ms.saturating_add(i64::from(clamped_days).saturating_mul(MS_PER_DAY));

    let proposed_starts =
        expand_schedule_window(proposed, from_ms, to_ms, 0, MAX_EXPANDED_OCCURRENCES)?;
    if proposed_starts.is_empty() {
        return Ok(Vec::new());
    }

    let proposed_dur_min = effective_duration_minutes(Some(proposed_duration_min));
    let proposed_dur_ms = i64::from(proposed_dur_min).saturating_mul(MS_PER_MINUTE);
    let buffer_ms = i64::from(buffer_minutes).saturating_mul(MS_PER_MINUTE);

    let mut conflicts = Vec::new();

    for note in existing_notes {
        if note.status != NoteStatus::Active {
            continue;
        }
        if ignore_note_id == Some(note.id.as_str()) {
            continue;
        }
        let Some(ref other_schedule) = note.schedule else {
            continue;
        };

        let other_dur_min = effective_duration_minutes(note.duration_minutes);
        let other_dur_ms = i64::from(other_dur_min).saturating_mul(MS_PER_MINUTE);

        // Expand slightly beyond [from_ms, to_ms] so an existing event that started before
        // `from_ms` (or starts just after `to_ms`) is still checked against boundary occurrences.
        let other_from = from_ms.saturating_sub(other_dur_ms.saturating_add(buffer_ms));
        let other_to = to_ms.saturating_add(proposed_dur_ms.saturating_add(buffer_ms));

        let Ok(other_starts) = expand_schedule_window(
            other_schedule,
            other_from,
            other_to,
            note.occurrence_count,
            MAX_EXPANDED_OCCURRENCES,
        ) else {
            continue;
        };

        collect_note_conflicts(
            &proposed_starts,
            proposed_dur_ms,
            note,
            &other_starts,
            other_dur_ms,
            buffer_ms,
            &mut conflicts,
        );
    }

    conflicts.sort_by(|a, b| {
        a.proposed_start_ms
            .cmp(&b.proposed_start_ms)
            .then_with(|| a.other_note_id.cmp(&b.other_note_id))
            .then_with(|| a.other_start_ms.cmp(&b.other_start_ms))
    });
    conflicts.truncate(MAX_CONFLICTS);
    Ok(conflicts)
}

/// Expands all [`NoteStatus::Active`] scheduled notes plus active snoozes whose trigger
/// instant falls in `[from_ms, to_ms]`, sorted by `(trigger_at_ms, note_id)`.
pub fn upcoming_occurrences(
    notes: &[ReminderNote],
    from_ms: i64,
    to_ms: i64,
    max_items: usize,
) -> Vec<ScheduledOccurrence> {
    if max_items == 0 || from_ms > to_ms {
        return Vec::new();
    }
    let cap = max_items.min(MAX_EXPANDED_OCCURRENCES);
    let mut out = Vec::new();

    for note in notes {
        if note.status != NoteStatus::Active {
            continue;
        }
        let duration_minutes = effective_duration_minutes(note.duration_minutes);
        let dur_ms = i64::from(duration_minutes).saturating_mul(MS_PER_MINUTE);

        if let Some(snooze_ms) = note.snoozed_until_ms {
            if snooze_ms >= from_ms && snooze_ms <= to_ms {
                out.push(ScheduledOccurrence {
                    note_id: note.id.clone(),
                    title: note.title.clone(),
                    alert_type: note.alert.alert_type,
                    trigger_at_ms: snooze_ms,
                    end_at_ms: snooze_ms.saturating_add(dur_ms),
                    duration_minutes,
                    is_snooze: true,
                    location: note.location.clone(),
                });
            }
        }

        let Some(ref sched) = note.schedule else {
            continue;
        };
        let Ok(instants) =
            expand_schedule_window(sched, from_ms, to_ms, note.occurrence_count, cap)
        else {
            continue;
        };

        for trigger_at_ms in instants {
            out.push(ScheduledOccurrence {
                note_id: note.id.clone(),
                title: note.title.clone(),
                alert_type: note.alert.alert_type,
                trigger_at_ms,
                end_at_ms: trigger_at_ms.saturating_add(dur_ms),
                duration_minutes,
                is_snooze: false,
                location: note.location.clone(),
            });
        }
    }

    out.sort_by(|a, b| {
        a.trigger_at_ms
            .cmp(&b.trigger_at_ms)
            .then_with(|| a.note_id.cmp(&b.note_id))
            .then_with(|| b.is_snooze.cmp(&a.is_snooze))
    });
    out.truncate(cap);
    out
}

fn collect_note_conflicts(
    proposed_starts: &[i64],
    proposed_dur_ms: i64,
    note: &ReminderNote,
    other_starts: &[i64],
    other_dur_ms: i64,
    buffer_ms: i64,
    out: &mut Vec<ScheduleConflict>,
) {
    let mut start_idx = 0usize;

    for &p_start in proposed_starts {
        let p_end = p_start.saturating_add(proposed_dur_ms);

        // Advance left pointer past other occurrences that end too early to overlap or be proximate.
        while start_idx < other_starts.len() {
            let o_end = other_starts[start_idx].saturating_add(other_dur_ms);
            if o_end.saturating_add(buffer_ms) <= p_start {
                start_idx += 1;
            } else {
                break;
            }
        }

        for &o_start in &other_starts[start_idx..] {
            if o_start >= p_end.saturating_add(buffer_ms) {
                break;
            }
            let o_end = o_start.saturating_add(other_dur_ms);
            if let Some((kind, gap_minutes)) =
                classify_conflict(p_start, p_end, o_start, o_end, buffer_ms)
            {
                out.push(ScheduleConflict {
                    kind,
                    other_note_id: note.id.clone(),
                    other_title: note.title.clone(),
                    proposed_start_ms: p_start,
                    proposed_end_ms: p_end,
                    other_start_ms: o_start,
                    other_end_ms: o_end,
                    gap_minutes,
                });
            }
        }
    }
}

fn classify_conflict(
    p_start: i64,
    p_end: i64,
    o_start: i64,
    o_end: i64,
    buffer_ms: i64,
) -> Option<(ConflictKind, i64)> {
    // Half-open interval intersection: [p_start, p_end) ∩ [o_start, o_end) != ∅.
    if p_start < o_end && o_start < p_end {
        return Some((ConflictKind::Overlap, 0));
    }

    let gap_ms = if o_start >= p_end {
        o_start.saturating_sub(p_end)
    } else {
        p_start.saturating_sub(o_end)
    };

    if gap_ms < buffer_ms {
        Some((ConflictKind::Proximity, gap_ms / MS_PER_MINUTE))
    } else {
        None
    }
}

fn effective_duration_minutes(duration: Option<u32>) -> u32 {
    duration
        .filter(|&d| d > 0)
        .unwrap_or(DEFAULT_EVENT_DURATION_MINUTES)
}

#[cfg(test)]
mod tests {
    use std::collections::BTreeMap;

    use jiff::Timestamp;

    use crate::protocol::{AlertConfig, AlertType, ScheduleRule, Weekday};

    use super::*;

    fn utc_ms(iso_utc: &str) -> i64 {
        iso_utc
            .parse::<Timestamp>()
            .expect("valid ISO-8601 UTC timestamp")
            .as_millisecond()
    }

    fn make_note(
        id: &str,
        title: &str,
        status: NoteStatus,
        duration_minutes: Option<u32>,
        schedule: Option<ReminderSchedule>,
    ) -> ReminderNote {
        ReminderNote {
            id: id.to_string(),
            title: title.to_string(),
            body: String::new(),
            status,
            pinned: false,
            tags: Vec::new(),
            location: None,
            duration_minutes,
            metadata: BTreeMap::new(),
            media: Vec::new(),
            schedule,
            alert: AlertConfig {
                alert_type: AlertType::Alarm,
                ..AlertConfig::default()
            },
            snoozed_until_ms: None,
            last_triggered_at_ms: None,
            last_dismissed_at_ms: None,
            occurrence_count: 0,
            next_trigger_at_ms: None,
            schedule_summary: None,
            locked_by_tab_id: None,
            source_tab_id: None,
            source_message_id: None,
            created_at: 0,
            updated_at: 0,
        }
    }

    fn once_schedule(date: &str, time: &str) -> ReminderSchedule {
        ReminderSchedule {
            timezone: "UTC".to_string(),
            rules: vec![ScheduleRule::Once {
                date: date.to_string(),
                time: time.to_string(),
            }],
            start_date: None,
            end_date: None,
            max_occurrences: None,
            exclude_dates: Vec::new(),
        }
    }

    #[test]
    fn detects_hard_overlap_and_back_to_back_proximity() {
        let proposed = once_schedule("2026-06-16", "15:00");
        let overlapping = make_note(
            "note_01",
            "Dentist",
            NoteStatus::Active,
            Some(45),
            Some(once_schedule("2026-06-16", "15:15")),
        );
        let back_to_back = make_note(
            "note_02",
            "Piano lesson",
            NoteStatus::Active,
            Some(30),
            Some(once_schedule("2026-06-16", "15:30")),
        );
        let ten_min_gap = make_note(
            "note_03",
            "Soccer warmup",
            NoteStatus::Active,
            Some(30),
            Some(once_schedule("2026-06-16", "15:40")),
        );
        let safe_fifteen_min_gap = make_note(
            "note_04",
            "Dinner prep",
            NoteStatus::Active,
            Some(30),
            Some(once_schedule("2026-06-16", "15:45")),
        );

        let conflicts = detect_conflicts(
            &proposed,
            30,
            &[overlapping, back_to_back, ten_min_gap, safe_fifteen_min_gap],
            None,
            utc_ms("2026-06-16T00:00:00Z"),
            7,
            DEFAULT_CONFLICT_BUFFER_MINUTES,
        )
        .expect("detect conflicts");

        assert_eq!(conflicts.len(), 3);
        assert_eq!(conflicts[0].other_note_id, "note_01");
        assert_eq!(conflicts[0].kind, ConflictKind::Overlap);
        assert_eq!(conflicts[0].gap_minutes, 0);

        assert_eq!(conflicts[1].other_note_id, "note_02");
        assert_eq!(conflicts[1].kind, ConflictKind::Proximity);
        assert_eq!(conflicts[1].gap_minutes, 0);

        assert_eq!(conflicts[2].other_note_id, "note_03");
        assert_eq!(conflicts[2].kind, ConflictKind::Proximity);
        assert_eq!(conflicts[2].gap_minutes, 10);
    }

    #[test]
    fn ignores_self_note_and_archived_or_completed_notes() {
        let proposed = once_schedule("2026-06-16", "15:00");
        let self_note = make_note(
            "note_self",
            "Self",
            NoteStatus::Active,
            Some(30),
            Some(once_schedule("2026-06-16", "15:00")),
        );
        let completed = make_note(
            "note_done",
            "Completed",
            NoteStatus::Completed,
            Some(30),
            Some(once_schedule("2026-06-16", "15:00")),
        );
        let archived = make_note(
            "note_arch",
            "Archived",
            NoteStatus::Archived,
            Some(30),
            Some(once_schedule("2026-06-16", "15:00")),
        );

        let conflicts = detect_conflicts(
            &proposed,
            30,
            &[self_note, completed, archived],
            Some("note_self"),
            utc_ms("2026-06-16T00:00:00Z"),
            7,
            DEFAULT_CONFLICT_BUFFER_MINUTES,
        )
        .expect("detect conflicts");

        assert!(conflicts.is_empty());
    }

    #[test]
    fn caps_conflicts_at_100_and_sorts_deterministically() {
        let daily_proposed = ReminderSchedule {
            timezone: "UTC".to_string(),
            rules: vec![ScheduleRule::Daily {
                interval: 1,
                times: vec!["09:00".to_string()],
            }],
            start_date: None,
            end_date: None,
            max_occurrences: None,
            exclude_dates: Vec::new(),
        };
        let existing_b = make_note(
            "note_b",
            "Standup B",
            NoteStatus::Active,
            Some(30),
            Some(daily_proposed.clone()),
        );
        let existing_a = make_note(
            "note_a",
            "Standup A",
            NoteStatus::Active,
            Some(30),
            Some(daily_proposed.clone()),
        );

        let conflicts = detect_conflicts(
            &daily_proposed,
            30,
            &[existing_b, existing_a],
            None,
            utc_ms("2026-06-01T00:00:00Z"),
            90,
            DEFAULT_CONFLICT_BUFFER_MINUTES,
        )
        .expect("detect conflicts");

        assert_eq!(conflicts.len(), 100);
        // Same timestamp ties break by other_note_id ascending ("note_a" before "note_b").
        assert_eq!(conflicts[0].other_note_id, "note_a");
        assert_eq!(conflicts[1].other_note_id, "note_b");
        assert_eq!(
            conflicts[0].proposed_start_ms,
            conflicts[1].proposed_start_ms
        );
    }

    #[test]
    fn upcoming_occurrences_includes_snoozes_and_filters_inactive_notes() {
        let mut active_snoozed = make_note(
            "note_01",
            "Camp pickup",
            NoteStatus::Active,
            Some(20),
            Some(ReminderSchedule {
                timezone: "UTC".to_string(),
                rules: vec![ScheduleRule::Weekly {
                    interval: 1,
                    days: vec![Weekday::Tue],
                    times: vec!["15:00".to_string()],
                }],
                start_date: None,
                end_date: None,
                max_occurrences: None,
                exclude_dates: Vec::new(),
            }),
        );
        active_snoozed.snoozed_until_ms = Some(utc_ms("2026-06-16T14:10:00Z"));
        active_snoozed.location = Some("North Field".to_string());

        let snooze_only_note = ReminderNote {
            snoozed_until_ms: Some(utc_ms("2026-06-16T14:30:00Z")),
            ..make_note("note_02", "Quick ping", NoteStatus::Active, None, None)
        };

        let archived_with_snooze = ReminderNote {
            snoozed_until_ms: Some(utc_ms("2026-06-16T14:20:00Z")),
            ..make_note(
                "note_03",
                "Old archived",
                NoteStatus::Archived,
                Some(30),
                Some(once_schedule("2026-06-16", "14:25")),
            )
        };

        let occurrences = upcoming_occurrences(
            &[snooze_only_note, archived_with_snooze, active_snoozed],
            utc_ms("2026-06-16T14:00:00Z"),
            utc_ms("2026-06-16T16:00:00Z"),
            20,
        );

        assert_eq!(occurrences.len(), 3);
        assert_eq!(occurrences[0].note_id, "note_01");
        assert!(occurrences[0].is_snooze);
        assert_eq!(occurrences[0].trigger_at_ms, utc_ms("2026-06-16T14:10:00Z"));
        assert_eq!(occurrences[0].duration_minutes, 20);
        assert_eq!(occurrences[0].location.as_deref(), Some("North Field"));

        assert_eq!(occurrences[1].note_id, "note_02");
        assert!(occurrences[1].is_snooze);
        assert_eq!(
            occurrences[1].duration_minutes,
            DEFAULT_EVENT_DURATION_MINUTES
        );

        assert_eq!(occurrences[2].note_id, "note_01");
        assert!(!occurrences[2].is_snooze);
        assert_eq!(occurrences[2].trigger_at_ms, utc_ms("2026-06-16T15:00:00Z"));
    }
}
