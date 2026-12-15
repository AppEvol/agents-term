use std::future::Future;
use std::process::Stdio;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio::io::unix::AsyncFd;
use tokio::io::{AsyncRead, AsyncReadExt, Interest};
use tokio::process::Command;

use crate::harnesses::turn::{
    read_idle_file_poll_chunk, validate_model_name, validate_session_id,
    TurnOutcome as HarnessTurnOutcome, TurnParser, TurnRequest, TurnSink,
};
use crate::harnesses::{Harness, OutputStream};
use crate::protocol::{PermissionMode, TabRecord};
use crate::pty::shell::signal_process_group;
use crate::store::validate_working_dir;
use crate::sys::config::{enriched_path, resolve_binary};
use crate::sys::log::log_warn;
use crate::sys::trace;
use crate::sys::util::{lock_or_recover, now_ms, open_pidfd, MutexExt};

use super::lifecycle::TurnOutcome;
use super::stream::{
    effective_system_prompt, existing_attachments_dir, push_capped_tail, BoundedLineSplitter,
    MAX_HARNESS_STDERR_LINE_BYTES, MAX_HARNESS_STDOUT_LINE_BYTES, MAX_STDERR_SUMMARY_BYTES,
};
use super::turns::{ActiveTurn, TurnStreamFilters};
use super::AgentRunner;

/// Parameters for spawning a harness CLI subprocess and streaming its stdout/stderr.
pub(super) struct SpawnHarnessRequest {
    pub(super) tab_id: String,
    pub(super) active_arc: Arc<Mutex<ActiveTurn>>,
    pub(super) msg_id: String,
    pub(super) argv: Vec<String>,
    pub(super) cwd: String,
    pub(super) label: String,
}

/// Parameters for starting a coding-agent harness turn.
pub(super) struct StartTurnRequest {
    pub(super) harness: &'static dyn Harness,
    pub(super) tab: TabRecord,
    pub(super) msg_id: String,
    pub(super) prompt: String,
    pub(super) cwd: String,
    pub(super) permission_mode: PermissionMode,
    pub(super) filters: TurnStreamFilters,
}

/// Interval of stdout silence before invoking a parser's auxiliary file poll fallback.
const STDOUT_IDLE_POLL_INTERVAL: Duration = Duration::from_secs(2);

/// Periodic callback invoked when a spawned child's stdout has produced no bytes for `interval`.
pub(super) struct StdoutIdlePoll<FIdle> {
    pub(super) interval: Duration,
    pub(super) on_idle: FIdle,
}

/// Runs one idle-poll cycle for a live [`TurnParser`]: queries its optional auxiliary file
/// target under lock, performs the bounded file read in `spawn_blocking`, and feeds any
/// newly appended lines back to the parser if the turn is still active and uninterrupted.
pub(super) async fn poll_parser_idle_file(
    runner: &AgentRunner,
    tab_id: &str,
    active: &Arc<Mutex<ActiveTurn>>,
    parser: &Arc<Mutex<Option<Box<dyn TurnParser>>>>,
    sink: &TurnSink,
) {
    let target = {
        if !runner.turns.is_same_active(tab_id, active) || active.lock_recovered().interrupted {
            return;
        }
        let guard = parser.lock_recovered();
        guard.as_ref().and_then(|p| p.idle_file_poll_target())
    };
    let Some(target) = target else {
        return;
    };
    let poll_res = tokio::task::spawn_blocking(move || read_idle_file_poll_chunk(&target))
        .await
        .ok()
        .flatten();
    let Some(poll_res) = poll_res else {
        return;
    };
    if !runner.turns.is_same_active(tab_id, active) || active.lock_recovered().interrupted {
        return;
    }
    if let Some(p) = parser.lock_recovered().as_mut() {
        p.handle_idle_file_poll(poll_res, sink);
    }
}

impl AgentRunner {
    #[cfg(test)]
    pub(super) async fn run_spawned_process<FOut, FErr, FClose, Fut>(
        &self,
        req: SpawnHarnessRequest,
        on_stdout: FOut,
        on_stderr: FErr,
        on_close: FClose,
    ) where
        FOut: FnMut(String) + Send + 'static,
        FErr: FnMut(String) + Send + 'static,
        FClose: FnOnce(Option<i32>, bool) -> Fut + Send + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        self.run_spawned_process_with_idle(
            req,
            on_stdout,
            on_stderr,
            None::<StdoutIdlePoll<fn() -> std::future::Ready<()>>>,
            on_close,
        )
        .await;
    }

    #[allow(clippy::too_many_lines)] // Process spawn, pidfd reaper, and concurrent UTF-8 stdout/stderr pump.
    pub(super) async fn run_spawned_process_with_idle<FOut, FErr, FIdle, FutIdle, FClose, Fut>(
        &self,
        req: SpawnHarnessRequest,
        on_stdout: FOut,
        on_stderr: FErr,
        stdout_idle: Option<StdoutIdlePoll<FIdle>>,
        on_close: FClose,
    ) where
        FOut: FnMut(String) + Send + 'static,
        FErr: FnMut(String) + Send + 'static,
        FIdle: FnMut() -> FutIdle + Send + 'static,
        FutIdle: Future<Output = ()> + Send,
        FClose: FnOnce(Option<i32>, bool) -> Fut + Send + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        let SpawnHarnessRequest {
            tab_id,
            active_arc,
            msg_id,
            argv,
            cwd,
            label,
        } = req;
        let runner = self.clone();
        let mut turn_span = trace::async_span("turn", label.clone());
        let mut cmd = Command::new(&argv[0]);
        if argv.len() > 1 {
            cmd.args(&argv[1..]);
        }
        cmd.current_dir(&cwd)
            .env("PATH", enriched_path())
            .env("FORCE_COLOR", "0")
            .env("NO_COLOR", "1")
            .env("TERM", "dumb")
            .env("AGENTSTERM_TAB_ID", &tab_id)
            .env("AGENTSTERM_MESSAGE_ID", &msg_id)
            .stdin(Stdio::null())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        // Put child and all its descendants into a new session / process group so
        // interrupt can cleanly signal and kill the entire subtree (#52).
        unsafe {
            cmd.pre_exec(|| {
                if libc::setsid() == -1 {
                    return Err(std::io::Error::last_os_error());
                }
                Ok(())
            });
        }

        let mut child = match cmd.spawn() {
            Ok(c) => c,
            Err(err) => {
                active_arc.lock_recovered().cancel_escalation();
                if runner.turns.remove_if_same(&tab_id, &active_arc) {
                    runner.finish_turn_with_error(
                        &tab_id,
                        &msg_id,
                        &format!("Failed to start {label}: {err}"),
                    );
                }
                return;
            }
        };

        let child_pid = child.id();
        // Open a pidfd before waiting so we can observe child exit, cancel escalation, and sweep
        // any surviving interrupted grandchildren BEFORE `child.wait()` reaps and releases the PID.
        let pidfd_wait = child_pid.and_then(open_pidfd).and_then(|fd| {
            // SAFETY: `fd` is an `OwnedFd` kept alive by the `AsyncFd` until dropped.
            unsafe { AsyncFd::register_with_interest(fd, Interest::READABLE) }.ok()
        });
        {
            let mut turn = active_arc.lock_recovered();
            turn.pid = child_pid;
            if let Some(sig) = turn.signal_on_spawn.take() {
                if let Some(pid) = child_pid {
                    signal_process_group(pid, sig);
                }
            }
        }

        let (Some(stdout), Some(stderr)) = (child.stdout.take(), child.stderr.take()) else {
            active_arc.lock_recovered().cancel_escalation();
            if runner.turns.remove_if_same(&tab_id, &active_arc) {
                runner.finish_turn_with_error(
                    &tab_id,
                    &msg_id,
                    &format!("Failed to attach stdio pipes for {label}"),
                );
            }
            return;
        };

        async fn pump_utf8<R, F, FIdle, FutIdle>(
            mut reader: R,
            mut cb: F,
            mut idle: Option<StdoutIdlePoll<FIdle>>,
        ) where
            R: AsyncRead + Unpin,
            F: FnMut(String),
            FIdle: FnMut() -> FutIdle,
            FutIdle: Future<Output = ()>,
        {
            let mut buf = vec![0u8; 65_536];
            let mut pending = Vec::new();
            loop {
                let read_res = if let Some(ref mut poll) = idle {
                    match tokio::time::timeout(poll.interval, reader.read(&mut buf)).await {
                        Ok(res) => res,
                        Err(_) => {
                            (poll.on_idle)().await;
                            continue;
                        }
                    }
                } else {
                    reader.read(&mut buf).await
                };
                match read_res {
                    Ok(0) => break,
                    Ok(n) => {
                        let mut span = trace::span("turn.output_chunk");
                        span.arg_int("bytes", n as i64);
                        pending.extend_from_slice(&buf[..n]);
                        loop {
                            match std::str::from_utf8(&pending) {
                                Ok(s) => {
                                    if !s.is_empty() {
                                        cb(s.to_string());
                                    }
                                    pending.clear();
                                    break;
                                }
                                Err(err) => {
                                    let valid_len = err.valid_up_to();
                                    if valid_len > 0 {
                                        let valid = String::from_utf8_lossy(&pending[..valid_len])
                                            .into_owned();
                                        cb(valid);
                                        pending.drain(..valid_len);
                                    }
                                    if let Some(err_len) = err.error_len() {
                                        cb("\u{FFFD}".to_string());
                                        pending.drain(..err_len);
                                    } else {
                                        // Incomplete trailing multi-byte UTF-8 sequence; wait for more bytes.
                                        break;
                                    }
                                }
                            }
                        }
                    }
                    Err(_) => break,
                }
            }
            if !pending.is_empty() {
                cb(String::from_utf8_lossy(&pending).into_owned());
            }
        }

        let wait_active = Arc::clone(&active_arc);
        let wait_child = async move {
            if let Some(pidfd_async) = pidfd_wait {
                let _ = pidfd_async.readable().await;
                let (interrupted, pid) = {
                    let mut turn = wait_active.lock_recovered();
                    turn.cancel_escalation();
                    (turn.interrupted, turn.pid.take())
                };
                if interrupted {
                    if let Some(p) = pid {
                        // Sweep any surviving grandchildren in the child's process group before
                        // `child.wait()` reaps and frees the leader PID.
                        signal_process_group(p, libc::SIGKILL);
                    }
                }
                child.wait().await
            } else {
                let status = child.wait().await;
                let mut turn = wait_active.lock_recovered();
                turn.cancel_escalation();
                turn.pid = None;
                status
            }
        };

        let (_, _, status) = tokio::join!(
            pump_utf8(stdout, on_stdout, stdout_idle),
            pump_utf8(
                stderr,
                on_stderr,
                None::<StdoutIdlePoll<fn() -> std::future::Ready<()>>>,
            ),
            wait_child
        );

        let code = status.ok().and_then(|s| s.code());
        let interrupted = lock_or_recover(&active_arc).interrupted;
        if let Some(code) = code {
            turn_span.arg_int("exit_code", i64::from(code));
        }
        turn_span.arg_str(
            "outcome",
            if interrupted { "interrupted" } else { "exited" },
        );
        on_close(code, interrupted).await;
    }

    pub(super) async fn run_json_lines<FLine, FErrLine, FIdle, FutIdle, FFinish, Fut>(
        &self,
        req: SpawnHarnessRequest,
        handle_line: FLine,
        mut handle_stderr_line: FErrLine,
        stdout_idle: Option<StdoutIdlePoll<FIdle>>,
        finish: FFinish,
    ) where
        FLine: FnMut(&str) + Send + 'static,
        FErrLine: FnMut(&str) + Send + 'static,
        FIdle: FnMut() -> FutIdle + Send + 'static,
        FutIdle: Future<Output = ()> + Send,
        FFinish: FnOnce(Option<i32>, bool, String, i64) -> Fut + Send + 'static,
        Fut: Future<Output = ()> + Send + 'static,
    {
        let start = now_ms();
        let line_splitter = Arc::new(Mutex::new(BoundedLineSplitter::new(
            MAX_HARNESS_STDOUT_LINE_BYTES,
        )));
        let stderr_buf = Arc::new(Mutex::new(String::new()));
        let handler = Arc::new(Mutex::new(handle_line));
        let label_for_log = req.label.clone();

        let ls_out = line_splitter.clone();
        let h_out = handler.clone();
        let on_stdout = move |chunk: String| {
            let mut complete_lines = Vec::new();
            {
                let mut ls = ls_out.lock_recovered();
                ls.push_chunk(&chunk, |line| complete_lines.push(line.to_string()));
            }
            let mut h = h_out.lock_recovered();
            for line in complete_lines {
                h(&line);
            }
        };

        let sb_err = stderr_buf.clone();
        let mut err_line_splitter = BoundedLineSplitter::new(MAX_HARNESS_STDERR_LINE_BYTES);
        let on_stderr = move |chunk: String| {
            push_capped_tail(
                &mut sb_err.lock_recovered(),
                &chunk,
                MAX_STDERR_SUMMARY_BYTES,
            );
            err_line_splitter.push_chunk(&chunk, |line| {
                handle_stderr_line(line.trim_end());
            });
        };

        let on_close = move |code: Option<i32>, interrupted: bool| {
            let mut tail_lines = Vec::new();
            let dropped = {
                let mut ls = lock_or_recover(&line_splitter);
                ls.finish(|line| tail_lines.push(line.to_string()));
                ls.dropped_lines()
            };
            if dropped > 0 {
                log_warn(&format!(
                    "Dropped {dropped} oversized stdout line(s) from {label_for_log} (limit {} MiB)",
                    MAX_HARNESS_STDOUT_LINE_BYTES / (1024 * 1024)
                ));
            }
            if !tail_lines.is_empty() {
                let mut h = lock_or_recover(&handler);
                for line in tail_lines {
                    h(&line);
                }
            }
            let stderr = std::mem::take(&mut *lock_or_recover(&stderr_buf));
            finish(code, interrupted, stderr, now_ms() - start)
        };

        self.run_spawned_process_with_idle(req, on_stdout, on_stderr, stdout_idle, on_close)
            .await;
    }

    /// Runs one turn of a coding-agent harness: builds its command, spawns it, and feeds each
    /// output line to the harness's parser.
    #[allow(clippy::too_many_lines)] // Turn sink callback wiring across harness preparation, streaming, and finalization.
    pub(super) fn run_harness_turn(&self, req: StartTurnRequest) {
        let StartTurnRequest {
            harness,
            tab,
            msg_id,
            prompt,
            cwd,
            permission_mode,
            filters,
        } = req;
        let tab_id = tab.id.clone();
        if let Some(model) = tab.model.as_deref().filter(|s| !s.is_empty()) {
            if let Err(err) = validate_model_name(model) {
                self.finish_turn_with_error(&tab_id, &msg_id, &err);
                return;
            }
        }
        if let Some(sid) = tab
            .session_ref
            .as_ref()
            .filter(|s| s.kind == harness.kind() && !s.value.is_empty())
            .map(|s| s.value.as_str())
        {
            if let Err(err) = validate_session_id(sid) {
                self.finish_turn_with_error(&tab_id, &msg_id, &err);
                return;
            }
        }
        let active_arc = Arc::new(Mutex::new(ActiveTurn::with_filters(
            msg_id.clone(),
            harness.kind().to_string(),
            Some(filters),
        )));
        self.turns.insert(tab_id.clone(), active_arc.clone());

        let runner = self.clone();
        tokio::spawn(async move {
            let bin_name = harness.binary();
            let raw_cwd = cwd;
            let tid_probe = tab_id.clone();
            let probed = tokio::task::spawn_blocking(move || {
                (
                    validate_working_dir(&raw_cwd),
                    resolve_binary(bin_name),
                    existing_attachments_dir(&tid_probe),
                )
            })
            .await;

            let (cwd_res, binary_opt, attachments_dir) = match probed {
                Ok(res) => res,
                Err(err) => {
                    runner.turns.remove_if_same(&tab_id, &active_arc);
                    runner.finish_turn_with_error(
                        &tab_id,
                        &msg_id,
                        &format!("Failed to prepare {}: {err}", harness.kind()),
                    );
                    return;
                }
            };

            if !runner.turns.is_same_active(&tab_id, &active_arc) {
                return;
            }
            if active_arc.lock_recovered().interrupted {
                runner
                    .finalize_turn(
                        &tab_id,
                        &msg_id,
                        TurnOutcome {
                            interrupted: true,
                            ..Default::default()
                        },
                    )
                    .await;
                return;
            }

            let cwd = match cwd_res {
                Ok(valid) => valid,
                Err(err) => {
                    if runner.turns.remove_if_same(&tab_id, &active_arc) {
                        runner.finish_turn_with_error(&tab_id, &msg_id, &err);
                    }
                    return;
                }
            };

            let Some(binary) = binary_opt else {
                if runner.turns.remove_if_same(&tab_id, &active_arc) {
                    runner.finish_turn_with_error(
                        &tab_id,
                        &msg_id,
                        &format!(
                            "'{}' binary not found in PATH on this VM.",
                            harness.binary()
                        ),
                    );
                }
                return;
            };

            let prior_session_usage = tab.session_usage.clone();
            let system_prompt_dirty = runner.turns.take_system_prompt_dirty(&tab_id);
            let fallback_model = harness.cached_models().fallback_model;
            let prepared = harness.prepare_turn(TurnRequest {
                system_prompt: effective_system_prompt(&tab),
                fallback_model,
                attachments_dir,
                tab,
                prompt,
                cwd: cwd.clone(),
                permission_mode,
                system_prompt_dirty,
                prior_session_usage,
            });
            runner.set_status_detail(&tab_id, prepared.status);

            let parser = Arc::new(Mutex::new(Some(prepared.parser)));
            let sink = Arc::new(TurnSink::new(
                runner.clone(),
                tab_id.clone(),
                msg_id.clone(),
            ));
            let parser_line = parser.clone();
            let sink_line = Arc::clone(&sink);
            let runner_out = runner.clone();
            let tid_out = tab_id.clone();
            let active_out = Arc::clone(&active_arc);
            let handle_line = move |line: &str| {
                if !runner_out.turns.is_same_active(&tid_out, &active_out) {
                    return;
                }
                if harness.is_signed_out(OutputStream::Stdout, line) {
                    runner_out.stop_for_sign_in(&tid_out);
                }
                if let Some(p) = parser_line.lock_recovered().as_mut() {
                    p.handle_line(line, &sink_line);
                }
            };
            let parser_idle = parser.clone();
            let sink_idle = Arc::clone(&sink);
            let runner_idle = runner.clone();
            let tid_idle = tab_id.clone();
            let active_idle = Arc::clone(&active_arc);
            let stdout_idle = Some(StdoutIdlePoll {
                interval: STDOUT_IDLE_POLL_INTERVAL,
                on_idle: move || {
                    let runner_idle = runner_idle.clone();
                    let tid_idle = tid_idle.clone();
                    let active_idle = Arc::clone(&active_idle);
                    let parser_idle = Arc::clone(&parser_idle);
                    let sink_idle = Arc::clone(&sink_idle);
                    async move {
                        poll_parser_idle_file(
                            &runner_idle,
                            &tid_idle,
                            &active_idle,
                            &parser_idle,
                            &sink_idle,
                        )
                        .await;
                    }
                },
            });
            let runner_err = runner.clone();
            let tid_err = tab_id.clone();
            let active_err = Arc::clone(&active_arc);
            let handle_stderr_line = move |line: &str| {
                if !runner_err.turns.is_same_active(&tid_err, &active_err) {
                    return;
                }
                if harness.is_signed_out(OutputStream::Stderr, line) {
                    runner_err.stop_for_sign_in(&tid_err);
                }
            };

            let runner_fin = runner.clone();
            let tid_fin = tab_id.clone();
            let msg_fin = msg_id.clone();
            let finish =
                move |code: Option<i32>, interrupted: bool, stderr: String, duration: i64| {
                    let parsed = lock_or_recover(&parser)
                        .take()
                        .map(TurnParser::finish)
                        .unwrap_or(HarnessTurnOutcome {
                            session_ref: None,
                            usage: None,
                            denied: Vec::new(),
                            throughput: None,
                            session_usage: None,
                        });
                    let outcome =
                        TurnOutcome::from_harness(interrupted, code, stderr, duration, parsed);
                    async move {
                        runner_fin.finalize_turn(&tid_fin, &msg_fin, outcome).await;
                    }
                };

            let mut argv = vec![binary];
            argv.extend(prepared.args);
            runner
                .run_json_lines(
                    SpawnHarnessRequest {
                        tab_id,
                        active_arc,
                        msg_id,
                        argv,
                        cwd,
                        label: harness.kind().to_string(),
                    },
                    handle_line,
                    handle_stderr_line,
                    stdout_idle,
                    finish,
                )
                .await;
        });
    }
}
