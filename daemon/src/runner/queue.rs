//! Runner side of a tab's prompt queue: enqueueing while a turn runs, editing or removing queued
//! prompts, and combining and starting them once the tab is free.
//!
//! The queued messages themselves are stored by `store/queue.rs` and [`crate::store::StateStore`];
//! this module adds the locking, broadcasts and turn starts around them. Submitting, editing and
//! interrupting turns lives in `control.rs`.

use crate::content::attachments::remove_attachment_files_async;
use crate::content::skills::merge_queued_skills;
use crate::protocol::{
    MessageAttachment, MessageReplyRef, MessageSkillInput, PermissionMode, QueuedMessage,
    SendMessageResponse, TabRecord,
};
use crate::store::{EnqueueMessageError, UpdateQueuedMessageError};
use crate::sys::util::MutexExt;

use super::AgentRunner;

pub(super) struct CombinedQueuedMessages {
    pub(super) text: String,
    pub(super) override_permission_mode: Option<PermissionMode>,
    pub(super) attachments: Vec<MessageAttachment>,
    pub(super) skills: Vec<MessageSkillInput>,
    pub(super) reply_to: Option<MessageReplyRef>,
}

impl AgentRunner {
    #[cfg(test)]
    pub fn enqueue_message(
        &self,
        tab_id: &str,
        prompt_text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        client_mutation_id: Option<&str>,
    ) -> Result<SendMessageResponse, EnqueueMessageError> {
        let _submit_guard = self.submit_lock.lock_recovered();
        if let Some(mut_id) = client_mutation_id {
            if let Some(existing) = self.store.resolve_mutation_send_response(tab_id, mut_id) {
                return Ok(existing);
            }
        }
        self.enqueue_message_locked(
            tab_id,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
            None,
            client_mutation_id,
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) fn enqueue_message_locked(
        &self,
        tab_id: &str,
        prompt_text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        reply_to: Option<&MessageReplyRef>,
        client_mutation_id: Option<&str>,
    ) -> Result<SendMessageResponse, EnqueueMessageError> {
        let (updated_tab, queued_item) = self.store.enqueue_message(
            tab_id,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
            reply_to.cloned(),
            client_mutation_id,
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

    pub async fn update_queued_message(
        &self,
        tab_id: &str,
        queued_id: &str,
        text: &str,
        attachments: &[MessageAttachment],
        reply_to: Option<MessageReplyRef>,
    ) -> Result<TabRecord, UpdateQueuedMessageError> {
        let result = {
            let _submit_guard = self.submit_lock.lock_recovered();
            let res =
                self.store
                    .update_queued_message(tab_id, queued_id, text, attachments, reply_to)?;
            self.broadcast_tab_updated(res.tab.clone(), false);
            res
        };
        if !result.removed_attachments.is_empty() {
            remove_attachment_files_async(tab_id.to_string(), result.removed_attachments).await;
        }
        Ok(result.tab)
    }

    pub(super) fn combine_queued_messages(
        items: &[(QueuedMessage, Vec<MessageSkillInput>)],
    ) -> CombinedQueuedMessages {
        let attachments: Vec<MessageAttachment> = items
            .iter()
            .flat_map(|(m, _)| m.attachments.iter().cloned())
            .collect();
        let texts: Vec<&str> = items
            .iter()
            .map(|(m, _)| m.text.trim())
            .filter(|s| !s.is_empty())
            .collect();
        let overrides: Vec<PermissionMode> = items
            .iter()
            .filter_map(|(m, _)| m.override_permission_mode)
            .collect();
        let override_permission_mode = if overrides.contains(&PermissionMode::FullAccess) {
            Some(PermissionMode::FullAccess)
        } else {
            overrides.last().copied()
        };
        let skills = merge_queued_skills(items.iter().map(|(_, s)| s.clone()));
        let reply_to = items.iter().find_map(|(m, _)| m.reply_to.clone());
        CombinedQueuedMessages {
            text: texts.join("\n\n"),
            override_permission_mode,
            attachments,
            skills,
            reply_to,
        }
    }

    pub fn drain_and_start_queued(&self, tab_id: &str) -> Option<SendMessageResponse> {
        let _submit_guard = self.submit_lock.lock_recovered();
        self.drain_and_start_queued_locked(tab_id)
    }

    pub(super) fn drain_and_start_queued_locked(
        &self,
        tab_id: &str,
    ) -> Option<SendMessageResponse> {
        let is_shell = self.store.get_tab(tab_id)?.is_shell();
        if is_shell {
            loop {
                let (updated_tab, item, item_skills) =
                    self.store.pop_next_queued_message(tab_id)?;
                let text = item.text.trim().to_string();
                let override_mode = item.override_permission_mode;
                let mutation_ids: Vec<String> = item.client_mutation_id.into_iter().collect();
                self.broadcast_tab_updated(updated_tab.clone(), false);
                if text.is_empty() && item.attachments.is_empty() {
                    self.store.mark_mutations_removed(tab_id, &mutation_ids);
                    continue;
                }
                return Some(self.start_turn_with_mutations(
                    &updated_tab,
                    &text,
                    override_mode,
                    &item.attachments,
                    &item_skills,
                    None,
                    &mutation_ids,
                ));
            }
        }
        let (updated_tab, popped) = self.store.pop_queued_messages(tab_id)?;
        if popped.is_empty() {
            return None;
        }
        let mutation_ids: Vec<String> = popped
            .iter()
            .filter_map(|(m, _)| m.client_mutation_id.clone())
            .collect();
        let combined = Self::combine_queued_messages(&popped);
        if combined.text.is_empty() && combined.attachments.is_empty() {
            self.store.mark_mutations_removed(tab_id, &mutation_ids);
            self.broadcast_tab_updated(updated_tab, false);
            return None;
        }
        Some(self.start_turn_with_mutations(
            &updated_tab,
            &combined.text,
            combined.override_permission_mode,
            &combined.attachments,
            &combined.skills,
            combined.reply_to.as_ref(),
            &mutation_ids,
        ))
    }
}
