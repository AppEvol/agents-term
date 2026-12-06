use std::fs;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use crate::protocol::{ChatMessage, TabRecord};
use crate::pty::shell::{signal_process_group, PersistentShell, StdinState};
use crate::store::validate_working_dir_async;
use crate::sys::trace;
use crate::sys::util::{now_ms, truncate, MutexExt};

use super::stream::{
    push_capped_tail, ShellOutputTracker, MAX_SHELL_OUTPUT_BYTES, MAX_STDERR_SUMMARY_BYTES,
};
use super::{ActiveTurn, AgentRunner, ShellSessionEntry};

impl AgentRunner {
    pub async fn send_stdin(
        &self,
        tab_id: &str,
        data: Option<&str>,
        eof: bool,
    ) -> Result<(), &'static str> {
        let mut rx = {
            let active = self.active.lock_recovered();
            let Some(turn_arc) = active.get(tab_id) else {
                return Err("No running shell command accepts stdin");
            };
            let turn = turn_arc.lock_recovered();
            let Some(ref rx) = turn.stdin_rx else {
                return Err("No running shell command accepts stdin");
            };
            rx.clone()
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
        let entry = self.shell_sessions.lock_recovered().remove(tab_id);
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

    pub(super) fn run_shell_turn(
        &self,
        tab: TabRecord,
        msg_arc: Arc<Mutex<ChatMessage>>,
        command: String,
        cwd: String,
    ) {
        let tab_id = tab.id;
        let start = now_ms();
        self.set_status_detail(&tab_id, &format!("$ {}", truncate(&command, 60)));

        let msg_id = msg_arc.lock_recovered().id.clone();

        let (stdin_tx, stdin_rx) = tokio::sync::watch::channel(StdinState::Pending);
        let mut active_turn = ActiveTurn::new(
            msg_id,
            Arc::clone(&msg_arc),
            crate::protocol::AgentKind::SHELL.to_string(),
        );
        active_turn.stdin_rx = Some(stdin_rx);
        let active_arc = Arc::new(Mutex::new(active_turn));
        self.active
            .lock_recovered()
            .insert(tab_id.clone(), active_arc.clone());

        let runner = self.clone();
        tokio::spawn(async move {
            let _turn_span = trace::async_span("turn", "shell");
            let cwd = match validate_working_dir_async(cwd).await {
                Ok(valid) => valid,
                Err(err) => {
                    let _ = stdin_tx.send(StdinState::Closed);
                    {
                        let mut map = runner.active.lock_recovered();
                        if map
                            .get(&tab_id)
                            .map(|a| Arc::ptr_eq(a, &active_arc))
                            .unwrap_or(false)
                        {
                            map.remove(&tab_id);
                        }
                    }
                    runner.finish_turn_with_error(&tab_id, &msg_arc, &err);
                    return;
                }
            };
            if !runner
                .active
                .lock_recovered()
                .get(&tab_id)
                .is_some_and(|a| Arc::ptr_eq(a, &active_arc))
            {
                let _ = stdin_tx.send(StdinState::Closed);
                return;
            }
            let existing = runner.shell_sessions.lock_recovered().get(&tab_id).cloned();
            let mut reused_entry: Option<ShellSessionEntry> = None;
            if let Some(entry) = existing {
                let alive = {
                    let mut guard = entry.shell.lock().await;
                    guard.is_alive()
                };
                if alive {
                    reused_entry = Some(entry);
                } else {
                    let mut map = runner.shell_sessions.lock_recovered();
                    if map
                        .get(&tab_id)
                        .map(|e| Arc::ptr_eq(&e.shell, &entry.shell))
                        .unwrap_or(false)
                    {
                        map.remove(&tab_id);
                    }
                }
            }

            let entry = match reused_entry {
                Some(e) => e,
                None => match PersistentShell::spawn_async(tab_id.clone(), cwd.clone()).await {
                    Ok(shell) => {
                        let entry = ShellSessionEntry {
                            pid: shell.pid(),
                            session_dir: shell.session_dir().to_path_buf(),
                            shell: Arc::new(tokio::sync::Mutex::new(shell)),
                        };
                        runner
                            .shell_sessions
                            .lock_recovered()
                            .insert(tab_id.clone(), entry.clone());
                        entry
                    }
                    Err(err) => {
                        let _ = stdin_tx.send(StdinState::Closed);
                        {
                            let mut map = runner.active.lock_recovered();
                            if map
                                .get(&tab_id)
                                .map(|a| Arc::ptr_eq(a, &active_arc))
                                .unwrap_or(false)
                            {
                                map.remove(&tab_id);
                            }
                        }
                        runner.finish_turn_with_error(&tab_id, &msg_arc, &err);
                        return;
                    }
                },
            };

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
                let ma = msg_arc.clone();
                move |state: &mut ShellState, chunk: &str| {
                    if let Some(delta) = state.output.push_chunk(chunk) {
                        runner.emit_delta(&tid, &ma, Some(delta), None, false);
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
                    let mut map = runner.shell_sessions.lock_recovered();
                    if map
                        .get(&tab_id)
                        .map(|e| Arc::ptr_eq(&e.shell, &entry.shell))
                        .unwrap_or(false)
                    {
                        map.remove(&tab_id);
                    }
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
                runner.emit_delta(&tab_id, &msg_arc, Some(fence.to_string()), None, false);
            }

            match outcome {
                Ok(outcome) => {
                    runner
                        .finalize_turn(
                            &tab_id,
                            &msg_arc,
                            interrupted,
                            outcome.exit_code,
                            &stderr,
                            now_ms() - start,
                            None,
                            outcome.new_cwd,
                            None,
                            Vec::new(),
                            None,
                            None,
                        )
                        .await;
                }
                Err(err) => {
                    {
                        let mut map = runner.active.lock_recovered();
                        if map
                            .get(&tab_id)
                            .map(|a| Arc::ptr_eq(a, &active_arc))
                            .unwrap_or(false)
                        {
                            map.remove(&tab_id);
                        }
                    }
                    runner.finish_turn_with_error(&tab_id, &msg_arc, &err);
                }
            }
        });
    }
}
