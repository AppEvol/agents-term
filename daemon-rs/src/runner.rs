use regex::Regex;
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::future::Future;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncReadExt};
use tokio::process::Command;

use crate::attachments::{attachments_label, prompt_with_attachments, remove_attachment_files};
use crate::config::{
    agents_debugging_tips_path, enriched_path, home_dir, resolve_binary, tab_attachments_dir,
    WORK_DONE_SYSTEM_INSTRUCTION,
};
use crate::harnesses::turn::{
    validate_model_name, validate_session_id, GenerationSample, SessionUsageBaseline, TurnOutcome,
    TurnParser, TurnRequest, TurnSink,
};
use crate::harnesses::{self, Harness, OutputStream};
use crate::log::{log_error, log_info, log_warn};
use crate::protocol::{
    AgentSessionRef, ChatMessage, DeniedAction, MessageAttachment, MessageSegment,
    MessageSkillInput, QueuedMessage, SendMessageResponse, TabPatch, TabRecord, ToolCallItem,
    UsageStats, WsServerEvent,
};
use crate::shell::{signal_process_group, PersistentShell, StdinState};
use crate::skills::{merge_queued_skills, prompt_with_skills, skill_summaries};
use crate::store::{
    apply_message_delta, validate_working_dir, EnqueueMessageError, StateStore,
    RESTART_INTERRUPTED_REASON,
};
use crate::trace;
use crate::util::{
    is_task_finished_response, json_pretty, json_scalar_string, lock_or_recover, now_ms,
    pad_first_prompt_for_task_summary, rand_hex, summarize_task_prompt, summarize_tool_input,
    truncate, MutexExt, TaskSummaryStreamFilter, WorkDoneStreamFilter,
};

pub type BroadcastFn = Arc<dyn Fn(WsServerEvent) + Send + Sync>;

/// Maximum stdout/stderr bytes kept in a single command-mode shell chat message.
pub(crate) const MAX_SHELL_OUTPUT_BYTES: usize = 512 * 1024;
/// Maximum trailing stderr bytes retained for error summaries on turn exit.
pub(crate) const MAX_STDERR_SUMMARY_BYTES: usize = 64 * 1024;
/// Maximum bytes buffered for a single unterminated JSONL stdout line from a harness CLI.
pub(crate) const MAX_HARNESS_STDOUT_LINE_BYTES: usize = 8 * 1024 * 1024;
/// Maximum bytes buffered for a single unterminated stderr line from a harness CLI.
pub(crate) const MAX_HARNESS_STDERR_LINE_BYTES: usize = 64 * 1024;

/// Appends `chunk` to `buf` while retaining at most the trailing `max_bytes` (aligned to UTF-8).
pub(crate) fn push_capped_tail(buf: &mut String, chunk: &str, max_bytes: usize) {
    if chunk.is_empty() || max_bytes == 0 {
        return;
    }
    if chunk.len() >= max_bytes {
        buf.clear();
        let mut start = chunk.len() - max_bytes;
        while start < chunk.len() && !chunk.is_char_boundary(start) {
            start += 1;
        }
        buf.push_str(&chunk[start..]);
        return;
    }
    buf.push_str(chunk);
    if buf.len() > max_bytes {
        let mut drop_len = buf.len() - max_bytes;
        while drop_len < buf.len() && !buf.is_char_boundary(drop_len) {
            drop_len += 1;
        }
        buf.drain(..drop_len);
    }
}

/// Splits a stream of UTF-8 chunks into `\n`-delimited lines while enforcing a hard per-line byte
/// cap. Lines exceeding `max_bytes` are discarded up to the next newline instead of growing RAM.
pub(crate) struct BoundedLineSplitter {
    buf: String,
    max_bytes: usize,
    discarding: bool,
    dropped_lines: usize,
}

impl BoundedLineSplitter {
    pub(crate) fn new(max_bytes: usize) -> Self {
        Self {
            buf: String::new(),
            max_bytes,
            discarding: false,
            dropped_lines: 0,
        }
    }

    pub(crate) fn push_chunk(&mut self, chunk: &str, mut on_line: impl FnMut(&str)) {
        let mut rest = chunk;
        while let Some(idx) = rest.find('\n') {
            let segment = &rest[..idx];
            rest = &rest[idx + 1..];
            if self.discarding {
                self.discarding = false;
                self.buf.clear();
                continue;
            }
            if self.buf.len().saturating_add(segment.len()) > self.max_bytes {
                self.buf.clear();
                self.dropped_lines += 1;
                continue;
            }
            self.buf.push_str(segment);
            if self.buf.ends_with('\r') {
                self.buf.pop();
            }
            let line = std::mem::take(&mut self.buf);
            on_line(&line);
        }
        if rest.is_empty() || self.discarding {
            return;
        }
        if self.buf.len().saturating_add(rest.len()) > self.max_bytes {
            self.buf.clear();
            self.discarding = true;
            self.dropped_lines += 1;
        } else {
            self.buf.push_str(rest);
        }
    }

    pub(crate) fn finish(&mut self, mut on_line: impl FnMut(&str)) {
        if self.discarding {
            self.discarding = false;
            self.buf.clear();
            return;
        }
        let tail = std::mem::take(&mut self.buf);
        if !tail.trim().is_empty() {
            on_line(tail.trim_end_matches('\r'));
        }
    }

    pub(crate) fn dropped_lines(&self) -> usize {
        self.dropped_lines
    }
}

fn floor_char_boundary(s: &str, mut idx: usize) -> usize {
    idx = idx.min(s.len());
    while idx > 0 && !s.is_char_boundary(idx) {
        idx -= 1;
    }
    idx
}

/// Bounds streamed command-mode shell output so runaway commands cannot OOM the daemon.
pub(crate) struct ShellOutputTracker {
    max_bytes: usize,
    emitted_bytes: usize,
    fence_open: bool,
    truncated: bool,
    last_ended_with_newline: bool,
}

impl ShellOutputTracker {
    pub(crate) fn new(max_bytes: usize) -> Self {
        Self {
            max_bytes,
            emitted_bytes: 0,
            fence_open: false,
            truncated: false,
            last_ended_with_newline: false,
        }
    }

    /// Consumes a stdout/stderr chunk and returns the Markdown delta to emit (if any).
    pub(crate) fn push_chunk(&mut self, chunk: &str) -> Option<String> {
        if chunk.is_empty() || self.truncated {
            return None;
        }
        let remaining = self.max_bytes.saturating_sub(self.emitted_bytes);
        let mut out = String::new();
        if chunk.len() <= remaining {
            if !self.fence_open {
                self.fence_open = true;
                out.push_str("```text\n");
            }
            out.push_str(chunk);
            self.emitted_bytes += chunk.len();
            self.last_ended_with_newline = chunk.ends_with('\n');
            return Some(out);
        }

        let cut = floor_char_boundary(chunk, remaining);
        let prefix = &chunk[..cut];
        if !prefix.is_empty() {
            if !self.fence_open {
                self.fence_open = true;
                out.push_str("```text\n");
            }
            out.push_str(prefix);
            self.emitted_bytes += prefix.len();
            self.last_ended_with_newline = prefix.ends_with('\n');
        }
        if self.fence_open {
            if !self.last_ended_with_newline {
                out.push('\n');
            }
            out.push_str("```\n\n");
            self.fence_open = false;
        }
        self.truncated = true;
        let limit_kib = self.max_bytes / 1024;
        out.push_str(&format!(
            "*Output truncated at {limit_kib} KiB. Use an interactive terminal tab for high-volume output.*"
        ));
        Some(out)
    }

    pub(crate) fn close_fence(&mut self) -> Option<&'static str> {
        if !self.fence_open {
            return None;
        }
        self.fence_open = false;
        Some(if self.last_ended_with_newline {
            "```"
        } else {
            "\n```"
        })
    }
}

fn model_cmd_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)^/model(?:\s+(.*))?$").unwrap())
}

fn model_reset_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| Regex::new(r"(?i)^(?:default|reset|auto)$").unwrap())
}

/// The tab's image attachment folder, once the app has uploaded something into it.
fn existing_attachments_dir(tab_id: &str) -> Option<String> {
    tab_attachments_dir(tab_id)
        .filter(|dir| dir.is_dir())
        .map(|dir| dir.to_string_lossy().into_owned())
}

fn tab_system_prompt(tab: &TabRecord) -> Option<String> {
    tab.system_prompt
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn effective_system_prompt(tab: &TabRecord) -> String {
    let prompt = match tab_system_prompt(tab) {
        Some(sp) if sp.contains(WORK_DONE_SYSTEM_INSTRUCTION) => sp,
        Some(sp) => format!("{sp}\n\n{WORK_DONE_SYSTEM_INSTRUCTION}"),
        None => WORK_DONE_SYSTEM_INSTRUCTION.to_string(),
    };
    format!(
        "{prompt}\n\nFor help debugging a tab from its on-screen ID, read `{}`.",
        agents_debugging_tips_path().display()
    )
}

struct ActiveTurn {
    assistant_msg_id: String,
    msg_arc: Arc<Mutex<ChatMessage>>,
    agent: String,
    pid: Option<u32>,
    interrupted: bool,
    interrupt_reason: Option<String>,
    drain_queue_on_exit: bool,
    kill_scheduled: bool,
    signal_on_spawn: Option<libc::c_int>,
    escalation_handle: Option<tokio::task::JoinHandle<()>>,
    stdin_rx: Option<tokio::sync::watch::Receiver<StdinState>>,
    /// The agent CLI reported that it is not signed in; the turn is being stopped.
    sign_in_required: bool,
}

impl ActiveTurn {
    fn new(assistant_msg_id: String, msg_arc: Arc<Mutex<ChatMessage>>, agent: String) -> Self {
        Self {
            assistant_msg_id,
            msg_arc,
            agent,
            pid: None,
            interrupted: false,
            interrupt_reason: None,
            drain_queue_on_exit: false,
            kill_scheduled: false,
            signal_on_spawn: None,
            escalation_handle: None,
            stdin_rx: None,
            sign_in_required: false,
        }
    }

    fn send_signal(&mut self, sig: libc::c_int) {
        if let Some(pid) = self.pid {
            signal_process_group(pid, sig);
        } else {
            self.signal_on_spawn = Some(sig);
        }
    }

    fn cancel_escalation(&mut self) {
        if let Some(h) = self.escalation_handle.take() {
            h.abort();
        }
    }
}

#[derive(Clone)]
struct ShellSessionEntry {
    pid: u32,
    session_dir: PathBuf,
    shell: Arc<tokio::sync::Mutex<PersistentShell>>,
}

pub type OnIdleFn = Arc<dyn Fn() + Send + Sync>;

#[derive(Clone)]
pub struct AgentRunner {
    store: StateStore,
    broadcast: BroadcastFn,
    active: Arc<Mutex<HashMap<String, Arc<Mutex<ActiveTurn>>>>>,
    shell_sessions: Arc<Mutex<HashMap<String, ShellSessionEntry>>>,
    system_prompt_dirty: Arc<Mutex<HashSet<String>>>,
    summary_filters: Arc<Mutex<HashMap<String, TaskSummaryStreamFilter>>>,
    done_filters: Arc<Mutex<HashMap<String, WorkDoneStreamFilter>>>,
    shutting_down: Arc<AtomicBool>,
    on_idle: Arc<Mutex<Option<OnIdleFn>>>,
}

impl AgentRunner {
    pub fn new(store: StateStore, broadcast: BroadcastFn) -> Self {
        Self {
            store,
            broadcast,
            active: Arc::new(Mutex::new(HashMap::new())),
            shell_sessions: Arc::new(Mutex::new(HashMap::new())),
            system_prompt_dirty: Arc::new(Mutex::new(HashSet::new())),
            summary_filters: Arc::new(Mutex::new(HashMap::new())),
            done_filters: Arc::new(Mutex::new(HashMap::new())),
            shutting_down: Arc::new(AtomicBool::new(false)),
            on_idle: Arc::new(Mutex::new(None)),
        }
    }

    pub fn set_on_idle(&self, cb: Arc<dyn Fn() + Send + Sync>) {
        *self.on_idle.lock_recovered() = Some(cb);
    }

    pub fn active_tab_ids(&self) -> Vec<String> {
        let mut ids: Vec<String> = self.active.lock_recovered().keys().cloned().collect();
        ids.sort();
        ids
    }

    fn notify_if_idle(&self) {
        if self.shutting_down.load(Ordering::SeqCst) {
            return;
        }
        if !self.active.lock_recovered().is_empty() {
            return;
        }
        let cb = self.on_idle.lock_recovered().clone();
        if let Some(cb) = cb {
            cb();
        }
    }

    pub fn is_running(&self, tab_id: &str) -> bool {
        self.active.lock_recovered().contains_key(tab_id)
    }

    /// Returns the assistant message ID of the currently running turn on `tab_id`, if any.
    pub fn active_message_id(&self, tab_id: &str) -> Option<String> {
        let turn_arc = self.active.lock_recovered().get(tab_id).cloned()?;
        let turn = turn_arc.lock_recovered();
        let id = turn.assistant_msg_id.trim();
        if id.is_empty() {
            None
        } else {
            Some(id.to_string())
        }
    }

    /// Attaches or updates an artifact summary on `message_id` in `tab_id`, updating both the
    /// active streaming turn (if any, so subsequent deltas keep the artifact) and the store, and
    /// broadcasts `message_updated` when a matching message was updated.
    pub fn attach_artifact_to_message(
        &self,
        tab_id: &str,
        message_id: &str,
        artifact: crate::protocol::HtmlArtifact,
    ) -> Option<ChatMessage> {
        let active_msg_arc = {
            let active = self.active.lock_recovered();
            active.get(tab_id).and_then(|turn_arc| {
                let turn = turn_arc.lock_recovered();
                if turn.assistant_msg_id == message_id {
                    Some(Arc::clone(&turn.msg_arc))
                } else {
                    None
                }
            })
        };
        if let Some(msg_arc) = active_msg_arc {
            let mut m = msg_arc.lock_recovered();
            if let Some(existing) = m.artifacts.iter_mut().find(|a| a.id == artifact.id) {
                *existing = artifact.clone();
            } else {
                m.artifacts.push(artifact.clone());
            }
            m.updated_at = now_ms();
        }
        let updated = self
            .store
            .upsert_message_artifact(tab_id, message_id, artifact)?;
        (self.broadcast)(WsServerEvent::MessageUpdated {
            tab_id: tab_id.to_string(),
            message: updated.to_wire_summary(),
        });
        Some(updated)
    }

    /// Refreshes every copy of `artifact` already shown on a message in `tab_id` (including the
    /// active streaming turn) after its metadata changed, and broadcasts each changed message.
    pub fn refresh_artifact_in_messages(
        &self,
        tab_id: &str,
        artifact: &crate::protocol::HtmlArtifact,
    ) {
        let active_msg_arc = {
            let active = self.active.lock_recovered();
            active
                .get(tab_id)
                .map(|turn_arc| Arc::clone(&turn_arc.lock_recovered().msg_arc))
        };
        if let Some(msg_arc) = active_msg_arc {
            let mut m = msg_arc.lock_recovered();
            let mut touched = false;
            for existing in m.artifacts.iter_mut().filter(|a| a.id == artifact.id) {
                *existing = artifact.clone();
                touched = true;
            }
            if touched {
                m.updated_at = now_ms();
            }
        }
        for message in self.store.refresh_message_artifact(tab_id, artifact) {
            (self.broadcast)(WsServerEvent::MessageUpdated {
                tab_id: tab_id.to_string(),
                message: message.to_wire_summary(),
            });
        }
    }

    pub fn mark_system_prompt_updated(&self, tab_id: &str) {
        self.system_prompt_dirty
            .lock_recovered()
            .insert(tab_id.to_string());
    }

    pub async fn send_stdin(
        &self,
        tab_id: &str,
        data: Option<&str>,
        eof: bool,
    ) -> Result<(), &'static str> {
        let mut rx = {
            let active = self.active.lock_recovered();
            let Some(turn_arc) = active.get(tab_id) else {
                return Err("No running shell command accepts stdin");
            };
            let turn = turn_arc.lock_recovered();
            let Some(ref rx) = turn.stdin_rx else {
                return Err("No running shell command accepts stdin");
            };
            rx.clone()
        };

        let handle = loop {
            let state = rx.borrow_and_update().clone();
            match state {
                StdinState::Ready(h) => break h,
                StdinState::Closed => return Err("No running shell command accepts stdin"),
                StdinState::Pending => {
                    if tokio::time::timeout(Duration::from_secs(5), rx.changed())
                        .await
                        .ok()
                        .and_then(Result::ok)
                        .is_none()
                    {
                        return Err("No running shell command accepts stdin");
                    }
                }
            }
        };

        handle.write_and_maybe_eof(data, eof).await
    }

    pub fn reset_shell_session(&self, tab_id: &str) {
        let entry = self.shell_sessions.lock_recovered().remove(tab_id);
        if let Some(entry) = entry {
            if let Ok(mut shell) = entry.shell.try_lock() {
                shell.kill_and_cleanup();
            } else {
                signal_process_group(entry.pid, libc::SIGKILL);
                let _ = fs::remove_dir_all(&entry.session_dir);
            }
        }
    }

    pub async fn shutdown_active_turns(&self, reason: &str) {
        self.shutting_down.store(true, Ordering::SeqCst);
        let entries: Vec<(String, Arc<Mutex<ActiveTurn>>)> = {
            let mut map = lock_or_recover(&self.active);
            map.drain().collect()
        };
        if !entries.is_empty() {
            log_warn(&format!(
                "Stopping {} active turn(s) due to shutdown ({reason})",
                entries.len()
            ));
            let mut signalled: Vec<(String, String, Option<u32>)> =
                Vec::with_capacity(entries.len());
            for (tab_id, turn_arc) in entries {
                let (msg_id, pid) = {
                    let mut turn = lock_or_recover(&turn_arc);
                    turn.cancel_escalation();
                    let msg_id = turn.assistant_msg_id.clone();
                    let pid = turn.pid;
                    log_warn(&format!(
                        "Stopping active turn tab={tab_id} msg={msg_id} agent={} pid={:?}",
                        turn.agent, pid
                    ));
                    turn.interrupted = true;
                    turn.interrupt_reason = Some(RESTART_INTERRUPTED_REASON.to_string());
                    turn.send_signal(libc::SIGTERM);
                    (msg_id, pid)
                };
                signalled.push((tab_id, msg_id, pid));
            }
            if signalled.iter().any(|(_, _, pid)| pid.is_some()) {
                tokio::time::sleep(Duration::from_millis(100)).await;
                for (_, _, pid) in &signalled {
                    if let Some(p) = *pid {
                        signal_process_group(p, libc::SIGKILL);
                    }
                }
            }
            for (tab_id, msg_id, _) in signalled {
                // Persist explicit restart interruption reason before daemon exits (#61).
                let mut msgs = self.store.get_messages(&tab_id);
                if let Some(m) = msgs.iter_mut().find(|m| m.id == msg_id) {
                    if m.status == "streaming" || (m.status == "interrupted" && m.error.is_none()) {
                        m.status = "interrupted".to_string();
                        m.error = Some(RESTART_INTERRUPTED_REASON.to_string());
                        m.updated_at = now_ms();
                        self.store.replace_message(&tab_id, m.clone());
                    }
                }
                let _ = self.store.update_tab(
                    &tab_id,
                    TabPatch {
                        status: Some("idle".to_string()),
                        status_detail: Some(None),
                        ..Default::default()
                    },
                );
            }
        }

        // Clean up all persistent shell sessions (both active and idle) off Tokio workers.
        let shells: Vec<ShellSessionEntry> = {
            let mut map = lock_or_recover(&self.shell_sessions);
            map.drain().map(|(_, entry)| entry).collect()
        };
        if !shells.is_empty() {
            let _ = tokio::task::spawn_blocking(move || {
                for entry in shells {
                    if let Ok(mut shell) = entry.shell.try_lock() {
                        shell.kill_and_cleanup();
                    } else {
                        signal_process_group(entry.pid, libc::SIGKILL);
                        let _ = fs::remove_dir_all(&entry.session_dir);
                    }
                }
            })
            .await;
        }
    }

    pub fn submit_message(
        &self,
        tab: &TabRecord,
        prompt_text: &str,
        override_permission_mode: Option<&str>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
    ) -> Result<SendMessageResponse, EnqueueMessageError> {
        let tab_id = tab.id.as_str();
        if self.is_running(tab_id) {
            return match self.enqueue_message(
                tab_id,
                prompt_text,
                override_permission_mode,
                attachments,
                skills,
            ) {
                Ok(resp) => Ok(resp),
                Err(EnqueueMessageError::QueueFull) => Err(EnqueueMessageError::QueueFull),
                Err(EnqueueMessageError::NotFound) => {
                    Ok(SendMessageResponse::NotQueued { queued: false })
                }
            };
        }
        if !tab.queued_messages.is_empty() {
            self.enqueue_message(
                tab_id,
                prompt_text,
                override_permission_mode,
                attachments,
                skills,
            )?;
            if let Some(res) = self.drain_and_start_queued(tab_id) {
                return Ok(res);
            }
        }
        Ok(self.start_turn(
            tab,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
        ))
    }

    pub fn enqueue_message(
        &self,
        tab_id: &str,
        prompt_text: &str,
        override_permission_mode: Option<&str>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
    ) -> Result<SendMessageResponse, EnqueueMessageError> {
        let (updated_tab, queued_item) = self.store.enqueue_message(
            tab_id,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
        )?;
        (self.broadcast)(WsServerEvent::TabUpdated {
            tab: updated_tab.clone(),
        });
        Ok(SendMessageResponse::Queued {
            queued: true,
            queued_message: Box::new(queued_item),
            tab: Box::new(updated_tab),
        })
    }

    pub fn remove_queued_message(&self, tab_id: &str, queued_id: &str) -> Option<TabRecord> {
        // The images of a message that will never be sent are not kept.
        if let Some(tab) = self.store.get_tab(tab_id) {
            if let Some(item) = tab.queued_messages.iter().find(|m| m.id == queued_id) {
                remove_attachment_files(tab_id, &item.attachments);
            }
        }
        let updated = self.store.remove_queued_message(tab_id, queued_id)?;
        (self.broadcast)(WsServerEvent::TabUpdated {
            tab: updated.clone(),
        });
        Some(updated)
    }

    #[allow(clippy::type_complexity)]
    fn combine_queued_messages(
        items: &[(QueuedMessage, Vec<MessageSkillInput>)],
    ) -> (
        String,
        Option<String>,
        Vec<MessageAttachment>,
        Vec<MessageSkillInput>,
    ) {
        let attachments: Vec<MessageAttachment> = items
            .iter()
            .flat_map(|(m, _)| m.attachments.iter().cloned())
            .collect();
        let texts: Vec<&str> = items
            .iter()
            .map(|(m, _)| m.text.trim())
            .filter(|s| !s.is_empty())
            .collect();
        let overrides: Vec<&str> = items
            .iter()
            .filter_map(|(m, _)| m.override_permission_mode.as_deref().map(str::trim))
            .filter(|s| !s.is_empty())
            .collect();
        let combined_override = if overrides.contains(&"full-access") {
            Some("full-access".to_string())
        } else {
            overrides.last().map(|s| (*s).to_string())
        };
        let combined_skills = merge_queued_skills(items.iter().map(|(_, s)| s.clone()));
        (
            texts.join("\n\n"),
            combined_override,
            attachments,
            combined_skills,
        )
    }

    pub fn drain_and_start_queued(&self, tab_id: &str) -> Option<SendMessageResponse> {
        let is_shell = self.store.get_tab(tab_id)?.is_shell();
        if is_shell {
            loop {
                let (updated_tab, item, item_skills) =
                    self.store.pop_next_queued_message(tab_id)?;
                let text = item.text.trim().to_string();
                let override_mode = item
                    .override_permission_mode
                    .as_deref()
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(str::to_string);
                (self.broadcast)(WsServerEvent::TabUpdated {
                    tab: updated_tab.clone(),
                });
                if text.is_empty() && item.attachments.is_empty() {
                    continue;
                }
                return Some(self.start_turn(
                    &updated_tab,
                    &text,
                    override_mode.as_deref(),
                    &item.attachments,
                    &item_skills,
                ));
            }
        }
        let (updated_tab, popped) = self.store.pop_queued_messages(tab_id)?;
        if popped.is_empty() {
            return None;
        }
        let (combined_text, combined_override, attachments, skills) =
            Self::combine_queued_messages(&popped);
        if combined_text.is_empty() && attachments.is_empty() {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: updated_tab });
            return None;
        }
        Some(self.start_turn(
            &updated_tab,
            &combined_text,
            combined_override.as_deref(),
            &attachments,
            &skills,
        ))
    }

    /// Marks the running turn on `tab_id` as needing sign-in and stops its process, so a CLI
    /// waiting for a sign-in code it cannot read does not hold the tab until it times out.
    fn stop_for_sign_in(&self, tab_id: &str) {
        let Some(turn_arc) = self.active.lock_recovered().get(tab_id).cloned() else {
            return;
        };
        let mut turn = turn_arc.lock_recovered();
        if turn.sign_in_required {
            return;
        }
        turn.sign_in_required = true;
        log_info(&format!(
            "Agent CLI is not signed in; stopping turn tab={tab_id} msg={} pid={:?}",
            turn.assistant_msg_id, turn.pid
        ));
        if turn.kill_scheduled {
            return;
        }
        turn.kill_scheduled = true;
        turn.send_signal(libc::SIGTERM);
        let weak_turn = Arc::downgrade(&turn_arc);
        turn.escalation_handle = Some(tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(2000)).await;
            if let Some(t_arc) = weak_turn.upgrade() {
                let mut t = t_arc.lock_recovered();
                if t.pid.is_some() {
                    t.send_signal(libc::SIGKILL);
                }
            }
        }));
    }

    pub fn interrupt(
        &self,
        tab_id: &str,
        process_queue: bool,
        text: Option<&str>,
        override_permission_mode: Option<&str>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
    ) -> Result<bool, EnqueueMessageError> {
        let text = text.map(str::trim).unwrap_or("");
        if !text.is_empty() || !attachments.is_empty() {
            self.enqueue_message(tab_id, text, override_permission_mode, attachments, skills)?;
        }

        let turn_arc = self.active.lock_recovered().get(tab_id).cloned();
        let Some(turn_arc) = turn_arc else {
            if process_queue && self.drain_and_start_queued(tab_id).is_some() {
                return Ok(true);
            }
            if let Some(idle) = self.store.update_tab(
                tab_id,
                TabPatch {
                    status: Some("idle".to_string()),
                    status_detail: Some(None),
                    ..Default::default()
                },
            ) {
                (self.broadcast)(WsServerEvent::TabUpdated { tab: idle });
            }
            return Ok(false);
        };

        let has_queue = self
            .store
            .get_tab(tab_id)
            .map(|t| !t.queued_messages.is_empty())
            .unwrap_or(false);

        let drain_queue;
        {
            let mut turn = turn_arc.lock_recovered();
            turn.interrupted = true;
            if process_queue && has_queue {
                turn.drain_queue_on_exit = true;
            }
            drain_queue = turn.drain_queue_on_exit;

            log_info(&format!(
                "User interrupt requested for tab={tab_id} msg={} pid={:?} process_queue={drain_queue}",
                turn.assistant_msg_id, turn.pid
            ));

            if !turn.kill_scheduled {
                turn.kill_scheduled = true;
                let is_shell = turn.agent == "shell";
                turn.send_signal(if is_shell {
                    libc::SIGTERM
                } else {
                    libc::SIGINT
                });
                let weak_turn = Arc::downgrade(&turn_arc);
                let tid_log = tab_id.to_string();
                let handle = tokio::spawn(async move {
                    if !is_shell {
                        tokio::time::sleep(Duration::from_millis(1500)).await;
                        if let Some(t_arc) = weak_turn.upgrade() {
                            let mut t = t_arc.lock_recovered();
                            if t.pid.is_some() {
                                log_warn(&format!(
                                    "Escalating interrupt to SIGTERM for tab={tid_log} pid={:?}",
                                    t.pid
                                ));
                                t.send_signal(libc::SIGTERM);
                            }
                        } else {
                            return;
                        }
                        tokio::time::sleep(Duration::from_millis(2000)).await;
                    } else {
                        tokio::time::sleep(Duration::from_millis(1500)).await;
                    }
                    if let Some(t_arc) = weak_turn.upgrade() {
                        let mut t = t_arc.lock_recovered();
                        if t.pid.is_some() {
                            log_warn(&format!(
                                "Escalating interrupt to SIGKILL for tab={tid_log} pid={:?}",
                                t.pid
                            ));
                            t.send_signal(libc::SIGKILL);
                        }
                    }
                });
                turn.escalation_handle = Some(handle);
            }
        }

        // Keep tab in "working" (stopping) state until the child process group has actually exited (#52).
        let detail = if drain_queue {
            "Interrupting to run queued messages…"
        } else {
            "Stopping…"
        };
        if let Some(stopping_tab) = self.store.update_tab(
            tab_id,
            TabPatch {
                status: Some("working".to_string()),
                status_detail: Some(Some(detail.to_string())),
                ..Default::default()
            },
        ) {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: stopping_tab });
        }
        Ok(true)
    }

    pub fn kill_if_running(&self, tab_id: &str) {
        self.system_prompt_dirty.lock_recovered().remove(tab_id);
        let turn_arc = self.active.lock_recovered().remove(tab_id);
        if let Some(turn_arc) = turn_arc {
            let mut turn = turn_arc.lock_recovered();
            self.summary_filters
                .lock_recovered()
                .remove(&turn.assistant_msg_id);
            self.done_filters
                .lock_recovered()
                .remove(&turn.assistant_msg_id);
            turn.interrupted = true;
            turn.cancel_escalation();
            turn.send_signal(libc::SIGKILL);
        }
        self.reset_shell_session(tab_id);
        self.notify_if_idle();
    }

    fn new_message(tab_id: &str, role: &str, text: &str, status: &str, ts: i64) -> ChatMessage {
        ChatMessage {
            id: format!("msg_{}", rand_hex(6)),
            tab_id: tab_id.to_string(),
            role: role.to_string(),
            text: text.to_string(),
            thinking: None,
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: None,
            status: status.to_string(),
            error: None,
            usage: None,
            created_at: ts,
            updated_at: ts,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: None,
            sign_in_command: None,
        }
    }

    pub fn start_turn(
        &self,
        tab: &TabRecord,
        prompt_text: &str,
        override_permission_mode: Option<&str>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
    ) -> SendMessageResponse {
        let tab_id = tab.id.clone();
        let agent = tab.agent.clone();

        let has_prior_task = self.store.get_messages(&tab_id).iter().any(|m| {
            let trimmed = m.text.trim();
            let has_text = !trimmed.is_empty() && !model_cmd_re().is_match(trimmed);
            let has_images = !m.attachments.is_empty();
            m.role == "user" && (has_text || has_images)
        });
        let is_first_task_prompt = !has_prior_task;

        let effective_mode = override_permission_mode
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .or_else(|| (!tab.permission_mode.is_empty()).then_some(tab.permission_mode.as_str()))
            .unwrap_or("full-access")
            .to_string();

        let now = now_ms();
        let mut user_message = Self::new_message(&tab_id, "user", prompt_text, "complete", now);
        if !attachments.is_empty() {
            user_message.attachments = attachments.to_vec();
        }
        if !skills.is_empty() {
            user_message.skills = skill_summaries(skills);
        }
        let mut assistant_message =
            Self::new_message(&tab_id, "assistant", "", "streaming", now + 1);
        if agent != "shell" {
            assistant_message.model = tab
                .model
                .clone()
                .or_else(|| crate::models::get_cached_agent_models(&agent).default_model);
            assistant_message.permission_mode = Some(effective_mode.clone());
        }
        self.store.add_message(&tab_id, user_message.clone());
        self.store.add_message(&tab_id, assistant_message.clone());

        if agent != "shell" {
            if let Some(caps) = model_cmd_re().captures(prompt_text.trim()) {
                let arg = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
                return self.handle_model_command(tab, user_message, assistant_message, arg);
            }
        }

        let preview = if prompt_text.trim().is_empty() && !attachments.is_empty() {
            attachments_label(attachments.len())
        } else {
            truncate(prompt_text, 120)
        };
        let has_summary = tab
            .task_summary
            .as_deref()
            .is_some_and(|s| !s.trim().is_empty());
        let task_summary = if !has_summary {
            summarize_task_prompt(prompt_text, 160).map(Some)
        } else {
            None
        };
        let working_tab = self.store.update_tab(
            &tab_id,
            TabPatch {
                status: Some("working".to_string()),
                status_detail: Some(Some(format!("Starting {agent}…"))),
                last_message_preview: Some(Some(preview)),
                unread: Some(false),
                task_summary,
                ..Default::default()
            },
        );
        (self.broadcast)(WsServerEvent::MessageCreated {
            tab_id: tab_id.clone(),
            message: user_message.clone(),
        });
        (self.broadcast)(WsServerEvent::MessageCreated {
            tab_id: tab_id.clone(),
            message: assistant_message.clone(),
        });
        if let Some(wt) = working_tab {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: wt });
        }

        let raw_cwd = if !tab.cwd.trim().is_empty() {
            tab.cwd.trim().to_string()
        } else {
            home_dir().to_string_lossy().to_string()
        };

        let msg_id = assistant_message.id.clone();
        let msg_arc = Arc::new(Mutex::new(assistant_message));

        let run_cwd = match validate_working_dir(&raw_cwd) {
            Ok(valid) => valid,
            Err(err_msg) => {
                self.finish_turn_with_error(&tab_id, &msg_arc, &err_msg);
                let final_assistant = msg_arc.lock_recovered().clone();
                return SendMessageResponse::Immediate {
                    user_message: Box::new(user_message),
                    assistant_message: Box::new(final_assistant),
                };
            }
        };

        let response = SendMessageResponse::Immediate {
            user_message: Box::new(user_message),
            assistant_message: Box::new(msg_arc.lock_recovered().clone()),
        };

        let is_coding_agent = harnesses::get(&agent).is_some();
        if is_coding_agent {
            self.done_filters
                .lock_recovered()
                .insert(msg_id.clone(), WorkDoneStreamFilter::new());
        }
        // Agents are handed the image file paths and any active per-message skill instructions in
        // the prompt sent to the CLI while keeping the saved user message transcript clean.
        let agent_prompt = prompt_with_attachments(prompt_text, attachments);
        let agent_prompt = prompt_with_skills(&agent_prompt, skills);
        let cli_prompt = if is_coding_agent && is_first_task_prompt {
            self.summary_filters
                .lock_recovered()
                .insert(msg_id.clone(), TaskSummaryStreamFilter::new());
            pad_first_prompt_for_task_summary(&agent_prompt)
        } else {
            if is_coding_agent {
                // The first prompt's summary request stays in the agent's context, so later
                // replies can repeat the tag; strip it there too.
                self.summary_filters
                    .lock_recovered()
                    .insert(msg_id.clone(), TaskSummaryStreamFilter::strip_only());
            }
            agent_prompt
        };

        log_info(&format!(
            "Turn started tab={tab_id} msg={msg_id} agent={agent} model={:?} cwd={run_cwd}",
            tab.model.as_deref()
        ));

        match agent.as_str() {
            "shell" => self.run_shell_turn(tab.clone(), msg_arc, prompt_text.to_string(), run_cwd),
            other => match harnesses::get(other) {
                Some(harness) => self.run_harness_turn(
                    harness,
                    tab.clone(),
                    msg_arc,
                    cli_prompt,
                    run_cwd,
                    effective_mode,
                ),
                None => {
                    self.finish_turn_with_error(
                        &tab_id,
                        &msg_arc,
                        &format!("Unsupported agent type: {other}"),
                    );
                }
            },
        }
        response
    }

    fn handle_model_command(
        &self,
        tab: &TabRecord,
        user_message: ChatMessage,
        mut assistant_message: ChatMessage,
        arg: &str,
    ) -> SendMessageResponse {
        let tab_id = tab.id.as_str();
        let (updated_tab, reply) = if arg.is_empty() {
            let current = match tab.model.as_deref() {
                Some(m) if !m.is_empty() => format!("`{m}`"),
                _ => "CLI default".to_string(),
            };
            (
                Some(tab.clone()),
                format!(
                    "Current model for this tab: {current}. Use the model picker or send \
`/model <model-id>` (or `/model default`) to change it."
                ),
            )
        } else if model_reset_re().is_match(arg) {
            (
                self.store.update_tab(
                    tab_id,
                    TabPatch {
                        model: Some(None),
                        status: Some("idle".to_string()),
                        status_detail: Some(None),
                        last_message_preview: Some(Some("Model reset to default".to_string())),
                        unread: Some(false),
                        ..Default::default()
                    },
                ),
                "Model reset to CLI default for this tab.".to_string(),
            )
        } else if let Err(err) = validate_model_name(arg) {
            (Some(tab.clone()), err)
        } else {
            (
                self.store.update_tab(
                    tab_id,
                    TabPatch {
                        model: Some(Some(arg.to_string())),
                        status: Some("idle".to_string()),
                        status_detail: Some(None),
                        last_message_preview: Some(Some(format!("Model: {arg}"))),
                        unread: Some(false),
                        ..Default::default()
                    },
                ),
                format!(
                    "Model switched to `{arg}` for this tab. Subsequent messages will use this model."
                ),
            )
        };

        assistant_message.text = reply.clone();
        assistant_message.segments = vec![MessageSegment::text(reply)];
        assistant_message.status = "complete".to_string();
        assistant_message.updated_at = now_ms();
        self.store
            .replace_message(tab_id, assistant_message.clone());
        self.store.flush_nonblocking();
        (self.broadcast)(WsServerEvent::MessageCreated {
            tab_id: tab_id.to_string(),
            message: user_message.clone(),
        });
        (self.broadcast)(WsServerEvent::MessageCreated {
            tab_id: tab_id.to_string(),
            message: assistant_message.clone(),
        });
        if let Some(ut) = updated_tab {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: ut });
        }
        SendMessageResponse::Immediate {
            user_message: Box::new(user_message),
            assistant_message: Box::new(assistant_message),
        }
    }

    pub(crate) fn persist_session_ref(
        &self,
        tab_id: &str,
        current: &mut Option<AgentSessionRef>,
        kind: &str,
        value: &str,
    ) {
        if let Err(err) = validate_session_id(value) {
            if !value.is_empty() {
                log_warn(&format!(
                    "Ignoring invalid sessionRef from {kind} on tab={tab_id}: {err}"
                ));
            }
            return;
        }
        let already_same = current
            .as_ref()
            .is_some_and(|s| s.kind == kind && s.value == value);
        if already_same {
            return;
        }
        let new_ref = AgentSessionRef {
            kind: kind.to_string(),
            value: value.to_string(),
        };
        *current = Some(new_ref.clone());
        // Persist sessionRef immediately on discovery so restarts mid-turn 1 never lose context (#62).
        if let Some(updated_tab) = self.store.update_tab(
            tab_id,
            TabPatch {
                session_ref: Some(Some(new_ref)),
                ..Default::default()
            },
        ) {
            self.store.flush_nonblocking();
            log_info(&format!(
                "Persisted sessionRef immediately for tab={tab_id} kind={kind} value={value}"
            ));
            (self.broadcast)(WsServerEvent::TabUpdated { tab: updated_tab });
        }
    }

    pub(crate) fn emit_delta(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        text_delta: Option<String>,
        thinking_delta: Option<String>,
        bypass_filters: bool,
    ) {
        let _span = trace::span("turn.emit_delta");
        let msg_id = msg_arc.lock_recovered().id.clone();

        let mut final_text = text_delta;
        if !bypass_filters {
            if let Some(raw_td) = final_text.as_deref() {
                if !raw_td.is_empty() {
                    let filtered = {
                        let mut filters = self.summary_filters.lock_recovered();
                        filters.get_mut(&msg_id).map(|f| f.feed(raw_td))
                    };
                    if let Some((vis, extracted)) = filtered {
                        if let Some(summary) = extracted {
                            if let Some(updated_tab) = self.store.update_tab(
                                tab_id,
                                TabPatch {
                                    task_summary: Some(Some(summary)),
                                    ..Default::default()
                                },
                            ) {
                                (self.broadcast)(WsServerEvent::TabUpdated { tab: updated_tab });
                            }
                        }
                        final_text = if vis.is_empty() { None } else { Some(vis) };
                    }
                }
            }
            if let Some(after_summary) = final_text.as_deref() {
                if !after_summary.is_empty() {
                    let done_filtered = {
                        let mut filters = self.done_filters.lock_recovered();
                        filters.get_mut(&msg_id).map(|f| f.feed(after_summary))
                    };
                    if let Some(vis) = done_filtered {
                        final_text = if vis.is_empty() { None } else { Some(vis) };
                    }
                }
            }
        }

        let has_text = final_text
            .as_deref()
            .map(|s| !s.is_empty())
            .unwrap_or(false);
        let has_think = thinking_delta
            .as_deref()
            .map(|s| !s.is_empty())
            .unwrap_or(false);
        if !has_text && !has_think {
            return;
        }

        let updated_at = now_ms();
        {
            let mut m = lock_or_recover(msg_arc);
            apply_message_delta(
                &mut m,
                final_text.as_deref(),
                thinking_delta.as_deref(),
                updated_at,
            );
        }

        if !self.store.append_message_delta(
            tab_id,
            &msg_id,
            final_text.as_deref(),
            thinking_delta.as_deref(),
            updated_at,
        ) {
            let snapshot = lock_or_recover(msg_arc).clone();
            self.store.replace_message(tab_id, snapshot);
        }
        (self.broadcast)(WsServerEvent::MessageDelta {
            tab_id: tab_id.to_string(),
            message_id: msg_id,
            text_delta: final_text.filter(|s| !s.is_empty()),
            thinking_delta: thinking_delta.filter(|s| !s.is_empty()),
        });
    }

    pub(crate) fn upsert_tool_call(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        tool_call: ToolCallItem,
    ) {
        let tool_id = tool_call.id.clone();
        let (msg_id, snapshot) = {
            let mut m = msg_arc.lock_recovered();
            let msg_id = m.id.clone();
            if let Some(existing) = m.tool_calls.iter_mut().find(|t| t.id == tool_id) {
                *existing = tool_call.clone();
            } else {
                m.tool_calls.push(tool_call.clone());
            }
            let exists = m.segments.iter().any(|s| {
                s.seg_type == "tool" && s.tool_call_id.as_deref() == Some(tool_id.as_str())
            });
            if !exists {
                m.segments.push(MessageSegment::tool(tool_id));
            }
            m.updated_at = now_ms();
            (msg_id, m.clone())
        };
        self.store.replace_message(tab_id, snapshot);
        (self.broadcast)(WsServerEvent::ToolUpdate {
            tab_id: tab_id.to_string(),
            message_id: msg_id,
            tool_call: tool_call.to_wire_summary(),
        });
    }

    pub(crate) fn find_tool(
        msg_arc: &Arc<Mutex<ChatMessage>>,
        tool_id: &str,
    ) -> Option<ToolCallItem> {
        let m = msg_arc.lock_recovered();
        m.tool_calls.iter().find(|t| t.id == tool_id).cloned()
    }

    pub(crate) fn set_status_detail(&self, tab_id: &str, detail: &str) {
        if let Some(updated) = self.store.update_tab(
            tab_id,
            TabPatch {
                status_detail: Some(Some(detail.to_string())),
                ..Default::default()
            },
        ) {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: updated });
        }
    }

    pub(crate) fn running_status(&self, tab_id: &str, name: &str, summary: &str) {
        let detail = if summary.is_empty() {
            format!("Running {name}")
        } else {
            format!("Running {name}: {}", truncate(summary, 40))
        };
        self.set_status_detail(tab_id, &detail);
    }

    fn finish_turn_with_error(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        error_text: &str,
    ) {
        let (msg_id, final_msg) = {
            let mut m = msg_arc.lock_recovered();
            let msg_id = m.id.clone();
            m.status = "error".to_string();
            m.error = Some(error_text.to_string());
            m.updated_at = now_ms();
            (msg_id, m.clone())
        };
        self.summary_filters.lock_recovered().remove(&msg_id);
        self.done_filters.lock_recovered().remove(&msg_id);
        log_error(&format!(
            "Turn error tab={tab_id} msg={msg_id}: {error_text}"
        ));
        self.store.replace_message(tab_id, final_msg.clone());
        let updated_tab = self.store.update_tab(
            tab_id,
            TabPatch {
                status: Some("error".to_string()),
                status_detail: Some(None),
                unread: Some(true),
                ..Default::default()
            },
        );
        self.store.flush_nonblocking();
        (self.broadcast)(WsServerEvent::MessageUpdated {
            tab_id: tab_id.to_string(),
            message: final_msg.to_wire_summary(),
        });
        if let Some(ut) = updated_tab {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: ut });
        }
        self.notify_if_idle();
    }

    #[allow(clippy::too_many_arguments)]
    async fn finalize_turn(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        interrupted: bool,
        exit_code: Option<i32>,
        stderr_text: &str,
        duration_ms: i64,
        session_ref: Option<AgentSessionRef>,
        new_cwd: Option<String>,
        usage: Option<UsageStats>,
        denied_actions: Vec<DeniedAction>,
        throughput: Option<GenerationSample>,
        session_usage: Option<SessionUsageBaseline>,
    ) {
        let msg_id = msg_arc.lock_recovered().id.clone();
        let (active_arc, newer_turn_running) = {
            let mut active = self.active.lock_recovered();
            match active.get(tab_id) {
                Some(entry) if entry.lock_recovered().assistant_msg_id == msg_id => {
                    (active.remove(tab_id), false)
                }
                Some(_) => (None, true),
                None => (None, false),
            }
        };
        let mut drain_queue_on_exit = false;
        let mut shutdown_reason: Option<String> = None;
        let mut sign_in_required = false;
        if let Some(ref a_arc) = active_arc {
            let mut a = a_arc.lock_recovered();
            a.cancel_escalation();
            drain_queue_on_exit = a.drain_queue_on_exit;
            sign_in_required = a.sign_in_required;
            shutdown_reason = a.interrupt_reason.clone();
            if let Some(pid) = a.pid {
                if interrupted {
                    // Final sweep to ensure zero orphan grandchildren remain in the process group (#52).
                    signal_process_group(pid, libc::SIGKILL);
                }
            }
        }

        let summary_leftover = self
            .summary_filters
            .lock_recovered()
            .remove(&msg_id)
            .map(|mut f| f.flush())
            .unwrap_or_default();
        let (leftover, work_done_detected) = {
            let done_filter = self.done_filters.lock_recovered().remove(&msg_id);
            if let Some(mut f) = done_filter {
                let mut out = String::new();
                if !summary_leftover.is_empty() {
                    out.push_str(&f.feed(&summary_leftover));
                }
                out.push_str(&f.flush());
                (out, f.detected())
            } else {
                (summary_leftover, false)
            }
        };

        let Some(tab) = self.store.get_tab(tab_id) else {
            self.notify_if_idle();
            return;
        };
        if !leftover.is_empty() {
            self.emit_delta(tab_id, msg_arc, Some(leftover), None, true);
        }
        if work_done_detected {
            let mut m = msg_arc.lock_recovered();
            m.text = m.text.trim_end().to_string();
            if let Some(last) = m.segments.last_mut() {
                if last.seg_type == "text" {
                    let trimmed = last
                        .text
                        .as_deref()
                        .map(|s| s.trim_end().to_string())
                        .unwrap_or_default();
                    if trimmed.is_empty() {
                        m.segments.pop();
                    } else {
                        last.text = Some(trimmed);
                    }
                }
            }
        }

        let final_usage = match usage {
            Some(mut u) => {
                if u.duration_ms.is_none() {
                    u.duration_ms = Some(duration_ms);
                }
                u
            }
            None => UsageStats {
                duration_ms: Some(duration_ms),
                ..Default::default()
            },
        };

        let (msg_text, existing_err, existing_denied, msg_permission_mode) = {
            let m = msg_arc.lock_recovered();
            (
                m.text.clone(),
                m.error.clone(),
                m.denied_actions.clone(),
                m.permission_mode.clone(),
            )
        };
        let denied = if !denied_actions.is_empty() {
            denied_actions
        } else {
            existing_denied
        };
        let turn_permission_mode = msg_permission_mode
            .or_else(|| (!tab.permission_mode.is_empty()).then(|| tab.permission_mode.clone()))
            .unwrap_or_else(|| "full-access".to_string());
        let denied_under_full_access = turn_permission_mode == "full-access";

        let is_shell = tab.is_shell();
        let failed = exit_code.map(|c| c != 0).unwrap_or(false);
        let mut final_status = "complete";
        let mut final_error = existing_err;
        let mut tab_status = "idle";
        let mut status_detail: Option<String> = None;
        let sign_in = sign_in_required
            .then(|| harnesses::get(&tab.agent))
            .flatten()
            .filter(|_| !interrupted);
        let mut sign_in_command: Option<String> = None;

        if let Some(harness) = sign_in {
            // The CLI's own output (a sign-in URL it waited on, or a 401) is noise once the
            // app offers to sign in, so it is replaced with a short explanation.
            final_status = "error";
            final_error = Some(format!("{} is not signed in on this VM.", harness.name()));
            sign_in_command = Some(harness.sign_in_command().to_string());
            tab_status = "blocked";
            status_detail = Some("Sign-in required".to_string());
        } else if interrupted {
            final_status = "interrupted";
            tab_status = "idle";
            if final_error.is_none() {
                if let Some(reason) = shutdown_reason {
                    final_error = Some(reason);
                } else if self.shutting_down.load(Ordering::SeqCst) {
                    final_error = Some(RESTART_INTERRUPTED_REASON.to_string());
                }
            }
        } else if is_shell {
            match exit_code {
                Some(0) => {
                    final_status = "complete";
                    final_error = None;
                    tab_status = "idle";
                }
                Some(code) => {
                    final_status = "error";
                    final_error = Some(format!("Exited with code {code}"));
                    tab_status = "idle";
                }
                None => {
                    final_status = "error";
                    final_error = Some(if !stderr_text.trim().is_empty() {
                        truncate(stderr_text.trim(), 240)
                    } else {
                        "Shell process terminated unexpectedly".to_string()
                    });
                    tab_status = "idle";
                }
            }
        } else if !denied.is_empty() && !denied_under_full_access {
            final_status = "complete";
            tab_status = "blocked";
            status_detail = Some("Waiting for approval".to_string());
        } else if failed && msg_text.trim().is_empty() {
            final_status = "error";
            final_error = Some(if !stderr_text.trim().is_empty() {
                stderr_text.trim().to_string()
            } else {
                format!("Process exited with code {}", exit_code.unwrap_or(-1))
            });
            tab_status = "error";
        } else if failed && !stderr_text.trim().is_empty() {
            final_error = Some(format!(
                "Exited with code {}: {}",
                exit_code.unwrap_or(-1),
                truncate(stderr_text.trim(), 240)
            ));
        } else if !failed && (work_done_detected || is_task_finished_response(Some(&msg_text))) {
            tab_status = "done";
            status_detail = Some("Task finished".to_string());
        }

        let final_msg = {
            let mut m = msg_arc.lock_recovered();
            m.denied_actions = denied;
            m.status = final_status.to_string();
            m.error = final_error;
            m.sign_in_command = sign_in_command;
            if is_shell && !interrupted {
                if let Some(code) = exit_code {
                    m.exit_code = Some(code);
                }
            }
            m.usage = Some(final_usage);
            m.updated_at = now_ms();
            m.clone()
        };

        log_info(&format!(
            "Turn finished tab={tab_id} msg={msg_id} status={final_status} tab_status={tab_status} exit_code={exit_code:?} interrupted={interrupted} duration_ms={duration_ms}"
        ));

        if !interrupted && !failed && final_status == "complete" {
            if let (Some(model), Some(sample)) = (final_msg.model.as_deref(), throughput) {
                if let Some(rates) = self.store.record_throughput(
                    &tab.agent,
                    model,
                    sample.output_tokens,
                    sample.duration_ms,
                ) {
                    (self.broadcast)(WsServerEvent::ModelThroughput { throughput: rates });
                }
            }
        }
        self.store.replace_message(tab_id, final_msg.clone());
        let updated_tab = if newer_turn_running {
            None
        } else {
            let mut patch = TabPatch {
                status: Some(tab_status.to_string()),
                status_detail: Some(status_detail),
                unread: Some(true),
                session_ref: session_ref.map(Some),
                cwd: new_cwd,
                last_message_preview: (!msg_text.trim().is_empty())
                    .then(|| Some(truncate(&msg_text, 120))),
                ..Default::default()
            };
            if let Some(mut su) = session_usage {
                if interrupted || failed || final_status != "complete" {
                    su.valid = false;
                }
                patch.session_usage = Some(Some(su));
            } else if (interrupted || failed) && !is_shell {
                if let Some(mut existing_su) = tab.session_usage.clone() {
                    if existing_su.valid {
                        existing_su.valid = false;
                        patch.session_usage = Some(Some(existing_su));
                    }
                }
            }
            self.store.update_tab(tab_id, patch)
        };
        if let Err(err) = self.store.save_now_async().await {
            log_error(&format!("Immediate store flush failed: {err}"));
        }

        (self.broadcast)(WsServerEvent::MessageUpdated {
            tab_id: tab_id.to_string(),
            message: final_msg.to_wire_summary(),
        });
        if let Some(ref ut) = updated_tab {
            (self.broadcast)(WsServerEvent::TabUpdated { tab: ut.clone() });
        }

        if !newer_turn_running {
            let has_queue = updated_tab
                .as_ref()
                .is_some_and(|t| !t.queued_messages.is_empty());
            let should_drain = (!interrupted && matches!(tab_status, "idle" | "done"))
                || (interrupted && drain_queue_on_exit);
            if should_drain && has_queue {
                self.drain_and_start_queued(tab_id);
            }
        }
        self.notify_if_idle();
    }

    #[allow(clippy::too_many_arguments)]
    fn spawn_process<FOut, FErr, FClose, Fut>(
        &self,
        tab_id: String,
        msg_arc: Arc<Mutex<ChatMessage>>,
        argv: Vec<String>,
        cwd: String,
        label: String,
        on_stdout: FOut,
        on_stderr: FErr,
        on_close: FClose,
    ) where
        FOut: FnMut(String) + Send + 'static,
        FErr: FnMut(String) + Send + 'static,
        FClose: FnOnce(Option<i32>, bool) -> Fut + Send + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        let msg_id = msg_arc.lock_recovered().id.clone();
        let active_arc = Arc::new(Mutex::new(ActiveTurn::new(
            msg_id.clone(),
            Arc::clone(&msg_arc),
            label.clone(),
        )));
        self.active
            .lock_recovered()
            .insert(tab_id.clone(), active_arc.clone());

        let runner = self.clone();
        tokio::spawn(async move {
            let mut turn_span = trace::async_span("turn", label.clone());
            let mut cmd = Command::new(&argv[0]);
            if argv.len() > 1 {
                cmd.args(&argv[1..]);
            }
            cmd.current_dir(&cwd)
                .env("PATH", enriched_path())
                .env("FORCE_COLOR", "0")
                .env("NO_COLOR", "1")
                .env("TERM", "dumb")
                .env("AGENTSTERM_TAB_ID", &tab_id)
                .env("AGENTSTERM_MESSAGE_ID", &msg_id)
                .stdin(Stdio::null())
                .stdout(Stdio::piped())
                .stderr(Stdio::piped());

            // Put child and all its descendants into a new session / process group so
            // interrupt can cleanly signal and kill the entire subtree (#52).
            unsafe {
                cmd.pre_exec(|| {
                    if libc::setsid() == -1 {
                        return Err(std::io::Error::last_os_error());
                    }
                    Ok(())
                });
            }

            let mut child = match cmd.spawn() {
                Ok(c) => c,
                Err(err) => {
                    {
                        let mut map = runner.active.lock_recovered();
                        if map
                            .get(&tab_id)
                            .map(|a| Arc::ptr_eq(a, &active_arc))
                            .unwrap_or(false)
                        {
                            map.remove(&tab_id);
                        }
                    }
                    runner.finish_turn_with_error(
                        &tab_id,
                        &msg_arc,
                        &format!("Failed to start {label}: {err}"),
                    );
                    return;
                }
            };

            let child_pid = child.id();
            {
                let mut turn = active_arc.lock_recovered();
                turn.pid = child_pid;
                if let Some(sig) = turn.signal_on_spawn.take() {
                    if let Some(pid) = child_pid {
                        signal_process_group(pid, sig);
                    }
                }
            }

            let stdout = child.stdout.take().unwrap();
            let stderr = child.stderr.take().unwrap();

            async fn pump_utf8<R: AsyncRead + Unpin, F: FnMut(String)>(mut reader: R, mut cb: F) {
                let mut buf = [0u8; 65_536];
                let mut pending = Vec::new();
                loop {
                    match reader.read(&mut buf).await {
                        Ok(0) => break,
                        Ok(n) => {
                            let mut span = trace::span("turn.output_chunk");
                            span.arg_int("bytes", n as i64);
                            pending.extend_from_slice(&buf[..n]);
                            loop {
                                match std::str::from_utf8(&pending) {
                                    Ok(s) => {
                                        if !s.is_empty() {
                                            cb(s.to_string());
                                        }
                                        pending.clear();
                                        break;
                                    }
                                    Err(err) => {
                                        let valid_len = err.valid_up_to();
                                        if valid_len > 0 {
                                            let valid =
                                                String::from_utf8_lossy(&pending[..valid_len])
                                                    .into_owned();
                                            cb(valid);
                                            pending.drain(..valid_len);
                                        }
                                        if let Some(err_len) = err.error_len() {
                                            cb("\u{FFFD}".to_string());
                                            pending.drain(..err_len);
                                        } else {
                                            // Incomplete trailing multi-byte UTF-8 sequence; wait for more bytes.
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                        Err(_) => break,
                    }
                }
                if !pending.is_empty() {
                    cb(String::from_utf8_lossy(&pending).into_owned());
                }
            }

            let (_, _, status) = tokio::join!(
                pump_utf8(stdout, on_stdout),
                pump_utf8(stderr, on_stderr),
                child.wait()
            );

            let code = status.ok().and_then(|s| s.code());
            let interrupted = lock_or_recover(&active_arc).interrupted;
            if let Some(code) = code {
                turn_span.arg_int("exit_code", i64::from(code));
            }
            turn_span.arg_str(
                "outcome",
                if interrupted { "interrupted" } else { "exited" },
            );
            on_close(code, interrupted).await;
        });
    }

    #[allow(clippy::too_many_arguments)]
    fn spawn_json_lines<FLine, FErrLine, FFinish, Fut>(
        &self,
        tab_id: String,
        msg_arc: Arc<Mutex<ChatMessage>>,
        argv: Vec<String>,
        cwd: String,
        label: String,
        handle_line: FLine,
        mut handle_stderr_line: FErrLine,
        finish: FFinish,
    ) where
        FLine: FnMut(&str) + Send + 'static,
        FErrLine: FnMut(&str) + Send + 'static,
        FFinish: FnOnce(Option<i32>, bool, String, i64) -> Fut + Send + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        let start = now_ms();
        let line_splitter = Arc::new(Mutex::new(BoundedLineSplitter::new(
            MAX_HARNESS_STDOUT_LINE_BYTES,
        )));
        let stderr_buf = Arc::new(Mutex::new(String::new()));
        let handler = Arc::new(Mutex::new(handle_line));
        let label_for_log = label.clone();

        let ls_out = line_splitter.clone();
        let h_out = handler.clone();
        let on_stdout = move |chunk: String| {
            let mut complete_lines = Vec::new();
            {
                let mut ls = ls_out.lock_recovered();
                ls.push_chunk(&chunk, |line| complete_lines.push(line.to_string()));
            }
            let mut h = h_out.lock_recovered();
            for line in complete_lines {
                h(&line);
            }
        };

        let sb_err = stderr_buf.clone();
        let mut err_line_splitter = BoundedLineSplitter::new(MAX_HARNESS_STDERR_LINE_BYTES);
        let on_stderr = move |chunk: String| {
            push_capped_tail(
                &mut sb_err.lock_recovered(),
                &chunk,
                MAX_STDERR_SUMMARY_BYTES,
            );
            err_line_splitter.push_chunk(&chunk, |line| {
                handle_stderr_line(line.trim_end());
            });
        };

        let on_close = move |code: Option<i32>, interrupted: bool| {
            let mut tail_lines = Vec::new();
            let dropped = {
                let mut ls = lock_or_recover(&line_splitter);
                ls.finish(|line| tail_lines.push(line.to_string()));
                ls.dropped_lines()
            };
            if dropped > 0 {
                log_warn(&format!(
                    "Dropped {dropped} oversized stdout line(s) from {label_for_log} (limit {} MiB)",
                    MAX_HARNESS_STDOUT_LINE_BYTES / (1024 * 1024)
                ));
            }
            if !tail_lines.is_empty() {
                let mut h = lock_or_recover(&handler);
                for line in tail_lines {
                    h(&line);
                }
            }
            let stderr = std::mem::take(&mut *lock_or_recover(&stderr_buf));
            finish(code, interrupted, stderr, now_ms() - start)
        };

        self.spawn_process(
            tab_id, msg_arc, argv, cwd, label, on_stdout, on_stderr, on_close,
        );
    }

    // ------------------------------------------------------------------ shell

    fn run_shell_turn(
        &self,
        tab: TabRecord,
        msg_arc: Arc<Mutex<ChatMessage>>,
        command: String,
        cwd: String,
    ) {
        let tab_id = tab.id;
        let start = now_ms();
        self.set_status_detail(&tab_id, &format!("$ {}", truncate(&command, 60)));

        let msg_id = msg_arc.lock_recovered().id.clone();

        let (stdin_tx, stdin_rx) = tokio::sync::watch::channel(StdinState::Pending);
        let mut active_turn = ActiveTurn::new(msg_id, Arc::clone(&msg_arc), "shell".to_string());
        active_turn.stdin_rx = Some(stdin_rx);
        let active_arc = Arc::new(Mutex::new(active_turn));
        self.active
            .lock_recovered()
            .insert(tab_id.clone(), active_arc.clone());

        let runner = self.clone();
        tokio::spawn(async move {
            let _turn_span = trace::async_span("turn", "shell");
            let existing = runner.shell_sessions.lock_recovered().get(&tab_id).cloned();
            let mut reused_entry: Option<ShellSessionEntry> = None;
            if let Some(entry) = existing {
                let alive = {
                    let mut guard = entry.shell.lock().await;
                    guard.is_alive()
                };
                if alive {
                    reused_entry = Some(entry);
                } else {
                    let mut map = runner.shell_sessions.lock_recovered();
                    if map
                        .get(&tab_id)
                        .map(|e| Arc::ptr_eq(&e.shell, &entry.shell))
                        .unwrap_or(false)
                    {
                        map.remove(&tab_id);
                    }
                }
            }

            let entry = match reused_entry {
                Some(e) => e,
                None => match PersistentShell::spawn(&tab_id, &cwd) {
                    Ok(shell) => {
                        let entry = ShellSessionEntry {
                            pid: shell.pid(),
                            session_dir: shell.session_dir().to_path_buf(),
                            shell: Arc::new(tokio::sync::Mutex::new(shell)),
                        };
                        runner
                            .shell_sessions
                            .lock_recovered()
                            .insert(tab_id.clone(), entry.clone());
                        entry
                    }
                    Err(err) => {
                        let _ = stdin_tx.send(StdinState::Closed);
                        {
                            let mut map = runner.active.lock_recovered();
                            if map
                                .get(&tab_id)
                                .map(|a| Arc::ptr_eq(a, &active_arc))
                                .unwrap_or(false)
                            {
                                map.remove(&tab_id);
                            }
                        }
                        runner.finish_turn_with_error(&tab_id, &msg_arc, &err);
                        return;
                    }
                },
            };

            {
                let mut turn = active_arc.lock_recovered();
                turn.pid = Some(entry.pid);
                if let Some(sig) = turn.signal_on_spawn.take() {
                    signal_process_group(entry.pid, sig);
                }
            }

            struct ShellState {
                stderr: String,
                output: ShellOutputTracker,
            }

            let st = Arc::new(Mutex::new(ShellState {
                stderr: String::new(),
                output: ShellOutputTracker::new(MAX_SHELL_OUTPUT_BYTES),
            }));

            let append_text = {
                let runner = runner.clone();
                let tid = tab_id.clone();
                let ma = msg_arc.clone();
                move |state: &mut ShellState, chunk: &str| {
                    if let Some(delta) = state.output.push_chunk(chunk) {
                        runner.emit_delta(&tid, &ma, Some(delta), None, false);
                    }
                }
            };

            let st_out = st.clone();
            let append_out = append_text.clone();
            let on_stdout = move |chunk: String| {
                let mut state = st_out.lock_recovered();
                append_out(&mut state, &chunk);
            };

            let st_err = st.clone();
            let append_err = append_text;
            let on_stderr = move |chunk: String| {
                let mut state = st_err.lock_recovered();
                push_capped_tail(&mut state.stderr, &chunk, MAX_STDERR_SUMMARY_BYTES);
                append_err(&mut state, &chunk);
            };

            let stdin_tx_ready = stdin_tx.clone();
            let outcome = {
                let mut shell = entry.shell.lock().await;
                let res = shell
                    .run_command(
                        &command,
                        move |stdin_handle| {
                            let _ = stdin_tx_ready.send(StdinState::Ready(stdin_handle));
                        },
                        on_stdout,
                        on_stderr,
                    )
                    .await;
                let _ = stdin_tx.send(StdinState::Closed);

                let interrupted = active_arc.lock_recovered().interrupted;
                let drop_session = match &res {
                    Ok(o) => !o.shell_alive || interrupted,
                    Err(_) => true,
                };
                if drop_session {
                    shell.kill_and_cleanup();
                    let mut map = runner.shell_sessions.lock_recovered();
                    if map
                        .get(&tab_id)
                        .map(|e| Arc::ptr_eq(&e.shell, &entry.shell))
                        .unwrap_or(false)
                    {
                        map.remove(&tab_id);
                    }
                }
                res
            };

            let interrupted = active_arc.lock_recovered().interrupted;
            let (stderr, closing_fence) = {
                let mut state = st.lock_recovered();
                (state.stderr.clone(), state.output.close_fence())
            };

            if let Some(fence) = closing_fence {
                runner.emit_delta(&tab_id, &msg_arc, Some(fence.to_string()), None, false);
            }

            match outcome {
                Ok(outcome) => {
                    runner
                        .finalize_turn(
                            &tab_id,
                            &msg_arc,
                            interrupted,
                            outcome.exit_code,
                            &stderr,
                            now_ms() - start,
                            None,
                            outcome.new_cwd,
                            None,
                            Vec::new(),
                            None,
                            None,
                        )
                        .await;
                }
                Err(err) => {
                    {
                        let mut map = runner.active.lock_recovered();
                        if map
                            .get(&tab_id)
                            .map(|a| Arc::ptr_eq(a, &active_arc))
                            .unwrap_or(false)
                        {
                            map.remove(&tab_id);
                        }
                    }
                    runner.finish_turn_with_error(&tab_id, &msg_arc, &err);
                }
            }
        });
    }

    // ------------------------------------------------------------------ agy

    pub(crate) fn tool_use_started(
        &self,
        tab_id: &str,
        msg_arc: &Arc<Mutex<ChatMessage>>,
        tool_starts: &mut HashMap<String, i64>,
        raw_id: Option<&Value>,
        raw_name: Option<&Value>,
        input_obj: Option<&Value>,
    ) {
        let tool_id = raw_id
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| format!("tool_{}", rand_hex(4)));
        let name = raw_name
            .filter(|v| !v.is_null())
            .map(json_scalar_string)
            .unwrap_or_else(|| "Tool".to_string());
        tool_starts.insert(tool_id.clone(), now_ms());
        let summary = summarize_tool_input(input_obj);
        self.running_status(tab_id, &name, &summary);
        self.upsert_tool_call(
            tab_id,
            msg_arc,
            ToolCallItem {
                id: tool_id,
                name,
                input_summary: summary,
                input_json: input_obj.filter(|v| !v.is_null()).map(json_pretty),
                output: None,
                status: "running".to_string(),
                duration_ms: None,
                has_details: false,
            },
        );
    }

    /// Runs one turn of a coding-agent harness: builds its command, spawns it, and feeds each
    /// output line to the harness's parser.
    fn run_harness_turn(
        &self,
        harness: &'static dyn Harness,
        tab: TabRecord,
        msg_arc: Arc<Mutex<ChatMessage>>,
        prompt: String,
        cwd: String,
        permission_mode: String,
    ) {
        let tab_id = tab.id.clone();
        if let Some(model) = tab.model.as_deref().filter(|s| !s.is_empty()) {
            if let Err(err) = validate_model_name(model) {
                self.finish_turn_with_error(&tab_id, &msg_arc, &err);
                return;
            }
        }
        if let Some(sid) = tab
            .session_ref
            .as_ref()
            .filter(|s| s.kind == harness.kind() && !s.value.is_empty())
            .map(|s| s.value.as_str())
        {
            if let Err(err) = validate_session_id(sid) {
                self.finish_turn_with_error(&tab_id, &msg_arc, &err);
                return;
            }
        }
        let Some(binary) = resolve_binary(harness.binary()) else {
            self.finish_turn_with_error(
                &tab_id,
                &msg_arc,
                &format!(
                    "'{}' binary not found in PATH on this VM.",
                    harness.binary()
                ),
            );
            return;
        };
        let prior_session_usage = tab.session_usage.clone();
        let system_prompt_dirty = self.system_prompt_dirty.lock_recovered().remove(&tab_id);
        let prepared = harness.prepare_turn(TurnRequest {
            system_prompt: effective_system_prompt(&tab),
            attachments_dir: existing_attachments_dir(&tab_id),
            tab,
            prompt,
            cwd: cwd.clone(),
            permission_mode,
            system_prompt_dirty,
            prior_session_usage,
        });
        self.set_status_detail(&tab_id, prepared.status);

        let parser = Arc::new(Mutex::new(Some(prepared.parser)));
        let sink = TurnSink::new(self.clone(), tab_id.clone(), msg_arc.clone());
        let parser_line = parser.clone();
        let runner_out = self.clone();
        let tid_out = tab_id.clone();
        let handle_line = move |line: &str| {
            if harness.is_signed_out(OutputStream::Stdout, line) {
                runner_out.stop_for_sign_in(&tid_out);
            }
            if let Some(p) = parser_line.lock_recovered().as_mut() {
                p.handle_line(line, &sink);
            }
        };
        let runner_err = self.clone();
        let tid_err = tab_id.clone();
        let handle_stderr_line = move |line: &str| {
            if harness.is_signed_out(OutputStream::Stderr, line) {
                runner_err.stop_for_sign_in(&tid_err);
            }
        };

        let runner_fin = self.clone();
        let tid_fin = tab_id.clone();
        let msg_fin = msg_arc.clone();
        let finish = move |code: Option<i32>, interrupted: bool, stderr: String, duration: i64| {
            let outcome = lock_or_recover(&parser)
                .take()
                .map(TurnParser::finish)
                .unwrap_or(TurnOutcome {
                    session_ref: None,
                    usage: None,
                    denied: Vec::new(),
                    throughput: None,
                    session_usage: None,
                });
            async move {
                runner_fin
                    .finalize_turn(
                        &tid_fin,
                        &msg_fin,
                        interrupted,
                        code,
                        &stderr,
                        duration,
                        outcome.session_ref,
                        None,
                        outcome.usage,
                        outcome.denied,
                        outcome.throughput,
                        outcome.session_usage,
                    )
                    .await;
            }
        };

        let mut argv = vec![binary];
        argv.extend(prepared.args);
        self.spawn_json_lines(
            tab_id,
            msg_arc,
            argv,
            cwd,
            harness.kind().to_string(),
            handle_line,
            handle_stderr_line,
            finish,
        );
    }
}

#[cfg(test)]
#[path = "runner_pbt_tests.rs"]
mod runner_pbt_tests;

#[cfg(test)]
mod tests {
    use super::*;

    struct ScratchRunner {
        root: PathBuf,
        store: StateStore,
        runner: AgentRunner,
    }

    impl ScratchRunner {
        fn new() -> Self {
            let root =
                std::env::temp_dir().join(format!("agentsterm-runner-test-{}", rand_hex(12)));
            let store = StateStore::open_in(root.clone());
            let runner = AgentRunner::new(store.clone(), Arc::new(|_| {}));
            Self {
                root,
                store,
                runner,
            }
        }
    }

    impl Drop for ScratchRunner {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.root);
        }
    }

    #[tokio::test]
    async fn finalize_turn_records_pure_generation_throughput_not_wall_time() {
        let env = ScratchRunner::new();
        let tab = env
            .store
            .create_tab("claude", None, None, None, Some("claude-test"), None, None)
            .unwrap();
        let tab_id = tab.id.clone();
        let msg = ChatMessage {
            id: "m1".to_string(),
            tab_id: tab_id.clone(),
            role: "assistant".to_string(),
            text: "done".to_string(),
            thinking: Some(String::new()),
            tool_calls: Vec::new(),
            segments: vec![MessageSegment::text("done")],
            denied_actions: Vec::new(),
            permission_mode: None,
            status: "streaming".to_string(),
            error: None,
            usage: None,
            created_at: 1,
            updated_at: 1,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: Some("claude-test".to_string()),
            sign_in_command: None,
        };
        env.store.add_message(&tab_id, msg.clone());
        let msg_arc = Arc::new(Mutex::new(msg));

        // 20 minutes wall time, but only 10 seconds pure LLM generation for 800 tokens = 80 tok/s.
        env.runner
            .finalize_turn(
                &tab_id,
                &msg_arc,
                false,
                Some(0),
                "",
                1_200_000,
                None,
                None,
                Some(UsageStats {
                    input_tokens: Some(10),
                    output_tokens: Some(800),
                    cost_usd: Some(0.1),
                    duration_ms: Some(1_200_000),
                    ..Default::default()
                }),
                Vec::new(),
                Some(GenerationSample {
                    output_tokens: 800,
                    duration_ms: 10_000,
                }),
                None,
            )
            .await;

        let rates = env.store.throughput_rates();
        assert_eq!(rates.len(), 1);
        assert_eq!(rates[0].tokens_per_second, 80.0);
    }

    #[tokio::test]
    async fn claude_session_usage_baseline_persists_across_turns_and_invalidates_on_interrupt() {
        let env = ScratchRunner::new();
        let tab = env
            .store
            .create_tab("claude", None, None, None, Some("sonnet"), None, None)
            .unwrap();
        let tab_id = tab.id.clone();
        let harness = harnesses::get("claude").expect("claude harness");

        let make_msg = |id: &str| ChatMessage {
            id: id.to_string(),
            tab_id: tab_id.clone(),
            role: "assistant".to_string(),
            text: "ok".to_string(),
            thinking: Some(String::new()),
            tool_calls: Vec::new(),
            segments: vec![MessageSegment::text("ok")],
            denied_actions: Vec::new(),
            permission_mode: None,
            status: "streaming".to_string(),
            error: None,
            usage: None,
            created_at: 1,
            updated_at: 1,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: Some("sonnet".to_string()),
            sign_in_command: None,
        };

        // Turn 1: fresh Claude session, cumulative cost $0.01.
        let msg1 = make_msg("m1");
        env.store.add_message(&tab_id, msg1.clone());
        let msg1_arc = Arc::new(Mutex::new(msg1));
        let tab1 = env.store.get_tab(&tab_id).unwrap();
        let mut prepared1 = harness.prepare_turn(TurnRequest {
            prior_session_usage: tab1.session_usage.clone(),
            tab: tab1,
            prompt: "hi".to_string(),
            cwd: "/work".to_string(),
            permission_mode: "full-access".to_string(),
            system_prompt: "SYS".to_string(),
            system_prompt_dirty: false,
            attachments_dir: None,
        });
        let sink1 = TurnSink::new(env.runner.clone(), tab_id.clone(), msg1_arc.clone());
        prepared1.parser.handle_line(
            r#"{"type":"result","session_id":"sess-claude-1","duration_ms":1000,"total_cost_usd":0.01,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":20}}"#,
            &sink1,
        );
        let out1 = prepared1.parser.finish();
        env.runner
            .finalize_turn(
                &tab_id,
                &msg1_arc,
                false,
                Some(0),
                "",
                1000,
                out1.session_ref,
                None,
                out1.usage,
                out1.denied,
                out1.throughput,
                out1.session_usage,
            )
            .await;

        let tab_after_1 = env.store.get_tab(&tab_id).unwrap();
        assert_eq!(
            tab_after_1
                .session_usage
                .as_ref()
                .and_then(|s| s.cost_usd_nanos),
            Some(10_000_000)
        );
        assert!(tab_after_1.session_usage.as_ref().is_some_and(|s| s.valid));

        // Turn 2: resumed Claude session, cumulative cost $0.03 -> per-message $0.02.
        let msg2 = make_msg("m2");
        env.store.add_message(&tab_id, msg2.clone());
        let msg2_arc = Arc::new(Mutex::new(msg2));
        let mut prepared2 = harness.prepare_turn(TurnRequest {
            prior_session_usage: tab_after_1.session_usage.clone(),
            tab: tab_after_1,
            prompt: "next".to_string(),
            cwd: "/work".to_string(),
            permission_mode: "full-access".to_string(),
            system_prompt: "SYS".to_string(),
            system_prompt_dirty: false,
            attachments_dir: None,
        });
        let sink2 = TurnSink::new(env.runner.clone(), tab_id.clone(), msg2_arc.clone());
        prepared2.parser.handle_line(
            r#"{"type":"result","session_id":"sess-claude-1","duration_ms":1500,"total_cost_usd":0.03,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":30}}"#,
            &sink2,
        );
        let out2 = prepared2.parser.finish();
        env.runner
            .finalize_turn(
                &tab_id,
                &msg2_arc,
                false,
                Some(0),
                "",
                1500,
                out2.session_ref,
                None,
                out2.usage,
                out2.denied,
                out2.throughput,
                out2.session_usage,
            )
            .await;

        let messages = env.store.get_messages(&tab_id);
        let u1 = messages[0].usage.as_ref().expect("msg1 usage");
        let u2 = messages[1].usage.as_ref().expect("msg2 usage");
        assert_eq!(u1.cost_usd, Some(0.01));
        assert_eq!(u1.session_cost_usd, Some(0.01));
        assert_eq!(u1.cached_input_tokens, Some(110));
        assert_eq!(u2.cost_usd, Some(0.02));
        assert_eq!(u2.session_cost_usd, Some(0.03));
        assert_eq!(u2.cached_input_tokens, Some(110));

        // Turn 3: interrupted mid-turn invalidates the stored baseline.
        let msg3 = make_msg("m3");
        env.store.add_message(&tab_id, msg3.clone());
        let msg3_arc = Arc::new(Mutex::new(msg3));
        let tab_after_2 = env.store.get_tab(&tab_id).unwrap();
        let prepared3 = harness.prepare_turn(TurnRequest {
            prior_session_usage: tab_after_2.session_usage.clone(),
            tab: tab_after_2,
            prompt: "abort".to_string(),
            cwd: "/work".to_string(),
            permission_mode: "full-access".to_string(),
            system_prompt: "SYS".to_string(),
            system_prompt_dirty: false,
            attachments_dir: None,
        });
        let out3 = prepared3.parser.finish();
        env.runner
            .finalize_turn(
                &tab_id,
                &msg3_arc,
                true,
                None,
                "",
                400,
                out3.session_ref,
                None,
                out3.usage,
                out3.denied,
                out3.throughput,
                out3.session_usage,
            )
            .await;
        let tab_after_3 = env.store.get_tab(&tab_id).unwrap();
        assert!(!tab_after_3.session_usage.as_ref().expect("baseline").valid);
    }

    #[tokio::test]
    async fn signed_out_turn_is_stopped_and_offers_the_sign_in_command() {
        let env = ScratchRunner::new();
        let tab = env
            .store
            .create_tab("agy", None, None, None, None, None, None)
            .unwrap();
        let tab_id = tab.id.clone();
        let msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
        env.store.add_message(&tab_id, msg.clone());
        let msg_arc = Arc::new(Mutex::new(msg.clone()));
        let turn = Arc::new(Mutex::new(ActiveTurn::new(
            msg.id.clone(),
            msg_arc.clone(),
            "agy".to_string(),
        )));
        env.runner
            .active
            .lock_recovered()
            .insert(tab_id.clone(), turn.clone());

        env.runner.stop_for_sign_in(&tab_id);
        {
            let t = turn.lock_recovered();
            assert!(t.sign_in_required);
            // No process yet: the stop is delivered as soon as it spawns.
            assert_eq!(t.signal_on_spawn, Some(libc::SIGTERM));
        }

        let stderr = "Authentication required. Please visit the URL to log in:\n  https://accounts.google.com/o/oauth2/auth?long";
        env.runner
            .finalize_turn(
                &tab_id,
                &msg_arc,
                false,
                None,
                stderr,
                500,
                None,
                None,
                None,
                Vec::new(),
                None,
                None,
            )
            .await;

        let stored = env.store.get_messages(&tab_id);
        let last = stored.last().unwrap();
        assert_eq!(last.status, "error");
        assert_eq!(
            last.error.as_deref(),
            Some("Antigravity is not signed in on this VM.")
        );
        assert_eq!(last.sign_in_command.as_deref(), Some("agy"));
        let tab = env.store.get_tab(&tab_id).unwrap();
        assert_eq!(tab.status, "blocked");
        assert_eq!(tab.status_detail.as_deref(), Some("Sign-in required"));
    }

    #[test]
    fn push_capped_tail_bounds_bytes_and_preserves_utf8_boundaries() {
        let mut buf = String::new();
        push_capped_tail(&mut buf, "abcdef", 4);
        assert_eq!(buf, "cdef");

        push_capped_tail(&mut buf, "gh", 4);
        assert_eq!(buf, "efgh");

        // Multi-byte UTF-8: each 'é' is 2 bytes; cap of 3 bytes must keep only the last 'é' (2 bytes).
        buf.clear();
        push_capped_tail(&mut buf, "ééé", 3);
        assert_eq!(buf, "é");

        // Appending across boundary also keeps valid UTF-8.
        buf = "aé".to_string(); // 3 bytes
        push_capped_tail(&mut buf, "bc", 3); // total 5 bytes -> drop >= 2 bytes (drops 'a' + 'é')
        assert_eq!(buf, "bc");
    }

    #[test]
    fn bounded_line_splitter_discards_oversized_lines_and_resyncs() {
        let mut splitter = BoundedLineSplitter::new(8);
        let mut lines = Vec::new();
        splitter.push_chunk("ok1\r\n0123456789abcdef\nok2\n", |l| {
            lines.push(l.to_string())
        });
        assert_eq!(lines, vec!["ok1", "ok2"]);
        assert_eq!(splitter.dropped_lines(), 1);

        // Oversized line split across chunks should discard until '\n' then recover cleanly.
        lines.clear();
        splitter.push_chunk("12345", |l| lines.push(l.to_string()));
        splitter.push_chunk("67890", |l| lines.push(l.to_string()));
        splitter.push_chunk("still-too-long\nafter\ntail", |l| lines.push(l.to_string()));
        splitter.finish(|l| lines.push(l.to_string()));
        assert_eq!(lines, vec!["after", "tail"]);
        assert_eq!(splitter.dropped_lines(), 2);
    }

    #[test]
    fn shell_output_tracker_truncates_cleanly_with_utf8_boundary_and_notice() {
        let mut tracker = ShellOutputTracker::new(1024);
        let first = tracker.push_chunk("hello\n").unwrap();
        assert_eq!(first, "```text\nhello\n");

        // Push a chunk that crosses the 1024-byte cap with a 3-byte char straddling the cut.
        let mut big = "a".repeat(1017); // 6 + 1017 = 1023 bytes
        big.push('€'); // 3 bytes -> straddles 1024
        big.push_str("trailing");
        let truncated = tracker.push_chunk(&big).unwrap();
        assert!(truncated.starts_with(&"a".repeat(1017)));
        assert!(!truncated.contains('€'));
        assert!(truncated.contains("\n```\n\n*Output truncated at 1 KiB."));

        // Subsequent chunks are ignored and close_fence is a no-op since fence is already closed.
        assert!(tracker.push_chunk("more output").is_none());
        assert!(tracker.close_fence().is_none());
    }

    #[test]
    fn model_command_rejects_invalid_model_names_and_accepts_valid_ones() {
        let env = ScratchRunner::new();
        let tab = env
            .store
            .create_tab("claude", None, None, None, Some("sonnet"), None, None)
            .unwrap();
        let tab_id = tab.id.clone();

        for bad in [
            "/model --dangerously-skip-permissions",
            "/model -m",
            "/model opus --extra",
            "/model opus\0bad",
        ] {
            let current = env.store.get_tab(&tab_id).unwrap();
            let resp = env.runner.start_turn(&current, bad, None, &[], &[]);
            match resp {
                SendMessageResponse::Immediate {
                    assistant_message, ..
                } => {
                    assert!(
                        assistant_message.text.contains("Invalid model name"),
                        "expected validation error for {bad:?}, got: {}",
                        assistant_message.text
                    );
                }
                other => panic!("unexpected response for {bad:?}: {other:?}"),
            }
            assert_eq!(
                env.store.get_tab(&tab_id).unwrap().model.as_deref(),
                Some("sonnet"),
                "invalid /model must not modify tab.model"
            );
        }

        let current = env.store.get_tab(&tab_id).unwrap();
        let _ = env
            .runner
            .start_turn(&current, "/model claude-opus-5-5[1m]", None, &[], &[]);
        assert_eq!(
            env.store.get_tab(&tab_id).unwrap().model.as_deref(),
            Some("claude-opus-5-5[1m]")
        );
    }

    #[test]
    fn persist_session_ref_rejects_invalid_session_ids() {
        let env = ScratchRunner::new();
        let tab = env
            .store
            .create_tab("codex", None, None, None, None, None, None)
            .unwrap();
        let tab_id = tab.id.clone();
        let mut current = None;

        for bad in ["", "--last", "-x", "bad id", "bad\nid", "bad\0id"] {
            env.runner
                .persist_session_ref(&tab_id, &mut current, "codex", bad);
            assert!(
                current.is_none(),
                "invalid session ID {bad:?} must not be accepted"
            );
            assert!(env.store.get_tab(&tab_id).unwrap().session_ref.is_none());
        }

        env.runner
            .persist_session_ref(&tab_id, &mut current, "codex", "thread-1234");
        assert_eq!(
            current.as_ref().map(|s| s.value.as_str()),
            Some("thread-1234")
        );
        assert_eq!(
            env.store
                .get_tab(&tab_id)
                .unwrap()
                .session_ref
                .as_ref()
                .map(|s| s.value.as_str()),
            Some("thread-1234")
        );
    }

    #[test]
    fn run_harness_turn_rejects_invalid_persisted_model_and_session_id() {
        let env = ScratchRunner::new();
        let tab = env
            .store
            .create_tab("claude", None, None, None, None, None, None)
            .unwrap();
        let tab_id = tab.id.clone();

        // Simulate a tampered/legacy persisted tab with a dash-prefixed model name.
        let bad_model_tab = env
            .store
            .update_tab(
                &tab_id,
                TabPatch {
                    model: Some(Some("--dangerously-skip-permissions".to_string())),
                    ..Default::default()
                },
            )
            .unwrap();
        let msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
        env.store.add_message(&tab_id, msg.clone());
        let msg_arc = Arc::new(Mutex::new(msg));
        env.runner.run_harness_turn(
            harnesses::get("claude").unwrap(),
            bad_model_tab,
            msg_arc.clone(),
            "hi".to_string(),
            env.root.to_string_lossy().into_owned(),
            "plan".to_string(),
        );
        assert_eq!(msg_arc.lock_recovered().status, "error");
        assert!(msg_arc
            .lock_recovered()
            .error
            .as_deref()
            .unwrap_or("")
            .contains("Invalid model name"));
        assert!(!env.runner.is_running(&tab_id));

        // Simulate a tampered/legacy persisted tab with a dash-prefixed session ID.
        let bad_session_tab = env
            .store
            .update_tab(
                &tab_id,
                TabPatch {
                    model: Some(None),
                    session_ref: Some(Some(AgentSessionRef {
                        kind: "claude".to_string(),
                        value: "--resume-inject".to_string(),
                    })),
                    ..Default::default()
                },
            )
            .unwrap();
        let msg2 = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 2);
        env.store.add_message(&tab_id, msg2.clone());
        let msg2_arc = Arc::new(Mutex::new(msg2));
        env.runner.run_harness_turn(
            harnesses::get("claude").unwrap(),
            bad_session_tab,
            msg2_arc.clone(),
            "hi".to_string(),
            env.root.to_string_lossy().into_owned(),
            "plan".to_string(),
        );
        assert_eq!(msg2_arc.lock_recovered().status, "error");
        assert!(msg2_arc
            .lock_recovered()
            .error
            .as_deref()
            .unwrap_or("")
            .contains("Invalid session ID"));
        assert!(!env.runner.is_running(&tab_id));
    }
}
