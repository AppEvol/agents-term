mod events;
mod harness;
mod lifecycle;
mod queue;
mod shell;
mod stream;

use std::collections::{HashMap, HashSet};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::protocol::{ChatMessage, MessageRole, MessageStatus, WsServerEvent};
use crate::pty::shell::{signal_process_group, PersistentShell, StdinState};
use crate::store::{StateStore, TabStatusUpdate};
use crate::sys::util::{now_ms, rand_hex, MutexExt, TaskSummaryStreamFilter, WorkDoneStreamFilter};

pub type BroadcastFn = Arc<dyn Fn(WsServerEvent) + Send + Sync>;

pub(crate) use stream::{push_capped_tail, BoundedLineSplitter, ShellOutputTracker};

pub(super) struct ActiveTurn {
    pub(super) assistant_msg_id: String,
    pub(super) msg_arc: Arc<Mutex<ChatMessage>>,
    pub(super) agent: String,
    pub(super) pid: Option<u32>,
    pub(super) interrupted: bool,
    pub(super) interrupt_reason: Option<String>,
    pub(super) drain_queue_on_exit: bool,
    pub(super) kill_scheduled: bool,
    pub(super) signal_on_spawn: Option<libc::c_int>,
    pub(super) escalation_handle: Option<tokio::task::JoinHandle<()>>,
    pub(super) stdin_rx: Option<tokio::sync::watch::Receiver<StdinState>>,
    /// The agent CLI reported that it is not signed in; the turn is being stopped.
    pub(super) sign_in_required: bool,
}

impl ActiveTurn {
    pub(super) fn new(
        assistant_msg_id: String,
        msg_arc: Arc<Mutex<ChatMessage>>,
        agent: String,
    ) -> Self {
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

    pub(super) fn send_signal(&mut self, sig: libc::c_int) {
        if let Some(pid) = self.pid {
            if pid > 1 {
                signal_process_group(pid, sig);
            }
        } else {
            self.signal_on_spawn = Some(sig);
        }
    }

    pub(super) fn cancel_escalation(&mut self) {
        if let Some(h) = self.escalation_handle.take() {
            h.abort();
        }
    }
}

#[derive(Clone)]
pub(super) struct ShellSessionEntry {
    pub(super) pid: u32,
    pub(super) session_dir: PathBuf,
    pub(super) shell: Arc<tokio::sync::Mutex<PersistentShell>>,
}

pub type OnIdleFn = Arc<dyn Fn() + Send + Sync>;

/// Per-tab minimum interval between progress-only `tab_status` broadcasts (≤ 2/s per tab).
pub(crate) const STATUS_DETAIL_THROTTLE: Duration = Duration::from_millis(500);

#[derive(Default)]
pub(super) struct StatusDetailSlot {
    pub(super) last_emitted: Option<Instant>,
    pub(super) pending: Option<TabStatusUpdate>,
    pub(super) generation: u64,
    pub(super) timer: Option<tokio::task::JoinHandle<()>>,
}

#[derive(Clone)]
pub struct AgentRunner {
    pub(super) store: StateStore,
    pub(super) broadcast: BroadcastFn,
    /// Serializes synchronous prompt submission, interrupt-with-prompt, and queue drain decisions
    /// so concurrent identical `clientMutationId` retries cannot spawn duplicate turns/queue items.
    ///
    /// Lock ordering: `submit_lock` -> `store.publish_lock` -> `StoreInner` -> `ws_clients` / `active`.
    /// Never hold this guard across `.await`.
    pub(super) submit_lock: Arc<Mutex<()>>,
    pub(super) active: Arc<Mutex<HashMap<String, Arc<Mutex<ActiveTurn>>>>>,
    pub(super) shell_sessions: Arc<Mutex<HashMap<String, ShellSessionEntry>>>,
    pub(super) system_prompt_dirty: Arc<Mutex<HashSet<String>>>,
    pub(super) summary_filters: Arc<Mutex<HashMap<String, TaskSummaryStreamFilter>>>,
    pub(super) done_filters: Arc<Mutex<HashMap<String, WorkDoneStreamFilter>>>,
    pub(super) status_throttle: Arc<Mutex<HashMap<String, StatusDetailSlot>>>,
    pub(super) status_detail_throttle: Duration,
    pub(super) shutting_down: Arc<AtomicBool>,
    pub(super) on_idle: Arc<Mutex<Option<OnIdleFn>>>,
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
            submit_lock: Arc::new(Mutex::new(())),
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

    pub(super) fn notify_if_idle(&self) {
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
        let _pub_guard = self.store.lock_publish();
        let (updated, seq) = self
            .store
            .upsert_message_artifact(tab_id, message_id, artifact)?;
        (self.broadcast)(WsServerEvent::MessageUpdated {
            tab_id: tab_id.to_string(),
            seq,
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
        let _pub_guard = self.store.lock_publish();
        for (message, seq) in self.store.refresh_message_artifact(tab_id, artifact) {
            (self.broadcast)(WsServerEvent::MessageUpdated {
                tab_id: tab_id.to_string(),
                seq,
                message: message.to_wire_summary(),
            });
        }
    }

    pub fn mark_system_prompt_updated(&self, tab_id: &str) {
        self.system_prompt_dirty
            .lock_recovered()
            .insert(tab_id.to_string());
    }

    pub(super) fn new_message(
        tab_id: &str,
        role: MessageRole,
        text: &str,
        status: MessageStatus,
        ts: i64,
    ) -> ChatMessage {
        ChatMessage {
            id: format!("msg_{}", rand_hex(6)),
            tab_id: tab_id.to_string(),
            role,
            text: text.to_string(),
            thinking: None,
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: None,
            status,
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
            client_mutation_id: None,
            merged_client_mutation_ids: Vec::new(),
        }
    }
}

#[cfg(test)]
mod pbt_tests;

#[cfg(test)]
mod tests;
