use axum::extract::{Extension, Path as AxumPath, Query, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use std::collections::HashMap;
use std::sync::Arc;
use yawc::frame::{Frame, OpCode};
use yawc::{HttpWebSocket, IncomingUpgrade, Options};

use crate::protocol::{PtyClientCommand, PtyServerControl, TabRecord};
use crate::pty::{encode_output_frame, PtyServerEvent, PTY_DEFAULT_COLS, PTY_DEFAULT_ROWS};
use crate::sys::config::home_dir;
use crate::sys::log::{log_debug_fields, log_info_fields, LogValue};

use super::auth::error_status;
use super::ws::{finish_ws_close, ws_send_with_timeout};
use super::{ws_ping_interval, AppState, RequestId, PTY_WS_MAX_MESSAGE_BYTES};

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
    Options::default()
        .with_utf8()
        .with_max_payload_read(PTY_WS_MAX_MESSAGE_BYTES + 1)
        .with_max_read_buffer(PTY_WS_MAX_MESSAGE_BYTES + 1)
        .without_compression()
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

    loop {
        if *ws_shutdown.borrow() {
            break;
        }
        tokio::select! {
            changed = ws_shutdown.changed() => {
                if changed.is_err() || *ws_shutdown.borrow() {
                    break;
                }
            }
            maybe_ev = snap.rx.recv() => {
                match maybe_ev {
                    Some(PtyServerEvent::Output { start_seq, data }) => {
                        let frame = encode_output_frame(start_seq, &data);
                        if ws_send_with_timeout(&mut socket, Frame::binary(frame)).await.is_err() {
                            peer_unresponsive = true;
                            break;
                        }
                    }
                    Some(PtyServerEvent::Exit { exit_code, signal }) => {
                        if send_pty_control(
                            &mut socket,
                            &PtyServerControl::Exit { exit_code, signal },
                        )
                        .await
                        .is_err()
                        {
                            peer_unresponsive = true;
                            break;
                        }
                    }
                    None => break,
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
