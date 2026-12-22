//! Disk side of the store: file paths ([`StoreFiles`]), atomic writes and log appends
//! ([`StoreIo`]), the background writer thread ([`run_writer`]) and saving dirty state.

use std::fs::{self, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::OpenOptionsExt;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

use serde::Serialize;

use crate::protocol::PersistedTab;
use crate::sys::config::{
    agents_term_home, ensure_dir_0700, sync_dir, tab_dir_under, write_atomic_file,
};
use crate::sys::failpoint;
use crate::sys::log::log_error;
use crate::sys::trace;
use crate::sys::util::{lock_or_recover, now_ms};

use super::index::{finish_dirty_slot, prune_closed_tabs_locked, take_if_due, WorkspaceIndex};
use super::tab_messages::{estimate_message_json_bytes, TabMessageRegistry, TabMessageSavePlan};
use super::throughput::ThroughputStore;
use super::{SAVE_DEBOUNCE, WORKSPACE_SCHEMA_VERSION};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct WorkspaceFile<'a> {
    schema_version: u32,
    active_tab_id: Option<&'a str>,
}

/// Distinguishes atomic whole-file writes from append-only JSONL appends in `StoreIo` hooks.
#[cfg(any(test, feature = "bench-support"))]
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum WriteOp {
    Atomic,
    Append,
}

/// Pluggable disk I/O backend for `StateStore`, enabling tests and benchmarks to observe
/// atomic rewrites vs incremental appends separately.
pub(crate) trait StoreIo: Send {
    fn write_atomic(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()>;
    fn append_file(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()>;
}

pub(crate) struct RealStoreIo;

impl StoreIo for RealStoreIo {
    fn write_atomic(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
        write_atomic_file(path, bytes, mode)
    }

    fn append_file(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
        append_to_file(path, bytes, mode)
    }
}

#[cfg(any(test, feature = "bench-support"))]
pub(super) struct FnStoreIo<F>(pub(super) F);

#[cfg(any(test, feature = "bench-support"))]
impl<F> StoreIo for FnStoreIo<F>
where
    F: Fn(&Path, &[u8], u32) -> io::Result<()> + Send,
{
    fn write_atomic(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
        (self.0)(path, bytes, mode)
    }

    fn append_file(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
        (self.0)(path, bytes, mode)
    }
}

#[cfg(any(test, feature = "bench-support"))]
pub(super) struct HookStoreIo<F>(pub(super) F);

#[cfg(any(test, feature = "bench-support"))]
impl<F> StoreIo for HookStoreIo<F>
where
    F: Fn(WriteOp, &Path, &[u8], u32) -> io::Result<()> + Send,
{
    fn write_atomic(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
        (self.0)(WriteOp::Atomic, path, bytes, mode)
    }

    fn append_file(&self, path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
        (self.0)(WriteOp::Append, path, bytes, mode)
    }
}

/// Crash-safe append to an append-only log file (`O_APPEND` + `write_all` + `sync_all`, plus
/// `sync_dir` when newly creating the file).
///
/// Records the pre-append file length before writing; on a non-crash write or fsync failure
/// (such as `ENOSPC` / `EIO`), truncates the file back to the pre-append length and fsyncs so
/// partial lines are rolled back cleanly. On simulated abrupt crash (`skip_cleanup = true`),
/// leaves the torn bytes on disk for startup recovery to handle.
pub(crate) fn append_to_file(path: &Path, content: &[u8], mode: u32) -> io::Result<()> {
    if let Some(parent) = path.parent() {
        failpoint::check_io("append_write.create_dir", path)?;
        if parent.starts_with(agents_term_home()) {
            ensure_dir_0700(parent)?;
        } else {
            fs::create_dir_all(parent)?;
        }
    }
    failpoint::check_io("append_write.before_open", path)?;
    let existed = path.exists();
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .mode(mode)
        .custom_flags(libc::O_NOFOLLOW | libc::O_CLOEXEC)
        .open(path)?;
    let pre_len = file.metadata()?.len();
    let mut skip_cleanup = false;
    let write_res = (|| -> io::Result<()> {
        if let Some((keep_bytes, no_cleanup, err)) =
            failpoint::check_torn_write("append_write.write", path)
        {
            let prefix = &content[..keep_bytes.min(content.len())];
            let _ = file.write_all(prefix);
            let _ = file.flush();
            skip_cleanup = no_cleanup;
            return Err(err);
        }
        file.write_all(content)?;
        if let Err((no_cleanup, err)) = failpoint::check_crash("append_write.before_sync", path) {
            skip_cleanup = no_cleanup;
            return Err(err);
        }
        file.sync_all()?;
        Ok(())
    })();
    if let Err(err) = write_res {
        if !skip_cleanup {
            let _ = file.set_len(pre_len);
            let _ = file.sync_all();
        }
        return Err(err);
    }
    if !existed {
        if let Some(parent) = path.parent() {
            sync_dir(parent)?;
        }
    }
    Ok(())
}

pub(super) enum SaveRequest {
    Wake,
    Flush(mpsc::Sender<io::Result<()>>),
}

pub(super) fn run_writer(
    requests: mpsc::Receiver<SaveRequest>,
    flush_requested: Arc<AtomicBool>,
    next_due: impl Fn() -> Option<Instant>,
    save: impl Fn(bool) -> io::Result<()>,
) {
    let mut retry_until: Option<Instant> = None;
    let mut retry_flush_all = false;
    let mut retry_delay = SAVE_DEBOUNCE;
    loop {
        if flush_requested.swap(false, Ordering::AcqRel) {
            if let Err(err) = save(true) {
                retry_until = Some(Instant::now() + retry_delay);
                retry_flush_all = true;
                retry_delay = (retry_delay * 2).min(Duration::from_secs(30));
                log_error(&format!("Immediate store flush failed: {err}"));
            } else {
                retry_until = None;
                retry_flush_all = false;
                retry_delay = SAVE_DEBOUNCE;
            }
            continue;
        }
        let wait_deadline = retry_until.or_else(&next_due);
        let request = match wait_deadline {
            None => match requests.recv() {
                Ok(request) => Some(request),
                Err(_) => return,
            },
            Some(at) if Instant::now() >= at => match requests.try_recv() {
                Ok(request) => Some(request),
                Err(mpsc::TryRecvError::Empty) => None,
                Err(mpsc::TryRecvError::Disconnected) => {
                    if let Err(err) = save(true) {
                        log_error(&format!("Final store save failed: {err}"));
                    }
                    return;
                }
            },
            Some(at) => match requests.recv_timeout(at.saturating_duration_since(Instant::now())) {
                Ok(request) => Some(request),
                Err(mpsc::RecvTimeoutError::Timeout) => None,
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    if let Err(err) = save(true) {
                        log_error(&format!("Final store save failed: {err}"));
                    }
                    return;
                }
            },
        };
        if matches!(request, Some(SaveRequest::Wake)) {
            continue;
        }
        let is_flush = matches!(request, Some(SaveRequest::Flush(_)));
        let flush_all = is_flush || (retry_until.is_some() && retry_flush_all);
        let result = save(flush_all);
        if let Err(err) = &result {
            retry_until = Some(Instant::now() + retry_delay);
            retry_flush_all = flush_all;
            retry_delay = (retry_delay * 2).min(Duration::from_secs(30));
            log_error(&format!("Store save failed, will retry: {err}"));
        } else {
            retry_until = None;
            retry_flush_all = false;
            retry_delay = SAVE_DEBOUNCE;
        }
        if let Some(SaveRequest::Flush(reply)) = request {
            let _ = reply.send(result);
        }
    }
}

pub(super) struct StoreFiles {
    home: PathBuf,
    pub(super) root: PathBuf,
}

impl StoreFiles {
    pub(super) fn new(home: PathBuf) -> Self {
        Self {
            root: home.join("agents_tabs"),
            home,
        }
    }

    pub(super) fn index_path(&self) -> PathBuf {
        self.root.join("tabs.jsonl")
    }

    pub(super) fn workspace_path(&self) -> PathBuf {
        self.root.join("workspace.json")
    }

    pub(super) fn throughput_path(&self) -> PathBuf {
        self.root.join("model-throughput.json")
    }

    #[cfg(test)]
    pub(super) fn messages_path(&self, id: &str) -> Option<PathBuf> {
        tab_dir_under(&self.root, id).map(|dir| dir.join("messages.jsonl"))
    }

    #[cfg(test)]
    pub(super) fn legacy_messages_path(&self, id: &str) -> Option<PathBuf> {
        tab_dir_under(&self.root, id).map(|dir| dir.join("messages.json"))
    }

    #[allow(clippy::too_many_lines)] // Coordinated dirty-tab JSONL append/compaction and atomic index flush.
    pub(super) fn save(
        &self,
        index_lock: &Mutex<WorkspaceIndex>,
        messages_reg: &TabMessageRegistry,
        throughput_lock: &Mutex<ThroughputStore>,
        io_backend: &dyn StoreIo,
        flush_all: bool,
    ) -> io::Result<()> {
        let _span = trace::span("store.save");
        let now = Instant::now();

        // 1. Snapshot independent throughput domain.
        let throughput = lock_or_recover(throughput_lock).take_due(flush_all, now);

        // 2. Snapshot workspace/index/deletions domain (pruning expired closed tabs first so
        //    we remove their message slots and skip writing doomed tabs).
        let (workspace, index, deletions) = {
            let mut idx = lock_or_recover(index_lock);
            let pruned = prune_closed_tabs_locked(&mut idx, now_ms());
            if !pruned.removed_ids.is_empty() {
                messages_reg.remove_tabs(&pruned.removed_ids);
            }
            let workspace = take_if_due(&mut idx.workspace_dirty, flush_all, now)
                .map(|revision| (revision, idx.active_tab_id.clone()));
            let index = take_if_due(&mut idx.index_dirty, flush_all, now)
                .map(|revision| (revision, idx.tabs.clone(), idx.closed_tabs.clone()));
            // Only remove tab dirs once tabs.jsonl is clean (or being written in this pass)
            // so a deferred index write can never race ahead of directory deletion.
            let deletions_ready = !idx.deleted_tab_dirs.is_empty()
                && (idx.index_dirty.is_none() || index.is_some())
                && (flush_all || idx.deletions_due_at.is_none_or(|at| at <= now));
            let deletions = if deletions_ready {
                idx.deleted_tab_dirs.clone()
            } else {
                Default::default()
            };
            (workspace, index, deletions)
        };

        // 3. Snapshot due dirty tab message slots independently without locking WorkspaceIndex
        //    or clean/other tabs.
        let dirty_candidates = messages_reg.dirty_candidates();
        let mut message_plans = Vec::new();
        for (tab_id, slot) in dirty_candidates {
            let mut state = lock_or_recover(&slot.state);
            if let Some(plan) = state.take_due_save_plan(flush_all, now) {
                message_plans.push((tab_id, slot.clone(), plan));
            } else if state.dirty.is_none() {
                slot.set_dirty_hint(false);
            }
        }

        if workspace.is_none()
            && index.is_none()
            && throughput.is_none()
            && message_plans.is_empty()
            && deletions.is_empty()
        {
            return Ok(());
        }

        ensure_dir_0700(&self.home)?;
        ensure_dir_0700(&self.root)?;

        let write_atomic = |path: &Path, bytes: &[u8]| {
            let mut span = trace::span("store.write_file");
            span.arg_int("bytes", bytes.len() as i64);
            io_backend
                .write_atomic(path, bytes, 0o600)
                .map_err(|e| io::Error::new(e.kind(), format!("{}: {e}", path.display())))
        };
        let append_file = |path: &Path, bytes: &[u8]| {
            let mut span = trace::span("store.append_file");
            span.arg_int("bytes", bytes.len() as i64);
            io_backend
                .append_file(path, bytes, 0o600)
                .map_err(|e| io::Error::new(e.kind(), format!("{}: {e}", path.display())))
        };

        let mut first_error = None;

        if let Some((revision, samples)) = throughput {
            let throughput_path = self.throughput_path();
            let write_res = failpoint::check_io("store.save_before_throughput", &throughput_path)
                .and_then(|()| serde_json::to_vec_pretty(&samples).map_err(io::Error::from))
                .and_then(|mut bytes| {
                    bytes.push(b'\n');
                    write_atomic(&throughput_path, &bytes)
                });
            match write_res {
                Ok(()) => {
                    lock_or_recover(throughput_lock).finish_dirty(revision);
                }
                Err(err) => first_error = Some(err),
            }
        }

        for (id, slot, plan) in message_plans {
            let Some(dir) = tab_dir_under(&self.root, &id) else {
                first_error.get_or_insert_with(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "unsafe persisted tab ID")
                });
                continue;
            };
            let mpath = dir.join("messages.jsonl");
            match plan {
                TabMessageSavePlan::Compact {
                    revision,
                    messages,
                    dirty_revs_snap,
                    migrating_from_v1,
                } => {
                    let mut written = Vec::with_capacity(messages.len());
                    let write_res = failpoint::check_io("store.save_before_messages", &mpath)
                        .and_then(|()| ensure_dir_0700(&dir))
                        .and_then(|()| {
                            let cap: usize = messages
                                .iter()
                                .map(|m| estimate_message_json_bytes(m))
                                .sum();
                            let mut bytes = Vec::with_capacity(cap);
                            for msg in &messages {
                                let start = bytes.len();
                                serde_json::to_writer(&mut bytes, msg.as_ref())?;
                                bytes.push(b'\n');
                                written.push((msg.id.clone(), bytes.len() - start));
                            }
                            write_atomic(&mpath, &bytes)
                        })
                        .and_then(|()| {
                            if migrating_from_v1 {
                                let legacy_path = dir.join("messages.json");
                                failpoint::check_io(
                                    "store.migration_before_unlink_legacy",
                                    &legacy_path,
                                )?;
                                match fs::remove_file(&legacy_path) {
                                    Ok(()) => {
                                        sync_dir(&dir)?;
                                    }
                                    Err(err) if err.kind() == io::ErrorKind::NotFound => {}
                                    Err(err) => return Err(err),
                                }
                            }
                            Ok(())
                        });
                    match write_res {
                        Ok(()) => {
                            let mut state = lock_or_recover(&slot.state);
                            let still_dirty =
                                state.commit_compact_save(revision, &dirty_revs_snap, &written);
                            slot.set_dirty_hint(still_dirty);
                        }
                        Err(err) => {
                            first_error.get_or_insert(err);
                        }
                    }
                }
                TabMessageSavePlan::Append { revision, entries } => {
                    let mut written = Vec::with_capacity(entries.len());
                    let mut appended_revs = Vec::with_capacity(entries.len());
                    let write_res = failpoint::check_io("store.save_before_messages", &mpath)
                        .and_then(|()| ensure_dir_0700(&dir))
                        .and_then(|()| {
                            let cap: usize = entries
                                .iter()
                                .map(|(_, _, m)| estimate_message_json_bytes(m))
                                .sum();
                            let mut bytes = Vec::with_capacity(cap);
                            for (msg_id, msg_rev, msg) in &entries {
                                let start = bytes.len();
                                serde_json::to_writer(&mut bytes, msg.as_ref())?;
                                bytes.push(b'\n');
                                written.push((msg_id.clone(), bytes.len() - start));
                                appended_revs.push((msg_id.clone(), *msg_rev));
                            }
                            append_file(&mpath, &bytes)
                        });
                    match write_res {
                        Ok(()) => {
                            let mut state = lock_or_recover(&slot.state);
                            let still_dirty =
                                state.commit_append_save(revision, &appended_revs, &written);
                            slot.set_dirty_hint(still_dirty);
                        }
                        Err(err) => {
                            first_error.get_or_insert(err);
                        }
                    }
                }
            }
        }

        if let Some((revision, active)) = workspace {
            let ws_path = self.workspace_path();
            let write_res = failpoint::check_io("store.save_before_workspace", &ws_path)
                .and_then(|()| {
                    serde_json::to_vec_pretty(&WorkspaceFile {
                        schema_version: WORKSPACE_SCHEMA_VERSION,
                        active_tab_id: active.as_deref(),
                    })
                    .map_err(io::Error::from)
                })
                .and_then(|mut ws_bytes| {
                    ws_bytes.push(b'\n');
                    write_atomic(&ws_path, &ws_bytes)
                });
            match write_res {
                Ok(()) => {
                    let mut idx = lock_or_recover(index_lock);
                    finish_dirty_slot(&mut idx.workspace_dirty, revision);
                }
                Err(err) => {
                    first_error.get_or_insert(err);
                }
            }
        }

        if let Some((revision, tabs, closed)) = index {
            let index_path = self.index_path();
            failpoint::check_io("store.save_before_index", &index_path)?;
            let mut lines = Vec::new();
            for mut tab in tabs {
                tab.closed_at = None;
                serde_json::to_writer(
                    &mut lines,
                    &PersistedTab {
                        state: "open",
                        tab: &tab,
                    },
                )?;
                lines.push(b'\n');
            }
            for tab in &closed {
                serde_json::to_writer(
                    &mut lines,
                    &PersistedTab {
                        state: "closed",
                        tab,
                    },
                )?;
                lines.push(b'\n');
            }
            write_atomic(&index_path, &lines)?;
            let mut idx = lock_or_recover(index_lock);
            finish_dirty_slot(&mut idx.index_dirty, revision);
        }

        for id in deletions {
            // Never delete a directory still referenced by the on-disk index or recreated concurrently.
            if !lock_or_recover(index_lock).deleted_tab_dirs.contains(&id) {
                continue;
            }
            if let Some(dir) = tab_dir_under(&self.root, &id) {
                if let Err(err) = failpoint::check_io("store.save_remove_tab_dir", &dir)
                    .and_then(|()| fs::remove_dir_all(&dir))
                {
                    if err.kind() != io::ErrorKind::NotFound {
                        first_error.get_or_insert(err);
                        continue;
                    }
                }
            }
            let mut idx = lock_or_recover(index_lock);
            idx.deleted_tab_dirs.remove(&id);
            if idx.deleted_tab_dirs.is_empty() {
                idx.deletions_due_at = None;
            }
        }

        first_error.map_or(Ok(()), Err)
    }
}
