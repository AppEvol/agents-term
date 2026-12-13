//! Persistent Keep-style Notes, Reminders & Alarms subsystem.
//!
//! Includes timezone-aware multi-rule schedule expansion (`schedule`), human-readable schedule
//! summaries (`summary`), deterministic conflict detection (`conflicts`), note-owned media storage
//! (`media`), strict tab-locked atomic persistence (`store`), `<attached_notes>` prompt formatting
//! (`prompt`), and the `agentsterm-daemon reminder` CLI (`cli`).

pub mod cli;
pub mod conflicts;
pub mod media;
pub mod prompt;
pub mod schedule;
pub mod store;
pub mod summary;

#[allow(unused_imports)]
pub use conflicts::{
    detect_conflicts, upcoming_occurrences, DEFAULT_CONFLICT_BUFFER_MINUTES,
    DEFAULT_EVENT_DURATION_MINUTES,
};
#[allow(unused_imports)]
pub use media::{
    MediaError, MAX_MEDIA_PER_NOTE, MAX_NOTE_HTML_BYTES, MAX_NOTE_HTML_REQUEST_BODY,
    MAX_NOTE_IMAGE_BYTES,
};
#[allow(unused_imports)]
pub use prompt::prompt_with_attached_notes;
#[allow(unused_imports)]
pub use schedule::{
    expand_schedule_window, is_one_shot, next_trigger_after, validate_schedule,
    DEFAULT_CONFLICT_HORIZON_DAYS, MAX_CONFLICT_HORIZON_DAYS, MAX_EXPANDED_OCCURRENCES,
};
#[allow(unused_imports)]
pub use store::{ReminderStore, ReminderStoreError, MAX_NOTES};
#[allow(unused_imports)]
pub use summary::format_schedule_summary;
