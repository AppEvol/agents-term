//! HTTP gzip request decompression (zip-bomb guarded) and zero-copy, streaming-safe gzip
//! response compression middleware.
//!
//! Runs strictly *inside* `reject_browser_origin` and `require_bearer_auth` so unauthenticated or
//! cross-origin requests can never trigger gzip/gunzip CPU or memory work.

use axum::body::{to_bytes, Body, Bytes, HttpBody};
use axum::extract::{MatchedPath, Request};
use axum::http::header::{
    self, ACCEPT_ENCODING, CONTENT_ENCODING, CONTENT_LENGTH, CONTENT_TYPE, VARY,
};
use axum::http::{HeaderMap, HeaderValue, Method, StatusCode};
use axum::middleware::Next;
use axum::response::Response;
use flate2::read::MultiGzDecoder;
use flate2::write::GzEncoder;
use flate2::Compression;
use std::io::{Read, Write};

use crate::content::artifacts::MAX_ARTIFACT_REQUEST_BODY;
use crate::reminders::{MAX_NOTE_HTML_REQUEST_BODY, MAX_NOTE_IMAGE_BYTES};

/// Upper bound for gzip-compressed attachment bodies buffered in memory during decompression;
/// uncompressed attachment uploads stream straight to disk up to `MAX_ATTACHMENT_BYTES`.
const MAX_GZIP_ATTACHMENT_BODY: usize = 25 * 1024 * 1024;

use super::auth::error_status;
use super::MAX_DEBUG_DUMP_BODY;

/// Minimum uncompressed response body length before gzip compression is attempted.
pub(super) const MIN_COMPRESS_BYTES: usize = 512;
/// Matches Axum's `DefaultBodyLimit` default for routes without an explicit per-route override.
const DEFAULT_MAX_REQUEST_BODY: usize = 2 * 1024 * 1024;
/// Extra allowance for compressed framing when an incompressible payload is gzipped.
const MAX_COMPRESSED_OVERHEAD: usize = 64 * 1024;
/// Maximum fixed-size response body buffered for gzip compression; larger bodies stream verbatim.
pub(super) const MAX_COMPRESS_RESPONSE_BYTES: usize = 16 * 1024 * 1024;
/// Response payloads larger than this run gzip compression on Tokio's blocking pool.
const BLOCKING_CODEC_THRESHOLD: usize = 32 * 1024;
/// Chunk size used while reading decompressed bytes so zip bombs stop immediately at the cap.
const GUNZIP_READ_CHUNK_BYTES: usize = 8 * 1024;

/// Single source of truth for per-route request body limits, shared by `build_router`'s
/// `DefaultBodyLimit` layers and gzip request decompression caps.
pub(super) fn route_max_body_bytes(route: &str) -> usize {
    match route {
        "/api/debug/dumps" => MAX_DEBUG_DUMP_BODY,
        "/api/app/command" | "/api/tabs/{id}/artifacts" | "/api/tabs/{id}/artifacts/{artifact}" => {
            MAX_ARTIFACT_REQUEST_BODY
        }
        "/api/reminders/{id}/media/artifact" => MAX_NOTE_HTML_REQUEST_BODY,
        "/api/tabs/{id}/attachments" => MAX_GZIP_ATTACHMENT_BODY + 1,
        "/api/reminders/{id}/media/image" | "/api/reminders/{id}/media/{media}" => {
            MAX_NOTE_IMAGE_BYTES + 1
        }
        _ => DEFAULT_MAX_REQUEST_BODY,
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum RequestEncoding {
    None,
    Gzip,
    Unsupported,
}

pub(crate) fn parse_request_encoding(headers: &HeaderMap) -> RequestEncoding {
    let mut tokens = Vec::new();
    for value in headers.get_all(CONTENT_ENCODING) {
        let Ok(raw) = value.to_str() else {
            return RequestEncoding::Unsupported;
        };
        for part in raw.split(',') {
            let trimmed = part.trim();
            if !trimmed.is_empty() {
                tokens.push(trimmed.to_ascii_lowercase());
            }
        }
    }
    if tokens.is_empty() || tokens.iter().all(|t| t == "identity") {
        RequestEncoding::None
    } else if tokens.len() == 1 && matches!(tokens[0].as_str(), "gzip" | "x-gzip") {
        RequestEncoding::Gzip
    } else {
        RequestEncoding::Unsupported
    }
}

fn parse_q_value<'a>(params: impl Iterator<Item = &'a str>) -> f32 {
    for param in params {
        let Some((key, val)) = param.split_once('=') else {
            continue;
        };
        if key.trim().eq_ignore_ascii_case("q") {
            let Ok(q) = val.trim().parse::<f32>() else {
                return 0.0;
            };
            if q.is_finite() && (0.0..=1.0).contains(&q) {
                return q;
            }
            return 0.0;
        }
    }
    1.0
}

pub(crate) fn accepts_gzip(headers: &HeaderMap) -> bool {
    let mut gzip_q: Option<f32> = None;
    let mut wildcard_q: Option<f32> = None;
    for value in headers.get_all(ACCEPT_ENCODING) {
        let Ok(raw) = value.to_str() else {
            continue;
        };
        for item in raw.split(',') {
            let mut parts = item.split(';');
            let coding = parts.next().unwrap_or("").trim();
            if coding.is_empty() {
                continue;
            }
            let q = parse_q_value(parts);
            if coding.eq_ignore_ascii_case("gzip") || coding.eq_ignore_ascii_case("x-gzip") {
                gzip_q = Some(gzip_q.map_or(q, |prev| prev.min(q)));
            } else if coding == "*" {
                wildcard_q = Some(wildcard_q.map_or(q, |prev| prev.min(q)));
            }
        }
    }
    gzip_q.or(wildcard_q).is_some_and(|q| q > 0.0)
}

pub(super) fn is_compressible_content_type(headers: &HeaderMap) -> bool {
    let Some(raw) = headers.get(CONTENT_TYPE).and_then(|v| v.to_str().ok()) else {
        return false;
    };
    let media = raw.split(';').next().unwrap_or("").trim();
    if media.is_empty() {
        return false;
    }
    let lower = media.to_ascii_lowercase();
    lower == "application/json"
        || lower.ends_with("+json")
        || lower.starts_with("text/")
        || lower == "application/javascript"
        || lower == "image/svg+xml"
}

fn is_compressible_status(status: StatusCode) -> bool {
    let code = status.as_u16();
    ((200..300).contains(&code) && code != 204) || (400..600).contains(&code)
}

fn append_vary_accept_encoding(headers: &mut HeaderMap) {
    let already_present = headers.get_all(VARY).iter().any(|val| {
        val.to_str().ok().is_some_and(|raw| {
            raw.split(',')
                .any(|part| part.trim().eq_ignore_ascii_case("accept-encoding"))
        })
    });
    if already_present {
        return;
    }
    headers.append(VARY, HeaderValue::from_static("Accept-Encoding"));
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum GunzipError {
    InvalidGzip,
    TooLarge,
}

pub(crate) fn gunzip_bounded(compressed: &[u8], max_bytes: usize) -> Result<Vec<u8>, GunzipError> {
    if compressed.is_empty() {
        return Err(GunzipError::InvalidGzip);
    }
    let decoder = MultiGzDecoder::new(compressed);
    let mut limited = decoder.take((max_bytes as u64).saturating_add(1));
    let mut out = Vec::with_capacity(compressed.len().min(max_bytes).min(64 * 1024));
    let mut buf = [0u8; GUNZIP_READ_CHUNK_BYTES];
    loop {
        let n = limited
            .read(&mut buf)
            .map_err(|_| GunzipError::InvalidGzip)?;
        if n == 0 {
            return Ok(out);
        }
        if out.len().saturating_add(n) > max_bytes {
            return Err(GunzipError::TooLarge);
        }
        out.extend_from_slice(&buf[..n]);
    }
}

fn gzip_fast(raw: &[u8]) -> Result<Vec<u8>, std::io::Error> {
    let mut encoder = GzEncoder::new(Vec::with_capacity(raw.len() / 3), Compression::fast());
    encoder.write_all(raw)?;
    encoder.finish()
}

async fn maybe_decompress_request(req: Request) -> Result<Request, Box<Response>> {
    match parse_request_encoding(req.headers()) {
        RequestEncoding::None => Ok(req),
        RequestEncoding::Unsupported => Err(Box::new(error_status(
            StatusCode::UNSUPPORTED_MEDIA_TYPE,
            "Unsupported Content-Encoding",
        ))),
        RequestEncoding::Gzip => {
            let max_decompressed = req
                .extensions()
                .get::<MatchedPath>()
                .map_or(DEFAULT_MAX_REQUEST_BODY, |p| {
                    route_max_body_bytes(p.as_str())
                });
            let max_compressed = max_decompressed.saturating_add(MAX_COMPRESSED_OVERHEAD);
            let (mut parts, body) = req.into_parts();
            let compressed: Bytes = to_bytes(body, max_compressed).await.map_err(|_| {
                Box::new(error_status(
                    StatusCode::PAYLOAD_TOO_LARGE,
                    "Request body exceeds limit",
                ))
            })?;
            // Always run gunzip on the blocking pool so even a small zip bomb never stalls a
            // Tokio worker thread. `compressed: Bytes` moves in with zero copy.
            let decoded =
                tokio::task::spawn_blocking(move || gunzip_bounded(&compressed, max_decompressed))
                    .await
                    .map_err(|_| {
                        Box::new(error_status(
                            StatusCode::INTERNAL_SERVER_ERROR,
                            "Failed to decompress request body",
                        ))
                    })?;
            let decompressed = decoded.map_err(|err| match err {
                GunzipError::InvalidGzip => Box::new(error_status(
                    StatusCode::BAD_REQUEST,
                    "Invalid gzip request body",
                )),
                GunzipError::TooLarge => Box::new(error_status(
                    StatusCode::PAYLOAD_TOO_LARGE,
                    "Decompressed request body exceeds limit",
                )),
            })?;
            parts.headers.remove(CONTENT_ENCODING);
            if let Ok(len_val) = HeaderValue::from_str(&decompressed.len().to_string()) {
                parts.headers.insert(CONTENT_LENGTH, len_val);
            } else {
                parts.headers.remove(CONTENT_LENGTH);
            }
            Ok(Request::from_parts(parts, Body::from(decompressed)))
        }
    }
}

async fn maybe_compress_response(mut response: Response, wants_gzip: bool) -> Response {
    if !is_compressible_status(response.status())
        || response.headers().contains_key(CONTENT_ENCODING)
        || !is_compressible_content_type(response.headers())
    {
        return response;
    }

    append_vary_accept_encoding(response.headers_mut());
    // Short-circuit before buffering when the client does not accept gzip.
    if !wants_gzip {
        return response;
    }

    // Pass streaming/unknown-size and oversized responses through uncompressed (never 500).
    let content_length = response
        .headers()
        .get(CONTENT_LENGTH)
        .and_then(|v| v.to_str().ok())
        .and_then(|s| s.trim().parse::<u64>().ok());
    let Some(exact_len) = response.body().size_hint().exact() else {
        return response;
    };
    let effective_len = content_length.unwrap_or(exact_len).max(exact_len);
    if effective_len < MIN_COMPRESS_BYTES as u64
        || effective_len > MAX_COMPRESS_RESPONSE_BYTES as u64
    {
        return response;
    }

    let (mut parts, body) = response.into_parts();
    let Ok(raw): Result<Bytes, _> = to_bytes(body, MAX_COMPRESS_RESPONSE_BYTES).await else {
        return error_status(
            StatusCode::INTERNAL_SERVER_ERROR,
            "Response body could not be read",
        );
    };
    if raw.len() < MIN_COMPRESS_BYTES {
        return Response::from_parts(parts, Body::from(raw));
    }

    let raw_len = raw.len();
    let compressed_res = if raw_len > BLOCKING_CODEC_THRESHOLD {
        // `axum::body::Bytes::clone` is an O(1) refcount bump (no buffer copy).
        let raw_for_task = raw.clone();
        tokio::task::spawn_blocking(move || gzip_fast(&raw_for_task))
            .await
            .unwrap_or_else(|e| Err(std::io::Error::other(e)))
    } else {
        gzip_fast(&raw)
    };
    match compressed_res {
        Ok(compressed) if compressed.len() < raw_len => {
            parts
                .headers
                .insert(CONTENT_ENCODING, HeaderValue::from_static("gzip"));
            parts.headers.remove(CONTENT_LENGTH);
            Response::from_parts(parts, Body::from(compressed))
        }
        _ => Response::from_parts(parts, Body::from(raw)),
    }
}

pub(super) async fn compress_and_decompress(req: Request, next: Next) -> Response {
    if req.headers().contains_key(header::UPGRADE) {
        return next.run(req).await;
    }

    let is_head = req.method() == Method::HEAD;
    let wants_gzip = !is_head && accepts_gzip(req.headers());
    let req = match maybe_decompress_request(req).await {
        Ok(req) => req,
        Err(resp) => return *resp,
    };

    let response = next.run(req).await;
    if is_head {
        return response;
    }
    maybe_compress_response(response, wants_gzip).await
}

#[cfg(test)]
mod tests {
    use super::*;
    use axum::extract::DefaultBodyLimit;
    use axum::routing::{get, post};
    use axum::Router;
    use futures_util::stream;
    use std::convert::Infallible;
    use std::sync::atomic::{AtomicUsize, Ordering};
    use std::sync::Arc;
    use tokio::net::TcpListener;
    use tokio::sync::Notify;

    fn gzip_test_bytes(data: &[u8]) -> Vec<u8> {
        gzip_fast(data).unwrap()
    }

    #[test]
    fn accepts_gzip_respects_q_values_and_wildcards() {
        let h = |val: &str| {
            let mut m = HeaderMap::new();
            m.insert(ACCEPT_ENCODING, HeaderValue::from_str(val).unwrap());
            m
        };
        assert!(!accepts_gzip(&HeaderMap::new()));
        assert!(accepts_gzip(&h("gzip")));
        assert!(accepts_gzip(&h("deflate, gzip;q=0.5")));
        assert!(accepts_gzip(&h("x-gzip")));
        assert!(accepts_gzip(&h("*")));
        assert!(!accepts_gzip(&h("gzip;q=0")));
        assert!(!accepts_gzip(&h("gzip;q=0, *;q=1")));
        assert!(!accepts_gzip(&h("*;q=0")));
        assert!(!accepts_gzip(&h("br, deflate")));
    }

    #[test]
    fn parse_request_encoding_handles_identity_gzip_and_unsupported() {
        let h = |vals: &[&str]| {
            let mut m = HeaderMap::new();
            for v in vals {
                m.append(CONTENT_ENCODING, HeaderValue::from_str(v).unwrap());
            }
            m
        };
        assert_eq!(parse_request_encoding(&h(&[])), RequestEncoding::None);
        assert_eq!(
            parse_request_encoding(&h(&["identity"])),
            RequestEncoding::None
        );
        assert_eq!(parse_request_encoding(&h(&["gzip"])), RequestEncoding::Gzip);
        assert_eq!(
            parse_request_encoding(&h(&[" X-GZIP "])),
            RequestEncoding::Gzip
        );
        assert_eq!(
            parse_request_encoding(&h(&["br"])),
            RequestEncoding::Unsupported
        );
        assert_eq!(
            parse_request_encoding(&h(&["gzip", "gzip"])),
            RequestEncoding::Unsupported
        );
        assert_eq!(
            parse_request_encoding(&h(&["gzip, deflate"])),
            RequestEncoding::Unsupported
        );
    }

    #[test]
    fn compressible_content_types_filter_binary_formats() {
        let h = |ct: &str| {
            let mut m = HeaderMap::new();
            m.insert(CONTENT_TYPE, HeaderValue::from_str(ct).unwrap());
            m
        };
        assert!(is_compressible_content_type(&h("application/json")));
        assert!(is_compressible_content_type(&h(
            "application/json; charset=utf-8"
        )));
        assert!(is_compressible_content_type(&h(
            "text/plain; charset=utf-8"
        )));
        assert!(is_compressible_content_type(&h("text/html")));
        assert!(is_compressible_content_type(&h("application/javascript")));
        assert!(is_compressible_content_type(&h("image/svg+xml")));
        assert!(is_compressible_content_type(&h("application/problem+json")));
        assert!(!is_compressible_content_type(&h("image/png")));
        assert!(!is_compressible_content_type(&h("image/jpeg")));
        assert!(!is_compressible_content_type(&h("image/webp")));
        assert!(!is_compressible_content_type(&h(
            "application/octet-stream"
        )));
        assert!(!is_compressible_content_type(&HeaderMap::new()));
    }

    #[test]
    fn gunzip_bounded_handles_multi_member_corrupt_and_zip_bombs() {
        assert_eq!(gunzip_bounded(&[], 1024), Err(GunzipError::InvalidGzip));
        assert_eq!(
            gunzip_bounded(b"not-gzip", 1024),
            Err(GunzipError::InvalidGzip)
        );

        let mut multi = gzip_test_bytes(b"hello ");
        multi.extend_from_slice(&gzip_test_bytes(b"world"));
        assert_eq!(gunzip_bounded(&multi, 1024).unwrap(), b"hello world");

        let mut trailing_garbage = gzip_test_bytes(b"ok");
        trailing_garbage.extend_from_slice(b"junk");
        assert_eq!(
            gunzip_bounded(&trailing_garbage, 1024),
            Err(GunzipError::InvalidGzip)
        );

        let payload = vec![b'a'; 16 * 1024];
        let compressed = gzip_test_bytes(&payload);
        assert!(compressed.len() < 256);
        assert_eq!(gunzip_bounded(&compressed, 16 * 1024).unwrap(), payload);
        assert_eq!(
            gunzip_bounded(&compressed, 16 * 1024 - 1),
            Err(GunzipError::TooLarge)
        );
    }

    async fn spawn_test_router(app: Router) -> (std::net::SocketAddr, tokio::task::JoinHandle<()>) {
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();
        let handle = tokio::spawn(async move {
            let _ = axum::serve(listener, app).await;
        });
        (addr, handle)
    }

    #[tokio::test]
    async fn streaming_response_without_gzip_streams_unbuffered_with_vary() {
        let second_chunk_gate = Arc::new(Notify::new());
        let gate_for_stream = Arc::clone(&second_chunk_gate);
        let emitted = Arc::new(AtomicUsize::new(0));
        let emitted_for_stream = Arc::clone(&emitted);

        let app = Router::new()
            .route(
                "/stream",
                get(move || {
                    let gate = Arc::clone(&gate_for_stream);
                    let count = Arc::clone(&emitted_for_stream);
                    async move {
                        let s = stream::unfold(0u8, move |step| {
                            let gate = Arc::clone(&gate);
                            let count = Arc::clone(&count);
                            async move {
                                match step {
                                    0 => {
                                        count.store(1, Ordering::Release);
                                        let chunk = Bytes::from(vec![b'a'; 1024]);
                                        Some((Ok::<_, Infallible>(chunk), 1))
                                    }
                                    1 => {
                                        gate.notified().await;
                                        count.store(2, Ordering::Release);
                                        let chunk = Bytes::from(vec![b'b'; 1024]);
                                        Some((Ok::<_, Infallible>(chunk), 2))
                                    }
                                    _ => None,
                                }
                            }
                        });
                        Response::builder()
                            .status(StatusCode::OK)
                            .header(CONTENT_TYPE, "text/plain")
                            .body(Body::from_stream(s))
                            .unwrap()
                    }
                }),
            )
            .route_layer(axum::middleware::from_fn(compress_and_decompress));

        let (addr, server) = spawn_test_router(app).await;
        let mut conn = tokio::net::TcpStream::connect(addr).await.unwrap();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        conn.write_all(b"GET /stream HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n")
            .await
            .unwrap();

        // First chunk must arrive while the second chunk is still blocked on `second_chunk_gate`,
        // proving the middleware did NOT buffer the response.
        let mut received = Vec::new();
        let mut buf = [0u8; 4096];
        let deadline = tokio::time::Instant::now() + std::time::Duration::from_secs(3);
        let saw_first_chunk = loop {
            if received.windows(16).any(|w| w == [b'a'; 16]) {
                break true;
            }
            let remaining = deadline.saturating_duration_since(tokio::time::Instant::now());
            assert!(
                !remaining.is_zero(),
                "timed out waiting for first streamed chunk"
            );
            let n = tokio::time::timeout(remaining, conn.read(&mut buf))
                .await
                .unwrap()
                .unwrap();
            assert!(n > 0, "stream closed before first chunk arrived");
            received.extend_from_slice(&buf[..n]);
        };
        assert!(saw_first_chunk);
        assert_eq!(emitted.load(Ordering::Acquire), 1);
        let head = String::from_utf8_lossy(&received).to_ascii_lowercase();
        assert!(
            head.contains("vary:") && head.contains("accept-encoding"),
            "head={head}"
        );
        assert!(!head.contains("content-encoding: gzip"), "head={head}");

        second_chunk_gate.notify_one();
        conn.read_to_end(&mut received).await.unwrap();
        assert!(received.windows(16).any(|w| w == [b'b'; 16]));
        server.abort();
    }

    #[tokio::test]
    async fn unknown_size_streaming_response_with_gzip_passes_through_200() {
        let app = Router::new()
            .route(
                "/stream",
                get(|| async {
                    let payload = Bytes::from(vec![b'x'; 2048]);
                    let s = stream::once(async move { Ok::<_, Infallible>(payload) });
                    Response::builder()
                        .status(StatusCode::OK)
                        .header(CONTENT_TYPE, "application/json")
                        .body(Body::from_stream(s))
                        .unwrap()
                }),
            )
            .route_layer(axum::middleware::from_fn(compress_and_decompress));

        let (addr, server) = spawn_test_router(app).await;
        let mut conn = tokio::net::TcpStream::connect(addr).await.unwrap();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        conn.write_all(
            b"GET /stream HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n",
        )
        .await
        .unwrap();
        let mut raw = Vec::new();
        conn.read_to_end(&mut raw).await.unwrap();
        let raw_text = String::from_utf8_lossy(&raw).to_ascii_lowercase();
        assert!(raw_text.starts_with("http/1.1 200 ok"), "resp={raw_text}");
        assert!(
            !raw_text.contains("content-encoding: gzip"),
            "resp={raw_text}"
        );
        assert!(
            raw_text.contains("vary:") && raw_text.contains("accept-encoding"),
            "resp={raw_text}"
        );
        assert!(raw.windows(64).any(|w| w == [b'x'; 64]));
        server.abort();
    }

    #[tokio::test]
    async fn oversized_fixed_response_with_gzip_passes_through_200() {
        let total_len = MAX_COMPRESS_RESPONSE_BYTES + 1024;
        let app = Router::new()
            .route(
                "/huge",
                get(move || async move {
                    Response::builder()
                        .status(StatusCode::OK)
                        .header(CONTENT_TYPE, "text/plain")
                        .body(Body::from(vec![b'z'; total_len]))
                        .unwrap()
                }),
            )
            .route_layer(axum::middleware::from_fn(compress_and_decompress));

        let (addr, server) = spawn_test_router(app).await;
        let mut conn = tokio::net::TcpStream::connect(addr).await.unwrap();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        conn.write_all(
            b"GET /huge HTTP/1.1\r\nHost: localhost\r\nAccept-Encoding: gzip\r\nConnection: close\r\n\r\n",
        )
        .await
        .unwrap();
        let mut raw = Vec::new();
        conn.read_to_end(&mut raw).await.unwrap();
        let split = raw.windows(4).position(|w| w == b"\r\n\r\n").unwrap();
        let head = String::from_utf8_lossy(&raw[..split]).to_ascii_lowercase();
        assert!(head.starts_with("http/1.1 200 ok"), "head={head}");
        assert!(!head.contains("content-encoding: gzip"), "head={head}");
        assert!(
            head.contains("vary:") && head.contains("accept-encoding"),
            "head={head}"
        );
        assert_eq!(raw.len() - (split + 4), total_len);
        server.abort();
    }

    #[tokio::test]
    async fn debug_dumps_zip_bomb_returns_413() {
        let app = Router::new()
            .route(
                "/api/debug/dumps",
                post(|_body: Bytes| async { StatusCode::OK }).layer(DefaultBodyLimit::max(
                    route_max_body_bytes("/api/debug/dumps"),
                )),
            )
            .route_layer(axum::middleware::from_fn(compress_and_decompress));

        let (addr, server) = spawn_test_router(app).await;
        let bomb = gzip_test_bytes(&vec![b'a'; MAX_DEBUG_DUMP_BODY + 1]);
        assert!(bomb.len() < 128 * 1024, "bomb too large: {}", bomb.len());

        let mut conn = tokio::net::TcpStream::connect(addr).await.unwrap();
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        let req = format!(
            "POST /api/debug/dumps HTTP/1.1\r\n\
             Host: localhost\r\n\
             Content-Type: application/json\r\n\
             Content-Encoding: gzip\r\n\
             Content-Length: {}\r\n\
             Connection: close\r\n\r\n",
            bomb.len()
        );
        conn.write_all(req.as_bytes()).await.unwrap();
        conn.write_all(&bomb).await.unwrap();
        let mut raw = Vec::new();
        conn.read_to_end(&mut raw).await.unwrap();
        let text = String::from_utf8_lossy(&raw);
        assert!(
            text.starts_with("HTTP/1.1 413"),
            "expected 413 Payload Too Large, got: {text}"
        );
        server.abort();
    }
}
