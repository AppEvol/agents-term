//! The life of one turn: `start_turn*` records the user and assistant messages and launches the
//! harness or shell, and `finalize_turn` stores the outcome and drains the queue. Also answers the
//! `/model` command, which never starts a process.
//!
//! Requests that act on a turn from outside (submit, edit, interrupt, kill) live in `control.rs`.

use regex::Regex;
use std::sync::atomic::Ordering;
use std::sync::OnceLock;

use crate::content::attachments::{attachments_label, prompt_with_attachments};
use crate::content::replies::{
    latest_assistant_preview, message_reply_excerpt, prompt_with_prior_conversation,
    prompt_with_reply,
};
use crate::content::skills::{prompt_with_skills, skill_summaries};
use crate::harnesses;
use crate::harnesses::turn::{
    validate_model_name, GenerationSample, SessionUsageBaseline, TurnOutcome as HarnessTurnOutcome,
};
use crate::protocol::{
    AgentKind, AgentSessionRef, ChatMessage, DeniedAction, MessageAttachment, MessageReplyRef,
    MessageRole, MessageSegment, MessageSegmentType, MessageSkillInput, MessageStatus,
    PermissionMode, SendMessageResponse, TabPatch, TabRecord, TabStatus, UsageStats, WsServerEvent,
};
use crate::pty::shell::signal_process_group;
use crate::reminders::prompt_with_attached_notes;
use crate::store::RESTART_INTERRUPTED_REASON;
use crate::sys::config::home_dir;
use crate::sys::log::{log_error, log_info};
use crate::sys::util::{
    now_ms, pad_first_prompt_for_task_summary, strip_work_done_token, summarize_task_prompt,
    truncate, MutexExt,
};

use super::harness_process::StartTurnRequest;
use super::turns::{TakeTurnResult, TurnStreamFilters};
use super::AgentRunner;

fn model_cmd_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| crate::sys::util::compile_static_regex(r"(?i)^/model(?:\s+(.*))?$"))
}

fn model_reset_re() -> &'static Regex {
    static RE: OnceLock<Regex> = OnceLock::new();
    RE.get_or_init(|| crate::sys::util::compile_static_regex(r"(?i)^(?:default|reset|auto)$"))
}

/// Outcome data handed to [`AgentRunner::finalize_turn`] when a turn completes or is interrupted.
#[derive(Default)]
pub(super) struct TurnOutcome {
    pub(super) interrupted: bool,
    pub(super) exit_code: Option<i32>,
    pub(super) stderr_text: String,
    pub(super) duration_ms: i64,
    pub(super) session_ref: Option<AgentSessionRef>,
    pub(super) new_cwd: Option<String>,
    pub(super) usage: Option<UsageStats>,
    pub(super) denied_actions: Vec<DeniedAction>,
    pub(super) throughput: Option<GenerationSample>,
    pub(super) session_usage: Option<SessionUsageBaseline>,
}

impl TurnOutcome {
    pub(super) fn from_harness(
        interrupted: bool,
        exit_code: Option<i32>,
        stderr_text: String,
        duration_ms: i64,
        parsed: HarnessTurnOutcome,
    ) -> Self {
        Self {
            interrupted,
            exit_code,
            stderr_text,
            duration_ms,
            session_ref: parsed.session_ref,
            new_cwd: None,
            usage: parsed.usage,
            denied_actions: parsed.denied,
            throughput: parsed.throughput,
            session_usage: parsed.session_usage,
        }
    }
}

fn strip_work_done_from_message(msg: &mut ChatMessage) -> bool {
    let mut detected = false;
    if let Some(cleaned) = strip_work_done_token(&msg.text) {
        msg.text = cleaned;
        detected = true;
    }
    let needs_segment_check = msg.segments.iter().any(|s| {
        s.seg_type == MessageSegmentType::Text && s.text.as_deref().is_some_and(|t| t.contains('<'))
    });
    if needs_segment_check {
        let mut new_segments = Vec::with_capacity(msg.segments.len());
        for mut seg in std::mem::take(&mut msg.segments) {
            if seg.seg_type == MessageSegmentType::Text {
                if let Some(ref raw) = seg.text {
                    if let Some(cleaned) = strip_work_done_token(raw) {
                        detected = true;
                        if cleaned.is_empty() {
                            continue;
                        }
                        seg.text = Some(cleaned);
                    }
                }
            }
            new_segments.push(seg);
        }
        msg.segments = new_segments;
    }
    detected
}

impl AgentRunner {
    #[cfg(test)]
    pub fn start_turn(
        &self,
        tab: &TabRecord,
        prompt_text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
    ) -> SendMessageResponse {
        self.start_turn_with_mutations(
            tab,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
            None,
            &[],
        )
    }

    #[allow(clippy::too_many_arguments)]
    pub(super) fn start_turn_with_mutations(
        &self,
        tab: &TabRecord,
        prompt_text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        reply_to: Option<&MessageReplyRef>,
        mutation_ids: &[String],
    ) -> SendMessageResponse {
        self.start_turn_with_mutations_and_prior(
            tab,
            prompt_text,
            override_permission_mode,
            attachments,
            skills,
            reply_to,
            mutation_ids,
            &[],
        )
    }

    #[allow(clippy::too_many_arguments, clippy::too_many_lines)] // Turn startup validation, slash-command routing, and queue handoff.
    pub(super) fn start_turn_with_mutations_and_prior(
        &self,
        tab: &TabRecord,
        prompt_text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        reply_to: Option<&MessageReplyRef>,
        mutation_ids: &[String],
        prior_conversation: &[ChatMessage],
    ) -> SendMessageResponse {
        let tab_id = tab.id.clone();
        let agent = tab.agent.clone();

        let has_prior_task = self.store.get_messages(&tab_id).iter().any(|m| {
            let trimmed = m.text.trim();
            let has_text = !trimmed.is_empty() && !model_cmd_re().is_match(trimmed);
            let has_images = !m.attachments.is_empty();
            m.role == MessageRole::User && (has_text || has_images)
        });
        let is_first_task_prompt = !has_prior_task;

        let effective_mode = override_permission_mode.unwrap_or(tab.permission_mode);

        let now = now_ms();
        let mut user_message = Self::new_message(
            &tab_id,
            MessageRole::User,
            prompt_text,
            MessageStatus::Complete,
            now,
        );
        if !attachments.is_empty() {
            user_message.attachments = attachments.to_vec();
        }
        if !skills.is_empty() {
            user_message.skills = skill_summaries(skills);
        }
        let effective_reply = if !agent.is_shell() { reply_to } else { None };
        let reply_excerpt = effective_reply.map(|r| {
            self.store
                .get_message(&tab_id, &r.message_id)
                .map(|m| message_reply_excerpt(&m))
                .unwrap_or_else(|| r.preview.clone())
        });
        if let Some(r) = effective_reply {
            user_message.reply_to = Some(r.clone());
        }
        let mut distinct_muts: Vec<String> = Vec::with_capacity(mutation_ids.len());
        for id in mutation_ids {
            if !distinct_muts.iter().any(|existing| existing == id) {
                distinct_muts.push(id.clone());
            }
        }
        user_message.client_mutation_id = distinct_muts.first().cloned();
        if distinct_muts.len() > 1 {
            user_message.merged_client_mutation_ids = distinct_muts[1..].to_vec();
        }
        let mut assistant_message = Self::new_message(
            &tab_id,
            MessageRole::Assistant,
            "",
            MessageStatus::Streaming,
            now + 1,
        );
        if !agent.is_shell() {
            assistant_message.model = tab.model.clone().or_else(|| {
                crate::harnesses::models::get_cached_agent_models(&agent).default_model
            });
            assistant_message.permission_mode = Some(effective_mode);
        }
        if !agent.is_shell() {
            if let Some(caps) = model_cmd_re().captures(prompt_text.trim()) {
                let arg = caps.get(1).map(|m| m.as_str().trim()).unwrap_or("");
                return self.handle_model_command(
                    tab,
                    user_message,
                    assistant_message,
                    arg,
                    mutation_ids,
                );
            }
        }

        let preview = if prompt_text.trim().is_empty() && !attachments.is_empty() {
            attachments_label(attachments)
        } else {
            truncate(prompt_text, 120)
        };
        let has_summary = tab
            .task_summary
            .as_deref()
            .is_some_and(|s| !s.trim().is_empty());
        let task_summary = if !has_summary {
            summarize_task_prompt(prompt_text, 160).map(Some)
        } else {
            None
        };
        let working_tab = self.store.tab_publish_lock(&tab_id).and_then(|tab_pub| {
            let _pub_guard = tab_pub.lock();
            if let Some(seq) = self.store.add_message(&tab_id, user_message.clone()) {
                (self.broadcast)(WsServerEvent::MessageCreated {
                    tab_id: tab_id.clone(),
                    seq,
                    message: user_message.clone(),
                });
            }
            if let Some(seq) = self.store.add_message(&tab_id, assistant_message.clone()) {
                (self.broadcast)(WsServerEvent::MessageCreated {
                    tab_id: tab_id.clone(),
                    seq,
                    message: assistant_message.clone(),
                });
            }
            self.store.record_turn_mutations(
                &tab_id,
                mutation_ids,
                &user_message.id,
                &assistant_message.id,
            );
            self.store.update_tab(
                &tab_id,
                TabPatch {
                    status: Some(TabStatus::Working),
                    status_detail: Some(Some(format!("Starting {agent}…"))),
                    last_message_preview: Some(Some(preview)),
                    unread: Some(false),
                    interrupted_by_restart: Some(false),
                    task_summary,
                    ..Default::default()
                },
            )
        });
        if let Some(wt) = working_tab {
            self.broadcast_tab_updated(wt, false);
        }

        let raw_cwd = if !tab.cwd.trim().is_empty() {
            tab.cwd.trim().to_string()
        } else {
            home_dir().to_string_lossy().to_string()
        };

        let msg_id = assistant_message.id.clone();

        let response = SendMessageResponse::Immediate {
            user_message: Box::new(user_message),
            assistant_message: Box::new(assistant_message),
        };

        // Agents are handed any quoted reply excerpt, attached persistent notes, image file paths,
        // and active per-message skill instructions in the prompt sent to the CLI while keeping the
        // saved user message transcript clean.
        let attached_notes = if !agent.is_shell() {
            let note_ids = self
                .store
                .get_tab(&tab_id)
                .map(|t| t.attached_note_ids)
                .unwrap_or_else(|| tab.attached_note_ids.clone());
            if note_ids.is_empty() {
                Vec::new()
            } else {
                self.reminders
                    .as_ref()
                    .map(|r| r.get_many(&note_ids))
                    .unwrap_or_default()
            }
        } else {
            Vec::new()
        };
        let agent_prompt =
            prompt_with_reply(prompt_text, effective_reply.zip(reply_excerpt.as_deref()));
        let agent_prompt = prompt_with_attached_notes(&agent_prompt, &attached_notes);
        let agent_prompt = prompt_with_attachments(&agent_prompt, attachments);
        let agent_prompt = prompt_with_skills(&agent_prompt, skills);
        let agent_prompt = prompt_with_prior_conversation(&agent_prompt, prior_conversation);

        log_info(&format!(
            "Turn started tab={tab_id} msg={msg_id} agent={agent} model={:?} cwd={raw_cwd}",
            tab.model.as_deref()
        ));

        match agent.as_str() {
            AgentKind::SHELL => {
                self.run_shell_turn(tab.clone(), msg_id, prompt_text.to_string(), raw_cwd)
            }
            other => match harnesses::get(other) {
                Some(harness) => {
                    // The first prompt asks for a task summary; subsequent turns still attach a
                    // strip-only summary filter because the first prompt stays in context.
                    let cli_prompt = if is_first_task_prompt {
                        pad_first_prompt_for_task_summary(&agent_prompt)
                    } else {
                        agent_prompt
                    };
                    self.run_harness_turn(StartTurnRequest {
                        harness,
                        tab: tab.clone(),
                        msg_id,
                        prompt: cli_prompt,
                        cwd: raw_cwd,
                        permission_mode: effective_mode,
                        filters: TurnStreamFilters::new(is_first_task_prompt),
                    });
                }
                None => {
                    self.finish_turn_with_error(
                        &tab_id,
                        &msg_id,
                        &format!("Unsupported agent type: {other}"),
                    );
                }
            },
        }
        response
    }

    fn handle_model_command(
        &self,
        tab: &TabRecord,
        user_message: ChatMessage,
        mut assistant_message: ChatMessage,
        arg: &str,
        mutation_ids: &[String],
    ) -> SendMessageResponse {
        let tab_id = tab.id.as_str();
        let (updated_tab, reply) = if arg.is_empty() {
            let current = match tab.model.as_deref() {
                Some(m) if !m.is_empty() => format!("`{m}`"),
                _ => "CLI default".to_string(),
            };
            (
                None,
                format!(
                    "Current model for this tab: {current}. Use the model picker or send \
`/model <model-id>` (or `/model default`) to change it."
                ),
            )
        } else if model_reset_re().is_match(arg) {
            (
                self.store.update_tab(
                    tab_id,
                    TabPatch {
                        model: Some(None),
                        status: Some(TabStatus::Idle),
                        status_detail: Some(None),
                        last_message_preview: Some(Some("Model reset to default".to_string())),
                        unread: Some(false),
                        ..Default::default()
                    },
                ),
                "Model reset to CLI default for this tab.".to_string(),
            )
        } else if let Err(err) = validate_model_name(arg) {
            (None, err)
        } else {
            (
                self.store.update_tab(
                    tab_id,
                    TabPatch {
                        model: Some(Some(arg.to_string())),
                        status: Some(TabStatus::Idle),
                        status_detail: Some(None),
                        last_message_preview: Some(Some(format!("Model: {arg}"))),
                        unread: Some(false),
                        ..Default::default()
                    },
                ),
                format!(
                    "Model switched to `{arg}` for this tab. Subsequent messages will use this model."
                ),
            )
        };

        assistant_message.text = reply.clone();
        assistant_message.segments = vec![MessageSegment::text(reply)];
        assistant_message.status = MessageStatus::Complete;
        assistant_message.updated_at = now_ms();
        if let Some(tab_pub) = self.store.tab_publish_lock(tab_id) {
            let _pub_guard = tab_pub.lock();
            if let Some(seq) = self.store.add_message(tab_id, user_message.clone()) {
                (self.broadcast)(WsServerEvent::MessageCreated {
                    tab_id: tab_id.to_string(),
                    seq,
                    message: user_message.clone(),
                });
            }
            if let Some(seq) = self.store.add_message(tab_id, assistant_message.clone()) {
                (self.broadcast)(WsServerEvent::MessageCreated {
                    tab_id: tab_id.to_string(),
                    seq,
                    message: assistant_message.clone(),
                });
            }
            self.store.record_turn_mutations(
                tab_id,
                mutation_ids,
                &user_message.id,
                &assistant_message.id,
            );
        }
        self.store.flush_nonblocking();
        if let Some(ut) = updated_tab {
            self.broadcast_tab_updated(ut, true);
        }
        SendMessageResponse::Immediate {
            user_message: Box::new(user_message),
            assistant_message: Box::new(assistant_message),
        }
    }

    pub(super) fn finish_turn_with_error(&self, tab_id: &str, msg_id: &str, error_text: &str) {
        log_error(&format!(
            "Turn error tab={tab_id} msg={msg_id}: {error_text}"
        ));
        let updated_tab = self.store.tab_publish_lock(tab_id).and_then(|tab_pub| {
            let _pub_guard = tab_pub.lock();
            if let Some((merged_msg, seq, ())) = self.store.update_message(tab_id, msg_id, |m| {
                m.status = MessageStatus::Error;
                m.error = Some(error_text.to_string());
                m.updated_at = now_ms();
            }) {
                (self.broadcast)(WsServerEvent::MessageUpdated {
                    tab_id: tab_id.to_string(),
                    seq,
                    message: merged_msg.to_wire_summary(),
                });
            }
            self.store.update_tab(
                tab_id,
                TabPatch {
                    status: Some(TabStatus::Error),
                    status_detail: Some(None),
                    unread: Some(true),
                    ..Default::default()
                },
            )
        });
        self.store.flush_nonblocking();
        if let Some(ut) = updated_tab {
            self.broadcast_tab_updated(ut, true);
        }
        self.notify_if_idle();
    }

    #[allow(clippy::too_many_lines)] // Turn completion accounting, usage persistence, and queued-turn kickoff.
    pub(super) async fn finalize_turn(&self, tab_id: &str, msg_id: &str, outcome: TurnOutcome) {
        let TurnOutcome {
            interrupted,
            exit_code,
            stderr_text,
            duration_ms,
            session_ref,
            new_cwd,
            usage,
            denied_actions,
            throughput,
            session_usage,
        } = outcome;
        let (active_arc, newer_turn_running) =
            match self.turns.take_if_message_matches(tab_id, msg_id) {
                TakeTurnResult::Removed(arc) => (Some(arc), false),
                TakeTurnResult::NewerTurnRunning => (None, true),
                TakeTurnResult::NotFound => (None, false),
            };
        let mut drain_queue_on_exit = false;
        let mut shutdown_reason: Option<String> = None;
        let mut sign_in_required = false;
        let mut leftover = String::new();
        let mut work_done_detected = false;
        if let Some(ref a_arc) = active_arc {
            let mut a = a_arc.lock_recovered();
            a.cancel_escalation();
            drain_queue_on_exit = a.drain_queue_on_exit;
            sign_in_required = a.sign_in_required;
            shutdown_reason = a.interrupt_reason.clone();
            if let Some(pid) = a.pid {
                if interrupted {
                    // Final sweep to ensure zero orphan grandchildren remain in the process group (#52).
                    signal_process_group(pid, libc::SIGKILL);
                }
            }
            (leftover, work_done_detected) = a.flush_filters();
        }

        let Some(tab) = self.store.get_tab(tab_id) else {
            self.notify_if_idle();
            return;
        };
        if !leftover.is_empty() {
            self.emit_delta(tab_id, msg_id, Some(leftover), None, true);
        }

        let final_usage = match usage {
            Some(mut u) => {
                if u.duration_ms.is_none() {
                    u.duration_ms = Some(duration_ms);
                }
                u
            }
            None => UsageStats {
                duration_ms: Some(duration_ms),
                ..Default::default()
            },
        };

        let is_shell = tab.is_shell();
        let failed = exit_code.map(|c| c != 0).unwrap_or(false);
        let sign_in = sign_in_required
            .then(|| harnesses::get(&tab.agent))
            .flatten()
            .filter(|_| !interrupted);
        let is_shutdown_interrupt =
            shutdown_reason.is_some() || self.shutting_down.load(Ordering::SeqCst);
        let interrupted_by_restart = interrupted && !is_shell && is_shutdown_interrupt;

        struct FinalizedMeta {
            final_status: MessageStatus,
            tab_status: TabStatus,
            status_detail: Option<String>,
            preview: Option<String>,
        }

        let finalized = self.store.tab_publish_lock(tab_id).and_then(|tab_pub| {
            let _pub_guard = tab_pub.lock();
            let has_queued = self
                .store
                .get_tab(tab_id)
                .is_some_and(|t| !t.queued_messages.is_empty());
            let (merged_msg, seq, meta) = self.store.update_message(tab_id, msg_id, |m| {
                let mut done_detected = work_done_detected;
                if done_detected {
                    m.text = m.text.trim_end().to_string();
                    if let Some(last) = m.segments.last_mut() {
                        if last.seg_type == MessageSegmentType::Text {
                            let trimmed = last
                                .text
                                .as_deref()
                                .map(|s| s.trim_end().to_string())
                                .unwrap_or_default();
                            if trimmed.is_empty() {
                                m.segments.pop();
                            } else {
                                last.text = Some(trimmed);
                            }
                        }
                    }
                } else if !is_shell && strip_work_done_from_message(m) {
                    done_detected = true;
                }

                let denied = if !denied_actions.is_empty() {
                    denied_actions
                } else {
                    m.denied_actions.clone()
                };
                let turn_permission_mode = m.permission_mode.unwrap_or(tab.permission_mode);
                let denied_under_full_access = turn_permission_mode == PermissionMode::FullAccess;

                let mut final_status = MessageStatus::Complete;
                let mut final_error = m.error.clone();
                let mut tab_status = TabStatus::Idle;
                let mut status_detail: Option<String> = None;
                let mut sign_in_command: Option<String> = None;

                if let Some(harness) = sign_in {
                    // The CLI's own output (a sign-in URL it waited on, or a 401) is noise once
                    // the app offers to sign in, so it is replaced with a short explanation.
                    final_status = MessageStatus::Error;
                    final_error = Some(format!("{} is not signed in on this VM.", harness.name()));
                    sign_in_command = Some(harness.sign_in_command().to_string());
                    tab_status = TabStatus::Blocked;
                    status_detail = Some("Sign-in required".to_string());
                } else if interrupted {
                    final_status = MessageStatus::Interrupted;
                    tab_status = TabStatus::Idle;
                    for tc in &mut m.tool_calls {
                        if tc.status == crate::protocol::ToolCallStatus::Running {
                            tc.status = crate::protocol::ToolCallStatus::Stopped;
                        }
                    }
                    if final_error.is_none() {
                        if let Some(reason) = shutdown_reason {
                            final_error = Some(reason);
                        } else if self.shutting_down.load(Ordering::SeqCst) {
                            final_error = Some(RESTART_INTERRUPTED_REASON.to_string());
                        }
                    }
                } else if is_shell {
                    match exit_code {
                        Some(0) => {
                            final_status = MessageStatus::Complete;
                            final_error = None;
                            tab_status = TabStatus::Idle;
                        }
                        Some(code) => {
                            final_status = MessageStatus::Error;
                            final_error = Some(format!("Exited with code {code}"));
                            tab_status = TabStatus::Idle;
                        }
                        None => {
                            final_status = MessageStatus::Error;
                            final_error = Some(if !stderr_text.trim().is_empty() {
                                truncate(stderr_text.trim(), 240)
                            } else {
                                "Shell process terminated unexpectedly".to_string()
                            });
                            tab_status = TabStatus::Idle;
                        }
                    }
                } else if !denied.is_empty() && !denied_under_full_access {
                    final_status = MessageStatus::Complete;
                    tab_status = TabStatus::Blocked;
                    status_detail = Some("Waiting for approval".to_string());
                } else if failed && m.text.trim().is_empty() {
                    final_status = MessageStatus::Error;
                    // An error the CLI reported in its output (e.g. an unsupported model) explains
                    // the failure better than stderr chatter or the exit code.
                    final_error = final_error.or_else(|| {
                        Some(if !stderr_text.trim().is_empty() {
                            stderr_text.trim().to_string()
                        } else {
                            format!("Process exited with code {}", exit_code.unwrap_or(-1))
                        })
                    });
                    tab_status = TabStatus::Error;
                } else if failed && final_error.is_none() && !stderr_text.trim().is_empty() {
                    final_error = Some(format!(
                        "Exited with code {}: {}",
                        exit_code.unwrap_or(-1),
                        truncate(stderr_text.trim(), 240)
                    ));
                } else if !failed && done_detected && !has_queued {
                    tab_status = TabStatus::Done;
                    status_detail = Some("Task finished".to_string());
                }

                m.denied_actions = denied;
                m.status = final_status;
                m.error = final_error;
                m.sign_in_command = sign_in_command;
                if is_shell && !interrupted {
                    if let Some(code) = exit_code {
                        m.exit_code = Some(code);
                    }
                }
                m.usage = Some(final_usage);
                m.updated_at = now_ms();

                let preview = latest_assistant_preview(m, 120);

                FinalizedMeta {
                    final_status,
                    tab_status,
                    status_detail,
                    preview,
                }
            })?;

            (self.broadcast)(WsServerEvent::MessageUpdated {
                tab_id: tab_id.to_string(),
                seq,
                message: merged_msg.to_wire_summary(),
            });

            let updated_tab = if newer_turn_running {
                None
            } else {
                let mut patch = TabPatch {
                    status: Some(meta.tab_status),
                    status_detail: Some(meta.status_detail.clone()),
                    unread: Some(true),
                    interrupted_by_restart: Some(interrupted_by_restart),
                    session_ref: session_ref.map(Some),
                    cwd: new_cwd,
                    last_message_preview: meta.preview.clone().map(Some),
                    ..Default::default()
                };
                if let Some(mut su) = session_usage {
                    if interrupted || failed || meta.final_status != MessageStatus::Complete {
                        su.valid = false;
                    }
                    patch.session_usage = Some(Some(su));
                } else if (interrupted || failed) && !is_shell {
                    if let Some(mut existing_su) = tab.session_usage.clone() {
                        if existing_su.valid {
                            existing_su.valid = false;
                            patch.session_usage = Some(Some(existing_su));
                        }
                    }
                }
                self.store.update_tab(tab_id, patch)
            };

            Some((merged_msg.model, meta, updated_tab))
        });

        let Some((final_model, meta, updated_tab)) = finalized else {
            self.notify_if_idle();
            return;
        };

        log_info(&format!(
            "Turn finished tab={tab_id} msg={msg_id} status={} tab_status={} exit_code={exit_code:?} interrupted={interrupted} duration_ms={duration_ms}",
            meta.final_status, meta.tab_status
        ));

        if !interrupted && !failed && meta.final_status == MessageStatus::Complete {
            if let (Some(model), Some(sample)) = (final_model.as_deref(), throughput) {
                if let Some(rates) = self.store.record_throughput(
                    &tab.agent,
                    model,
                    sample.output_tokens,
                    sample.duration_ms,
                ) {
                    (self.broadcast)(WsServerEvent::ModelThroughput { throughput: rates });
                }
            }
        }
        if let Err(err) = self.store.save_now_async().await {
            log_error(&format!("Immediate store flush failed: {err}"));
        }

        if let Some(ref ut) = updated_tab {
            self.broadcast_tab_updated(ut.clone(), true);
        }

        if !newer_turn_running {
            let has_queue = updated_tab
                .as_ref()
                .is_some_and(|t| !t.queued_messages.is_empty());
            let should_drain = (!interrupted
                && matches!(meta.tab_status, TabStatus::Idle | TabStatus::Done))
                || (interrupted && drain_queue_on_exit);
            if should_drain && has_queue {
                self.drain_and_start_queued(tab_id);
            }
        }
        self.notify_if_idle();
    }
}
