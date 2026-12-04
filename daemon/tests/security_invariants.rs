//! Exhaustive router-wide HTTP and WebSocket security invariant tests (#210, #213, #346).
//!
//! Spins up a real scratch `agentsterm-daemon` on an ephemeral localhost port with an isolated
//! temporary `HOME`/`AGENTSTERM_HOME` and sweeps every registered REST and WebSocket route:
//! - Browser `Origin` and `Sec-Fetch-Site: cross-site|same-site` headers always return `403`
//!   (both authenticated and unauthenticated, and even on unknown fallback paths).
//! - Every registered REST and WS endpoint requires `Authorization: Bearer <token>` and rejects
//!   missing auth, wrong tokens, and `?token=<valid>` query-param auth with `401`.
//! - Every JSON `POST`/`PATCH`/`PUT` route rejects `Content-Type: text/plain`,
//!   `application/x-www-form-urlencoded`, `multipart/form-data`, duplicate `Content-Type` headers,
//!   and (for body-bearing JSON routes) missing `Content-Type` on non-empty bodies with `415`.
//! - A route-inventory check against `daemon/src/server/mod.rs::build_router` fails immediately if
//!   any new route is added to the router without being added to this security sweep.

mod common;

use serde_json::{json, Value};
use std::collections::BTreeSet;
use std::fs;
use std::io::{BufRead, BufReader, Read, Write};
use std::net::{TcpListener, TcpStream};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::thread;
use std::time::Duration;

fn bin_path() -> PathBuf {
    PathBuf::from(env!("CARGO_BIN_EXE_agentsterm-daemon"))
}

fn free_port() -> u16 {
    TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port()
}

fn make_temp_dir(prefix: &str) -> PathBuf {
    let dir = std::env::temp_dir().join(format!(
        "{prefix}-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    fs::create_dir_all(&dir).unwrap();
    dir
}

struct ScratchDaemon {
    child: Child,
    port: u16,
    token: String,
    home: PathBuf,
}

impl ScratchDaemon {
    fn start(prefix: &str) -> Self {
        let home = make_temp_dir(prefix);
        let app_home = home.join(".agents-term");
        common::stub_gh(&home);
        let port = free_port();
        let trace_args = common::trace_args();
        let trace_args: Vec<&str> = trace_args.iter().filter_map(|a| a.to_str()).collect();

        let mut cmd = Command::new(bin_path());
        cmd.args(["serve", "--host", "127.0.0.1", "--port", &port.to_string()])
            .args(&trace_args)
            .env("HOME", &home)
            .env("AGENTSTERM_HOME", &app_home)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        let mut child = cmd.spawn().expect("spawn scratch daemon");
        let stdout = child.stdout.take().unwrap();
        let mut reader = BufReader::new(stdout);
        let mut line = String::new();
        reader.read_line(&mut line).unwrap();
        assert!(
            line.contains("listening on http://127.0.0.1"),
            "unexpected daemon startup line: {line}"
        );

        let cfg: Value =
            serde_json::from_str(&fs::read_to_string(app_home.join("config.json")).unwrap())
                .unwrap();
        let token = cfg["token"].as_str().unwrap().to_string();

        thread::spawn(move || {
            let mut sink = String::new();
            let _ = reader.read_to_string(&mut sink);
        });

        Self {
            child,
            port,
            token,
            home,
        }
    }

    fn raw_request(
        &self,
        method: &str,
        path: &str,
        headers: &[(&str, &str)],
        body: &[u8],
    ) -> (u16, String) {
        let mut stream = TcpStream::connect(format!("127.0.0.1:{}", self.port)).unwrap();
        stream
            .set_read_timeout(Some(Duration::from_secs(15)))
            .unwrap();
        let has_connection = headers
            .iter()
            .any(|(k, _)| k.eq_ignore_ascii_case("connection"));
        let mut req = format!(
            "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n",
            self.port
        );
        if !has_connection {
            req.push_str("Connection: close\r\n");
        }
        for (name, value) in headers {
            req.push_str(&format!("{name}: {value}\r\n"));
        }
        if !body.is_empty() {
            req.push_str(&format!("Content-Length: {}\r\n", body.len()));
        }
        req.push_str("\r\n");
        stream.write_all(req.as_bytes()).unwrap();
        if !body.is_empty() {
            stream.write_all(body).unwrap();
        }
        let mut reader = BufReader::new(stream);
        let mut head = String::new();
        let mut content_length: Option<usize> = None;
        loop {
            let mut line = String::new();
            let n = reader.read_line(&mut line).unwrap_or(0);
            if n == 0 {
                break;
            }
            if let Some((k, v)) = line.split_once(':') {
                if k.trim().eq_ignore_ascii_case("content-length") {
                    content_length = v.trim().parse::<usize>().ok();
                }
            }
            head.push_str(&line);
            if line == "\r\n" || line == "\n" {
                break;
            }
        }
        let status_line = head.lines().next().unwrap_or("");
        let status = status_line
            .split_whitespace()
            .nth(1)
            .and_then(|s| s.parse::<u16>().ok())
            .unwrap_or_else(|| panic!("invalid HTTP response for {method} {path}: {head:?}"));
        let mut body_bytes = Vec::new();
        if let Some(len) = content_length {
            body_bytes.resize(len, 0);
            let _ = reader.read_exact(&mut body_bytes);
        } else if !has_connection {
            let _ = reader.read_to_end(&mut body_bytes);
        }
        let body_str = String::from_utf8_lossy(&body_bytes).into_owned();
        (status, body_str)
    }

    fn json_api(&self, method: &str, path: &str, body: Option<Value>) -> (u16, Value) {
        let auth = format!("Bearer {}", self.token);
        let payload = body.map(|b| b.to_string()).unwrap_or_default();
        let mut hdrs = vec![("Authorization", auth.as_str())];
        if !payload.is_empty() {
            hdrs.push(("Content-Type", "application/json"));
        }
        let (status, body_str) = self.raw_request(method, path, &hdrs, payload.as_bytes());
        let parsed = serde_json::from_str(&body_str).unwrap_or_else(|_| json!({ "raw": body_str }));
        (status, parsed)
    }
}

impl Drop for ScratchDaemon {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
        let _ = fs::remove_dir_all(&self.home);
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum RouteKind {
    ReadOrDelete,
    WebSocket,
    JsonWithBody,
    JsonNoBody,
    BinaryImageUpload,
}

#[derive(Clone, Copy, Debug)]
struct RouteSpec {
    method: &'static str,
    pattern: &'static str,
    kind: RouteKind,
}

/// Complete inventory of every route registered in `daemon/src/server/mod.rs::build_router`.
const ALL_ROUTES: &[RouteSpec] = &[
    RouteSpec {
        method: "GET",
        pattern: "/ws",
        kind: RouteKind::WebSocket,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/info",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/daemon/update",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/daemon/update",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/daemon/update",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/daemon/rollback",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/agents/{agent}/models",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/agents/{agent}/usage",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/fs",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/debug/dumps",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/debug/dumps",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/debug/trace",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/debug/trace",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/app/status",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/app/command",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/closed",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/closed/{id}/revive",
        kind: RouteKind::JsonNoBody,
    },
    RouteSpec {
        method: "PATCH",
        pattern: "/api/tabs/{id}",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/tabs/{id}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/messages",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/messages",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/messages/{message}/tools/{tool}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/attachments",
        kind: RouteKind::BinaryImageUpload,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/attachments/{attachment}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/artifacts",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/artifacts",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/artifacts/{artifact}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "PUT",
        pattern: "/api/tabs/{id}/artifacts/{artifact}",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/artifacts/{artifact}/content",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/artifacts/{artifact}/publish-gist",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/tabs/{id}/queue/{item}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/interrupt",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/sign-in",
        kind: RouteKind::JsonNoBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/stdin",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/pty",
        kind: RouteKind::WebSocket,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/read",
        kind: RouteKind::JsonNoBody,
    },
];

fn extract_router_routes_from_server_source() -> BTreeSet<(String, String)> {
    let src = include_str!("../src/server/mod.rs");
    let start = src
        .find("fn build_router(")
        .expect("build_router function not found in server.rs");
    let rest = &src[start..];
    let end = rest
        .find(".fallback(")
        .expect(".fallback( not found in build_router");
    let router_body = &rest[..end];

    let mut routes = BTreeSet::new();
    let mut cursor = 0usize;
    while let Some(rel) = router_body[cursor..].find(".route(") {
        let call_start = cursor + rel + ".route(".len();
        // Match balanced parentheses for this `.route(...)` call.
        let mut depth = 1usize;
        let mut call_end = call_start;
        for (i, ch) in router_body[call_start..].char_indices() {
            match ch {
                '(' => depth += 1,
                ')' => {
                    depth -= 1;
                    if depth == 0 {
                        call_end = call_start + i;
                        break;
                    }
                }
                _ => {}
            }
        }
        assert_eq!(depth, 0, "unterminated .route(...) call in build_router");
        let call_inner = &router_body[call_start..call_end];
        let (path_expr, handler_expr) = call_inner
            .split_once(',')
            .expect(".route(...) must have path and handler");
        let path_trimmed = path_expr.trim();
        let path = if path_trimmed == "TRACE_ROUTE" {
            "/api/debug/trace".to_string()
        } else {
            path_trimmed
                .strip_prefix('"')
                .and_then(|s| s.strip_suffix('"'))
                .unwrap_or_else(|| panic!("unsupported route path expression: {path_trimmed}"))
                .to_string()
        };

        for (method, needles) in [
            ("GET", ["get(", ".get("]),
            ("POST", ["post(", ".post("]),
            ("PATCH", ["patch(", ".patch("]),
            ("PUT", ["put(", ".put("]),
            ("DELETE", ["delete(", ".delete("]),
        ] {
            if needles.iter().any(|needle| handler_expr.contains(needle)) {
                routes.insert((method.to_string(), path.clone()));
            }
        }

        cursor = call_end + 1;
    }
    routes
}

fn materialize_path(
    spec: &RouteSpec,
    agent_tab_id: &str,
    pty_tab_id: &str,
    closed_tab_id: &str,
    artifact_id: &str,
) -> String {
    let tab_id = if spec.pattern == "/api/tabs/{id}/pty" {
        pty_tab_id
    } else if spec.pattern == "/api/tabs/closed/{id}/revive" {
        closed_tab_id
    } else {
        agent_tab_id
    };
    spec.pattern
        .replace("{agent}", "claude")
        .replace("{id}", tab_id)
        .replace("{message}", "msg_missing")
        .replace("{tool}", "tool_missing")
        .replace("{attachment}", "att_01234567")
        .replace("{artifact}", artifact_id)
        .replace("{item}", "q_missing")
}

#[test]
fn route_security_sweep_covers_every_route_in_build_router() {
    let from_source = extract_router_routes_from_server_source();
    let from_table: BTreeSet<(String, String)> = ALL_ROUTES
        .iter()
        .map(|r| (r.method.to_string(), r.pattern.to_string()))
        .collect();

    assert_eq!(
        from_source, from_table,
        "ALL_ROUTES in security_invariants.rs is out of sync with server.rs::build_router! \
         Every new HTTP/WS route must be covered by the router-wide security sweep."
    );
}

#[test]
fn router_wide_origin_auth_and_content_type_security_invariants() {
    let daemon = ScratchDaemon::start("agentsterm-sec-invariants");

    // Seed real resources so mutating routes reach their auth & Content-Type checks rather than
    // short-circuiting on 404.
    let (st, agent_tab_resp) = daemon.json_api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "title": "Security Sweep Agent" })),
    );
    assert_eq!(st, 200, "create agent tab failed: {agent_tab_resp}");
    let agent_tab_id = agent_tab_resp["tab"]["id"].as_str().unwrap().to_string();

    let (st, pty_tab_resp) = daemon.json_api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "pty", "title": "Security Sweep PTY" })),
    );
    assert_eq!(st, 200, "create pty tab failed: {pty_tab_resp}");
    let pty_tab_id = pty_tab_resp["tab"]["id"].as_str().unwrap().to_string();

    let (st, to_close_resp) = daemon.json_api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "title": "Security Sweep Closed" })),
    );
    assert_eq!(st, 200, "create tab to close failed: {to_close_resp}");
    let closed_tab_id = to_close_resp["tab"]["id"].as_str().unwrap().to_string();
    let (st, _) = daemon.json_api("DELETE", &format!("/api/tabs/{closed_tab_id}"), None);
    assert_eq!(st, 200, "delete tab to close failed");

    let (st, art_resp) = daemon.json_api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/artifacts"),
        Some(json!({ "title": "SecTest", "html": "<html><body>hi</body></html>" })),
    );
    assert_eq!(st, 200, "create artifact failed: {art_resp}");
    let artifact_id = art_resp["artifact"]["id"].as_str().unwrap().to_string();

    let bearer = format!("Bearer {}", daemon.token);
    let ws_upgrade_headers: &[(&str, &str)] = &[
        ("Upgrade", "websocket"),
        ("Connection", "Upgrade"),
        ("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ=="),
        ("Sec-WebSocket-Version", "13"),
    ];

    // 1. Browser Origin & Sec-Fetch-Site rejection (HTTP 403) across EVERY route + fallback,
    //    both authenticated and unauthenticated.
    for spec in ALL_ROUTES {
        let path = materialize_path(
            spec,
            &agent_tab_id,
            &pty_tab_id,
            &closed_tab_id,
            &artifact_id,
        );
        let mut base_headers: Vec<(&str, &str)> = Vec::new();
        if spec.kind == RouteKind::WebSocket {
            base_headers.extend_from_slice(ws_upgrade_headers);
        }

        for (with_auth, sec_hdr) in [
            (true, ("Origin", "https://evil.example")),
            (false, ("Origin", "http://localhost:3000")),
            (true, ("Origin", "null")),
            (true, ("Sec-Fetch-Site", "cross-site")),
            (false, ("Sec-Fetch-Site", "same-site")),
        ] {
            let mut hdrs = base_headers.clone();
            if with_auth {
                hdrs.push(("Authorization", bearer.as_str()));
            }
            hdrs.push(sec_hdr);
            let (code, body) = daemon.raw_request(spec.method, &path, &hdrs, b"");
            assert_eq!(
                code, 403,
                "expected 403 for {} {} with {:?} (auth={}), got {} body={:?}",
                spec.method, path, sec_hdr, with_auth, code, body
            );
        }
    }

    // Fallback (unknown endpoint) must also enforce browser Origin / Sec-Fetch-Site 403.
    for (method, path) in [
        ("GET", "/api/does-not-exist"),
        ("POST", "/api/does-not-exist"),
    ] {
        let (code, _) =
            daemon.raw_request(method, path, &[("Origin", "https://evil.example")], b"");
        assert_eq!(
            code, 403,
            "fallback {method} {path} must reject Origin with 403"
        );
        let (code, _) = daemon.raw_request(method, path, &[("Sec-Fetch-Site", "cross-site")], b"");
        assert_eq!(
            code, 403,
            "fallback {method} {path} must reject Sec-Fetch-Site: cross-site with 403"
        );
    }

    // 2. Bearer auth & query-param ?token= rejection (HTTP 401) across EVERY registered route
    //    (REST and WebSocket).
    for spec in ALL_ROUTES {
        let path = materialize_path(
            spec,
            &agent_tab_id,
            &pty_tab_id,
            &closed_tab_id,
            &artifact_id,
        );
        let query_token_path = format!("{path}?token={}", daemon.token);
        let mut base_headers: Vec<(&str, &str)> = Vec::new();
        if spec.kind == RouteKind::WebSocket {
            base_headers.extend_from_slice(ws_upgrade_headers);
        }

        // Missing Authorization header -> 401
        let (code, body) = daemon.raw_request(spec.method, &path, &base_headers, b"");
        assert_eq!(
            code, 401,
            "missing auth on {} {} must return 401, got {} body={:?}",
            spec.method, path, code, body
        );

        // Query-string ?token=<valid_token> without Authorization header -> 401 (#213)
        let (code, body) = daemon.raw_request(spec.method, &query_token_path, &base_headers, b"");
        assert_eq!(
            code, 401,
            "query ?token= on {} {} must return 401, got {} body={:?}",
            spec.method, path, code, body
        );

        // Wrong Bearer token -> 401
        let mut wrong_hdrs = base_headers.clone();
        wrong_hdrs.push(("Authorization", "Bearer invalid-token-value"));
        let (code, body) = daemon.raw_request(spec.method, &path, &wrong_hdrs, b"");
        assert_eq!(
            code, 401,
            "wrong bearer token on {} {} must return 401, got {} body={:?}",
            spec.method, path, code, body
        );

        // Missing "Bearer " prefix (raw valid token) -> 401
        let mut raw_tok_hdrs = base_headers.clone();
        raw_tok_hdrs.push(("Authorization", daemon.token.as_str()));
        let (code, body) = daemon.raw_request(spec.method, &path, &raw_tok_hdrs, b"");
        assert_eq!(
            code, 401,
            "unprefixed token on {} {} must return 401, got {} body={:?}",
            spec.method, path, code, body
        );
    }

    // 3. JSON Content-Type enforcement (HTTP 415) across EVERY POST/PATCH/PUT route.
    for spec in ALL_ROUTES {
        let path = materialize_path(
            spec,
            &agent_tab_id,
            &pty_tab_id,
            &closed_tab_id,
            &artifact_id,
        );
        match spec.kind {
            RouteKind::JsonWithBody | RouteKind::JsonNoBody => {
                for bad_ct in [
                    "text/plain",
                    "text/plain; charset=utf-8",
                    "application/x-www-form-urlencoded",
                    "multipart/form-data; boundary=---sec",
                ] {
                    let (code, body) = daemon.raw_request(
                        spec.method,
                        &path,
                        &[("Authorization", bearer.as_str()), ("Content-Type", bad_ct)],
                        br#"{"text":"hi"}"#,
                    );
                    assert_eq!(
                        code, 415,
                        "expected 415 for {} {} with Content-Type: {}, got {} body={:?}",
                        spec.method, path, bad_ct, code, body
                    );
                }

                // Duplicate Content-Type header smuggling -> 415
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &path,
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "application/json"),
                        ("Content-Type", "text/plain"),
                    ],
                    br#"{"text":"hi"}"#,
                );
                assert_eq!(
                    code, 415,
                    "duplicate Content-Type on {} {} must return 415, got {} body={:?}",
                    spec.method, path, code, body
                );

                // Non-empty body with NO Content-Type header -> 415 on every body-bearing JSON route.
                if spec.kind == RouteKind::JsonWithBody {
                    let (code, body) = daemon.raw_request(
                        spec.method,
                        &path,
                        &[("Authorization", bearer.as_str())],
                        br#"{"text":"hi"}"#,
                    );
                    assert_eq!(
                        code, 415,
                        "missing Content-Type with non-empty body on {} {} must return 415, got {} body={:?}",
                        spec.method, path, code, body
                    );
                }
            }
            RouteKind::BinaryImageUpload => {
                // Non-image text payload on attachment upload must also return 415.
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &path,
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "text/plain"),
                    ],
                    b"not-an-image",
                );
                assert_eq!(
                    code, 415,
                    "non-image payload on {} {} must return 415, got {} body={:?}",
                    spec.method, path, code, body
                );
            }
            RouteKind::ReadOrDelete | RouteKind::WebSocket => {}
        }
    }

    // Verify none of the rejected requests mutated state (still exactly 2 open tabs, 1 closed tab).
    let (st, tabs_resp) = daemon.json_api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert_eq!(tabs_resp["tabs"].as_array().unwrap().len(), 2);
    let (st, closed_resp) = daemon.json_api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    assert_eq!(closed_resp["closedTabs"].as_array().unwrap().len(), 1);
}

#[test]
fn cli_refuses_no_auth_flag() {
    let home = make_temp_dir("agentsterm-no-auth-check");
    let out = Command::new(bin_path())
        .args(["serve", "--host", "127.0.0.1", "--port", "0", "--no-auth"])
        .env("HOME", &home)
        .env("AGENTSTERM_HOME", home.join(".agents-term"))
        .output()
        .expect("run daemon with --no-auth");
    let _ = fs::remove_dir_all(&home);
    assert!(
        !out.status.success(),
        "--no-auth must never be accepted by serve"
    );
}
