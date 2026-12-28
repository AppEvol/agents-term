//! [`StateStore`] methods for the queued messages stored on a tab: add, edit, remove and pop.
//!
//! This is only the persisted data. `runner/queue.rs` decides when a message is queued and when
//! queued messages start a turn.

use crate::content::attachments::referenced_attachment_ids;
use crate::content::skills::skill_summaries;
use crate::protocol::{
    MessageAttachment, MessageReplyRef, MessageSkillInput, PermissionMode, QueuedMessage, TabRecord,
};
use crate::sys::util::{lock_or_recover, now_ms, rand_hex};

use super::index::trim_non_empty;
use super::tab_messages::MutationOutcome;
use super::{EnqueueMessageError, StateStore, MAX_QUEUED_MESSAGES_PER_TAB};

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
    #[allow(clippy::too_many_arguments)]
    pub fn enqueue_message(
        &self,
        tab_id: &str,
        text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        reply_to: Option<MessageReplyRef>,
        client_mutation_id: Option<&str>,
    ) -> Result<(TabRecord, QueuedMessage), EnqueueMessageError> {
        let item = QueuedMessage {
            id: format!("q_{}", rand_hex(6)),
            text: text.to_string(),
            override_permission_mode,
            created_at: now_ms(),
            attachments: attachments.to_vec(),
            skills: skill_summaries(skills),
            reply_to,
            client_mutation_id: trim_non_empty(client_mutation_id),
        };
        let mut updated = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx
                .tabs
                .iter_mut()
                .find(|t| t.id == tab_id)
                .ok_or(EnqueueMessageError::NotFound)?;
            if tab.queued_messages.len() >= MAX_QUEUED_MESSAGES_PER_TAB {
                return Err(EnqueueMessageError::QueueFull);
            }
            tab.queued_messages.push(item.clone());
            tab.interrupted_by_restart = false;
            tab.updated_at = now_ms();
            let cloned = tab.clone();
            if !skills.is_empty() {
                idx.queued_skill_instructions
                    .insert(item.id.clone(), skills.to_vec());
            }
            if let Some(ref mut_id) = item.client_mutation_id {
                let slot = self.messages.get_or_insert_open(tab_id);
                let mut state = lock_or_recover(&slot.state);
                state.mutation_dedup.record(
                    mut_id.clone(),
                    MutationOutcome::Queued {
                        queued_message_id: item.id.clone(),
                    },
                );
            }
            idx.mark_index_dirty();
            cloned
        };
        self.messages.hydrate_tab_seq(&mut updated);
        self.schedule_save();
        Ok((updated, item))
    }

    pub fn remove_queued_message(&self, tab_id: &str, queued_id: &str) -> Option<TabRecord> {
        let mut updated = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            let removed_mut_ids: Vec<String> = tab
                .queued_messages
                .iter()
                .filter(|m| m.id == queued_id)
                .filter_map(|m| m.client_mutation_id.clone())
                .collect();
            tab.queued_messages.retain(|m| m.id != queued_id);
            tab.updated_at = now_ms();
            let cloned = tab.clone();
            idx.queued_skill_instructions.remove(queued_id);
            if !removed_mut_ids.is_empty() {
                if let Some(slot) = self.messages.get(tab_id) {
                    let mut state = lock_or_recover(&slot.state);
                    for mut_id in removed_mut_ids {
                        state
                            .mutation_dedup
                            .record(mut_id, MutationOutcome::Removed);
                    }
                }
            }
            idx.mark_index_dirty();
            cloned
        };
        self.messages.hydrate_tab_seq(&mut updated);
        self.schedule_save();
        Some(updated)
    }

    #[cfg(test)]
    pub fn pop_next_queued_message(
        &self,
        tab_id: &str,
    ) -> Option<(TabRecord, QueuedMessage, Vec<MessageSkillInput>)> {
        let (mut updated_tab, item, item_skills) = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            if tab.queued_messages.is_empty() {
                return None;
            }
            let item = tab.queued_messages.remove(0);
            tab.updated_at = now_ms();
            let updated_tab = tab.clone();
            let item_skills = idx
                .queued_skill_instructions
                .remove(&item.id)
                .unwrap_or_default();
            idx.mark_index_dirty();
            (updated_tab, item, item_skills)
        };
        self.messages.hydrate_tab_seq(&mut updated_tab);
        self.schedule_save();
        Some((updated_tab, item, item_skills))
    }

    #[allow(clippy::type_complexity)]
    pub fn pop_queued_messages(
        &self,
        tab_id: &str,
    ) -> Option<(TabRecord, Vec<(QueuedMessage, Vec<MessageSkillInput>)>)> {
        let (mut updated, popped, mutated) = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            if tab.queued_messages.is_empty() {
                (tab.clone(), Vec::new(), false)
            } else {
                let raw_popped = std::mem::take(&mut tab.queued_messages);
                tab.updated_at = now_ms();
                let cloned = tab.clone();
                let mut popped_with_skills = Vec::with_capacity(raw_popped.len());
                for item in raw_popped {
                    let item_skills = idx
                        .queued_skill_instructions
                        .remove(&item.id)
                        .unwrap_or_default();
                    popped_with_skills.push((item, item_skills));
                }
                idx.mark_index_dirty();
                (cloned, popped_with_skills, true)
            }
        };
        self.messages.hydrate_tab_seq(&mut updated);
        if mutated {
            self.schedule_save();
        }
        Some((updated, popped))
    }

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
