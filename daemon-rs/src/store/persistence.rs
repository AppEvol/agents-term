use super::{prune_closed_tabs_locked, StoreInner, SAVE_DEBOUNCE, WORKSPACE_SCHEMA_VERSION};
use crate::protocol::PersistedTab;
use crate::sys::config::{ensure_dir_0700, tab_dir_under};
use crate::sys::failpoint;
use crate::sys::log::log_error;
use crate::sys::trace;
use crate::sys::util::{lock_or_recover, now_ms};
use serde::Serialize;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::sync::{mpsc, Mutex};
use std::time::{Duration, Instant};

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct WorkspaceFile<'a> {
    schema_version: u32,
    active_tab_id: Option<&'a str>,
}

pub(super) enum SaveRequest {
    Scheduled,
    Flush(mpsc::Sender<io::Result<()>>),
}

pub(super) fn run_writer(requests: mpsc::Receiver<SaveRequest>, save: impl Fn() -> io::Result<()>) {
    let mut deadline: Option<Instant> = None;
    let mut retry_delay = SAVE_DEBOUNCE;
    loop {
        let request = match deadline {
            None => match requests.recv() {
                Ok(request) => Some(request),
                Err(_) => return,
            },
            Some(at) if Instant::now() >= at => None,
            Some(at) => match requests.recv_timeout(at.saturating_duration_since(Instant::now())) {
                Ok(request) => Some(request),
                Err(mpsc::RecvTimeoutError::Timeout) => None,
                Err(mpsc::RecvTimeoutError::Disconnected) => {
                    if let Err(err) = save() {
                        log_error(&format!("Final store save failed: {err}"));
                    }
                    return;
                }
            },
        };
        if matches!(request, Some(SaveRequest::Scheduled)) {
            deadline.get_or_insert_with(|| Instant::now() + SAVE_DEBOUNCE);
            continue;
        }
        let result = save();
        if let Err(err) = &result {
            deadline = Some(Instant::now() + retry_delay);
            retry_delay = (retry_delay * 2).min(Duration::from_secs(30));
            log_error(&format!("Store save failed, will retry: {err}"));
        } else {
            deadline = None;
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
    ) -> io::Result<()> {
        let _span = trace::span("store.save");
        let (workspace, index, throughput, messages, deletions) = {
            let mut inner = lock_or_recover(state);
            prune_closed_tabs_locked(&mut inner, now_ms());
            let workspace = inner
                .workspace_revision
                .map(|revision| (revision, inner.active_tab_id.clone()));
            let index = inner
                .index_revision
                .map(|revision| (revision, inner.tabs.clone(), inner.closed_tabs.clone()));
            let messages: Vec<_> = inner
                .dirty_message_tabs
                .iter()
                .map(|(id, revision)| (id.clone(), *revision, inner.messages_by_tab[id].clone()))
                .collect();
            let throughput = inner
                .throughput_revision
                .map(|revision| (revision, inner.throughput.clone()));
            (
                workspace,
                index,
                throughput,
                messages,
                inner.deleted_tab_dirs.clone(),
            )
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
                    if inner.throughput_revision == Some(revision) {
                        inner.throughput_revision = None;
                    }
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
                    let mut bytes = serde_json::to_vec(&history)?;
                    bytes.push(b'\n');
                    write_file(&mpath, &bytes)
                });
            match write_res {
                Ok(()) => {
                    let mut inner = lock_or_recover(state);
                    if inner.dirty_message_tabs.get(&id) == Some(&revision) {
                        inner.dirty_message_tabs.remove(&id);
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
                    if inner.workspace_revision == Some(revision) {
                        inner.workspace_revision = None;
                    }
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
            if inner.index_revision == Some(revision) {
                inner.index_revision = None;
            }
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
            lock_or_recover(state).deleted_tab_dirs.remove(&id);
        }
        first_error.map_or(Ok(()), Err)
    }
}
