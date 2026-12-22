//! REST handlers that report, start and stop the virtual desktop. The picture stream is
//! `server/desktop_ws.rs`.

use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::Response;
use std::sync::Arc;

use crate::desktop::DesktopError;
use crate::protocol::{DesktopStartRequest, ErrorResponse};

use super::super::auth::{json_status, parse_optional_json, reject_non_json_content_type};
use super::super::AppState;

pub(in crate::server) fn desktop_error_response(err: &DesktopError) -> Response {
    let status = match err {
        DesktopError::InvalidSize => StatusCode::BAD_REQUEST,
        DesktopError::Unavailable | DesktopError::NotRunning => StatusCode::CONFLICT,
        DesktopError::ShuttingDown => StatusCode::SERVICE_UNAVAILABLE,
        DesktopError::StartFailed(_) => StatusCode::INTERNAL_SERVER_ERROR,
    };
    json_status(
        status,
        ErrorResponse::with_code(err.to_string(), err.code()),
    )
}

pub(in crate::server) async fn get_desktop(State(st): State<Arc<AppState>>) -> Response {
    json_status(StatusCode::OK, st.desktop.refreshed_status().await)
}

pub(in crate::server) async fn post_desktop_start(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
    body: axum::body::Bytes,
) -> Response {
    let req: DesktopStartRequest = match parse_optional_json(&headers, &body) {
        Ok(r) => r,
        Err(resp) => return *resp,
    };
    // One side alone keeps the default for the other.
    let size = (req.width.is_some() || req.height.is_some()).then(|| {
        (
            req.width.unwrap_or(crate::desktop::DEFAULT_WIDTH),
            req.height.unwrap_or(crate::desktop::DEFAULT_HEIGHT),
        )
    });
    match st.desktop.start(size).await {
        Ok(status) => json_status(StatusCode::OK, status),
        Err(err) => desktop_error_response(&err),
    }
}

pub(in crate::server) async fn post_desktop_stop(
    State(st): State<Arc<AppState>>,
    headers: HeaderMap,
) -> Response {
    if let Err(resp) = reject_non_json_content_type(&headers, false) {
        return *resp;
    }
    json_status(StatusCode::OK, st.desktop.stop().await)
}
