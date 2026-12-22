//! Cuts a tab's history from an edited message onward so the conversation can restart there.

use crate::content::replies::{latest_assistant_preview, message_preview_text, message_reply_ref};
use crate::protocol::{
    ChatMessage, MessageAttachment, MessageReplyRef, MessageRole, PinnedMessageSummary, TabRecord,
};
use crate::sys::util::{lock_or_recover, now_ms};

use super::index::sync_tab_message_meta;
use super::StateStore;

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum TruncateMessagesError {
    #[error("Tab not found")]
    TabNotFound,
    #[error("Editing messages is not supported in shell tabs")]
    ShellNotSupported,
    #[error("Message not found")]
    MessageNotFound,
    #[error("Only user messages can be edited")]
    NotUserMessage,
    #[error("Replied-to message must appear before the edited message")]
    InvalidReplyTarget,
}

pub struct TruncateMessagesResult {
    pub tab: TabRecord,
    pub seq: u64,
    pub remaining_messages: Vec<ChatMessage>,
    pub remaining_count: usize,
    pub pinned_messages: Vec<PinnedMessageSummary>,
    pub removed_queued_attachments: Vec<MessageAttachment>,
    pub reply_to: Option<MessageReplyRef>,
}

impl StateStore {
    /// Atomically truncates `tab_id`'s messages starting at `message_id` (inclusive), clears
    /// queued messages and harness session state so the conversation restarts cleanly from that
    /// point, and schedules an immediate atomic rewrite of `messages.jsonl`.
    pub fn truncate_messages_from(
        &self,
        tab_id: &str,
        message_id: &str,
        reply_to_message_id: Option<&str>,
    ) -> Result<TruncateMessagesResult, TruncateMessagesError> {
        let result = {
            let mut idx = lock_or_recover(&self.index);
            let Some(tab_pos) = idx.tabs.iter().position(|t| t.id == tab_id) else {
                return Err(TruncateMessagesError::TabNotFound);
            };
            if idx.tabs[tab_pos].is_shell() {
                return Err(TruncateMessagesError::ShellNotSupported);
            }
            let Some(slot) = self.messages.get(tab_id) else {
                return Err(TruncateMessagesError::MessageNotFound);
            };
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return Err(TruncateMessagesError::TabNotFound);
            }
            let Some(pos) = state.find_msg_pos(message_id) else {
                return Err(TruncateMessagesError::MessageNotFound);
            };
            if state.messages[pos].role != MessageRole::User {
                return Err(TruncateMessagesError::NotUserMessage);
            }
            let resolved_reply = if let Some(rid) = reply_to_message_id {
                let Some(rpos) = state.find_msg_pos(rid) else {
                    return Err(TruncateMessagesError::InvalidReplyTarget);
                };
                if rpos >= pos {
                    return Err(TruncateMessagesError::InvalidReplyTarget);
                }
                Some(message_reply_ref(&state.messages[rpos]))
            } else {
                None
            };

            let seq = slot.bump_seq_locked(&state);
            state.truncate_from(pos, seq);
            slot.set_dirty_hint(true);

            let remaining_messages: Vec<ChatMessage> =
                state.messages.iter().map(|m| (**m).clone()).collect();
            let remaining_count = remaining_messages.len();
            let pinned_messages = state.pinned_messages();

            let mut removed_queued_attachments = Vec::new();
            let mut removed_queued_ids = Vec::new();
            {
                let tab = &mut idx.tabs[tab_pos];
                for q in tab.queued_messages.drain(..) {
                    removed_queued_ids.push(q.id);
                    removed_queued_attachments.extend(q.attachments);
                }
                tab.session_ref = None;
                tab.session_usage = None;
                tab.interrupted_by_restart = false;
                if pos == 0 {
                    tab.task_summary = None;
                }
                tab.last_message_preview = remaining_messages.last().map(|m| {
                    if m.role == crate::protocol::MessageRole::Assistant {
                        latest_assistant_preview(m, 120)
                            .unwrap_or_else(|| message_preview_text(m, 120))
                    } else {
                        message_preview_text(m, 120)
                    }
                });
                tab.seq = seq;
                tab.updated_at = now_ms();
            }
            for qid in removed_queued_ids {
                idx.queued_skill_instructions.remove(&qid);
            }
            sync_tab_message_meta(&mut idx.tabs, tab_id, &state.messages);
            idx.mark_index_dirty();
            let updated_tab = idx.tabs[tab_pos].clone();
            TruncateMessagesResult {
                tab: updated_tab,
                seq,
                remaining_messages,
                remaining_count,
                pinned_messages,
                removed_queued_attachments,
                reply_to: resolved_reply,
            }
        };
        self.schedule_save();
        Ok(result)
    }
}
