//! [`StateStore`] methods that create, list, update, close and revive tabs.

use std::path::Path;
use std::sync::atomic::Ordering;
use std::sync::Arc;

use crate::protocol::{
    AgentKind, ClosedTabSummary, MessageStatus, PermissionMode, ShellMode, TabPatch, TabRecord,
    TabStatus, TabsResponse,
};
use crate::sys::config::home_dir;
use crate::sys::util::{lock_or_recover, now_ms, rand_hex};
#[cfg(any(test, feature = "bench-support"))]
use crate::sys::working_dir::validate_working_dir;
use crate::sys::working_dir::{resolve_abs_path, validate_working_dir_async};

use super::index::{normalize_attached_note_ids, prune_closed_tabs_locked, trim_non_empty};
use super::tab_messages::{MutationOutcome, TabMessageSlot};
use super::{
    CreateTabError, ReviveTabError, StateStore, TabStatusUpdate, UpdateTabError,
    CLOSED_INTERRUPTED_REASON, MAX_OPEN_TABS, SAVE_DEBOUNCE,
};

impl StateStore {
    /// Returns the number of currently open tabs without cloning tab records or pruning closed tabs.
    pub fn open_tab_count(&self) -> usize {
        lock_or_recover(&self.index).tabs.len()
    }

    pub fn list_tabs(&self) -> TabsResponse {
        let (result, pruned) = {
            let mut idx = lock_or_recover(&self.index);
            let pruned = prune_closed_tabs_locked(&mut idx, now_ms());
            if !pruned.removed_ids.is_empty() {
                self.messages.remove_tabs(&pruned.removed_ids);
            }
            let active = idx
                .active_tab_id
                .clone()
                .or_else(|| idx.tabs.first().map(|t| t.id.clone()));
            let mut tabs = idx.tabs.clone();
            self.messages.hydrate_tabs_seq(&mut tabs);
            (
                TabsResponse {
                    tabs,
                    active_tab_id: active,
                    closed_tabs: idx.closed_tabs.iter().map(ClosedTabSummary::from).collect(),
                },
                pruned.changed,
            )
        };
        if pruned {
            self.schedule_save();
        }
        result
    }

    pub fn list_closed_tabs(&self) -> Vec<ClosedTabSummary> {
        let (closed, pruned) = {
            let mut idx = lock_or_recover(&self.index);
            let pruned = prune_closed_tabs_locked(&mut idx, now_ms());
            if !pruned.removed_ids.is_empty() {
                self.messages.remove_tabs(&pruned.removed_ids);
            }
            (
                idx.closed_tabs.iter().map(ClosedTabSummary::from).collect(),
                pruned.changed,
            )
        };
        if pruned {
            self.schedule_save();
        }
        closed
    }

    pub fn get_tab(&self, tab_id: &str) -> Option<TabRecord> {
        let mut tab = {
            let idx = lock_or_recover(&self.index);
            idx.tabs.iter().find(|t| t.id == tab_id).cloned()?
        };
        self.messages.hydrate_tab_seq(&mut tab);
        Some(tab)
    }

    #[cfg(any(test, feature = "bench-support"))]
    #[allow(clippy::too_many_arguments)]
    pub fn create_tab(
        &self,
        agent: &str,
        title: Option<&str>,
        cwd: Option<&str>,
        permission_mode: Option<PermissionMode>,
        model: Option<&str>,
        system_prompt: Option<&str>,
        shell_mode: Option<ShellMode>,
    ) -> Result<TabRecord, CreateTabError> {
        let resolved_shell_mode = Self::resolve_shell_mode(agent, shell_mode);
        let requested_cwd = if resolved_shell_mode == Some(ShellMode::Pty) {
            None
        } else {
            cwd
        };
        let resolved_cwd = match trim_non_empty(requested_cwd) {
            Some(raw_cwd) => validate_working_dir(&raw_cwd).map_err(CreateTabError::InvalidCwd)?,
            None => resolve_abs_path(&home_dir().to_string_lossy()),
        };
        self.create_tab_with_cwd(
            agent,
            title,
            resolved_cwd,
            permission_mode,
            model,
            system_prompt,
            resolved_shell_mode,
        )
    }

    /// Validates and resolves `cwd` asynchronously on Tokio's blocking pool so callers can
    /// acquire `lock_workspace_publish()` only around the synchronous tab insert + broadcast.
    pub async fn resolve_new_tab_cwd_async(cwd: Option<&str>) -> Result<String, CreateTabError> {
        match trim_non_empty(cwd) {
            Some(raw_cwd) => validate_working_dir_async(raw_cwd)
                .await
                .map_err(CreateTabError::InvalidCwd),
            None => Ok(resolve_abs_path(&home_dir().to_string_lossy())),
        }
    }

    /// Async version of `create_tab` that validates `cwd` on Tokio's blocking pool so HTTP
    /// handler tasks never stall on synchronous `fs::metadata`.
    #[cfg(test)]
    #[allow(clippy::too_many_arguments)]
    pub async fn create_tab_async(
        &self,
        agent: &str,
        title: Option<&str>,
        cwd: Option<&str>,
        permission_mode: Option<PermissionMode>,
        model: Option<&str>,
        system_prompt: Option<&str>,
        shell_mode: Option<ShellMode>,
    ) -> Result<TabRecord, CreateTabError> {
        let requested_cwd = if Self::resolve_shell_mode(agent, shell_mode) == Some(ShellMode::Pty) {
            None
        } else {
            cwd
        };
        let resolved_cwd = Self::resolve_new_tab_cwd_async(requested_cwd).await?;
        self.create_tab_with_resolved_cwd(
            agent,
            title,
            resolved_cwd,
            permission_mode,
            model,
            system_prompt,
            shell_mode,
        )
    }

    /// Synchronous tab creation using an already-validated `resolved_cwd` (e.g. from
    /// [`Self::resolve_new_tab_cwd_async`]), safe to call while holding
    /// `lock_workspace_publish()`.
    #[allow(clippy::too_many_arguments)]
    pub fn create_tab_with_resolved_cwd(
        &self,
        agent: &str,
        title: Option<&str>,
        resolved_cwd: String,
        permission_mode: Option<PermissionMode>,
        model: Option<&str>,
        system_prompt: Option<&str>,
        shell_mode: Option<ShellMode>,
    ) -> Result<TabRecord, CreateTabError> {
        let resolved_shell_mode = Self::resolve_shell_mode(agent, shell_mode);
        self.create_tab_with_cwd(
            agent,
            title,
            resolved_cwd,
            permission_mode,
            model,
            system_prompt,
            resolved_shell_mode,
        )
    }

    fn resolve_shell_mode(agent: &str, shell_mode: Option<ShellMode>) -> Option<ShellMode> {
        if agent == AgentKind::SHELL {
            Some(shell_mode.unwrap_or(ShellMode::Command))
        } else {
            None
        }
    }

    pub fn default_tab_title(agent: &str, shell_mode: Option<ShellMode>, cwd: &str) -> String {
        let resolved_shell_mode = Self::resolve_shell_mode(agent, shell_mode);
        if resolved_shell_mode == Some(ShellMode::Pty) {
            return "Terminal".to_string();
        }
        let folder = Path::new(cwd)
            .file_name()
            .and_then(|s| s.to_str())
            .filter(|s| !s.is_empty())
            .unwrap_or(cwd);
        let default_label = AgentKind::default_label(agent);
        format!("{default_label} · {folder}")
    }

    #[allow(clippy::too_many_arguments)]
    fn create_tab_with_cwd(
        &self,
        agent: &str,
        title: Option<&str>,
        resolved_cwd: String,
        permission_mode: Option<PermissionMode>,
        model: Option<&str>,
        system_prompt: Option<&str>,
        resolved_shell_mode: Option<ShellMode>,
    ) -> Result<TabRecord, CreateTabError> {
        let now = now_ms();
        let tab_id = format!("tab_{}", rand_hex(6));
        let resolved_title = trim_non_empty(title)
            .unwrap_or_else(|| Self::default_tab_title(agent, resolved_shell_mode, &resolved_cwd));
        let resolved_perm = permission_mode.unwrap_or(PermissionMode::FullAccess);
        let resolved_model = trim_non_empty(model);
        let resolved_sp = if agent == AgentKind::SHELL {
            None
        } else {
            trim_non_empty(system_prompt)
        };

        let tab = TabRecord {
            id: tab_id.clone(),
            title: resolved_title,
            agent: AgentKind::from(agent),
            cwd: resolved_cwd,
            permission_mode: resolved_perm,
            model: resolved_model,
            system_prompt: resolved_sp,
            shell_mode: resolved_shell_mode,
            status: TabStatus::Idle,
            status_detail: None,
            session_ref: None,
            unread: false,
            pinned: false,
            interrupted_by_restart: false,
            last_message_preview: None,
            task_summary: None,
            queued_messages: Vec::new(),
            created_at: now,
            updated_at: now,
            closed_at: None,
            session_usage: None,
            message_count: 0,
            last_message_id: None,
            seq: 0,
            attached_note_ids: Vec::new(),
        };

        {
            let mut idx = lock_or_recover(&self.index);
            if idx.tabs.len() >= MAX_OPEN_TABS {
                return Err(CreateTabError::OpenTabLimitReached);
            }
            idx.tabs.push(tab.clone());
            self.messages
                .insert(tab_id.clone(), Arc::new(TabMessageSlot::new_open(0, true)));
            idx.set_active_tab_id(Some(tab_id.clone()));
            idx.mark_index_dirty();
            idx.deleted_tab_dirs.remove(&tab_id);
        }
        self.schedule_save();
        Ok(tab)
    }

    fn apply_tab_patch(tab: &mut TabRecord, patch: TabPatch) {
        if let Some(title) = patch.title {
            tab.title = title;
        }
        if let Some(cwd) = patch.cwd {
            tab.cwd = cwd;
        }
        if let Some(pm) = patch.permission_mode {
            tab.permission_mode = pm;
        }
        if let Some(model) = patch.model {
            tab.model = model;
        }
        if let Some(sp) = patch.system_prompt {
            tab.system_prompt = sp;
        }
        if let Some(status) = patch.status {
            tab.status = status;
        }
        if let Some(detail) = patch.status_detail {
            tab.status_detail = detail;
        }
        if let Some(sref) = patch.session_ref {
            tab.session_ref = sref;
        }
        if let Some(su) = patch.session_usage {
            tab.session_usage = su;
        }
        if let Some(unread) = patch.unread {
            tab.unread = unread;
        }
        if let Some(pinned) = patch.pinned {
            tab.pinned = pinned;
        }
        if let Some(interrupted_by_restart) = patch.interrupted_by_restart {
            tab.interrupted_by_restart = interrupted_by_restart;
        }
        if let Some(preview) = patch.last_message_preview {
            tab.last_message_preview = preview;
        }
        if let Some(summary) = patch.task_summary {
            tab.task_summary = summary;
        }
        if let Some(note_ids) = patch.attached_note_ids {
            tab.attached_note_ids = if tab.is_shell() {
                Vec::new()
            } else {
                normalize_attached_note_ids(note_ids)
            };
        }
        tab.updated_at = now_ms();
    }

    pub fn update_tab(&self, tab_id: &str, patch: TabPatch) -> Option<TabRecord> {
        let mut updated = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            Self::apply_tab_patch(tab, patch);
            let cloned = tab.clone();
            idx.mark_index_dirty();
            cloned
        };
        self.messages.hydrate_tab_seq(&mut updated);
        self.schedule_save();
        Some(updated)
    }

    /// Updates a tab from an external REST `PATCH` request, atomically enforcing folder-change
    /// preconditions (disallowed on PTY tabs, while running, or after the first message) and
    /// keeping an auto-generated default title in sync with a newly chosen folder.
    pub fn update_tab_checked(
        &self,
        tab_id: &str,
        mut patch: TabPatch,
    ) -> Result<TabRecord, UpdateTabError> {
        let mut updated = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx
                .tabs
                .iter_mut()
                .find(|t| t.id == tab_id)
                .ok_or(UpdateTabError::NotFound)?;
            if let Some(ref new_cwd) = patch.cwd {
                if tab.is_pty_shell() {
                    return Err(UpdateTabError::PtyFolderUnsupported);
                }
                if *new_cwd != tab.cwd {
                    if tab.status == TabStatus::Working {
                        return Err(UpdateTabError::TabRunning);
                    }
                    if tab.message_count > 0
                        || tab.session_ref.is_some()
                        || !tab.queued_messages.is_empty()
                    {
                        return Err(UpdateTabError::HasMessages);
                    }
                    if patch.title.is_none()
                        && tab.title
                            == Self::default_tab_title(tab.agent.as_str(), tab.shell_mode, &tab.cwd)
                    {
                        patch.title = Some(Self::default_tab_title(
                            tab.agent.as_str(),
                            tab.shell_mode,
                            new_cwd,
                        ));
                    }
                }
            }
            Self::apply_tab_patch(tab, patch);
            let cloned = tab.clone();
            idx.mark_index_dirty();
            cloned
        };
        self.messages.hydrate_tab_seq(&mut updated);
        self.schedule_save();
        Ok(updated)
    }

    /// Updates only a tab's ephemeral `status_detail` in memory without cloning the full
    /// `TabRecord` or dirtying `tabs.jsonl` on disk. Returns `None` if the tab does not exist
    /// or already has the same `status_detail`.
    pub fn set_tab_status_detail(
        &self,
        tab_id: &str,
        detail: Option<String>,
    ) -> Option<TabStatusUpdate> {
        let mut idx = lock_or_recover(&self.index);
        let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
        if tab.status_detail == detail {
            return None;
        }
        let updated_at = now_ms();
        tab.status_detail = detail.clone();
        tab.updated_at = updated_at;
        Some(TabStatusUpdate {
            tab_id: tab.id.clone(),
            status: tab.status,
            status_detail: detail,
            updated_at,
        })
    }

    /// Updates a tab's `status` and `status_detail` in place, returning the lightweight status
    /// update when either field changed. Only marks `tabs.jsonl` dirty when `status` itself
    /// changed (`status_detail` is ephemeral progress text cleared on restart).
    pub fn set_tab_status_and_detail(
        &self,
        tab_id: &str,
        status: TabStatus,
        detail: Option<String>,
    ) -> Option<TabStatusUpdate> {
        let (update, persist) = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
            let status_changed = tab.status != status;
            let detail_changed = tab.status_detail != detail;
            if !status_changed && !detail_changed {
                return None;
            }
            let updated_at = now_ms();
            if status_changed {
                tab.status = status;
            }
            tab.status_detail = detail.clone();
            tab.updated_at = updated_at;
            let update = TabStatusUpdate {
                tab_id: tab.id.clone(),
                status: tab.status,
                status_detail: detail,
                updated_at,
            };
            if status_changed {
                idx.mark_index_dirty();
            }
            (update, status_changed)
        };
        if persist {
            self.schedule_save();
        }
        Some(update)
    }

    pub fn active_tab_id(&self) -> Option<String> {
        lock_or_recover(&self.index).active_tab_id.clone()
    }

    /// Removes a newly created tab that failed to finish initializing without recording it in
    /// `closed_tabs`, restoring `restore_active_tab_id` if it is still open.
    pub fn discard_tab(&self, tab_id: &str, restore_active_tab_id: Option<&str>) {
        let removed = {
            let mut idx = lock_or_recover(&self.index);
            let Some(pos) = idx.tabs.iter().position(|t| t.id == tab_id) else {
                return;
            };
            let tab = idx.tabs.remove(pos);
            for q in tab.queued_messages {
                idx.queued_skill_instructions.remove(&q.id);
            }
            if idx.active_tab_id.as_deref() == Some(tab_id) {
                let restored = restore_active_tab_id
                    .filter(|id| idx.tabs.iter().any(|t| t.id == *id))
                    .map(str::to_string)
                    .or_else(|| idx.tabs.last().map(|t| t.id.clone()));
                idx.set_active_tab_id(restored);
            }
            self.messages.remove_tabs(&[tab_id.to_string()]);
            idx.mark_index_dirty();
            true
        };
        if removed {
            self.schedule_save();
        }
    }

    pub fn delete_tab(&self, tab_id: &str) -> Option<(ClosedTabSummary, Vec<String>)> {
        let archived = {
            let mut idx = lock_or_recover(&self.index);
            let pos = idx.tabs.iter().position(|t| t.id == tab_id)?;
            let mut tab = idx.tabs.remove(pos);
            if idx.active_tab_id.as_deref() == Some(tab_id) {
                let next_active = idx.tabs.last().map(|t| t.id.clone());
                idx.set_active_tab_id(next_active);
            }
            let now = now_ms();
            let mut removed_mut_ids = Vec::new();
            for q in tab.queued_messages.drain(..) {
                idx.queued_skill_instructions.remove(&q.id);
                if let Some(mut_id) = q.client_mutation_id {
                    removed_mut_ids.push(mut_id);
                }
            }
            if let Some(slot) = self.messages.get(tab_id) {
                let mut state = lock_or_recover(&slot.state);
                state.is_open = false;
                let msgs_len = state.messages.len();
                if state.message_seqs.len() < msgs_len {
                    let cur_seq = slot.seq_load();
                    state.message_seqs.resize(msgs_len, cur_seq);
                }
                let mut dirty_ids = Vec::new();
                for msg_idx in 0..msgs_len {
                    if state.messages[msg_idx].status == MessageStatus::Streaming {
                        let msg = Arc::make_mut(&mut state.messages[msg_idx]);
                        let has_err = msg
                            .error
                            .as_deref()
                            .map(|s| !s.trim().is_empty())
                            .unwrap_or(false);
                        msg.status = MessageStatus::Interrupted;
                        if !has_err {
                            msg.error = Some(CLOSED_INTERRUPTED_REASON.to_string());
                        }
                        msg.updated_at = now;
                        let msg_id = msg.id.clone();
                        let seq = slot.bump_seq_locked(&state);
                        state.message_seqs[msg_idx] = seq;
                        dirty_ids.push(msg_id);
                    }
                }
                if !dirty_ids.is_empty() {
                    for msg_id in dirty_ids {
                        state.mark_msg_dirty(msg_id, SAVE_DEBOUNCE);
                    }
                    slot.set_dirty_hint(true);
                }
                for mut_id in removed_mut_ids {
                    state
                        .mutation_dedup
                        .record(mut_id, MutationOutcome::Removed);
                }
                tab.seq = slot.seq_load();
            }
            if tab.status == TabStatus::Working {
                tab.status = TabStatus::Idle;
                tab.status_detail = None;
            }
            tab.unread = false;
            tab.pinned = false;
            tab.interrupted_by_restart = false;
            tab.attached_note_ids.clear();
            tab.closed_at = Some(now);
            idx.closed_tabs.retain(|t| t.id != tab_id);
            let summary = ClosedTabSummary::from(&tab);
            idx.closed_tabs.insert(0, tab);
            idx.mark_index_dirty();
            let pruned = prune_closed_tabs_locked(&mut idx, now);
            if !pruned.removed_ids.is_empty() {
                self.messages.remove_tabs(&pruned.removed_ids);
            }
            (summary, pruned.removed_ids)
        };
        self.schedule_save();
        Some(archived)
    }

    pub fn revive_tab(&self, tab_id: &str) -> Result<TabRecord, ReviveTabError> {
        let now = now_ms();
        let outcome = {
            let mut idx = lock_or_recover(&self.index);
            let pruned = prune_closed_tabs_locked(&mut idx, now);
            if !pruned.removed_ids.is_empty() {
                self.messages.remove_tabs(&pruned.removed_ids);
            }
            let Some(pos) = idx.closed_tabs.iter().position(|t| t.id == tab_id) else {
                drop(idx);
                if pruned.changed {
                    self.schedule_save();
                }
                return Err(ReviveTabError::NotFound);
            };
            if idx.tabs.len() >= MAX_OPEN_TABS {
                drop(idx);
                if pruned.changed {
                    self.schedule_save();
                }
                return Err(ReviveTabError::OpenTabLimitReached);
            }
            let mut tab = idx.closed_tabs.remove(pos);
            tab.closed_at = None;
            if tab.status == TabStatus::Working {
                tab.status = TabStatus::Idle;
                tab.status_detail = None;
            }
            tab.unread = false;
            tab.pinned = false;
            tab.interrupted_by_restart = false;
            tab.attached_note_ids.clear();
            let mut removed_mut_ids = Vec::new();
            for q in tab.queued_messages.drain(..) {
                idx.queued_skill_instructions.remove(&q.id);
                if let Some(mut_id) = q.client_mutation_id {
                    removed_mut_ids.push(mut_id);
                }
            }
            tab.updated_at = now;
            let slot = self.messages.get_or_insert_open(tab_id);
            {
                let mut state = lock_or_recover(&slot.state);
                state.is_open = true;
                for mut_id in removed_mut_ids {
                    state
                        .mutation_dedup
                        .record(mut_id, MutationOutcome::Removed);
                }
                let msgs_len = state.messages.len();
                tab.message_count = msgs_len;
                tab.last_message_id = state.messages.last().map(|m| m.id.clone());
                let mut cur_seq = slot.seq_load();
                if cur_seq == 0 && msgs_len > 0 {
                    cur_seq = msgs_len as u64;
                    slot.seq.store(cur_seq, Ordering::Release);
                }
                if state.message_seqs.len() != msgs_len {
                    state.message_seqs = (1..=msgs_len as u64).collect();
                    cur_seq = cur_seq.max(msgs_len as u64);
                    slot.seq.store(cur_seq, Ordering::Release);
                }
                tab.seq = cur_seq;
            }
            idx.tabs.push(tab.clone());
            idx.set_active_tab_id(Some(tab_id.to_string()));
            idx.mark_index_dirty();
            idx.deleted_tab_dirs.remove(tab_id);
            Ok(tab)
        };
        if outcome.is_ok() {
            self.schedule_save();
        }
        outcome
    }
}
