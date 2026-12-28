//! Exhaustive router-wide HTTP and WebSocket security invariant tests (#210, #213, #346).
#![allow(clippy::too_many_lines)]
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

use common::daemon::TestDaemon;
use common::{bin_path, make_temp_dir};
use serde_json::json;
use std::collections::BTreeSet;
use std::fs;
use std::process::Command;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum RouteKind {
    ReadOrDelete,
    WebSocket,
    JsonWithBody,
    JsonNoBody,
    BinaryAttachmentUpload,
    BinaryImageUpload,
    BinaryMediaStage,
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
        pattern: "/api/system/health",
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
        method: "POST",
        pattern: "/api/agents/{agent}/install",
        kind: RouteKind::JsonNoBody,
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
        pattern: "/api/desktop",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/desktop/start",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/desktop/stop",
        kind: RouteKind::JsonNoBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/desktop/stream",
        kind: RouteKind::WebSocket,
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
        method: "PATCH",
        pattern: "/api/tabs/{id}/messages/{message}",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/messages/{message}/edit",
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
        kind: RouteKind::BinaryAttachmentUpload,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/attachments/{attachment}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/tabs/{id}/image",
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
        method: "PATCH",
        pattern: "/api/tabs/{id}/queue/{item}",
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
    RouteSpec {
        method: "POST",
        pattern: "/api/tabs/{id}/notes",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/tabs/{id}/notes/{note}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/reminders",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/reminders",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/reminders/upcoming",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/reminders/conflicts",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/reminders/{id}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "PATCH",
        pattern: "/api/reminders/{id}",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/reminders/{id}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/reminders/{id}/ack",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/reminders/{id}/ack-handoff",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/reminders/{id}/media/image",
        kind: RouteKind::BinaryImageUpload,
    },
    RouteSpec {
        method: "POST",
        pattern: "/api/reminders/{id}/media/artifact",
        kind: RouteKind::JsonWithBody,
    },
    RouteSpec {
        method: "GET",
        pattern: "/api/reminders/{id}/media/{media}",
        kind: RouteKind::ReadOrDelete,
    },
    RouteSpec {
        method: "PUT",
        pattern: "/api/reminders/{id}/media/{media}",
        kind: RouteKind::BinaryMediaStage,
    },
    RouteSpec {
        method: "DELETE",
        pattern: "/api/reminders/{id}/media/{media}",
        kind: RouteKind::ReadOrDelete,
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
    reminder_id: &str,
) -> String {
    let id = if spec.pattern.starts_with("/api/reminders/") {
        reminder_id
    } else if spec.pattern == "/api/tabs/{id}/pty" {
        pty_tab_id
    } else if spec.pattern == "/api/tabs/closed/{id}/revive" {
        closed_tab_id
    } else {
        agent_tab_id
    };
    spec.pattern
        .replace("{agent}", "claude")
        .replace("{id}", id)
        .replace("{message}", "msg_missing")
        .replace("{tool}", "tool_missing")
        .replace("{attachment}", "att_01234567")
        .replace("{artifact}", artifact_id)
        .replace("{item}", "q_missing")
        .replace("{note}", reminder_id)
        .replace("{media}", "med_01234567")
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
    let daemon = TestDaemon::start_scratch("agentsterm-sec-invariants");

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

    let (st, rem_resp) = daemon.json_api(
        "POST",
        "/api/reminders",
        Some(json!({ "title": "Security Sweep Reminder" })),
    );
    assert_eq!(st, 200, "create reminder failed: {rem_resp}");
    let reminder_id = rem_resp["reminder"]["id"].as_str().unwrap().to_string();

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
            &reminder_id,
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
            &reminder_id,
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
            &reminder_id,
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
            RouteKind::BinaryAttachmentUpload => {
                // Empty payload must return 400.
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &path,
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "application/octet-stream"),
                    ],
                    b"",
                );
                assert_eq!(
                    code, 400,
                    "empty payload on {} {} must return 400, got {} body={:?}",
                    spec.method, path, code, body
                );

                // Path-traversal filename with non-image bytes claiming .png must be sanitized
                // inside the tab folder and must never be trusted as image/png.
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &format!("{path}?filename=..%2F..%2Fspoof.png"),
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "image/png"),
                    ],
                    b"not-really-a-png",
                );
                assert_eq!(
                    code, 200,
                    "file upload on {} {} must succeed, got {} body={:?}",
                    spec.method, path, code, body
                );
                let parsed: serde_json::Value = serde_json::from_str(&body).expect("json body");
                assert_eq!(parsed["attachment"]["name"].as_str(), Some("spoof.png"));
                assert_eq!(
                    parsed["attachment"]["mimeType"].as_str(),
                    Some("application/octet-stream")
                );
                let stored_path = parsed["attachment"]["path"].as_str().unwrap_or("");
                assert!(
                    stored_path.contains("/attachments/att_") && !stored_path.contains(".."),
                    "stored path must stay inside tab attachments folder: {stored_path}"
                );
            }
            RouteKind::BinaryImageUpload => {
                // Empty payload must return 400 and non-image bytes claiming image/png must return 415.
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &path,
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "application/octet-stream"),
                    ],
                    b"",
                );
                assert_eq!(
                    code, 400,
                    "empty image payload on {} {} must return 400, got {} body={:?}",
                    spec.method, path, code, body
                );
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &path,
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "image/png"),
                    ],
                    b"not-really-a-png",
                );
                assert_eq!(
                    code, 415,
                    "non-image payload on {} {} must return 415, got {} body={:?}",
                    spec.method, path, code, body
                );
            }
            RouteKind::BinaryMediaStage => {
                let (code, body) = daemon.raw_request(
                    spec.method,
                    &path,
                    &[
                        ("Authorization", bearer.as_str()),
                        ("Content-Type", "application/octet-stream"),
                    ],
                    b"",
                );
                assert_eq!(
                    code, 400,
                    "empty staged media payload on {} {} must return 400, got {} body={:?}",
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
fn inline_image_route_serves_real_images_supports_etag_and_blocks_non_images() {
    let daemon = TestDaemon::start_scratch("agentsterm-inline-image-route");
    let work_dir = make_temp_dir("agentsterm-inline-image-cwd");
    let png_bytes: &[u8] = &[
        0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 0x00, 0x00, 0x00, 0x0d, b'I', b'H', b'D',
        b'R', 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x08, 0x02, 0x00, 0x00, 0x00, 0x90,
        0x77, 0x53, 0xde,
    ];
    let img_dir = work_dir.join("screens");
    fs::create_dir_all(&img_dir).expect("create screens dir");
    let img_path = img_dir.join("theme.png");
    fs::write(&img_path, png_bytes).expect("write png");
    let secret_path = work_dir.join("secret.txt");
    fs::write(&secret_path, b"TOP_SECRET_DATA").expect("write secret");

    let (st, tab_resp) = daemon.json_api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "title": "Inline Image Tab",
            "cwd": work_dir.to_string_lossy(),
        })),
    );
    assert_eq!(st, 200, "create tab: {tab_resp}");
    let tab_id = tab_resp["tab"]["id"].as_str().unwrap().to_string();
    let bearer = format!("Bearer {}", daemon.token);

    // Relative path resolves against tab cwd and serves sniffed PNG with ETag + nosniff.
    let rel_url = format!("/api/tabs/{tab_id}/image?path=screens%2Ftheme.png");
    let (status, head, body) = daemon.api_raw("GET", &rel_url, Some(&daemon.token), None);
    assert_eq!(status, 200);
    assert_eq!(body, png_bytes);
    assert!(head.contains("content-type: image/png"), "head={head}");
    assert!(
        head.contains("x-content-type-options: nosniff"),
        "head={head}"
    );
    let etag = head
        .lines()
        .find_map(|line| line.strip_prefix("etag:"))
        .map(str::trim)
        .expect("ETag header must be present")
        .to_string();

    // Matching If-None-Match returns 304 with empty body.
    let (cached_code, cached_body) = daemon.raw_request(
        "GET",
        &rel_url,
        &[
            ("Authorization", bearer.as_str()),
            ("If-None-Match", etag.as_str()),
        ],
        b"",
    );
    assert_eq!(cached_code, 304);
    assert!(cached_body.is_empty());

    // Non-image file returns 415 and never leaks file contents.
    let secret_url = format!("/api/tabs/{tab_id}/image?path=secret.txt");
    let (code, body) = daemon.raw_request(
        "GET",
        &secret_url,
        &[("Authorization", bearer.as_str())],
        b"",
    );
    assert_eq!(code, 415);
    assert!(
        !body.contains("TOP_SECRET_DATA"),
        "non-image response must never leak file contents"
    );

    // Missing file returns 404; empty path returns 400.
    let (code, _) = daemon.raw_request(
        "GET",
        &format!("/api/tabs/{tab_id}/image?path=nope.png"),
        &[("Authorization", bearer.as_str())],
        b"",
    );
    assert_eq!(code, 404);
    let (code, _) = daemon.raw_request(
        "GET",
        &format!("/api/tabs/{tab_id}/image?path="),
        &[("Authorization", bearer.as_str())],
        b"",
    );
    assert_eq!(code, 400);

    let _ = fs::remove_dir_all(&work_dir);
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

#[test]
fn unauthenticated_and_origin_requests_never_trigger_gunzip() {
    use std::io::Write;
    let daemon = TestDaemon::start_scratch("agentsterm-auth-before-gunzip");
    let bearer = format!("Bearer {}", daemon.token);

    let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::fast());
    enc.write_all(&vec![b'a'; 11 * 1024 * 1024])
        .expect("compress bomb");
    let huge_bomb = enc.finish().expect("finish bomb");
    assert!(huge_bomb.len() < 128 * 1024);

    // Invalid bearer token + corrupt gzip on /api/debug/dumps -> 401 (never 400).
    let (code, body) = daemon.raw_request(
        "POST",
        "/api/debug/dumps",
        &[
            ("Authorization", "Bearer wrong-token"),
            ("Content-Type", "application/json"),
            ("Content-Encoding", "gzip"),
        ],
        b"corrupt-not-gzip",
    );
    assert_eq!(code, 401, "expected 401 before gunzip, got {code}: {body}");

    // Missing bearer token + huge zip bomb on /api/debug/dumps -> 401 (never 413).
    let (code, body) = daemon.raw_request(
        "POST",
        "/api/debug/dumps",
        &[
            ("Content-Type", "application/json"),
            ("Content-Encoding", "gzip"),
        ],
        &huge_bomb,
    );
    assert_eq!(code, 401, "expected 401 before gunzip, got {code}: {body}");

    // Invalid bearer token + huge zip bomb on /api/debug/dumps -> 401 (never 413).
    let (code, body) = daemon.raw_request(
        "POST",
        "/api/debug/dumps",
        &[
            ("Authorization", "Bearer wrong-token"),
            ("Content-Type", "application/json"),
            ("Content-Encoding", "gzip"),
        ],
        &huge_bomb,
    );
    assert_eq!(code, 401, "expected 401 before gunzip, got {code}: {body}");

    // Invalid bearer token + unsupported Content-Encoding -> 401 (never 415).
    let (code, body) = daemon.raw_request(
        "POST",
        "/api/debug/dumps",
        &[
            ("Authorization", "Bearer wrong-token"),
            ("Content-Type", "application/json"),
            ("Content-Encoding", "br"),
        ],
        b"{}",
    );
    assert_eq!(
        code, 401,
        "expected 401 before Content-Encoding check, got {code}: {body}"
    );

    // Browser Origin + corrupt gzip (even with valid bearer) -> 403 (never 400).
    let (code, body) = daemon.raw_request(
        "POST",
        "/api/debug/dumps",
        &[
            ("Authorization", bearer.as_str()),
            ("Origin", "https://evil.example"),
            ("Content-Type", "application/json"),
            ("Content-Encoding", "gzip"),
        ],
        b"corrupt-not-gzip",
    );
    assert_eq!(code, 403, "expected 403 before gunzip, got {code}: {body}");

    // Valid bearer token + unsupported Content-Encoding -> 415.
    let (code, body) = daemon.raw_request(
        "POST",
        "/api/debug/dumps",
        &[
            ("Authorization", bearer.as_str()),
            ("Content-Type", "application/json"),
            ("Content-Encoding", "br"),
        ],
        b"{}",
    );
    assert_eq!(
        code, 415,
        "expected 415 for br encoding, got {code}: {body}"
    );
}
