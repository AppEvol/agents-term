use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{Duration, Instant};
use std::{fs, io};

mod index;
mod migration;
mod page_plan;
mod persistence;
mod tab_messages;
mod throughput;

use index::{
    normalize_queued_messages, prune_closed_tabs_locked, sync_tab_message_meta, trim_non_empty,
    WorkspaceIndex,
};
use migration::load_tab_messages;
#[cfg(any(test, feature = "bench-support"))]
pub(crate) use persistence::{append_to_file, WriteOp};
#[cfg(any(test, feature = "bench-support"))]
use persistence::{FnStoreIo, HookStoreIo};
use persistence::{RealStoreIo, SaveRequest, StoreFiles, StoreIo};
pub use tab_messages::MutationOutcome;
use tab_messages::{TabMessageRegistry, TabMessageSlot, TabMutationDedup};
use throughput::ThroughputStore;

use crate::content::skills::skill_summaries;
use crate::protocol::{
    AgentKind, ChatMessage, ClosedTabSummary, MessageAttachment, MessageReplyRef, MessageRole,
    MessageSegment, MessageSegmentType, MessageSkillInput, MessageStatus, ModelThroughput,
    PermissionMode, PinnedMessageSummary, QueuedMessage, SendMessageResponse, ShellMode, TabPatch,
    TabRecord, TabStatus, TabsResponse, ToolCallItem,
};
use crate::sys::config::{
    agents_term_home, home_dir, is_safe_tab_id, quarantine_corrupt_file, sweep_stale_tmp_files,
    tab_dir_under,
};
use crate::sys::failpoint;
use crate::sys::log::{log_error, log_warn};
use crate::sys::util::{
    is_model_slash_command, lock_or_recover, now_ms, rand_hex, sanitize_persisted_assistant_text,
    summarize_task_prompt,
};

fn derive_task_summary_from_messages(messages: &[ChatMessage], max_len: usize) -> Option<String> {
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

pub const RESTART_INTERRUPTED_REASON: &str = "Interrupted because the VM daemon restarted";
const CLOSED_INTERRUPTED_REASON: &str = "Interrupted when tab was closed";
pub const WORKSPACE_SCHEMA_VERSION: u32 = 2;
pub const MAX_OPEN_TABS: usize = 10;
pub const MAX_CLOSED_TABS: usize = 50;
pub const MAX_QUEUED_MESSAGES_PER_TAB: usize = 32;
pub const MAX_MUTATIONS_PER_TAB: usize = 128;
pub const CLOSED_TAB_RETENTION_MS: i64 = 24 * 60 * 60 * 1000;
pub use page_plan::DEFAULT_MESSAGES_PAGE_LIMIT;
#[cfg(test)]
pub use page_plan::MAX_MESSAGES_PAGE_LIMIT;
const SAVE_DEBOUNCE: Duration = Duration::from_millis(250);
const STREAMING_SAVE_DEBOUNCE: Duration = Duration::from_secs(3);
const PRUNE_INTERVAL: Duration = Duration::from_secs(15 * 60);

/// Result of a paginated or incremental query against a tab's append-only message list.
#[derive(Clone, Debug, PartialEq)]
pub struct MessagesPage {
    pub messages: Vec<ChatMessage>,
    pub has_more: bool,
    pub total_count: usize,
    pub incremental: bool,
    pub prev_message_id: Option<String>,
}

/// Atomic snapshot of a tab record, its requested message page, and the sequence metadata.
#[derive(Clone, Debug, PartialEq)]
pub struct TabMessagesSnapshot {
    pub tab: TabRecord,
    pub page: MessagesPage,
    pub pinned_messages: Vec<PinnedMessageSummary>,
    pub seq: u64,
    pub stream_epoch: String,
}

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

struct StoreWriter {
    tx: Option<mpsc::SyncSender<SaveRequest>>,
    flush_requested: Arc<AtomicBool>,
    thread: OnceLock<std::thread::JoinHandle<()>>,
    prune_task: OnceLock<tokio::task::AbortHandle>,
}

impl StoreWriter {
    fn send(&self, request: SaveRequest) -> Result<(), mpsc::SendError<SaveRequest>> {
        match &self.tx {
            Some(tx) => tx.send(request),
            None => Err(mpsc::SendError(request)),
        }
    }

    fn try_send(&self, request: SaveRequest) -> Result<(), mpsc::TrySendError<SaveRequest>> {
        match &self.tx {
            Some(tx) => tx.try_send(request),
            None => Err(mpsc::TrySendError::Disconnected(request)),
        }
    }
}

impl Drop for StoreWriter {
    fn drop(&mut self) {
        if let Some(abort) = self.prune_task.get() {
            abort.abort();
        }
        // Close the channel first so the writer thread observes `Disconnected`,
        // flushes any pending dirty state, and exits before `Drop` returns.
        drop(self.tx.take());
        if let Some(handle) = self.thread.take() {
            let _ = handle.join();
        }
    }
}

/// Per-tab publish lock handle serializing sequenced mutations + WS broadcasts (and `tab_sync`
/// subscriptions) for a single tab without contending with other tabs or workspace snapshots.
///
/// Lock order: `submit_lock` -> `workspace_publish_lock` -> `TabPublishLock` (at most one tab) ->
/// `WorkspaceIndex` -> `TabMessageRegistry` -> `TabMessageSlot::state` (all released) ->
/// `ws_clients` (released).
/// Never hold the returned guard across `.await` or disk I/O.
pub struct TabPublishLock(Arc<Mutex<()>>);

impl TabPublishLock {
    pub fn lock(&self) -> std::sync::MutexGuard<'_, ()> {
        lock_or_recover(&self.0)
    }
}

/// Lock-partitioned persistent daemon state store.
///
/// Three independent lock domains eliminate global lock contention during streaming:
/// 1. `index` (`WorkspaceIndex`): open/closed tab records, active tab, queued skill instructions,
///    and workspace/index/deletion dirty state.
/// 2. `messages` (`TabMessageRegistry`): `RwLock<HashMap<tab_id, Arc<TabMessageSlot>>>` where each
///    tab owns an independent `publish_lock`, `Mutex<TabMessageState>`, and `AtomicU64` sequence
///    counter. Hot streaming ops (`append_message_delta`, `upsert_tool_call`) acquire only that
///    tab's publish lock and slot, never locking `workspace_publish_lock` or `WorkspaceIndex`.
/// 3. `throughput` (`ThroughputStore`): independent leaf lock.
///
/// Strict lock order:
/// `submit_lock` -> `workspace_publish_lock` -> `TabPublishLock` (at most one tab) ->
/// `WorkspaceIndex` -> `TabMessageRegistry` -> `TabMessageSlot::state`.
#[derive(Clone)]
pub struct StateStore {
    index: Arc<Mutex<WorkspaceIndex>>,
    messages: Arc<TabMessageRegistry>,
    throughput: Arc<Mutex<ThroughputStore>>,
    writer: Arc<StoreWriter>,
    stream_epoch: Arc<String>,
    workspace_publish_lock: Arc<Mutex<()>>,
}

impl StateStore {
    pub fn new() -> Self {
        Self::open_io(StoreFiles::new(agents_term_home()), RealStoreIo)
    }

    pub fn stream_epoch(&self) -> String {
        (*self.stream_epoch).clone()
    }

    /// Serializes workspace-level tab membership mutations (`create_tab`, `delete_tab`,
    /// `revive_tab`) + WS broadcasts against `/ws` initial `Snapshot` + client registration.
    ///
    /// Hot per-tab streaming operations never acquire this lock; they use [`Self::tab_publish_lock`]
    /// instead. Never hold this guard across `.await` or disk I/O.
    pub fn lock_workspace_publish(&self) -> std::sync::MutexGuard<'_, ()> {
        lock_or_recover(&self.workspace_publish_lock)
    }

    /// Returns the per-tab publish lock for `tab_id` if a tab slot exists.
    ///
    /// Serializes sequenced mutations + WS broadcasts (and `tab_sync` + client subscribe) for
    /// `tab_id` so every subscriber observes per-tab events in strict gapless `seq` order while
    /// allowing other tabs to stream independently.
    pub fn tab_publish_lock(&self, tab_id: &str) -> Option<TabPublishLock> {
        let slot = self.messages.get(tab_id)?;
        Some(TabPublishLock(Arc::clone(&slot.publish_lock)))
    }

    #[cfg(any(test, feature = "bench-support"))]
    pub(crate) fn open_in(root: std::path::PathBuf) -> Self {
        Self::open_io(StoreFiles::new(root), RealStoreIo)
    }

    #[cfg(any(test, feature = "bench-support"))]
    pub(crate) fn open_with_writer(
        root: std::path::PathBuf,
        write: impl Fn(&Path, &[u8], u32) -> io::Result<()> + Send + 'static,
    ) -> Self {
        Self::open_io(StoreFiles::new(root), FnStoreIo(write))
    }

    #[cfg(feature = "bench-support")]
    pub(crate) fn open_with_hooks(
        root: std::path::PathBuf,
        hook: impl Fn(WriteOp, &Path, &[u8], u32) -> io::Result<()> + Send + 'static,
    ) -> Self {
        Self::open_io(StoreFiles::new(root), HookStoreIo(hook))
    }

    #[cfg(test)]
    fn open(files: StoreFiles) -> Self {
        Self::open_io(files, RealStoreIo)
    }

    #[cfg(test)]
    fn open_hooks(
        files: StoreFiles,
        hook: impl Fn(WriteOp, &Path, &[u8], u32) -> io::Result<()> + Send + 'static,
    ) -> Self {
        Self::open_io(files, HookStoreIo(hook))
    }

    fn open_io(files: StoreFiles, io_backend: impl StoreIo + 'static) -> Self {
        let (tx, requests) = mpsc::sync_channel(1);
        let flush_requested = Arc::new(AtomicBool::new(false));
        let store = Self {
            index: Arc::default(),
            messages: Arc::default(),
            throughput: Arc::default(),
            writer: Arc::new(StoreWriter {
                tx: Some(tx),
                flush_requested: Arc::clone(&flush_requested),
                thread: OnceLock::new(),
                prune_task: OnceLock::new(),
            }),
            stream_epoch: Arc::new(rand_hex(8)),
            workspace_publish_lock: Arc::new(Mutex::new(())),
        };
        let recovered = store.load(&files);
        let index = Arc::clone(&store.index);
        let messages = Arc::clone(&store.messages);
        let throughput = Arc::clone(&store.throughput);
        #[allow(clippy::expect_used)]
        // Daemon cannot persist state if the OS refuses to spawn its writer thread.
        let thread = std::thread::Builder::new()
            .name("store-writer".to_string())
            .spawn(move || {
                persistence::run_writer(
                    requests,
                    flush_requested,
                    || Self::next_due_at_parts(&index, &messages, &throughput),
                    |flush_all| files.save(&index, &messages, &throughput, &io_backend, flush_all),
                )
            })
            .expect("failed to spawn the store writer thread");
        let _ = store.writer.thread.set(thread);
        if recovered {
            if let Err(err) = store.save_now() {
                log_error(&format!("Startup recovery save failed: {err}"));
            }
        }
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            let weak_index = Arc::downgrade(&store.index);
            let weak_messages = Arc::downgrade(&store.messages);
            let weak_throughput = Arc::downgrade(&store.throughput);
            let weak_writer = Arc::downgrade(&store.writer);
            let join = handle.spawn(async move {
                Self::prune_loop(weak_index, weak_messages, weak_throughput, weak_writer).await;
            });
            let _ = store.writer.prune_task.set(join.abort_handle());
        }
        store
    }

    fn next_due_at_parts(
        index: &Mutex<WorkspaceIndex>,
        messages: &TabMessageRegistry,
        throughput: &Mutex<ThroughputStore>,
    ) -> Option<Instant> {
        let mut earliest: Option<Instant> = None;
        let mut consider = |t: Option<Instant>| {
            if let Some(t) = t {
                earliest = Some(earliest.map_or(t, |cur| cur.min(t)));
            }
        };
        consider(lock_or_recover(index).next_due_at());
        consider(messages.next_due_at());
        consider(lock_or_recover(throughput).next_due_at());
        earliest
    }

    async fn prune_loop(
        index: Weak<Mutex<WorkspaceIndex>>,
        messages: Weak<TabMessageRegistry>,
        throughput: Weak<Mutex<ThroughputStore>>,
        writer: Weak<StoreWriter>,
    ) {
        let mut interval = tokio::time::interval(PRUNE_INTERVAL);
        interval.tick().await;
        loop {
            interval.tick().await;
            let (Some(index), Some(messages), Some(throughput), Some(writer)) = (
                index.upgrade(),
                messages.upgrade(),
                throughput.upgrade(),
                writer.upgrade(),
            ) else {
                break;
            };
            let mut dirty = Self::prune_expired_closed_tabs_parts(&index, &messages);
            {
                let mut tp = lock_or_recover(&throughput);
                if tp.throughput.prune(now_ms()) {
                    tp.mark_dirty();
                    dirty = true;
                }
            }
            if dirty
                && matches!(
                    writer.try_send(SaveRequest::Wake),
                    Err(mpsc::TrySendError::Disconnected(_))
                )
            {
                break;
            }
        }
    }

    fn prune_expired_closed_tabs_parts(
        index: &Mutex<WorkspaceIndex>,
        messages: &TabMessageRegistry,
    ) -> bool {
        let mut idx = lock_or_recover(index);
        let pruned = prune_closed_tabs_locked(&mut idx, now_ms());
        if !pruned.removed_ids.is_empty() {
            messages.remove_tabs(&pruned.removed_ids);
        }
        pruned.changed
    }

    #[allow(clippy::too_many_lines)] // Startup recovery across workspace index, legacy snapshots, and per-tab logs.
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
            let mut tp = lock_or_recover(&self.throughput);
            tp.throughput = throughput;
            if recovered_any {
                tp.mark_dirty();
            }
        }
        if !index_path.exists() && !ws_path.exists() {
            return recovered_any;
        }
        let mut index_dirty = false;

        let parsed_ws = fs::read_to_string(&ws_path)
            .ok()
            .and_then(|raw| serde_json::from_str::<Value>(&raw).ok());
        let saved_schema_version = parsed_ws
            .as_ref()
            .and_then(|v| v.get("schemaVersion"))
            .and_then(Value::as_u64)
            .and_then(|v| u32::try_from(v).ok());
        let saved_active_tab_id = parsed_ws.as_ref().and_then(|v| {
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
        let mut workspace_dirty = saved_active_tab_id != active_tab_id
            || (allow_orphan_dir_sweep && saved_schema_version != Some(WORKSPACE_SCHEMA_VERSION))
            || (ws_path.exists() && saved_schema_version != Some(WORKSPACE_SCHEMA_VERSION));

        let mut known_ids: HashSet<String> = HashSet::new();
        let mut open_ids: HashSet<String> = HashSet::new();
        let mut shell_tab_ids: HashSet<String> = HashSet::new();
        for tab in &tabs {
            if !tab.id.is_empty() {
                known_ids.insert(tab.id.clone());
                open_ids.insert(tab.id.clone());
                if tab.is_shell() {
                    shell_tab_ids.insert(tab.id.clone());
                }
            }
        }
        for tab in &closed_tabs {
            if !tab.id.is_empty() {
                known_ids.insert(tab.id.clone());
                if tab.is_shell() {
                    shell_tab_ids.insert(tab.id.clone());
                }
            }
        }

        let mut loaded_by_tab = HashMap::with_capacity(known_ids.len());
        let mut recovered_streaming_tabs: HashSet<String> = HashSet::new();
        for tab_id in &known_ids {
            let Some(tab_dir) = tab_dir_under(&files.root, tab_id) else {
                continue;
            };
            sweep_stale_tmp_files(&tab_dir, true);
            let is_shell = shell_tab_ids.contains(tab_id);
            let loaded = load_tab_messages(&tab_dir, tab_id, is_shell, now);
            if loaded.recovered_streaming {
                recovered_streaming_tabs.insert(tab_id.clone());
            }
            if loaded.migrating_from_v1 {
                workspace_dirty = true;
            }
            recovered_any |= loaded.recovered_any;
            loaded_by_tab.insert(tab_id.clone(), loaded);
        }

        if workspace_dirty {
            recovered_any = true;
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
            let msgs = loaded_by_tab.get(&tab.id).map(|l| l.messages.as_slice());
            let count = msgs.map_or(0, |m| m.len());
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
                .or_else(|| msgs.and_then(|m| derive_task_summary_from_messages(m, 160)));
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

        let mut slots: HashMap<String, Arc<TabMessageSlot>> =
            HashMap::with_capacity(tabs.len() + closed_tabs.len());
        for tab in tabs.iter().chain(closed_tabs.iter()) {
            let loaded = loaded_by_tab.remove(&tab.id);
            let is_open = open_ids.contains(&tab.id);
            let slot = match loaded {
                Some(l) => {
                    let dedup = TabMutationDedup::rebuild(&l.messages, &tab.queued_messages);
                    TabMessageSlot::from_loaded(
                        is_open,
                        l.messages,
                        dedup,
                        l.log_stats,
                        l.needs_compaction,
                        l.migrating_from_v1,
                        l.dirty_msg_ids,
                    )
                }
                None => {
                    let dedup = TabMutationDedup::rebuild(&[], &tab.queued_messages);
                    TabMessageSlot::from_loaded(
                        is_open,
                        Vec::new(),
                        dedup,
                        Default::default(),
                        false,
                        false,
                        Vec::new(),
                    )
                }
            };
            slots.insert(tab.id.clone(), Arc::new(slot));
        }

        let mut idx = lock_or_recover(&self.index);
        idx.tabs = tabs;
        idx.closed_tabs = closed_tabs;
        idx.active_tab_id = active_tab_id;
        if workspace_dirty {
            idx.mark_workspace_dirty();
        }
        if index_dirty {
            idx.mark_index_dirty();
        }
        for dir_name in deleted_tab_dirs {
            idx.queue_tab_dir_deletion(dir_name);
        }
        self.messages.replace_all(slots);
        let pruned = prune_closed_tabs_locked(&mut idx, now);
        if !pruned.removed_ids.is_empty() {
            self.messages.remove_tabs(&pruned.removed_ids);
        }
        if pruned.changed {
            recovered_any = true;
        }
        recovered_any
    }

    fn schedule_save(&self) {
        // A queued wake already prompts the writer to re-check deadlines across all domains.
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
        self.writer.flush_requested.store(true, Ordering::Release);
        self.schedule_save();
    }

    pub fn throughput_rates(&self) -> Vec<ModelThroughput> {
        let tp = lock_or_recover(&self.throughput);
        tp.throughput.rates(now_ms())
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
            let mut tp = lock_or_recover(&self.throughput);
            let now = now_ms();
            tp.throughput.prune(now);
            tp.throughput.record(agent, model, now, tokens, duration_ms);
            tp.mark_dirty();
            tp.throughput.rates(now)
        };
        self.schedule_save();
        Some(rates)
    }

    /// Returns the number of currently open tabs without cloning tab records or pruning closed tabs.
    pub fn open_tab_count(&self) -> usize {
        lock_or_recover(&self.index).tabs.len()
    }

    pub fn list_tabs(&self) -> TabsResponse {
        let (mut result, pruned) = {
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
        // Avoid unused mut warning while keeping hydration clear.
        let _ = &mut result;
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
        let resolved_cwd = Self::resolve_new_tab_cwd_async(cwd).await?;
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

    pub fn update_tab(&self, tab_id: &str, patch: TabPatch) -> Option<TabRecord> {
        let mut updated = {
            let mut idx = lock_or_recover(&self.index);
            let tab = idx.tabs.iter_mut().find(|t| t.id == tab_id)?;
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
            idx.mark_index_dirty();
            cloned
        };
        self.messages.hydrate_tab_seq(&mut updated);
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

    pub fn lookup_mutation(
        &self,
        tab_id: &str,
        client_mutation_id: &str,
    ) -> Option<MutationOutcome> {
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        state.mutation_dedup.get(client_mutation_id).cloned()
    }

    /// Resolves a previously recorded `clientMutationId` on `tab_id` into the idempotent
    /// `SendMessageResponse` to return on retry, or `None` if this ID has not been committed.
    pub fn resolve_mutation_send_response(
        &self,
        tab_id: &str,
        client_mutation_id: &str,
    ) -> Option<SendMessageResponse> {
        let idx = lock_or_recover(&self.index);
        let slot = self.messages.get(tab_id)?;
        let state = lock_or_recover(&slot.state);
        let outcome = state.mutation_dedup.get(client_mutation_id)?.clone();
        match outcome {
            MutationOutcome::Turn {
                user_message_id,
                assistant_message_id,
            } => {
                let user_msg = state
                    .find_msg_pos(&user_message_id)
                    .map(|p| state.messages[p].to_wire_summary());
                let assistant_msg = state
                    .find_msg_pos(&assistant_message_id)
                    .map(|p| state.messages[p].to_wire_summary());
                match (user_msg, assistant_msg) {
                    (Some(u), Some(a)) => Some(SendMessageResponse::Immediate {
                        user_message: Box::new(u),
                        assistant_message: Box::new(a),
                    }),
                    _ => Some(SendMessageResponse::NotQueued { queued: false }),
                }
            }
            MutationOutcome::Queued { queued_message_id } => {
                let seq = slot.seq_load();
                let tab = idx.tabs.iter().find(|t| t.id == tab_id);
                let queued = tab.and_then(|t| {
                    t.queued_messages
                        .iter()
                        .find(|q| q.id == queued_message_id)
                        .cloned()
                });
                match (tab, queued) {
                    (Some(t), Some(q)) => {
                        let mut tab_copy = t.clone();
                        tab_copy.seq = seq;
                        Some(SendMessageResponse::Queued {
                            queued: true,
                            queued_message: Box::new(q),
                            tab: Box::new(tab_copy),
                        })
                    }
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
        let Some(slot) = self.messages.get(tab_id) else {
            return;
        };
        let mut state = lock_or_recover(&slot.state);
        for mut_id in mutation_ids {
            if let Some(trimmed) = trim_non_empty(Some(mut_id.as_str())) {
                state.mutation_dedup.record(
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
        let Some(slot) = self.messages.get(tab_id) else {
            return;
        };
        let mut state = lock_or_recover(&slot.state);
        for mut_id in mutation_ids {
            if let Some(trimmed) = trim_non_empty(Some(mut_id.as_str())) {
                state
                    .mutation_dedup
                    .record(trimmed, MutationOutcome::Removed);
            }
        }
    }

    #[cfg(test)]
    pub fn mutation_dedup_len(&self, tab_id: &str) -> usize {
        self.messages
            .get(tab_id)
            .map_or(0, |slot| lock_or_recover(&slot.state).mutation_dedup.len())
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

    pub fn replace_message(&self, tab_id: &str, updated: ChatMessage) -> Option<u64> {
        let (seq, should_wake) = {
            let mut idx = lock_or_recover(&self.index);
            if !idx.tabs.iter().any(|t| t.id == tab_id) {
                return None;
            }
            let slot = self.messages.get_or_insert_open(tab_id);
            let mut state = lock_or_recover(&slot.state);
            let seq = slot.bump_seq_locked(&state);
            let msg_id = updated.id.clone();
            state.replace_or_push(updated, seq);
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
        let slot = self.messages.get(tab_id)?;
        let (updated, seq, extra, should_wake) = {
            let mut state = lock_or_recover(&slot.state);
            if !state.is_open {
                return None;
            }
            let pos = state.find_msg_pos(message_id)?;
            let seq = slot.bump_seq_locked(&state);
            let (cloned, extra) = {
                let msg = Arc::make_mut(&mut state.messages[pos]);
                let extra = f(msg);
                (msg.clone(), extra)
            };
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

#[cfg(test)]
mod crash_tests;
#[cfg(test)]
mod pbt_tests;
#[cfg(test)]
mod persistence_tests;

#[cfg(test)]
mod tab_id_security_tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn load_rejects_unsafe_persisted_tab_ids_in_tabs_jsonl() {
        let root = crate::sys::util::TempDirGuard::uncreated("agentsterm-unsafe-tabid");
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
            json!({ "schemaVersion": 2, "activeTabId": "../escape" }).to_string(),
        )
        .unwrap();

        let store = StateStore::open_in(root.0.clone());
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
    }
}
