//! Minimal zero-dependency blocking HTTP/1.1 client for talking to the local/tailnet daemon
//! from `install`, `ensure-running`, and `app` (`agents_term_app_cli`) subcommands.

use crate::sys::config::format_host_port;
use serde_json::Value;
use std::collections::HashMap;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpStream, ToSocketAddrs};
use std::time::Duration;
use thiserror::Error;

pub const MAX_RESPONSE_BODY_BYTES: usize = 32 * 1024 * 1024;
const MAX_HEADER_LINE_BYTES: usize = 16 * 1024;
const MAX_HEADER_COUNT: usize = 256;

#[derive(Debug, Error)]
pub enum HttpClientError {
    #[error("Failed to resolve {host_port}: {source}")]
    Resolve {
        host_port: String,
        #[source]
        source: std::io::Error,
    },
    #[error("No socket address for {host_port}")]
    NoAddress { host_port: String },
    #[error("Connection to {host_port} failed: {source}")]
    Connect {
        host_port: String,
        #[source]
        source: std::io::Error,
    },
    #[error("{context}: {source}")]
    Io {
        context: &'static str,
        #[source]
        source: std::io::Error,
    },
    #[error("Empty HTTP response")]
    EmptyResponse,
    #[error("Malformed HTTP status line: {0}")]
    MalformedStatusLine(String),
    #[error("HTTP header line exceeded {max} bytes")]
    HeaderLineTooLong { max: usize },
    #[error("Too many HTTP response headers (max {max})")]
    TooManyHeaders { max: usize },
    #[error("Invalid chunk length '{raw}'")]
    InvalidChunkLength { raw: String },
    #[error("HTTP response body exceeded limit of {limit} bytes")]
    BodyTooLarge { limit: usize },
    #[error("Invalid JSON response: {0}")]
    InvalidJson(#[from] serde_json::Error),
    #[error("Invalid HTTP request {field}: {reason}")]
    InvalidRequest {
        field: &'static str,
        reason: &'static str,
    },
}

pub(crate) fn validate_request_parts(
    method: &str,
    host: &str,
    path: &str,
    token: Option<&str>,
) -> Result<(), HttpClientError> {
    if method.is_empty()
        || !method
            .bytes()
            .all(|b| b.is_ascii_alphabetic() || matches!(b, b'-' | b'_'))
    {
        return Err(HttpClientError::InvalidRequest {
            field: "method",
            reason: "must be a valid HTTP method token",
        });
    }
    if !crate::sys::config::is_valid_host(host) {
        return Err(HttpClientError::InvalidRequest {
            field: "host",
            reason: "must be a valid IP address or RFC-1123 hostname without control characters",
        });
    }
    if !path.starts_with('/') || path.bytes().any(|b| b <= 0x20 || b == 0x7f) {
        return Err(HttpClientError::InvalidRequest {
            field: "path",
            reason: "must start with '/' and contain no whitespace or control characters",
        });
    }
    if let Some(tok) = token {
        if tok.bytes().any(|b| b < 0x20 || b == 0x7f) {
            return Err(HttpClientError::InvalidRequest {
                field: "token",
                reason: "must not contain CR, LF, NUL, or other control characters",
            });
        }
    }
    Ok(())
}

#[derive(Debug)]
pub struct HttpResponse {
    pub status: u16,
    pub body: Vec<u8>,
}

impl HttpResponse {
    pub fn json(&self) -> Result<Value, HttpClientError> {
        Ok(serde_json::from_slice(&self.body)?)
    }
}

fn read_line_bounded(
    reader: &mut impl BufRead,
    max_len: usize,
    context: &'static str,
) -> Result<Option<String>, HttpClientError> {
    let mut buf = Vec::new();
    let mut total = 0usize;
    loop {
        let available = reader
            .fill_buf()
            .map_err(|source| HttpClientError::Io { context, source })?;
        if available.is_empty() {
            if buf.is_empty() {
                return Ok(None);
            }
            return Ok(Some(String::from_utf8_lossy(&buf).into_owned()));
        }
        if let Some(pos) = available.iter().position(|&b| b == b'\n') {
            let take = pos + 1;
            total += take;
            if total > max_len {
                return Err(HttpClientError::HeaderLineTooLong { max: max_len });
            }
            buf.extend_from_slice(&available[..take]);
            reader.consume(take);
            return Ok(Some(String::from_utf8_lossy(&buf).into_owned()));
        }
        let n = available.len();
        total += n;
        if total > max_len {
            return Err(HttpClientError::HeaderLineTooLong { max: max_len });
        }
        buf.extend_from_slice(available);
        reader.consume(n);
    }
}

#[allow(clippy::too_many_lines)] // Chunked and Content-Length HTTP/1.1 body reader with size caps.
fn read_response_body(
    reader: &mut impl BufRead,
    headers: &HashMap<String, String>,
    max_body_bytes: usize,
) -> Result<Vec<u8>, HttpClientError> {
    let mut out = Vec::new();
    let is_chunked = headers
        .get("transfer-encoding")
        .map(|v| v.to_ascii_lowercase().contains("chunked"))
        .unwrap_or(false);
    if is_chunked {
        loop {
            let Some(size_line) =
                read_line_bounded(reader, MAX_HEADER_LINE_BYTES, "Read chunk size failed")?
            else {
                return Err(HttpClientError::Io {
                    context: "Unexpected EOF reading chunk size",
                    source: std::io::Error::new(
                        std::io::ErrorKind::UnexpectedEof,
                        "unexpected EOF",
                    ),
                });
            };
            let hex = size_line.trim().split(';').next().unwrap_or("").trim();
            let chunk_len = usize::from_str_radix(hex, 16).map_err(|_| {
                HttpClientError::InvalidChunkLength {
                    raw: hex.to_string(),
                }
            })?;
            if chunk_len == 0 {
                break;
            }
            let new_total =
                out.len()
                    .checked_add(chunk_len)
                    .ok_or(HttpClientError::BodyTooLarge {
                        limit: max_body_bytes,
                    })?;
            if new_total > max_body_bytes {
                return Err(HttpClientError::BodyTooLarge {
                    limit: max_body_bytes,
                });
            }
            // Read incrementally via `take` instead of pre-allocating `chunk_len` bytes upfront.
            let read = reader
                .take(chunk_len as u64)
                .read_to_end(&mut out)
                .map_err(|source| HttpClientError::Io {
                    context: "Read chunk payload failed",
                    source,
                })?;
            if read < chunk_len {
                return Err(HttpClientError::Io {
                    context: "Read chunk payload failed",
                    source: std::io::Error::new(
                        std::io::ErrorKind::UnexpectedEof,
                        format!("expected {chunk_len} chunk bytes, got {read}"),
                    ),
                });
            }
            // Consume and validate trailing chunk line terminator (`\r\n` or `\n`).
            let delim =
                read_line_bounded(reader, MAX_HEADER_LINE_BYTES, "Read chunk delimiter failed")?;
            match delim.as_deref() {
                Some("\r\n" | "\n") => {}
                None => {
                    return Err(HttpClientError::Io {
                        context: "Unexpected EOF reading chunk delimiter",
                        source: std::io::Error::new(
                            std::io::ErrorKind::UnexpectedEof,
                            "unexpected EOF after chunk payload",
                        ),
                    });
                }
                Some(_) => {
                    return Err(HttpClientError::Io {
                        context: "Malformed chunk delimiter",
                        source: std::io::Error::new(
                            std::io::ErrorKind::InvalidData,
                            "expected CRLF or LF after chunk payload",
                        ),
                    });
                }
            }
        }
    } else if let Some(len) = headers
        .get("content-length")
        .and_then(|s| s.parse::<usize>().ok())
    {
        if len > max_body_bytes {
            return Err(HttpClientError::BodyTooLarge {
                limit: max_body_bytes,
            });
        }
        // Read incrementally via `take` instead of pre-allocating `len` bytes from an untrusted header.
        let mut limited = reader.take(len as u64);
        let read = limited
            .read_to_end(&mut out)
            .map_err(|source| HttpClientError::Io {
                context: "Read body failed",
                source,
            })?;
        if read < len {
            return Err(HttpClientError::Io {
                context: "Read body failed",
                source: std::io::Error::new(
                    std::io::ErrorKind::UnexpectedEof,
                    format!("expected {len} bytes, got {read}"),
                ),
            });
        }
    } else {
        let cap = (max_body_bytes as u64).saturating_add(1);
        reader
            .take(cap)
            .read_to_end(&mut out)
            .map_err(|source| HttpClientError::Io {
                context: "Read body to EOF failed",
                source,
            })?;
        if out.len() > max_body_bytes {
            return Err(HttpClientError::BodyTooLarge {
                limit: max_body_bytes,
            });
        }
    }
    Ok(out)
}

pub fn http_request(
    method: &str,
    host: &str,
    port: u16,
    path: &str,
    token: Option<&str>,
    body: Option<&[u8]>,
    timeout: Duration,
) -> Result<HttpResponse, HttpClientError> {
    http_request_with_limit(
        method,
        host,
        port,
        path,
        token,
        body,
        timeout,
        MAX_RESPONSE_BODY_BYTES,
    )
}

pub(crate) fn format_http_request_head(
    method: &str,
    host: &str,
    port: u16,
    path: &str,
    token: Option<&str>,
    body_len: Option<usize>,
) -> Result<String, HttpClientError> {
    validate_request_parts(method, host, path, token)?;
    let host_port = format_host_port(host, port);
    let mut req = format!(
        "{method} {path} HTTP/1.1\r\nHost: {host_port}\r\nAccept: application/json\r\nConnection: close\r\n"
    );
    if let Some(tok) = token.filter(|t| !t.is_empty()) {
        req.push_str(&format!("Authorization: Bearer {tok}\r\n"));
    }
    if let Some(len) = body_len {
        req.push_str("Content-Type: application/json\r\n");
        req.push_str(&format!("Content-Length: {len}\r\n"));
    }
    req.push_str("\r\n");
    Ok(req)
}

pub(crate) fn connect_tcp(
    host_port: &str,
    timeout: Duration,
) -> Result<TcpStream, HttpClientError> {
    let addrs: Vec<_> = host_port
        .to_socket_addrs()
        .map_err(|source| HttpClientError::Resolve {
            host_port: host_port.to_string(),
            source,
        })?
        .collect();
    if addrs.is_empty() {
        return Err(HttpClientError::NoAddress {
            host_port: host_port.to_string(),
        });
    }

    let mut last_err = None;
    let mut connected = None;
    for addr in addrs {
        match TcpStream::connect_timeout(&addr, timeout) {
            Ok(s) => {
                connected = Some(s);
                break;
            }
            Err(err) => last_err = Some(err),
        }
    }
    let stream = match connected {
        Some(s) => s,
        None => {
            return Err(HttpClientError::Connect {
                host_port: host_port.to_string(),
                source: last_err.unwrap_or_else(|| {
                    std::io::Error::new(std::io::ErrorKind::NotConnected, "connect failed")
                }),
            });
        }
    };

    let _ = stream.set_read_timeout(Some(timeout));
    let _ = stream.set_write_timeout(Some(timeout));
    Ok(stream)
}

#[allow(clippy::too_many_arguments)]
fn http_request_with_limit(
    method: &str,
    host: &str,
    port: u16,
    path: &str,
    token: Option<&str>,
    body: Option<&[u8]>,
    timeout: Duration,
    max_body_bytes: usize,
) -> Result<HttpResponse, HttpClientError> {
    let req = format_http_request_head(method, host, port, path, token, body.map(|b| b.len()))?;
    let host_port = format_host_port(host, port);
    let mut stream = connect_tcp(&host_port, timeout)?;

    stream
        .write_all(req.as_bytes())
        .map_err(|source| HttpClientError::Io {
            context: "Write request headers failed",
            source,
        })?;
    if let Some(b) = body {
        stream.write_all(b).map_err(|source| HttpClientError::Io {
            context: "Write request body failed",
            source,
        })?;
    }
    let _ = stream.flush();

    let mut reader = BufReader::new(stream);
    parse_http_response(&mut reader, max_body_bytes)
}

pub(crate) fn parse_http_response(
    reader: &mut impl BufRead,
    max_body_bytes: usize,
) -> Result<HttpResponse, HttpClientError> {
    let Some(status_line) =
        read_line_bounded(reader, MAX_HEADER_LINE_BYTES, "Read status line failed")?
    else {
        return Err(HttpClientError::EmptyResponse);
    };
    let status: u16 = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse().ok())
        .ok_or_else(|| HttpClientError::MalformedStatusLine(status_line.trim().to_string()))?;

    let mut headers: HashMap<String, String> = HashMap::new();
    let mut header_count = 0usize;
    while let Some(line) = read_line_bounded(reader, MAX_HEADER_LINE_BYTES, "Read headers failed")?
    {
        if line == "\r\n" || line == "\n" {
            break;
        }
        header_count += 1;
        if header_count > MAX_HEADER_COUNT {
            return Err(HttpClientError::TooManyHeaders {
                max: MAX_HEADER_COUNT,
            });
        }
        if let Some((k, v)) = line.split_once(':') {
            headers.insert(k.trim().to_ascii_lowercase(), v.trim().to_string());
        }
    }

    let out = read_response_body(reader, &headers, max_body_bytes)?;
    Ok(HttpResponse { status, body: out })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpListener;
    use std::thread;

    fn serve_once(raw_response: Vec<u8>) -> u16 {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        thread::spawn(move || {
            if let Ok((mut stream, _)) = listener.accept() {
                let mut req_buf = [0u8; 1024];
                let _ = stream.read(&mut req_buf);
                let _ = stream.write_all(&raw_response);
                let _ = stream.flush();
            }
        });
        port
    }

    #[test]
    fn rejects_oversized_content_length_without_allocating() {
        let port =
            serve_once(b"HTTP/1.1 200 OK\r\nContent-Length: 999999999999\r\n\r\nhi".to_vec());
        let err = http_request_with_limit(
            "GET",
            "127.0.0.1",
            port,
            "/",
            None,
            None,
            Duration::from_secs(2),
            1024,
        )
        .unwrap_err();
        assert!(matches!(err, HttpClientError::BodyTooLarge { limit: 1024 }));
    }

    #[test]
    fn rejects_oversized_chunked_body() {
        let port = serve_once(
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n10\r\n0123456789abcdef\r\n0\r\n\r\n"
                .to_vec(),
        );
        let err = http_request_with_limit(
            "GET",
            "127.0.0.1",
            port,
            "/",
            None,
            None,
            Duration::from_secs(2),
            8,
        )
        .unwrap_err();
        assert!(matches!(err, HttpClientError::BodyTooLarge { limit: 8 }));
    }

    #[test]
    fn rejects_oversized_eof_body() {
        let port = serve_once(b"HTTP/1.1 200 OK\r\n\r\n0123456789abcdef".to_vec());
        let err = http_request_with_limit(
            "GET",
            "127.0.0.1",
            port,
            "/",
            None,
            None,
            Duration::from_secs(2),
            8,
        )
        .unwrap_err();
        assert!(matches!(err, HttpClientError::BodyTooLarge { limit: 8 }));
    }

    #[test]
    fn decodes_chunked_body_with_lf_or_crlf_delimiters() {
        let port = serve_once(
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\nhello\n6\r\n world\r\n0\r\n\r\n"
                .to_vec(),
        );
        let resp = http_request_with_limit(
            "GET",
            "127.0.0.1",
            port,
            "/",
            None,
            None,
            Duration::from_secs(2),
            1024,
        )
        .unwrap();
        assert_eq!(resp.status, 200);
        assert_eq!(resp.body, b"hello world");
    }

    #[test]
    fn rejects_truncated_chunked_payload_without_full_preallocation() {
        // Claims a 1 MiB chunk (within 32 MiB limit) but closes after 5 bytes.
        let port = serve_once(
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n100000\r\nhello".to_vec(),
        );
        let err = http_request_with_limit(
            "GET",
            "127.0.0.1",
            port,
            "/",
            None,
            None,
            Duration::from_secs(2),
            MAX_RESPONSE_BODY_BYTES,
        )
        .unwrap_err();
        assert!(
            matches!(
                err,
                HttpClientError::Io { ref source, .. }
                    if source.kind() == std::io::ErrorKind::UnexpectedEof
            ),
            "expected UnexpectedEof, got {err:?}"
        );
    }

    #[test]
    fn rejects_malformed_or_missing_chunk_delimiter() {
        let mut bad_delim = std::io::Cursor::new(
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhelloGARBAGE\r\n0\r\n\r\n",
        );
        let err = parse_http_response(&mut bad_delim, 1024).unwrap_err();
        assert!(
            matches!(
                err,
                HttpClientError::Io { ref source, .. }
                    if source.kind() == std::io::ErrorKind::InvalidData
            ),
            "expected InvalidData, got {err:?}"
        );

        let mut eof_delim = std::io::Cursor::new(
            b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello",
        );
        let err = parse_http_response(&mut eof_delim, 1024).unwrap_err();
        assert!(
            matches!(
                err,
                HttpClientError::Io { ref source, .. }
                    if source.kind() == std::io::ErrorKind::UnexpectedEof
            ),
            "expected UnexpectedEof, got {err:?}"
        );
    }

    #[test]
    fn rejects_crlf_and_nul_in_host_path_method_and_token() {
        let timeout = Duration::from_secs(1);

        for bad_host in [
            "127.0.0.1\r\nX-Injected: 1",
            "127.0.0.1\nEvil: 1",
            "127.0.0.1\0",
            "127.0.0.1 extra",
        ] {
            let err =
                http_request("GET", bad_host, 7501, "/api/info", None, None, timeout).unwrap_err();
            assert!(
                matches!(err, HttpClientError::InvalidRequest { field: "host", .. }),
                "expected InvalidRequest(host) for {bad_host:?}, got {err:?}"
            );
        }

        for bad_path in [
            "/api/info HTTP/1.1\r\nX-Injected: 1",
            "/api/info\nEvil: 1",
            "/api/info\0",
            "/api/with space",
            "no-leading-slash",
        ] {
            let err =
                http_request("GET", "127.0.0.1", 7501, bad_path, None, None, timeout).unwrap_err();
            assert!(
                matches!(err, HttpClientError::InvalidRequest { field: "path", .. }),
                "expected InvalidRequest(path) for {bad_path:?}, got {err:?}"
            );
        }

        for bad_token in ["tok\r\nX-Evil: 1", "tok\nnext", "tok\0null"] {
            let err = http_request(
                "GET",
                "127.0.0.1",
                7501,
                "/api/info",
                Some(bad_token),
                None,
                timeout,
            )
            .unwrap_err();
            assert!(
                matches!(err, HttpClientError::InvalidRequest { field: "token", .. }),
                "expected InvalidRequest(token) for {bad_token:?}, got {err:?}"
            );
        }

        let err = http_request(
            "GET\r\nX-Evil: 1",
            "127.0.0.1",
            7501,
            "/api/info",
            None,
            None,
            timeout,
        )
        .unwrap_err();
        assert!(matches!(
            err,
            HttpClientError::InvalidRequest {
                field: "method",
                ..
            }
        ));
    }
}
