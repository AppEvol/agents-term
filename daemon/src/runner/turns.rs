use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};

use crate::protocol::ChatMessage;
use crate::pty::shell::{signal_process_group, StdinState};
use crate::sys::util::{lock_or_recover, MutexExt, TaskSummaryStreamFilter, WorkDoneStreamFilter};

/// Per-turn streaming filters owned directly by [`ActiveTurn`] so they are always created,
/// flushed, and dropped atomically with the turn itself.
pub(super) struct TurnStreamFilters {
    summary: TaskSummaryStreamFilter,
    done: WorkDoneStreamFilter,
}

impl TurnStreamFilters {
    pub(super) fn new(extract_task_summary: bool) -> Self {
        Self {
            summary: if extract_task_summary {
                TaskSummaryStreamFilter::new()
            } else {
                TaskSummaryStreamFilter::strip_only()
            },
            done: WorkDoneStreamFilter::new(),
        }
    }

    /// Feeds a text delta through the task-summary and work-done stream filters.
    /// Returns `(visible_text_delta, extracted_task_summary)`.
    pub(super) fn feed(&mut self, raw: &str) -> (Option<String>, Option<String>) {
        if raw.is_empty() {
            return (None, None);
        }
        let (after_summary, extracted_summary) = self.summary.feed(raw);
        if after_summary.is_empty() {
            return (None, extracted_summary);
        }
        let after_done = self.done.feed(&after_summary);
        let visible = if after_done.is_empty() {
            None
        } else {
            Some(after_done)
        };
        (visible, extracted_summary)
    }

    /// Flushes any buffered filter tails on turn exit.
    /// Returns `(leftover_visible_text, work_done_detected)`.
    pub(super) fn flush(mut self) -> (String, bool) {
        let summary_leftover = self.summary.flush();
        let mut out = String::new();
        if !summary_leftover.is_empty() {
            out.push_str(&self.done.feed(&summary_leftover));
        }
        out.push_str(&self.done.flush());
        (out, self.done.detected())
    }
}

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
    /// Per-turn stream filters for coding-agent turns (`None` for shell turns).
    pub(super) filters: Option<TurnStreamFilters>,
}

impl ActiveTurn {
    pub(super) fn new(
        assistant_msg_id: String,
        msg_arc: Arc<Mutex<ChatMessage>>,
        agent: String,
    ) -> Self {
        Self::with_filters(assistant_msg_id, msg_arc, agent, None)
    }

    pub(super) fn with_filters(
        assistant_msg_id: String,
        msg_arc: Arc<Mutex<ChatMessage>>,
        agent: String,
        filters: Option<TurnStreamFilters>,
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
            filters,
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

    pub(super) fn flush_filters(&mut self) -> (String, bool) {
        self.filters
            .take()
            .map(TurnStreamFilters::flush)
            .unwrap_or_default()
    }
}

pub(super) enum TakeTurnResult {
    Removed(Arc<Mutex<ActiveTurn>>),
    NewerTurnRunning,
    NotFound,
}

#[derive(Default)]
struct TurnRegistryState {
    active: HashMap<String, Arc<Mutex<ActiveTurn>>>,
    system_prompt_dirty: HashSet<String>,
}

/// Manages active turns (including their owned stream filters) and per-tab system-prompt dirty
/// flags under a single cohesive lock.
///
/// Lock ordering: `TurnRegistry` -> `ActiveTurn` (never reversed, never held across `.await`,
/// store operations, or broadcasts).
#[derive(Clone, Default)]
pub(super) struct TurnRegistry {
    state: Arc<Mutex<TurnRegistryState>>,
}

impl TurnRegistry {
    pub(super) fn new() -> Self {
        Self::default()
    }

    pub(super) fn insert(
        &self,
        tab_id: String,
        turn: Arc<Mutex<ActiveTurn>>,
    ) -> Option<Arc<Mutex<ActiveTurn>>> {
        self.state.lock_recovered().active.insert(tab_id, turn)
    }

    pub(super) fn get(&self, tab_id: &str) -> Option<Arc<Mutex<ActiveTurn>>> {
        self.state.lock_recovered().active.get(tab_id).cloned()
    }

    pub(super) fn is_running(&self, tab_id: &str) -> bool {
        self.state.lock_recovered().active.contains_key(tab_id)
    }

    pub(super) fn is_empty(&self) -> bool {
        self.state.lock_recovered().active.is_empty()
    }

    pub(super) fn count(&self) -> usize {
        self.state.lock_recovered().active.len()
    }

    pub(super) fn active_tab_ids(&self) -> Vec<String> {
        let mut ids: Vec<String> = self.state.lock_recovered().active.keys().cloned().collect();
        ids.sort();
        ids
    }

    pub(super) fn is_same_active(&self, tab_id: &str, expected: &Arc<Mutex<ActiveTurn>>) -> bool {
        self.state
            .lock_recovered()
            .active
            .get(tab_id)
            .is_some_and(|a| Arc::ptr_eq(a, expected))
    }

    pub(super) fn remove_if_same(&self, tab_id: &str, expected: &Arc<Mutex<ActiveTurn>>) -> bool {
        let mut state = self.state.lock_recovered();
        if state
            .active
            .get(tab_id)
            .is_some_and(|a| Arc::ptr_eq(a, expected))
        {
            state.active.remove(tab_id);
            true
        } else {
            false
        }
    }

    pub(super) fn take_if_message_matches(&self, tab_id: &str, msg_id: &str) -> TakeTurnResult {
        let mut state = self.state.lock_recovered();
        match state.active.get(tab_id) {
            Some(entry) if entry.lock_recovered().assistant_msg_id == msg_id => {
                match state.active.remove(tab_id) {
                    Some(removed) => TakeTurnResult::Removed(removed),
                    None => TakeTurnResult::NotFound,
                }
            }
            Some(_) => TakeTurnResult::NewerTurnRunning,
            None => TakeTurnResult::NotFound,
        }
    }

    /// Atomically clears both the system-prompt dirty flag and any active turn for `tab_id`.
    pub(super) fn clear_tab(&self, tab_id: &str) -> Option<Arc<Mutex<ActiveTurn>>> {
        let mut state = self.state.lock_recovered();
        state.system_prompt_dirty.remove(tab_id);
        state.active.remove(tab_id)
    }

    /// Drains all active turns for daemon shutdown.
    pub(super) fn drain_all(&self) -> Vec<(String, Arc<Mutex<ActiveTurn>>)> {
        let mut state = lock_or_recover(&self.state);
        state.active.drain().collect()
    }

    pub(super) fn active_message_id(&self, tab_id: &str) -> Option<String> {
        let turn_arc = self.get(tab_id)?;
        let turn = turn_arc.lock_recovered();
        let id = turn.assistant_msg_id.trim();
        if id.is_empty() {
            None
        } else {
            Some(id.to_string())
        }
    }

    pub(super) fn active_message_arc(
        &self,
        tab_id: &str,
        expected_msg_id: Option<&str>,
    ) -> Option<Arc<Mutex<ChatMessage>>> {
        let turn_arc = self.get(tab_id)?;
        let turn = turn_arc.lock_recovered();
        match expected_msg_id {
            Some(id) if turn.assistant_msg_id != id => None,
            _ => Some(Arc::clone(&turn.msg_arc)),
        }
    }

    pub(super) fn stdin_rx(
        &self,
        tab_id: &str,
    ) -> Option<tokio::sync::watch::Receiver<StdinState>> {
        let turn_arc = self.get(tab_id)?;
        let turn = turn_arc.lock_recovered();
        turn.stdin_rx.clone()
    }

    /// Runs the active turn's stream filters (if `tab_id` has an active turn matching `msg_id`
    /// with filters attached). Returns `(filtered_text_delta, extracted_task_summary)`.
    pub(super) fn filter_text_delta(
        &self,
        tab_id: &str,
        msg_id: &str,
        raw: &str,
    ) -> (Option<String>, Option<String>) {
        if raw.is_empty() {
            return (None, None);
        }
        let Some(turn_arc) = self.get(tab_id) else {
            return (Some(raw.to_string()), None);
        };
        let mut turn = turn_arc.lock_recovered();
        if turn.assistant_msg_id != msg_id {
            return (Some(raw.to_string()), None);
        }
        match turn.filters.as_mut() {
            Some(filters) => filters.feed(raw),
            None => (Some(raw.to_string()), None),
        }
    }

    pub(super) fn mark_system_prompt_dirty(&self, tab_id: &str) {
        self.state
            .lock_recovered()
            .system_prompt_dirty
            .insert(tab_id.to_string());
    }

    pub(super) fn take_system_prompt_dirty(&self, tab_id: &str) -> bool {
        self.state
            .lock_recovered()
            .system_prompt_dirty
            .remove(tab_id)
    }

    #[cfg(test)]
    pub(super) fn is_system_prompt_dirty(&self, tab_id: &str) -> bool {
        self.state
            .lock_recovered()
            .system_prompt_dirty
            .contains(tab_id)
    }
}
