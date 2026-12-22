//! `/api/tabs/{id}/pty` WebSocket: attaches a client to a terminal session, replays missed output
//! and batches new output. The PTY itself is `crate::pty`; chat events are in `ws.rs`.

use axum::extract::{Extension, Path as AxumPath, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use yawc::frame::{Frame, OpCode};
use yawc::{HttpWebSocket, IncomingUpgrade, Options};

use crate::protocol::{PtyClientCommand, PtyServerControl, TabRecord};
use crate::pty::{encode_output_frame, PtyServerEvent, PTY_DEFAULT_COLS, PTY_DEFAULT_ROWS};
use crate::sys::config::home_dir;
use crate::sys::log::{log_debug_fields, log_info_fields, LogValue};

use super::auth::error_status;
use super::ws::{deflate_options, finish_ws_close, ws_send_with_timeout};
use super::{ws_ping_interval, AppState, RequestId, PTY_WS_MAX_MESSAGE_BYTES};

/// 4 KiB server deflate sliding window (8x less RAM per PTY socket; accepted by OkHttp 4.12.1).
const PTY_DEFLATE_SERVER_MAX_WINDOW_BITS: u8 = 12;
/// Maximum trailing coalescing delay once a PTY output burst is detected.
const PTY_BATCH_WINDOW: Duration = Duration::from_millis(8);
/// Maximum coalesced PTY payload bytes emitted in a single WebSocket binary frame.
const PTY_BATCH_MAX_BYTES: usize = 64 * 1024;
/// Consecutive chunks arriving within this interval indicate a burst rather than keystroke echo.
const PTY_BURST_DETECT_GAP: Duration = Duration::from_millis(2);
/// A single chunk at least this large enters burst coalescing directly.
const PTY_BURST_CHUNK_BYTES: usize = 4 * 1024;

struct PendingPtyBatch {
    start_seq: u64,
    data: Vec<u8>,
    deadline: tokio::time::Instant,
}

impl PendingPtyBatch {
    fn end_seq(&self) -> u64 {
        self.start_seq.saturating_add(self.data.len() as u64)
    }
}

#[derive(Default)]
struct PtyBatcher {
    pending: Option<PendingPtyBatch>,
    last_sent_at: Option<tokio::time::Instant>,
    entered_while_batching: bool,
    rapid_followup: bool,
}

impl PtyBatcher {
    fn begin_wakeup(&mut self, now: tokio::time::Instant) {
        self.entered_while_batching = self.pending.is_some();
        self.rapid_followup = self
            .last_sent_at
            .is_some_and(|prev| now.saturating_duration_since(prev) <= PTY_BURST_DETECT_GAP);
    }

    fn push_output(
        &mut self,
        start_seq: u64,
        data: Vec<u8>,
        now: tokio::time::Instant,
    ) -> Option<(u64, Vec<u8>)> {
        let flush_prev = self
            .pending
            .as_ref()
            .is_some_and(|b| b.end_seq() != start_seq)
            .then(|| self.take_pending())
            .flatten();
        match self.pending.as_mut() {
            Some(batch) => batch.data.extend_from_slice(&data),
            None => {
                self.pending = Some(PendingPtyBatch {
                    start_seq,
                    data,
                    deadline: now + PTY_BATCH_WINDOW,
                });
            }
        }
        flush_prev
    }

    fn take_if_full(&mut self) -> Option<(u64, Vec<u8>)> {
        if self
            .pending
            .as_ref()
            .is_some_and(|b| b.data.len() >= PTY_BATCH_MAX_BYTES)
        {
            return self.take_pending();
        }
        None
    }

    fn take_if_immediate_after_drain(&mut self, force_flush: bool) -> Option<(u64, Vec<u8>)> {
        let is_burst = self.entered_while_batching
            || self.rapid_followup
            || self
                .pending
                .as_ref()
                .is_some_and(|b| b.data.len() >= PTY_BURST_CHUNK_BYTES);
        if force_flush || !is_burst {
            return self.take_pending();
        }
        None
    }

    fn deadline(&self) -> Option<tokio::time::Instant> {
        self.pending.as_ref().map(|b| b.deadline)
    }

    fn take_pending(&mut self) -> Option<(u64, Vec<u8>)> {
        self.pending.take().map(|b| (b.start_seq, b.data))
    }

    fn mark_sent(&mut self, now: tokio::time::Instant) {
        self.last_sent_at = Some(now);
    }

    fn reset(&mut self) {
        self.pending = None;
        self.last_sent_at = None;
        self.entered_while_batching = false;
        self.rapid_followup = false;
    }
}

async fn send_pty_output(
    socket: &mut HttpWebSocket,
    batcher: &mut PtyBatcher,
    batch: (u64, Vec<u8>),
) -> Result<(), ()> {
    let frame = encode_output_frame(batch.0, &batch.1);
    ws_send_with_timeout(socket, Frame::binary(frame)).await?;
    batcher.mark_sent(tokio::time::Instant::now());
    Ok(())
}

struct PtyConnectParams {
    tab_id: String,
    cwd: String,
    client_session_id: Option<String>,
    after_seq: u64,
    cols: u16,
    rows: u16,
    restart_on_connect: bool,
}

fn pty_ws_options() -> Options {
    let mut options = Options::default()
        .with_utf8()
        .with_max_payload_read(PTY_WS_MAX_MESSAGE_BYTES + 1)
        .with_max_read_buffer(PTY_WS_MAX_MESSAGE_BYTES + 1);
    options.compression = Some(deflate_options(Some(PTY_DEFLATE_SERVER_MAX_WINDOW_BITS)));
    options
}

pub(super) async fn pty_ws_handler(
    State(st): State<Arc<AppState>>,
    req_id: Option<Extension<RequestId>>,
    AxumPath(tab_id): AxumPath<String>,
    Query(params): Query<HashMap<String, String>>,
    ws: Result<IncomingUpgrade, StatusCode>,
) -> Response {
    let Some(tab) = st.store.get_tab(&tab_id) else {
        return error_status(StatusCode::NOT_FOUND, "Tab not found");
    };
    if !tab.is_pty_shell() {
        return error_status(
            StatusCode::BAD_REQUEST,
            "Tab is not an interactive PTY shell tab",
        );
    }
    let Ok(ws) = ws else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade required");
    };
    let cwd = if tab.cwd.trim().is_empty() {
        home_dir().to_string_lossy().to_string()
    } else {
        tab.cwd
    };
    let connect = PtyConnectParams {
        tab_id,
        cwd,
        client_session_id: params
            .get("sessionId")
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty()),
        after_seq: params
            .get("afterSeq")
            .and_then(|s| s.parse::<u64>().ok())
            .unwrap_or(0),
        cols: params
            .get("cols")
            .and_then(|s| s.parse::<u16>().ok())
            .unwrap_or(PTY_DEFAULT_COLS),
        rows: params
            .get("rows")
            .and_then(|s| s.parse::<u16>().ok())
            .unwrap_or(PTY_DEFAULT_ROWS),
        restart_on_connect: matches!(
            params.get("restart").map(String::as_str),
            Some("1" | "true")
        ),
    };

    let Ok((response, upgrade_fut)) = ws.upgrade(pty_ws_options()) else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade failed");
    };
    let correlation_id = req_id.map(|Extension(r)| r.0).unwrap_or_default();
    tokio::spawn(async move {
        if let Ok(socket) = upgrade_fut.await {
            log_info_fields(
                "pty ws connected",
                &[
                    ("req_id", LogValue::from(correlation_id.as_str())),
                    ("tab_id", LogValue::from(connect.tab_id.as_str())),
                ],
            );
            let tid = connect.tab_id.clone();
            handle_pty_ws(st, socket, connect).await;
            log_debug_fields(
                "pty ws disconnected",
                &[
                    ("req_id", LogValue::from(correlation_id.as_str())),
                    ("tab_id", LogValue::from(tid.as_str())),
                ],
            );
        }
    });
    response.into_response()
}

async fn send_pty_control(socket: &mut HttpWebSocket, frame: &PtyServerControl) -> Result<(), ()> {
    let text = serde_json::to_string(frame).map_err(|_| ())?;
    ws_send_with_timeout(socket, Frame::text(text)).await
}

/// Drains `first_ev` plus any immediately ready events from `snap.rx`, flushing non-contiguous
/// batches, `PTY_BATCH_MAX_BYTES`-full batches, `Exit`, EOF, and non-burst echoes immediately.
/// Returns `Err(())` when the socket write fails or `Ok(true)` when the channel disconnected.
async fn drain_pty_events(
    socket: &mut HttpWebSocket,
    rx: &mut tokio::sync::mpsc::Receiver<PtyServerEvent>,
    batcher: &mut PtyBatcher,
    first_ev: PtyServerEvent,
) -> Result<bool, ()> {
    let now = tokio::time::Instant::now();
    batcher.begin_wakeup(now);
    let mut next = Some(first_ev);
    let mut deferred_exit: Option<(Option<i32>, Option<i32>)> = None;
    let mut disconnected = false;

    while let Some(ev) = next {
        match ev {
            PtyServerEvent::Output { start_seq, data } => {
                if let Some(prev) = batcher.push_output(start_seq, data, now) {
                    send_pty_output(socket, batcher, prev).await?;
                }
                if let Some(full) = batcher.take_if_full() {
                    send_pty_output(socket, batcher, full).await?;
                }
            }
            PtyServerEvent::Exit { exit_code, signal } => {
                deferred_exit = Some((exit_code, signal));
                break;
            }
        }
        match rx.try_recv() {
            Ok(ev) => next = Some(ev),
            Err(tokio::sync::mpsc::error::TryRecvError::Empty) => break,
            Err(tokio::sync::mpsc::error::TryRecvError::Disconnected) => {
                disconnected = true;
                break;
            }
        }
    }

    if let Some(ready) =
        batcher.take_if_immediate_after_drain(deferred_exit.is_some() || disconnected)
    {
        send_pty_output(socket, batcher, ready).await?;
    }
    if let Some((exit_code, signal)) = deferred_exit {
        send_pty_control(socket, &PtyServerControl::Exit { exit_code, signal }).await?;
    }
    Ok(disconnected)
}

#[allow(clippy::too_many_lines)] // Bidirectional PTY WebSocket replay, resize, and binary I/O loop.
async fn handle_pty_ws(st: Arc<AppState>, mut socket: HttpWebSocket, connect: PtyConnectParams) {
    let PtyConnectParams {
        tab_id,
        cwd,
        client_session_id,
        after_seq,
        cols,
        rows,
        restart_on_connect,
    } = connect;

    let Some(current_tab) = st.store.get_tab(&tab_id).filter(TabRecord::is_pty_shell) else {
        let _ = send_pty_control(
            &mut socket,
            &PtyServerControl::Error {
                error: "Tab not found".to_string(),
            },
        )
        .await;
        finish_ws_close(&mut socket, false).await;
        return;
    };
    let effective_cwd = if current_tab.cwd.trim().is_empty() {
        cwd
    } else {
        current_tab.cwd
    };

    let spawn_result = if restart_on_connect {
        st.pty.restart(&tab_id, &effective_cwd, cols, rows).await
    } else {
        st.pty
            .get_or_spawn(&tab_id, &effective_cwd, cols, rows)
            .await
    };
    let mut session = match spawn_result {
        Ok(s) => s,
        Err(err) => {
            let _ = send_pty_control(&mut socket, &PtyServerControl::Error { error: err }).await;
            finish_ws_close(&mut socket, false).await;
            return;
        }
    };

    // Guard against a concurrent DELETE /api/tabs/:id racing with spawn/insert.
    if st
        .store
        .get_tab(&tab_id)
        .filter(TabRecord::is_pty_shell)
        .is_none()
    {
        st.pty.kill_and_remove(&tab_id).await;
        finish_ws_close(&mut socket, false).await;
        return;
    }

    let mut snap = if restart_on_connect {
        session.attach(None, 0)
    } else {
        session.attach(client_session_id.as_deref(), after_seq)
    };
    if send_pty_attach_replay(&mut socket, &mut snap)
        .await
        .is_err()
    {
        session.detach(snap.subscriber_id);
        return;
    }

    let mut ping_interval = tokio::time::interval(ws_ping_interval());
    ping_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ping_interval.tick().await;
    let mut ws_shutdown = st.ws_shutdown.clone();
    let mut flush_obligated_close = false;
    let mut awaiting_pong = false;
    let mut peer_unresponsive = false;
    let mut batcher = PtyBatcher::default();

    loop {
        if *ws_shutdown.borrow() {
            break;
        }
        let batch_deadline = batcher.deadline();
        tokio::select! {
            changed = ws_shutdown.changed() => {
                if changed.is_err() || *ws_shutdown.borrow() {
                    break;
                }
            }
            _ = async {
                match batch_deadline {
                    Some(dl) => tokio::time::sleep_until(dl).await,
                    None => std::future::pending::<()>().await,
                }
            } => {
                if let Some(pending) = batcher.take_pending() {
                    if send_pty_output(&mut socket, &mut batcher, pending).await.is_err() {
                        peer_unresponsive = true;
                        break;
                    }
                }
            }
            maybe_ev = snap.rx.recv() => {
                match maybe_ev {
                    Some(first_ev) => {
                        match drain_pty_events(&mut socket, &mut snap.rx, &mut batcher, first_ev).await {
                            Ok(true) => break,
                            Ok(false) => {}
                            Err(()) => {
                                peer_unresponsive = true;
                                break;
                            }
                        }
                    }
                    None => {
                        if let Some(pending) = batcher.take_pending() {
                            let _ = send_pty_output(&mut socket, &mut batcher, pending).await;
                        }
                        break;
                    }
                }
            }
            _ = ping_interval.tick() => {
                if awaiting_pong {
                    peer_unresponsive = true;
                    break;
                }
                awaiting_pong = true;
                if ws_send_with_timeout(&mut socket, Frame::ping(Vec::new())).await.is_err() {
                    peer_unresponsive = true;
                    break;
                }
            }
            maybe_in = socket.next_frame() => {
                match maybe_in {
                    Ok(frame) => {
                        awaiting_pong = false;
                        match frame.opcode() {
                            OpCode::Binary => {
                                // Raw PTY input is never logged or persisted.
                                let _ = session.write_input(frame.payload().to_vec());
                            }
                            OpCode::Text => {
                                let Ok(text) = std::str::from_utf8(frame.payload()) else {
                                    continue;
                                };
                                let Ok(cmd) = serde_json::from_str::<PtyClientCommand>(text) else {
                                    continue;
                                };
                                match cmd {
                                    PtyClientCommand::Resize { cols: c, rows: r } => {
                                        let _ = session.resize(c, r);
                                    }
                                    PtyClientCommand::Restart { cols, rows } => {
                                        // Discard any buffered output from the old session.
                                        batcher.reset();
                                        let (cur_cols, cur_rows) = session.dimensions();
                                        let new_cols = cols.unwrap_or(cur_cols);
                                        let new_rows = rows.unwrap_or(cur_rows);
                                        session.detach(snap.subscriber_id);
                                        let Some(tab) = st.store.get_tab(&tab_id).filter(TabRecord::is_pty_shell) else {
                                            let _ = send_pty_control(
                                                &mut socket,
                                                &PtyServerControl::Error {
                                                    error: "Tab not found".to_string(),
                                                },
                                            )
                                            .await;
                                            break;
                                        };
                                        let restart_cwd = if tab.cwd.trim().is_empty() {
                                            home_dir().to_string_lossy().to_string()
                                        } else {
                                            tab.cwd
                                        };
                                        match st
                                            .pty
                                            .restart(&tab_id, &restart_cwd, new_cols, new_rows)
                                            .await
                                        {
                                            Ok(new_sess) => {
                                                if st.store.get_tab(&tab_id).filter(TabRecord::is_pty_shell).is_none() {
                                                    st.pty.kill_and_remove(&tab_id).await;
                                                    break;
                                                }
                                                session = new_sess;
                                                snap = session.attach(None, 0);
                                                if send_pty_attach_replay(&mut socket, &mut snap).await.is_err()
                                                {
                                                    peer_unresponsive = true;
                                                    break;
                                                }
                                            }
                                            Err(err) => {
                                                let _ = send_pty_control(
                                                    &mut socket,
                                                    &PtyServerControl::Error { error: err },
                                                )
                                                .await;
                                                break;
                                            }
                                        }
                                    }
                                }
                            }
                            OpCode::Close => {
                                flush_obligated_close = true;
                                break;
                            }
                            _ => {}
                        }
                    }
                    Err(_) => {
                        flush_obligated_close = true;
                        break;
                    }
                }
            }
        }
    }

    if !peer_unresponsive {
        finish_ws_close(&mut socket, flush_obligated_close).await;
    }
    session.detach(snap.subscriber_id);
}

async fn send_pty_attach_replay(
    socket: &mut HttpWebSocket,
    snap: &mut crate::pty::PtyAttachSnapshot,
) -> Result<(), ()> {
    send_pty_control(
        socket,
        &PtyServerControl::Ready {
            session_id: snap.session_id.clone(),
            cols: snap.cols,
            rows: snap.rows,
            base_seq: snap.base_seq,
            next_seq: snap.next_seq,
            replay_from: snap.replay_from,
            truncated: snap.truncated,
            running: snap.running,
            exit_code: snap.exit_code,
            signal: snap.exit_signal,
        },
    )
    .await?;
    for (chunk_seq, chunk) in std::mem::take(&mut snap.replay_chunks) {
        let frame = encode_output_frame(chunk_seq, &chunk);
        ws_send_with_timeout(socket, Frame::binary(frame)).await?;
    }
    send_pty_control(socket, &PtyServerControl::ReplayEnd { seq: snap.next_seq }).await?;
    if !snap.running {
        send_pty_control(
            socket,
            &PtyServerControl::Exit {
                exit_code: snap.exit_code,
                signal: snap.exit_signal,
            },
        )
        .await?;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pty_ws_options_configures_bounded_window_deflate() {
        let opts = pty_ws_options();
        let comp = opts.compression.expect("deflate must be enabled on PTY WS");
        assert_eq!(comp.server_max_window_bits, Some(12));
        assert_eq!(comp.client_max_window_bits, None);
        assert!(!comp.server_no_context_takeover);
        assert!(comp.client_no_context_takeover);
        assert_eq!(comp.compression_threshold, 64);
    }

    #[test]
    fn batcher_flushes_interactive_chunks_immediately_and_coalesces_bursts() {
        let t0 = tokio::time::Instant::now();
        let mut b = PtyBatcher::default();

        // Isolated keystroke echo flushes with 0ms delay.
        b.begin_wakeup(t0);
        assert!(b.push_output(0, b"a".to_vec(), t0).is_none());
        let first = b.take_if_immediate_after_drain(false).expect("0ms flush");
        assert_eq!(first, (0, b"a".to_vec()));
        b.mark_sent(t0);
        assert!(b.deadline().is_none());

        // Another echo 10ms later (> 2ms gap) also flushes immediately.
        let t10 = t0 + Duration::from_millis(10);
        b.begin_wakeup(t10);
        assert!(b.push_output(1, b"b".to_vec(), t10).is_none());
        let second = b.take_if_immediate_after_drain(false).expect("0ms flush");
        assert_eq!(second, (1, b"b".to_vec()));
        b.mark_sent(t10);

        // Rapid follow-up within 2ms enters the 8ms burst coalescing window.
        let t11 = t10 + Duration::from_millis(1);
        b.begin_wakeup(t11);
        assert!(b.push_output(2, b"cd".to_vec(), t11).is_none());
        assert!(b.take_if_immediate_after_drain(false).is_none());
        let dl = b.deadline().expect("burst deadline set");
        assert_eq!(dl, t11 + PTY_BATCH_WINDOW);

        // Contiguous chunk inside the window appends without extending the deadline.
        let t15 = t11 + Duration::from_millis(4);
        b.begin_wakeup(t15);
        assert!(b.push_output(4, b"ef".to_vec(), t15).is_none());
        assert!(b.take_if_immediate_after_drain(false).is_none());
        assert_eq!(b.deadline(), Some(dl));

        // Non-contiguous start_seq flushes previous batch immediately.
        let flushed = b.push_output(20, b"gap".to_vec(), t15).expect("flush gap");
        assert_eq!(flushed, (2, b"cdef".to_vec()));
        b.mark_sent(t15);

        // Restart discards pending batch and resets burst state so next echo is 0ms.
        b.reset();
        assert!(b.deadline().is_none());
        let t16 = t15 + Duration::from_millis(1);
        b.begin_wakeup(t16);
        assert!(b.push_output(0, b"$ ".to_vec(), t16).is_none());
        assert_eq!(
            b.take_if_immediate_after_drain(false),
            Some((0, b"$ ".to_vec()))
        );

        // Large single chunk (>= 4 KiB) enters burst coalescing immediately; force_flush drains.
        let t50 = t16 + Duration::from_millis(34);
        b.begin_wakeup(t50);
        let big = vec![b'x'; PTY_BURST_CHUNK_BYTES];
        assert!(b.push_output(2, big.clone(), t50).is_none());
        assert!(b.take_if_immediate_after_drain(false).is_none());
        assert_eq!(b.take_if_immediate_after_drain(true), Some((2, big)));
    }
}
