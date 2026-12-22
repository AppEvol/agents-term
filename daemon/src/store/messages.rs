//! [`StateStore`] methods that read and write a tab's chat messages: pages, deltas, tool calls,
//! pins and artifacts.
//!
//! The in-memory state these methods lock and change is defined in `tab_messages`.

use std::sync::Arc;

use crate::protocol::{ChatMessage, MessageSegment, MessageSegmentType, ToolCallItem};
use crate::sys::util::{lock_or_recover, now_ms};

use super::index::sync_tab_message_meta;
use super::{
    MessagesPage, StateStore, TabMessagesSnapshot, SAVE_DEBOUNCE, STREAMING_SAVE_DEBOUNCE,
};

impl StateStore {
    pub fn get_messages(&self, tab_id: &str) -> Vec<ChatMessage> {
        let Some(slot) = self.messages.get(tab_id) else {
            return Vec::new();
        };
        let state = lock_or_recover(&slot.state);
        state.messages.iter().map(|m| (**m).clone()).collect()
    }

    /// Queries a tab's append-only message list with optional incremental (`after_seq`),
    /// backward-pagination (`before`), and page-size (`limit`) parameters.
    #[cfg(test)]
    pub fn get_messages_page(
        &self,
        tab_id: &str,
        after_seq: Option<u64>,
        before: Option<&str>,
        limit: Option<usize>,
    ) -> MessagesPage {
        let Some(slot) = self.messages.get(tab_id) else {
            return MessagesPage {
                messages: Vec::new(),
                has_more: false,
                total_count: 0,
                incremental: false,
                prev_message_id: None,
            };
        };
        let state = lock_or_recover(&slot.state);
        let tab_seq = slot.seq_load();
        state.get_messages_page(tab_seq, after_seq, before, limit)
    }

    /// Atomically reads a tab record, its requested message page, and the sequence metadata
    /// obeying strict lock order `WorkspaceIndex` -> `TabMessageRegistry` -> `TabMessageSlot`.
    pub fn get_tab_messages_page(
        &self,
        tab_id: &str,
        after_seq: Option<u64>,
        before: Option<&str>,
        limit: Option<usize>,
    ) -> Option<TabMessagesSnapshot> {
        let idx = lock_or_recover(&self.index);
        let mut tab = idx.tabs.iter().find(|t| t.id == tab_id)?.clone();
        let slot = self.messages.get(tab_id);
        let (page, pinned_messages, seq) = match slot {
            Some(slot) => {
                let state = lock_or_recover(&slot.state);
                // Release WorkspaceIndex once both TabRecord and TabMessageSlot are pinned.
                drop(idx);
                let seq = slot.seq_load();
                let page = state.get_messages_page(seq, after_seq, before, limit);
                let pinned_messages = state.pinned_messages();
                (page, pinned_messages, seq)
            }
            None => {
                drop(idx);
                (
                    MessagesPage {
                        messages: Vec::new(),
                        has_more: false,
                        total_count: 0,
                        incremental: false,
                        prev_message_id: None,
                    },
                    Vec::new(),
                    tab.seq,
                )
            }
        };
        tab.seq = seq;
        Some(TabMessagesSnapshot {
            seq,
            tab,
            page,
            pinned_messages,
            stream_epoch: self.stream_epoch(),
        })
    }

    pub fn get_message(&self, tab_id: &str, message_id: &str) -> Option<ChatMessage> {
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        let pos = state.find_msg_pos(message_id)?;
        Some((*state.messages[pos]).clone())
    }

    /// Sets or clears the `pinned` flag on `message_id` inside an open tab.
    ///
    /// Returns `Some((message, Some(seq)))` when the pin state changed (bumping the tab sequence
    /// and scheduling persistence), `Some((message, None))` when the message already had that pin
    /// state, or `None` when the tab is not open or the message does not exist.
    pub fn set_message_pinned(
        &self,
        tab_id: &str,
        message_id: &str,
        pinned: bool,
        now: i64,
    ) -> Option<(ChatMessage, Option<u64>)> {
        let slot = self.messages.get(tab_id)?;
        let (updated, changed_seq, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return None;
            }
            let pos = state.find_msg_pos(message_id)?;
            if state.messages[pos].pinned == pinned {
                return Some(((*state.messages[pos]).clone(), None));
            }
            let seq = slot.bump_seq_locked(&state);
            let cloned = {
                let msg = Arc::make_mut(&mut state.messages[pos]);
                msg.pinned = pinned;
                msg.pinned_at = if pinned {
                    Some(msg.pinned_at.unwrap_or(now))
                } else {
                    None
                };
                msg.updated_at = now;
                msg.clone()
            };
            let len = state.messages.len();
            if state.message_seqs.len() < len {
                state.message_seqs.resize(len, 0);
            }
            state.message_seqs[pos] = seq;
            let wake = state.mark_msg_dirty(cloned.id.clone(), SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (cloned, Some(seq), wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some((updated, changed_seq))
    }

    pub fn get_tool_call(
        &self,
        tab_id: &str,
        message_id: &str,
        tool_call_id: &str,
    ) -> Option<ToolCallItem> {
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        let pos = state.find_msg_pos(message_id)?;
        let tc = state.messages[pos]
            .tool_calls
            .iter()
            .find(|t| t.id == tool_call_id)?;
        Some(tc.with_resolved_has_details())
    }

    /// Increments the monotonic sequence number for an open tab (for non-message tab history
    /// mutations such as `artifact_created` / `artifact_updated`).
    pub fn bump_tab_seq(&self, tab_id: &str) -> Option<u64> {
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        if !state.is_open {
            return None;
        }
        Some(slot.bump_seq_locked(&state))
    }

    pub fn add_message(&self, tab_id: &str, msg: ChatMessage) -> Option<u64> {
        let (seq, should_wake) = {
            let mut idx = lock_or_recover(&self.index);
            if !idx.tabs.iter().any(|t| t.id == tab_id) {
                return None;
            }
            let slot = self.messages.get_or_insert_open(tab_id);
            let mut state = lock_or_recover(&slot.state);
            let seq = slot.bump_seq_locked(&state);
            let msg_id = msg.id.clone();
            state.push_message(msg, seq);
            sync_tab_message_meta(&mut idx.tabs, tab_id, &state.messages);
            if let Some(tab) = idx.tabs.iter_mut().find(|t| t.id == tab_id) {
                tab.seq = seq;
            }
            let wake = state.mark_msg_dirty(msg_id, SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    /// Hot streaming op: acquires ONLY the target tab's `TabMessageSlot` (after a read-lock
    /// `Arc` clone from `TabMessageRegistry`) and NEVER locks `WorkspaceIndex`.
    pub fn append_message_delta(
        &self,
        tab_id: &str,
        msg_id: &str,
        text_delta: Option<&str>,
        thinking_delta: Option<&str>,
        updated_at: i64,
    ) -> Option<u64> {
        let slot = self.messages.get(tab_id)?;
        let (seq, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return None;
            }
            let pos = state.find_msg_pos(msg_id)?;
            let seq = slot.bump_seq_locked(&state);
            apply_message_delta(
                Arc::make_mut(&mut state.messages[pos]),
                text_delta,
                thinking_delta,
                updated_at,
            );
            let len = state.messages.len();
            if state.message_seqs.len() < len {
                state.message_seqs.resize(len, 0);
            }
            state.message_seqs[pos] = seq;
            let wake = state.mark_msg_dirty(msg_id.to_string(), STREAMING_SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    /// Hot streaming op: acquires ONLY the target tab's `TabMessageSlot` (after a read-lock
    /// `Arc` clone from `TabMessageRegistry`) and NEVER locks `WorkspaceIndex`.
    pub fn upsert_tool_call(
        &self,
        tab_id: &str,
        msg_id: &str,
        tool_call: ToolCallItem,
        updated_at: i64,
    ) -> Option<u64> {
        let slot = self.messages.get(tab_id)?;
        let (seq, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return None;
            }
            let pos = state.find_msg_pos(msg_id)?;
            let seq = slot.bump_seq_locked(&state);
            apply_tool_call_upsert(
                Arc::make_mut(&mut state.messages[pos]),
                tool_call,
                updated_at,
            );
            let len = state.messages.len();
            if state.message_seqs.len() < len {
                state.message_seqs.resize(len, 0);
            }
            state.message_seqs[pos] = seq;
            let wake = state.mark_msg_dirty(msg_id.to_string(), STREAMING_SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    /// Inspects a stored message in-place under only the target tab's `TabMessageSlot` lock,
    /// avoiding a full `ChatMessage` clone or `WorkspaceIndex` lock.
    pub fn inspect_message<R>(
        &self,
        tab_id: &str,
        message_id: &str,
        f: impl FnOnce(&ChatMessage) -> R,
    ) -> Option<R> {
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        let pos = state.find_msg_pos(message_id)?;
        Some(f(&state.messages[pos]))
    }

    /// Mutates non-sequenced streaming metadata (such as `model` or `error` discovered mid-turn)
    /// directly on the canonical stored message without bumping `seq` or broadcasting immediately.
    /// Marks the message dirty for debounced persistence when `f` returns `true`.
    pub fn mutate_message_metadata(
        &self,
        tab_id: &str,
        message_id: &str,
        f: impl FnOnce(&mut ChatMessage) -> bool,
    ) -> bool {
        let Some(slot) = self.messages.get(tab_id) else {
            return false;
        };
        let (changed, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return false;
            }
            let Some(pos) = state.find_msg_pos(message_id) else {
                return false;
            };
            let changed = f(Arc::make_mut(&mut state.messages[pos]));
            if !changed {
                return false;
            }
            let wake = state.mark_msg_dirty(message_id.to_string(), STREAMING_SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (true, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        changed
    }

    /// Atomically mutates an existing message in an open tab in-place, bumps the tab's `seq`,
    /// marks the message dirty with `SAVE_DEBOUNCE`, and returns the updated message, its assigned
    /// `seq`, and any caller-defined value computed from the message.
    ///
    /// Because edits apply directly to the canonical `ChatMessage` inside `TabMessageSlot`,
    /// out-of-band fields (`pinned`, `pinned_at`, `artifacts`, etc.) are preserved automatically.
    pub fn update_message<R>(
        &self,
        tab_id: &str,
        message_id: &str,
        f: impl FnOnce(&mut ChatMessage) -> R,
    ) -> Option<(ChatMessage, u64, R)> {
        self.update_message_if(tab_id, message_id, |msg| Some(f(msg)))
    }

    /// Mutates a persisted message in place only when `f` returns `Some(R)`.
    ///
    /// Returns `None` without bumping `seq` or marking the tab dirty when the tab/message is
    /// missing, closed, or `f` returns `None`.
    pub fn update_message_if<R>(
        &self,
        tab_id: &str,
        message_id: &str,
        f: impl FnOnce(&mut ChatMessage) -> Option<R>,
    ) -> Option<(ChatMessage, u64, R)> {
        let slot = self.messages.get(tab_id)?;
        let (updated, seq, extra, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return None;
            }
            let pos = state.find_msg_pos(message_id)?;
            let (cloned, extra) = {
                let msg = Arc::make_mut(&mut state.messages[pos]);
                let extra = f(msg)?;
                (msg.clone(), extra)
            };
            let seq = slot.bump_seq_locked(&state);
            let len = state.messages.len();
            if state.message_seqs.len() < len {
                state.message_seqs.resize(len, 0);
            }
            state.message_seqs[pos] = seq;
            let wake = state.mark_msg_dirty(cloned.id.clone(), SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (cloned, seq, extra, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some((updated, seq, extra))
    }

    /// Appends or updates an artifact summary on a tab's persisted message.
    /// Returns the updated message and its assigned tab sequence number if the tab and message exist.
    pub fn upsert_message_artifact(
        &self,
        tab_id: &str,
        message_id: &str,
        artifact: crate::protocol::HtmlArtifact,
    ) -> Option<(ChatMessage, u64)> {
        let slot = self.messages.get(tab_id)?;
        let (updated, seq, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return None;
            }
            let pos = state.messages.iter().position(|m| m.id == message_id)?;
            let seq = slot.bump_seq_locked(&state);
            let cloned = {
                let msg = Arc::make_mut(&mut state.messages[pos]);
                if let Some(existing) = msg.artifacts.iter_mut().find(|a| a.id == artifact.id) {
                    *existing = artifact;
                } else {
                    msg.artifacts.push(artifact);
                }
                msg.updated_at = now_ms();
                msg.clone()
            };
            let len = state.messages.len();
            if state.message_seqs.len() < len {
                state.message_seqs.resize(len, 0);
            }
            state.message_seqs[pos] = seq;
            let wake = state.mark_msg_dirty(cloned.id.clone(), SAVE_DEBOUNCE);
            slot.set_dirty_hint(true);
            (cloned, seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some((updated, seq))
    }

    /// Replaces every stored copy of `artifact` (matched by ID) in the tab's messages and
    /// returns the changed messages paired with their assigned tab sequence numbers.
    pub fn refresh_message_artifact(
        &self,
        tab_id: &str,
        artifact: &crate::protocol::HtmlArtifact,
    ) -> Vec<(ChatMessage, u64)> {
        let Some(slot) = self.messages.get(tab_id) else {
            return Vec::new();
        };
        let (changed, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return Vec::new();
            }
            let matching_indices: Vec<usize> = state
                .messages
                .iter()
                .enumerate()
                .filter_map(|(i, m)| {
                    m.artifacts
                        .iter()
                        .any(|a| a.id == artifact.id && a != artifact)
                        .then_some(i)
                })
                .collect();
            if matching_indices.is_empty() {
                return Vec::new();
            }
            let now = now_ms();
            let mut changed = Vec::with_capacity(matching_indices.len());
            let mut wake = false;
            let len = state.messages.len();
            if state.message_seqs.len() < len {
                state.message_seqs.resize(len, 0);
            }
            for pos in matching_indices {
                let seq = slot.bump_seq_locked(&state);
                let cloned = {
                    let msg = Arc::make_mut(&mut state.messages[pos]);
                    for existing in msg.artifacts.iter_mut().filter(|a| a.id == artifact.id) {
                        if existing != artifact {
                            *existing = artifact.clone();
                        }
                    }
                    msg.updated_at = now;
                    msg.clone()
                };
                state.message_seqs[pos] = seq;
                wake |= state.mark_msg_dirty(cloned.id.clone(), SAVE_DEBOUNCE);
                changed.push((cloned, seq));
            }
            if !changed.is_empty() {
                slot.set_dirty_hint(true);
            }
            (changed, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        changed
    }
}

pub(crate) fn apply_tool_call_upsert(
    msg: &mut ChatMessage,
    tool_call: ToolCallItem,
    updated_at: i64,
) {
    let tool_id = tool_call.id.clone();
    if let Some(existing) = msg.tool_calls.iter_mut().find(|t| t.id == tool_id) {
        *existing = tool_call;
    } else {
        msg.tool_calls.push(tool_call);
    }
    let exists = msg.segments.iter().any(|s| {
        s.seg_type == MessageSegmentType::Tool
            && s.tool_call_id.as_deref() == Some(tool_id.as_str())
    });
    if !exists {
        msg.segments.push(MessageSegment::tool(tool_id));
    }
    msg.updated_at = updated_at;
}

pub(crate) fn apply_message_delta(
    msg: &mut ChatMessage,
    text_delta: Option<&str>,
    thinking_delta: Option<&str>,
    updated_at: i64,
) {
    if let Some(td) = text_delta.filter(|s| !s.is_empty()) {
        msg.text.push_str(td);
        let appended = match msg.segments.last_mut() {
            Some(seg) if seg.seg_type == MessageSegmentType::Text => {
                seg.text.get_or_insert_with(String::new).push_str(td);
                true
            }
            _ => false,
        };
        if !appended {
            let chunk = if !msg.segments.is_empty() {
                td.trim_start_matches(['\r', '\n'])
            } else {
                td
            };
            if !chunk.is_empty() {
                msg.segments.push(MessageSegment::text(chunk));
            }
        }
    }
    if let Some(th) = thinking_delta.filter(|s| !s.is_empty()) {
        msg.thinking.get_or_insert_with(String::new).push_str(th);
    }
    msg.updated_at = updated_at;
}
