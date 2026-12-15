//! Wire models for persistent Notes & Reminders, flexible multi-rule schedules,
//! exclusive per-note tab locks, media attachments, and deterministic conflict checks.

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::fmt;
use std::str::FromStr;

use super::enums::ParseWireEnumError;
use super::{default_true, is_false, PatchOption, TabRecord};

fn default_one() -> u32 {
    1
}

pub const DEFAULT_SNOOZE_MINUTES: u32 = 10;
pub const DEFAULT_AUTO_SILENCE_MINUTES: u32 = 10;

fn default_snooze_minutes() -> u32 {
    DEFAULT_SNOOZE_MINUTES
}

fn default_auto_silence_minutes() -> u32 {
    DEFAULT_AUTO_SILENCE_MINUTES
}

/// Lifecycle status of a persistent note/reminder.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NoteStatus {
    #[default]
    Active,
    Completed,
    Archived,
}

impl NoteStatus {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Active => "active",
            Self::Completed => "completed",
            Self::Archived => "archived",
        }
    }
}

impl fmt::Display for NoteStatus {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for NoteStatus {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "active" => Ok(Self::Active),
            "completed" => Ok(Self::Completed),
            "archived" => Ok(Self::Archived),
            other => Err(ParseWireEnumError {
                type_name: "NoteStatus",
                value: other.to_string(),
                expected: "'active', 'completed', or 'archived'",
            }),
        }
    }
}

/// Delivery style when a scheduled reminder fires on the phone.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AlertType {
    #[default]
    Notification,
    Alarm,
}

impl AlertType {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Notification => "notification",
            Self::Alarm => "alarm",
        }
    }
}

impl fmt::Display for AlertType {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for AlertType {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s {
            "notification" => Ok(Self::Notification),
            "alarm" => Ok(Self::Alarm),
            other => Err(ParseWireEnumError {
                type_name: "AlertType",
                value: other.to_string(),
                expected: "'notification' or 'alarm'",
            }),
        }
    }
}

/// Type of binary/rich payload owned by a note.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum NoteMediaKind {
    Image,
    HtmlArtifact,
}

impl NoteMediaKind {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Image => "image",
            Self::HtmlArtifact => "html_artifact",
        }
    }
}

impl fmt::Display for NoteMediaKind {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

/// Day of week used in weekly and monthly-nth-weekday schedule rules.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, PartialOrd, Ord, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Weekday {
    Mon,
    Tue,
    Wed,
    Thu,
    Fri,
    Sat,
    Sun,
}

impl Weekday {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Mon => "mon",
            Self::Tue => "tue",
            Self::Wed => "wed",
            Self::Thu => "thu",
            Self::Fri => "fri",
            Self::Sat => "sat",
            Self::Sun => "sun",
        }
    }

    pub const fn display_short(self) -> &'static str {
        match self {
            Self::Mon => "Mon",
            Self::Tue => "Tue",
            Self::Wed => "Wed",
            Self::Thu => "Thu",
            Self::Fri => "Fri",
            Self::Sat => "Sat",
            Self::Sun => "Sun",
        }
    }
}

impl fmt::Display for Weekday {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for Weekday {
    type Err = ParseWireEnumError;

    fn from_str(s: &str) -> Result<Self, Self::Err> {
        match s.trim().to_ascii_lowercase().as_str() {
            "mon" | "monday" => Ok(Self::Mon),
            "tue" | "tues" | "tuesday" => Ok(Self::Tue),
            "wed" | "wednesday" => Ok(Self::Wed),
            "thu" | "thur" | "thurs" | "thursday" => Ok(Self::Thu),
            "fri" | "friday" => Ok(Self::Fri),
            "sat" | "saturday" => Ok(Self::Sat),
            "sun" | "sunday" => Ok(Self::Sun),
            other => Err(ParseWireEnumError {
                type_name: "Weekday",
                value: other.to_string(),
                expected: "'mon', 'tue', 'wed', 'thu', 'fri', 'sat', or 'sun'",
            }),
        }
    }
}

/// Action reported when a user interacts with a fired notification or alarm.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ReminderAckAction {
    Dismiss,
    Snooze,
    Complete,
}

/// Classification of a detected schedule conflict between two events.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ConflictKind {
    Overlap,
    Proximity,
}

/// Explicit local date (`YYYY-MM-DD`) and local wall-clock time (`HH:MM`) entry.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, PartialOrd, Ord, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalDateTimeEntry {
    pub date: String,
    pub time: String,
}

/// One firing rule inside a [`ReminderSchedule`]. Multiple rules merge onto one timeline
/// (e.g. `Tue/Thu @ 15:00` plus `Fri @ 17:00`).
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ScheduleRule {
    /// Fires once on `date` (`YYYY-MM-DD`) at `time` (`HH:MM`) in the schedule's timezone.
    #[serde(rename_all = "camelCase")]
    Once { date: String, time: String },
    /// Fires on an explicit list of irregular local date/time pairs.
    #[serde(rename_all = "camelCase")]
    Dates { entries: Vec<LocalDateTimeEntry> },
    /// Fires every `interval` days at each wall-clock time in `times` (`HH:MM`).
    #[serde(rename_all = "camelCase")]
    Daily {
        #[serde(default = "default_one")]
        interval: u32,
        times: Vec<String>,
    },
    /// Fires every `interval` weeks on `days` at each time in `times` (`HH:MM`).
    #[serde(rename_all = "camelCase")]
    Weekly {
        #[serde(default = "default_one")]
        interval: u32,
        days: Vec<Weekday>,
        times: Vec<String>,
    },
    /// Fires every `interval` months on `daysOfMonth` (`1..=31` or `-1` for last day of month).
    #[serde(rename_all = "camelCase")]
    MonthlyDay {
        #[serde(default = "default_one")]
        interval: u32,
        days_of_month: Vec<i32>,
        times: Vec<String>,
    },
    /// Fires every `interval` months on the `nth` weekday (`1..=5`, or `-1` for last weekday).
    #[serde(rename_all = "camelCase")]
    MonthlyNthWeekday {
        #[serde(default = "default_one")]
        interval: u32,
        nth: i32,
        weekday: Weekday,
        times: Vec<String>,
    },
    /// Fires every `interval` years on `month` (`1..=12`) and `day` (`1..=31`, clamped on non-leap years).
    #[serde(rename_all = "camelCase")]
    Yearly {
        #[serde(default = "default_one")]
        interval: u32,
        month: u32,
        day: u32,
        times: Vec<String>,
    },
}

/// Timezone-aware, multi-rule schedule configuration for a reminder.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReminderSchedule {
    /// IANA timezone ID (e.g. `"America/Denver"`).
    pub timezone: String,
    /// One or more schedule rules combined onto a single chronological timeline.
    #[serde(default)]
    pub rules: Vec<ScheduleRule>,
    /// Optional inclusive start date (`YYYY-MM-DD`) in `timezone`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub start_date: Option<String>,
    /// Optional inclusive end date (`YYYY-MM-DD`) in `timezone`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub end_date: Option<String>,
    /// Optional maximum number of occurrences from the start of the schedule.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_occurrences: Option<u32>,
    /// Local dates (`YYYY-MM-DD`) skipped without breaking the series.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub exclude_dates: Vec<String>,
}

/// Alert behavior configuration when a reminder triggers.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AlertConfig {
    #[serde(default)]
    pub alert_type: AlertType,
    #[serde(default = "default_snooze_minutes")]
    pub snooze_minutes: u32,
    #[serde(default = "default_auto_silence_minutes")]
    pub auto_silence_minutes: u32,
    #[serde(default = "default_true")]
    pub vibrate: bool,
    /// Optional advance heads-up notifications (minutes before the main trigger).
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub lead_minutes: Vec<u32>,
}

impl Default for AlertConfig {
    fn default() -> Self {
        Self {
            alert_type: AlertType::Notification,
            snooze_minutes: DEFAULT_SNOOZE_MINUTES,
            auto_silence_minutes: DEFAULT_AUTO_SILENCE_MINUTES,
            vibrate: true,
            lead_minutes: Vec::new(),
        }
    }
}

/// Metadata for an image or HTML artifact owned by a note under `$AGENTSTERM_HOME/reminders/media/`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NoteMediaItem {
    pub id: String,
    pub kind: NoteMediaKind,
    #[serde(default)]
    pub name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title: Option<String>,
    #[serde(default)]
    pub mime_type: String,
    #[serde(default)]
    pub bytes: u64,
    #[serde(default)]
    pub sha256: String,
    #[serde(default)]
    pub created_at: i64,
}

/// Persistent Keep-style note and optional scheduled reminder/alarm.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReminderNote {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub body: String,
    #[serde(default)]
    pub status: NoteStatus,
    #[serde(default, skip_serializing_if = "is_false")]
    pub pinned: bool,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub location: Option<String>,
    /// Event duration in minutes used for deterministic conflict overlap detection.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub duration_minutes: Option<u32>,
    #[serde(default, skip_serializing_if = "BTreeMap::is_empty")]
    pub metadata: BTreeMap<String, String>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub media: Vec<NoteMediaItem>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub schedule: Option<ReminderSchedule>,
    #[serde(default)]
    pub alert: AlertConfig,
    /// Active snooze override instant (epoch ms), if currently snoozed.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub snoozed_until_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_triggered_at_ms: Option<i64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub last_dismissed_at_ms: Option<i64>,
    #[serde(default)]
    pub occurrence_count: u32,
    /// Computed next trigger instant (epoch ms) for display and sorting.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub next_trigger_at_ms: Option<i64>,
    /// Compact human-readable schedule summary generated by the daemon.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub schedule_summary: Option<String>,
    /// Open agent tab currently holding an exclusive write-lock on this note, if any.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub locked_by_tab_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_tab_id: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub source_message_id: Option<String>,
    #[serde(default)]
    pub created_at: i64,
    #[serde(default)]
    pub updated_at: i64,
}

/// One materialized occurrence of a scheduled reminder within a query window.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScheduledOccurrence {
    pub note_id: String,
    pub title: String,
    pub alert_type: AlertType,
    pub trigger_at_ms: i64,
    pub end_at_ms: i64,
    pub duration_minutes: u32,
    #[serde(default, skip_serializing_if = "is_false")]
    pub is_snooze: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub location: Option<String>,
}

/// Detected time overlap or tight-proximity warning against an existing active reminder.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ScheduleConflict {
    pub kind: ConflictKind,
    pub other_note_id: String,
    pub other_title: String,
    pub proposed_start_ms: i64,
    pub proposed_end_ms: i64,
    pub other_start_ms: i64,
    pub other_end_ms: i64,
    pub gap_minutes: i64,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CreateReminderRequest {
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default)]
    pub pinned: Option<bool>,
    #[serde(default)]
    pub tags: Option<Vec<String>>,
    #[serde(default)]
    pub location: Option<String>,
    #[serde(default)]
    pub duration_minutes: Option<u32>,
    #[serde(default)]
    pub metadata: Option<BTreeMap<String, String>>,
    #[serde(default)]
    pub schedule: Option<ReminderSchedule>,
    #[serde(default)]
    pub alert: Option<AlertConfig>,
    /// When set to an open non-shell tab ID, the new note auto-attaches and locks to that tab.
    #[serde(default)]
    pub source_tab_id: Option<String>,
    #[serde(default)]
    pub source_message_id: Option<String>,
    #[serde(default)]
    pub check_conflicts: Option<bool>,
    #[serde(default)]
    pub buffer_minutes: Option<u32>,
    #[serde(default)]
    pub strict_conflicts: Option<bool>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateReminderRequest {
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub body: Option<String>,
    #[serde(default)]
    pub status: Option<NoteStatus>,
    #[serde(default)]
    pub pinned: Option<bool>,
    #[serde(default)]
    pub tags: Option<Vec<String>>,
    #[serde(default)]
    pub location: PatchOption<String>,
    #[serde(default)]
    pub duration_minutes: PatchOption<u32>,
    #[serde(default)]
    pub metadata: Option<BTreeMap<String, String>>,
    #[serde(default)]
    pub schedule: PatchOption<ReminderSchedule>,
    #[serde(default)]
    pub alert: Option<AlertConfig>,
    /// Agent tab performing this mutation (enforces strict attached-only write locking).
    #[serde(default)]
    pub actor_tab_id: Option<String>,
    #[serde(default)]
    pub check_conflicts: Option<bool>,
    #[serde(default)]
    pub buffer_minutes: Option<u32>,
    #[serde(default)]
    pub strict_conflicts: Option<bool>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AckReminderRequest {
    pub action: ReminderAckAction,
    #[serde(default)]
    pub triggered_at_ms: Option<i64>,
    #[serde(default)]
    pub snooze_minutes: Option<u32>,
    #[serde(default)]
    pub snoozed_until_ms: Option<i64>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachReminderHtmlArtifactRequest {
    #[serde(default)]
    pub tab_id: Option<String>,
    #[serde(default)]
    pub artifact_id: Option<String>,
    #[serde(default)]
    pub html: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub actor_tab_id: Option<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CheckConflictsRequest {
    pub schedule: ReminderSchedule,
    #[serde(default)]
    pub duration_minutes: Option<u32>,
    #[serde(default)]
    pub buffer_minutes: Option<u32>,
    #[serde(default)]
    pub days: Option<u32>,
    #[serde(default)]
    pub from_ms: Option<i64>,
    #[serde(default)]
    pub ignore_note_id: Option<String>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AttachTabNotesRequest {
    #[serde(default)]
    pub note_ids: Vec<String>,
    /// Full note snapshots pushed from the phone for temporary checkout on the host.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub notes: Vec<ReminderNote>,
}

/// Phone confirmation that it has durably saved a detached/deleted note from the host,
/// allowing the host to remove its temporary working copy.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AckReminderHandoffRequest {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub updated_at: Option<i64>,
    #[serde(default, skip_serializing_if = "is_false")]
    pub deleted: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct RemindersResponse {
    pub reminders: Vec<ReminderNote>,
    /// True when no phone client was connected, so only temporary host checkouts are returned.
    #[serde(default, skip_serializing_if = "is_false")]
    pub phone_offline: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SingleReminderResponse {
    pub reminder: ReminderNote,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub conflicts: Vec<ScheduleConflict>,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DeleteReminderResponse {
    pub ok: bool,
    pub deleted_id: String,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReminderMediaResponse {
    pub reminder: ReminderNote,
    pub media: NoteMediaItem,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpcomingRemindersResponse {
    pub from_ms: i64,
    pub to_ms: i64,
    pub occurrences: Vec<ScheduledOccurrence>,
    /// True when no phone client was connected, so only temporary host checkouts are included.
    #[serde(default, skip_serializing_if = "is_false")]
    pub phone_offline: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CheckConflictsResponse {
    pub conflicts: Vec<ScheduleConflict>,
    /// True when no phone client was connected, so only temporary host checkouts were checked.
    #[serde(default, skip_serializing_if = "is_false")]
    pub phone_offline: bool,
}

#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TabNotesMutationResponse {
    pub tab: TabRecord,
    pub reminders: Vec<ReminderNote>,
}
