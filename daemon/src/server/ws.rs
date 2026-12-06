use axum::extract::{Path as AxumPath, Query, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use futures_util::SinkExt;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, Notify};
use yawc::close::CloseCode;
use yawc::frame::{Frame, OpCode};
use yawc::{CompressionLevel, DeflateOptions, HttpWebSocket, IncomingUpgrade, Options};

use crate::protocol::{
    PtyClientCommand, PtyServerControl, TabRecord, TabSyncMode, WsClientMessage, WsServerEvent,
};
use crate::pty::{encode_output_frame, PtyServerEvent, PTY_DEFAULT_COLS, PTY_DEFAULT_ROWS};
use crate::store::DEFAULT_MESSAGES_PAGE_LIMIT;
use crate::sys::config::home_dir;
use crate::sys::log::log_warn;
use crate::sys::util::{lock_or_recover, now_ms};

use super::auth::{error_status, unauthorized};
use super::{
    AppState, WsClientHandle, PING_INTERVAL, PTY_WS_MAX_MESSAGE_BYTES, PTY_WS_WRITE_TIMEOUT,
    WS_CLIENT_QUEUE_CAPACITY, WS_MAX_MESSAGE_BYTES,
};

/// Minimum single-frame payload size compressed on `/ws` with `permessage-deflate`.
const WS_COMPRESSION_THRESHOLD_BYTES: usize = 64;
/// Fast-balanced deflate level (3) for low-latency streaming deltas and large `tab_sync` frames.
const WS_DEFLATE_LEVEL: u32 = 3;

fn chat_ws_options() -> Options {
    let mut options = Options::default()
        .with_utf8()
        .with_max_payload_read(WS_MAX_MESSAGE_BYTES + 1)
        .with_max_read_buffer(WS_MAX_MESSAGE_BYTES + 1);
    options.compression = Some(DeflateOptions {
        level: CompressionLevel::new(WS_DEFLATE_LEVEL),
        server_max_window_bits: None,
        // Never advertise `client_max_window_bits` — OkHttp 4.12 rejects any non-null value.
        client_max_window_bits: None,
        // Keep server sliding window across frames so small `message_delta` streams shrink 3-5x.
        server_no_context_takeover: false,
        // Avoid retaining a per-client inbound inflate window on the daemon.
        client_no_context_takeover: true,
        compression_threshold: WS_COMPRESSION_THRESHOLD_BYTES,
        pool: None,
    });
    options
}

fn pty_ws_options() -> Options {
    Options::default()
        .with_utf8()
        .with_max_payload_read(PTY_WS_MAX_MESSAGE_BYTES + 1)
        .with_max_read_buffer(PTY_WS_MAX_MESSAGE_BYTES + 1)
        .without_compression()
}

pub(super) async fn ws_handler(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    ws: Result<IncomingUpgrade, StatusCode>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
    let Ok(ws) = ws else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade required");
    };
    let Ok((response, upgrade_fut)) = ws.upgrade(chat_ws_options()) else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade failed");
    };
    tokio::spawn(async move {
        if let Ok(socket) = upgrade_fut.await {
            handle_ws(st, socket).await;
        }
    });
    response.into_response()
}

async fn handle_ws(st: Arc<AppState>, mut socket: HttpWebSocket) {
    let (tx, mut rx) = mpsc::channel::<String>(WS_CLIENT_QUEUE_CAPACITY);
    let evicted = Arc::new(AtomicBool::new(false));
    let disconnect = Arc::new(Notify::new());

    let server_info = st.server_info().await;

    let client_id = {
        let _pub_guard = st.store.lock_publish();
        let listing = st.store.list_tabs();
        let rates = st.store.throughput_rates();
        let snapshot = WsServerEvent::Snapshot {
            server: server_info,
            tabs: listing.tabs,
            active_tab_id: listing.active_tab_id,
            closed_tabs: listing.closed_tabs,
            throughput: rates,
            stream_epoch: st.store.stream_epoch(),
            ts: now_ms(),
        };
        let Ok(snapshot_text) = serde_json::to_string(&snapshot) else {
            return;
        };
        if tx.try_send(snapshot_text).is_err() {
            return;
        }

        let client_id = st.app_state.add_socket(tx.clone());
        lock_or_recover(&st.ws_clients).insert(
            client_id,
            WsClientHandle {
                tx,
                subscribed_tab_id: None,
                evicted: evicted.clone(),
                disconnect: disconnect.clone(),
            },
        );
        client_id
    };

    let mut ping_interval = tokio::time::interval(PING_INTERVAL);
    ping_interval.tick().await; // skip immediate tick
    let mut ws_shutdown = st.ws_shutdown.clone();
    let mut flush_obligated_close = false;
    loop {
        if *ws_shutdown.borrow() || evicted.load(Ordering::Acquire) {
            break;
        }
        tokio::select! {
            changed = ws_shutdown.changed() => {
                if changed.is_err() || *ws_shutdown.borrow() {
                    break;
                }
            }
            _ = disconnect.notified() => {
                break;
            }
            maybe_out = rx.recv() => {
                match maybe_out {
                    Some(text) => {
                        if ws_send_with_timeout(&mut socket, Frame::text(text)).await.is_err() {
                            break;
                        }
                    }
                    None => break,
                }
            }
            _ = ping_interval.tick() => {
                if ws_send_with_timeout(&mut socket, Frame::ping(Vec::new())).await.is_err() {
                    break;
                }
            }
            maybe_msg = socket.next_frame() => {
                match maybe_msg {
                    Ok(frame) => match frame.opcode() {
                        OpCode::Text => {
                            if let Ok(text) = std::str::from_utf8(frame.payload()) {
                                if let Ok(msg) = serde_json::from_str::<WsClientMessage>(text) {
                                    if let Some(unhandled) = st.app_state.handle_parsed_message(client_id, msg) {
                                        handle_ws_client_message(&st, client_id, unhandled).await;
                                    }
                                }
                            }
                        }
                        OpCode::Close => {
                            flush_obligated_close = true;
                            break;
                        }
                        _ => {}
                    },
                    Err(_) => {
                        flush_obligated_close = true;
                        break;
                    }
                }
            }
        }
    }

    finish_ws_close(&mut socket, flush_obligated_close).await;
    lock_or_recover(&st.ws_clients).remove(&client_id);
    st.app_state.remove_socket(client_id);
}

async fn handle_ws_client_message(st: &Arc<AppState>, client_id: u64, msg: WsClientMessage) {
    match msg {
        WsClientMessage::SendStdin { tab_id, data, eof } => {
            let tab_id = tab_id.trim();
            if tab_id.is_empty() {
                return;
            }
            let data = data.as_deref();
            let has_data = data.map(|s| !s.is_empty()).unwrap_or(false);
            if !has_data && !eof {
                return;
            }
            if st.store.get_tab(tab_id).is_some() {
                let _ = st.runner.send_stdin(tab_id, data, eof).await;
            }
        }
        WsClientMessage::TabSubscribe {
            tab_id,
            sync_id,
            stream_epoch,
            after_seq,
            limit,
        } => {
            handle_tab_subscribe(
                st,
                client_id,
                &tab_id,
                sync_id,
                stream_epoch,
                after_seq,
                limit,
            )
            .await;
        }
        WsClientMessage::TabUnsubscribe { tab_id } => {
            let target = tab_id.as_deref().map(str::trim).filter(|s| !s.is_empty());
            let mut clients = lock_or_recover(&st.ws_clients);
            if let Some(client) = clients.get_mut(&client_id) {
                if target.is_none() || client.subscribed_tab_id.as_deref() == target {
                    client.subscribed_tab_id = None;
                }
            }
        }
        WsClientMessage::AppHello { .. } | WsClientMessage::AppStateResponse { .. } => {}
    }
}

async fn handle_tab_subscribe(
    st: &Arc<AppState>,
    client_id: u64,
    raw_tab_id: &str,
    sync_id: u64,
    stream_epoch: Option<String>,
    after_seq: Option<u64>,
    limit: Option<usize>,
) {
    let tab_id = raw_tab_id.trim();
    if tab_id.is_empty() {
        return;
    }
    let page_limit = Some(limit.unwrap_or(DEFAULT_MESSAGES_PAGE_LIMIT));
    for attempt in 0..2 {
        if st.artifacts_cache.get(tab_id).is_none() {
            if st.store.get_tab(tab_id).is_none() {
                let mut clients = lock_or_recover(&st.ws_clients);
                if let Some(client) = clients.get_mut(&client_id) {
                    client.subscribed_tab_id = None;
                }
                return;
            }
            let _ = st.list_tab_artifacts(tab_id).await;
        }

        let evicted_client = {
            let _pub_guard = st.store.lock_publish();
            let artifacts = match st.artifacts_cache.get(tab_id) {
                Some(arts) => arts,
                None if attempt == 0 => continue,
                None => Vec::new(),
            };
            let current_epoch = st.store.stream_epoch();
            let effective_after_seq = match (stream_epoch.as_deref(), after_seq) {
                (Some(ep), Some(seq)) if ep == current_epoch => Some(seq),
                _ => None,
            };
            let Some(snap) =
                st.store
                    .get_tab_messages_page(tab_id, effective_after_seq, None, page_limit)
            else {
                let mut clients = lock_or_recover(&st.ws_clients);
                if let Some(client) = clients.get_mut(&client_id) {
                    client.subscribed_tab_id = None;
                }
                return;
            };
            let is_up_to_date = snap.page.incremental
                && snap.page.messages.is_empty()
                && effective_after_seq == Some(snap.seq);
            let mode = if !snap.page.incremental {
                TabSyncMode::Reset
            } else if is_up_to_date {
                TabSyncMode::UpToDate
            } else {
                TabSyncMode::Delta
            };
            let sync_event = WsServerEvent::TabSync {
                tab_id: tab_id.to_string(),
                mode,
                sync_id,
                tab: snap.tab,
                messages: if is_up_to_date {
                    Vec::new()
                } else {
                    snap.page
                        .messages
                        .iter()
                        .map(|m| m.to_wire_summary())
                        .collect()
                },
                artifacts: if is_up_to_date { Vec::new() } else { artifacts },
                has_more: snap.page.has_more,
                total_count: snap.page.total_count,
                seq: snap.seq,
                stream_epoch: snap.stream_epoch,
                prev_message_id: snap.page.prev_message_id,
            };
            let Ok(sync_text) = serde_json::to_string(&sync_event) else {
                return;
            };
            let mut clients = lock_or_recover(&st.ws_clients);
            let Some(client) = clients.get_mut(&client_id) else {
                return;
            };
            client.subscribed_tab_id = Some(tab_id.to_string());
            match client.tx.try_send(sync_text) {
                Ok(()) => false,
                Err(mpsc::error::TrySendError::Full(_)) => {
                    log_warn(&format!(
                        "Disconnecting lagging /ws client c{client_id} during tab_sync (outbound queue full at {WS_CLIENT_QUEUE_CAPACITY})"
                    ));
                    client.evicted.store(true, Ordering::Release);
                    client.disconnect.notify_one();
                    clients.remove(&client_id);
                    true
                }
                Err(mpsc::error::TrySendError::Closed(_)) => {
                    client.evicted.store(true, Ordering::Release);
                    client.disconnect.notify_one();
                    clients.remove(&client_id);
                    true
                }
            }
        };
        if evicted_client {
            st.app_state.remove_socket(client_id);
        }
        return;
    }
}

pub(super) async fn pty_ws_handler(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    AxumPath(tab_id): AxumPath<String>,
    Query(params): Query<HashMap<String, String>>,
    ws: Result<IncomingUpgrade, StatusCode>,
) -> Response {
    if !st.authorized(&headers) {
        return unauthorized();
    }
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
    let after_seq = params
        .get("afterSeq")
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);
    let client_session_id = params
        .get("sessionId")
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty());
    let cols = params
        .get("cols")
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(PTY_DEFAULT_COLS);
    let rows = params
        .get("rows")
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(PTY_DEFAULT_ROWS);
    let restart_on_connect = matches!(
        params.get("restart").map(String::as_str),
        Some("1" | "true")
    );

    let Ok((response, upgrade_fut)) = ws.upgrade(pty_ws_options()) else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade failed");
    };
    tokio::spawn(async move {
        if let Ok(socket) = upgrade_fut.await {
            handle_pty_ws(
                st,
                socket,
                tab_id,
                cwd,
                client_session_id,
                after_seq,
                cols,
                rows,
                restart_on_connect,
            )
            .await;
        }
    });
    response.into_response()
}

async fn ws_send_with_timeout(socket: &mut HttpWebSocket, frame: Frame) -> Result<(), ()> {
    tokio::time::timeout(PTY_WS_WRITE_TIMEOUT, socket.send(frame))
        .await
        .map_err(|_| ())?
        .map_err(|_| ())
}

async fn finish_ws_close(socket: &mut HttpWebSocket, flush_obligated_close: bool) {
    if flush_obligated_close {
        // One extra poll flushes any Close frame yawc queued on error (e.g. 1009 Size) or echo.
        let _ = tokio::time::timeout(Duration::from_secs(2), socket.next_frame()).await;
    } else {
        let _ = tokio::time::timeout(
            Duration::from_secs(2),
            socket.send(Frame::close(CloseCode::Normal, [])),
        )
        .await;
    }
}

async fn send_pty_control(socket: &mut HttpWebSocket, frame: &PtyServerControl) -> Result<(), ()> {
    let text = serde_json::to_string(frame).map_err(|_| ())?;
    ws_send_with_timeout(socket, Frame::text(text)).await
}

#[allow(clippy::too_many_arguments)]
async fn handle_pty_ws(
    st: Arc<AppState>,
    mut socket: HttpWebSocket,
    tab_id: String,
    cwd: String,
    client_session_id: Option<String>,
    after_seq: u64,
    cols: u16,
    rows: u16,
    restart_on_connect: bool,
) {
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

    let mut ping_interval = tokio::time::interval(PING_INTERVAL);
    ping_interval.tick().await;
    let mut ws_shutdown = st.ws_shutdown.clone();
    let mut flush_obligated_close = false;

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
                            break;
                        }
                    }
                    None => break,
                }
            }
            _ = ping_interval.tick() => {
                if ws_send_with_timeout(&mut socket, Frame::ping(Vec::new())).await.is_err() {
                    break;
                }
            }
            maybe_in = socket.next_frame() => {
                match maybe_in {
                    Ok(frame) => match frame.opcode() {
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
                    },
                    Err(_) => {
                        flush_obligated_close = true;
                        break;
                    }
                }
            }
        }
    }

    finish_ws_close(&mut socket, flush_obligated_close).await;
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
