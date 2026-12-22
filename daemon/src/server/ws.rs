//! `/ws` WebSocket: the app's main event stream, with tab and host-health subscriptions. Replies
//! to phone commands are passed on to `crate::phone_bridge`; terminals use `pty_ws.rs`.

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use futures_util::SinkExt;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::{mpsc, Notify};
use yawc::close::CloseCode;
use yawc::frame::{Frame, OpCode};
use yawc::{CompressionLevel, DeflateOptions, HttpWebSocket, IncomingUpgrade, Options};

use crate::protocol::{TabSyncMode, WsClientMessage, WsServerEvent};
use crate::store::DEFAULT_MESSAGES_PAGE_LIMIT;
use crate::sys::log::{log_debug_fields, log_info_fields, log_warn, LogValue};
use crate::sys::util::{lock_or_recover, now_ms};

use super::auth::error_status;
use super::{
    ws_ping_interval, AppState, RequestId, WsClientHandle, PTY_WS_WRITE_TIMEOUT,
    WS_CLIENT_QUEUE_CAPACITY, WS_MAX_MESSAGE_BYTES,
};

/// Minimum single-frame payload size compressed on WebSockets with `permessage-deflate`.
const WS_COMPRESSION_THRESHOLD_BYTES: usize = 64;
/// Fast-balanced deflate level (3) for low-latency streaming deltas, `tab_sync`, and PTY streams.
const WS_DEFLATE_LEVEL: u32 = 3;
/// Maximum number of immediately ready outbound `/ws` messages batched into one socket flush.
const WS_SEND_BATCH_MAX: usize = 16;

pub(super) fn deflate_options(server_max_window_bits: Option<u8>) -> DeflateOptions {
    DeflateOptions {
        level: CompressionLevel::new(WS_DEFLATE_LEVEL),
        server_max_window_bits,
        // Never advertise `client_max_window_bits` — OkHttp 4.12 rejects any non-null value.
        client_max_window_bits: None,
        // Keep server sliding window across frames so small `message_delta` / PTY streams shrink.
        server_no_context_takeover: false,
        // Avoid retaining a per-client inbound inflate window on the daemon.
        client_no_context_takeover: true,
        compression_threshold: WS_COMPRESSION_THRESHOLD_BYTES,
        pool: None,
    }
}

fn chat_ws_options() -> Options {
    let mut options = Options::default()
        .with_utf8()
        .with_max_payload_read(WS_MAX_MESSAGE_BYTES + 1)
        .with_max_read_buffer(WS_MAX_MESSAGE_BYTES + 1);
    options.compression = Some(deflate_options(None));
    options
}

pub(super) async fn ws_handler(
    State(st): State<Arc<AppState>>,
    req_id: Option<Extension<RequestId>>,
    ws: Result<IncomingUpgrade, StatusCode>,
) -> Response {
    let Ok(ws) = ws else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade required");
    };
    let Ok((response, upgrade_fut)) = ws.upgrade(chat_ws_options()) else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade failed");
    };
    let correlation_id = req_id.map(|Extension(r)| r.0).unwrap_or_default();
    tokio::spawn(async move {
        if let Ok(socket) = upgrade_fut.await {
            handle_ws(st, socket, correlation_id).await;
        }
    });
    response.into_response()
}

pub(super) async fn ws_send_with_timeout(
    socket: &mut HttpWebSocket,
    frame: Frame,
) -> Result<(), ()> {
    tokio::time::timeout(PTY_WS_WRITE_TIMEOUT, socket.send(frame))
        .await
        .map_err(|_| ())?
        .map_err(|_| ())
}

async fn ws_send_batch_with_timeout(
    socket: &mut HttpWebSocket,
    first_text: String,
    rx: &mut mpsc::Receiver<String>,
) -> Result<(), ()> {
    tokio::time::timeout(PTY_WS_WRITE_TIMEOUT, async {
        socket.feed(Frame::text(first_text)).await.map_err(|_| ())?;
        let mut count = 1usize;
        while count < WS_SEND_BATCH_MAX {
            match rx.try_recv() {
                Ok(next_text) => {
                    socket.feed(Frame::text(next_text)).await.map_err(|_| ())?;
                    count += 1;
                }
                Err(_) => break,
            }
        }
        socket.flush().await.map_err(|_| ())
    })
    .await
    .map_err(|_| ())?
}

pub(super) async fn finish_ws_close(socket: &mut HttpWebSocket, flush_obligated_close: bool) {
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

async fn register_ws_client(
    st: &Arc<AppState>,
    tx: mpsc::Sender<String>,
    evicted: &Arc<AtomicBool>,
    disconnect: &Arc<Notify>,
) -> Option<u64> {
    let server_info = st.server_info().await;
    let _pub_guard = st.store.lock_workspace_publish();
    let listing = st.store.list_tabs();
    let rates = st.store.throughput_rates();
    let snapshot = WsServerEvent::Snapshot {
        server: server_info,
        tabs: listing.tabs,
        active_tab_id: listing.active_tab_id,
        closed_tabs: listing.closed_tabs,
        throughput: rates,
        stream_epoch: st.store.stream_epoch(),
        desktop: st.desktop.status(),
        host_health: st.host_health.snapshot_with_history(),
        reminders: st.reminders.list(),
        pending_deleted_reminder_ids: st.reminders.pending_deleted_ids(),
        ts: now_ms(),
    };
    let snapshot_text = serde_json::to_string(&snapshot).ok()?;
    tx.try_send(snapshot_text).ok()?;

    let client_id = st.phone_bridge.add_socket(tx.clone());
    lock_or_recover(&st.ws_clients).insert(
        client_id,
        WsClientHandle {
            tx,
            subscribed_tab_id: None,
            subscribed_host_health: false,
            evicted: evicted.clone(),
            disconnect: disconnect.clone(),
        },
    );
    Some(client_id)
}

async fn handle_inbound_ws_frame(st: &Arc<AppState>, client_id: u64, frame: Frame) -> Option<bool> {
    match frame.opcode() {
        OpCode::Text => {
            if let Ok(text) = std::str::from_utf8(frame.payload()) {
                if let Ok(msg) = serde_json::from_str::<WsClientMessage>(text) {
                    if let Some(unhandled) = st.phone_bridge.handle_parsed_message(client_id, msg) {
                        handle_ws_client_message(st, client_id, unhandled).await;
                    }
                }
            }
            None
        }
        OpCode::Close => Some(true),
        _ => None,
    }
}

async fn handle_ws(st: Arc<AppState>, mut socket: HttpWebSocket, req_id: String) {
    let (tx, mut rx) = mpsc::channel::<String>(WS_CLIENT_QUEUE_CAPACITY);
    let evicted = Arc::new(AtomicBool::new(false));
    let disconnect = Arc::new(Notify::new());

    let Some(client_id) = register_ws_client(&st, tx, &evicted, &disconnect).await else {
        return;
    };
    log_info_fields(
        "ws connected",
        &[
            ("req_id", LogValue::from(req_id.as_str())),
            ("client_id", LogValue::from(client_id)),
        ],
    );

    let mut ping_interval = tokio::time::interval(ws_ping_interval());
    ping_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ping_interval.tick().await; // skip immediate tick
    let mut ws_shutdown = st.ws_shutdown.clone();
    let mut flush_obligated_close = false;
    let mut awaiting_pong = false;
    let mut peer_unresponsive = false;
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
                        if ws_send_batch_with_timeout(&mut socket, text, &mut rx).await.is_err() {
                            peer_unresponsive = true;
                            break;
                        }
                    }
                    None => break,
                }
            }
            _ = ping_interval.tick() => {
                if awaiting_pong {
                    log_warn(&format!(
                        "Disconnecting unresponsive /ws client c{client_id} (missed websocket pong)"
                    ));
                    peer_unresponsive = true;
                    break;
                }
                awaiting_pong = true;
                if ws_send_with_timeout(&mut socket, Frame::ping(Vec::new())).await.is_err() {
                    peer_unresponsive = true;
                    break;
                }
            }
            maybe_msg = socket.next_frame() => {
                match maybe_msg {
                    Ok(frame) => {
                        awaiting_pong = false;
                        if let Some(flush) = handle_inbound_ws_frame(&st, client_id, frame).await {
                            flush_obligated_close = flush;
                            break;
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
    lock_or_recover(&st.ws_clients).remove(&client_id);
    st.host_health.notify_subscriber_change();
    st.phone_bridge.remove_socket(client_id);
    log_debug_fields(
        "ws disconnected",
        &[
            ("req_id", LogValue::from(req_id.as_str())),
            ("client_id", LogValue::from(client_id)),
        ],
    );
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
        WsClientMessage::HostHealthSubscribe { enabled } => {
            handle_host_health_subscribe(st, client_id, enabled).await;
        }
        WsClientMessage::AppHello { .. }
        | WsClientMessage::AppStateResponse { .. }
        | WsClientMessage::PhoneNotesResponse { .. } => {}
    }
}

async fn handle_host_health_subscribe(st: &Arc<AppState>, client_id: u64, enabled: bool) {
    {
        let mut clients = lock_or_recover(&st.ws_clients);
        let Some(client) = clients.get_mut(&client_id) else {
            return;
        };
        client.subscribed_host_health = enabled;
    }
    st.host_health.notify_subscriber_change();
    if !enabled {
        return;
    }
    let Some(health) = st.host_health.sample_live_now(true).await else {
        return;
    };
    let event = WsServerEvent::HostHealth {
        health,
        ts: now_ms(),
    };
    let Ok(text) = serde_json::to_string(&event) else {
        return;
    };
    let evicted = {
        let mut clients = lock_or_recover(&st.ws_clients);
        let Some(client) = clients.get_mut(&client_id) else {
            return;
        };
        if !client.subscribed_host_health {
            return;
        }
        match client.tx.try_send(text) {
            Ok(()) => false,
            Err(mpsc::error::TrySendError::Full(_)) => {
                log_warn(&format!(
                    "Disconnecting lagging /ws client c{client_id} during host_health (outbound queue full at {WS_CLIENT_QUEUE_CAPACITY})"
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
    if evicted {
        st.phone_bridge.remove_socket(client_id);
    }
}

#[allow(clippy::too_many_lines)] // Tab subscription delta replay, snapshot fallback, and cursor tracking.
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

        let Some(tab_pub) = st.store.tab_publish_lock(tab_id) else {
            let mut clients = lock_or_recover(&st.ws_clients);
            if let Some(client) = clients.get_mut(&client_id) {
                client.subscribed_tab_id = None;
            }
            return;
        };
        let evicted_client = {
            let _pub_guard = tab_pub.lock();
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
                pinned_messages: if is_up_to_date {
                    Vec::new()
                } else {
                    snap.pinned_messages
                },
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
            st.phone_bridge.remove_socket(client_id);
        }
        return;
    }
}
