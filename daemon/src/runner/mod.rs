//! Runs agent and command-mode shell turns for tabs. [`AgentRunner`] is the entry point; its
//! methods are split across the submodules:
//!
//! - `control`: submit, edit and restart, interrupt, stop for sign-in, kill, shut down
//! - `lifecycle`: start and finalize one turn, and the `/model` command
//! - `queue`: prompts waiting for the running turn (stored by `store/queue.rs`)
//! - `harness_process`: runs an agent CLI process (the agents are defined in [`crate::harnesses`])
//! - `shell`: runs command-mode shell turns (the bash process is `pty/shell.rs`)
//! - `prompt`: system prompt and attachment folder for harness turns
//! - `events`: stores and broadcasts updates from a running turn
//! - `status`: throttles `tab_status` broadcasts
//! - `stream`: size limits and buffering for process output
//! - `turns`: registry of active turns and their stream filters

mod control;
mod events;
mod harness_process;
mod lifecycle;
mod prompt;
mod queue;
mod shell;
mod status;
mod stream;
mod turns;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::protocol::{ChatMessage, MessageRole, MessageStatus, WsServerEvent};
use crate::reminders::ReminderStore;
use crate::store::StateStore;
use crate::sys::util::{now_ms, rand_hex, MutexExt};

pub type BroadcastFn = Arc<dyn Fn(WsServerEvent) + Send + Sync>;
pub type OnIdleFn = Arc<dyn Fn() + Send + Sync>;

pub(crate) use status::STATUS_DETAIL_THROTTLE;
#[cfg(any(test, feature = "fuzzing"))]
pub(crate) use stream::{push_capped_tail, BoundedLineSplitter, ShellOutputTracker};

use crate::protocol::{MessageAttachment, MessageReplyRef, MessageSkillInput, PermissionMode};
use shell::ShellSessionPool;
use status::StatusCoalescer;
use turns::TurnRegistry;

/// Typed request for interrupting a running turn, optionally enqueueing a steering message and
/// draining the tab's queue on exit.
pub struct InterruptRequest<'a> {
    pub tab_id: &'a str,
    pub process_queue: bool,
    pub text: Option<&'a str>,
    pub override_permission_mode: Option<PermissionMode>,
    pub attachments: &'a [MessageAttachment],
    pub skills: &'a [MessageSkillInput],
    pub reply_to: Option<&'a MessageReplyRef>,
    pub client_mutation_id: Option<&'a str>,
}

/// Typed request for editing a committed user message and restarting the tab from that point.
pub struct EditMessageInput<'a> {
    pub tab_id: &'a str,
    pub message_id: &'a str,
    pub text: &'a str,
    pub override_permission_mode: Option<PermissionMode>,
    pub attachments: &'a [MessageAttachment],
    pub skills: &'a [MessageSkillInput],
    pub reply_to_message_id: Option<&'a str>,
    pub client_mutation_id: Option<&'a str>,
}

#[derive(Clone)]
pub struct AgentRunner {
    store: StateStore,
    reminders: Option<ReminderStore>,
    broadcast: BroadcastFn,
    /// Serializes synchronous prompt submission, interrupt-with-prompt, and queue drain decisions
    /// so concurrent identical `clientMutationId` retries cannot spawn duplicate turns/queue items.
    ///
    /// Lock ordering: `submit_lock` -> `workspace_publish_lock` -> `TabPublishLock` (at most one
    /// tab) -> `WorkspaceIndex` -> `TabMessageRegistry` -> `TabMessageSlot::state` ->
    /// `ws_clients` / `turns` / `status` / `shell_pool`.
    /// Never hold this guard across `.await`.
    submit_lock: Arc<Mutex<()>>,
    turns: TurnRegistry,
    shell_pool: ShellSessionPool,
    status: StatusCoalescer,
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
        let status = StatusCoalescer::new(Arc::clone(&broadcast), status_detail_throttle);
        Self {
            store,
            reminders: None,
            broadcast,
            submit_lock: Arc::new(Mutex::new(())),
            turns: TurnRegistry::new(),
            shell_pool: ShellSessionPool::new(),
            status,
            shutting_down: Arc::new(AtomicBool::new(false)),
            on_idle: Arc::new(Mutex::new(None)),
        }
    }

    pub fn with_reminders(mut self, reminders: ReminderStore) -> Self {
        self.reminders = Some(reminders);
        self
    }

    pub fn set_on_idle(&self, cb: Arc<dyn Fn() + Send + Sync>) {
        *self.on_idle.lock_recovered() = Some(cb);
    }

    pub fn active_tab_ids(&self) -> Vec<String> {
        self.turns.active_tab_ids()
    }

    /// Returns the number of currently active turns without cloning or sorting tab IDs.
    pub fn active_turn_count(&self) -> usize {
        self.turns.count()
    }

    pub(super) fn notify_if_idle(&self) {
        if self.shutting_down.load(Ordering::SeqCst) {
            return;
        }
        if !self.turns.is_empty() {
            return;
        }
        let cb = self.on_idle.lock_recovered().clone();
        if let Some(cb) = cb {
            cb();
        }
    }

    pub fn is_running(&self, tab_id: &str) -> bool {
        self.turns.is_running(tab_id)
    }

    pub(crate) fn store(&self) -> &StateStore {
        &self.store
    }

    /// Returns the assistant message ID of the currently running turn on `tab_id`, if any.
    pub fn active_message_id(&self, tab_id: &str) -> Option<String> {
        self.turns.active_message_id(tab_id)
    }

    /// Attaches or updates an artifact summary on `message_id` in `tab_id`, updating the
    /// canonical message in `StateStore` and broadcasting `message_updated`.
    pub fn attach_artifact_to_message(
        &self,
        tab_id: &str,
        message_id: &str,
        artifact: crate::protocol::HtmlArtifact,
    ) -> Option<ChatMessage> {
        let tab_pub = self.store.tab_publish_lock(tab_id)?;
        let _pub_guard = tab_pub.lock();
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

    /// Refreshes every copy of `artifact` already shown on a message in `tab_id` after its
    /// metadata changed, and broadcasts each changed message.
    pub fn refresh_artifact_in_messages(
        &self,
        tab_id: &str,
        artifact: &crate::protocol::HtmlArtifact,
    ) {
        let Some(tab_pub) = self.store.tab_publish_lock(tab_id) else {
            return;
        };
        let _pub_guard = tab_pub.lock();
        for (message, seq) in self.store.refresh_message_artifact(tab_id, artifact) {
            (self.broadcast)(WsServerEvent::MessageUpdated {
                tab_id: tab_id.to_string(),
                seq,
                message: message.to_wire_summary(),
            });
        }
    }

    /// Sets or clears the `pinned` flag on `message_id` inside `tab_id`, updating the canonical
    /// message in `StateStore` and broadcasting `message_updated` when the pin state changed.
    pub fn set_message_pinned(
        &self,
        tab_id: &str,
        message_id: &str,
        pinned: bool,
    ) -> Option<ChatMessage> {
        let now = now_ms();
        let tab_pub = self.store.tab_publish_lock(tab_id)?;
        let _pub_guard = tab_pub.lock();
        let (updated, changed_seq) = self
            .store
            .set_message_pinned(tab_id, message_id, pinned, now)?;
        let summary = updated.to_wire_summary();
        if let Some(seq) = changed_seq {
            (self.broadcast)(WsServerEvent::MessageUpdated {
                tab_id: tab_id.to_string(),
                seq,
                message: summary.clone(),
            });
        }
        Some(summary)
    }

    pub fn mark_system_prompt_updated(&self, tab_id: &str) {
        self.turns.mark_system_prompt_dirty(tab_id);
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
            pinned: false,
            pinned_at: None,
            reply_to: None,
        }
    }
}

#[cfg(test)]
mod pbt_tests;

#[cfg(test)]
mod tests;
