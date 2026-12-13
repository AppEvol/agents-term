use std::collections::{HashMap, HashSet};
use std::fs;
use std::time::{Duration, Instant};

use crate::content::attachments::normalize_attachments;
use crate::content::replies::normalize_persisted_reply_ref;
use crate::content::skills::normalize_persisted_skills;
use crate::protocol::{
    AgentKind, ChatMessage, MessageRole, MessageSkillInput, QueuedMessage, TabRecord,
};
use crate::sys::config::{home_dir, is_safe_note_id};
use crate::sys::util::{is_model_slash_command, now_ms, summarize_task_prompt};

use super::{CLOSED_TAB_RETENTION_MS, MAX_CLOSED_TABS, SAVE_DEBOUNCE};

pub(super) fn trim_non_empty(s: Option<&str>) -> Option<String> {
    s.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

pub(super) fn normalize_attached_note_ids(ids: Vec<String>) -> Vec<String> {
    let mut seen = HashSet::with_capacity(ids.len());
    let mut out = Vec::with_capacity(ids.len());
    for raw in ids {
        let trimmed = raw.trim();
        if is_safe_note_id(trimmed) && seen.insert(trimmed.to_string()) {
            out.push(trimmed.to_string());
        }
    }
    out
}

pub(super) fn derive_task_summary_from_messages(
    messages: &[ChatMessage],
    max_len: usize,
) -> Option<String> {
    for msg in messages {
        if msg.role != MessageRole::User {
            continue;
        }
        let trimmed = msg.text.trim();
        if trimmed.is_empty() || is_model_slash_command(trimmed) {
            continue;
        }
        if let Some(summary) = summarize_task_prompt(trimmed, max_len) {
            return Some(summary);
        }
    }
    None
}

pub fn default_agent_label(agent: &str) -> &str {
    match agent {
        AgentKind::CLAUDE => "Claude",
        AgentKind::CODEX => "Codex",
        AgentKind::AGY => "Antigravity",
        AgentKind::SHELL => "Shell",
        other => other,
    }
}

pub fn resolve_abs_path(raw: &str) -> String {
    let trimmed = raw.trim();
    let expanded = if trimmed == "~" {
        home_dir()
    } else if let Some(rest) = trimmed.strip_prefix("~/") {
        home_dir().join(rest)
    } else {
        std::path::PathBuf::from(trimmed)
    };
    let joined = if expanded.is_absolute() {
        expanded
    } else {
        std::env::current_dir()
            .unwrap_or_else(|_| home_dir())
            .join(expanded)
    };
    let mut normalized = std::path::PathBuf::new();
    for comp in joined.components() {
        match comp {
            std::path::Component::CurDir => {}
            std::path::Component::ParentDir => {
                normalized.pop();
            }
            other => normalized.push(other),
        }
    }
    if normalized.as_os_str().is_empty() {
        "/".to_string()
    } else {
        normalized.to_string_lossy().to_string()
    }
}

pub fn validate_working_dir(raw: &str) -> Result<String, String> {
    let resolved = resolve_abs_path(raw);
    match fs::metadata(&resolved) {
        Ok(meta) if meta.is_dir() => Ok(resolved),
        Ok(_) => Err(format!("Working directory is not a directory: {resolved}")),
        Err(_) => Err(format!("Working directory does not exist: {resolved}")),
    }
}

pub async fn validate_working_dir_async(raw: String) -> Result<String, String> {
    tokio::task::spawn_blocking(move || validate_working_dir(&raw))
        .await
        .map_err(|e| format!("Failed to validate working directory: {e}"))?
}

pub(super) fn normalize_queued_messages(items: Vec<QueuedMessage>) -> Vec<QueuedMessage> {
    let mut out = Vec::with_capacity(items.len());
    for mut item in items {
        item.id = item.id.trim().to_string();
        if item.id.is_empty() {
            continue;
        }
        item.attachments = normalize_attachments(item.attachments);
        item.skills = normalize_persisted_skills(item.skills);
        item.reply_to = normalize_persisted_reply_ref(item.reply_to);
        item.text = item.text.trim().to_string();
        if item.text.is_empty() && item.attachments.is_empty() {
            continue;
        }
        item.client_mutation_id = trim_non_empty(item.client_mutation_id.as_deref());
        if item.created_at <= 0 {
            item.created_at = now_ms();
        }
        out.push(item);
    }
    out
}

pub(super) fn sync_tab_message_meta(
    tabs: &mut [TabRecord],
    tab_id: &str,
    msgs: &[std::sync::Arc<ChatMessage>],
) {
    if let Some(tab) = tabs.iter_mut().find(|t| t.id == tab_id) {
        tab.message_count = msgs.len();
        tab.last_message_id = msgs.last().map(|m| m.id.clone());
    }
}

#[derive(Clone, Copy)]
pub(super) struct DirtyState {
    pub(super) revision: u64,
    pub(super) due_at: Instant,
    /// Earliest `due_at` requested by mutations arriving while a save snapshot is in flight.
    pub(super) post_snapshot_due_at: Option<Instant>,
}

pub(super) fn touch_dirty(slot: &mut Option<DirtyState>, revision: u64, delay: Duration) -> bool {
    let target = Instant::now() + delay;
    match slot {
        Some(state) => {
            let tightened = target < state.due_at;
            state.revision = revision;
            state.due_at = state.due_at.min(target);
            state.post_snapshot_due_at = Some(
                state
                    .post_snapshot_due_at
                    .map_or(target, |prev| prev.min(target)),
            );
            tightened
        }
        None => {
            *slot = Some(DirtyState {
                revision,
                due_at: target,
                post_snapshot_due_at: None,
            });
            true
        }
    }
}

pub(super) fn take_if_due(
    slot: &mut Option<DirtyState>,
    flush_all: bool,
    now: Instant,
) -> Option<u64> {
    let state = slot.as_mut()?;
    if flush_all || state.due_at <= now {
        state.post_snapshot_due_at = None;
        Some(state.revision)
    } else {
        None
    }
}

pub(super) fn finish_dirty_slot(slot: &mut Option<DirtyState>, saved_rev: u64) {
    if let Some(state) = slot.as_mut() {
        if state.revision == saved_rev {
            *slot = None;
        } else {
            state.due_at = state
                .post_snapshot_due_at
                .take()
                .unwrap_or_else(|| Instant::now() + SAVE_DEBOUNCE);
        }
    }
}

/// Lock domain 1: workspace active tab, open/closed tab records, queued skill instructions,
/// and workspace/index/deletion dirty state.
///
/// Lock order: `submit_lock` -> `workspace_publish_lock` -> `TabPublishLock` (at most one tab) ->
/// `WorkspaceIndex` -> `TabMessageRegistry` -> `TabMessageSlot::state`.
#[derive(Default)]
pub(super) struct WorkspaceIndex {
    pub(super) tabs: Vec<TabRecord>,
    pub(super) closed_tabs: Vec<TabRecord>,
    pub(super) active_tab_id: Option<String>,
    /// In-memory full skill instructions for currently queued messages, keyed by `QueuedMessage.id`.
    /// Persisted `QueuedMessage` records keep only lightweight `{id, name}` badges.
    pub(super) queued_skill_instructions: HashMap<String, Vec<MessageSkillInput>>,
    revision: u64,
    pub(super) workspace_dirty: Option<DirtyState>,
    pub(super) index_dirty: Option<DirtyState>,
    pub(super) deleted_tab_dirs: HashSet<String>,
    pub(super) deletions_due_at: Option<Instant>,
}

impl WorkspaceIndex {
    fn next_revision(&mut self) -> u64 {
        self.revision += 1;
        self.revision
    }

    pub(super) fn mark_workspace_dirty(&mut self) -> bool {
        let rev = self.next_revision();
        touch_dirty(&mut self.workspace_dirty, rev, SAVE_DEBOUNCE)
    }

    pub(super) fn set_active_tab_id(&mut self, next: Option<String>) {
        if self.active_tab_id != next {
            self.active_tab_id = next;
            self.mark_workspace_dirty();
        }
    }

    pub(super) fn mark_index_dirty(&mut self) -> bool {
        let rev = self.next_revision();
        touch_dirty(&mut self.index_dirty, rev, SAVE_DEBOUNCE)
    }

    pub(super) fn queue_tab_dir_deletion(&mut self, tab_id: String) {
        self.deleted_tab_dirs.insert(tab_id);
        let target = Instant::now() + SAVE_DEBOUNCE;
        self.deletions_due_at = Some(self.deletions_due_at.map_or(target, |d| d.min(target)));
    }

    pub(super) fn next_due_at(&self) -> Option<Instant> {
        let mut earliest: Option<Instant> = None;
        let mut consider = |t: Instant| {
            earliest = Some(earliest.map_or(t, |cur| cur.min(t)));
        };
        if let Some(s) = self.workspace_dirty {
            consider(s.due_at);
        }
        if let Some(s) = self.index_dirty {
            consider(s.due_at);
        }
        if !self.deleted_tab_dirs.is_empty() {
            if let Some(at) = self.deletions_due_at {
                consider(at);
            }
        }
        earliest
    }
}

pub(super) struct PruneResult {
    pub(super) changed: bool,
    pub(super) removed_ids: Vec<String>,
}

pub(super) fn prune_closed_tabs_locked(index: &mut WorkspaceIndex, now: i64) -> PruneResult {
    let open_ids: HashSet<String> = index.tabs.iter().map(|t| t.id.clone()).collect();

    index
        .closed_tabs
        .sort_by_key(|a| std::cmp::Reverse(a.closed_at.unwrap_or(0)));

    let before_len = index.closed_tabs.len();
    let mut seen: HashSet<String> = HashSet::new();
    let mut kept: Vec<TabRecord> = Vec::with_capacity(index.closed_tabs.len().min(MAX_CLOSED_TABS));
    let mut discarded_ids: Vec<String> = Vec::new();

    for tab in index.closed_tabs.drain(..) {
        let tab_id = tab.id.trim().to_string();
        let closed_at = tab.closed_at.unwrap_or(0);
        let expired = closed_at <= 0 || now.saturating_sub(closed_at) >= CLOSED_TAB_RETENTION_MS;
        let keep = !tab_id.is_empty()
            && !open_ids.contains(&tab_id)
            && !expired
            && kept.len() < MAX_CLOSED_TABS
            && seen.insert(tab_id.clone());
        if keep {
            kept.push(tab);
        } else if !tab_id.is_empty() {
            discarded_ids.push(tab_id);
        }
    }

    let changed = kept.len() != before_len;
    index.closed_tabs = kept;

    discarded_ids.retain(|id| !open_ids.contains(id) && !seen.contains(id));
    for id in &discarded_ids {
        index.queue_tab_dir_deletion(id.clone());
    }
    if changed {
        index.mark_index_dirty();
    }
    PruneResult {
        changed,
        removed_ids: discarded_ids,
    }
}
