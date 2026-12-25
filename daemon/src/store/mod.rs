//! Persistent daemon state: open and closed tabs, their chat messages, queued messages and model
//! throughput, saved under `$AGENTSTERM_HOME/agents_tabs/`.
//!
//! This file holds [`StateStore`] itself: opening and startup loading, the save/flush/prune
//! machinery, the publish locks and the shared types. The rest of its methods live next to it:
//!
//! - `tabs`: create, read, update, close and revive tabs.
//! - `messages`: read and write a tab's chat messages, tool calls, artifacts and pins.
//! - `queue`: the queued messages stored on a tab.
//! - `mutations`: replay protection for retried client requests (`clientMutationId`).
//! - `truncate`: cut a tab's history at an edited message.
//! - `notes`: persistent notes attached to a tab.
//!
//! They work on these building blocks:
//!
//! - `index`: `WorkspaceIndex`, the in-memory tab records, and their dirty tracking.
//! - `tab_messages`: `TabMessageRegistry` and the in-memory message state of each tab.
//! - `throughput`: model throughput samples.
//! - `page_plan`: pure pagination and log-compaction decisions.
//! - `message_loader`: reads one tab's messages from disk at startup.
//! - `persistence`: file paths, disk I/O and the writer thread.
//!
//! The lock order is documented on [`StateStore`]; read it before taking more than one lock.

use serde_json::Value;
use std::collections::{HashMap, HashSet};
#[cfg(any(test, feature = "bench-support"))]
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::mpsc;
use std::sync::{Arc, Mutex, OnceLock, Weak};
use std::time::{Duration, Instant};
use std::{fs, io};

mod index;
mod message_loader;
mod messages;
mod mutations;
mod notes;
mod page_plan;
mod persistence;
mod queue;
mod tab_messages;
mod tabs;
mod throughput;
mod truncate;

#[cfg(any(test, feature = "fuzzing", feature = "bench-support"))]
pub(crate) use messages::{apply_message_delta, apply_tool_call_upsert};
pub use queue::UpdateQueuedMessageError;
pub use truncate::TruncateMessagesError;

use index::{
    derive_task_summary_from_messages, normalize_attached_note_ids, normalize_queued_messages,
    prune_closed_tabs_locked, trim_non_empty, WorkspaceIndex,
};
use message_loader::load_tab_messages;
#[cfg(any(test, feature = "bench-support"))]
pub(crate) use persistence::{append_to_file, WriteOp};
#[cfg(any(test, feature = "bench-support"))]
use persistence::{FnStoreIo, HookStoreIo};
use persistence::{RealStoreIo, SaveRequest, StoreFiles, StoreIo};
pub use tab_messages::MutationOutcome;
use tab_messages::{TabMessageRegistry, TabMessageSlot, TabMutationDedup};
use throughput::ThroughputStore;

use crate::protocol::{ChatMessage, ModelThroughput, PinnedMessageSummary, TabRecord, TabStatus};
use crate::sys::config::{
    agents_term_home, is_safe_tab_id, quarantine_corrupt_file, sweep_stale_tmp_files, tab_dir_under,
};
use crate::sys::failpoint;
use crate::sys::log::{log_error, log_warn};
use crate::sys::util::{lock_or_recover, now_ms, rand_hex, sanitize_persisted_assistant_text};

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
pub enum UpdateTabError {
    #[error("Tab not found")]
    NotFound,
    #[error("Interactive PTY tabs always start in the home folder")]
    PtyFolderUnsupported,
    #[error("Cannot change folder while tab is running")]
    TabRunning,
    #[error("Cannot change folder after the first message")]
    HasMessages,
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
                        if !tab.attached_note_ids.is_empty() {
                            tab.attached_note_ids.clear();
                            recovered_any = true;
                            index_dirty = true;
                        }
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
                        let original_notes = std::mem::take(&mut tab.attached_note_ids);
                        let normalized_notes = if tab.is_shell() {
                            Vec::new()
                        } else {
                            normalize_attached_note_ids(original_notes.clone())
                        };
                        if normalized_notes != original_notes {
                            recovered_any = true;
                            index_dirty = true;
                        }
                        tab.attached_note_ids = normalized_notes;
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
                    let dedup =
                        TabMutationDedup::rebuild(&[] as &[ChatMessage], &tab.queued_messages);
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
