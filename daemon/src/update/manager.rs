//! `UpdateManager`: runs app-requested updates and rollbacks inside the daemon and reports their
//! status. The file operations are in `staging.rs`, release checks in `verify.rs`.

use serde_json::json;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread;

use crate::protocol::{DaemonUpdatePhase, DaemonUpdateStatus, WhenBusy, WsServerEvent};
use crate::runner::AgentRunner;
use crate::sys::config::{prev_daemon_path, staged_daemon_path, update_pending_path};
use crate::sys::failpoint;
use crate::sys::log::{log_error, log_info};
use crate::sys::util::{lock_or_recover, now_ms};

use super::staging::{
    backup_current_binary_if_healthy, clear_last_error, clear_pending_update, current_running_hash,
    download_and_stage, is_executable_file, is_self_update_supported, read_last_error,
    read_pending_update, restore_prev_into_installed, rollback_status_snapshot,
    spawn_rollback_watchdog, swap_staged_into_installed, write_pending_update,
};
use super::verify::{validate_build_hash, validate_version_tag};
use super::{ApiError, PendingUpdate, RestartPlan, RESTART_FLUSH_DELAY};

struct UpdateStateInner {
    generation: u64,
    phase: DaemonUpdatePhase,
    target_version: Option<String>,
    target_build_hash: Option<String>,
    when_busy: Option<WhenBusy>,
    staged_path: Option<PathBuf>,
    pending_is_rollback: bool,
    detail: Option<String>,
    error: Option<String>,
    updated_at: i64,
}

impl UpdateStateInner {
    fn new() -> Self {
        Self {
            generation: 0,
            phase: DaemonUpdatePhase::Idle,
            target_version: None,
            target_build_hash: None,
            when_busy: None,
            staged_path: None,
            pending_is_rollback: false,
            detail: None,
            error: None,
            updated_at: now_ms(),
        }
    }
}

pub struct UpdateManager {
    host: String,
    port: u16,
    /// The `serve --trace-dir` folder, passed on to the daemon this one restarts into.
    trace_dir: Option<PathBuf>,
    runner: AgentRunner,
    broadcast: Arc<dyn Fn(WsServerEvent) + Send + Sync>,
    restart_tx: Mutex<Option<tokio::sync::oneshot::Sender<RestartPlan>>>,
    inner: Mutex<UpdateStateInner>,
}

#[derive(Clone)]
struct UpdateStateSnapshot {
    phase: DaemonUpdatePhase,
    target_version: Option<String>,
    target_build_hash: Option<String>,
    when_busy: Option<WhenBusy>,
    detail: Option<String>,
    error: Option<String>,
    updated_at: i64,
}

/// Performs the backup -> write pending marker -> atomic swap sequence so `update-pending.json`
/// is always durable on disk before the installed binary changes.
pub(super) fn prepare_staged_update_for_restart(
    staged_path: &Path,
    target_hash: &str,
) -> Result<PathBuf, String> {
    let prev_hash = backup_current_binary_if_healthy(target_hash)
        .map_err(|err| format!("Failed to back up current daemon binary: {err}"))?;

    let prior_pending = read_pending_update();
    let pending = PendingUpdate {
        target_hash: target_hash.to_string(),
        previous_hash: prev_hash,
        started_at: now_ms(),
        attempts: 0,
    };
    write_pending_update(&pending)?;
    failpoint::check_str("update.restart_after_pending_write", &update_pending_path())?;

    let installed = match swap_staged_into_installed(staged_path) {
        Ok(p) => p,
        Err(err) => {
            match prior_pending {
                Some(ref prev) => {
                    let _ = write_pending_update(prev);
                }
                None => clear_pending_update(),
            }
            return Err(format!("Failed to install staged daemon binary: {err}"));
        }
    };
    failpoint::check_str("update.restart_after_swap", &installed)?;
    Ok(installed)
}

/// Restores `.prev` into the installed binary path BEFORE clearing `update-pending.json` and
/// `update-last-error.json`, so a failed or interrupted restore never drops crash-loop protection.
pub(super) fn prepare_rollback_for_restart() -> Result<PathBuf, String> {
    let restored = restore_prev_into_installed()
        .map_err(|err| format!("Rollback failed to restore previous binary: {err}"))?;
    failpoint::check_str("update.rollback_after_restore", &restored)?;
    clear_pending_update();
    clear_last_error();
    Ok(restored)
}

impl UpdateManager {
    pub fn new(
        host: String,
        port: u16,
        trace_dir: Option<PathBuf>,
        runner: AgentRunner,
        broadcast: Arc<dyn Fn(WsServerEvent) + Send + Sync>,
        restart_tx: tokio::sync::oneshot::Sender<RestartPlan>,
    ) -> Arc<Self> {
        Arc::new(Self {
            host,
            port,
            trace_dir,
            runner,
            broadcast,
            restart_tx: Mutex::new(Some(restart_tx)),
            inner: Mutex::new(UpdateStateInner::new()),
        })
    }

    fn serve_args(&self) -> Vec<String> {
        let mut args = vec![
            "serve".to_string(),
            "--host".to_string(),
            self.host.clone(),
            "--port".to_string(),
            self.port.to_string(),
        ];
        if let Some(dir) = &self.trace_dir {
            args.push("--trace-dir".to_string());
            args.push(dir.to_string_lossy().into_owned());
        }
        let log_lvl = crate::sys::log::level();
        if log_lvl != crate::sys::log::LogLevel::Info {
            args.push("--log-level".to_string());
            args.push(log_lvl.as_str().to_string());
        }
        args
    }

    fn snapshot_locked(inner: &UpdateStateInner) -> UpdateStateSnapshot {
        UpdateStateSnapshot {
            phase: inner.phase.clone(),
            target_version: inner.target_version.clone(),
            target_build_hash: inner.target_build_hash.clone(),
            when_busy: inner.when_busy,
            detail: inner.detail.clone(),
            error: inner.error.clone(),
            updated_at: inner.updated_at,
        }
    }

    fn build_status_blocking(&self, snap: UpdateStateSnapshot) -> DaemonUpdateStatus {
        let active_tabs = self.runner.active_tab_ids();
        let active_turns_count = active_tabs.len();
        let (rollback_available, previous_build_hash) = rollback_status_snapshot();
        let last_error = read_last_error();
        DaemonUpdateStatus {
            state: snap.phase,
            target_version: snap.target_version,
            target_build_hash: snap.target_build_hash,
            current_build_hash: current_running_hash(),
            active_tab_ids: active_tabs,
            active_turns_count,
            when_busy: snap.when_busy,
            detail: snap.detail,
            error: snap.error,
            rollback_available,
            previous_build_hash,
            last_error,
            updated_at: snap.updated_at,
        }
    }

    async fn build_status_async(self: &Arc<Self>, snap: UpdateStateSnapshot) -> DaemonUpdateStatus {
        let mgr = Arc::clone(self);
        let fallback_snap = snap.clone();
        tokio::task::spawn_blocking(move || mgr.build_status_blocking(snap))
            .await
            .unwrap_or_else(|_| {
                let active_tabs = self.runner.active_tab_ids();
                let active_turns_count = active_tabs.len();
                DaemonUpdateStatus {
                    state: fallback_snap.phase,
                    target_version: fallback_snap.target_version,
                    target_build_hash: fallback_snap.target_build_hash,
                    current_build_hash: current_running_hash(),
                    active_tab_ids: active_tabs,
                    active_turns_count,
                    when_busy: fallback_snap.when_busy,
                    detail: fallback_snap.detail,
                    error: fallback_snap.error,
                    rollback_available: false,
                    previous_build_hash: None,
                    last_error: None,
                    updated_at: fallback_snap.updated_at,
                }
            })
    }

    pub async fn status_async(self: &Arc<Self>) -> DaemonUpdateStatus {
        let snap = {
            let inner = lock_or_recover(&self.inner);
            Self::snapshot_locked(&inner)
        };
        self.build_status_async(snap).await
    }

    fn broadcast_status(&self, status: DaemonUpdateStatus) {
        (self.broadcast)(WsServerEvent::DaemonUpdateStatus {
            update: status,
            ts: now_ms(),
        });
    }

    fn trigger_restart_async(self: &Arc<Self>, staged_path: PathBuf, target_hash: String) {
        let mgr = Arc::clone(self);
        thread::spawn(move || {
            // Allow HTTP 202 and WebSocket `daemon_update_status` ("restarting") frames to flush.
            thread::sleep(RESTART_FLUSH_DELAY);

            let installed = match prepare_staged_update_for_restart(&staged_path, &target_hash) {
                Ok(p) => p,
                Err(err) => {
                    mgr.fail_restart(err);
                    return;
                }
            };

            spawn_rollback_watchdog(&mgr.host, mgr.port, &target_hash);

            let plan = RestartPlan {
                binary_path: installed,
                serve_args: mgr.serve_args(),
            };
            if let Some(tx) = lock_or_recover(&mgr.restart_tx).take() {
                let _ = tx.send(plan);
            }
        });
    }

    fn trigger_rollback_restart_async(self: &Arc<Self>) {
        let mgr = Arc::clone(self);
        thread::spawn(move || {
            thread::sleep(RESTART_FLUSH_DELAY);
            let restored = match prepare_rollback_for_restart() {
                Ok(p) => p,
                Err(err) => {
                    mgr.fail_restart(err);
                    return;
                }
            };
            let plan = RestartPlan {
                binary_path: restored,
                serve_args: mgr.serve_args(),
            };
            if let Some(tx) = lock_or_recover(&mgr.restart_tx).take() {
                let _ = tx.send(plan);
            }
        });
    }

    fn fail_restart(&self, message: String) {
        log_error(&format!("Self-update restart aborted: {message}"));
        let snap = {
            let mut inner = lock_or_recover(&self.inner);
            inner.phase = DaemonUpdatePhase::Error;
            inner.detail = None;
            inner.error = Some(message);
            inner.updated_at = now_ms();
            Self::snapshot_locked(&inner)
        };
        let status = self.build_status_blocking(snap);
        self.broadcast_status(status);
    }

    /// Triggered by `AgentRunner` whenever active turns drain to 0.
    pub fn on_runner_idle(self: &Arc<Self>) {
        let pending = {
            let inner = lock_or_recover(&self.inner);
            inner.phase == DaemonUpdatePhase::PendingRestart
        };
        if !pending || !self.runner.active_tab_ids().is_empty() {
            return;
        }
        let mgr = Arc::clone(self);
        if let Ok(handle) = tokio::runtime::Handle::try_current() {
            handle.spawn_blocking(move || mgr.complete_idle_transition_blocking());
        } else {
            thread::spawn(move || mgr.complete_idle_transition_blocking());
        }
    }

    #[allow(clippy::too_many_lines)] // Idle-transition check, staged binary verification, and exec handoff.
    fn complete_idle_transition_blocking(self: &Arc<Self>) {
        enum IdleCandidate {
            None,
            Rollback {
                generation: u64,
            },
            Update {
                generation: u64,
                staged_path: PathBuf,
                target_hash: String,
            },
        }

        enum IdleAction {
            None,
            BroadcastError(UpdateStateSnapshot),
            RestartUpdate(PathBuf, String, UpdateStateSnapshot),
            RestartRollback(UpdateStateSnapshot),
        }

        if !self.runner.active_tab_ids().is_empty() {
            return;
        }

        let candidate = {
            let inner = lock_or_recover(&self.inner);
            if inner.phase != DaemonUpdatePhase::PendingRestart {
                IdleCandidate::None
            } else if inner.pending_is_rollback {
                IdleCandidate::Rollback {
                    generation: inner.generation,
                }
            } else if let (Some(staged_path), Some(target_hash)) =
                (inner.staged_path.clone(), inner.target_build_hash.clone())
            {
                IdleCandidate::Update {
                    generation: inner.generation,
                    staged_path,
                    target_hash,
                }
            } else {
                IdleCandidate::None
            }
        };

        let action = match candidate {
            IdleCandidate::None => IdleAction::None,
            IdleCandidate::Rollback { generation } => {
                let prev_ready = is_executable_file(&prev_daemon_path());
                if !self.runner.active_tab_ids().is_empty() {
                    return;
                }
                let mut inner = lock_or_recover(&self.inner);
                if inner.phase != DaemonUpdatePhase::PendingRestart
                    || inner.generation != generation
                    || !inner.pending_is_rollback
                {
                    IdleAction::None
                } else if !prev_ready {
                    inner.phase = DaemonUpdatePhase::Error;
                    inner.pending_is_rollback = false;
                    inner.detail = None;
                    inner.error = Some("Previous daemon backup is missing".to_string());
                    inner.updated_at = now_ms();
                    IdleAction::BroadcastError(Self::snapshot_locked(&inner))
                } else {
                    inner.phase = DaemonUpdatePhase::Restarting;
                    inner.pending_is_rollback = false;
                    inner.detail = Some("Reverting to previous daemon...".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    IdleAction::RestartRollback(Self::snapshot_locked(&inner))
                }
            }
            IdleCandidate::Update {
                generation,
                staged_path,
                target_hash,
            } => {
                let staged_ready = staged_path.is_file();
                if !self.runner.active_tab_ids().is_empty() {
                    return;
                }
                let mut inner = lock_or_recover(&self.inner);
                if inner.phase != DaemonUpdatePhase::PendingRestart
                    || inner.generation != generation
                    || inner.pending_is_rollback
                {
                    IdleAction::None
                } else if !staged_ready {
                    inner.phase = DaemonUpdatePhase::Error;
                    inner.detail = None;
                    inner.error = Some("Staged daemon binary is missing".to_string());
                    inner.updated_at = now_ms();
                    IdleAction::BroadcastError(Self::snapshot_locked(&inner))
                } else {
                    inner.phase = DaemonUpdatePhase::Restarting;
                    inner.detail = Some("Restarting daemon to apply update...".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    IdleAction::RestartUpdate(
                        staged_path,
                        target_hash,
                        Self::snapshot_locked(&inner),
                    )
                }
            }
        };

        match action {
            IdleAction::None => {}
            IdleAction::BroadcastError(snap) => {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
            }
            IdleAction::RestartUpdate(staged_path, target_hash, snap) => {
                log_info("All active turns completed; applying deferred daemon update");
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                self.trigger_restart_async(staged_path, target_hash);
            }
            IdleAction::RestartRollback(snap) => {
                log_info("All active turns completed; applying deferred daemon rollback");
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                self.trigger_rollback_restart_async();
            }
        }
    }

    /// Handles `POST /api/daemon/update`.
    /// Returns `(http_status, status)` on success.
    #[allow(clippy::too_many_lines)] // Update request validation, deduplication, and worker launch.
    pub async fn start_update(
        self: &Arc<Self>,
        raw_version: Option<&str>,
        raw_expected_hash: Option<&str>,
        when_busy: Option<WhenBusy>,
        force: bool,
    ) -> Result<(u16, DaemonUpdateStatus), ApiError> {
        if !is_self_update_supported() {
            return Err(ApiError::new(
                409,
                "self_update_disabled",
                "Self-update is disabled on this daemon",
            ));
        }

        let version_input = raw_version
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("latest");
        let version = validate_version_tag(version_input)
            .map_err(|e| ApiError::new(400, "invalid_version", e))?;

        let expected_hash = match raw_expected_hash.map(str::trim).filter(|s| !s.is_empty()) {
            Some(h) => Some(
                validate_build_hash(h)
                    .map_err(|e| ApiError::new(400, "invalid_expected_hash", e))?,
            ),
            None => None,
        };

        let when_busy = when_busy.unwrap_or(WhenBusy::Defer);

        // Check in-flight state and look for an already-staged pending update to force-apply.
        let (in_flight_snap, staged_candidate) = {
            let inner = lock_or_recover(&self.inner);
            if inner.phase.is_in_flight() {
                (Some(Self::snapshot_locked(&inner)), None)
            } else if inner.phase == DaemonUpdatePhase::PendingRestart
                && !inner.pending_is_rollback
                && when_busy == WhenBusy::Force
            {
                let version_matches = raw_version
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                    .map(|v| inner.target_version.as_deref() == Some(v))
                    .unwrap_or(true);
                let hash_matches = match (&expected_hash, &inner.target_build_hash) {
                    (Some(req_h), Some(cur_h)) => req_h.eq_ignore_ascii_case(cur_h),
                    (None, _) => true,
                    _ => false,
                };
                if version_matches && hash_matches {
                    if let (Some(staged_path), Some(target_hash)) =
                        (inner.staged_path.clone(), inner.target_build_hash.clone())
                    {
                        (None, Some((inner.generation, staged_path, target_hash)))
                    } else {
                        (None, None)
                    }
                } else {
                    (None, None)
                }
            } else {
                (None, None)
            }
        };

        if let Some(snap) = in_flight_snap {
            let st = self.build_status_async(snap).await;
            return Err(ApiError::new(
                409,
                "update_in_progress",
                "A daemon update is already in progress",
            )
            .with_extra(json!({ "status": st })));
        }

        if let Some((expected_gen, staged_path, target_hash)) = staged_candidate {
            let check_path = staged_path.clone();
            let exists = tokio::task::spawn_blocking(move || check_path.is_file())
                .await
                .unwrap_or(false);
            if exists {
                let committed = {
                    let mut inner = lock_or_recover(&self.inner);
                    if inner.phase == DaemonUpdatePhase::PendingRestart
                        && !inner.pending_is_rollback
                        && inner.generation == expected_gen
                    {
                        inner.phase = DaemonUpdatePhase::Restarting;
                        inner.when_busy = Some(WhenBusy::Force);
                        inner.detail =
                            Some("Restarting daemon to apply staged update...".to_string());
                        inner.error = None;
                        inner.updated_at = now_ms();
                        Some(Self::snapshot_locked(&inner))
                    } else {
                        None
                    }
                };
                if let Some(snap) = committed {
                    let _ = tokio::task::spawn_blocking(clear_last_error).await;
                    let immediate_status = self.build_status_async(snap).await;
                    self.broadcast_status(immediate_status.clone());
                    self.trigger_restart_async(staged_path, target_hash);
                    return Ok((202, immediate_status));
                }
            }
        }

        // Busy guard for `whenBusy == "reject"`.
        let active_tabs = self.runner.active_tab_ids();
        if when_busy == WhenBusy::Reject && !active_tabs.is_empty() {
            let st = self.status_async().await;
            return Err(ApiError::new(
                409,
                "busy",
                format!(
                    "Cannot update while {} agent turn(s) are active",
                    active_tabs.len()
                ),
            )
            .with_extra(json!({
                "activeTabIds": active_tabs,
                "activeTurnsCount": active_tabs.len(),
                "status": st,
            })));
        }

        // Fast-path up-to-date check when `expectedHash` already matches running daemon.
        if !force {
            if let Some(ref exp) = expected_hash {
                if exp.eq_ignore_ascii_case(&current_running_hash()) {
                    let (old_staged, snap) = {
                        let mut inner = lock_or_recover(&self.inner);
                        let old_staged = inner.staged_path.take();
                        inner.generation += 1;
                        inner.phase = DaemonUpdatePhase::UpToDate;
                        inner.target_version = Some(version);
                        inner.target_build_hash = Some(exp.clone());
                        inner.when_busy = Some(when_busy);
                        inner.pending_is_rollback = false;
                        inner.detail = Some("Daemon is already up to date".to_string());
                        inner.error = None;
                        inner.updated_at = now_ms();
                        (old_staged, Self::snapshot_locked(&inner))
                    };
                    let _ = tokio::task::spawn_blocking(move || {
                        if let Some(old) = old_staged {
                            let _ = fs::remove_file(old);
                        }
                        clear_last_error();
                    })
                    .await;
                    let st = self.build_status_async(snap).await;
                    self.broadcast_status(st.clone());
                    return Ok((200, st));
                }
            }
        }

        // Start background download/verify task.
        let transition = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.phase.is_in_flight() {
                Err(Self::snapshot_locked(&inner))
            } else {
                let old_staged = inner.staged_path.take();
                inner.generation += 1;
                let gen = inner.generation;
                inner.phase = DaemonUpdatePhase::Checking;
                inner.target_version = Some(version.clone());
                inner.target_build_hash = expected_hash.clone();
                inner.when_busy = Some(when_busy);
                inner.pending_is_rollback = false;
                inner.detail = Some("Checking release checksum...".to_string());
                inner.error = None;
                inner.updated_at = now_ms();
                Ok((gen, old_staged, Self::snapshot_locked(&inner)))
            }
        };

        let (job_gen, old_staged, checking_snap) = match transition {
            Ok(v) => v,
            Err(snap) => {
                let st = self.build_status_async(snap).await;
                return Err(ApiError::new(
                    409,
                    "update_in_progress",
                    "A daemon update is already in progress",
                )
                .with_extra(json!({ "status": st })));
            }
        };

        let _ = tokio::task::spawn_blocking(move || {
            if let Some(old) = old_staged {
                let _ = fs::remove_file(old);
            }
            clear_last_error();
        })
        .await;

        let checking_status = self.build_status_async(checking_snap).await;
        self.broadcast_status(checking_status.clone());

        let mgr = Arc::clone(self);
        thread::spawn(move || {
            mgr.run_update_worker(job_gen, version, expected_hash, when_busy, force);
        });

        Ok((202, checking_status))
    }

    #[allow(clippy::too_many_lines)] // Staged release download, signature verification, and activation worker.
    fn run_update_worker(
        self: &Arc<Self>,
        job_gen: u64,
        version: String,
        expected_hash: Option<String>,
        when_busy: WhenBusy,
        force: bool,
    ) {
        let mgr_phase = Arc::clone(self);
        let staged = match download_and_stage(&version, expected_hash.as_deref(), move |phase| {
            let detail = match phase {
                DaemonUpdatePhase::Checking => "Checking release checksum...",
                DaemonUpdatePhase::Downloading => "Downloading daemon binary...",
                DaemonUpdatePhase::Verifying => "Verifying SHA-256 and binary health...",
                _ => return,
            };
            let maybe_snap = {
                let mut inner = lock_or_recover(&mgr_phase.inner);
                if inner.generation != job_gen || inner.phase == phase {
                    None
                } else {
                    inner.phase = phase;
                    inner.detail = Some(detail.to_string());
                    inner.updated_at = now_ms();
                    Some(Self::snapshot_locked(&inner))
                }
            };
            if let Some(snap) = maybe_snap {
                let st = mgr_phase.build_status_blocking(snap);
                mgr_phase.broadcast_status(st);
            }
        }) {
            Ok(s) => s,
            Err(err) => {
                let maybe_snap = {
                    let mut inner = lock_or_recover(&self.inner);
                    if inner.generation != job_gen {
                        None
                    } else {
                        inner.phase = DaemonUpdatePhase::Error;
                        inner.detail = None;
                        inner.error = Some(err);
                        inner.updated_at = now_ms();
                        Some(Self::snapshot_locked(&inner))
                    }
                };
                if let Some(snap) = maybe_snap {
                    let st = self.build_status_blocking(snap);
                    self.broadcast_status(st);
                }
                return;
            }
        };

        // Check if cancelled while downloading.
        let cancelled = {
            let inner = lock_or_recover(&self.inner);
            inner.generation != job_gen
        };
        if cancelled {
            let _ = fs::remove_file(&staged.staged_path);
            return;
        }

        // Check if already running the downloaded build hash.
        if !force
            && staged
                .build_hash
                .eq_ignore_ascii_case(&current_running_hash())
        {
            let _ = fs::remove_file(&staged.staged_path);
            let maybe_snap = {
                let mut inner = lock_or_recover(&self.inner);
                if inner.generation != job_gen {
                    None
                } else {
                    inner.phase = DaemonUpdatePhase::UpToDate;
                    inner.target_build_hash = Some(staged.build_hash);
                    inner.staged_path = None;
                    inner.detail = Some("Daemon is already up to date".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    Some(Self::snapshot_locked(&inner))
                }
            };
            if let Some(snap) = maybe_snap {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
            }
            return;
        }

        // Decide whether to restart immediately, defer, or reject.
        enum NextAction {
            RemoveOnly(PathBuf),
            BroadcastAfterRemove(PathBuf, UpdateStateSnapshot),
            RestartNow(PathBuf, String, UpdateStateSnapshot),
            DeferredCheckIdle(UpdateStateSnapshot),
        }

        let active_tabs = self.runner.active_tab_ids();
        let action = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.generation != job_gen {
                NextAction::RemoveOnly(staged.staged_path)
            } else {
                inner.target_build_hash = Some(staged.build_hash.clone());
                if active_tabs.is_empty() || when_busy == WhenBusy::Force {
                    inner.phase = DaemonUpdatePhase::Restarting;
                    inner.staged_path = Some(staged.staged_path.clone());
                    inner.pending_is_rollback = false;
                    inner.detail = Some("Restarting daemon to apply update...".to_string());
                    inner.error = None;
                    inner.updated_at = now_ms();
                    let snap = Self::snapshot_locked(&inner);
                    NextAction::RestartNow(staged.staged_path, staged.build_hash, snap)
                } else if when_busy == WhenBusy::Reject {
                    inner.phase = DaemonUpdatePhase::Error;
                    inner.staged_path = None;
                    inner.pending_is_rollback = false;
                    inner.detail = None;
                    inner.error = Some(format!(
                        "Cannot restart while {} agent turn(s) are active",
                        active_tabs.len()
                    ));
                    inner.updated_at = now_ms();
                    let snap = Self::snapshot_locked(&inner);
                    NextAction::BroadcastAfterRemove(staged.staged_path, snap)
                } else {
                    inner.phase = DaemonUpdatePhase::PendingRestart;
                    inner.staged_path = Some(staged.staged_path);
                    inner.pending_is_rollback = false;
                    inner.detail = Some(format!(
                        "Update verified; waiting for {} active turn(s) to finish",
                        active_tabs.len()
                    ));
                    inner.error = None;
                    inner.updated_at = now_ms();
                    let snap = Self::snapshot_locked(&inner);
                    NextAction::DeferredCheckIdle(snap)
                }
            }
        };

        match action {
            NextAction::RemoveOnly(path) => {
                let _ = fs::remove_file(path);
            }
            NextAction::BroadcastAfterRemove(path, snap) => {
                let _ = fs::remove_file(path);
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
            }
            NextAction::RestartNow(staged_path, target_hash, snap) => {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                self.trigger_restart_async(staged_path, target_hash);
            }
            NextAction::DeferredCheckIdle(snap) => {
                let st = self.build_status_blocking(snap);
                self.broadcast_status(st);
                // Close any race where the last active turn finished right as we transitioned.
                if self.runner.active_tab_ids().is_empty() {
                    self.on_runner_idle();
                }
            }
        }
    }

    /// Handles `DELETE /api/daemon/update`.
    pub async fn cancel_update(self: &Arc<Self>) -> Result<DaemonUpdateStatus, ApiError> {
        let (old_staged, snap) = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.phase == DaemonUpdatePhase::Restarting {
                return Err(ApiError::new(
                    409,
                    "restart_in_progress",
                    "Cannot cancel update while daemon restart is already in progress",
                ));
            }
            inner.generation += 1;
            let old_staged = inner.staged_path.take();
            inner.phase = DaemonUpdatePhase::Idle;
            inner.target_version = None;
            inner.target_build_hash = None;
            inner.when_busy = None;
            inner.pending_is_rollback = false;
            inner.detail = None;
            inner.error = None;
            inner.updated_at = now_ms();
            (old_staged, Self::snapshot_locked(&inner))
        };
        let _ = tokio::task::spawn_blocking(move || {
            if let Some(staged) = old_staged {
                let _ = fs::remove_file(staged);
            }
            let _ = fs::remove_file(staged_daemon_path());
        })
        .await;
        let status = self.build_status_async(snap).await;
        self.broadcast_status(status.clone());
        Ok(status)
    }

    /// Handles `POST /api/daemon/rollback`.
    pub async fn start_rollback(
        self: &Arc<Self>,
        when_busy: Option<WhenBusy>,
    ) -> Result<DaemonUpdateStatus, ApiError> {
        let when_busy = when_busy.unwrap_or(WhenBusy::Force);

        let (rollback_available, prev_hash) = tokio::task::spawn_blocking(rollback_status_snapshot)
            .await
            .unwrap_or((false, None));
        if !rollback_available {
            return Err(ApiError::new(
                409,
                "no_rollback_available",
                "No previous daemon backup is available for rollback",
            ));
        }

        let active_tabs = self.runner.active_tab_ids();
        if when_busy == WhenBusy::Reject && !active_tabs.is_empty() {
            let st = self.status_async().await;
            return Err(ApiError::new(
                409,
                "busy",
                format!(
                    "Cannot rollback while {} agent turn(s) are active",
                    active_tabs.len()
                ),
            )
            .with_extra(json!({
                "activeTabIds": active_tabs,
                "activeTurnsCount": active_tabs.len(),
                "status": st,
            })));
        }

        let active_now = self.runner.active_tab_ids();
        let transition = {
            let mut inner = lock_or_recover(&self.inner);
            if inner.phase.is_in_flight() {
                Err(Self::snapshot_locked(&inner))
            } else {
                let old_staged = inner.staged_path.take();
                inner.generation += 1;
                inner.target_version = Some("rollback".to_string());
                inner.target_build_hash = prev_hash;
                inner.when_busy = Some(when_busy);
                inner.error = None;
                inner.updated_at = now_ms();

                if when_busy == WhenBusy::Defer && !active_now.is_empty() {
                    inner.phase = DaemonUpdatePhase::PendingRestart;
                    inner.pending_is_rollback = true;
                    inner.detail = Some(format!(
                        "Rollback queued; waiting for {} active turn(s) to finish",
                        active_now.len()
                    ));
                    Ok((old_staged, Self::snapshot_locked(&inner), true))
                } else {
                    inner.phase = DaemonUpdatePhase::Restarting;
                    inner.pending_is_rollback = false;
                    inner.detail = Some("Reverting to previous daemon...".to_string());
                    Ok((old_staged, Self::snapshot_locked(&inner), false))
                }
            }
        };

        let (old_staged, snap, should_defer) = match transition {
            Ok(v) => v,
            Err(snap) => {
                let st = self.build_status_async(snap).await;
                return Err(ApiError::new(
                    409,
                    "update_in_progress",
                    "A daemon update or restart is already in progress",
                )
                .with_extra(json!({ "status": st })));
            }
        };

        let _ = tokio::task::spawn_blocking(move || {
            clear_last_error();
            if let Some(staged) = old_staged {
                let _ = fs::remove_file(staged);
            }
            let _ = fs::remove_file(staged_daemon_path());
        })
        .await;

        let status = self.build_status_async(snap).await;
        self.broadcast_status(status.clone());

        if should_defer {
            if self.runner.active_tab_ids().is_empty() {
                self.on_runner_idle();
            }
        } else {
            self.trigger_rollback_restart_async();
        }

        Ok(status)
    }
}
