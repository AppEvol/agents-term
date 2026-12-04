use super::{
    prune_closed_tabs_locked, DirtyState, StoreInner, SAVE_DEBOUNCE, WORKSPACE_SCHEMA_VERSION,
};
use crate::protocol::{ChatMessage, PersistedTab};
use crate::sys::config::{ensure_dir_0700, tab_dir_under};
use crate::sys::failpoint;
use crate::sys::log::log_error;
use crate::sys::trace;
use crate::sys::util::{lock_or_recover, now_ms};
use serde::Serialize;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct WorkspaceFile<'a> {
    schema_version: u32,
    active_tab_id: Option<&'a str>,
}

struct MessageListRef<'a>(&'a [Arc<ChatMessage>]);

impl Serialize for MessageListRef<'_> {
    fn serialize<S: serde::Serializer>(&self, serializer: S) -> Result<S::Ok, S::Error> {
        serializer.collect_seq(self.0.iter().map(Arc::as_ref))
    }
}

fn estimated_messages_json_bytes(history: &[Arc<ChatMessage>]) -> usize {
    let payload: usize = history
        .iter()
        .map(|m| {
            let tools: usize = m
                .tool_calls
                .iter()
                .map(|t| {
                    t.input_summary.len()
                        + t.input_json.as_ref().map_or(0, String::len)
                        + t.output.as_ref().map_or(0, String::len)
                        + 128
                })
                .sum();
            let segs: usize = m
                .segments
                .iter()
                .map(|s| s.text.as_ref().map_or(0, String::len) + 48)
                .sum();
            m.text.len() + m.thinking.as_ref().map_or(0, String::len) + tools + segs + 256
        })
        .sum();
    // Leave ~10% headroom for JSON escaping and framing to avoid Vec doublings.
    payload + (payload / 10) + 16
}

fn take_if_due(slot: &mut Option<DirtyState>, flush_all: bool, now: Instant) -> Option<u64> {
    let state = slot.as_mut()?;
    if flush_all || state.due_at <= now {
        state.post_snapshot_due_at = None;
        Some(state.revision)
    } else {
        None
    }
}

fn finish_dirty_slot(slot: &mut Option<DirtyState>, saved_rev: u64) {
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

pub(super) enum SaveRequest {
    Wake,
    Flush(mpsc::Sender<io::Result<()>>),
}

pub(super) fn run_writer(
    requests: mpsc::Receiver<SaveRequest>,
    next_due: impl Fn() -> Option<Instant>,
    save: impl Fn(bool) -> io::Result<()>,
) {
    let mut retry_until: Option<Instant> = None;
    let mut retry_flush_all = false;
    let mut retry_delay = SAVE_DEBOUNCE;
    loop {
        let wait_deadline = retry_until.or_else(&next_due);
        let request = match wait_deadline {
            None => match requests.recv() {
                Ok(request) => Some(request),
                Err(_) => return,
            },
            Some(at) if Instant::now() >= at => None,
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

    pub(super) fn messages_path(&self, id: &str) -> Option<PathBuf> {
        tab_dir_under(&self.root, id).map(|dir| dir.join("messages.json"))
    }

    pub(super) fn save(
        &self,
        state: &Mutex<StoreInner>,
        write: &impl Fn(&Path, &[u8], u32) -> io::Result<()>,
        flush_all: bool,
    ) -> io::Result<()> {
        let _span = trace::span("store.save");
        let (workspace, index, throughput, messages, deletions) = {
            let mut inner = lock_or_recover(state);
            prune_closed_tabs_locked(&mut inner, now_ms());
            let now = Instant::now();
            let workspace = take_if_due(&mut inner.workspace_dirty, flush_all, now)
                .map(|revision| (revision, inner.active_tab_id.clone()));
            let index = take_if_due(&mut inner.index_dirty, flush_all, now)
                .map(|revision| (revision, inner.tabs.clone(), inner.closed_tabs.clone()));
            let mut messages = Vec::new();
            let StoreInner {
                dirty_message_tabs,
                messages_by_tab,
                ..
            } = &mut *inner;
            for (id, dirty) in dirty_message_tabs.iter_mut() {
                if flush_all || dirty.due_at <= now {
                    dirty.post_snapshot_due_at = None;
                    if let Some(history) = messages_by_tab.get(id) {
                        // Cloning Vec<Arc<ChatMessage>> bumps refcounts without deep-cloning
                        // completed message payloads while holding the StoreInner mutex.
                        messages.push((id.clone(), dirty.revision, history.clone()));
                    }
                }
            }
            let throughput = take_if_due(&mut inner.throughput_dirty, flush_all, now)
                .map(|revision| (revision, inner.throughput.clone()));
            // Only remove tab dirs once tabs.jsonl is clean (or being written in this pass)
            // so a deferred index write can never race ahead of directory deletion.
            let deletions_ready = !inner.deleted_tab_dirs.is_empty()
                && (inner.index_dirty.is_none() || index.is_some())
                && (flush_all || inner.deletions_due_at.is_none_or(|at| at <= now));
            let deletions = if deletions_ready {
                inner.deleted_tab_dirs.clone()
            } else {
                Default::default()
            };
            (workspace, index, throughput, messages, deletions)
        };
        if workspace.is_none()
            && index.is_none()
            && throughput.is_none()
            && messages.is_empty()
            && deletions.is_empty()
        {
            return Ok(());
        }
        ensure_dir_0700(&self.home)?;
        ensure_dir_0700(&self.root)?;
        let write_file = |path: &Path, bytes: &[u8]| {
            let mut span = trace::span("store.write_file");
            span.arg_int("bytes", bytes.len() as i64);
            write(path, bytes, 0o600)
                .map_err(|e| io::Error::new(e.kind(), format!("{}: {e}", path.display())))
        };
        let mut first_error = None;
        if let Some((revision, samples)) = throughput {
            let throughput_path = self.throughput_path();
            let write_res = failpoint::check_io("store.save_before_throughput", &throughput_path)
                .and_then(|()| serde_json::to_vec_pretty(&samples).map_err(io::Error::from))
                .and_then(|mut bytes| {
                    bytes.push(b'\n');
                    write_file(&throughput_path, &bytes)
                });
            match write_res {
                Ok(()) => {
                    let mut inner = lock_or_recover(state);
                    finish_dirty_slot(&mut inner.throughput_dirty, revision);
                }
                Err(err) => first_error = Some(err),
            }
        }
        for (id, revision, history) in messages {
            let Some(dir) = tab_dir_under(&self.root, &id) else {
                first_error.get_or_insert_with(|| {
                    io::Error::new(io::ErrorKind::InvalidData, "unsafe persisted tab ID")
                });
                continue;
            };
            let mpath = dir.join("messages.json");
            let write_res = failpoint::check_io("store.save_before_messages", &mpath)
                .and_then(|()| ensure_dir_0700(&dir))
                .and_then(|()| {
                    let mut bytes = Vec::with_capacity(estimated_messages_json_bytes(&history));
                    serde_json::to_writer(&mut bytes, &MessageListRef(&history))?;
                    bytes.push(b'\n');
                    write_file(&mpath, &bytes)
                });
            match write_res {
                Ok(()) => {
                    let mut inner = lock_or_recover(state);
                    if let Some(dirty) = inner.dirty_message_tabs.get_mut(&id) {
                        if dirty.revision == revision {
                            inner.dirty_message_tabs.remove(&id);
                        } else {
                            dirty.due_at = dirty
                                .post_snapshot_due_at
                                .take()
                                .unwrap_or_else(|| Instant::now() + SAVE_DEBOUNCE);
                        }
                    }
                }
                Err(err) => {
                    first_error.get_or_insert(err);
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
                    write_file(&ws_path, &ws_bytes)
                });
            match write_res {
                Ok(()) => {
                    let mut inner = lock_or_recover(state);
                    finish_dirty_slot(&mut inner.workspace_dirty, revision);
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
            write_file(&index_path, &lines)?;
            let mut inner = lock_or_recover(state);
            finish_dirty_slot(&mut inner.index_dirty, revision);
        }
        for id in deletions {
            // Never delete a directory still referenced by the on-disk index or recreated concurrently.
            if !lock_or_recover(state).deleted_tab_dirs.contains(&id) {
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
            let mut inner = lock_or_recover(state);
            inner.deleted_tab_dirs.remove(&id);
            if inner.deleted_tab_dirs.is_empty() {
                inner.deletions_due_at = None;
            }
        }
        first_error.map_or(Ok(()), Err)
    }
}
