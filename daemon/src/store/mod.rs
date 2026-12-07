use serde_json::Value;
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::Path;
use std::sync::mpsc;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use std::{fs, io};

mod persistence;
mod throughput;
use persistence::{SaveRequest, StoreFiles};

use crate::content::attachments::normalize_attachments;
use crate::content::skills::{normalize_persisted_skills, skill_summaries};
use crate::protocol::{
    AgentKind, ChatMessage, ClosedTabSummary, MessageAttachment, MessageRole, MessageSegment,
    MessageSegmentType, MessageSkillInput, MessageStatus, ModelThroughput, PermissionMode,
    QueuedMessage, SendMessageResponse, ShellMode, TabPatch, TabRecord, TabStatus, TabsResponse,
    ToolCallItem,
};
use crate::sys::config::{
    agents_term_home, home_dir, is_safe_tab_id, quarantine_corrupt_file, sweep_stale_tmp_files,
    write_atomic_file,
};
use crate::sys::failpoint;
use crate::sys::log::{log_error, log_warn};
use crate::sys::util::{
    derive_task_summary_from_messages, lock_or_recover, now_ms, rand_hex,
    sanitize_persisted_assistant_text, strip_work_done_token,
};

pub const RESTART_INTERRUPTED_REASON: &str = "Interrupted because the VM daemon restarted";
const CLOSED_INTERRUPTED_REASON: &str = "Interrupted when tab was closed";
pub const WORKSPACE_SCHEMA_VERSION: u32 = 1;
pub const MAX_OPEN_TABS: usize = 10;
pub const MAX_CLOSED_TABS: usize = 50;
pub const MAX_QUEUED_MESSAGES_PER_TAB: usize = 32;
pub const MAX_MUTATIONS_PER_TAB: usize = 128;
pub const CLOSED_TAB_RETENTION_MS: i64 = 24 * 60 * 60 * 1000;
pub const DEFAULT_MESSAGES_PAGE_LIMIT: usize = 20;
pub const MAX_MESSAGES_PAGE_LIMIT: usize = 200;
const SAVE_DEBOUNCE: Duration = Duration::from_millis(250);
const STREAMING_SAVE_DEBOUNCE: Duration = Duration::from_secs(3);

/// Result of a paginated or incremental query against a tab's append-only message list.
#[derive(Clone, Debug, PartialEq)]
pub struct MessagesPage {
    pub messages: Vec<ChatMessage>,
    pub has_more: bool,
    pub total_count: usize,
    pub incremental: bool,
    pub prev_message_id: Option<String>,
}

/// Atomic snapshot of a tab record, its requested message page, and the sequence metadata
/// captured under a single `StoreInner` lock acquisition.
#[derive(Clone, Debug, PartialEq)]
pub struct TabMessagesSnapshot {
    pub tab: TabRecord,
    pub page: MessagesPage,
    pub seq: u64,
    pub stream_epoch: String,
}

fn sync_tab_message_meta(tabs: &mut [TabRecord], tab_id: &str, msgs: &[Arc<ChatMessage>]) {
    if let Some(tab) = tabs.iter_mut().find(|t| t.id == tab_id) {
        tab.message_count = msgs.len();
        tab.last_message_id = msgs.last().map(|m| m.id.clone());
    }
}

fn bump_tab_seq_locked(tabs: &mut [TabRecord], tab_id: &str) -> Option<u64> {
    let tab = tabs.iter_mut().find(|t| t.id == tab_id)?;
    tab.seq = tab.seq.saturating_add(1);
    Some(tab.seq)
}
const PRUNE_INTERVAL: Duration = Duration::from_secs(15 * 60);

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TabStatusUpdate {
    pub tab_id: String,
    pub status: TabStatus,
    pub status_detail: Option<String>,
    pub updated_at: i64,
}

#[derive(Debug, Clone, PartialEq, Eq, thiserror::Error)]
pub enum CreateTabError {
    #[error("{0}")]
    InvalidCwd(String),
    #[error("Open tab limit reached")]
    OpenTabLimitReached,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum ReviveTabError {
    #[error("Closed tab not found or expired")]
    NotFound,
    #[error("Open tab limit reached")]
    OpenTabLimitReached,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, thiserror::Error)]
pub enum EnqueueMessageError {
    #[error("Tab not found")]
    NotFound,
    #[error("Message queue is full")]
    QueueFull,
}

pub fn default_agent_label(agent: &str) -> &str {
    if let Some(harness) = crate::harnesses::get(agent) {
        return harness.label();
    }
    match agent {
        AgentKind::SHELL => "Shell",
        other => other,
    }
}

fn trim_non_empty(s: Option<&str>) -> Option<String> {
    s.map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

fn sanitize_persisted_assistant_message(msg: &mut ChatMessage) -> bool {
    if msg.role != MessageRole::Assistant {
        return false;
    }
    let mut modified = false;
    if let Some(cleaned) = sanitize_persisted_assistant_text(&msg.text) {
        if cleaned != msg.text {
            msg.text = cleaned;
            modified = true;
        }
    }
    let needs_segment_check = msg.segments.iter().any(|s| {
        s.seg_type == MessageSegmentType::Text && s.text.as_deref().is_some_and(|t| t.contains('<'))
    });
    if needs_segment_check {
        let mut saw_visible_text = false;
        let mut new_segments = Vec::with_capacity(msg.segments.len());
        let mut segs_modified = false;
        for mut seg in std::mem::take(&mut msg.segments) {
            if seg.seg_type == MessageSegmentType::Text {
                if let Some(ref raw) = seg.text {
                    let cleaned_opt = if !saw_visible_text {
                        sanitize_persisted_assistant_text(raw)
                    } else {
                        strip_work_done_token(raw)
                    };
                    if let Some(cleaned) = cleaned_opt {
                        if cleaned != *raw {
                            segs_modified = true;
                            if cleaned.is_empty() {
                                continue;
                            }
                            if !cleaned.trim().is_empty() {
                                saw_visible_text = true;
                            }
                            seg.text = Some(cleaned);
                        } else if !raw.trim().is_empty() {
                            saw_visible_text = true;
                        }
                    } else if !raw.trim().is_empty() {
                        saw_visible_text = true;
                    }
                }
            }
            new_segments.push(seg);
        }
        msg.segments = new_segments;
        if segs_modified {
            modified = true;
        }
    }
    modified
}

/// Recorded outcome for an idempotent prompt mutation (`clientMutationId`) on a tab.
#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MutationOutcome {
    Queued {
        queued_message_id: String,
    },
    Turn {
        user_message_id: String,
        assistant_message_id: String,
    },
    Removed,
}

#[derive(Default)]
struct TabMutationDedup {
    order: VecDeque<String>,
    entries: HashMap<String, MutationOutcome>,
}

impl TabMutationDedup {
    fn get(&self, id: &str) -> Option<&MutationOutcome> {
        self.entries.get(id)
    }

    fn record(&mut self, id: String, outcome: MutationOutcome) {
        if let Some(existing) = self.entries.get_mut(&id) {
            *existing = outcome;
            return;
        }
        while self.entries.len() >= MAX_MUTATIONS_PER_TAB {
            let Some(oldest) = self.order.pop_front() else {
                break;
            };
            self.entries.remove(&oldest);
        }
        self.order.push_back(id.clone());
        self.entries.insert(id, outcome);
    }

    fn rebuild(msgs: &[ChatMessage], queued: &[QueuedMessage]) -> Self {
        let mut dedup = Self::default();
        for (idx, msg) in msgs.iter().enumerate() {
            if msg.role != MessageRole::User {
                continue;
            }
            let mut_ids: Vec<String> = msg
                .client_mutation_id
                .as_deref()
                .into_iter()
                .chain(msg.merged_client_mutation_ids.iter().map(String::as_str))
                .filter_map(|id| trim_non_empty(Some(id)))
                .collect();
            if mut_ids.is_empty() {
                continue;
            }
            if let Some(assistant) = msgs[idx + 1..]
                .iter()
                .take_while(|m| m.role != MessageRole::User)
                .find(|m| m.role == MessageRole::Assistant)
            {
                for mut_id in mut_ids {
                    dedup.record(
                        mut_id,
                        MutationOutcome::Turn {
                            user_message_id: msg.id.clone(),
                            assistant_message_id: assistant.id.clone(),
                        },
                    );
                }
            }
        }
        for q in queued {
            if let Some(mut_id) = trim_non_empty(q.client_mutation_id.as_deref()) {
                dedup.record(
                    mut_id,
                    MutationOutcome::Queued {
                        queued_message_id: q.id.clone(),
                    },
                );
            }
        }
        dedup
    }

    #[cfg(test)]
    fn len(&self) -> usize {
        self.entries.len()
    }
}

fn normalize_queued_messages(items: Vec<QueuedMessage>) -> Vec<QueuedMessage> {
    let mut out = Vec::with_capacity(items.len());
    for mut item in items {
        item.id = item.id.trim().to_string();
        if item.id.is_empty() {
            continue;
        }
        item.attachments = normalize_attachments(item.attachments);
        item.skills = normalize_persisted_skills(item.skills);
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

#[derive(Clone, Copy)]
pub(super) struct DirtyState {
    pub(super) revision: u64,
    pub(super) due_at: Instant,
    /// Earliest `due_at` requested by mutations arriving while a save snapshot is in flight.
    pub(super) post_snapshot_due_at: Option<Instant>,
}

#[derive(Default)]
struct StoreInner {
    throughput: throughput::Throughput,
    tabs: Vec<TabRecord>,
    closed_tabs: Vec<TabRecord>,
    active_tab_id: Option<String>,
    messages_by_tab: HashMap<String, Vec<Arc<ChatMessage>>>,
    /// Per-message `updated_seq` in lockstep with `messages_by_tab` (in-memory only).
    message_seq_by_tab: HashMap<String, Vec<u64>>,
    /// In-memory full skill instructions for currently queued messages, keyed by `QueuedMessage.id`.
    /// Persisted `QueuedMessage` records keep only lightweight `{id, name}` badges.
    queued_skill_instructions: HashMap<String, Vec<MessageSkillInput>>,
    /// Per-tab bounded deduplication table for idempotent prompt mutations (`clientMutationId`).
    mutation_dedup_by_tab: HashMap<String, TabMutationDedup>,
    revision: u64,
    workspace_dirty: Option<DirtyState>,
    index_dirty: Option<DirtyState>,
    throughput_dirty: Option<DirtyState>,
    dirty_message_tabs: HashMap<String, DirtyState>,
    deleted_tab_dirs: HashSet<String>,
    deletions_due_at: Option<Instant>,
}

impl StoreInner {
    fn next_revision(&mut self) -> u64 {
        self.revision += 1;
        self.revision
    }

    fn touch_dirty(slot: &mut Option<DirtyState>, revision: u64, delay: Duration) -> bool {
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

    fn mark_throughput_dirty(&mut self) -> bool {
        let rev = self.next_revision();
        Self::touch_dirty(&mut self.throughput_dirty, rev, SAVE_DEBOUNCE)
    }

    fn mark_workspace_dirty(&mut self) -> bool {
        let rev = self.next_revision();
        Self::touch_dirty(&mut self.workspace_dirty, rev, SAVE_DEBOUNCE)
    }

    fn set_active_tab_id(&mut self, next: Option<String>) {
        if self.active_tab_id != next {
            self.active_tab_id = next;
            self.mark_workspace_dirty();
        }
    }

    fn mark_index_dirty(&mut self) -> bool {
        let rev = self.next_revision();
        Self::touch_dirty(&mut self.index_dirty, rev, SAVE_DEBOUNCE)
    }

    fn mark_messages_dirty_with_delay(&mut self, tab_id: &str, delay: Duration) -> bool {
        let rev = self.next_revision();
        let target = Instant::now() + delay;
        if let Some(state) = self.dirty_message_tabs.get_mut(tab_id) {
            let tightened = target < state.due_at;
            state.revision = rev;
            state.due_at = state.due_at.min(target);
            state.post_snapshot_due_at = Some(
                state
                    .post_snapshot_due_at
                    .map_or(target, |prev| prev.min(target)),
            );
            tightened
        } else {
            self.dirty_message_tabs.insert(
                tab_id.to_owned(),
                DirtyState {
                    revision: rev,
                    due_at: target,
                    post_snapshot_due_at: None,
                },
            );
            true
        }
    }

    fn mark_messages_dirty(&mut self, tab_id: &str) -> bool {
        self.mark_messages_dirty_with_delay(tab_id, SAVE_DEBOUNCE)
    }

    fn mark_messages_dirty_streaming(&mut self, tab_id: &str) -> bool {
        self.mark_messages_dirty_with_delay(tab_id, STREAMING_SAVE_DEBOUNCE)
    }

    fn queue_tab_dir_deletion(&mut self, tab_id: String) {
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
        if let Some(s) = self.throughput_dirty {
            consider(s.due_at);
        }
        for s in self.dirty_message_tabs.values() {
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

struct PruneResult {
    changed: bool,
    removed_ids: Vec<String>,
}

fn prune_closed_tabs_locked(inner: &mut StoreInner, now: i64) -> PruneResult {
    let open_ids: HashSet<String> = inner.tabs.iter().map(|t| t.id.clone()).collect();

    inner
        .closed_tabs
        .sort_by_key(|a| std::cmp::Reverse(a.closed_at.unwrap_or(0)));

    let before_len = inner.closed_tabs.len();
    let mut seen: HashSet<String> = HashSet::new();
    let mut kept: Vec<TabRecord> = Vec::with_capacity(inner.closed_tabs.len().min(MAX_CLOSED_TABS));
    let mut discarded_ids: Vec<String> = Vec::new();

    for tab in inner.closed_tabs.drain(..) {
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
    inner.closed_tabs = kept;

    discarded_ids.retain(|id| !open_ids.contains(id) && !seen.contains(id));
    for id in &discarded_ids {
        inner.messages_by_tab.remove(id);
        inner.message_seq_by_tab.remove(id);
        inner.mutation_dedup_by_tab.remove(id);
        inner.dirty_message_tabs.remove(id);
        inner.queue_tab_dir_deletion(id.clone());
    }
    if changed {
        inner.mark_index_dirty();
    }
    PruneResult {
        changed,
        removed_ids: discarded_ids,
    }
}

#[derive(Clone)]
pub struct StateStore {
    inner: Arc<Mutex<StoreInner>>,
    writer: mpsc::SyncSender<SaveRequest>,
    stream_epoch: Arc<String>,
    publish_lock: Arc<Mutex<()>>,
}

impl StateStore {
    pub fn new() -> Self {
        Self::open(StoreFiles::new(agents_term_home()), write_atomic_file)
    }

    pub fn stream_epoch(&self) -> String {
        (*self.stream_epoch).clone()
    }

    /// Serializes sequenced store mutations + WS broadcasts (and WS Snapshot + client subscribe)
    /// so every connected WS client observes per-tab events in strict `seq` order without gaps.
    ///
    /// Lock ordering: `publish_lock` -> `StoreInner` (released) -> `ws_clients` (released).
    /// Never hold this guard across `.await` or disk I/O.
    pub fn lock_publish(&self) -> std::sync::MutexGuard<'_, ()> {
        lock_or_recover(&self.publish_lock)
    }

    pub(crate) fn open_in(root: std::path::PathBuf) -> Self {
        Self::open(StoreFiles::new(root), write_atomic_file)
    }

    pub(crate) fn open_with_writer(
        root: std::path::PathBuf,
        write: impl Fn(&Path, &[u8], u32) -> io::Result<()> + Send + 'static,
    ) -> Self {
        Self::open(StoreFiles::new(root), write)
    }

    fn open(
        files: StoreFiles,
        write: impl Fn(&Path, &[u8], u32) -> io::Result<()> + Send + 'static,
    ) -> Self {
        let (writer, requests) = mpsc::sync_channel(1);
        let store = Self {
            inner: Arc::default(),
            writer,
            stream_epoch: Arc::new(rand_hex(8)),
            publish_lock: Arc::new(Mutex::new(())),
        };
        let recovered = store.load(&files);
        let inner = store.inner.clone();
        std::thread::Builder::new()
            .name("store-writer".to_string())
            .spawn(move || {
                persistence::run_writer(
                    requests,
                    || lock_or_recover(&inner).next_due_at(),
                    |flush_all| files.save(&inner, &write, flush_all),
                )
            })
            .expect("failed to spawn the store writer thread");
        if recovered {
            if let Err(err) = store.save_now() {
                log_error(&format!("Startup recovery save failed: {err}"));
            }
        }
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let prune_clone = store.clone();
            handle.spawn(async move {
                prune_clone.prune_loop().await;
            });
        }
        store
    }

    async fn prune_loop(&self) {
        let mut interval = tokio::time::interval(PRUNE_INTERVAL);
        interval.tick().await;
        loop {
            interval.tick().await;
            self.prune_expired_closed_tabs();
            let dirty = {
                let mut inner = lock_or_recover(&self.inner);
                if inner.throughput.prune(now_ms()) {
                    inner.mark_throughput_dirty();
                    true
                } else {
                    false
                }
            };
            if dirty {
                self.schedule_save();
            }
        }
    }

    pub fn prune_expired_closed_tabs(&self) -> bool {
        let changed = {
            let mut inner = lock_or_recover(&self.inner);
            prune_closed_tabs_locked(&mut inner, now_ms()).changed
        };
        if changed {
            self.schedule_save();
        }
        changed
    }

    fn load(&self, files: &StoreFiles) -> bool {
        let index_path = files.index_path();
        let ws_path = files.workspace_path();
        let now = now_ms();
        // Clean up any leftover `.*.tmp.*` files from an earlier crash before loading.
        sweep_stale_tmp_files(&files.root, true);
        let (mut throughput, mut recovered_any) = match fs::read(files.throughput_path()) {
            Ok(raw) => match serde_json::from_slice::<throughput::Throughput>(&raw) {
                Ok(parsed) => (parsed, false),
                // Discard legacy v1 samples recorded with wall-clock / cumulative formulas
                // and rewrite the file cleanly in v2 format.
                Err(_) => (throughput::Throughput::default(), true),
            },
            Err(_) => (throughput::Throughput::default(), false),
        };
        recovered_any |= throughput.prune(now);
        {
            let mut inner = lock_or_recover(&self.inner);
            inner.throughput = throughput;
            if recovered_any {
                inner.mark_throughput_dirty();
            }
        }
        if !index_path.exists() && !ws_path.exists() {
            return recovered_any;
        }
        let mut index_dirty = false;
        let mut dirty_message_tabs: HashSet<String> = HashSet::new();

        let saved_active_tab_id = fs::read_to_string(&ws_path)
            .ok()
            .and_then(|raw| serde_json::from_str::<Value>(&raw).ok())
            .and_then(|v| {
                v.get("activeTabId")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| is_safe_tab_id(s))
                    .map(str::to_string)
            });
        let mut tabs: Vec<TabRecord> = Vec::new();
        let mut closed_tabs: Vec<TabRecord> = Vec::new();
        // Only sweep unrecognized tab directories when `tabs.jsonl` exists and parsed cleanly
        // with zero malformed/unreadable lines, so an I/O error or corrupt index can never wipe
        // existing tab histories, attachments, or artifacts.
        let mut allow_orphan_dir_sweep = false;

        let index_read = failpoint::check_io("store.read_index", &index_path)
            .and_then(|()| fs::read_to_string(&index_path));
        match index_read {
            Ok(raw_lines) => {
                let mut had_corrupt_lines = false;
                for (line_no, line) in raw_lines.lines().enumerate() {
                    let trimmed = line.trim();
                    if trimmed.is_empty() {
                        continue;
                    }
                    let Ok(Value::Object(mut obj)) = serde_json::from_str::<Value>(trimmed) else {
                        log_warn(&format!(
                            "Ignoring malformed line {} in {}",
                            line_no + 1,
                            index_path.display()
                        ));
                        had_corrupt_lines = true;
                        continue;
                    };
                    let state_field = obj
                        .remove("state")
                        .and_then(|v| v.as_str().map(str::to_string));
                    let is_closed = state_field.as_deref() == Some("closed");

                    let Ok(mut tab) = serde_json::from_value::<TabRecord>(Value::Object(obj))
                    else {
                        log_warn(&format!(
                            "Ignoring unreadable tab record at line {} in {}",
                            line_no + 1,
                            index_path.display()
                        ));
                        had_corrupt_lines = true;
                        continue;
                    };
                    if !is_safe_tab_id(&tab.id) {
                        log_warn(&format!(
                            "Ignoring tab record with unsafe id at line {} in {}",
                            line_no + 1,
                            index_path.display()
                        ));
                        had_corrupt_lines = true;
                        continue;
                    }

                    if is_closed {
                        tab.queued_messages.clear();
                        tab.unread = false;
                        if tab.interrupted_by_restart {
                            tab.interrupted_by_restart = false;
                            recovered_any = true;
                            index_dirty = true;
                        }
                        if tab.status == TabStatus::Working {
                            tab.status = TabStatus::Idle;
                            tab.status_detail = None;
                            recovered_any = true;
                            index_dirty = true;
                        }
                        if tab.closed_at.is_none() {
                            tab.closed_at = Some(if tab.updated_at > 0 {
                                tab.updated_at
                            } else {
                                now
                            });
                            recovered_any = true;
                            index_dirty = true;
                        }
                        closed_tabs.push(tab);
                    } else {
                        tab.closed_at = None;
                        tab.queued_messages = normalize_queued_messages(tab.queued_messages);
                        if tab.status == TabStatus::Working {
                            log_warn(&format!(
                                "Startup recovery: resetting working tab {} to idle after daemon restart",
                                tab.id
                            ));
                            tab.status = TabStatus::Idle;
                            tab.status_detail = None;
                            if !tab.is_shell() {
                                tab.interrupted_by_restart = true;
                            }
                            tab.updated_at = now;
                            recovered_any = true;
                            index_dirty = true;
                        }
                        tabs.push(tab);
                    }
                }
                if had_corrupt_lines {
                    if let Some(backup) = quarantine_corrupt_file(&index_path) {
                        log_warn(&format!(
                            "Quarantined corrupt {} to {}; skipping orphan directory sweep",
                            index_path.display(),
                            backup.display()
                        ));
                    }
                } else {
                    allow_orphan_dir_sweep = true;
                }
            }
            Err(err) if err.kind() == io::ErrorKind::NotFound => {
                log_warn(&format!(
                    "Index file {} missing while workspace.json exists; skipping orphan directory sweep",
                    index_path.display()
                ));
            }
            Err(err) => {
                log_error(&format!(
                    "Failed to read {} ({err}); preserving tab directories without orphan sweep",
                    index_path.display()
                ));
                if err.kind() == io::ErrorKind::InvalidData {
                    let _ = quarantine_corrupt_file(&index_path);
                }
            }
        }

        let active_tab_id = saved_active_tab_id
            .as_ref()
            .filter(|id| tabs.iter().any(|t| t.id == **id))
            .cloned()
            .or_else(|| tabs.first().map(|t| t.id.clone()));
        let workspace_dirty = saved_active_tab_id != active_tab_id;
        if workspace_dirty {
            recovered_any = true;
        }

        let mut known_ids: HashSet<String> = HashSet::new();
        let mut shell_tab_ids: HashSet<String> = HashSet::new();
        for tab in tabs.iter().chain(closed_tabs.iter()) {
            if !tab.id.is_empty() {
                known_ids.insert(tab.id.clone());
                if tab.is_shell() {
                    shell_tab_ids.insert(tab.id.clone());
                }
            }
        }

        let mut messages_by_tab: HashMap<String, Vec<ChatMessage>> = HashMap::new();
        let mut recovered_streaming_tabs: HashSet<String> = HashSet::new();
        for tab_id in &known_ids {
            let Some(mpath) = files.messages_path(tab_id) else {
                continue;
            };
            if let Some(tab_dir) = mpath.parent() {
                sweep_stale_tmp_files(tab_dir, true);
            }
            if !mpath.exists() {
                messages_by_tab.insert(tab_id.clone(), Vec::new());
                continue;
            }
            let raw_msgs = match failpoint::check_io("store.read_messages", &mpath)
                .and_then(|()| fs::read_to_string(&mpath))
            {
                Ok(raw) => raw,
                Err(err) => {
                    log_error(&format!(
                        "Failed to read messages file {} ({err})",
                        mpath.display()
                    ));
                    if err.kind() == io::ErrorKind::InvalidData {
                        let _ = quarantine_corrupt_file(&mpath);
                    }
                    messages_by_tab.insert(tab_id.clone(), Vec::new());
                    continue;
                }
            };
            let Ok(mut msgs) = serde_json::from_str::<Vec<ChatMessage>>(&raw_msgs) else {
                if let Some(backup) = quarantine_corrupt_file(&mpath) {
                    log_warn(&format!(
                        "Quarantined malformed messages file {} to {}",
                        mpath.display(),
                        backup.display()
                    ));
                } else {
                    log_warn(&format!(
                        "Ignoring malformed messages file at {}",
                        mpath.display()
                    ));
                }
                messages_by_tab.insert(tab_id.clone(), Vec::new());
                continue;
            };
            let is_shell_tab = shell_tab_ids.contains(tab_id);
            for msg in &mut msgs {
                if msg.status == MessageStatus::Streaming {
                    let has_err = msg
                        .error
                        .as_deref()
                        .map(|s| !s.trim().is_empty())
                        .unwrap_or(false);
                    msg.status = MessageStatus::Interrupted;
                    if !has_err {
                        msg.error = Some(RESTART_INTERRUPTED_REASON.to_string());
                    }
                    msg.updated_at = now;
                    log_warn(&format!(
                        "Startup recovery: marked streaming message {} in tab {} as interrupted ({RESTART_INTERRUPTED_REASON})",
                        msg.id, tab_id
                    ));
                    if !is_shell_tab {
                        recovered_streaming_tabs.insert(tab_id.clone());
                    }
                    dirty_message_tabs.insert(tab_id.clone());
                    recovered_any = true;
                }
                if !is_shell_tab && sanitize_persisted_assistant_message(msg) {
                    dirty_message_tabs.insert(tab_id.clone());
                    recovered_any = true;
                }
            }
            messages_by_tab.insert(tab_id.clone(), msgs);
        }

        for tab in tabs.iter_mut() {
            if !tab.is_shell()
                && recovered_streaming_tabs.contains(&tab.id)
                && !tab.interrupted_by_restart
            {
                tab.interrupted_by_restart = true;
                tab.updated_at = now;
                index_dirty = true;
                recovered_any = true;
            }
        }

        for tab in tabs.iter_mut().chain(closed_tabs.iter_mut()) {
            let msgs = messages_by_tab.get(&tab.id);
            let count = msgs.map_or(0, Vec::len);
            tab.message_count = count;
            tab.last_message_id = msgs.and_then(|m| m.last()).map(|m| m.id.clone());
            tab.seq = count as u64;
            if !tab.is_shell() {
                if let Some(ref raw_preview) = tab.last_message_preview {
                    if let Some(cleaned) = sanitize_persisted_assistant_text(raw_preview) {
                        let normalized = cleaned.trim().to_string();
                        let next_preview = if normalized.is_empty() {
                            None
                        } else {
                            Some(normalized)
                        };
                        if next_preview != tab.last_message_preview {
                            tab.last_message_preview = next_preview;
                            index_dirty = true;
                            recovered_any = true;
                        }
                    }
                }
            }
            let existing = trim_non_empty(tab.task_summary.as_deref());
            let summary = existing
                .clone()
                .or_else(|| msgs.and_then(|msgs| derive_task_summary_from_messages(msgs, 160)));
            if existing.is_none() && summary.is_some() {
                index_dirty = true;
                recovered_any = true;
            }
            tab.task_summary = summary;
        }

        let mut deleted_tab_dirs: HashSet<String> = HashSet::new();
        if allow_orphan_dir_sweep {
            if let Ok(entries) = fs::read_dir(&files.root) {
                for entry in entries.flatten() {
                    let Ok(ft) = entry.file_type() else { continue };
                    if !ft.is_dir() {
                        continue;
                    }
                    let name = entry.file_name().to_string_lossy().to_string();
                    if !known_ids.contains(&name) {
                        deleted_tab_dirs.insert(name);
                        recovered_any = true;
                    }
                }
            }
        }

        let mut mutation_dedup_by_tab: HashMap<String, TabMutationDedup> = HashMap::new();
        for tab in tabs.iter().chain(closed_tabs.iter()) {
            let msgs = messages_by_tab.get(&tab.id).map_or(&[][..], Vec::as_slice);
            let dedup = TabMutationDedup::rebuild(msgs, &tab.queued_messages);
            if !dedup.entries.is_empty() {
                mutation_dedup_by_tab.insert(tab.id.clone(), dedup);
            }
        }

        let mut inner = lock_or_recover(&self.inner);
        inner.tabs = tabs;
        inner.closed_tabs = closed_tabs;
        inner.active_tab_id = active_tab_id;
        inner.mutation_dedup_by_tab = mutation_dedup_by_tab;
        inner.message_seq_by_tab = messages_by_tab
            .iter()
            .map(|(id, msgs)| (id.clone(), (1..=msgs.len() as u64).collect()))
            .collect();
        inner.messages_by_tab = messages_by_tab
            .into_iter()
            .map(|(id, msgs)| (id, msgs.into_iter().map(Arc::new).collect()))
            .collect();
        if workspace_dirty {
            inner.mark_workspace_dirty();
        }
        if index_dirty {
            inner.mark_index_dirty();
        }
        for id in dirty_message_tabs {
            inner.mark_messages_dirty(&id);
        }
        for dir_name in deleted_tab_dirs {
            inner.queue_tab_dir_deletion(dir_name);
        }
        if prune_closed_tabs_locked(&mut inner, now).changed {
            recovered_any = true;
        }
        recovered_any
    }

    fn schedule_save(&self) {
        // A queued wake already prompts the writer to re-check StoreInner deadlines.
        if let Err(mpsc::TrySendError::Disconnected(_)) = self.writer.try_send(SaveRequest::Wake) {
            log_error("Store writer stopped");
        }
    }

    pub fn save_now(&self) -> io::Result<()> {
        let (reply, result) = mpsc::channel();
        self.writer
            .send(SaveRequest::Flush(reply))
            .map_err(io::Error::other)?;
        result.recv().map_err(io::Error::other)?
    }

    pub async fn save_now_async(&self) -> io::Result<()> {
        let store = self.clone();
        tokio::task::spawn_blocking(move || store.save_now())
            .await
            .map_err(|e| io::Error::other(format!("Store flush task failed: {e}")))?
    }

    pub fn flush_nonblocking(&self) {
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let store = self.clone();
            handle.spawn_blocking(move || {
                if let Err(err) = store.save_now() {
                    log_error(&format!("Immediate store flush failed: {err}"));
                }
            });
        } else if let Err(err) = self.save_now() {
            log_error(&format!("Immediate store flush failed: {err}"));
        }
    }

    pub fn throughput_rates(&self) -> Vec<ModelThroughput> {
        let inner = lock_or_recover(&self.inner);
        inner.throughput.rates(now_ms())
    }

    pub fn record_throughput(
        &self,
        agent: &str,
        model: &str,
        tokens: u64,
        duration_ms: u64,
    ) -> Option<Vec<ModelThroughput>> {
        if tokens == 0 || duration_ms == 0 {
            return None;
        }
        let rates = {
            let mut inner = lock_or_recover(&self.inner);
            let now = now_ms();
            inner.throughput.prune(now);
            inner
                .throughput
                .record(agent, model, now, tokens, duration_ms);
            inner.mark_throughput_dirty();
            inner.throughput.rates(now)
        };
        self.schedule_save();
        Some(rates)
    }

    /// Returns the number of currently open tabs without cloning tab records or pruning closed tabs.
    pub fn open_tab_count(&self) -> usize {
        lock_or_recover(&self.inner).tabs.len()
    }

    pub fn list_tabs(&self) -> TabsResponse {
        let (result, pruned) = {
            let mut inner = lock_or_recover(&self.inner);
            let pruned = prune_closed_tabs_locked(&mut inner, now_ms()).changed;
            let active = inner
                .active_tab_id
                .clone()
                .or_else(|| inner.tabs.first().map(|t| t.id.clone()));
            (
                TabsResponse {
                    tabs: inner.tabs.clone(),
                    active_tab_id: active,
                    closed_tabs: inner
                        .closed_tabs
                        .iter()
                        .map(ClosedTabSummary::from)
                        .collect(),
                },
                pruned,
            )
        };
        if pruned {
            self.schedule_save();
        }
        result
    }

    pub fn list_closed_tabs(&self) -> Vec<ClosedTabSummary> {
        let (closed, pruned) = {
            let mut inner = lock_or_recover(&self.inner);
            let pruned = prune_closed_tabs_locked(&mut inner, now_ms()).changed;
            (
                inner
                    .closed_tabs
                    .iter()
                    .map(ClosedTabSummary::from)
                    .collect(),
                pruned,
            )
        };
        if pruned {
            self.schedule_save();
        }
        closed
    }

    pub fn get_tab(&self, tab_id: &str) -> Option<TabRecord> {
        let inner = lock_or_recover(&self.inner);
        inner.tabs.iter().find(|t| t.id == tab_id).cloned()
    }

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
        let resolved_cwd = match trim_non_empty(cwd) {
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

    /// Async version of `create_tab` that validates `cwd` on Tokio's blocking pool so HTTP
    /// handler tasks never stall on synchronous `fs::metadata`.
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
        let resolved_shell_mode = Self::resolve_shell_mode(agent, shell_mode);
        let resolved_cwd = match trim_non_empty(cwd) {
            Some(raw_cwd) => validate_working_dir_async(raw_cwd)
                .await
                .map_err(CreateTabError::InvalidCwd)?,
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

    fn resolve_shell_mode(agent: &str, shell_mode: Option<ShellMode>) -> Option<ShellMode> {
        if agent == AgentKind::SHELL {
            Some(shell_mode.unwrap_or(ShellMode::Command))
        } else {
            None
        }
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
        let folder = Path::new(&resolved_cwd)
            .file_name()
            .and_then(|s| s.to_str())
            .filter(|s| !s.is_empty())
            .unwrap_or(&resolved_cwd)
            .to_string();
        let default_label = if resolved_shell_mode == Some(ShellMode::Pty) {
            "Terminal"
        } else {
            default_agent_label(agent)
        };
        let resolved_title =
            trim_non_empty(title).unwrap_or_else(|| format!("{default_label} · {folder}"));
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
        };

        {
            let mut inner = lock_or_recover(&self.inner);
            if inner.tabs.len() >= MAX_OPEN_TABS {
                return Err(CreateTabError::OpenTabLimitReached);
            }
            inner.tabs.push(tab.clone());
            inner.messages_by_tab.insert(tab_id.clone(), Vec::new());
            inner.message_seq_by_tab.insert(tab_id.clone(), Vec::new());
            inner.set_active_tab_id(Some(tab_id.clone()));
            inner.mark_index_dirty();
            inner.mark_messages_dirty(&tab_id);
            inner.deleted_tab_dirs.remove(&tab_id);
        }
        self.schedule_save();
        Ok(tab)
    }

    pub fn update_tab(&self, tab_id: &str, patch: TabPatch) -> Option<TabRecord> {
        let updated = {
            let mut inner = lock_or_recover(&self.inner);
            let tab = inner.tabs.iter_mut().find(|t| t.id == tab_id)?;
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
            tab.updated_at = now_ms();
            let cloned = tab.clone();
            inner.mark_index_dirty();
            cloned
        };
        self.schedule_save();
        Some(updated)
    }

    /// Updates only a tab's ephemeral `status_detail` in memory without cloning the full
    /// `TabRecord` or dirtying `tabs.jsonl` on disk. Returns `None` if the tab does not exist
    /// or already has the same `status_detail`.
    pub fn set_tab_status_detail(
        &self,
        tab_id: &str,
        detail: Option<String>,
    ) -> Option<TabStatusUpdate> {
        let mut inner = lock_or_recover(&self.inner);
        let tab = inner.tabs.iter_mut().find(|t| t.id == tab_id)?;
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
            let mut inner = lock_or_recover(&self.inner);
            let tab = inner.tabs.iter_mut().find(|t| t.id == tab_id)?;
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
                inner.mark_index_dirty();
            }
            (update, status_changed)
        };
        if persist {
            self.schedule_save();
        }
        Some(update)
    }

    pub fn enqueue_message(
        &self,
        tab_id: &str,
        text: &str,
        override_permission_mode: Option<PermissionMode>,
        attachments: &[MessageAttachment],
        skills: &[MessageSkillInput],
        client_mutation_id: Option<&str>,
    ) -> Result<(TabRecord, QueuedMessage), EnqueueMessageError> {
        let item = QueuedMessage {
            id: format!("q_{}", rand_hex(6)),
            text: text.to_string(),
            override_permission_mode,
            created_at: now_ms(),
            attachments: attachments.to_vec(),
            skills: skill_summaries(skills),
            client_mutation_id: trim_non_empty(client_mutation_id),
        };
        let updated = {
            let mut inner = lock_or_recover(&self.inner);
            let tab = inner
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
                inner
                    .queued_skill_instructions
                    .insert(item.id.clone(), skills.to_vec());
            }
            if let Some(ref mut_id) = item.client_mutation_id {
                inner
                    .mutation_dedup_by_tab
                    .entry(tab_id.to_string())
                    .or_default()
                    .record(
                        mut_id.clone(),
                        MutationOutcome::Queued {
                            queued_message_id: item.id.clone(),
                        },
                    );
            }
            inner.mark_index_dirty();
            cloned
        };
        self.schedule_save();
        Ok((updated, item))
    }

    pub fn lookup_mutation(
        &self,
        tab_id: &str,
        client_mutation_id: &str,
    ) -> Option<MutationOutcome> {
        let inner = lock_or_recover(&self.inner);
        inner
            .mutation_dedup_by_tab
            .get(tab_id)
            .and_then(|d| d.get(client_mutation_id))
            .cloned()
    }

    /// Resolves a previously recorded `clientMutationId` on `tab_id` into the idempotent
    /// `SendMessageResponse` to return on retry, or `None` if this ID has not been committed.
    pub fn resolve_mutation_send_response(
        &self,
        tab_id: &str,
        client_mutation_id: &str,
    ) -> Option<SendMessageResponse> {
        let inner = lock_or_recover(&self.inner);
        let outcome = inner
            .mutation_dedup_by_tab
            .get(tab_id)
            .and_then(|d| d.get(client_mutation_id))?
            .clone();
        match outcome {
            MutationOutcome::Turn {
                user_message_id,
                assistant_message_id,
            } => {
                let msgs = inner.messages_by_tab.get(tab_id);
                let user_msg = msgs
                    .and_then(|list| list.iter().rev().find(|m| m.id == user_message_id))
                    .map(|m| m.to_wire_summary());
                let assistant_msg = msgs
                    .and_then(|list| list.iter().rev().find(|m| m.id == assistant_message_id))
                    .map(|m| m.to_wire_summary());
                match (user_msg, assistant_msg) {
                    (Some(u), Some(a)) => Some(SendMessageResponse::Immediate {
                        user_message: Box::new(u),
                        assistant_message: Box::new(a),
                    }),
                    _ => Some(SendMessageResponse::NotQueued { queued: false }),
                }
            }
            MutationOutcome::Queued { queued_message_id } => {
                let tab = inner.tabs.iter().find(|t| t.id == tab_id);
                let queued = tab.and_then(|t| {
                    t.queued_messages
                        .iter()
                        .find(|q| q.id == queued_message_id)
                        .cloned()
                });
                match (tab, queued) {
                    (Some(t), Some(q)) => Some(SendMessageResponse::Queued {
                        queued: true,
                        queued_message: Box::new(q),
                        tab: Box::new(t.clone()),
                    }),
                    _ => Some(SendMessageResponse::NotQueued { queued: false }),
                }
            }
            MutationOutcome::Removed => Some(SendMessageResponse::NotQueued { queued: false }),
        }
    }

    /// Records or promotes one or more `clientMutationId`s as belonging to a committed turn.
    pub fn record_turn_mutations(
        &self,
        tab_id: &str,
        mutation_ids: &[String],
        user_message_id: &str,
        assistant_message_id: &str,
    ) {
        if mutation_ids.is_empty() {
            return;
        }
        let mut inner = lock_or_recover(&self.inner);
        let dedup = inner
            .mutation_dedup_by_tab
            .entry(tab_id.to_string())
            .or_default();
        for mut_id in mutation_ids {
            if let Some(trimmed) = trim_non_empty(Some(mut_id.as_str())) {
                dedup.record(
                    trimmed,
                    MutationOutcome::Turn {
                        user_message_id: user_message_id.to_string(),
                        assistant_message_id: assistant_message_id.to_string(),
                    },
                );
            }
        }
    }

    /// Marks one or more `clientMutationId`s as removed (cancelled before starting a turn).
    pub fn mark_mutations_removed(&self, tab_id: &str, mutation_ids: &[String]) {
        if mutation_ids.is_empty() {
            return;
        }
        let mut inner = lock_or_recover(&self.inner);
        let dedup = inner
            .mutation_dedup_by_tab
            .entry(tab_id.to_string())
            .or_default();
        for mut_id in mutation_ids {
            if let Some(trimmed) = trim_non_empty(Some(mut_id.as_str())) {
                dedup.record(trimmed, MutationOutcome::Removed);
            }
        }
    }

    #[cfg(test)]
    pub fn mutation_dedup_len(&self, tab_id: &str) -> usize {
        lock_or_recover(&self.inner)
            .mutation_dedup_by_tab
            .get(tab_id)
            .map_or(0, TabMutationDedup::len)
    }

    pub fn remove_queued_message(&self, tab_id: &str, queued_id: &str) -> Option<TabRecord> {
        let updated = {
            let mut inner = lock_or_recover(&self.inner);
            let tab = inner.tabs.iter_mut().find(|t| t.id == tab_id)?;
            let removed_mut_ids: Vec<String> = tab
                .queued_messages
                .iter()
                .filter(|m| m.id == queued_id)
                .filter_map(|m| m.client_mutation_id.clone())
                .collect();
            tab.queued_messages.retain(|m| m.id != queued_id);
            tab.updated_at = now_ms();
            let cloned = tab.clone();
            inner.queued_skill_instructions.remove(queued_id);
            if !removed_mut_ids.is_empty() {
                let dedup = inner
                    .mutation_dedup_by_tab
                    .entry(tab_id.to_string())
                    .or_default();
                for mut_id in removed_mut_ids {
                    dedup.record(mut_id, MutationOutcome::Removed);
                }
            }
            inner.mark_index_dirty();
            cloned
        };
        self.schedule_save();
        Some(updated)
    }

    pub fn pop_next_queued_message(
        &self,
        tab_id: &str,
    ) -> Option<(TabRecord, QueuedMessage, Vec<MessageSkillInput>)> {
        let result = {
            let mut inner = lock_or_recover(&self.inner);
            let tab = inner.tabs.iter_mut().find(|t| t.id == tab_id)?;
            if tab.queued_messages.is_empty() {
                return None;
            }
            let item = tab.queued_messages.remove(0);
            tab.updated_at = now_ms();
            let updated_tab = tab.clone();
            let item_skills = inner
                .queued_skill_instructions
                .remove(&item.id)
                .unwrap_or_default();
            inner.mark_index_dirty();
            (updated_tab, item, item_skills)
        };
        self.schedule_save();
        Some(result)
    }

    #[allow(clippy::type_complexity)]
    pub fn pop_queued_messages(
        &self,
        tab_id: &str,
    ) -> Option<(TabRecord, Vec<(QueuedMessage, Vec<MessageSkillInput>)>)> {
        let (updated, popped, mutated) = {
            let mut inner = lock_or_recover(&self.inner);
            let tab = inner.tabs.iter_mut().find(|t| t.id == tab_id)?;
            if tab.queued_messages.is_empty() {
                (tab.clone(), Vec::new(), false)
            } else {
                let raw_popped = std::mem::take(&mut tab.queued_messages);
                tab.updated_at = now_ms();
                let cloned = tab.clone();
                let mut popped_with_skills = Vec::with_capacity(raw_popped.len());
                for item in raw_popped {
                    let item_skills = inner
                        .queued_skill_instructions
                        .remove(&item.id)
                        .unwrap_or_default();
                    popped_with_skills.push((item, item_skills));
                }
                inner.mark_index_dirty();
                (cloned, popped_with_skills, true)
            }
        };
        if mutated {
            self.schedule_save();
        }
        Some((updated, popped))
    }

    pub fn delete_tab(&self, tab_id: &str) -> Option<(ClosedTabSummary, Vec<String>)> {
        let archived = {
            let mut inner = lock_or_recover(&self.inner);
            let pos = inner.tabs.iter().position(|t| t.id == tab_id)?;
            let mut tab = inner.tabs.remove(pos);
            if inner.active_tab_id.as_deref() == Some(tab_id) {
                let next_active = inner.tabs.last().map(|t| t.id.clone());
                inner.set_active_tab_id(next_active);
            }
            let now = now_ms();
            let mut interrupted_any = false;
            {
                let StoreInner {
                    messages_by_tab,
                    message_seq_by_tab,
                    ..
                } = &mut *inner;
                if let Some(msgs) = messages_by_tab.get_mut(tab_id) {
                    let msgs_len = msgs.len();
                    let seqs = message_seq_by_tab
                        .entry(tab_id.to_string())
                        .or_insert_with(|| (1..=msgs_len as u64).collect());
                    if seqs.len() < msgs_len {
                        seqs.resize(msgs_len, tab.seq);
                    }
                    for (idx, msg_arc) in msgs.iter_mut().enumerate() {
                        if msg_arc.status == MessageStatus::Streaming {
                            let msg = Arc::make_mut(msg_arc);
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
                            tab.seq = tab.seq.saturating_add(1);
                            seqs[idx] = tab.seq;
                            interrupted_any = true;
                        }
                    }
                }
            }
            if interrupted_any {
                inner.mark_messages_dirty(tab_id);
            }
            if tab.status == TabStatus::Working {
                tab.status = TabStatus::Idle;
                tab.status_detail = None;
            }
            tab.unread = false;
            tab.pinned = false;
            tab.interrupted_by_restart = false;
            let mut removed_mut_ids = Vec::new();
            for q in tab.queued_messages.drain(..) {
                inner.queued_skill_instructions.remove(&q.id);
                if let Some(mut_id) = q.client_mutation_id {
                    removed_mut_ids.push(mut_id);
                }
            }
            if !removed_mut_ids.is_empty() {
                let dedup = inner
                    .mutation_dedup_by_tab
                    .entry(tab_id.to_string())
                    .or_default();
                for mut_id in removed_mut_ids {
                    dedup.record(mut_id, MutationOutcome::Removed);
                }
            }
            tab.closed_at = Some(now);
            inner.closed_tabs.retain(|t| t.id != tab_id);
            let summary = ClosedTabSummary::from(&tab);
            inner.closed_tabs.insert(0, tab);
            inner.mark_index_dirty();
            let pruned = prune_closed_tabs_locked(&mut inner, now);
            (summary, pruned.removed_ids)
        };
        self.schedule_save();
        Some(archived)
    }

    pub fn revive_tab(&self, tab_id: &str) -> Result<TabRecord, ReviveTabError> {
        let now = now_ms();
        let outcome = {
            let mut inner = lock_or_recover(&self.inner);
            let pruned = prune_closed_tabs_locked(&mut inner, now).changed;
            let Some(pos) = inner.closed_tabs.iter().position(|t| t.id == tab_id) else {
                drop(inner);
                if pruned {
                    self.schedule_save();
                }
                return Err(ReviveTabError::NotFound);
            };
            if inner.tabs.len() >= MAX_OPEN_TABS {
                drop(inner);
                if pruned {
                    self.schedule_save();
                }
                return Err(ReviveTabError::OpenTabLimitReached);
            }
            let mut tab = inner.closed_tabs.remove(pos);
            tab.closed_at = None;
            if tab.status == TabStatus::Working {
                tab.status = TabStatus::Idle;
                tab.status_detail = None;
            }
            tab.unread = false;
            tab.pinned = false;
            tab.interrupted_by_restart = false;
            let mut removed_mut_ids = Vec::new();
            for q in tab.queued_messages.drain(..) {
                inner.queued_skill_instructions.remove(&q.id);
                if let Some(mut_id) = q.client_mutation_id {
                    removed_mut_ids.push(mut_id);
                }
            }
            if !removed_mut_ids.is_empty() {
                let dedup = inner
                    .mutation_dedup_by_tab
                    .entry(tab_id.to_string())
                    .or_default();
                for mut_id in removed_mut_ids {
                    dedup.record(mut_id, MutationOutcome::Removed);
                }
            }
            tab.updated_at = now;
            let msgs_len = {
                let msgs = inner.messages_by_tab.entry(tab_id.to_string()).or_default();
                tab.message_count = msgs.len();
                tab.last_message_id = msgs.last().map(|m| m.id.clone());
                msgs.len()
            };
            if tab.seq == 0 && msgs_len > 0 {
                tab.seq = msgs_len as u64;
            }
            let seqs = inner
                .message_seq_by_tab
                .entry(tab_id.to_string())
                .or_insert_with(|| (1..=msgs_len as u64).collect());
            if seqs.len() != msgs_len {
                *seqs = (1..=msgs_len as u64).collect();
                tab.seq = tab.seq.max(msgs_len as u64);
            }
            inner.tabs.push(tab.clone());
            inner.set_active_tab_id(Some(tab_id.to_string()));
            inner.mark_index_dirty();
            inner.deleted_tab_dirs.remove(tab_id);
            Ok(tab)
        };
        if outcome.is_ok() {
            self.schedule_save();
        }
        outcome
    }

    pub fn get_messages(&self, tab_id: &str) -> Vec<ChatMessage> {
        let inner = lock_or_recover(&self.inner);
        inner
            .messages_by_tab
            .get(tab_id)
            .map(|msgs| msgs.iter().map(|m| (**m).clone()).collect())
            .unwrap_or_default()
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
        let inner = lock_or_recover(&self.inner);
        let tab_seq = inner
            .tabs
            .iter()
            .find(|t| t.id == tab_id)
            .map_or(0, |t| t.seq);
        Self::get_messages_page_locked(&inner, tab_id, tab_seq, after_seq, before, limit)
    }

    /// Atomically reads a tab record, its requested message page, and the sequence metadata
    /// under a single `StoreInner` lock acquisition.
    pub fn get_tab_messages_page(
        &self,
        tab_id: &str,
        after_seq: Option<u64>,
        before: Option<&str>,
        limit: Option<usize>,
    ) -> Option<TabMessagesSnapshot> {
        let inner = lock_or_recover(&self.inner);
        let tab = inner.tabs.iter().find(|t| t.id == tab_id)?.clone();
        let page =
            Self::get_messages_page_locked(&inner, tab_id, tab.seq, after_seq, before, limit);
        Some(TabMessagesSnapshot {
            seq: tab.seq,
            tab,
            page,
            stream_epoch: self.stream_epoch(),
        })
    }

    fn get_messages_page_locked(
        inner: &StoreInner,
        tab_id: &str,
        tab_seq: u64,
        after_seq: Option<u64>,
        before: Option<&str>,
        limit: Option<usize>,
    ) -> MessagesPage {
        let Some(all) = inner.messages_by_tab.get(tab_id) else {
            return MessagesPage {
                messages: Vec::new(),
                has_more: false,
                total_count: 0,
                incremental: false,
                prev_message_id: None,
            };
        };
        let clone_slice = |slice: &[Arc<ChatMessage>]| -> Vec<ChatMessage> {
            slice.iter().map(|m| (**m).clone()).collect()
        };
        let total_count = all.len();
        let clamped_limit = limit.map(|n| n.clamp(1, MAX_MESSAGES_PAGE_LIMIT));

        if let Some(after_seq) = after_seq {
            if after_seq == tab_seq {
                return MessagesPage {
                    messages: Vec::new(),
                    has_more: false,
                    total_count,
                    incremental: true,
                    prev_message_id: all.last().map(|m| m.id.clone()),
                };
            }
            if after_seq < tab_seq {
                let seqs = inner.message_seq_by_tab.get(tab_id);
                let first_pos = seqs.and_then(|s| s.iter().position(|&v| v > after_seq));
                match first_pos {
                    None => {
                        // Only a tab-level artifact (or non-message mutation) bumped `tab_seq`.
                        return MessagesPage {
                            messages: Vec::new(),
                            has_more: false,
                            total_count,
                            incremental: true,
                            prev_message_id: all.last().map(|m| m.id.clone()),
                        };
                    }
                    Some(pos) => {
                        let max_inc = clamped_limit.unwrap_or(MAX_MESSAGES_PAGE_LIMIT);
                        if total_count - pos <= max_inc {
                            return MessagesPage {
                                messages: clone_slice(&all[pos..]),
                                has_more: pos > 0,
                                total_count,
                                incremental: true,
                                prev_message_id: pos.checked_sub(1).map(|i| all[i].id.clone()),
                            };
                        }
                    }
                }
            }
            // Too many changed messages (or out-of-range afterSeq): fall back to latest page.
            let page_size = clamped_limit.unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
            let start = total_count.saturating_sub(page_size);
            return MessagesPage {
                messages: clone_slice(&all[start..]),
                has_more: start > 0,
                total_count,
                incremental: false,
                prev_message_id: None,
            };
        }

        if let Some(before_id) = before.map(str::trim).filter(|s| !s.is_empty()) {
            let Some(pos) = all.iter().position(|m| m.id == before_id) else {
                return MessagesPage {
                    messages: Vec::new(),
                    has_more: false,
                    total_count,
                    incremental: false,
                    prev_message_id: None,
                };
            };
            let page_size = clamped_limit.unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT);
            let start = pos.saturating_sub(page_size);
            return MessagesPage {
                messages: clone_slice(&all[start..pos]),
                has_more: start > 0,
                total_count,
                incremental: false,
                prev_message_id: None,
            };
        }

        match clamped_limit {
            Some(page_size) => {
                let start = total_count.saturating_sub(page_size);
                MessagesPage {
                    messages: clone_slice(&all[start..]),
                    has_more: start > 0,
                    total_count,
                    incremental: false,
                    prev_message_id: None,
                }
            }
            None => MessagesPage {
                messages: clone_slice(all),
                has_more: false,
                total_count,
                incremental: false,
                prev_message_id: None,
            },
        }
    }

    pub fn get_tool_call(
        &self,
        tab_id: &str,
        message_id: &str,
        tool_call_id: &str,
    ) -> Option<ToolCallItem> {
        let inner = lock_or_recover(&self.inner);
        let msgs = inner.messages_by_tab.get(tab_id)?;
        let msg = msgs.iter().rev().find(|m| m.id == message_id)?;
        let tc = msg.tool_calls.iter().find(|t| t.id == tool_call_id)?;
        Some(tc.with_resolved_has_details())
    }

    /// Increments the monotonic sequence number for an open tab (for non-message tab history
    /// mutations such as `artifact_created` / `artifact_updated`).
    pub fn bump_tab_seq(&self, tab_id: &str) -> Option<u64> {
        let mut inner = lock_or_recover(&self.inner);
        bump_tab_seq_locked(&mut inner.tabs, tab_id)
    }

    pub fn add_message(&self, tab_id: &str, msg: ChatMessage) -> Option<u64> {
        let (seq, should_wake) = {
            let mut inner = lock_or_recover(&self.inner);
            let seq = bump_tab_seq_locked(&mut inner.tabs, tab_id)?;
            let StoreInner {
                tabs,
                messages_by_tab,
                message_seq_by_tab,
                ..
            } = &mut *inner;
            let msgs = messages_by_tab.entry(tab_id.to_string()).or_default();
            let seqs = message_seq_by_tab
                .entry(tab_id.to_string())
                .or_insert_with(|| vec![0; msgs.len()]);
            msgs.push(Arc::new(msg));
            seqs.push(seq);
            sync_tab_message_meta(tabs, tab_id, msgs);
            let wake = inner.mark_messages_dirty(tab_id);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    pub fn append_message_delta(
        &self,
        tab_id: &str,
        msg_id: &str,
        text_delta: Option<&str>,
        thinking_delta: Option<&str>,
        updated_at: i64,
    ) -> Option<u64> {
        let (seq, should_wake) = {
            let mut inner = lock_or_recover(&self.inner);
            if !inner.tabs.iter().any(|t| t.id == tab_id) {
                return None;
            }
            let pos = inner
                .messages_by_tab
                .get(tab_id)
                .and_then(|msgs| msgs.iter().rposition(|m| m.id == msg_id))?;
            let seq = bump_tab_seq_locked(&mut inner.tabs, tab_id)?;
            if let Some(msgs) = inner.messages_by_tab.get_mut(tab_id) {
                apply_message_delta(
                    Arc::make_mut(&mut msgs[pos]),
                    text_delta,
                    thinking_delta,
                    updated_at,
                );
                let len = msgs.len();
                let seqs = inner
                    .message_seq_by_tab
                    .entry(tab_id.to_string())
                    .or_insert_with(|| vec![0; len]);
                if seqs.len() < len {
                    seqs.resize(len, 0);
                }
                seqs[pos] = seq;
            }
            let wake = inner.mark_messages_dirty_streaming(tab_id);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    pub fn upsert_tool_call(
        &self,
        tab_id: &str,
        msg_id: &str,
        tool_call: ToolCallItem,
        updated_at: i64,
    ) -> Option<u64> {
        let (seq, should_wake) = {
            let mut inner = lock_or_recover(&self.inner);
            if !inner.tabs.iter().any(|t| t.id == tab_id) {
                return None;
            }
            let pos = inner
                .messages_by_tab
                .get(tab_id)
                .and_then(|msgs| msgs.iter().rposition(|m| m.id == msg_id))?;
            let seq = bump_tab_seq_locked(&mut inner.tabs, tab_id)?;
            if let Some(msgs) = inner.messages_by_tab.get_mut(tab_id) {
                apply_tool_call_upsert(Arc::make_mut(&mut msgs[pos]), tool_call, updated_at);
                let len = msgs.len();
                let seqs = inner
                    .message_seq_by_tab
                    .entry(tab_id.to_string())
                    .or_insert_with(|| vec![0; len]);
                if seqs.len() < len {
                    seqs.resize(len, 0);
                }
                seqs[pos] = seq;
            }
            let wake = inner.mark_messages_dirty_streaming(tab_id);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    pub fn replace_message(&self, tab_id: &str, updated: ChatMessage) -> Option<u64> {
        let (seq, should_wake) = {
            let mut inner = lock_or_recover(&self.inner);
            let seq = bump_tab_seq_locked(&mut inner.tabs, tab_id)?;
            let StoreInner {
                tabs,
                messages_by_tab,
                message_seq_by_tab,
                ..
            } = &mut *inner;
            let msgs = messages_by_tab.entry(tab_id.to_string()).or_default();
            let seqs = message_seq_by_tab
                .entry(tab_id.to_string())
                .or_insert_with(|| vec![0; msgs.len()]);
            if seqs.len() < msgs.len() {
                seqs.resize(msgs.len(), 0);
            }
            let updated = Arc::new(updated);
            if let Some(pos) = msgs.iter().rposition(|m| m.id == updated.id) {
                msgs[pos] = updated;
                seqs[pos] = seq;
            } else {
                msgs.push(updated);
                seqs.push(seq);
            }
            sync_tab_message_meta(tabs, tab_id, msgs);
            let wake = inner.mark_messages_dirty(tab_id);
            (seq, wake)
        };
        if should_wake {
            self.schedule_save();
        }
        Some(seq)
    }

    /// Appends or updates an artifact summary on a tab's persisted message.
    /// Returns the updated message and its assigned tab sequence number if the tab and message exist.
    pub fn upsert_message_artifact(
        &self,
        tab_id: &str,
        message_id: &str,
        artifact: crate::protocol::HtmlArtifact,
    ) -> Option<(ChatMessage, u64)> {
        let (updated, seq, should_wake) = {
            let mut inner = lock_or_recover(&self.inner);
            if !inner.tabs.iter().any(|t| t.id == tab_id) {
                return None;
            }
            let pos = inner
                .messages_by_tab
                .get(tab_id)?
                .iter()
                .position(|m| m.id == message_id)?;
            let seq = bump_tab_seq_locked(&mut inner.tabs, tab_id)?;
            let cloned = {
                let msgs = inner.messages_by_tab.get_mut(tab_id)?;
                let cloned = {
                    let msg = Arc::make_mut(&mut msgs[pos]);
                    if let Some(existing) = msg.artifacts.iter_mut().find(|a| a.id == artifact.id) {
                        *existing = artifact;
                    } else {
                        msg.artifacts.push(artifact);
                    }
                    msg.updated_at = now_ms();
                    msg.clone()
                };
                let len = msgs.len();
                let seqs = inner
                    .message_seq_by_tab
                    .entry(tab_id.to_string())
                    .or_insert_with(|| vec![0; len]);
                if seqs.len() < len {
                    seqs.resize(len, 0);
                }
                seqs[pos] = seq;
                cloned
            };
            let wake = inner.mark_messages_dirty(tab_id);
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
        let (changed, should_wake) = {
            let mut inner = lock_or_recover(&self.inner);
            if !inner.tabs.iter().any(|t| t.id == tab_id) {
                return Vec::new();
            }
            let matching_indices: Vec<usize> = match inner.messages_by_tab.get(tab_id) {
                Some(msgs) => msgs
                    .iter()
                    .enumerate()
                    .filter_map(|(i, m)| {
                        m.artifacts
                            .iter()
                            .any(|a| a.id == artifact.id && a != artifact)
                            .then_some(i)
                    })
                    .collect(),
                None => return Vec::new(),
            };
            if matching_indices.is_empty() {
                return Vec::new();
            }
            let now = now_ms();
            let mut changed = Vec::with_capacity(matching_indices.len());
            for pos in matching_indices {
                let Some(seq) = bump_tab_seq_locked(&mut inner.tabs, tab_id) else {
                    break;
                };
                if let Some(msgs) = inner.messages_by_tab.get_mut(tab_id) {
                    let cloned = {
                        let msg = Arc::make_mut(&mut msgs[pos]);
                        for existing in msg.artifacts.iter_mut().filter(|a| a.id == artifact.id) {
                            if existing != artifact {
                                *existing = artifact.clone();
                            }
                        }
                        msg.updated_at = now;
                        msg.clone()
                    };
                    let len = msgs.len();
                    changed.push((cloned, seq));
                    let seqs = inner
                        .message_seq_by_tab
                        .entry(tab_id.to_string())
                        .or_insert_with(|| vec![0; len]);
                    if seqs.len() < len {
                        seqs.resize(len, 0);
                    }
                    seqs[pos] = seq;
                }
            }
            let wake = if !changed.is_empty() {
                inner.mark_messages_dirty(tab_id)
            } else {
                false
            };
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

#[cfg(test)]
mod crash_tests;
#[cfg(test)]
mod pbt_tests;
#[cfg(test)]
mod persistence_tests;

#[cfg(test)]
mod tab_id_security_tests {
    use super::*;
    use crate::sys::config::next_atomic_seq;
    use serde_json::json;

    #[test]
    fn load_rejects_unsafe_persisted_tab_ids_in_tabs_jsonl() {
        let root = std::env::temp_dir().join(format!(
            "agentsterm-unsafe-tabid-{}-{}",
            std::process::id(),
            next_atomic_seq()
        ));
        let tabs_dir = root.join("agents_tabs");
        fs::create_dir_all(&tabs_dir).unwrap();

        let make_line = |id: &str| {
            json!({
                "state": "open",
                "id": id,
                "title": "T",
                "agent": "shell",
                "cwd": "/tmp",
                "status": "idle",
                "createdAt": 1,
                "updatedAt": 1
            })
            .to_string()
        };
        let index_body = format!(
            "{}\n{}\n{}\n{}\n",
            make_line("../escape"),
            make_line("foo/bar"),
            make_line(".hidden"),
            make_line("tab_safe_1"),
        );
        fs::write(tabs_dir.join("tabs.jsonl"), index_body).unwrap();
        fs::write(
            tabs_dir.join("workspace.json"),
            json!({ "schemaVersion": 1, "activeTabId": "../escape" }).to_string(),
        )
        .unwrap();

        let store = StateStore::open_in(root.clone());
        let snap = store.list_tabs();
        assert_eq!(snap.tabs.len(), 1);
        assert_eq!(snap.tabs[0].id, "tab_safe_1");
        assert_eq!(snap.active_tab_id.as_deref(), Some("tab_safe_1"));

        // Corrupt/tampered tabs.jsonl must be quarantined.
        let has_quarantine = fs::read_dir(&tabs_dir).unwrap().flatten().any(|e| {
            e.file_name()
                .to_string_lossy()
                .starts_with("tabs.jsonl.corrupt.")
        });
        assert!(
            has_quarantine,
            "expected tampered tabs.jsonl to be quarantined"
        );

        let _ = fs::remove_dir_all(&root);
    }
}
