//! What a harness needs to run one turn: the request it builds CLI arguments from, the parser
//! that turns the CLI's output into chat updates, and the [`TurnSink`] it reports them to.

use serde_json::{Map, Value};
use std::collections::HashMap;
use std::io::{Read, Seek};
use std::path::PathBuf;
#[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
use std::sync::{Arc, Mutex};

pub(crate) use crate::protocol::SessionUsageBaseline;
#[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
use crate::protocol::ToolCallStatus;
use crate::protocol::{
    AgentSessionRef, ChatMessage, DeniedAction, PermissionMode, TabRecord, ToolCallItem, UsageStats,
};
use crate::runner::AgentRunner as Runner;
#[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
use crate::store::{apply_message_delta, apply_tool_call_upsert};
use crate::sys::util::{
    block_separator, is_finite_number, json_compact, json_pretty, json_scalar_string,
    summarize_tool_input,
};
#[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
use crate::sys::util::{now_ms, rand_hex, MutexExt, TaskSummaryStreamFilter, WorkDoneStreamFilter};

/// Tool output longer than this many characters is truncated in the chat.
pub(crate) const MAX_TOOL_OUTPUT: usize = 12_000;

/// Maximum byte length allowed for CLI model names and harness session IDs.
pub(crate) const MAX_CLI_IDENTIFIER_LEN: usize = 256;

fn is_valid_cli_identifier(value: &str, allow_brackets: bool) -> bool {
    if value.is_empty()
        || value.len() > MAX_CLI_IDENTIFIER_LEN
        || value.starts_with('-')
        || value == "."
        || value == ".."
    {
        return false;
    }
    value.bytes().all(|b| {
        b.is_ascii_alphanumeric()
            || matches!(b, b'.' | b'_' | b':' | b'/' | b'@' | b'+' | b'-')
            || (allow_brackets && matches!(b, b'[' | b']'))
    })
}

/// Validates a model identifier before storing it on a tab or passing it to a harness CLI.
///
/// Rejects empty values, leading `-` (CLI flag injection), whitespace, control characters,
/// non-ASCII/shell metacharacters, and excessively long strings while accepting real model IDs
/// across Claude (including `[1m]` suffixes), Codex, Antigravity, Bedrock, and Vertex.
pub(crate) fn validate_model_name(value: &str) -> Result<(), String> {
    if is_valid_cli_identifier(value, true) {
        Ok(())
    } else if value.starts_with('-') {
        Err("Invalid model name: cannot start with '-'".to_string())
    } else if value.len() > MAX_CLI_IDENTIFIER_LEN {
        Err(format!(
            "Invalid model name: exceeds maximum length of {MAX_CLI_IDENTIFIER_LEN} characters"
        ))
    } else {
        Err(
            "Invalid model name: must be non-empty ASCII alphanumeric with . _ : / @ + - [ ] only"
                .to_string(),
        )
    }
}

/// Parses an optional model name from user/API input: blank space-only strings clear the model
/// (`Ok(None)`), while control characters or invalid model names are rejected (`Err`).
pub(crate) fn parse_optional_model_name(raw: &str) -> Result<Option<String>, String> {
    if raw.bytes().any(|b| b.is_ascii_control()) {
        return Err("Invalid model name: control characters are not allowed".to_string());
    }
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return Ok(None);
    }
    validate_model_name(trimmed)?;
    Ok(Some(trimmed.to_string()))
}

/// Validates a harness session / thread / conversation ID before persisting or passing to a CLI.
pub(crate) fn validate_session_id(value: &str) -> Result<(), String> {
    if is_valid_cli_identifier(value, false) {
        Ok(())
    } else if value.starts_with('-') {
        Err("Invalid session ID: cannot start with '-'".to_string())
    } else if value.len() > MAX_CLI_IDENTIFIER_LEN {
        Err(format!(
            "Invalid session ID: exceeds maximum length of {MAX_CLI_IDENTIFIER_LEN} characters"
        ))
    } else {
        Err(
            "Invalid session ID: must be non-empty ASCII alphanumeric with . _ : / @ + - only"
                .to_string(),
        )
    }
}

/// Pure model-generation measurement for throughput tracking: output tokens generated and
/// active LLM generation duration in milliseconds (excluding tool execution and waits).
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct GenerationSample {
    pub output_tokens: u64,
    pub duration_ms: u64,
}

/// Everything a harness needs to build the CLI arguments for one turn.
#[derive(Clone)]
pub(crate) struct TurnRequest {
    /// The tab as stored (model, sessionRef, ...).
    pub tab: TabRecord,
    /// Model to run when the tab has none (see [`crate::harnesses::ModelList::fallback_model`]).
    pub fallback_model: Option<String>,
    /// The prompt to send, with attachments and any summary request already added.
    pub prompt: String,
    pub cwd: String,
    pub permission_mode: PermissionMode,
    /// The tab's system prompt, including the daemon's standing instructions.
    pub system_prompt: String,
    /// True once after the tab's system prompt changed, for harnesses that only send it on new sessions.
    pub system_prompt_dirty: bool,
    /// Directory holding the tab's attached images, if any.
    pub attachments_dir: Option<String>,
    /// Last recorded cumulative usage baseline for this tab's session, if any.
    pub prior_session_usage: Option<SessionUsageBaseline>,
}

/// A turn ready to spawn: CLI arguments (without the binary), the status shown while it runs,
/// and the parser for its output.
pub(crate) struct PreparedTurn {
    pub args: Vec<String>,
    pub status: &'static str,
    pub parser: Box<dyn TurnParser>,
}

/// What a finished turn hands back to the runner.
pub(crate) struct TurnOutcome {
    pub session_ref: Option<AgentSessionRef>,
    pub usage: Option<UsageStats>,
    pub denied: Vec<DeniedAction>,
    /// Pure LLM generation measurement for throughput tracking.
    pub throughput: Option<GenerationSample>,
    /// Updated cumulative session usage baseline for harnesses that report cumulative totals.
    pub session_usage: Option<SessionUsageBaseline>,
}

/// File tail request returned by a [`TurnParser`] when stdout goes idle and the harness
/// needs to inspect an auxiliary log (for example `agy`'s `transcript_full.jsonl` when
/// `stream-json` head-of-line blocks behind a running background tool call).
#[derive(Clone, Debug, PartialEq, Eq)]
pub(crate) struct IdleFilePollTarget {
    pub path: PathBuf,
    pub byte_offset: u64,
    /// Optional substring pre-filter so large irrelevant lines (e.g. bulky tool outputs)
    /// are skipped while scanning without retaining them in memory.
    pub contains_filter: Option<&'static str>,
}

/// Newly appended complete lines read from an [`IdleFilePollTarget`].
#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub(crate) struct IdleFilePollResult {
    pub lines: Vec<String>,
    pub next_offset: u64,
    pub reset: bool,
}

const MAX_IDLE_POLL_SCAN_BYTES: usize = 16 * 1024 * 1024;
const MAX_IDLE_POLL_LINE_BYTES: usize = 2 * 1024 * 1024;
const MAX_IDLE_POLL_RETAIN_BYTES: usize = 1024 * 1024;

/// Reads newly appended complete `\n`-terminated lines from `target.path` starting at
/// `target.byte_offset`, advancing `next_offset` only past complete lines. Resets to byte 0
/// if the file shrank since the last poll. Returns `None` when the file is missing,
/// unreadable, or has no newly completed bytes.
pub(crate) fn read_idle_file_poll_chunk(target: &IdleFilePollTarget) -> Option<IdleFilePollResult> {
    let mut file = std::fs::File::open(&target.path).ok()?;
    let file_len = file.metadata().ok()?.len();
    let (mut next_offset, reset) = if file_len < target.byte_offset {
        (0u64, true)
    } else {
        (target.byte_offset, false)
    };
    if file_len == next_offset {
        return reset.then_some(IdleFilePollResult {
            lines: Vec::new(),
            next_offset: 0,
            reset: true,
        });
    }
    file.seek(std::io::SeekFrom::Start(next_offset)).ok()?;

    let mut lines = Vec::new();
    let mut retained_bytes = 0usize;
    let mut scanned_bytes = 0usize;
    let mut current_line = Vec::new();
    let mut current_line_len = 0usize;
    let mut oversized = false;
    let mut buf = [0u8; 65_536];

    while scanned_bytes < MAX_IDLE_POLL_SCAN_BYTES && retained_bytes < MAX_IDLE_POLL_RETAIN_BYTES {
        let remaining = MAX_IDLE_POLL_SCAN_BYTES - scanned_bytes;
        let to_read = buf.len().min(remaining);
        let n = match file.read(&mut buf[..to_read]) {
            Ok(0) => break,
            Ok(n) => n,
            Err(_) => break,
        };
        scanned_bytes += n;
        let mut slice = &buf[..n];
        while !slice.is_empty() {
            if let Some(nl_pos) = slice.iter().position(|&b| b == b'\n') {
                let seg = &slice[..nl_pos];
                current_line_len += seg.len() + 1;
                if !oversized && current_line.len() + seg.len() <= MAX_IDLE_POLL_LINE_BYTES {
                    current_line.extend_from_slice(seg);
                    if current_line.last() == Some(&b'\r') {
                        current_line.pop();
                    }
                    if !current_line.is_empty() {
                        let s = String::from_utf8_lossy(&current_line);
                        let keep = target
                            .contains_filter
                            .is_none_or(|needle| s.contains(needle));
                        if keep {
                            retained_bytes += s.len();
                            lines.push(s.into_owned());
                        }
                    }
                }
                next_offset += current_line_len as u64;
                current_line.clear();
                current_line_len = 0;
                oversized = false;
                slice = &slice[nl_pos + 1..];
                if retained_bytes >= MAX_IDLE_POLL_RETAIN_BYTES {
                    break;
                }
            } else {
                current_line_len += slice.len();
                if !oversized {
                    if current_line.len() + slice.len() <= MAX_IDLE_POLL_LINE_BYTES {
                        current_line.extend_from_slice(slice);
                    } else {
                        current_line.clear();
                        oversized = true;
                    }
                }
                break;
            }
        }
    }

    if !reset && lines.is_empty() && next_offset == target.byte_offset {
        return None;
    }
    Some(IdleFilePollResult {
        lines,
        next_offset,
        reset,
    })
}

/// Parses a harness CLI's output, one line at a time.
pub(crate) trait TurnParser: Send {
    fn handle_line(&mut self, line: &str, sink: &TurnSink);
    /// Returns an auxiliary file to tail when stdout has gone idle. Default: none.
    fn idle_file_poll_target(&self) -> Option<IdleFilePollTarget> {
        None
    }
    /// Handles newly appended lines read from [`Self::idle_file_poll_target`].
    fn handle_idle_file_poll(&mut self, _result: IdleFilePollResult, _sink: &TurnSink) {}
    fn finish(self: Box<Self>) -> TurnOutcome;
}

enum TurnSinkBackend {
    Live {
        runner: Runner,
        tab_id: String,
        msg_id: String,
    },
    #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
    InMemory {
        message: Arc<Mutex<ChatMessage>>,
        summary_filter: Mutex<TaskSummaryStreamFilter>,
        done_filter: Mutex<WorkDoneStreamFilter>,
    },
}

/// The chat message and tab a turn reports to.
pub(crate) struct TurnSink {
    backend: TurnSinkBackend,
}

impl TurnSink {
    pub(crate) fn new(runner: Runner, tab_id: String, msg_id: String) -> Self {
        Self {
            backend: TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            },
        }
    }

    /// Lightweight, zero-disk-I/O sink for in-memory fuzzing and parser benchmarks.
    /// Still runs `TaskSummaryStreamFilter`, `WorkDoneStreamFilter`, `apply_message_delta`,
    /// and tool-call upserts so the full streaming pipeline is exercised.
    #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
    pub(crate) fn in_memory(message: Arc<Mutex<ChatMessage>>) -> Self {
        Self {
            backend: TurnSinkBackend::InMemory {
                message,
                summary_filter: Mutex::new(TaskSummaryStreamFilter::new()),
                done_filter: Mutex::new(WorkDoneStreamFilter::new()),
            },
        }
    }

    fn inspect_message<R>(&self, default: R, f: impl FnOnce(&ChatMessage) -> R) -> R {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => runner
                .store()
                .inspect_message(tab_id, msg_id, f)
                .unwrap_or(default),
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { message, .. } => f(&message.lock_recovered()),
        }
    }

    fn mutate_metadata(&self, f: impl FnOnce(&mut ChatMessage) -> bool) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                runner.store().mutate_message_metadata(tab_id, msg_id, f);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { message, .. } => {
                let mut m = message.lock_recovered();
                let _ = f(&mut m);
            }
        }
    }

    /// Computes the block separator for `message.text` without cloning the accumulated text.
    pub(crate) fn text_block_separator(&self) -> &'static str {
        self.inspect_message("", |msg| block_separator(Some(msg.text.as_str())))
    }

    /// Computes the block separator for `message.thinking` without cloning the accumulated text.
    pub(crate) fn thinking_block_separator(&self) -> &'static str {
        self.inspect_message("", |msg| block_separator(msg.thinking.as_deref()))
    }

    /// Returns `true` when the accumulated assistant text is empty or whitespace-only.
    pub(crate) fn is_text_empty(&self) -> bool {
        self.inspect_message(true, |msg| msg.text.trim().is_empty())
    }

    /// Returns `true` when any assistant text has been accumulated.
    pub(crate) fn has_text(&self) -> bool {
        self.inspect_message(false, |msg| !msg.text.is_empty())
    }

    /// Returns `true` when any thinking text has been accumulated.
    pub(crate) fn has_thinking(&self) -> bool {
        self.inspect_message(false, |msg| {
            msg.thinking.as_deref().is_some_and(|s| !s.is_empty())
        })
    }

    /// Returns the block separator for appending `needle` to `message.thinking` if `needle` is not
    /// already contained in the accumulated thinking text, or `None` if already present.
    pub(crate) fn thinking_separator_if_missing(&self, needle: &str) -> Option<&'static str> {
        self.inspect_message(Some(""), |msg| {
            let existing = msg.thinking.as_deref();
            if existing.is_some_and(|e| e.contains(needle)) {
                None
            } else {
                Some(block_separator(existing))
            }
        })
    }

    /// Records the discovered model on the assistant message if no model is set yet.
    pub(crate) fn set_model_if_unset(&self, model: &str) {
        self.mutate_metadata(|msg| {
            if msg.model.is_none() {
                msg.model = Some(model.to_string());
                true
            } else {
                false
            }
        });
    }

    /// Records an error reported by the CLI on the assistant message.
    pub(crate) fn set_error(&self, err: String) {
        self.mutate_metadata(|msg| {
            msg.error = Some(err);
            true
        });
    }

    /// Records an error on the assistant message only when no error is already set.
    pub(crate) fn set_error_if_unset(&self, err: impl FnOnce() -> String) {
        self.mutate_metadata(|msg| {
            if msg.error.is_none() {
                msg.error = Some(err());
                true
            } else {
                false
            }
        });
    }

    #[cfg(test)]
    pub(crate) fn snapshot_message(&self) -> ChatMessage {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => runner
                .store()
                .get_message(tab_id, msg_id)
                .expect("test message should exist in store"),
            TurnSinkBackend::InMemory { message, .. } => message.lock_recovered().clone(),
        }
    }

    pub(crate) fn emit_delta(
        &self,
        text: Option<String>,
        thinking: Option<String>,
        bypass_filters: bool,
    ) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                runner.emit_delta(tab_id, msg_id, text, thinking, bypass_filters);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory {
                message,
                summary_filter,
                done_filter,
            } => {
                let mut final_text = text;
                if !bypass_filters {
                    if let Some(raw_td) = final_text.as_deref() {
                        if !raw_td.is_empty() {
                            let (vis, _summary) = summary_filter.lock_recovered().feed(raw_td);
                            final_text = (!vis.is_empty()).then_some(vis);
                        }
                    }
                    if let Some(after_summary) = final_text.as_deref() {
                        if !after_summary.is_empty() {
                            let vis = done_filter.lock_recovered().feed(after_summary);
                            final_text = (!vis.is_empty()).then_some(vis);
                        }
                    }
                }
                let has_text = final_text.as_deref().is_some_and(|s| !s.is_empty());
                let has_think = thinking.as_deref().is_some_and(|s| !s.is_empty());
                if !has_text && !has_think {
                    return;
                }
                let mut m = message.lock_recovered();
                apply_message_delta(&mut m, final_text.as_deref(), thinking.as_deref(), now_ms());
            }
        }
    }

    pub(crate) fn upsert_tool_call(&self, tool_call: ToolCallItem) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                runner.upsert_tool_call(tab_id, msg_id, tool_call);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { message, .. } => {
                let mut m = message.lock_recovered();
                apply_tool_call_upsert(&mut m, tool_call, now_ms());
            }
        }
    }

    pub(crate) fn tool_use_started(
        &self,
        tool_starts: &mut HashMap<String, i64>,
        raw_id: Option<&Value>,
        raw_name: Option<&Value>,
        input: Option<&Value>,
    ) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                runner.tool_use_started(tab_id, msg_id, tool_starts, raw_id, raw_name, input);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { .. } => {
                let tool_id = raw_id
                    .filter(|v| !v.is_null())
                    .map(json_scalar_string)
                    .unwrap_or_else(|| format!("tool_{}", rand_hex(4)));
                let name = raw_name
                    .filter(|v| !v.is_null())
                    .map(json_scalar_string)
                    .unwrap_or_else(|| "Tool".to_string());
                tool_starts.insert(tool_id.clone(), now_ms());
                let summary = summarize_tool_input(input);
                self.upsert_tool_call(ToolCallItem {
                    id: tool_id,
                    name,
                    input_summary: summary,
                    input_json: input.filter(|v| !v.is_null()).map(json_pretty),
                    output: None,
                    status: ToolCallStatus::Running,
                    duration_ms: None,
                    has_details: false,
                });
            }
        }
    }

    pub(crate) fn find_tool(&self, tool_id: &str) -> Option<ToolCallItem> {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => runner.find_tool(tab_id, msg_id, tool_id),
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { message, .. } => {
                let m = message.lock_recovered();
                m.tool_calls.iter().find(|t| t.id == tool_id).cloned()
            }
        }
    }

    /// Records the harness's session ID on the tab so the next turn resumes it.
    pub(crate) fn persist_session_ref(
        &self,
        current: &mut Option<AgentSessionRef>,
        kind: &str,
        value: &str,
    ) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                if !runner.is_message_current_for_tab(tab_id, msg_id) {
                    return;
                }
                runner.persist_session_ref(tab_id, current, kind, value);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { .. } => {
                if validate_session_id(value).is_err() {
                    return;
                }
                let already_same = current
                    .as_ref()
                    .is_some_and(|s| s.kind == kind && s.value == value);
                if !already_same {
                    *current = Some(AgentSessionRef {
                        kind: kind.to_string(),
                        value: value.to_string(),
                    });
                }
            }
        }
    }

    pub(crate) fn set_status_detail(&self, detail: &str) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                if !runner.is_message_current_for_tab(tab_id, msg_id) {
                    return;
                }
                runner.set_status_detail(tab_id, detail);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { .. } => {}
        }
    }

    pub(crate) fn running_status(&self, name: &str, summary: &str) {
        match &self.backend {
            TurnSinkBackend::Live {
                runner,
                tab_id,
                msg_id,
            } => {
                if !runner.is_message_current_for_tab(tab_id, msg_id) {
                    return;
                }
                runner.running_status(tab_id, name, summary);
            }
            #[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
            TurnSinkBackend::InMemory { .. } => {}
        }
    }
}

pub(crate) fn prepend_separator(sep: &str, chunk: &str) -> String {
    if sep.is_empty() {
        chunk.to_string()
    } else {
        let mut out = String::with_capacity(sep.len() + chunk.len());
        out.push_str(sep);
        out.push_str(chunk);
        out
    }
}

pub(crate) fn toml_basic_string(value: &str) -> String {
    let encoded = serde_json::to_string(value).unwrap_or_else(|_| "\"\"".to_string());
    // TOML 1.0 forbids unescaped U+007F (DEL) inside basic strings, whereas JSON allows it.
    if encoded.contains('\x7f') {
        encoded.replace('\x7f', "\\u007f")
    } else {
        encoded
    }
}

pub(crate) fn value_as_u64(v: Option<&Value>) -> Option<u64> {
    let val = v?;
    if let Some(u) = val.as_u64() {
        return Some(u);
    }
    if let Some(i) = val.as_i64() {
        return u64::try_from(i).ok();
    }
    is_finite_number(val).and_then(|f| {
        if f >= 0.0 {
            Some(f.round() as u64)
        } else {
            None
        }
    })
}

/// Checks whether a loosely-typed flag/error field from an external CLI stream indicates true/present.
pub(crate) fn json_flag_present(v: Option<&Value>) -> bool {
    match v {
        None | Some(Value::Null) => false,
        Some(Value::Bool(b)) => *b,
        Some(Value::Number(n)) => n.as_f64().is_some_and(|f| f != 0.0 && f.is_finite()),
        Some(Value::String(s)) => !s.is_empty(),
        Some(Value::Array(_) | Value::Object(_)) => true,
    }
}

pub(crate) const COST_NANOS_PER_USD: f64 = 1_000_000_000.0;

pub(crate) fn usd_to_nanos(usd: f64) -> Option<u64> {
    if !usd.is_finite() || usd < 0.0 {
        return None;
    }
    let scaled = (usd * COST_NANOS_PER_USD).round();
    if !scaled.is_finite() || scaled < 0.0 || scaled >= u64::MAX as f64 {
        return None;
    }
    Some(scaled as u64)
}

pub(crate) fn nanos_to_usd(nanos: u64) -> f64 {
    nanos as f64 / COST_NANOS_PER_USD
}

pub(crate) fn cumulative_delta(raw: Option<u64>, prev: Option<u64>) -> Option<u64> {
    let r = raw?;
    Some(match prev {
        Some(p) if r >= p => r - p,
        _ => r,
    })
}

pub(crate) fn session_ref_value(session_ref: Option<&AgentSessionRef>) -> Option<String> {
    session_ref
        .map(|s| s.value.as_str())
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

/// Total duration covered by `[start, end]` intervals clamped to `[window_start, window_end]`,
/// merging overlapping intervals so parallel tool calls are never subtracted twice.
pub(crate) fn union_interval_ms(
    intervals: &[(i64, i64)],
    window_start: i64,
    window_end: i64,
) -> u64 {
    if window_end <= window_start {
        return 0;
    }
    let mut clamped: Vec<(i64, i64)> = intervals
        .iter()
        .filter_map(|&(s, e)| {
            let cs = s.max(window_start);
            let ce = e.min(window_end);
            (ce > cs).then_some((cs, ce))
        })
        .collect();
    if clamped.is_empty() {
        return 0;
    }
    clamped.sort_unstable_by_key(|&(s, e)| (s, e));
    let mut total: u64 = 0;
    let (mut cur_s, mut cur_e) = clamped[0];
    for (s, e) in clamped.into_iter().skip(1) {
        if s <= cur_e {
            cur_e = cur_e.max(e);
        } else {
            total = total.saturating_add(cur_e.abs_diff(cur_s));
            cur_s = s;
            cur_e = e;
        }
    }
    total.saturating_add(cur_e.abs_diff(cur_s))
}

pub(crate) fn tool_output_text(raw: Option<&Value>) -> Option<String> {
    let val = raw?;
    if val.is_null() {
        return None;
    }
    if let Some(s) = val.as_str() {
        return Some(s.to_string());
    }
    if let Some(arr) = val.as_array() {
        let parts: Vec<String> = arr
            .iter()
            .map(|x| {
                if let Some(t) = x.as_object().and_then(|o| o.get("text")) {
                    json_scalar_string(t)
                } else {
                    json_compact(x)
                }
            })
            .collect();
        return Some(parts.join("\n"));
    }
    Some(json_pretty(val))
}

pub(crate) fn denied_from(
    rec: &Map<String, Value>,
    default_action: &str,
    default_name: &str,
    use_alt_keys: bool,
) -> DeniedAction {
    let action = if use_alt_keys {
        rec.get("tool_name")
            .or_else(|| rec.get("action"))
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| default_action.to_string())
    } else {
        rec.get("tool_name")
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| default_action.to_string())
    };
    let display_name = if use_alt_keys {
        rec.get("tool_name")
            .or_else(|| rec.get("displayName"))
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| default_name.to_string())
    } else {
        rec.get("tool_name")
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| default_name.to_string())
    };
    let detail = rec
        .get("tool_input")
        .filter(|v| json_flag_present(Some(v)))
        .map(|v| summarize_tool_input(Some(v)));
    DeniedAction {
        action,
        display_name,
        detail,
    }
}

pub(crate) fn truncate_chars(s: &str, max: usize) -> String {
    if s.chars().count() <= max {
        s.to_string()
    } else {
        s.chars().take(max).collect()
    }
}

/// Returns true when a tool-call error message explicitly indicates the user stopped or cancelled
/// the tool call (rather than a real tool execution failure).
pub(crate) fn is_user_stopped_tool_output(output: Option<&str>) -> bool {
    let Some(raw) = output else {
        return false;
    };
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return false;
    }
    let lower = trimmed.to_ascii_lowercase();
    if matches!(
        lower.as_str(),
        "interrupted" | "cancelled" | "canceled" | "stopped" | "aborted"
    ) {
        return true;
    }
    const PATTERNS: &[&str] = &[
        "request interrupted by user",
        "user doesn't want to proceed",
        "doesn't want to proceed with this tool use",
        "interrupted by user",
        "cancelled by user",
        "canceled by user",
        "stopped by user",
        "aborted by user",
        "tool use cancelled",
        "tool use canceled",
        "tool execution cancelled",
        "tool execution canceled",
        "tool execution was cancelled",
        "tool execution was canceled",
        "tool call cancelled",
        "tool call canceled",
        "tool call stopped",
        "tool call interrupted",
    ];
    PATTERNS.iter().any(|pattern| lower.contains(pattern))
}

#[cfg(test)]
pub(crate) fn test_tab(model: Option<&str>, session_ref: Option<(&str, &str)>) -> TabRecord {
    use crate::protocol::{AgentKind, TabStatus};

    TabRecord {
        id: "tab_test".to_string(),
        title: "Test".to_string(),
        agent: AgentKind::from("test"),
        cwd: "/work".to_string(),
        permission_mode: PermissionMode::FullAccess,
        model: model.map(str::to_string),
        system_prompt: None,
        shell_mode: None,
        status: TabStatus::Idle,
        status_detail: None,
        session_ref: session_ref.map(|(k, v)| AgentSessionRef {
            kind: k.to_string(),
            value: v.to_string(),
        }),
        unread: false,
        pinned: false,
        interrupted_by_restart: false,
        last_message_preview: None,
        task_summary: None,
        queued_messages: Vec::new(),
        created_at: 1,
        updated_at: 1,
        closed_at: None,
        session_usage: None,
        message_count: 0,
        last_message_id: None,
        seq: 0,
        attached_note_ids: Vec::new(),
    }
}

/// A turn request for argument tests: tab `tab_test`, cwd `/work`, system prompt `SYS`.
#[cfg(test)]
pub(crate) fn test_request(
    tab: TabRecord,
    permission_mode: PermissionMode,
    dirty: bool,
) -> TurnRequest {
    TurnRequest {
        tab,
        fallback_model: None,
        prompt: "hello".to_string(),
        cwd: "/work".to_string(),
        permission_mode,
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: dirty,
        attachments_dir: None,
        prior_session_usage: None,
    }
}

#[cfg(test)]
pub(crate) struct TestTurnEnv {
    pub sink: TurnSink,
    // Dropped last so `sink` -> `Runner` -> `StateStore` stops its writer thread
    // before the scratch directory is removed.
    _cleanup: crate::sys::util::TempDirGuard,
}

#[cfg(test)]
impl TestTurnEnv {
    pub(crate) fn new(agent: &str) -> Self {
        use crate::protocol::{MessageRole, MessageStatus};
        use crate::store::StateStore;

        let cleanup = crate::sys::util::TempDirGuard::uncreated("agentsterm-turn-test");
        let store = StateStore::open_in(cleanup.0.clone());
        let tab = store
            .create_tab(agent, None, None, None, None, None, None)
            .unwrap();
        let tab_id = tab.id;
        let msg = ChatMessage {
            id: "msg_test".to_string(),
            tab_id: tab_id.clone(),
            role: MessageRole::Assistant,
            text: String::new(),
            thinking: Some(String::new()),
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: None,
            status: MessageStatus::Streaming,
            error: None,
            usage: None,
            created_at: 1,
            updated_at: 1,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: None,
            sign_in_command: None,
            client_mutation_id: None,
            merged_client_mutation_ids: Vec::new(),
            pinned: false,
            pinned_at: None,
            reply_to: None,
        };
        let msg_id = msg.id.clone();
        store.add_message(&tab_id, msg);
        let runner = Runner::new(store, Arc::new(|_| {}));
        let sink = TurnSink::new(runner, tab_id, msg_id);
        Self {
            sink,
            _cleanup: cleanup,
        }
    }
}

#[cfg(test)]
#[path = "turn_pbt_tests.rs"]
mod turn_pbt_tests;

#[cfg(test)]
#[path = "security_pbt_tests.rs"]
mod security_pbt_tests;

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn union_interval_merges_overlapping_parallel_tools_and_clamps_to_window() {
        let intervals = vec![(50, 200), (150, 350), (500, 600), (900, 1200)];
        // Clamped to [100, 1000]: [100, 350] (250) + [500, 600] (100) + [900, 1000] (100) = 450
        assert_eq!(union_interval_ms(&intervals, 100, 1000), 450);
        assert_eq!(union_interval_ms(&[], 100, 1000), 0);
        assert_eq!(union_interval_ms(&[(200, 100)], 100, 1000), 0);
        assert_eq!(union_interval_ms(&intervals, 1000, 1000), 0);
    }

    #[test]
    fn union_interval_handles_extreme_signed_bounds_without_overflow() {
        assert_eq!(
            union_interval_ms(&[(i64::MIN, i64::MAX)], i64::MIN, i64::MAX),
            u64::MAX
        );
        assert_eq!(
            union_interval_ms(&[(i64::MIN, 0), (10, i64::MAX)], i64::MIN, i64::MAX),
            u64::MAX - 10
        );
    }

    #[test]
    fn cumulative_delta_handles_growth_and_resets() {
        assert_eq!(cumulative_delta(Some(100), None), Some(100));
        assert_eq!(cumulative_delta(Some(150), Some(100)), Some(50));
        assert_eq!(cumulative_delta(Some(100), Some(100)), Some(0));
        assert_eq!(cumulative_delta(Some(40), Some(100)), Some(40));
        assert_eq!(cumulative_delta(None, Some(100)), None);
    }

    #[test]
    fn validate_model_name_accepts_real_models_and_rejects_injection() {
        for valid in [
            "opus",
            "sonnet",
            "claude-opus-5-5",
            "claude-haiku-4-5-20251001",
            "claude-sonnet-4-6[1m]",
            "gpt-5.6-terra",
            "gpt-5.3-codex",
            "codex-auto-review",
            "gemini-4-neon-xhigh",
            "gemini-3.5-flash-lite",
            "us.anthropic.claude-sonnet-4-6-v1:0",
            "claude-3-7-sonnet@20250219",
            "openrouter/anthropic/claude-3.5-sonnet",
            "model_v2+exp",
        ] {
            assert!(
                validate_model_name(valid).is_ok(),
                "expected valid model name: {valid:?}"
            );
        }

        let too_long = "a".repeat(MAX_CLI_IDENTIFIER_LEN + 1);
        for invalid in [
            "",
            "-",
            "-m",
            "--dangerously-skip-permissions",
            "opus --dangerously-skip-permissions",
            "opus\n--bad",
            "opus\r",
            "opus\0",
            "opus\t1",
            "opus;id",
            ".",
            "..",
            too_long.as_str(),
        ] {
            assert!(
                validate_model_name(invalid).is_err(),
                "expected invalid model name: {invalid:?}"
            );
        }
    }

    #[test]
    fn parse_optional_model_name_handles_blank_and_control_chars() {
        assert_eq!(parse_optional_model_name(""), Ok(None));
        assert_eq!(parse_optional_model_name("   "), Ok(None));
        assert_eq!(
            parse_optional_model_name("  claude-opus-5-5  "),
            Ok(Some("claude-opus-5-5".to_string()))
        );
        assert!(parse_optional_model_name("\n").is_err());
        assert!(parse_optional_model_name("opus\n").is_err());
        assert!(parse_optional_model_name("opus\0").is_err());
        assert!(parse_optional_model_name(" --bad ").is_err());
    }

    #[test]
    fn validate_session_id_accepts_uuids_and_rejects_injection() {
        for valid in [
            "57cbe781-50fa-43e6-980c-38d4abce8f56",
            "01a23c36-401d-7ec2-a8e3-adf1f7247c56",
            "sess-1",
            "thread_42",
            "conv.1:a/b@c+d",
        ] {
            assert!(
                validate_session_id(valid).is_ok(),
                "expected valid session ID: {valid:?}"
            );
        }

        let too_long = "s".repeat(MAX_CLI_IDENTIFIER_LEN + 1);
        for invalid in [
            "",
            "-",
            "--last",
            "--dangerously-bypass-approvals-and-sandbox",
            "sess 1",
            "sess\n1",
            "sess\0",
            "sess[1]",
            ".",
            "..",
            too_long.as_str(),
        ] {
            assert!(
                validate_session_id(invalid).is_err(),
                "expected invalid session ID: {invalid:?}"
            );
        }
    }

    #[test]
    fn usd_nanos_round_trips_and_rejects_invalid_values() {
        assert_eq!(usd_to_nanos(0.0), Some(0));
        assert_eq!(usd_to_nanos(0.01), Some(10_000_000));
        assert_eq!(usd_to_nanos(0.03), Some(30_000_000));
        assert_eq!(nanos_to_usd(30_000_000 - 10_000_000), 0.02);
        assert_eq!(usd_to_nanos(19.9784), Some(19_978_400_000));
        assert_eq!(usd_to_nanos(-0.01), None);
        assert_eq!(usd_to_nanos(f64::NAN), None);
        assert_eq!(usd_to_nanos(f64::INFINITY), None);
        assert_eq!(usd_to_nanos(1e20), None);
    }
}
