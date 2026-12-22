//! Bearer token and browser-origin guards, plus the JSON request and response helpers the route
//! handlers share.

use axum::extract::{Request, State};
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::Next;
use axum::response::{IntoResponse, Response};
use axum::Json;
use serde::de::DeserializeOwned;
use serde::Serialize;
use sha2::{Digest, Sha256};
use std::sync::Arc;

use crate::protocol::ErrorResponse;

use super::AppState;

pub(super) fn sha256_bytes(input: &[u8]) -> [u8; 32] {
    let digest = Sha256::digest(input);
    let mut out = [0u8; 32];
    out.copy_from_slice(&digest);
    out
}

pub(crate) fn token_digest(token: &str) -> Option<[u8; 32]> {
    if token.is_empty() {
        return None;
    }
    Some(sha256_bytes(token.as_bytes()))
}

pub(super) fn ct_eq_32(a: &[u8; 32], b: &[u8; 32]) -> bool {
    let diff = crate::sys::security_checks::ct_diff_32(a, b);
    std::hint::black_box(diff) == 0
}

pub(crate) fn is_authorized_request(expected_hash: Option<[u8; 32]>, headers: &HeaderMap) -> bool {
    let Some(expected) = expected_hash else {
        return false;
    };
    let Some(auth) = headers
        .get(axum::http::header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok())
    else {
        return false;
    };
    let Some(provided) = auth.strip_prefix("Bearer ") else {
        return false;
    };
    let provided_hash = sha256_bytes(provided.as_bytes());
    ct_eq_32(&expected, &provided_hash)
}

fn unauthorized() -> Response {
    (
        StatusCode::UNAUTHORIZED,
        Json(ErrorResponse::new("Invalid bearer token")),
    )
        .into_response()
}

pub(super) async fn require_bearer_auth(
    State(st): State<Arc<AppState>>,
    req: Request,
    next: Next,
) -> Response {
    if !is_authorized_request(st.token_hash, req.headers()) {
        return unauthorized();
    }
    next.run(req).await
}

pub(super) fn json_status<T: Serialize>(status: StatusCode, val: T) -> Response {
    (status, Json(val)).into_response()
}

pub(super) fn error_status(status: StatusCode, message: impl Into<String>) -> Response {
    json_status(status, ErrorResponse::new(message))
}

pub(crate) fn is_json_content_type(headers: &HeaderMap) -> bool {
    let mut values = headers.get_all(axum::http::header::CONTENT_TYPE).iter();
    let Some(first) = values.next() else {
        return false;
    };
    if values.next().is_some() {
        return false;
    }
    let Ok(raw) = first.to_str() else {
        return false;
    };
    let media_type = raw.split(';').next().unwrap_or("").trim();
    media_type.eq_ignore_ascii_case("application/json")
}

pub(crate) fn reject_non_json_content_type(
    headers: &HeaderMap,
    has_body: bool,
) -> Result<(), Box<Response>> {
    if (has_body || headers.contains_key(axum::http::header::CONTENT_TYPE))
        && !is_json_content_type(headers)
    {
        return Err(Box::new(error_status(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "Content-Type must be application/json",
        )));
    }
    Ok(())
}

pub(super) fn parse_optional_json<T: DeserializeOwned + Default>(
    headers: &HeaderMap,
    body: &[u8],
) -> Result<T, Box<Response>> {
    let is_empty = body.iter().all(|b| b.is_ascii_whitespace());
    reject_non_json_content_type(headers, !is_empty)?;
    if is_empty {
        return Ok(T::default());
    }
    serde_json::from_slice::<Option<T>>(body)
        .map(Option::unwrap_or_default)
        .map_err(|err| {
            Box::new(error_status(
                StatusCode::BAD_REQUEST,
                format!("Invalid JSON body: {err}"),
            ))
        })
}

pub(super) fn parse_required_json<T: DeserializeOwned>(
    headers: &HeaderMap,
    body: &[u8],
) -> Result<T, Box<Response>> {
    let is_empty = body.iter().all(|b| b.is_ascii_whitespace());
    reject_non_json_content_type(headers, !is_empty)?;
    serde_json::from_slice::<T>(body).map_err(|err| {
        Box::new(error_status(
            StatusCode::BAD_REQUEST,
            format!("Invalid JSON body: {err}"),
        ))
    })
}

pub(crate) fn check_browser_origin_headers(headers: &HeaderMap) -> Option<Response> {
    if headers.contains_key(axum::http::header::ORIGIN) {
        return Some(error_status(
            StatusCode::FORBIDDEN,
            "Browser cross-origin requests are not allowed",
        ));
    }
    for value in headers.get_all("sec-fetch-site") {
        let Ok(raw) = value.to_str() else {
            return Some(error_status(
                StatusCode::FORBIDDEN,
                "Browser cross-origin requests are not allowed",
            ));
        };
        let site = raw.trim();
        if site.eq_ignore_ascii_case("cross-site") || site.eq_ignore_ascii_case("same-site") {
            return Some(error_status(
                StatusCode::FORBIDDEN,
                "Browser cross-origin requests are not allowed",
            ));
        }
    }
    None
}

pub(super) async fn reject_browser_origin(req: Request, next: Next) -> Response {
    if let Some(resp) = check_browser_origin_headers(req.headers()) {
        return resp;
    }
    next.run(req).await
}
