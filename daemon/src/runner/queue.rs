use std::fs;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::content::attachments::remove_attachment_files_async;
use crate::content::skills::merge_queued_skills;
use crate::protocol::{
    MessageAttachment, MessageSkillInput, MessageStatus, PermissionMode, QueuedMessage,
    SendMessageResponse, TabPatch, TabRecord, TabStatus,
};
use crate::pty::shell::signal_process_group;
use crate::store::{EnqueueMessageError, MutationOutcome, RESTART_INTERRUPTED_REASON};
use crate::sys::log::{log_info, log_warn};
use crate::sys::util::{lock_or_recover, now_ms, MutexExt};

use super::{ActiveTurn, AgentRunner, ShellSessionEntry};

impl AgentRunner {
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
            let mut signalled: Vec<(String, String, Option<u32>, bool)> =
                Vec::with_capacity(entries.len());
            for (tab_id, turn_arc) in entries {
                let (msg_id, pid, is_shell) = {
                    let mut turn = lock_or_recover(&turn_arc);
                    turn.cancel_escalation();
                    let msg_id = turn.assistant_msg_id.clone();
                    let pid = turn.pid;
                    let is_shell = turn.agent == crate::protocol::AgentKind::SHELL;
                    log_warn(&format!(
                        "Stopping active turn tab={tab_id} msg={msg_id} agent={} pid={:?}",
                        turn.agent, pid
                    ));
                    turn.interrupted = true;
                    turn.interrupt_reason = Some(RESTART_INTERRUPTED_REASON.to_string());
                    turn.send_signal(libc::SIGTERM);
                    (msg_id, pid, is_shell)
                };
                signalled.push((tab_id, msg_id, pid, is_shell));
            }
            if signalled.iter().any(|(_, _, pid, _)| pid.is_some()) {
                tokio::time::sleep(Duration::from_millis(100)).await;
                for (_, _, pid, _) in &signalled {
                    if let Some(p) = *pid {
                        signal_process_group(p, libc::SIGKILL);
                    }
                }
            }
            for (tab_id, msg_id, _, is_shell) in signalled {
                // Persist explicit restart interruption reason before daemon exits (#61).
                let mut msgs = self.store.get_messages(&tab_id);
                if let Some(m) = msgs.iter_mut().find(|m| m.id == msg_id) {
                    if m.status == MessageStatus::Streaming
                        || (m.status == MessageStatus::Interrupted && m.error.is_none())
                    {
                        m.status = MessageStatus::Interrupted;
                        m.error = Some(RESTART_INTERRUPTED_REASON.to_string());
                        m.updated_at = now_ms();
                        self.store.replace_message(&tab_id, m.clone());
                    }
                }
                let _ = self.store.update_tab(
                    &tab_id,
                    TabPatch {
                        status: Some(TabStatus::Idle),
                        status_detail: Some(None),
                        interrupted_by_restart: Some(!is_shell),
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
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        client_mutation_id: Option<&str>,
    ) -> Result<SendMessageResponse, EnqueueMessageError> {
        let _submit_guard = self.submit_lock.lock_recovered();
        let tab_id = tab.id.as_str();
        if let Some(mut_id) = client_mutation_id {
            if let Some(existing) = self.store.resolve_mutation_send_response(tab_id, mut_id) {
                return Ok(existing);
            }
        }
        let Some(fresh_tab) = self.store.get_tab(tab_id) else {
            return Err(EnqueueMessageError::NotFound);
        };
        if self.is_running(tab_id) {
            return match self.enqueue_message_locked(
                tab_id,
                prompt_text,
                override_permission_mode,
                attachments,
                skills,
                client_mutation_id,
            ) {
                Ok(resp) => Ok(resp),
                Err(EnqueueMessageError::QueueFull) => Err(EnqueueMessageError::QueueFull),
                Err(EnqueueMessageError::NotFound) => {
                    Ok(SendMessageResponse::NotQueued { queued: false })
                }
            };
        }
        if !fresh_tab.queued_messages.is_empty() {
            self.enqueue_message_locked(
                tab_id,
                prompt_text,
                override_permission_mode,
                attachments,
                skills,
                client_mutation_id,
            )?;
            if let Some(res) = self.drain_and_start_queued_locked(tab_id) {
                return Ok(res);
            }
        }
        let mutation_ids: Vec<String> =
            client_mutation_id.map(str::to_string).into_iter().collect();
        Ok(self.start_turn_with_mutations(
            &fresh_tab,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
            &mutation_ids,
        ))
    }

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
            client_mutation_id,
        )
    }

    fn enqueue_message_locked(
        &self,
        tab_id: &str,
        prompt_text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        client_mutation_id: Option<&str>,
    ) -> Result<SendMessageResponse, EnqueueMessageError> {
        let (updated_tab, queued_item) = self.store.enqueue_message(
            tab_id,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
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

    #[allow(clippy::type_complexity)]
    pub(super) fn combine_queued_messages(
        items: &[(QueuedMessage, Vec<MessageSkillInput>)],
    ) -> (
        String,
        Option<PermissionMode>,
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
        let overrides: Vec<PermissionMode> = items
            .iter()
            .filter_map(|(m, _)| m.override_permission_mode)
            .collect();
        let combined_override = if overrides.contains(&PermissionMode::FullAccess) {
            Some(PermissionMode::FullAccess)
        } else {
            overrides.last().copied()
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
        let _submit_guard = self.submit_lock.lock_recovered();
        self.drain_and_start_queued_locked(tab_id)
    }

    fn drain_and_start_queued_locked(&self, tab_id: &str) -> Option<SendMessageResponse> {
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
        let (combined_text, combined_override, attachments, skills) =
            Self::combine_queued_messages(&popped);
        if combined_text.is_empty() && attachments.is_empty() {
            self.store.mark_mutations_removed(tab_id, &mutation_ids);
            self.broadcast_tab_updated(updated_tab, false);
            return None;
        }
        Some(self.start_turn_with_mutations(
            &updated_tab,
            &combined_text,
            combined_override,
            &attachments,
            &skills,
            &mutation_ids,
        ))
    }

    /// Marks the running turn on `tab_id` as needing sign-in and stops its process, so a CLI
    /// waiting for a sign-in code it cannot read does not hold the tab until it times out.
    pub(super) fn stop_for_sign_in(&self, tab_id: &str) {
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

    #[allow(clippy::too_many_arguments)]
    pub fn interrupt(
        &self,
        tab_id: &str,
        process_queue: bool,
        text: Option<&str>,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        client_mutation_id: Option<&str>,
    ) -> Result<bool, EnqueueMessageError> {
        let _submit_guard = self.submit_lock.lock_recovered();
        let text = text.map(str::trim).unwrap_or("");
        let has_prompt = !text.is_empty() || !attachments.is_empty();
        if has_prompt {
            if let Some(mut_id) = client_mutation_id {
                match self.store.lookup_mutation(tab_id, mut_id) {
                    Some(MutationOutcome::Turn { .. } | MutationOutcome::Removed) => {
                        // Already dispatched into a turn or explicitly removed: never re-enqueue
                        // and never interrupt the newly running turn.
                        return Ok(false);
                    }
                    Some(MutationOutcome::Queued { .. }) => {
                        // Already queued behind the older turn; skip re-enqueue and fall through
                        // to ensure the older turn is interrupted / drains on exit.
                    }
                    None => {
                        self.enqueue_message_locked(
                            tab_id,
                            text,
                            override_permission_mode,
                            attachments,
                            skills,
                            Some(mut_id),
                        )?;
                    }
                }
            } else {
                self.enqueue_message_locked(
                    tab_id,
                    text,
                    override_permission_mode,
                    attachments,
                    skills,
                    None,
                )?;
            }
        }

        let turn_arc = self.active.lock_recovered().get(tab_id).cloned();
        let Some(turn_arc) = turn_arc else {
            if process_queue && self.drain_and_start_queued_locked(tab_id).is_some() {
                return Ok(true);
            }
            if let Some(idle) = self.store.update_tab(
                tab_id,
                TabPatch {
                    status: Some(TabStatus::Idle),
                    status_detail: Some(None),
                    interrupted_by_restart: Some(false),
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
                let is_shell = turn.agent == crate::protocol::AgentKind::SHELL;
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
        if let Some(update) = self.store.set_tab_status_and_detail(
            tab_id,
            TabStatus::Working,
            Some(detail.to_string()),
        ) {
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
}
