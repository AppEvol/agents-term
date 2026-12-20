//! Persistent store, strict exclusive tab-lock coordination, and atomic JSONL snapshot
//! persistence for Keep-style notes and scheduled reminders/alarms.

use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};

use crate::protocol::{
    AckReminderRequest, AlertConfig, CheckConflictsRequest, CreateReminderRequest, NoteMediaItem,
    NoteStatus, PatchOption, ReminderAckAction, ReminderNote, ScheduleConflict, ScheduleRule,
    ScheduledOccurrence, UpdateReminderRequest,
};
use crate::reminders::{conflicts, media, schedule, summary};
use crate::sys::config::{
    ensure_dir_0700, is_safe_media_id, is_safe_note_id, is_safe_tab_id, quarantine_corrupt_file,
    reminders_media_dir, reminders_notes_path, sweep_stale_tmp_files, write_atomic_file,
};
use crate::sys::log::{log_error, log_warn};
use crate::sys::util::{lock_or_recover, now_ms, rand_hex};

/// Maximum number of persistent notes/reminders stored per VM daemon.
pub const MAX_NOTES: usize = 1000;
pub const MAX_TITLE_CHARS: usize = 200;
pub const MAX_BODY_BYTES: usize = 256 * 1024;
pub const MAX_TAGS: usize = 32;
pub const MAX_TAG_CHARS: usize = 64;
pub const MAX_LOCATION_CHARS: usize = 200;
pub const MAX_METADATA_ENTRIES: usize = 64;
pub const MAX_METADATA_KEY_CHARS: usize = 64;
pub const MAX_METADATA_VALUE_CHARS: usize = 1024;
pub const MAX_DURATION_MINUTES: u32 = 7 * 24 * 60;
pub const MAX_SNOOZE_MINUTES: u32 = 24 * 60;
pub const MAX_AUTO_SILENCE_MINUTES: u32 = 60;
pub const MAX_LEAD_MINUTES_COUNT: usize = 8;
pub const MAX_LEAD_MINUTES_VALUE: u32 = 7 * 24 * 60;

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum ReminderStoreError {
    #[error("Reminder note not found: {0}")]
    NotFound(String),
    #[error("{0}")]
    InvalidInput(String),
    #[error("Note {note_id} is currently locked by tab {owner_tab_id}")]
    NoteLocked {
        note_id: String,
        owner_tab_id: String,
    },
    #[error("Note {note_id} is not attached to tab {tab_id}")]
    NoteNotAttached { note_id: String, tab_id: String },
    #[error("{0}")]
    LimitReached(String),
    #[error("Schedule conflicts with {} existing reminder(s)", .0.len())]
    ScheduleConflict(Vec<ScheduleConflict>),
    #[error("Storage error: {0}")]
    Io(String),
}

#[derive(Default)]
struct ReminderStoreInner {
    notes: Vec<ReminderNote>,
    pending_deletes: Vec<String>,
}

/// Thread-safe, atomically persisted store for temporary host checkouts and pending handoffs
/// of phone-owned notes and reminders.
#[derive(Clone)]
pub struct ReminderStore {
    inner: Arc<Mutex<ReminderStoreInner>>,
    notes_path: Arc<PathBuf>,
    pending_deletes_path: Arc<PathBuf>,
    media_dir: Arc<PathBuf>,
}

fn trim_non_empty(raw: Option<&str>) -> Option<String> {
    raw.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn validate_title(raw: &str) -> Result<String, ReminderStoreError> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Err(ReminderStoreError::InvalidInput(
            "Title must not be empty".to_string(),
        ));
    }
    if trimmed.chars().count() > MAX_TITLE_CHARS {
        return Err(ReminderStoreError::InvalidInput(format!(
            "Title exceeds {MAX_TITLE_CHARS} characters"
        )));
    }
    Ok(trimmed.to_string())
}

fn validate_body(raw: &str) -> Result<String, ReminderStoreError> {
    if raw.len() > MAX_BODY_BYTES {
        return Err(ReminderStoreError::InvalidInput(format!(
            "Body exceeds {MAX_BODY_BYTES} bytes"
        )));
    }
    Ok(raw.to_string())
}

fn validate_tags(tags: Vec<String>) -> Result<Vec<String>, ReminderStoreError> {
    let mut seen = HashSet::with_capacity(tags.len());
    let mut out = Vec::with_capacity(tags.len());
    for raw in tags {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.chars().count() > MAX_TAG_CHARS {
            return Err(ReminderStoreError::InvalidInput(format!(
                "Tag exceeds {MAX_TAG_CHARS} characters"
            )));
        }
        let key = trimmed.to_ascii_lowercase();
        if seen.insert(key) {
            out.push(trimmed.to_string());
        }
    }
    if out.len() > MAX_TAGS {
        return Err(ReminderStoreError::InvalidInput(format!(
            "At most {MAX_TAGS} tags are allowed per note"
        )));
    }
    Ok(out)
}

fn validate_location(raw: Option<String>) -> Result<Option<String>, ReminderStoreError> {
    let Some(loc) = raw.as_deref().map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(None);
    };
    if loc.chars().count() > MAX_LOCATION_CHARS {
        return Err(ReminderStoreError::InvalidInput(format!(
            "Location exceeds {MAX_LOCATION_CHARS} characters"
        )));
    }
    Ok(Some(loc.to_string()))
}

fn validate_duration(duration: Option<u32>) -> Result<Option<u32>, ReminderStoreError> {
    if let Some(mins) = duration {
        if !(1..=MAX_DURATION_MINUTES).contains(&mins) {
            return Err(ReminderStoreError::InvalidInput(format!(
                "durationMinutes must be between 1 and {MAX_DURATION_MINUTES}"
            )));
        }
    }
    Ok(duration)
}

fn validate_metadata(
    meta: BTreeMap<String, String>,
) -> Result<BTreeMap<String, String>, ReminderStoreError> {
    if meta.len() > MAX_METADATA_ENTRIES {
        return Err(ReminderStoreError::InvalidInput(format!(
            "At most {MAX_METADATA_ENTRIES} metadata entries are allowed"
        )));
    }
    let mut out = BTreeMap::new();
    for (k, v) in meta {
        let key = k.trim();
        if key.is_empty() {
            return Err(ReminderStoreError::InvalidInput(
                "Metadata keys must not be empty".to_string(),
            ));
        }
        if key.chars().count() > MAX_METADATA_KEY_CHARS {
            return Err(ReminderStoreError::InvalidInput(format!(
                "Metadata key exceeds {MAX_METADATA_KEY_CHARS} characters"
            )));
        }
        if v.chars().count() > MAX_METADATA_VALUE_CHARS {
            return Err(ReminderStoreError::InvalidInput(format!(
                "Metadata value exceeds {MAX_METADATA_VALUE_CHARS} characters"
            )));
        }
        out.insert(key.to_string(), v);
    }
    if out.len() > MAX_METADATA_ENTRIES {
        return Err(ReminderStoreError::InvalidInput(format!(
            "At most {MAX_METADATA_ENTRIES} metadata entries are allowed"
        )));
    }
    Ok(out)
}

fn validate_alert_config(mut alert: AlertConfig) -> Result<AlertConfig, ReminderStoreError> {
    if !(1..=MAX_SNOOZE_MINUTES).contains(&alert.snooze_minutes) {
        return Err(ReminderStoreError::InvalidInput(format!(
            "snoozeMinutes must be between 1 and {MAX_SNOOZE_MINUTES}"
        )));
    }
    if !(1..=MAX_AUTO_SILENCE_MINUTES).contains(&alert.auto_silence_minutes) {
        return Err(ReminderStoreError::InvalidInput(format!(
            "autoSilenceMinutes must be between 1 and {MAX_AUTO_SILENCE_MINUTES}"
        )));
    }
    if alert.lead_minutes.len() > MAX_LEAD_MINUTES_COUNT {
        return Err(ReminderStoreError::InvalidInput(format!(
            "At most {MAX_LEAD_MINUTES_COUNT} leadMinutes entries are allowed"
        )));
    }
    for &lead in &alert.lead_minutes {
        if !(1..=MAX_LEAD_MINUTES_VALUE).contains(&lead) {
            return Err(ReminderStoreError::InvalidInput(format!(
                "leadMinutes values must be between 1 and {MAX_LEAD_MINUTES_VALUE}"
            )));
        }
    }
    alert.lead_minutes.sort_unstable();
    alert.lead_minutes.dedup();
    Ok(alert)
}

fn validate_write_access_note(
    note: &ReminderNote,
    actor_tab_id: Option<&str>,
) -> Result<(), ReminderStoreError> {
    let actor = actor_tab_id.map(str::trim).filter(|s| !s.is_empty());
    match actor {
        Some(tid) => match note.locked_by_tab_id.as_deref() {
            Some(owner) if owner == tid => Ok(()),
            Some(owner) => Err(ReminderStoreError::NoteLocked {
                note_id: note.id.clone(),
                owner_tab_id: owner.to_string(),
            }),
            None => Err(ReminderStoreError::NoteNotAttached {
                note_id: note.id.clone(),
                tab_id: tid.to_string(),
            }),
        },
        None => match note.locked_by_tab_id.as_deref() {
            None => Ok(()),
            Some(owner) => Err(ReminderStoreError::NoteLocked {
                note_id: note.id.clone(),
                owner_tab_id: owner.to_string(),
            }),
        },
    }
}

fn refresh_computed_fields(note: &mut ReminderNote, now: i64) {
    match &note.schedule {
        Some(sched) => {
            note.schedule_summary = Some(summary::format_schedule_summary(
                sched,
                note.alert.alert_type,
            ));
            if note.status != NoteStatus::Active {
                note.next_trigger_at_ms = None;
                return;
            }
            let anchor = note.last_dismissed_at_ms.map_or(now, |d| d.max(now));
            let sched_next = schedule::next_trigger_after(sched, anchor, note.occurrence_count)
                .ok()
                .flatten();
            let active_snooze = note.snoozed_until_ms.filter(|&s| s > now);
            note.next_trigger_at_ms = match (sched_next, active_snooze) {
                (Some(a), Some(b)) => Some(a.min(b)),
                (Some(a), None) => Some(a),
                (None, Some(b)) => Some(b),
                (None, None) => None,
            };
        }
        None => {
            note.schedule_summary = None;
            note.next_trigger_at_ms = if note.status == NoteStatus::Active {
                note.snoozed_until_ms.filter(|&s| s > now)
            } else {
                None
            };
        }
    }
}

fn serialize_notes(notes: &[ReminderNote]) -> Result<Vec<u8>, ReminderStoreError> {
    let mut bytes = Vec::with_capacity(notes.len() * 256);
    for note in notes {
        serde_json::to_writer(&mut bytes, note)
            .map_err(|e| ReminderStoreError::Io(e.to_string()))?;
        bytes.push(b'\n');
    }
    Ok(bytes)
}

fn persist_notes(notes_path: &Path, notes: &[ReminderNote]) -> Result<(), ReminderStoreError> {
    if let Some(parent) = notes_path.parent() {
        ensure_dir_0700(parent).map_err(|e| ReminderStoreError::Io(e.to_string()))?;
    }
    let bytes = serialize_notes(notes)?;
    write_atomic_file(notes_path, &bytes, 0o600).map_err(|e| ReminderStoreError::Io(e.to_string()))
}

fn generate_unique_note_id(existing: &[ReminderNote]) -> String {
    for _ in 0..8 {
        let candidate = format!("note_{}", rand_hex(8));
        if !existing.iter().any(|n| n.id == candidate) {
            return candidate;
        }
    }
    format!("note_{}", rand_hex(12))
}

fn parse_notes_jsonl(path: &Path, raw: &str) -> (Vec<ReminderNote>, bool) {
    let mut notes = Vec::new();
    let mut seen_ids = HashSet::new();
    let mut had_corrupt = false;
    for (line_no, line) in raw.lines().enumerate() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        let Ok(note) = serde_json::from_str::<ReminderNote>(trimmed) else {
            log_warn(&format!(
                "Ignoring malformed reminder line {} in {}",
                line_no + 1,
                path.display()
            ));
            had_corrupt = true;
            continue;
        };
        if !is_safe_note_id(&note.id) {
            log_warn(&format!(
                "Ignoring reminder with unsafe id at line {} in {}",
                line_no + 1,
                path.display()
            ));
            had_corrupt = true;
            continue;
        }
        if !seen_ids.insert(note.id.clone()) {
            log_warn(&format!(
                "Ignoring duplicate reminder id {} at line {} in {}",
                note.id,
                line_no + 1,
                path.display()
            ));
            had_corrupt = true;
            continue;
        }
        notes.push(note);
    }
    (notes, had_corrupt)
}

fn reconcile_loaded_notes(
    notes: &mut [ReminderNote],
    open_tab_ids: &HashSet<String>,
    now: i64,
) -> bool {
    let mut changed = false;
    for note in notes.iter_mut() {
        let before_media = note.media.len();
        note.media.retain(|m| is_safe_media_id(&m.id));
        if note.media.len() != before_media {
            changed = true;
        }
        if let Some(ref owner) = note.locked_by_tab_id {
            if !open_tab_ids.contains(owner) {
                note.locked_by_tab_id = None;
                changed = true;
            }
        }
        refresh_computed_fields(note, now);
    }
    changed
}

fn apply_update_patch(
    updated: &mut ReminderNote,
    req: &UpdateReminderRequest,
) -> Result<bool, ReminderStoreError> {
    let mut schedule_relevant_change = false;
    if let Some(ref title) = req.title {
        updated.title = validate_title(title)?;
    }
    if let Some(ref body) = req.body {
        updated.body = validate_body(body)?;
    }
    if let Some(status) = req.status {
        if status == NoteStatus::Active && updated.status != NoteStatus::Active {
            schedule_relevant_change = true;
        }
        updated.status = status;
        if status != NoteStatus::Active {
            updated.snoozed_until_ms = None;
        }
    }
    if let Some(pinned) = req.pinned {
        updated.pinned = pinned;
    }
    if let Some(ref tags) = req.tags {
        updated.tags = validate_tags(tags.clone())?;
    }
    match &req.location {
        PatchOption::Absent => {}
        PatchOption::Null => updated.location = None,
        PatchOption::Value(loc) => updated.location = validate_location(Some(loc.clone()))?,
    }
    match &req.duration_minutes {
        PatchOption::Absent => {}
        PatchOption::Null => {
            updated.duration_minutes = None;
            schedule_relevant_change = true;
        }
        PatchOption::Value(mins) => {
            updated.duration_minutes = validate_duration(Some(*mins))?;
            schedule_relevant_change = true;
        }
    }
    if let Some(ref meta) = req.metadata {
        updated.metadata = validate_metadata(meta.clone())?;
    }
    match &req.schedule {
        PatchOption::Absent => {}
        PatchOption::Null => {
            updated.schedule = None;
            updated.snoozed_until_ms = None;
            updated.occurrence_count = 0;
        }
        PatchOption::Value(sched) => {
            schedule::validate_schedule(sched).map_err(ReminderStoreError::InvalidInput)?;
            if updated.schedule.as_ref() != Some(sched) {
                updated.snoozed_until_ms = None;
                updated.occurrence_count = 0;
            }
            updated.schedule = Some(sched.clone());
            schedule_relevant_change = true;
        }
    }
    if let Some(ref alert) = req.alert {
        updated.alert = validate_alert_config(alert.clone())?;
    }
    Ok(schedule_relevant_change)
}

fn should_complete_after_dismiss(note: &ReminderNote, anchor: i64) -> bool {
    let Some(ref sched) = note.schedule else {
        return false;
    };
    if sched
        .max_occurrences
        .is_some_and(|max| note.occurrence_count >= max)
    {
        return true;
    }
    if schedule::is_one_shot(sched) {
        return true;
    }
    let all_explicit_dates = sched
        .rules
        .iter()
        .all(|r| matches!(r, ScheduleRule::Once { .. } | ScheduleRule::Dates { .. }));
    all_explicit_dates
        && schedule::next_trigger_after(sched, anchor, note.occurrence_count)
            .ok()
            .flatten()
            .is_none()
}

fn apply_ack_action(
    note: &mut ReminderNote,
    req: &AckReminderRequest,
    now: i64,
) -> Result<(), ReminderStoreError> {
    match req.action {
        ReminderAckAction::Dismiss => {
            note.snoozed_until_ms = None;
            note.last_triggered_at_ms = req
                .triggered_at_ms
                .or(note.last_triggered_at_ms)
                .or(Some(now));
            note.last_dismissed_at_ms = Some(now);
            note.occurrence_count = note.occurrence_count.saturating_add(1);
            let anchor = req.triggered_at_ms.map_or(now, |t| t.max(now));
            if should_complete_after_dismiss(note, anchor) {
                note.status = NoteStatus::Completed;
            }
        }
        ReminderAckAction::Snooze => {
            let snooze_until = if let Some(until) = req.snoozed_until_ms {
                if until <= now {
                    return Err(ReminderStoreError::InvalidInput(
                        "snoozedUntilMs must be in the future".to_string(),
                    ));
                }
                until
            } else {
                let mins = req.snooze_minutes.unwrap_or(note.alert.snooze_minutes);
                if !(1..=MAX_SNOOZE_MINUTES).contains(&mins) {
                    return Err(ReminderStoreError::InvalidInput(format!(
                        "snoozeMinutes must be between 1 and {MAX_SNOOZE_MINUTES}"
                    )));
                }
                now.saturating_add(i64::from(mins) * 60_000)
            };
            note.snoozed_until_ms = Some(snooze_until);
            if let Some(t) = req.triggered_at_ms {
                note.last_triggered_at_ms = Some(t);
            }
        }
        ReminderAckAction::Complete => {
            note.status = NoteStatus::Completed;
            note.snoozed_until_ms = None;
            note.last_dismissed_at_ms = Some(now);
            if let Some(t) = req.triggered_at_ms {
                note.last_triggered_at_ms = Some(t);
            }
        }
    }
    Ok(())
}

impl ReminderStore {
    /// Loads the reminder store from `$AGENTSTERM_HOME/reminders/`, clearing any dangling
    /// `locked_by_tab_id` whose tab is no longer open.
    pub fn load(open_tab_ids: &HashSet<String>) -> Self {
        Self::load_at(reminders_notes_path(), reminders_media_dir(), open_tab_ids)
    }

    /// Loads a reminder store rooted at `dir` (with `notes.jsonl` and `media/` inside `dir`).
    #[cfg(test)]
    pub fn load_in(dir: PathBuf, open_tab_ids: &HashSet<String>) -> Self {
        Self::load_at(dir.join("notes.jsonl"), dir.join("media"), open_tab_ids)
    }

    fn load_at(notes_path: PathBuf, media_dir: PathBuf, open_tab_ids: &HashSet<String>) -> Self {
        if let Some(parent) = notes_path.parent() {
            sweep_stale_tmp_files(parent, true);
        }
        sweep_stale_tmp_files(&media_dir, true);

        let now = now_ms();
        let mut notes = Vec::new();
        let mut allow_orphan_media_sweep = false;
        let mut needs_resave = false;

        match fs::read_to_string(&notes_path) {
            Ok(raw) => {
                let (parsed, had_corrupt) = parse_notes_jsonl(&notes_path, &raw);
                notes = parsed;
                if had_corrupt {
                    if let Some(backup) = quarantine_corrupt_file(&notes_path) {
                        log_warn(&format!(
                            "Quarantined corrupt {} to {}; skipping orphan media sweep",
                            notes_path.display(),
                            backup.display()
                        ));
                    }
                    needs_resave = true;
                } else {
                    allow_orphan_media_sweep = true;
                }
            }
            Err(err) if err.kind() == std::io::ErrorKind::NotFound => {
                allow_orphan_media_sweep = true;
            }
            Err(err) => {
                log_error(&format!(
                    "Failed to read {} ({err}); preserving media files without orphan sweep",
                    notes_path.display()
                ));
                if err.kind() == std::io::ErrorKind::InvalidData {
                    let _ = quarantine_corrupt_file(&notes_path);
                }
            }
        }

        if reconcile_loaded_notes(&mut notes, open_tab_ids, now) {
            needs_resave = true;
        }

        if allow_orphan_media_sweep {
            let referenced: HashSet<String> = notes
                .iter()
                .flat_map(|n| n.media.iter().map(|m| m.id.clone()))
                .collect();
            let _ = media::sweep_orphan_media_in(&media_dir, &referenced);
        }

        if needs_resave {
            if let Err(err) = persist_notes(&notes_path, &notes) {
                log_error(&format!(
                    "Startup reminder reconciliation save failed: {err}"
                ));
            }
        }

        let pending_deletes_path = notes_path
            .parent()
            .unwrap_or_else(|| Path::new("."))
            .join("pending_deletes.json");
        let pending_deletes = load_pending_deletes(&pending_deletes_path);

        Self {
            inner: Arc::new(Mutex::new(ReminderStoreInner {
                notes,
                pending_deletes,
            })),
            notes_path: Arc::new(notes_path),
            pending_deletes_path: Arc::new(pending_deletes_path),
            media_dir: Arc::new(media_dir),
        }
    }

    pub fn media_dir(&self) -> &Path {
        self.media_dir.as_path()
    }

    /// Returns note IDs deleted by an agent whose deletion has not yet been acknowledged by the phone.
    pub fn pending_deleted_ids(&self) -> Vec<String> {
        lock_or_recover(&self.inner).pending_deletes.clone()
    }

    /// Verifies that `actor_tab_id` (or the human/phone UI when `None`) has write access to `id`.
    pub fn validate_write_access(
        &self,
        id: &str,
        actor_tab_id: Option<&str>,
    ) -> Result<ReminderNote, ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::NotFound(id.to_string()));
        }
        let inner = lock_or_recover(&self.inner);
        let note = inner
            .notes
            .iter()
            .find(|n| n.id == id)
            .ok_or_else(|| ReminderStoreError::NotFound(id.to_string()))?;
        validate_write_access_note(note, actor_tab_id)?;
        Ok(note.clone())
    }

    /// Creates a new note or scheduled reminder, optionally auto-locking it to `auto_lock_tab_id`.
    #[cfg(test)]
    pub fn create(
        &self,
        req: CreateReminderRequest,
        auto_lock_tab_id: Option<&str>,
    ) -> Result<(ReminderNote, Vec<ScheduleConflict>), ReminderStoreError> {
        self.create_with_external_notes(req, auto_lock_tab_id, None)
    }

    /// Creates a new note or scheduled reminder, evaluating schedule conflicts against
    /// `external_notes` (e.g. merged phone + host notes) when provided.
    pub fn create_with_external_notes(
        &self,
        req: CreateReminderRequest,
        auto_lock_tab_id: Option<&str>,
        external_notes: Option<&[ReminderNote]>,
    ) -> Result<(ReminderNote, Vec<ScheduleConflict>), ReminderStoreError> {
        let title = validate_title(&req.title)?;
        let body = validate_body(req.body.as_deref().unwrap_or(""))?;
        let tags = validate_tags(req.tags.unwrap_or_default())?;
        let location = validate_location(req.location)?;
        let duration_minutes = validate_duration(req.duration_minutes)?;
        let metadata = validate_metadata(req.metadata.unwrap_or_default())?;
        let alert = validate_alert_config(req.alert.unwrap_or_default())?;
        if let Some(ref sched) = req.schedule {
            schedule::validate_schedule(sched).map_err(ReminderStoreError::InvalidInput)?;
        }

        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        if inner.notes.len() >= MAX_NOTES {
            return Err(ReminderStoreError::LimitReached(format!(
                "Maximum number of notes ({MAX_NOTES}) reached"
            )));
        }

        let conflict_pool = external_notes.unwrap_or(&inner.notes);
        let found_conflicts = match (&req.schedule, req.check_conflicts.unwrap_or(true)) {
            (Some(sched), true) => {
                let dur = duration_minutes.unwrap_or(conflicts::DEFAULT_EVENT_DURATION_MINUTES);
                let buf = req
                    .buffer_minutes
                    .unwrap_or(conflicts::DEFAULT_CONFLICT_BUFFER_MINUTES);
                let items = conflicts::detect_conflicts(
                    sched,
                    dur,
                    conflict_pool,
                    None,
                    now,
                    schedule::DEFAULT_CONFLICT_HORIZON_DAYS,
                    buf,
                )
                .map_err(ReminderStoreError::InvalidInput)?;
                if req.strict_conflicts == Some(true) && !items.is_empty() {
                    return Err(ReminderStoreError::ScheduleConflict(items));
                }
                items
            }
            _ => Vec::new(),
        };

        let mut note = ReminderNote {
            id: generate_unique_note_id(&inner.notes),
            title,
            body,
            status: NoteStatus::Active,
            pinned: req.pinned.unwrap_or(false),
            tags,
            location,
            duration_minutes,
            metadata,
            media: Vec::new(),
            schedule: req.schedule,
            alert,
            snoozed_until_ms: None,
            last_triggered_at_ms: None,
            last_dismissed_at_ms: None,
            occurrence_count: 0,
            next_trigger_at_ms: None,
            schedule_summary: None,
            locked_by_tab_id: trim_non_empty(auto_lock_tab_id),
            source_tab_id: trim_non_empty(req.source_tab_id.as_deref()),
            source_message_id: trim_non_empty(req.source_message_id.as_deref()),
            created_at: now,
            updated_at: now,
        };
        refresh_computed_fields(&mut note, now);

        let mut staged = inner.notes.clone();
        staged.push(note.clone());
        persist_notes(&self.notes_path, &staged)?;
        inner.notes = staged;
        Ok((note, found_conflicts))
    }

    /// Updates an existing note after enforcing strict write-lock ownership.
    #[cfg(test)]
    pub fn update(
        &self,
        id: &str,
        req: UpdateReminderRequest,
    ) -> Result<(ReminderNote, Vec<ScheduleConflict>), ReminderStoreError> {
        self.update_with_external_notes(id, req, None)
    }

    /// Updates an existing note after enforcing strict write-lock ownership, evaluating
    /// schedule conflicts against `external_notes` (e.g. merged phone + host notes) when provided.
    pub fn update_with_external_notes(
        &self,
        id: &str,
        req: UpdateReminderRequest,
        external_notes: Option<&[ReminderNote]>,
    ) -> Result<(ReminderNote, Vec<ScheduleConflict>), ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::NotFound(id.to_string()));
        }
        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        let pos = inner
            .notes
            .iter()
            .position(|n| n.id == id)
            .ok_or_else(|| ReminderStoreError::NotFound(id.to_string()))?;
        validate_write_access_note(&inner.notes[pos], req.actor_tab_id.as_deref())?;

        let mut updated = inner.notes[pos].clone();
        let schedule_relevant = apply_update_patch(&mut updated, &req)?;

        let conflict_pool = external_notes.unwrap_or(&inner.notes);
        let should_check = updated.status == NoteStatus::Active
            && updated.schedule.is_some()
            && req.check_conflicts.unwrap_or(schedule_relevant);
        let found_conflicts = if should_check {
            if let Some(ref sched) = updated.schedule {
                let dur = updated
                    .duration_minutes
                    .unwrap_or(conflicts::DEFAULT_EVENT_DURATION_MINUTES);
                let buf = req
                    .buffer_minutes
                    .unwrap_or(conflicts::DEFAULT_CONFLICT_BUFFER_MINUTES);
                let items = conflicts::detect_conflicts(
                    sched,
                    dur,
                    conflict_pool,
                    Some(id),
                    now,
                    schedule::DEFAULT_CONFLICT_HORIZON_DAYS,
                    buf,
                )
                .map_err(ReminderStoreError::InvalidInput)?;
                if req.strict_conflicts == Some(true) && !items.is_empty() {
                    return Err(ReminderStoreError::ScheduleConflict(items));
                }
                items
            } else {
                Vec::new()
            }
        } else {
            Vec::new()
        };

        updated.updated_at = now;
        refresh_computed_fields(&mut updated, now);

        let mut staged = inner.notes.clone();
        staged[pos] = updated.clone();
        persist_notes(&self.notes_path, &staged)?;
        inner.notes = staged;
        Ok((updated, found_conflicts))
    }

    /// Deletes an existing note (enforcing write-lock ownership) and cleans up its media files.
    /// When deleted by an agent tab (`actor_tab_id.is_some()`), records a pending delete tombstone
    /// until the phone acknowledges the deletion via `ack_handoff`.
    pub fn delete(
        &self,
        id: &str,
        actor_tab_id: Option<&str>,
    ) -> Result<ReminderNote, ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::NotFound(id.to_string()));
        }
        let record_pending_delete = trim_non_empty(actor_tab_id).is_some();
        let removed = {
            let mut inner = lock_or_recover(&self.inner);
            let pos = inner
                .notes
                .iter()
                .position(|n| n.id == id)
                .ok_or_else(|| ReminderStoreError::NotFound(id.to_string()))?;
            validate_write_access_note(&inner.notes[pos], actor_tab_id)?;

            let mut staged = inner.notes.clone();
            let removed = staged.remove(pos);
            let mut staged_deletes = inner.pending_deletes.clone();
            let added_pending_delete =
                record_pending_delete && !staged_deletes.iter().any(|d| d == id);
            if added_pending_delete {
                staged_deletes.push(id.to_string());
            }
            persist_notes(&self.notes_path, &staged)?;
            if added_pending_delete {
                if let Err(err) =
                    persist_pending_deletes(&self.pending_deletes_path, &staged_deletes)
                {
                    let _ = persist_notes(&self.notes_path, &inner.notes);
                    return Err(err);
                }
            }
            inner.notes = staged;
            inner.pending_deletes = staged_deletes;
            removed
        };
        for item in &removed.media {
            media::delete_media_file_in(&self.media_dir, &item.id);
        }
        Ok(removed)
    }

    /// Acknowledges a fired notification/alarm (dismiss, snooze, or complete).
    /// Always allowed regardless of write-lock state so ringing alarms can always be silenced.
    pub fn ack(
        &self,
        id: &str,
        req: AckReminderRequest,
    ) -> Result<ReminderNote, ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::NotFound(id.to_string()));
        }
        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        let pos = inner
            .notes
            .iter()
            .position(|n| n.id == id)
            .ok_or_else(|| ReminderStoreError::NotFound(id.to_string()))?;

        let mut updated = inner.notes[pos].clone();
        apply_ack_action(&mut updated, &req, now)?;
        updated.updated_at = now;
        refresh_computed_fields(&mut updated, now);

        let mut staged = inner.notes.clone();
        staged[pos] = updated.clone();
        persist_notes(&self.notes_path, &staged)?;
        inner.notes = staged;
        Ok(updated)
    }

    /// Atomically checks out phone-pushed `pushed_notes` and/or locks already-present
    /// `existing_ids` to `tab_id` (all-or-nothing).
    pub fn checkout_notes_for_tab(
        &self,
        tab_id: &str,
        pushed_notes: &[ReminderNote],
        existing_ids: &[String],
    ) -> Result<Vec<ReminderNote>, ReminderStoreError> {
        let tid = tab_id.trim();
        if !is_safe_tab_id(tid) {
            return Err(ReminderStoreError::InvalidInput(
                "Invalid tab id".to_string(),
            ));
        }

        let now = now_ms();
        let (sanitized_pushed, extra_ids) =
            prepare_checkout_inputs(tid, pushed_notes, existing_ids, now)?;

        if sanitized_pushed.is_empty() && extra_ids.is_empty() {
            return Ok(Vec::new());
        }

        let mut inner = lock_or_recover(&self.inner);
        for note in &sanitized_pushed {
            if let Some(existing) = inner.notes.iter().find(|n| n.id == note.id) {
                if let Some(owner) = existing.locked_by_tab_id.as_deref() {
                    if owner != tid {
                        return Err(ReminderStoreError::NoteLocked {
                            note_id: note.id.clone(),
                            owner_tab_id: owner.to_string(),
                        });
                    }
                }
            }
        }
        let mut extra_indices = Vec::with_capacity(extra_ids.len());
        for nid in &extra_ids {
            let pos = inner
                .notes
                .iter()
                .position(|n| n.id == *nid)
                .ok_or_else(|| ReminderStoreError::NotFound(nid.clone()))?;
            if let Some(owner) = inner.notes[pos].locked_by_tab_id.as_deref() {
                if owner != tid {
                    return Err(ReminderStoreError::NoteLocked {
                        note_id: nid.clone(),
                        owner_tab_id: owner.to_string(),
                    });
                }
            }
            extra_indices.push(pos);
        }

        let mut staged = inner.notes.clone();
        let mut out_ids = Vec::with_capacity(sanitized_pushed.len() + extra_indices.len());
        for note in sanitized_pushed {
            if let Some(pos) = staged.iter().position(|n| n.id == note.id) {
                staged[pos] = note.clone();
            } else {
                if staged.len() >= MAX_NOTES {
                    return Err(ReminderStoreError::LimitReached(format!(
                        "Maximum number of notes ({MAX_NOTES}) reached"
                    )));
                }
                staged.push(note.clone());
            }
            out_ids.push(note.id);
        }
        for pos in extra_indices {
            if staged[pos].locked_by_tab_id.as_deref() != Some(tid) {
                staged[pos].locked_by_tab_id = Some(tid.to_string());
                staged[pos].updated_at = now;
            }
            refresh_computed_fields(&mut staged[pos], now);
            out_ids.push(staged[pos].id.clone());
        }

        let checked_out_set: HashSet<&str> = out_ids.iter().map(String::as_str).collect();
        let mut staged_deletes = inner.pending_deletes.clone();
        let before_del_len = staged_deletes.len();
        staged_deletes.retain(|d| !checked_out_set.contains(d.as_str()));

        persist_notes(&self.notes_path, &staged)?;
        if staged_deletes.len() != before_del_len {
            persist_pending_deletes(&self.pending_deletes_path, &staged_deletes)?;
        }
        inner.notes = staged;
        inner.pending_deletes = staged_deletes;

        let result = out_ids
            .into_iter()
            .filter_map(|id| inner.notes.iter().find(|n| n.id == id).cloned())
            .collect();
        Ok(result)
    }

    /// Acknowledges that the phone has durably saved a detached note (or applied a deletion),
    /// removing the host's temporary working copy and temporary media files.
    pub fn ack_handoff(
        &self,
        id: &str,
        acked_updated_at: Option<i64>,
        deleted: bool,
    ) -> Result<bool, ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Ok(false);
        }
        if deleted {
            let mut inner = lock_or_recover(&self.inner);
            let before = inner.pending_deletes.len();
            let mut staged_deletes = inner.pending_deletes.clone();
            staged_deletes.retain(|d| d != id);
            if staged_deletes.len() != before {
                persist_pending_deletes(&self.pending_deletes_path, &staged_deletes)?;
                inner.pending_deletes = staged_deletes;
                return Ok(true);
            }
            return Ok(false);
        }

        let removed = {
            let mut inner = lock_or_recover(&self.inner);
            let Some(pos) = inner.notes.iter().position(|n| n.id == id) else {
                return Ok(false);
            };
            let existing = &inner.notes[pos];
            // Never delete a note that is still actively locked by an open tab or was modified
            // more recently than what the phone acknowledged.
            if existing.locked_by_tab_id.is_some() {
                return Ok(false);
            }
            if let Some(acked) = acked_updated_at {
                if existing.updated_at > acked {
                    return Ok(false);
                }
            }
            let mut staged = inner.notes.clone();
            let removed = staged.remove(pos);
            persist_notes(&self.notes_path, &staged)?;
            inner.notes = staged;
            removed
        };
        for item in &removed.media {
            media::delete_media_file_in(&self.media_dir, &item.id);
        }
        Ok(true)
    }

    /// Merges the phone's permanent notes with temporary host checkouts and pending deletes.
    /// Host copies win for actively locked notes or newer pending-handoff notes.
    pub fn merge_with_phone_notes(&self, phone_notes: Vec<ReminderNote>) -> Vec<ReminderNote> {
        let now = now_ms();
        let inner = lock_or_recover(&self.inner);
        let deleted: HashSet<&str> = inner.pending_deletes.iter().map(String::as_str).collect();
        let mut by_id: HashMap<String, ReminderNote> = HashMap::with_capacity(phone_notes.len());
        for note in phone_notes {
            if !deleted.contains(note.id.as_str()) {
                by_id.insert(note.id.clone(), note);
            }
        }
        for host_note in &inner.notes {
            let host_wins = match by_id.get(&host_note.id) {
                None => true,
                Some(phone_note) => {
                    host_note.locked_by_tab_id.is_some()
                        || host_note.updated_at >= phone_note.updated_at
                }
            };
            if host_wins {
                by_id.insert(host_note.id.clone(), host_note.clone());
            }
        }
        let mut merged: Vec<ReminderNote> = by_id.into_values().collect();
        for note in &mut merged {
            refresh_computed_fields(note, now);
        }
        merged.sort_by(|a, b| {
            b.pinned
                .cmp(&a.pinned)
                .then_with(|| b.updated_at.cmp(&a.updated_at))
                .then_with(|| a.id.cmp(&b.id))
        });
        merged
    }

    /// Atomically locks all requested `note_ids` for `tab_id` (all-or-nothing: validates every ID
    /// exists and is unlocked or already owned by `tab_id` before mutating or persisting anything).
    #[cfg(test)]
    pub fn lock_notes_for_tab(
        &self,
        tab_id: &str,
        note_ids: &[String],
    ) -> Result<Vec<ReminderNote>, ReminderStoreError> {
        let tid = tab_id.trim();
        if !is_safe_tab_id(tid) {
            return Err(ReminderStoreError::InvalidInput(
                "Invalid tab id".to_string(),
            ));
        }
        let mut unique_ids = Vec::with_capacity(note_ids.len());
        let mut seen = HashSet::with_capacity(note_ids.len());
        for raw in note_ids {
            let trimmed = raw.trim();
            if trimmed.is_empty() {
                continue;
            }
            if !is_safe_note_id(trimmed) {
                return Err(ReminderStoreError::NotFound(trimmed.to_string()));
            }
            if seen.insert(trimmed.to_string()) {
                unique_ids.push(trimmed.to_string());
            }
        }
        if unique_ids.is_empty() {
            return Ok(Vec::new());
        }

        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        let mut indices = Vec::with_capacity(unique_ids.len());
        for nid in &unique_ids {
            let pos = inner
                .notes
                .iter()
                .position(|n| n.id == *nid)
                .ok_or_else(|| ReminderStoreError::NotFound(nid.clone()))?;
            if let Some(owner) = inner.notes[pos].locked_by_tab_id.as_deref() {
                if owner != tid {
                    return Err(ReminderStoreError::NoteLocked {
                        note_id: nid.clone(),
                        owner_tab_id: owner.to_string(),
                    });
                }
            }
            indices.push(pos);
        }

        let mut staged = inner.notes.clone();
        let mut any_changed = false;
        for &pos in &indices {
            if staged[pos].locked_by_tab_id.as_deref() != Some(tid) {
                staged[pos].locked_by_tab_id = Some(tid.to_string());
                staged[pos].updated_at = now;
                any_changed = true;
            }
        }
        if any_changed {
            persist_notes(&self.notes_path, &staged)?;
            inner.notes = staged;
        }
        let result = indices
            .into_iter()
            .map(|pos| {
                let mut note = inner.notes[pos].clone();
                refresh_computed_fields(&mut note, now);
                note
            })
            .collect();
        Ok(result)
    }

    /// Releases the lock on `note_id` if currently held by `tab_id`. Returns `Ok(Some(note))` when
    /// a lock was released, or `Ok(None)` if the note was not locked by `tab_id`.
    pub fn unlock_note_for_tab(
        &self,
        tab_id: &str,
        note_id: &str,
    ) -> Result<Option<ReminderNote>, ReminderStoreError> {
        if !is_safe_note_id(note_id) {
            return Ok(None);
        }
        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        let Some(pos) = inner.notes.iter().position(|n| n.id == note_id) else {
            return Ok(None);
        };
        if inner.notes[pos].locked_by_tab_id.as_deref() != Some(tab_id) {
            return Ok(None);
        }

        let mut staged = inner.notes.clone();
        staged[pos].locked_by_tab_id = None;
        refresh_computed_fields(&mut staged[pos], now);
        persist_notes(&self.notes_path, &staged)?;
        let updated = staged[pos].clone();
        inner.notes = staged;
        Ok(Some(updated))
    }

    /// Releases all note locks held by `tab_id` (e.g. when the tab closes or fails to open).
    pub fn unlock_all_for_tab(
        &self,
        tab_id: &str,
    ) -> Result<Vec<ReminderNote>, ReminderStoreError> {
        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        let indices: Vec<usize> = inner
            .notes
            .iter()
            .enumerate()
            .filter_map(|(i, n)| (n.locked_by_tab_id.as_deref() == Some(tab_id)).then_some(i))
            .collect();
        if indices.is_empty() {
            return Ok(Vec::new());
        }

        let mut staged = inner.notes.clone();
        let mut released = Vec::with_capacity(indices.len());
        for pos in indices {
            staged[pos].locked_by_tab_id = None;
            refresh_computed_fields(&mut staged[pos], now);
            released.push(staged[pos].clone());
        }
        persist_notes(&self.notes_path, &staged)?;
        inner.notes = staged;
        Ok(released)
    }

    /// Attaches a persisted [`NoteMediaItem`] to note `id` after verifying write access.
    pub fn attach_media_item(
        &self,
        id: &str,
        actor_tab_id: Option<&str>,
        item: NoteMediaItem,
    ) -> Result<ReminderNote, ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::NotFound(id.to_string()));
        }
        if !is_safe_media_id(&item.id) {
            return Err(ReminderStoreError::InvalidInput(
                "Invalid media id".to_string(),
            ));
        }
        let now = now_ms();
        let mut inner = lock_or_recover(&self.inner);
        let pos = inner
            .notes
            .iter()
            .position(|n| n.id == id)
            .ok_or_else(|| ReminderStoreError::NotFound(id.to_string()))?;
        validate_write_access_note(&inner.notes[pos], actor_tab_id)?;
        if inner.notes[pos].media.len() >= media::MAX_MEDIA_PER_NOTE {
            return Err(ReminderStoreError::LimitReached(format!(
                "At most {} media items are allowed per note",
                media::MAX_MEDIA_PER_NOTE
            )));
        }

        let mut staged = inner.notes.clone();
        staged[pos].media.push(item);
        staged[pos].updated_at = now;
        refresh_computed_fields(&mut staged[pos], now);
        persist_notes(&self.notes_path, &staged)?;
        let updated = staged[pos].clone();
        inner.notes = staged;
        Ok(updated)
    }

    /// Removes a media item from note `id` (enforcing write access) and deletes its backing file.
    pub fn remove_media_item(
        &self,
        id: &str,
        media_id: &str,
        actor_tab_id: Option<&str>,
    ) -> Result<(ReminderNote, NoteMediaItem), ReminderStoreError> {
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::NotFound(id.to_string()));
        }
        let now = now_ms();
        let (updated, removed) = {
            let mut inner = lock_or_recover(&self.inner);
            let pos = inner
                .notes
                .iter()
                .position(|n| n.id == id)
                .ok_or_else(|| ReminderStoreError::NotFound(id.to_string()))?;
            validate_write_access_note(&inner.notes[pos], actor_tab_id)?;
            let media_pos = inner.notes[pos]
                .media
                .iter()
                .position(|m| m.id == media_id)
                .ok_or_else(|| ReminderStoreError::NotFound(media_id.to_string()))?;

            let mut staged = inner.notes.clone();
            let removed = staged[pos].media.remove(media_pos);
            staged[pos].updated_at = now;
            refresh_computed_fields(&mut staged[pos], now);
            persist_notes(&self.notes_path, &staged)?;
            let updated = staged[pos].clone();
            inner.notes = staged;
            (updated, removed)
        };
        media::delete_media_file_in(&self.media_dir, &removed.id);
        Ok((updated, removed))
    }

    /// Returns all notes sorted with pinned notes first, then newest `updated_at`, then `id`.
    pub fn list(&self) -> Vec<ReminderNote> {
        let now = now_ms();
        let inner = lock_or_recover(&self.inner);
        let mut notes = inner.notes.clone();
        for note in &mut notes {
            refresh_computed_fields(note, now);
        }
        notes.sort_by(|a, b| {
            b.pinned
                .cmp(&a.pinned)
                .then_with(|| b.updated_at.cmp(&a.updated_at))
                .then_with(|| a.id.cmp(&b.id))
        });
        notes
    }

    /// Returns a single note by `id` with fresh computed schedule metadata.
    pub fn get(&self, id: &str) -> Option<ReminderNote> {
        if !is_safe_note_id(id) {
            return None;
        }
        let now = now_ms();
        let inner = lock_or_recover(&self.inner);
        let mut note = inner.notes.iter().find(|n| n.id == id)?.clone();
        refresh_computed_fields(&mut note, now);
        Some(note)
    }

    /// Returns notes matching `ids` in the requested order (skipping missing or duplicate IDs).
    pub fn get_many(&self, ids: &[String]) -> Vec<ReminderNote> {
        let now = now_ms();
        let inner = lock_or_recover(&self.inner);
        let mut seen = HashSet::with_capacity(ids.len());
        let mut out = Vec::with_capacity(ids.len());
        for raw in ids {
            let id = raw.trim();
            if !is_safe_note_id(id) || !seen.insert(id.to_string()) {
                continue;
            }
            if let Some(found) = inner.notes.iter().find(|n| n.id == id) {
                let mut note = found.clone();
                refresh_computed_fields(&mut note, now);
                out.push(note);
            }
        }
        out
    }

    /// Evaluates a proposed schedule against all existing active reminders for overlaps/proximity.
    #[cfg(test)]
    pub fn check_conflicts(
        &self,
        req: &CheckConflictsRequest,
    ) -> Result<Vec<ScheduleConflict>, ReminderStoreError> {
        let notes = lock_or_recover(&self.inner).notes.clone();
        Self::check_conflicts_against(req, &notes)
    }

    /// Evaluates a proposed schedule against `all_notes` for overlaps/proximity.
    pub fn check_conflicts_against(
        req: &CheckConflictsRequest,
        all_notes: &[ReminderNote],
    ) -> Result<Vec<ScheduleConflict>, ReminderStoreError> {
        schedule::validate_schedule(&req.schedule).map_err(ReminderStoreError::InvalidInput)?;
        let duration = validate_duration(req.duration_minutes)?
            .unwrap_or(conflicts::DEFAULT_EVENT_DURATION_MINUTES);
        let buffer = req
            .buffer_minutes
            .unwrap_or(conflicts::DEFAULT_CONFLICT_BUFFER_MINUTES);
        let days = req.days.unwrap_or(schedule::DEFAULT_CONFLICT_HORIZON_DAYS);
        if !(1..=schedule::MAX_CONFLICT_HORIZON_DAYS).contains(&days) {
            return Err(ReminderStoreError::InvalidInput(format!(
                "days must be between 1 and {}",
                schedule::MAX_CONFLICT_HORIZON_DAYS
            )));
        }
        let from_ms = req.from_ms.unwrap_or_else(now_ms);
        conflicts::detect_conflicts(
            &req.schedule,
            duration,
            all_notes,
            req.ignore_note_id.as_deref(),
            from_ms,
            days,
            buffer,
        )
        .map_err(ReminderStoreError::InvalidInput)
    }

    /// Expands all active scheduled reminders and active snoozes within `[from_ms, to_ms]`
    /// from the provided note slice.
    pub fn upcoming_for_notes(
        all_notes: &[ReminderNote],
        from_ms: i64,
        to_ms: i64,
    ) -> Result<Vec<ScheduledOccurrence>, ReminderStoreError> {
        if to_ms < from_ms {
            return Err(ReminderStoreError::InvalidInput(
                "to must be greater than or equal to from".to_string(),
            ));
        }
        Ok(conflicts::upcoming_occurrences(
            all_notes,
            from_ms,
            to_ms,
            schedule::MAX_EXPANDED_OCCURRENCES,
        ))
    }
}

fn prepare_checkout_inputs(
    tab_id: &str,
    pushed_notes: &[ReminderNote],
    existing_ids: &[String],
    now: i64,
) -> Result<(Vec<ReminderNote>, Vec<String>), ReminderStoreError> {
    let mut sanitized_pushed = Vec::with_capacity(pushed_notes.len());
    let mut pushed_ids = HashSet::with_capacity(pushed_notes.len());
    for raw in pushed_notes {
        let id = raw.id.trim();
        if !is_safe_note_id(id) {
            return Err(ReminderStoreError::InvalidInput(format!(
                "Invalid note id: {id}"
            )));
        }
        if !pushed_ids.insert(id.to_string()) {
            continue;
        }
        sanitized_pushed.push(sanitize_checkout_note(raw, id, tab_id, now)?);
    }
    let mut extra_ids = Vec::new();
    let mut seen_extra = HashSet::new();
    for raw in existing_ids {
        let trimmed = raw.trim();
        if trimmed.is_empty() || pushed_ids.contains(trimmed) {
            continue;
        }
        if !is_safe_note_id(trimmed) {
            return Err(ReminderStoreError::NotFound(trimmed.to_string()));
        }
        if seen_extra.insert(trimmed.to_string()) {
            extra_ids.push(trimmed.to_string());
        }
    }
    Ok((sanitized_pushed, extra_ids))
}

fn sanitize_checkout_note(
    raw: &ReminderNote,
    id: &str,
    tab_id: &str,
    now: i64,
) -> Result<ReminderNote, ReminderStoreError> {
    let title = validate_title(&raw.title)?;
    let body = validate_body(&raw.body)?;
    let tags = validate_tags(raw.tags.clone())?;
    let location = validate_location(raw.location.clone())?;
    let duration_minutes = validate_duration(raw.duration_minutes)?;
    let metadata = validate_metadata(raw.metadata.clone())?;
    let alert = validate_alert_config(raw.alert.clone())?;
    if let Some(ref sched) = raw.schedule {
        schedule::validate_schedule(sched).map_err(ReminderStoreError::InvalidInput)?;
    }
    let media_items: Vec<NoteMediaItem> = raw
        .media
        .iter()
        .filter(|m| is_safe_media_id(&m.id))
        .take(media::MAX_MEDIA_PER_NOTE)
        .cloned()
        .collect();
    let mut cleaned = ReminderNote {
        id: id.to_string(),
        title,
        body,
        status: raw.status,
        pinned: raw.pinned,
        tags,
        location,
        duration_minutes,
        metadata,
        media: media_items,
        schedule: raw.schedule.clone(),
        alert,
        snoozed_until_ms: raw.snoozed_until_ms,
        last_triggered_at_ms: raw.last_triggered_at_ms,
        last_dismissed_at_ms: raw.last_dismissed_at_ms,
        occurrence_count: raw.occurrence_count,
        next_trigger_at_ms: None,
        schedule_summary: None,
        locked_by_tab_id: Some(tab_id.to_string()),
        source_tab_id: raw.source_tab_id.clone(),
        source_message_id: raw.source_message_id.clone(),
        created_at: if raw.created_at > 0 {
            raw.created_at
        } else {
            now
        },
        updated_at: if raw.updated_at > 0 {
            raw.updated_at
        } else {
            now
        },
    };
    refresh_computed_fields(&mut cleaned, now);
    Ok(cleaned)
}

fn load_pending_deletes(path: &Path) -> Vec<String> {
    let Ok(raw) = fs::read_to_string(path) else {
        return Vec::new();
    };
    let parsed: Vec<String> = serde_json::from_str(&raw).unwrap_or_default();
    let mut seen = HashSet::new();
    parsed
        .into_iter()
        .filter(|id| is_safe_note_id(id) && seen.insert(id.clone()))
        .collect()
}

fn persist_pending_deletes(path: &Path, ids: &[String]) -> Result<(), ReminderStoreError> {
    if ids.is_empty() {
        if let Err(err) = fs::remove_file(path) {
            if err.kind() != std::io::ErrorKind::NotFound {
                return Err(ReminderStoreError::Io(format!(
                    "Failed removing {}: {err}",
                    path.display()
                )));
            }
        }
        return Ok(());
    }
    if let Some(parent) = path.parent() {
        ensure_dir_0700(parent).map_err(|e| ReminderStoreError::Io(e.to_string()))?;
    }
    let bytes = serde_json::to_vec(ids).map_err(|e| ReminderStoreError::Io(e.to_string()))?;
    write_atomic_file(path, &bytes, 0o600).map_err(|e| ReminderStoreError::Io(e.to_string()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::protocol::{AlertType, ReminderSchedule, Weekday};
    use crate::sys::failpoint;
    use std::os::unix::fs::PermissionsExt;

    fn sample_once_schedule(date: &str, time: &str) -> ReminderSchedule {
        ReminderSchedule {
            timezone: "America/Denver".to_string(),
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

    fn sample_weekly_schedule(days: Vec<Weekday>, time: &str) -> ReminderSchedule {
        ReminderSchedule {
            timezone: "America/Denver".to_string(),
            rules: vec![ScheduleRule::Weekly {
                interval: 1,
                days,
                times: vec![time.to_string()],
            }],
            start_date: Some("2027-06-01".to_string()),
            end_date: Some("2027-08-31".to_string()),
            max_occurrences: None,
            exclude_dates: Vec::new(),
        }
    }

    fn create_req(title: &str) -> CreateReminderRequest {
        CreateReminderRequest {
            title: title.to_string(),
            body: Some("Initial body".to_string()),
            tags: Some(vec![
                "  Kids ".to_string(),
                "kids".to_string(),
                "Summer".to_string(),
            ]),
            ..Default::default()
        }
    }

    #[test]
    fn create_update_delete_and_persistence_roundtrip() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-rt");
        let dir = tmp.join("reminders");
        let open_tabs = HashSet::new();
        let store = ReminderStore::load_in(dir.clone(), &open_tabs);

        let mut req = create_req("  Camp Pickup  ");
        req.schedule = Some(sample_weekly_schedule(
            vec![Weekday::Tue, Weekday::Thu],
            "15:00",
        ));
        req.alert = Some(AlertConfig {
            alert_type: AlertType::Alarm,
            ..Default::default()
        });
        req.location = Some("YMCA".to_string());
        req.duration_minutes = Some(30);

        let (created, conflicts) = store.create(req, None).unwrap();
        assert!(conflicts.is_empty());
        assert!(is_safe_note_id(&created.id));
        assert_eq!(created.title, "Camp Pickup");
        assert_eq!(created.tags, vec!["Kids".to_string(), "Summer".to_string()]);
        assert!(created.schedule_summary.is_some());
        assert!(created.next_trigger_at_ms.is_some());

        // File permissions must be 0600 inside 0700 directory.
        let notes_path = dir.join("notes.jsonl");
        assert_eq!(
            fs::symlink_metadata(&dir).unwrap().permissions().mode() & 0o777,
            0o700
        );
        assert_eq!(
            fs::symlink_metadata(&notes_path)
                .unwrap()
                .permissions()
                .mode()
                & 0o777,
            0o600
        );

        // Update with PatchOption clears.
        let (updated, _) = store
            .update(
                &created.id,
                UpdateReminderRequest {
                    title: Some("Updated Camp".to_string()),
                    location: PatchOption::Null,
                    duration_minutes: PatchOption::Null,
                    ..Default::default()
                },
            )
            .unwrap();
        assert_eq!(updated.title, "Updated Camp");
        assert_eq!(updated.location, None);
        assert_eq!(updated.duration_minutes, None);

        // Reload from disk and confirm persistence round-trip.
        let reloaded = ReminderStore::load_in(dir, &open_tabs);
        let fetched = reloaded.get(&created.id).expect("persisted note");
        assert_eq!(fetched.title, "Updated Camp");
        assert_eq!(fetched.location, None);

        // Delete removes note.
        let deleted = reloaded.delete(&created.id, None).unwrap();
        assert_eq!(deleted.id, created.id);
        assert!(reloaded.get(&created.id).is_none());
    }

    #[test]
    fn strict_write_locks_enforce_attached_only_and_atomic_multi_lock() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-locks");
        let dir = tmp.join("reminders");
        let open_tabs: HashSet<String> = ["tab_a".to_string(), "tab_b".to_string()]
            .into_iter()
            .collect();
        let store = ReminderStore::load_in(dir.clone(), &open_tabs);

        // Note 1 created by human (unlocked).
        let (n1, _) = store.create(create_req("Human Note"), None).unwrap();
        assert_eq!(n1.locked_by_tab_id, None);

        // Agent tab_a CANNOT edit unlocked Note 1!
        let err = store
            .update(
                &n1.id,
                UpdateReminderRequest {
                    title: Some("Hijack".to_string()),
                    actor_tab_id: Some("tab_a".to_string()),
                    ..Default::default()
                },
            )
            .unwrap_err();
        assert_eq!(
            err,
            ReminderStoreError::NoteNotAttached {
                note_id: n1.id.clone(),
                tab_id: "tab_a".to_string(),
            }
        );

        // Note 2 created by tab_a -> auto-locked to tab_a.
        let (n2, _) = store
            .create(create_req("Agent Note"), Some("tab_a"))
            .unwrap();
        assert_eq!(n2.locked_by_tab_id.as_deref(), Some("tab_a"));

        // Human (actor_tab_id = None) CANNOT edit or delete locked Note 2.
        assert_eq!(
            store
                .update(
                    &n2.id,
                    UpdateReminderRequest {
                        title: Some("Phone edit".to_string()),
                        ..Default::default()
                    },
                )
                .unwrap_err(),
            ReminderStoreError::NoteLocked {
                note_id: n2.id.clone(),
                owner_tab_id: "tab_a".to_string(),
            }
        );
        assert_eq!(
            store.delete(&n2.id, None).unwrap_err(),
            ReminderStoreError::NoteLocked {
                note_id: n2.id.clone(),
                owner_tab_id: "tab_a".to_string(),
            }
        );

        // Agent tab_b CANNOT edit Note 2 either.
        assert_eq!(
            store
                .update(
                    &n2.id,
                    UpdateReminderRequest {
                        title: Some("Tab B edit".to_string()),
                        actor_tab_id: Some("tab_b".to_string()),
                        ..Default::default()
                    },
                )
                .unwrap_err(),
            ReminderStoreError::NoteLocked {
                note_id: n2.id.clone(),
                owner_tab_id: "tab_a".to_string(),
            }
        );

        // Agent tab_a CAN edit Note 2.
        let (edited, _) = store
            .update(
                &n2.id,
                UpdateReminderRequest {
                    title: Some("Agent Edited".to_string()),
                    actor_tab_id: Some("tab_a".to_string()),
                    ..Default::default()
                },
            )
            .unwrap();
        assert_eq!(edited.title, "Agent Edited");

        // Atomic all-or-nothing lock: tab_b tries to lock [n1, n2] -> fails on n2, leaves n1 unlocked!
        let lock_err = store
            .lock_notes_for_tab("tab_b", &[n1.id.clone(), n2.id.clone()])
            .unwrap_err();
        assert_eq!(
            lock_err,
            ReminderStoreError::NoteLocked {
                note_id: n2.id.clone(),
                owner_tab_id: "tab_a".to_string(),
            }
        );
        assert_eq!(store.get(&n1.id).unwrap().locked_by_tab_id, None);

        // Unlock all for tab_a releases n2, then human can edit it.
        let released = store.unlock_all_for_tab("tab_a").unwrap();
        assert_eq!(released.len(), 1);
        assert_eq!(released[0].id, n2.id);
        assert_eq!(released[0].locked_by_tab_id, None);
        let (human_edited, _) = store
            .update(
                &n2.id,
                UpdateReminderRequest {
                    title: Some("Human After Unlock".to_string()),
                    ..Default::default()
                },
            )
            .unwrap();
        assert_eq!(human_edited.title, "Human After Unlock");

        // Lock n1 to tab_b, then reload with tab_b absent from open_tab_ids -> dangling lock cleared!
        store
            .lock_notes_for_tab("tab_b", std::slice::from_ref(&n1.id))
            .unwrap();
        assert_eq!(
            store.get(&n1.id).unwrap().locked_by_tab_id.as_deref(),
            Some("tab_b")
        );
        let reloaded = ReminderStore::load_in(dir, &HashSet::new());
        assert_eq!(reloaded.get(&n1.id).unwrap().locked_by_tab_id, None);
    }

    #[test]
    fn ack_always_allowed_even_while_locked_and_handles_snooze_dismiss_complete() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-ack");
        let dir = tmp.join("reminders");
        let store = ReminderStore::load_in(dir, &HashSet::new());

        let mut req = create_req("Take meds");
        req.schedule = Some(sample_once_schedule("2028-05-01", "09:00"));
        let (note, _) = store.create(req, Some("tab_owner")).unwrap();
        assert_eq!(note.locked_by_tab_id.as_deref(), Some("tab_owner"));

        // Snooze succeeds despite tab_owner lock.
        let snoozed = store
            .ack(
                &note.id,
                AckReminderRequest {
                    action: ReminderAckAction::Snooze,
                    triggered_at_ms: Some(1_000_000),
                    snooze_minutes: Some(15),
                    snoozed_until_ms: None,
                },
            )
            .unwrap();
        assert!(snoozed.snoozed_until_ms.is_some());
        assert_eq!(snoozed.status, NoteStatus::Active);

        // Dismiss on one-shot clears snooze, increments occurrence_count, and marks Completed.
        let dismissed = store
            .ack(
                &note.id,
                AckReminderRequest {
                    action: ReminderAckAction::Dismiss,
                    triggered_at_ms: Some(1_000_000),
                    snooze_minutes: None,
                    snoozed_until_ms: None,
                },
            )
            .unwrap();
        assert_eq!(dismissed.snoozed_until_ms, None);
        assert_eq!(dismissed.occurrence_count, 1);
        assert_eq!(dismissed.status, NoteStatus::Completed);
        assert_eq!(dismissed.next_trigger_at_ms, None);
    }

    #[test]
    fn strict_conflicts_blocks_overlapping_create() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-conflict");
        let store = ReminderStore::load_in(tmp.join("reminders"), &HashSet::new());

        let mut first = create_req("Dentist");
        first.schedule = Some(sample_once_schedule("2027-07-10", "15:00"));
        first.duration_minutes = Some(60);
        store.create(first, None).unwrap();

        let mut overlapping = create_req("Soccer");
        overlapping.schedule = Some(sample_once_schedule("2027-07-10", "15:30"));
        overlapping.duration_minutes = Some(30);
        overlapping.strict_conflicts = Some(true);

        // Use explicit check_conflicts endpoint with from_ms inside window too.
        let check = store
            .check_conflicts(&CheckConflictsRequest {
                schedule: sample_once_schedule("2027-07-10", "15:30"),
                duration_minutes: Some(30),
                buffer_minutes: Some(15),
                days: Some(30),
                from_ms: Some(1_814_400_000_000), // 2027-07-01T00:00:00Z
                ignore_note_id: None,
            })
            .unwrap();
        assert!(!check.is_empty());

        // Create overlapping within the default 60-day horizon from now.
        let tz = jiff::tz::TimeZone::get("America/Denver").unwrap();
        let ts = jiff::Timestamp::from_millisecond(now_ms()).unwrap();
        let tomorrow = tz.to_datetime(ts).date().tomorrow().unwrap().to_string();

        let mut soon_a = create_req("Soon A");
        soon_a.schedule = Some(sample_once_schedule(&tomorrow, "14:00"));
        soon_a.duration_minutes = Some(60);
        store.create(soon_a, None).unwrap();

        let mut soon_b = create_req("Soon B");
        soon_b.schedule = Some(sample_once_schedule(&tomorrow, "14:30"));
        soon_b.duration_minutes = Some(30);
        soon_b.strict_conflicts = Some(true);
        let err = store.create(soon_b, None).unwrap_err();
        assert!(matches!(err, ReminderStoreError::ScheduleConflict(c) if !c.is_empty()));
    }

    #[test]
    fn corrupt_lines_quarantined_and_crash_before_rename_preserves_previous_snapshot() {
        let _guard = failpoint::env_lock();
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-crash");
        let dir = tmp.join("reminders");
        let store = ReminderStore::load_in(dir.clone(), &HashSet::new());

        let (n1, _) = store.create(create_req("Durable Note"), None).unwrap();

        // Simulate crash before rename during second create: first note must survive on disk
        // and in-memory state must remain consistent.
        let crash_res = {
            let _fp = failpoint::arm(
                "atomic_write.before_rename",
                &dir,
                failpoint::FailAction::CrashNoCleanup,
            );
            store.create(create_req("Crashed Note"), None)
        };
        assert!(matches!(crash_res, Err(ReminderStoreError::Io(_))));
        assert_eq!(store.list().len(), 1);

        // Reload sweeps stale tmp file and retains Durable Note.
        let recovered = ReminderStore::load_in(dir.clone(), &HashSet::new());
        assert_eq!(recovered.list().len(), 1);
        assert_eq!(recovered.list()[0].id, n1.id);

        // Append a corrupt JSON line + unsafe ID line to notes.jsonl and reload.
        let notes_path = dir.join("notes.jsonl");
        let mut raw = fs::read_to_string(&notes_path).unwrap();
        raw.push_str("{broken json\n");
        raw.push_str("{\"id\":\"../escape\",\"title\":\"Bad\"}\n");
        fs::write(&notes_path, raw).unwrap();

        let quarantined_store = ReminderStore::load_in(dir.clone(), &HashSet::new());
        assert_eq!(quarantined_store.list().len(), 1);
        assert_eq!(quarantined_store.list()[0].id, n1.id);
        let has_quarantine = fs::read_dir(&dir).unwrap().flatten().any(|e| {
            e.file_name()
                .to_string_lossy()
                .starts_with("notes.jsonl.corrupt.")
        });
        assert!(has_quarantine, "expected corrupt notes.jsonl quarantine");
    }

    #[test]
    fn media_attach_remove_and_delete_cleanup() {
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-media");
        let dir = tmp.join("reminders");
        let store = ReminderStore::load_in(dir.clone(), &HashSet::new());
        let (note, _) = store.create(create_req("With Media"), None).unwrap();

        let img = media::save_image_in(
            store.media_dir(),
            b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRtest",
            Some("receipt.png"),
        )
        .unwrap();
        let attached = store
            .attach_media_item(&note.id, None, img.clone())
            .unwrap();
        assert_eq!(attached.media.len(), 1);
        assert!(media::read_media_in(store.media_dir(), &img).is_some());

        let (after_remove, removed_item) =
            store.remove_media_item(&note.id, &img.id, None).unwrap();
        assert!(after_remove.media.is_empty());
        assert_eq!(removed_item.id, img.id);
        assert!(media::read_media_in(store.media_dir(), &img).is_none());

        // Attach another item and delete the entire note -> media file deleted too.
        let html = media::save_html_in(
            store.media_dir(),
            b"<html><title>Summary</title><body>Ok</body></html>",
            None,
        )
        .unwrap();
        store
            .attach_media_item(&note.id, None, html.clone())
            .unwrap();
        assert!(media::read_media_in(store.media_dir(), &html).is_some());
        store.delete(&note.id, None).unwrap();
        assert!(media::read_media_in(store.media_dir(), &html).is_none());
    }

    #[test]
    fn delete_persists_notes_before_pending_deletes_and_rolls_back_on_failure() {
        let _guard = failpoint::env_lock();
        let tmp = crate::sys::util::TempDirGuard::new("agentsterm-rem-store-del-order");
        let dir = tmp.join("reminders");
        let store = ReminderStore::load_in(dir.clone(), &HashSet::new());
        let (note, _) = store.create(create_req("Keep On Failure"), None).unwrap();
        store
            .checkout_notes_for_tab("tab-agent", &[], std::slice::from_ref(&note.id))
            .unwrap();
        let notes_path = dir.join("notes.jsonl");
        let deletes_path = dir.join("pending_deletes.json");

        // Failure writing notes.jsonl must not record a tombstone in pending_deletes.json.
        let res = {
            let _fp = failpoint::arm(
                "atomic_write.before_rename",
                &notes_path,
                failpoint::FailAction::Errno(libc::EIO),
            );
            store.delete(&note.id, Some("tab-agent"))
        };
        assert!(matches!(res, Err(ReminderStoreError::Io(_))));
        assert!(store.pending_deleted_ids().is_empty());
        assert!(!deletes_path.exists());
        assert!(store.get(&note.id).is_some());

        // Failure writing pending_deletes.json must roll back notes.jsonl so disk matches memory.
        let res = {
            let _fp = failpoint::arm(
                "atomic_write.before_rename",
                &deletes_path,
                failpoint::FailAction::Errno(libc::EIO),
            );
            store.delete(&note.id, Some("tab-agent"))
        };
        assert!(matches!(res, Err(ReminderStoreError::Io(_))));
        assert!(store.pending_deleted_ids().is_empty());
        assert!(store.get(&note.id).is_some());
        let reloaded = ReminderStore::load_in(dir, &HashSet::new());
        assert!(reloaded.get(&note.id).is_some());
        assert!(reloaded.pending_deleted_ids().is_empty());
    }
}
