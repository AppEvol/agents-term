use crate::content::attachments::referenced_attachment_ids;
use crate::protocol::{MessageAttachment, MessageReplyRef, TabRecord};
use crate::sys::util::{lock_or_recover, now_ms};

use super::StateStore;

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum UpdateQueuedMessageError {
    #[error("Tab not found")]
    TabNotFound,
    #[error("Queued message is no longer in the queue")]
    QueuedMessageNotFound,
}

pub struct UpdateQueuedMessageResult {
    pub tab: TabRecord,
    pub removed_attachments: Vec<MessageAttachment>,
}

impl StateStore {
    pub fn update_queued_message(
        &self,
        tab_id: &str,
        queued_id: &str,
        text: &str,
        attachments: &[MessageAttachment],
        reply_to: Option<MessageReplyRef>,
    ) -> Result<UpdateQueuedMessageResult, UpdateQueuedMessageError> {
        let (mut updated, old_attachments) = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx
                .tabs
                .iter_mut()
                .find(|t| t.id == tab_id)
                .ok_or(UpdateQueuedMessageError::TabNotFound)?;
            let item = tab
                .queued_messages
                .iter_mut()
                .find(|m| m.id == queued_id)
                .ok_or(UpdateQueuedMessageError::QueuedMessageNotFound)?;
            let old_attachments = std::mem::replace(&mut item.attachments, attachments.to_vec());
            item.text = text.to_string();
            item.reply_to = reply_to;
            tab.updated_at = now_ms();
            let cloned = tab.clone();
            idx.mark_index_dirty();
            (cloned, old_attachments)
        };
        self.messages.hydrate_tab_seq(&mut updated);
        self.schedule_save();
        let removed_attachments = if old_attachments.is_empty() {
            Vec::new()
        } else {
            let referenced = referenced_attachment_ids(&updated, &self.get_messages(tab_id));
            old_attachments
                .into_iter()
                .filter(|att| !referenced.contains(&att.id))
                .collect()
        };
        Ok(UpdateQueuedMessageResult {
            tab: updated,
            removed_attachments,
        })
    }
}
