//! `WS /api/desktop/stream`: the live picture of the virtual desktop.
//!
//! The message format is described in `crate::desktop::frame`.

use axum::extract::{Extension, State};
use axum::http::StatusCode;
use axum::response::{IntoResponse, Response};
use std::sync::Arc;
use std::time::Duration;
use yawc::frame::{Frame, OpCode};
use yawc::{HttpWebSocket, IncomingUpgrade, Options};

use crate::desktop::{parse_viewer_message, Viewer, ViewerInput, ViewerMessage};
use crate::sys::log::{log_debug_fields, log_info_fields, LogValue};

use super::auth::error_status;
use super::routes::desktop_error_response;
use super::ws::{finish_ws_close, ws_send_with_timeout};
use super::{ws_ping_interval, AppState, RequestId};

/// The viewer only sends acknowledgements and input events of a few bytes each.
const DESKTOP_WS_MAX_MESSAGE_BYTES: usize = 1024;
/// Shortest time between two updates. Changes within it reach the viewer as one update.
const MIN_UPDATE_INTERVAL: Duration = Duration::from_millis(40);
/// How long a viewer may take to acknowledge an update. One that takes longer is gone, most
/// likely without the connection having noticed yet.
const ACK_TIMEOUT: Duration = Duration::from_secs(30);

fn desktop_ws_options() -> Options {
    Options::default()
        .with_max_payload_read(DESKTOP_WS_MAX_MESSAGE_BYTES)
        .with_max_read_buffer(DESKTOP_WS_MAX_MESSAGE_BYTES)
        // The tiles are JPEG already.
        .without_compression()
}

pub(super) async fn desktop_ws_handler(
    State(st): State<Arc<AppState>>,
    req_id: Option<Extension<RequestId>>,
    ws: Result<IncomingUpgrade, StatusCode>,
) -> Response {
    let Ok(ws) = ws else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade required");
    };
    // Connecting first turns "not running" into an HTTP status the client can act on.
    let viewer = match st.desktop.open_viewer().await {
        Ok(viewer) => viewer,
        Err(err) => return desktop_error_response(&err),
    };
    let Ok((response, upgrade_fut)) = ws.upgrade(desktop_ws_options()) else {
        return error_status(StatusCode::BAD_REQUEST, "WebSocket upgrade failed");
    };
    let correlation_id = req_id.map(|Extension(r)| r.0).unwrap_or_default();
    tokio::spawn(async move {
        if let Ok(mut socket) = upgrade_fut.await {
            log_info_fields(
                "desktop ws connected",
                &[("req_id", LogValue::from(correlation_id.as_str()))],
            );
            let close = stream_desktop(&st, &mut socket, viewer).await;
            if !close.skip_close {
                finish_ws_close(&mut socket, close.flush_obligated_close).await;
            }
            log_debug_fields(
                "desktop ws disconnected",
                &[("req_id", LogValue::from(correlation_id.as_str()))],
            );
        }
    });
    response.into_response()
}

struct CloseAction {
    flush_obligated_close: bool,
    skip_close: bool,
}

impl CloseAction {
    const fn normal(flush_obligated_close: bool) -> Self {
        Self {
            flush_obligated_close,
            skip_close: false,
        }
    }

    const fn skip() -> Self {
        Self {
            flush_obligated_close: false,
            skip_close: true,
        }
    }
}

/// What ended a wait on the socket.
enum Wake {
    /// The viewer acknowledged the last update.
    Ack,
    /// The connection is over.
    Closed(CloseAction),
}

/// Waits for the viewer's next acknowledgement while keeping the connection alive and passing
/// the viewer's input on to the display.
async fn next_wake(
    socket: &mut HttpWebSocket,
    input: &ViewerInput,
    ping_interval: &mut tokio::time::Interval,
    awaiting_pong: &mut bool,
    ws_shutdown: &mut tokio::sync::watch::Receiver<bool>,
) -> Wake {
    loop {
        if *ws_shutdown.borrow() {
            return Wake::Closed(CloseAction::normal(false));
        }
        tokio::select! {
            changed = ws_shutdown.changed() => {
                if changed.is_err() {
                    return Wake::Closed(CloseAction::normal(false));
                }
            }
            _ = ping_interval.tick() => {
                if *awaiting_pong {
                    return Wake::Closed(CloseAction::skip());
                }
                *awaiting_pong = true;
                if ws_send_with_timeout(socket, Frame::ping(Vec::new())).await.is_err() {
                    return Wake::Closed(CloseAction::skip());
                }
            }
            incoming = socket.next_frame() => match incoming {
                Ok(frame) => {
                    *awaiting_pong = false;
                    match frame.opcode() {
                        OpCode::Binary => {
                            let delivered = match parse_viewer_message(frame.payload().as_ref()) {
                                Some(ViewerMessage::Ack) => return Wake::Ack,
                                Some(ViewerMessage::Input(event)) => input.send(event).is_ok(),
                                None => true,
                            };
                            // A display that no longer takes input no longer shows the viewer
                            // what its taps do either.
                            if !delivered {
                                return Wake::Closed(CloseAction::normal(false));
                            }
                        }
                        OpCode::Close => return Wake::Closed(CloseAction::normal(true)),
                        _ => {}
                    }
                }
                Err(_) => return Wake::Closed(CloseAction::normal(true)),
            },
        }
    }
}

/// Sends updates until the viewer leaves, the desktop stops or the daemon shuts down. Returns
/// how the close handshake should finish.
async fn stream_desktop(
    st: &AppState,
    socket: &mut HttpWebSocket,
    mut viewer: Viewer,
) -> CloseAction {
    let mut ping_interval = tokio::time::interval(ws_ping_interval());
    ping_interval.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    ping_interval.tick().await;
    let mut awaiting_pong = false;
    let mut ws_shutdown = st.ws_shutdown.clone();
    let input = viewer.input();
    loop {
        let messages = {
            // Reading an update cannot be resumed once dropped, so the future stays pinned
            // while pings, input and stray messages are handled.
            let update = viewer.next_update();
            tokio::pin!(update);
            loop {
                tokio::select! {
                    result = &mut update => break result,
                    wake = next_wake(
                        socket,
                        &input,
                        &mut ping_interval,
                        &mut awaiting_pong,
                        &mut ws_shutdown,
                    ) => {
                        if let Wake::Closed(action) = wake {
                            return action;
                        }
                    }
                }
            }
        };
        let Ok(messages) = messages else {
            // The display is gone; the status event tells the app why.
            return CloseAction::normal(false);
        };
        let sent_at = tokio::time::Instant::now();
        for message in messages {
            if ws_send_with_timeout(socket, Frame::binary(message))
                .await
                .is_err()
            {
                return CloseAction::skip();
            }
        }
        tokio::select! {
            wake = next_wake(
                socket,
                &input,
                &mut ping_interval,
                &mut awaiting_pong,
                &mut ws_shutdown,
            ) => {
                if let Wake::Closed(action) = wake {
                    return action;
                }
            }
            // A viewer that is slow to acknowledge still learns that the stream is over.
            () = viewer.desktop_stopped() => return CloseAction::normal(false),
            () = tokio::time::sleep_until(sent_at + ACK_TIMEOUT) => return CloseAction::skip(),
        }
        tokio::time::sleep_until(sent_at + MIN_UPDATE_INTERVAL).await;
    }
}
