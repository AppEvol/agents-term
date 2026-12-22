//! Benchmark facade for `daemon/benches/runtime_blocking.rs`.
//! Stripped by LTO in release binaries (zero runtime binary overhead).

use std::path::PathBuf;
use std::sync::Arc;
use std::time::Duration;

use crate::content::attachments::{
    remove_attachment_files_async, resolve_attachments_async, stage_attachment,
};
use crate::protocol::PermissionMode;
use crate::pty::shell::PersistentShell;
use crate::pty::{PtyManager, PtyServerEvent, PtySession};
use crate::runner::{AgentRunner, BroadcastFn};
use crate::server::resident_memory_bytes_async;
use crate::store::StateStore;
use crate::sys::working_dir::validate_working_dir_async;

pub struct BenchPtyManager(PtyManager);

impl Default for BenchPtyManager {
    fn default() -> Self {
        Self::new()
    }
}

impl BenchPtyManager {
    pub fn new() -> Self {
        Self(PtyManager::new())
    }

    pub async fn get_or_spawn(
        &self,
        tab_id: &str,
        cwd: &str,
        cols: u16,
        rows: u16,
    ) -> Result<Arc<PtySession>, String> {
        self.0.get_or_spawn(tab_id, cwd, cols, rows).await
    }

    pub async fn restart(
        &self,
        tab_id: &str,
        cwd: &str,
        cols: u16,
        rows: u16,
    ) -> Result<Arc<PtySession>, String> {
        self.0.restart(tab_id, cwd, cols, rows).await
    }

    pub async fn kill_and_remove(&self, tab_id: &str) {
        self.0.kill_and_remove(tab_id).await;
    }

    pub async fn shutdown_all(&self) {
        self.0.shutdown_all().await;
    }
}

/// Starts a SIGHUP-ignoring child inside `session` and waits until the shell confirms
/// the child has actually started (using arithmetic expansion so echoed input never matches),
/// ensuring termination exercises the full `PTY_TERMINATE_GRACE` (100ms) path.
pub async fn start_sighup_ignoring_job(session: &Arc<PtySession>) {
    let mut snap = session.attach(None, 0);
    session.write_input(b"(trap '' HUP; sleep 60) & echo READY_$((40 + 2))_HUP\n".to_vec());
    let mut collected = Vec::new();
    for (_, chunk) in std::mem::take(&mut snap.replay_chunks) {
        collected.extend_from_slice(&chunk);
    }
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    while tokio::time::Instant::now() < deadline
        && !String::from_utf8_lossy(&collected).contains("READY_42_HUP")
    {
        if let Ok(Some(PtyServerEvent::Output { data, .. })) =
            tokio::time::timeout(Duration::from_millis(200), snap.rx.recv()).await
        {
            collected.extend_from_slice(&data);
        }
    }
    assert!(
        String::from_utf8_lossy(&collected).contains("READY_42_HUP"),
        "PTY failed to start SIGHUP-ignoring job"
    );
    session.detach(snap.subscriber_id);
    // Let the subshell install the HUP trap and exec `sleep 60`.
    tokio::time::sleep(Duration::from_millis(100)).await;
}

pub struct BenchCounterState {
    store: StateStore,
    runner: AgentRunner,
}

impl BenchCounterState {
    /// Creates a store populated with `open_tabs` open tabs and `closed_tabs` closed tabs
    /// (with realistic queued messages and titles).
    pub fn populated(root: PathBuf, cwd: &str, open_tabs: usize, closed_tabs: usize) -> Self {
        let store = StateStore::open_in(root);
        let noop: BroadcastFn = Arc::new(|_| {});
        let runner = AgentRunner::new(store.clone(), noop);

        for i in 0..closed_tabs {
            let tab = store
                .create_tab(
                    "claude",
                    Some(&format!("Closed Tab {i} — Benchmark Workspace")),
                    Some(cwd),
                    Some(PermissionMode::FullAccess),
                    Some("claude-sonnet-4-5"),
                    Some("Keep answers concise and well structured."),
                    None,
                )
                .expect("create closed tab");
            let _ = store.delete_tab(&tab.id);
        }

        for i in 0..open_tabs {
            let tab = store
                .create_tab(
                    "claude",
                    Some(&format!("Open Tab {i} — Active Benchmark Session")),
                    Some(cwd),
                    Some(PermissionMode::FullAccess),
                    Some("claude-sonnet-4-5"),
                    Some("Keep answers concise and well structured."),
                    None,
                )
                .expect("create open tab");
            for q in 0..3 {
                let _ = store.enqueue_message(
                    &tab.id,
                    &format!("Queued follow-up message {q} for tab {i}"),
                    None,
                    &[],
                    &[],
                    None,
                    None,
                );
            }
        }

        let _ = store.save_now();
        Self { store, runner }
    }

    pub fn read_open_tab_count(&self) -> usize {
        self.store.open_tab_count()
    }

    pub async fn sample_counters_once(&self) -> (Option<i64>, usize, usize) {
        let rss = resident_memory_bytes_async().await;
        let active_turns = self.runner.active_turn_count();
        let open_tabs = self.store.open_tab_count();
        (rss, active_turns, open_tabs)
    }
}

pub async fn shell_spawn_run_cleanup(tab_id: &str, cwd: &str) -> Result<(), String> {
    let mut shell = PersistentShell::spawn_async(tab_id.to_string(), cwd.to_string()).await?;
    let _outcome = shell
        .run_command("echo bench_ok", |_| {}, |_| {}, |_| {})
        .await?;
    shell.kill_and_cleanup_async().await;
    Ok(())
}

pub fn stage_sample_attachments(tab_id: &str, count: usize) -> Vec<String> {
    let png = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01";
    (0..count)
        .map(|_| {
            stage_attachment(tab_id, png, None, Some("image/png"))
                .expect("stage sample attachment")
                .id
        })
        .collect()
}

pub async fn validate_resolve_remove_cycle(
    tab_id: &str,
    cwd: &str,
    att_ids: &[String],
) -> Result<usize, String> {
    let _valid = validate_working_dir_async(cwd.to_string()).await?;
    let resolved = resolve_attachments_async(tab_id.to_string(), att_ids.to_vec()).await?;
    let n = resolved.len();
    remove_attachment_files_async(tab_id.to_string(), resolved).await;
    Ok(n)
}
