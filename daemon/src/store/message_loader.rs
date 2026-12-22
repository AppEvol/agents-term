//! Loads one tab's messages from disk at startup.
//!
//! This is the path every start takes: it parses `messages.jsonl`, quarantines corrupt records and
//! closes messages left streaming by a restart. It also reads the v1 `messages.json` format, which
//! the first save then replaces.

use std::collections::HashMap;
use std::path::Path;
use std::{fs, io};

use crate::protocol::{ChatMessage, MessageStatus};
use crate::sys::config::{quarantine_corrupt_file, sync_dir};
use crate::sys::failpoint;
use crate::sys::log::{log_error, log_warn};

use super::tab_messages::{sanitize_persisted_assistant_message, LogStats};
use super::RESTART_INTERRUPTED_REASON;

pub(super) struct LoadedTabMessages {
    pub(super) messages: Vec<ChatMessage>,
    pub(super) log_stats: LogStats,
    pub(super) needs_compaction: bool,
    pub(super) migrating_from_v1: bool,
    pub(super) dirty_msg_ids: Vec<String>,
    pub(super) recovered_streaming: bool,
    pub(super) recovered_any: bool,
}

impl LoadedTabMessages {
    fn empty(file_exists: bool) -> Self {
        Self {
            messages: Vec::new(),
            log_stats: LogStats {
                file_exists,
                ..LogStats::default()
            },
            needs_compaction: false,
            migrating_from_v1: false,
            dirty_msg_ids: Vec::new(),
            recovered_streaming: false,
            recovered_any: false,
        }
    }
}

struct ParsedJsonl {
    messages: Vec<ChatMessage>,
    log_stats: LogStats,
    had_corrupt: bool,
}

/// Parses newline-delimited `ChatMessage` JSON records with upsert-by-`msg.id` semantics
/// (last occurrence wins while preserving first-seen order).
///
/// Tolerates torn trailing appends (truncated JSON, invalid UTF-8, or missing trailing `\n`)
/// as well as mid-file corrupt lines, signaling `had_corrupt` so the caller quarantines the
/// file and schedules compaction without losing valid messages.
fn parse_messages_jsonl(raw: &[u8], path: &Path) -> ParsedJsonl {
    if raw.is_empty() {
        return ParsedJsonl {
            messages: Vec::new(),
            log_stats: LogStats {
                file_exists: true,
                ..LogStats::default()
            },
            had_corrupt: false,
        };
    }

    let ends_with_newline = raw.ends_with(b"\n");
    let mut raw_lines: Vec<&[u8]> = raw.split(|&b| b == b'\n').collect();
    if ends_with_newline {
        // Trailing '\n' yields a trailing empty slice after the last line.
        raw_lines.pop();
    }

    let mut messages: Vec<ChatMessage> = Vec::new();
    let mut pos_by_id: HashMap<String, usize> = HashMap::new();
    let mut persisted_msg_bytes: HashMap<String, usize> = HashMap::new();
    let mut total_records = 0usize;
    let mut total_bytes = 0usize;
    let mut live_bytes = 0usize;
    let mut had_corrupt = false;

    let last_idx = raw_lines.len().saturating_sub(1);
    for (idx, &raw_line) in raw_lines.iter().enumerate() {
        let is_last = idx == last_idx;
        let line = raw_line.strip_suffix(b"\r").unwrap_or(raw_line);
        let is_blank = line.iter().all(|b| b.is_ascii_whitespace());

        if is_last && !ends_with_newline {
            if !is_blank {
                log_warn(&format!(
                    "Ignoring torn trailing line {} (missing newline) in {}",
                    idx + 1,
                    path.display()
                ));
                had_corrupt = true;
            }
            continue;
        }

        if is_blank {
            continue;
        }

        let line_str = match std::str::from_utf8(line) {
            Ok(s) => s.trim(),
            Err(_) => {
                log_warn(&format!(
                    "Ignoring non-UTF-8 line {} in {}",
                    idx + 1,
                    path.display()
                ));
                had_corrupt = true;
                continue;
            }
        };

        let msg = match serde_json::from_str::<ChatMessage>(line_str) {
            Ok(m) => m,
            Err(err) => {
                log_warn(&format!(
                    "Ignoring malformed message line {} in {} ({err})",
                    idx + 1,
                    path.display()
                ));
                had_corrupt = true;
                continue;
            }
        };

        let line_bytes = raw_line.len() + 1; // include '\n'
        total_records += 1;
        total_bytes += line_bytes;

        if let Some(&pos) = pos_by_id.get(&msg.id) {
            if let Some(old_len) = persisted_msg_bytes.insert(msg.id.clone(), line_bytes) {
                live_bytes = live_bytes.saturating_sub(old_len) + line_bytes;
            } else {
                live_bytes += line_bytes;
            }
            messages[pos] = msg;
        } else {
            let pos = messages.len();
            pos_by_id.insert(msg.id.clone(), pos);
            persisted_msg_bytes.insert(msg.id.clone(), line_bytes);
            live_bytes += line_bytes;
            messages.push(msg);
        }
    }

    ParsedJsonl {
        log_stats: LogStats {
            live_records: messages.len(),
            live_bytes,
            total_records,
            total_bytes,
            file_exists: true,
            persisted_msg_bytes,
        },
        messages,
        had_corrupt,
    }
}

fn apply_startup_message_recovery(
    msgs: &mut [ChatMessage],
    tab_id: &str,
    is_shell_tab: bool,
    now: i64,
) -> (Vec<String>, bool, bool) {
    let mut dirty_ids = Vec::new();
    let mut recovered_streaming = false;
    let mut recovered_any = false;
    for msg in msgs.iter_mut() {
        let mut msg_dirty = false;
        if msg.status == MessageStatus::Streaming {
            let has_err = msg
                .error
                .as_deref()
                .map(|s| !s.trim().is_empty())
                .unwrap_or(false);
            msg.status = MessageStatus::Interrupted;
            if !has_err {
                msg.error = Some(RESTART_INTERRUPTED_REASON.to_string());
            }
            msg.updated_at = now;
            log_warn(&format!(
                "Startup recovery: marked streaming message {} in tab {} as interrupted ({RESTART_INTERRUPTED_REASON})",
                msg.id, tab_id
            ));
            if !is_shell_tab {
                recovered_streaming = true;
            }
            msg_dirty = true;
            recovered_any = true;
        }
        if !is_shell_tab && sanitize_persisted_assistant_message(msg) {
            msg_dirty = true;
            recovered_any = true;
        }
        if msg_dirty {
            dirty_ids.push(msg.id.clone());
        }
    }
    (dirty_ids, recovered_streaming, recovered_any)
}

/// Loads a tab's chat history from `messages.jsonl` (v2) or migrates legacy `messages.json` (v1).
///
/// Crash-safety guarantees:
/// - Transient read I/O errors (`EIO` / `EACCES`) never wipe, quarantine, or overwrite disk files.
/// - Torn tail lines or corrupt records in `messages.jsonl` quarantine a `.corrupt.*` backup,
///   preserve all valid records, and schedule compaction.
/// - When both `messages.jsonl` and legacy `messages.json` exist (crash after atomic rename before
///   unlink), `messages.jsonl` wins and the stale `messages.json` is unlinked cleanly.
/// - When only legacy `messages.json` exists, it is parsed in memory and marked `migrating_from_v1`
///   so `messages.jsonl` is written atomically before `messages.json` is unlinked.
#[allow(clippy::too_many_lines)] // Crash-safe JSONL + legacy JSON migration loader.
pub(super) fn load_tab_messages(
    tab_dir: &Path,
    tab_id: &str,
    is_shell_tab: bool,
    now: i64,
) -> LoadedTabMessages {
    let jsonl_path = tab_dir.join("messages.jsonl");
    let legacy_path = tab_dir.join("messages.json");

    if jsonl_path.exists() {
        let raw = match failpoint::check_io("store.read_messages", &jsonl_path)
            .and_then(|()| fs::read(&jsonl_path))
        {
            Ok(bytes) => bytes,
            Err(err) => {
                log_error(&format!(
                    "Failed to read messages file {} ({err})",
                    jsonl_path.display()
                ));
                if err.kind() == io::ErrorKind::InvalidData {
                    let _ = quarantine_corrupt_file(&jsonl_path);
                }
                // Preserve on-disk file on transient EIO: mark file_exists=true and not dirty
                // so startup recovery does not overwrite it.
                return LoadedTabMessages::empty(true);
            }
        };

        let mut parsed = parse_messages_jsonl(&raw, &jsonl_path);
        let mut needs_compaction = false;
        let mut recovered_any = false;

        if parsed.had_corrupt {
            if let Some(backup) = quarantine_corrupt_file(&jsonl_path) {
                log_warn(&format!(
                    "Quarantined corrupt messages file {} to {}",
                    jsonl_path.display(),
                    backup.display()
                ));
            }
            needs_compaction = true;
            recovered_any = true;
        }

        // Crash after atomic rename of messages.jsonl before unlink of legacy messages.json:
        // messages.jsonl wins; clean up stale messages.json now that messages.jsonl loaded.
        if legacy_path.exists() {
            match fs::remove_file(&legacy_path) {
                Ok(()) => {
                    let _ = sync_dir(tab_dir);
                    log_warn(&format!(
                        "Startup recovery: removed stale legacy {} after v2 messages.jsonl",
                        legacy_path.display()
                    ));
                    recovered_any = true;
                }
                Err(err) if err.kind() == io::ErrorKind::NotFound => {}
                Err(err) => {
                    log_warn(&format!(
                        "Failed to remove stale legacy {} ({err})",
                        legacy_path.display()
                    ));
                }
            }
        }

        let (dirty_msg_ids, recovered_streaming, msg_recovered) =
            apply_startup_message_recovery(&mut parsed.messages, tab_id, is_shell_tab, now);
        recovered_any |= msg_recovered;

        return LoadedTabMessages {
            messages: parsed.messages,
            log_stats: parsed.log_stats,
            needs_compaction,
            migrating_from_v1: false,
            dirty_msg_ids,
            recovered_streaming,
            recovered_any,
        };
    }

    if legacy_path.exists() {
        let raw_msgs = match failpoint::check_io("store.read_messages", &legacy_path)
            .and_then(|()| fs::read_to_string(&legacy_path))
        {
            Ok(raw) => raw,
            Err(err) => {
                log_error(&format!(
                    "Failed to read legacy messages file {} ({err})",
                    legacy_path.display()
                ));
                if err.kind() == io::ErrorKind::InvalidData {
                    let _ = quarantine_corrupt_file(&legacy_path);
                }
                return LoadedTabMessages::empty(false);
            }
        };

        let Ok(mut msgs) = serde_json::from_str::<Vec<ChatMessage>>(&raw_msgs) else {
            if let Some(backup) = quarantine_corrupt_file(&legacy_path) {
                log_warn(&format!(
                    "Quarantined malformed legacy messages file {} to {}",
                    legacy_path.display(),
                    backup.display()
                ));
            } else {
                log_warn(&format!(
                    "Ignoring malformed legacy messages file at {}",
                    legacy_path.display()
                ));
            }
            return LoadedTabMessages::empty(false);
        };

        let (_, recovered_streaming, _) =
            apply_startup_message_recovery(&mut msgs, tab_id, is_shell_tab, now);

        return LoadedTabMessages {
            messages: msgs,
            log_stats: LogStats::default(),
            needs_compaction: true,
            migrating_from_v1: true,
            dirty_msg_ids: Vec::new(),
            recovered_streaming,
            recovered_any: true,
        };
    }

    LoadedTabMessages::empty(false)
}
