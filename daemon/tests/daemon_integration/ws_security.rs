use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::time::{Duration, Instant};

#[test]
fn ws_rejects_query_token_and_origin_and_json_content_type_enforced() {
    let home = make_temp_dir("http-auth-origin-ct");
    let daemon = TestDaemon::start(&home, None);
    let auth_header = format!("Bearer {}", daemon.token);

    // 1. /ws rejects ?token=<valid> without Authorization header (401), accepts Bearer header.
    assert_eq!(
        TestWsClient::connect(daemon.port, &format!("/ws?token={}", daemon.token), None).err(),
        Some(401),
        "/ws must reject ?token= query-parameter auth"
    );
    let mut ok_ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token))
        .expect("/ws with Authorization header should connect");
    drop(ok_ws.read_frame());
    drop(ok_ws);

    // Create a PTY shell tab and an agent tab for endpoint checks.
    let (st, pty_created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "pty" })),
    );
    assert_eq!(st, 200, "{pty_created}");
    let pty_tab_id = pty_created["tab"]["id"].as_str().unwrap().to_string();

    let (st, agent_created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "title": "CT Test" })),
    );
    assert_eq!(st, 200, "{agent_created}");
    let agent_tab_id = agent_created["tab"]["id"].as_str().unwrap().to_string();

    // /api/tabs/:id/pty also rejects ?token=<valid> without Authorization header (401).
    assert_eq!(
        TestWsClient::connect(
            daemon.port,
            &format!("/api/tabs/{pty_tab_id}/pty?token={}", daemon.token),
            None,
        )
        .err(),
        Some(401),
        "PTY WS must reject ?token= query-parameter auth"
    );

    // 2. Browser Origin and cross-site/same-site Sec-Fetch-Site headers return 403 on HTTP & WS
    //    (even when unauthenticated or with a valid bearer token).
    for (hdr_name, hdr_val) in [
        ("Origin", "https://evil.example"),
        ("Origin", "null"),
        ("Sec-Fetch-Site", "cross-site"),
        ("Sec-Fetch-Site", "same-site"),
    ] {
        // REST GET with valid auth -> 403
        let (st, _) = send_http_with_headers(
            daemon.port,
            "GET",
            "/api/info",
            &[("Authorization", &auth_header), (hdr_name, hdr_val)],
            None,
        );
        assert_eq!(
            st, 403,
            "GET /api/info with {hdr_name}: {hdr_val} should 403"
        );

        // REST POST without auth -> 403 (middleware runs before auth)
        let (st, _) = send_http_with_headers(
            daemon.port,
            "POST",
            "/api/tabs",
            &[(hdr_name, hdr_val), ("Content-Type", "application/json")],
            Some(br#"{"agent":"shell"}"#),
        );
        assert_eq!(
            st, 403,
            "POST /api/tabs with {hdr_name}: {hdr_val} should 403"
        );

        // Main /ws upgrade with valid auth -> 403
        assert_eq!(
            TestWsClient::connect_with_headers(
                daemon.port,
                "/ws",
                Some(&daemon.token),
                &[(hdr_name, hdr_val)],
            )
            .err(),
            Some(403),
            "/ws with {hdr_name}: {hdr_val} should 403"
        );

        // PTY WS upgrade with valid auth -> 403
        assert_eq!(
            TestWsClient::connect_with_headers(
                daemon.port,
                &format!("/api/tabs/{pty_tab_id}/pty"),
                Some(&daemon.token),
                &[(hdr_name, hdr_val)],
            )
            .err(),
            Some(403),
            "PTY WS with {hdr_name}: {hdr_val} should 403"
        );
    }

    // 3. JSON Content-Type enforcement: non-JSON or missing Content-Type on non-empty POST/PATCH -> 415.
    let tab_body = br#"{"agent":"shell","title":"Rejected"}"#;
    for ct in [
        Some("text/plain"),
        Some("application/x-www-form-urlencoded"),
        None,
    ] {
        let mut hdrs = vec![("Authorization", auth_header.as_str())];
        if let Some(c) = ct {
            hdrs.push(("Content-Type", c));
        }
        let (st, _) =
            send_http_with_headers(daemon.port, "POST", "/api/tabs", &hdrs, Some(tab_body));
        assert_eq!(
            st, 415,
            "POST /api/tabs with Content-Type {ct:?} should 415"
        );
    }

    let (st, _) = send_http_with_headers(
        daemon.port,
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "text/plain"),
        ],
        Some(br#"{"title":"Evil"}"#),
    );
    assert_eq!(st, 415, "PATCH /api/tabs/:id with text/plain should 415");

    let (st, _) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/artifacts"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "text/plain"),
        ],
        Some(br#"{"html":"<h1>x</h1>"}"#),
    );
    assert_eq!(
        st, 415,
        "POST /api/tabs/:id/artifacts with text/plain should 415"
    );

    // Valid application/json (with charset parameter and mixed case) succeeds with 200.
    let (st, patched) = send_http_with_headers(
        daemon.port,
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "Application/JSON; charset=utf-8"),
        ],
        Some(br#"{"title":"Renamed"}"#),
    );
    assert_eq!(
        st, 200,
        "PATCH with application/json; charset=utf-8 should 200: {patched}"
    );
    assert_eq!(patched["tab"]["title"].as_str(), Some("Renamed"));

    // Empty-body POST endpoints still allow omitted Content-Type and reject text/plain.
    let (st, _) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/read"),
        &[("Authorization", &auth_header)],
        None,
    );
    assert_eq!(st, 200, "empty POST /read without Content-Type should 200");
    let (st, _) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/read"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "text/plain"),
        ],
        None,
    );
    assert_eq!(st, 415, "POST /read with text/plain should 415");

    // Non-JSON binary attachment upload still succeeds with image/png.
    let tiny_png = fake_png(7, 128);
    let (st, uploaded) = send_http_with_headers(
        daemon.port,
        "POST",
        &format!("/api/tabs/{agent_tab_id}/attachments"),
        &[
            ("Authorization", &auth_header),
            ("Content-Type", "image/png"),
        ],
        Some(&tiny_png),
    );
    assert_eq!(
        st, 200,
        "binary image attachment upload must remain 200: {uploaded}"
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_186_ws_emits_tab_status_and_skips_redundant_read_broadcast() {
    let home = make_temp_dir("agentsterm-rs-186");
    let daemon = TestDaemon::start(&home, None);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "title": "Status Test",
            "cwd": home.to_string_lossy(),
        })),
    );
    assert_eq!(st, 200, "{created}");
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let mut ws =
        TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).expect("connect /ws");
    // Drain initial snapshot.
    let snap = ws.read_frame().expect("snapshot frame");
    assert!(matches!(snap, TestWsFrame::Text(ref t) if t.contains("\"type\":\"snapshot\"")));

    // Send a short shell command and capture WS frames until the tab settles back to idle.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "echo hi-186" })),
    );
    assert_eq!(st, 200);

    let mut saw_tab_status = false;
    let mut saw_settled_tab_updated = false;
    let deadline = Instant::now() + Duration::from_secs(10);
    ws.stream
        .set_read_timeout(Some(Duration::from_millis(250)))
        .unwrap();
    while Instant::now() < deadline && !saw_settled_tab_updated {
        if let Some(TestWsFrame::Text(raw)) = ws.read_frame() {
            let v: Value = serde_json::from_str(&raw).unwrap();
            match v["type"].as_str() {
                Some("tab_status") if v["tabId"].as_str() == Some(tab_id.as_str()) => {
                    assert_eq!(v["status"].as_str(), Some("working"));
                    assert!(
                        v["statusDetail"]
                            .as_str()
                            .unwrap_or("")
                            .contains("echo hi-186"),
                        "unexpected tab_status detail: {v}"
                    );
                    assert!(v.get("tab").is_none(), "tab_status must not embed full tab");
                    saw_tab_status = true;
                }
                Some("tab_updated")
                    if v["tab"]["id"].as_str() == Some(tab_id.as_str())
                        && v["tab"]["status"].as_str() == Some("idle") =>
                {
                    saw_settled_tab_updated = true;
                }
                _ => {}
            }
        }
    }
    assert!(
        saw_tab_status,
        "expected lightweight tab_status frame during shell turn"
    );
    assert!(
        saw_settled_tab_updated,
        "expected final tab_updated when shell turn settled"
    );

    // First POST /read clears unread=true and broadcasts tab_updated.
    let (st, _) = daemon.api("POST", &format!("/api/tabs/{tab_id}/read"), None);
    assert_eq!(st, 200);
    let mut saw_read_update = false;
    let read_deadline = Instant::now() + Duration::from_secs(3);
    while Instant::now() < read_deadline && !saw_read_update {
        if let Some(TestWsFrame::Text(raw)) = ws.read_frame() {
            let v: Value = serde_json::from_str(&raw).unwrap();
            if v["type"].as_str() == Some("tab_updated")
                && v["tab"]["id"].as_str() == Some(tab_id.as_str())
                && v["tab"]["unread"].as_bool() == Some(false)
            {
                saw_read_update = true;
            }
        }
    }
    assert!(saw_read_update, "first /read must broadcast tab_updated");

    // Second POST /read on already-read tab must NOT broadcast a redundant tab_updated.
    let (st, _) = daemon.api("POST", &format!("/api/tabs/{tab_id}/read"), None);
    assert_eq!(st, 200);
    ws.stream
        .set_read_timeout(Some(Duration::from_millis(300)))
        .unwrap();
    if let Some(TestWsFrame::Text(raw)) = ws.read_frame() {
        let v: Value = serde_json::from_str(&raw).unwrap();
        assert_ne!(
            v["type"].as_str(),
            Some("tab_updated"),
            "second /read on already-read tab must not broadcast tab_updated: {v}"
        );
    }

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
