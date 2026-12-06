mod stream;

use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::future::Future;
use std::path::PathBuf;
use std::process::Stdio;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::io::unix::AsyncFd;
use tokio::io::{AsyncRead, AsyncReadExt, Interest};
use tokio::process::Command;

use crate::content::attachments::{
    attachments_label, prompt_with_attachments, remove_attachment_files_async,
};
use crate::content::skills::{merge_queued_skills, prompt_with_skills, skill_summaries};
use crate::harnesses::turn::{
    validate_model_name, validate_session_id, GenerationSample, SessionUsageBaseline, TurnOutcome,
    TurnParser, TurnRequest, TurnSink,
};
use crate::harnesses::{self, Harness, OutputStream};
use crate::protocol::{
    AgentSessionRef, ChatMessage, DeniedAction, MessageAttachment, MessageSegment,
    MessageSkillInput, QueuedMessage, SendMessageResponse, TabPatch, TabRecord, ToolCallItem,
    UsageStats, WsServerEvent,
};
use crate::pty::open_pidfd;
use crate::pty::shell::{signal_process_group, PersistentShell, StdinState};
use crate::store::{
    apply_message_delta, apply_tool_call_upsert, validate_working_dir, validate_working_dir_async,
    EnqueueMessageError, StateStore, TabStatusUpdate, RESTART_INTERRUPTED_REASON,
};
use crate::sys::config::{enriched_path, home_dir, resolve_binary};
use crate::sys::log::{log_error, log_info, log_warn};
use crate::sys::trace;
use crate::sys::util::{
    is_task_finished_response, json_pretty, json_scalar_string, lock_or_recover, now_ms,
    pad_first_prompt_for_task_summary, rand_hex, summarize_task_prompt, summarize_tool_input,
    truncate, MutexExt, TaskSummaryStreamFilter, WorkDoneStreamFilter,
};

pub type BroadcastFn = Arc<dyn Fn(WsServerEvent) + Send + Sync>;

use stream::{effective_system_prompt, existing_attachments_dir, model_cmd_re, model_reset_re};
pub(crate) use stream::{
    push_capped_tail, BoundedLineSplitter, ShellOutputTracker, MAX_HARNESS_STDERR_LINE_BYTES,
    MAX_HARNESS_STDOUT_LINE_BYTES, MAX_SHELL_OUTPUT_BYTES, MAX_STDERR_SUMMARY_BYTES,
};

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
            if pid > 1 {
                signal_process_group(pid, sig);
            }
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

/// Per-tab minimum interval between progress-only `tab_status` broadcasts (≤ 2/s per tab).
pub(crate) const STATUS_DETAIL_THROTTLE: Duration = Duration::from_millis(500);

#[derive(Default)]
struct StatusDetailSlot {
    last_emitted: Option<Instant>,
    pending: Option<TabStatusUpdate>,
    generation: u64,
    timer: Option<tokio::task::JoinHandle<()>>,
}

#[derive(Clone)]
pub struct AgentRunner {
    store: StateStore,
    broadcast: BroadcastFn,
    active: Arc<Mutex<HashMap<String, Arc<Mutex<ActiveTurn>>>>>,
    shell_sessions: Arc<Mutex<HashMap<String, ShellSessionEntry>>>,
    system_prompt_dirty: Arc<Mutex<HashSet<String>>>,
    summary_filters: Arc<Mutex<HashMap<String, TaskSummaryStreamFilter>>>,
    done_filters: Arc<Mutex<HashMap<String, WorkDoneStreamFilter>>>,
    status_throttle: Arc<Mutex<HashMap<String, StatusDetailSlot>>>,
    status_detail_throttle: Duration,
    shutting_down: Arc<AtomicBool>,
    on_idle: Arc<Mutex<Option<OnIdleFn>>>,
}

impl AgentRunner {
    pub fn new(store: StateStore, broadcast: BroadcastFn) -> Self {
        Self::new_with_status_throttle(store, broadcast, STATUS_DETAIL_THROTTLE)
    }

    pub(crate) fn new_with_status_throttle(
        store: StateStore,
        broadcast: BroadcastFn,
        status_detail_throttle: Duration,
    ) -> Self {
        Self {
            store,
            broadcast,
            active: Arc::new(Mutex::new(HashMap::new())),
            shell_sessions: Arc::new(Mutex::new(HashMap::new())),
            system_prompt_dirty: Arc::new(Mutex::new(HashSet::new())),
            summary_filters: Arc::new(Mutex::new(HashMap::new())),
            done_filters: Arc::new(Mutex::new(HashMap::new())),
            status_throttle: Arc::new(Mutex::new(HashMap::new())),
            status_detail_throttle,
            shutting_down: Arc::new(AtomicBool::new(false)),
            on_idle: Arc::new(Mutex::new(None)),
        }
    }

    pub(crate) fn clear_pending_status_detail(&self, tab_id: &str, remove_slot: bool) {
        let mut map = self.status_throttle.lock_recovered();
        if remove_slot {
            if let Some(mut slot) = map.remove(tab_id) {
                slot.generation = slot.generation.wrapping_add(1);
                if let Some(handle) = slot.timer.take() {
                    handle.abort();
                }
            }
        } else if let Some(slot) = map.get_mut(tab_id) {
            slot.generation = slot.generation.wrapping_add(1);
            slot.pending = None;
            if let Some(handle) = slot.timer.take() {
                handle.abort();
            }
            slot.last_emitted = None;
        }
    }

    fn broadcast_tab_updated(&self, tab: TabRecord, remove_status_slot: bool) {
        self.clear_pending_status_detail(&tab.id, remove_status_slot);
        (self.broadcast)(WsServerEvent::TabUpdated { tab });
    }

    fn broadcast_tab_status(&self, update: TabStatusUpdate) {
        (self.broadcast)(WsServerEvent::TabStatus {
            tab_id: update.tab_id,
            status: update.status,
            status_detail: update.status_detail,
            updated_at: update.updated_at,
        });
    }

    pub fn set_on_idle(&self, cb: Arc<dyn Fn() + Send + Sync>) {
        *self.on_idle.lock_recovered() = Some(cb);
    }

    pub fn active_tab_ids(&self) -> Vec<String> {
        let mut ids: Vec<String> = self.active.lock_recovered().keys().cloned().collect();
        ids.sort();
        ids
    }

    /// Returns the number of currently active turns without cloning or sorting tab IDs.
    pub fn active_turn_count(&self) -> usize {
        self.active.lock_recovered().len()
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

    pub async fn reset_shell_session(&self, tab_id: &str) {
        let entry = self.shell_sessions.lock_recovered().remove(tab_id);
        if let Some(entry) = entry {
            if let Ok(mut shell) = entry.shell.try_lock() {
                shell.kill_and_cleanup_async().await;
            } else {
                signal_process_group(entry.pid, libc::SIGKILL);
                let session_dir = entry.session_dir;
                let _ = tokio::task::spawn_blocking(move || {
                    let _ = fs::remove_dir_all(&session_dir);
                })
                .await;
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
        self.broadcast_tab_updated(updated_tab.clone(), false);
        Ok(SendMessageResponse::Queued {
            queued: true,
            queued_message: Box::new(queued_item),
            tab: Box::new(updated_tab),
        })
    }

    pub async fn remove_queued_message(&self, tab_id: &str, queued_id: &str) -> Option<TabRecord> {
        // Capture attachments before removing so files of a message that will never be sent
        // are deleted off the Tokio worker thread only if the store removal succeeds.
        let attachments = self
            .store
            .get_tab(tab_id)
            .and_then(|tab| {
                tab.queued_messages
                    .into_iter()
                    .find(|m| m.id == queued_id)
                    .map(|m| m.attachments)
            })
            .unwrap_or_default();
        let updated = self.store.remove_queued_message(tab_id, queued_id)?;
        remove_attachment_files_async(tab_id.to_string(), attachments).await;
        self.broadcast_tab_updated(updated.clone(), false);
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
                self.broadcast_tab_updated(updated_tab.clone(), false);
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
            self.broadcast_tab_updated(updated_tab, false);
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
                self.broadcast_tab_updated(idle, true);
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
        self.clear_pending_status_detail(tab_id, false);
        if let Some(update) =
            self.store
                .set_tab_status_and_detail(tab_id, "working", Some(detail.to_string()))
        {
            self.broadcast_tab_status(update);
        }
        Ok(true)
    }

    pub async fn kill_if_running(&self, tab_id: &str) {
        self.clear_pending_status_detail(tab_id, true);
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
        self.reset_shell_session(tab_id).await;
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
            assistant_message.model = tab.model.clone().or_else(|| {
                crate::harnesses::models::get_cached_agent_models(&agent).default_model
            });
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
            self.broadcast_tab_updated(wt, false);
        }

        let raw_cwd = if !tab.cwd.trim().is_empty() {
            tab.cwd.trim().to_string()
        } else {
            home_dir().to_string_lossy().to_string()
        };

        let msg_id = assistant_message.id.clone();
        let msg_arc = Arc::new(Mutex::new(assistant_message));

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
            "Turn started tab={tab_id} msg={msg_id} agent={agent} model={:?} cwd={raw_cwd}",
            tab.model.as_deref()
        ));

        match agent.as_str() {
            "shell" => self.run_shell_turn(tab.clone(), msg_arc, prompt_text.to_string(), raw_cwd),
            other => match harnesses::get(other) {
                Some(harness) => self.run_harness_turn(
                    harness,
                    tab.clone(),
                    msg_arc,
                    cli_prompt,
                    raw_cwd,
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
                None,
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
            (None, err)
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
            self.broadcast_tab_updated(ut, true);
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
            self.broadcast_tab_updated(updated_tab, false);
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
                                self.broadcast_tab_updated(updated_tab, false);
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
        let updated_at = now_ms();
        let wire_summary = tool_call.to_wire_summary();
        let msg_id = {
            let mut m = msg_arc.lock_recovered();
            let msg_id = m.id.clone();
            apply_tool_call_upsert(&mut m, tool_call.clone(), updated_at);
            msg_id
        };
        if !self
            .store
            .upsert_tool_call(tab_id, &msg_id, tool_call, updated_at)
        {
            let snapshot = msg_arc.lock_recovered().clone();
            self.store.replace_message(tab_id, snapshot);
        }
        (self.broadcast)(WsServerEvent::ToolUpdate {
            tab_id: tab_id.to_string(),
            message_id: msg_id,
            tool_call: wire_summary,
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
        let Some(update) = self
            .store
            .set_tab_status_detail(tab_id, Some(detail.to_string()))
        else {
            return;
        };
        if self.status_detail_throttle.is_zero() {
            self.broadcast_tab_status(update);
            return;
        }
        let immediate = {
            let mut map = self.status_throttle.lock_recovered();
            let slot = map.entry(tab_id.to_string()).or_default();
            let now = Instant::now();
            let remaining = slot
                .last_emitted
                .and_then(|last| {
                    self.status_detail_throttle
                        .checked_sub(now.saturating_duration_since(last))
                })
                .filter(|d| !d.is_zero());
            if let Some(wait) = remaining {
                slot.pending = Some(update);
                if slot.timer.is_none() {
                    if let Ok(handle) = tokio::runtime::Handle::try_current() {
                        let generation = slot.generation;
                        let throttle_map = Arc::clone(&self.status_throttle);
                        let broadcast = Arc::clone(&self.broadcast);
                        let tid = tab_id.to_string();
                        slot.timer = Some(handle.spawn(async move {
                            tokio::time::sleep(wait).await;
                            let to_send = {
                                let mut map = throttle_map.lock_recovered();
                                match map.get_mut(&tid) {
                                    Some(s) if s.generation == generation => {
                                        s.timer = None;
                                        let pending = s.pending.take();
                                        if pending.is_some() {
                                            s.last_emitted = Some(Instant::now());
                                        }
                                        pending
                                    }
                                    _ => None,
                                }
                            };
                            if let Some(ev) = to_send {
                                (broadcast)(WsServerEvent::TabStatus {
                                    tab_id: ev.tab_id,
                                    status: ev.status,
                                    status_detail: ev.status_detail,
                                    updated_at: ev.updated_at,
                                });
                            }
                        }));
                        None
                    } else {
                        // Sync test without a Tokio runtime: deliver immediately.
                        slot.last_emitted = Some(now);
                        slot.pending.take()
                    }
                } else {
                    None
                }
            } else {
                if let Some(handle) = slot.timer.take() {
                    handle.abort();
                }
                slot.pending = None;
                slot.generation = slot.generation.wrapping_add(1);
                slot.last_emitted = Some(now);
                Some(update)
            }
        };
        if let Some(ev) = immediate {
            self.broadcast_tab_status(ev);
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
            self.broadcast_tab_updated(ut, true);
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
            self.broadcast_tab_updated(ut.clone(), true);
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
    async fn run_spawned_process<FOut, FErr, FClose, Fut>(
        &self,
        tab_id: String,
        active_arc: Arc<Mutex<ActiveTurn>>,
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
        let runner = self.clone();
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
                active_arc.lock_recovered().cancel_escalation();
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
        // Open a pidfd before waiting so we can observe child exit, cancel escalation, and sweep
        // any surviving interrupted grandchildren BEFORE `child.wait()` reaps and releases the PID.
        let pidfd_wait = child_pid.and_then(open_pidfd).and_then(|fd| {
            // SAFETY: `fd` is an `OwnedFd` kept alive by the `AsyncFd` until dropped.
            unsafe { AsyncFd::register_with_interest(fd, Interest::READABLE) }.ok()
        });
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
                                        let valid = String::from_utf8_lossy(&pending[..valid_len])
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

        let wait_active = Arc::clone(&active_arc);
        let wait_child = async move {
            if let Some(pidfd_async) = pidfd_wait {
                let _ = pidfd_async.readable().await;
                let (interrupted, pid) = {
                    let mut turn = wait_active.lock_recovered();
                    turn.cancel_escalation();
                    (turn.interrupted, turn.pid.take())
                };
                if interrupted {
                    if let Some(p) = pid {
                        // Sweep any surviving grandchildren in the child's process group before
                        // `child.wait()` reaps and frees the leader PID.
                        signal_process_group(p, libc::SIGKILL);
                    }
                }
                child.wait().await
            } else {
                let status = child.wait().await;
                let mut turn = wait_active.lock_recovered();
                turn.cancel_escalation();
                turn.pid = None;
                status
            }
        };

        let (_, _, status) = tokio::join!(
            pump_utf8(stdout, on_stdout),
            pump_utf8(stderr, on_stderr),
            wait_child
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
    }

    #[allow(clippy::too_many_arguments)]
    async fn run_json_lines<FLine, FErrLine, FFinish, Fut>(
        &self,
        tab_id: String,
        active_arc: Arc<Mutex<ActiveTurn>>,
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

        self.run_spawned_process(
            tab_id, active_arc, msg_arc, argv, cwd, label, on_stdout, on_stderr, on_close,
        )
        .await;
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
            let cwd = match validate_working_dir_async(cwd).await {
                Ok(valid) => valid,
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
            };
            if !runner
                .active
                .lock_recovered()
                .get(&tab_id)
                .is_some_and(|a| Arc::ptr_eq(a, &active_arc))
            {
                let _ = stdin_tx.send(StdinState::Closed);
                return;
            }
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
                None => match PersistentShell::spawn_async(tab_id.clone(), cwd.clone()).await {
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
            let active_for_interrupt = Arc::clone(&active_arc);
            let active_for_reap = Arc::clone(&active_arc);
            let outcome = {
                let mut shell = entry.shell.lock().await;
                let res = shell
                    .run_command_with_hooks(
                        &command,
                        move |stdin_handle| {
                            let _ = stdin_tx_ready.send(StdinState::Ready(stdin_handle));
                        },
                        on_stdout,
                        on_stderr,
                        move || active_for_interrupt.lock_recovered().interrupted,
                        move || {
                            let mut turn = active_for_reap.lock_recovered();
                            turn.cancel_escalation();
                            turn.pid = None;
                        },
                    )
                    .await;
                let _ = stdin_tx.send(StdinState::Closed);

                let interrupted = active_arc.lock_recovered().interrupted;
                let drop_session = match &res {
                    Ok(o) => !o.shell_alive || interrupted,
                    Err(_) => true,
                };
                if drop_session {
                    shell.kill_and_cleanup_async().await;
                    let mut map = runner.shell_sessions.lock_recovered();
                    if map
                        .get(&tab_id)
                        .map(|e| Arc::ptr_eq(&e.shell, &entry.shell))
                        .unwrap_or(false)
                    {
                        map.remove(&tab_id);
                    }
                }
                {
                    let mut turn = active_arc.lock_recovered();
                    turn.cancel_escalation();
                    turn.pid = None;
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
        let msg_id = msg_arc.lock_recovered().id.clone();
        let active_arc = Arc::new(Mutex::new(ActiveTurn::new(
            msg_id,
            Arc::clone(&msg_arc),
            harness.kind().to_string(),
        )));
        self.active
            .lock_recovered()
            .insert(tab_id.clone(), active_arc.clone());

        let runner = self.clone();
        tokio::spawn(async move {
            let bin_name = harness.binary();
            let raw_cwd = cwd;
            let tid_probe = tab_id.clone();
            let probed = tokio::task::spawn_blocking(move || {
                (
                    validate_working_dir(&raw_cwd),
                    resolve_binary(bin_name),
                    existing_attachments_dir(&tid_probe),
                )
            })
            .await;

            let (cwd_res, binary_opt, attachments_dir) = match probed {
                Ok(res) => res,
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
                        &format!("Failed to prepare {}: {err}", harness.kind()),
                    );
                    return;
                }
            };

            if !runner
                .active
                .lock_recovered()
                .get(&tab_id)
                .is_some_and(|a| Arc::ptr_eq(a, &active_arc))
            {
                return;
            }
            if active_arc.lock_recovered().interrupted {
                runner
                    .finalize_turn(
                        &tab_id,
                        &msg_arc,
                        true,
                        None,
                        "",
                        0,
                        None,
                        None,
                        None,
                        Vec::new(),
                        None,
                        None,
                    )
                    .await;
                return;
            }

            let cwd = match cwd_res {
                Ok(valid) => valid,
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
                    return;
                }
            };

            let Some(binary) = binary_opt else {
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
                    &format!(
                        "'{}' binary not found in PATH on this VM.",
                        harness.binary()
                    ),
                );
                return;
            };

            let prior_session_usage = tab.session_usage.clone();
            let system_prompt_dirty = runner.system_prompt_dirty.lock_recovered().remove(&tab_id);
            let prepared = harness.prepare_turn(TurnRequest {
                system_prompt: effective_system_prompt(&tab),
                attachments_dir,
                tab,
                prompt,
                cwd: cwd.clone(),
                permission_mode,
                system_prompt_dirty,
                prior_session_usage,
            });
            runner.set_status_detail(&tab_id, prepared.status);

            let parser = Arc::new(Mutex::new(Some(prepared.parser)));
            let sink = TurnSink::new(runner.clone(), tab_id.clone(), msg_arc.clone());
            let parser_line = parser.clone();
            let runner_out = runner.clone();
            let tid_out = tab_id.clone();
            let handle_line = move |line: &str| {
                if harness.is_signed_out(OutputStream::Stdout, line) {
                    runner_out.stop_for_sign_in(&tid_out);
                }
                if let Some(p) = parser_line.lock_recovered().as_mut() {
                    p.handle_line(line, &sink);
                }
            };
            let runner_err = runner.clone();
            let tid_err = tab_id.clone();
            let handle_stderr_line = move |line: &str| {
                if harness.is_signed_out(OutputStream::Stderr, line) {
                    runner_err.stop_for_sign_in(&tid_err);
                }
            };

            let runner_fin = runner.clone();
            let tid_fin = tab_id.clone();
            let msg_fin = msg_arc.clone();
            let finish =
                move |code: Option<i32>, interrupted: bool, stderr: String, duration: i64| {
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
            runner
                .run_json_lines(
                    tab_id,
                    active_arc,
                    msg_arc,
                    argv,
                    cwd,
                    harness.kind().to_string(),
                    handle_line,
                    handle_stderr_line,
                    finish,
                )
                .await;
        });
    }
}

#[cfg(test)]
mod pbt_tests;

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
        assert!(last.error.is_some());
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

    #[tokio::test]
    async fn active_turn_count_tracks_active_turns() {
        let env = ScratchRunner::new();
        assert_eq!(env.runner.active_turn_count(), 0);
        let tab = env
            .store
            .create_tab("claude", None, None, None, None, None, None)
            .unwrap();
        let msg = AgentRunner::new_message(&tab.id, "assistant", "", "streaming", 1);
        let turn = Arc::new(Mutex::new(ActiveTurn::new(
            msg.id.clone(),
            Arc::new(Mutex::new(msg)),
            "claude".to_string(),
        )));
        env.runner
            .active
            .lock_recovered()
            .insert(tab.id.clone(), turn);
        assert_eq!(env.runner.active_turn_count(), 1);
        assert_eq!(
            env.runner.active_turn_count(),
            env.runner.active_tab_ids().len()
        );
        env.runner.kill_if_running(&tab.id).await;
        assert_eq!(env.runner.active_turn_count(), 0);
    }

    #[tokio::test]
    async fn set_status_detail_emits_lightweight_tab_status_dedups_coalesces_and_skips_index_writes(
    ) {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let root = std::env::temp_dir().join(format!("agentsterm-status-test-{}", rand_hex(12)));
        fs::create_dir_all(&root).unwrap();
        let index_writes = Arc::new(AtomicUsize::new(0));
        let iw = Arc::clone(&index_writes);
        let store = StateStore::open_with_writer(root.clone(), move |path, _bytes, _mode| {
            if path.file_name().and_then(|n| n.to_str()) == Some("tabs.jsonl") {
                iw.fetch_add(1, Ordering::SeqCst);
            }
            Ok(())
        });

        let events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
        let ev_sink = Arc::clone(&events);
        let runner = AgentRunner::new_with_status_throttle(
            store.clone(),
            Arc::new(move |ev| ev_sink.lock_recovered().push(ev)),
            Duration::from_millis(60),
        );

        let long_prompt = "x".repeat(1500);
        let tab = store
            .create_tab(
                "agy",
                Some("Busy Tab"),
                Some(&root.to_string_lossy()),
                Some("full-access"),
                Some("gemini-4-neon-high"),
                Some(&long_prompt),
                None,
            )
            .unwrap();
        let _ = store.update_tab(
            &tab.id,
            TabPatch {
                status: Some("working".to_string()),
                ..Default::default()
            },
        );
        store.save_now().unwrap();
        index_writes.store(0, Ordering::SeqCst);
        events.lock_recovered().clear();

        // 1. Leading edge emits immediately as lightweight TabStatus (no systemPrompt).
        runner.set_status_detail(&tab.id, "Running read_file: a.rs");
        {
            let captured = events.lock_recovered();
            assert_eq!(captured.len(), 1);
            let raw = serde_json::to_string(&captured[0]).unwrap();
            assert!(
                raw.contains("\"type\":\"tab_status\""),
                "expected tab_status frame, got {raw}"
            );
            assert!(
                !raw.contains(&long_prompt),
                "tab_status must not serialize systemPrompt"
            );
            assert!(
                raw.len() < 256,
                "tab_status frame too large: {}B",
                raw.len()
            );
        }

        // 2. Duplicate detail is a no-op (0 new frames).
        runner.set_status_detail(&tab.id, "Running read_file: a.rs");
        assert_eq!(events.lock_recovered().len(), 1);

        // 3. Burst within the 60ms throttle window coalesces to a single trailing TabStatus with
        //    the latest detail (in-memory store still reflects the latest detail immediately).
        runner.set_status_detail(&tab.id, "Running edit_file: b.rs");
        runner.set_status_detail(&tab.id, "Running edit_file: c.rs");
        runner.set_status_detail(&tab.id, "Running cargo test");
        assert_eq!(
            store.get_tab(&tab.id).unwrap().status_detail.as_deref(),
            Some("Running cargo test")
        );
        assert_eq!(
            events.lock_recovered().len(),
            1,
            "burst within throttle window should defer trailing emit"
        );

        tokio::time::sleep(Duration::from_millis(120)).await;
        {
            let captured = events.lock_recovered();
            assert_eq!(
                captured.len(),
                2,
                "expected exactly 1 trailing coalesced TabStatus, got {captured:?}"
            );
            match &captured[1] {
                WsServerEvent::TabStatus {
                    tab_id,
                    status,
                    status_detail,
                    ..
                } => {
                    assert_eq!(tab_id, &tab.id);
                    assert_eq!(status, "working");
                    assert_eq!(status_detail.as_deref(), Some("Running cargo test"));
                }
                other => panic!("expected TabStatus, got {other:?}"),
            }
        }

        // 4. Ephemeral status_detail updates never dirtied tabs.jsonl on disk.
        store.save_now().unwrap();
        assert_eq!(
            index_writes.load(Ordering::SeqCst),
            0,
            "status_detail-only updates must not rewrite tabs.jsonl"
        );

        // 5. Structural TabUpdated cancels any pending trailing TabStatus so a stale "working"
        //    status can never arrive after the tab transitions to "idle".
        tokio::time::sleep(Duration::from_millis(80)).await;
        events.lock_recovered().clear();
        runner.set_status_detail(&tab.id, "Step 1");
        runner.set_status_detail(&tab.id, "Step 2 (pending trailing)");
        assert_eq!(events.lock_recovered().len(), 1);

        let done_tab = store
            .update_tab(
                &tab.id,
                TabPatch {
                    status: Some("idle".to_string()),
                    status_detail: Some(None),
                    ..Default::default()
                },
            )
            .unwrap();
        runner.broadcast_tab_updated(done_tab, true);

        tokio::time::sleep(Duration::from_millis(120)).await;
        {
            let captured = events.lock_recovered();
            assert_eq!(
                captured.len(),
                2,
                "pending trailing TabStatus must be cancelled by structural TabUpdated: {captured:?}"
            );
            assert!(matches!(
                &captured[1],
                WsServerEvent::TabUpdated { tab } if tab.status == "idle" && tab.status_detail.is_none()
            ));
        }

        let _ = fs::remove_dir_all(&root);
    }

    #[tokio::test]
    async fn run_spawned_process_cancels_escalation_when_child_exits_before_stdio_eof() {
        use std::sync::atomic::{AtomicBool, Ordering};

        let env = ScratchRunner::new();
        fs::create_dir_all(&env.root).unwrap();
        let tab = env
            .store
            .create_tab("claude", None, None, None, None, None, None)
            .unwrap();
        let tab_id = tab.id.clone();
        let msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
        env.store.add_message(&tab_id, msg.clone());
        let msg_arc = Arc::new(Mutex::new(msg.clone()));

        let escalation_fired = Arc::new(AtomicBool::new(false));
        let fired_bg = Arc::clone(&escalation_fired);
        let mut active_turn =
            ActiveTurn::new(msg.id.clone(), msg_arc.clone(), "claude".to_string());
        // Simulate an active interrupt escalation timer scheduled to fire in 250ms.
        active_turn.escalation_handle = Some(tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(250)).await;
            fired_bg.store(true, Ordering::SeqCst);
        }));
        let active_arc = Arc::new(Mutex::new(active_turn));
        env.runner
            .active
            .lock_recovered()
            .insert(tab_id.clone(), active_arc.clone());

        let sh_bin = crate::sys::config::resolve_system_binary("sh")
            .unwrap_or_else(|| "/bin/sh".to_string());
        // Child exits immediately while a grandchild keeps stdout open for 600ms (past the 250ms
        // escalation timer). The timer must be cancelled as soon as the child exits, not at EOF.
        let argv = vec![
            sh_bin,
            "-c".to_string(),
            "sleep 0.6 & echo child_exiting; exit 0".to_string(),
        ];
        let saw_stdout = Arc::new(AtomicBool::new(false));
        let saw_stdout_bg = Arc::clone(&saw_stdout);
        let exit_code_seen = Arc::new(Mutex::new(None));
        let exit_code_bg = Arc::clone(&exit_code_seen);
        let active_check = Arc::clone(&active_arc);

        let runner_bg = env.runner.clone();
        let tid_bg = tab_id.clone();
        let active_bg = Arc::clone(&active_arc);
        let msg_bg = Arc::clone(&msg_arc);
        let cwd_bg = env.root.to_string_lossy().into_owned();
        let started = Instant::now();
        let proc_task = tokio::spawn(async move {
            runner_bg
                .run_spawned_process(
                    tid_bg,
                    active_bg,
                    msg_bg,
                    argv,
                    cwd_bg,
                    "test".to_string(),
                    move |chunk| {
                        if chunk.contains("child_exiting") {
                            saw_stdout_bg.store(true, Ordering::SeqCst);
                        }
                    },
                    |_| {},
                    move |code, _interrupted| async move {
                        *exit_code_bg.lock_recovered() = code;
                    },
                )
                .await;
        });

        let poll_deadline = Instant::now() + Duration::from_secs(2);
        let mut cleared_at = None;
        while Instant::now() < poll_deadline {
            {
                let t = active_check.lock_recovered();
                if t.escalation_handle.is_none() && t.pid.is_none() {
                    cleared_at = Some(started.elapsed());
                    break;
                }
            }
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        let cleared_elapsed =
            cleared_at.expect("escalation timer and pid must clear immediately when child exits");
        assert!(
            cleared_elapsed < Duration::from_millis(450),
            "expected escalation to cancel before grandchild's 600ms EOF, took {cleared_elapsed:?}"
        );
        // Wait for the grandchild holding stdout open to finish and close stdout.
        proc_task.await.unwrap();
        assert!(saw_stdout.load(Ordering::SeqCst), "expected child stdout");
        assert_eq!(*exit_code_seen.lock_recovered(), Some(0));
        assert!(
            !escalation_fired.load(Ordering::SeqCst),
            "cancelled escalation timer must never fire while grandchild holds stdio open"
        );
    }
}
