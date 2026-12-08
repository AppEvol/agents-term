mod events;
mod harness;
mod lifecycle;
mod queue;
mod shell;
mod status;
mod stream;
mod turns;

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::protocol::{ChatMessage, MessageRole, MessageStatus, WsServerEvent};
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

#[derive(Clone)]
pub struct AgentRunner {
    store: StateStore,
    broadcast: BroadcastFn,
    /// Serializes synchronous prompt submission, interrupt-with-prompt, and queue drain decisions
    /// so concurrent identical `clientMutationId` retries cannot spawn duplicate turns/queue items.
    ///
    /// Lock ordering: `submit_lock` -> `store.publish_lock` -> `StoreInner` -> `ws_clients`
    /// / `turns` / `status` / `shell_pool`.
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
            broadcast,
            submit_lock: Arc::new(Mutex::new(())),
            turns: TurnRegistry::new(),
            shell_pool: ShellSessionPool::new(),
            status,
            shutting_down: Arc::new(AtomicBool::new(false)),
            on_idle: Arc::new(Mutex::new(None)),
        }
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

    /// Returns the assistant message ID of the currently running turn on `tab_id`, if any.
    pub fn active_message_id(&self, tab_id: &str) -> Option<String> {
        self.turns.active_message_id(tab_id)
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
        if let Some(msg_arc) = self.turns.active_message_arc(tab_id, Some(message_id)) {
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
        if let Some(msg_arc) = self.turns.active_message_arc(tab_id, None) {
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

    /// Sets or clears the `pinned` flag on `message_id` inside `tab_id`, updating both any
    /// active streaming turn and the persistent store, and broadcasts `message_updated` when
    /// the pin state changed.
    pub fn set_message_pinned(
        &self,
        tab_id: &str,
        message_id: &str,
        pinned: bool,
    ) -> Option<ChatMessage> {
        let now = now_ms();
        if let Some(msg_arc) = self.turns.active_message_arc(tab_id, Some(message_id)) {
            let mut m = msg_arc.lock_recovered();
            if m.pinned != pinned {
                m.pinned = pinned;
                m.pinned_at = if pinned {
                    Some(m.pinned_at.unwrap_or(now))
                } else {
                    None
                };
                m.updated_at = now;
            }
        }
        let _pub_guard = self.store.lock_publish();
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
