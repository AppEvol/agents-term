//! Command-mode shell turns: the per-tab session pool, running one command as a turn, and stdin.
//!
//! The bash process itself is [`PersistentShell`] in `pty/shell.rs`. Interactive PTY tabs do not go
//! through the runner; they are served by [`crate::pty`].

use std::collections::HashMap;
use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::protocol::TabRecord;
use crate::pty::shell::{signal_process_group, PersistentShell, StdinState};
use crate::sys::trace;
use crate::sys::util::{lock_or_recover, now_ms, truncate, MutexExt};
use crate::sys::working_dir::validate_working_dir_async;

use super::lifecycle::TurnOutcome;
use super::stream::{
    push_capped_tail, ShellOutputTracker, MAX_SHELL_OUTPUT_BYTES, MAX_STDERR_SUMMARY_BYTES,
};
use super::turns::ActiveTurn;
use super::AgentRunner;

#[derive(Clone)]
pub(super) struct ShellSessionEntry {
    pub(super) pid: u32,
    pub(super) session_dir: PathBuf,
    pub(super) shell: Arc<tokio::sync::Mutex<PersistentShell>>,
}

/// Manages per-tab persistent command-mode bash sessions, keeping all process spawning and
/// filesystem cleanup off Tokio worker threads.
///
/// Lock invariant: `sessions` is a leaf lock — never held across `.await`, `PersistentShell`
/// mutex acquisitions, or filesystem operations.
#[derive(Clone, Default)]
pub(super) struct ShellSessionPool {
    sessions: Arc<Mutex<HashMap<String, ShellSessionEntry>>>,
}

impl ShellSessionPool {
    pub(super) fn new() -> Self {
        Self::default()
    }

    pub(super) async fn get_or_spawn(
        &self,
        tab_id: &str,
        cwd: &str,
    ) -> Result<ShellSessionEntry, String> {
        let existing = self.sessions.lock_recovered().get(tab_id).cloned();
        if let Some(entry) = existing {
            let alive = {
                let mut guard = entry.shell.lock().await;
                guard.is_alive()
            };
            if alive {
                return Ok(entry);
            }
            self.remove_if_same(tab_id, &entry);
        }

        let shell = PersistentShell::spawn_async(tab_id.to_string(), cwd.to_string()).await?;
        let entry = ShellSessionEntry {
            pid: shell.pid(),
            session_dir: shell.session_dir().to_path_buf(),
            shell: Arc::new(tokio::sync::Mutex::new(shell)),
        };
        self.sessions
            .lock_recovered()
            .insert(tab_id.to_string(), entry.clone());
        Ok(entry)
    }

    pub(super) fn remove_if_same(&self, tab_id: &str, entry: &ShellSessionEntry) -> bool {
        let mut map = self.sessions.lock_recovered();
        if map
            .get(tab_id)
            .is_some_and(|e| Arc::ptr_eq(&e.shell, &entry.shell))
        {
            map.remove(tab_id);
            true
        } else {
            false
        }
    }

    pub(super) async fn reset(&self, tab_id: &str) {
        let entry = self.sessions.lock_recovered().remove(tab_id);
        if let Some(entry) = entry {
            if let Ok(mut shell) = entry.shell.try_lock() {
                shell.kill_and_cleanup_async().await;
            } else {
                signal_process_group(entry.pid, libc::SIGKILL);
                let session_dir = entry.session_dir;
                let _ = tokio::task::spawn_blocking(move || {
                    let _ = fs::remove_dir_all(&session_dir);
                })
                .await;
            }
        }
    }

    pub(super) async fn shutdown_all(&self) {
        let shells: Vec<ShellSessionEntry> = {
            let mut map = lock_or_recover(&self.sessions);
            map.drain().map(|(_, entry)| entry).collect()
        };
        if !shells.is_empty() {
            let _ = tokio::task::spawn_blocking(move || {
                for entry in shells {
                    if let Ok(mut shell) = entry.shell.try_lock() {
                        shell.kill_and_cleanup();
                    } else {
                        signal_process_group(entry.pid, libc::SIGKILL);
                        let _ = fs::remove_dir_all(&entry.session_dir);
                    }
                }
            })
            .await;
        }
    }
}

impl AgentRunner {
    pub async fn send_stdin(
        &self,
        tab_id: &str,
        data: Option<&str>,
        eof: bool,
    ) -> Result<(), &'static str> {
        let Some(mut rx) = self.turns.stdin_rx(tab_id) else {
            return Err("No running shell command accepts stdin");
        };

        let handle = loop {
            let state = rx.borrow_and_update().clone();
            match state {
                StdinState::Ready(h) => break h,
                StdinState::Closed => return Err("No running shell command accepts stdin"),
                StdinState::Pending => {
                    if tokio::time::timeout(Duration::from_secs(5), rx.changed())
                        .await
                        .ok()
                        .and_then(Result::ok)
                        .is_none()
                    {
                        return Err("No running shell command accepts stdin");
                    }
                }
            }
        };

        handle.write_and_maybe_eof(data, eof).await
    }

    pub async fn reset_shell_session(&self, tab_id: &str) {
        self.shell_pool.reset(tab_id).await;
    }

    #[allow(clippy::too_many_lines)] // Shell turn execution wiring across interactive PTY and one-shot modes.
    pub(super) fn run_shell_turn(
        &self,
        tab: TabRecord,
        msg_id: String,
        command: String,
        cwd: String,
    ) {
        let tab_id = tab.id;
        let start = now_ms();
        self.set_status_detail(&tab_id, &format!("$ {}", truncate(&command, 60)));

        let (stdin_tx, stdin_rx) = tokio::sync::watch::channel(StdinState::Pending);
        let mut active_turn = ActiveTurn::new(
            msg_id.clone(),
            crate::protocol::AgentKind::SHELL.to_string(),
        );
        active_turn.stdin_rx = Some(stdin_rx);
        let active_arc = Arc::new(Mutex::new(active_turn));
        self.turns.insert(tab_id.clone(), active_arc.clone());

        let runner = self.clone();
        tokio::spawn(async move {
            let _turn_span = trace::async_span("turn", "shell");
            let cwd = match validate_working_dir_async(cwd).await {
                Ok(valid) => valid,
                Err(err) => {
                    let _ = stdin_tx.send(StdinState::Closed);
                    runner.turns.remove_if_same(&tab_id, &active_arc);
                    runner.finish_turn_with_error(&tab_id, &msg_id, &err);
                    return;
                }
            };
            if !runner.turns.is_same_active(&tab_id, &active_arc) {
                let _ = stdin_tx.send(StdinState::Closed);
                return;
            }
            let entry = match runner.shell_pool.get_or_spawn(&tab_id, &cwd).await {
                Ok(entry) => entry,
                Err(err) => {
                    let _ = stdin_tx.send(StdinState::Closed);
                    runner.turns.remove_if_same(&tab_id, &active_arc);
                    runner.finish_turn_with_error(&tab_id, &msg_id, &err);
                    return;
                }
            };
            if !runner.turns.is_same_active(&tab_id, &active_arc) {
                let _ = stdin_tx.send(StdinState::Closed);
                if !runner.turns.is_running(&tab_id)
                    && runner.shell_pool.remove_if_same(&tab_id, &entry)
                {
                    let mut shell = entry.shell.lock().await;
                    shell.kill_and_cleanup_async().await;
                }
                return;
            }

            {
                let mut turn = active_arc.lock_recovered();
                turn.pid = Some(entry.pid);
                if let Some(sig) = turn.signal_on_spawn.take() {
                    signal_process_group(entry.pid, sig);
                }
            }

            struct ShellState {
                stderr: String,
                output: ShellOutputTracker,
            }

            let st = Arc::new(Mutex::new(ShellState {
                stderr: String::new(),
                output: ShellOutputTracker::new(MAX_SHELL_OUTPUT_BYTES),
            }));

            let append_text = {
                let runner = runner.clone();
                let tid = tab_id.clone();
                let mid = msg_id.clone();
                move |state: &mut ShellState, chunk: &str| {
                    if let Some(delta) = state.output.push_chunk(chunk) {
                        runner.emit_delta(&tid, &mid, Some(delta), None, false);
                    }
                }
            };

            let st_out = st.clone();
            let append_out = append_text.clone();
            let on_stdout = move |chunk: String| {
                let mut state = st_out.lock_recovered();
                append_out(&mut state, &chunk);
            };

            let st_err = st.clone();
            let append_err = append_text;
            let on_stderr = move |chunk: String| {
                let mut state = st_err.lock_recovered();
                push_capped_tail(&mut state.stderr, &chunk, MAX_STDERR_SUMMARY_BYTES);
                append_err(&mut state, &chunk);
            };

            let stdin_tx_ready = stdin_tx.clone();
            let active_for_interrupt = Arc::clone(&active_arc);
            let active_for_reap = Arc::clone(&active_arc);
            let outcome = {
                let mut shell = entry.shell.lock().await;
                let res = shell
                    .run_command_with_hooks(
                        &command,
                        move |stdin_handle| {
                            let _ = stdin_tx_ready.send(StdinState::Ready(stdin_handle));
                        },
                        on_stdout,
                        on_stderr,
                        move || active_for_interrupt.lock_recovered().interrupted,
                        move || {
                            let mut turn = active_for_reap.lock_recovered();
                            turn.cancel_escalation();
                            turn.pid = None;
                        },
                    )
                    .await;
                let _ = stdin_tx.send(StdinState::Closed);

                let interrupted = active_arc.lock_recovered().interrupted;
                let drop_session = match &res {
                    Ok(o) => !o.shell_alive || interrupted,
                    Err(_) => true,
                };
                if drop_session {
                    shell.kill_and_cleanup_async().await;
                    runner.shell_pool.remove_if_same(&tab_id, &entry);
                }
                {
                    let mut turn = active_arc.lock_recovered();
                    turn.cancel_escalation();
                    turn.pid = None;
                }
                res
            };

            let interrupted = active_arc.lock_recovered().interrupted;
            let (stderr, closing_fence) = {
                let mut state = st.lock_recovered();
                (state.stderr.clone(), state.output.close_fence())
            };

            if let Some(fence) = closing_fence {
                runner.emit_delta(&tab_id, &msg_id, Some(fence.to_string()), None, false);
            }

            match outcome {
                Ok(outcome) => {
                    runner
                        .finalize_turn(
                            &tab_id,
                            &msg_id,
                            TurnOutcome {
                                interrupted,
                                exit_code: outcome.exit_code,
                                stderr_text: stderr,
                                duration_ms: now_ms() - start,
                                new_cwd: outcome.new_cwd,
                                ..Default::default()
                            },
                        )
                        .await;
                }
                Err(err) => {
                    runner.turns.remove_if_same(&tab_id, &active_arc);
                    runner.finish_turn_with_error(&tab_id, &msg_id, &err);
                }
            }
        });
    }
}
