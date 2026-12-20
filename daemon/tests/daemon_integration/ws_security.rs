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

#[test]
fn ws_permessage_deflate_negotiation_streaming_ratio_and_uncompressed_fallback() {
    let home = make_temp_dir("agentsterm-rs-ws-deflate");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    // Fake claude emits 24 realistic Markdown streaming deltas so we measure both
    // stateful sliding-window delta compression and large tab_sync compression.
    write_exec(
        &fake_bin.join("claude"),
        r####"#!/usr/bin/env sh
i=1
while [ "$i" -le 24 ]; do
  printf '{"type":"stream_event","session_id":"sess-deflate","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"### Section %d: WebSocket permessage-deflate streaming benchmark\\n- Verified `Sec-WebSocket-Extensions: permessage-deflate` negotiation and sliding-window reuse across consecutive JSON envelopes.\\n"}}}\n' "$i"
  i=$((i + 1))
done
"####,
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();

    // 1. Plain client (no Sec-WebSocket-Extensions) gets uncompressed frames (RSV1 = 0).
    let mut plain_ws =
        TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).expect("connect plain /ws");
    assert!(
        plain_ws.negotiated_extensions().is_none(),
        "plain /ws client must not receive Sec-WebSocket-Extensions: {:?}",
        plain_ws.negotiated_extensions()
    );
    let plain_snap = plain_ws.read_frame_with_meta().expect("plain snapshot");
    assert!(
        !plain_snap.compressed,
        "plain /ws snapshot must have RSV1=0"
    );
    let plain_snap_json = match plain_snap.frame {
        TestWsFrame::Text(t) => t,
        _ => panic!("expected text snapshot"),
    };
    assert!(plain_snap_json.contains("\"type\":\"snapshot\""));

    // 2. Deflate client negotiates permessage-deflate without client_max_window_bits (OkHttp 4.12).
    let mut deflate_ws =
        TestWsClient::connect_with_deflate(daemon.port, "/ws", Some(&daemon.token))
            .expect("connect deflate /ws");
    let ext = deflate_ws
        .negotiated_extensions()
        .expect("server must return Sec-WebSocket-Extensions for permessage-deflate");
    assert!(
        ext.contains("permessage-deflate"),
        "expected permessage-deflate in {ext:?}"
    );
    assert!(
        !ext.contains("client_max_window_bits"),
        "server must NEVER emit client_max_window_bits (OkHttp 4.12 rejects it): {ext:?}"
    );
    assert!(
        !ext.contains("server_no_context_takeover"),
        "server context takeover should stay enabled for streaming deltas: {ext:?}"
    );

    let deflate_snap = deflate_ws.read_frame_with_meta().expect("deflate snapshot");
    assert!(
        deflate_snap.compressed,
        "deflate /ws snapshot must have RSV1=1"
    );
    let deflate_snap_json = match deflate_snap.frame {
        TestWsFrame::Text(t) => t,
        _ => panic!("expected text snapshot"),
    };
    let deflate_snap_val: Value = serde_json::from_str(&deflate_snap_json).unwrap();
    assert_eq!(deflate_snap_val["type"].as_str(), Some("snapshot"));
    assert!(
        deflate_snap.wire_len < deflate_snap_json.len(),
        "snapshot should shrink on the wire ({} -> {})",
        deflate_snap_json.len(),
        deflate_snap.wire_len
    );

    // 3. PTY WS negotiates bounded-window permessage-deflate (OkHttp 4.12 compat).
    let (st, pty_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "pty", "cwd": work.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let pty_tab_id = pty_tab["tab"]["id"].as_str().unwrap().to_string();
    let pty_ws = TestWsClient::connect_with_deflate(
        daemon.port,
        &format!("/api/tabs/{pty_tab_id}/pty?afterSeq=0&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .expect("connect pty ws");
    let pty_ext = pty_ws.negotiated_extensions().unwrap_or("");
    assert!(
        pty_ext.contains("permessage-deflate")
            && pty_ext.contains("server_max_window_bits=12")
            && pty_ext.contains("client_no_context_takeover"),
        "PTY WS should negotiate bounded-window permessage-deflate: {pty_ext:?}"
    );
    assert!(
        !pty_ext.contains("client_max_window_bits"),
        "PTY WS must not advertise client_max_window_bits: {pty_ext:?}"
    );
    drop(pty_ws);

    // 4. Create an agent tab and run 2 turns to build realistic history, then verify:
    //    - compressed inbound `tab_subscribe` from client decompresses cleanly,
    //    - `tab_sync` and streaming `message_delta` frames arrive with RSV1=1,
    //    - inflated JSON matches plain client identically, and wire bytes shrink >3x.
    let tab_id = daemon.create_tab("claude", &work);
    for turn_idx in 1..=2 {
        let (st, _) = daemon.api(
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(json!({ "text": format!("Generate Markdown report #{turn_idx}") })),
        );
        assert_eq!(st, 200);
        let deadline = Instant::now() + Duration::from_secs(10);
        loop {
            let (st, tabs) = daemon.api("GET", "/api/tabs", None);
            assert_eq!(st, 200);
            let status = tabs["tabs"]
                .as_array()
                .unwrap()
                .iter()
                .find(|t| t["id"].as_str() == Some(tab_id.as_str()))
                .and_then(|t| t["status"].as_str())
                .unwrap_or("");
            if status == "idle" {
                break;
            }
            assert!(Instant::now() < deadline, "turn #{turn_idx} did not settle");
            std::thread::sleep(Duration::from_millis(40));
        }
    }

    // Subscribe both clients: deflate_ws sends a COMPRESSED client frame (`RSV1 = 1`).
    let sub_payload = json!({
        "type": "tab_subscribe",
        "tabId": tab_id,
        "syncId": 1,
    })
    .to_string();
    plain_ws.send_text(&sub_payload);
    deflate_ws.send_compressed_text(&sub_payload);

    let read_until_type = |ws: &mut TestWsClient, wanted: &str| -> (String, usize, bool) {
        let deadline = Instant::now() + Duration::from_secs(5);
        while Instant::now() < deadline {
            if let Some(meta) = ws.read_frame_with_meta() {
                if let TestWsFrame::Text(txt) = meta.frame {
                    if let Ok(v) = serde_json::from_str::<Value>(&txt) {
                        if v.get("type").and_then(Value::as_str) == Some(wanted) {
                            return (txt, meta.wire_len, meta.compressed);
                        }
                    }
                }
            }
        }
        panic!("timed out waiting for {wanted}");
    };

    let (plain_sync_raw, _, plain_sync_rsv1) = read_until_type(&mut plain_ws, "tab_sync");
    let (deflate_sync_raw, deflate_sync_wire, deflate_sync_rsv1) =
        read_until_type(&mut deflate_ws, "tab_sync");
    assert!(!plain_sync_rsv1);
    assert!(deflate_sync_rsv1, "tab_sync must be compressed (RSV1=1)");
    assert_eq!(
        serde_json::from_str::<Value>(&deflate_sync_raw).unwrap(),
        serde_json::from_str::<Value>(&plain_sync_raw).unwrap(),
        "inflated tab_sync JSON must match uncompressed tab_sync identically"
    );

    // Trigger a live streaming turn while both clients are subscribed.
    let (st, sent) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Stream live deltas over compressed WS" })),
    );
    assert_eq!(st, 200);
    let target_assistant_id = sent["assistantMessage"]["id"]
        .as_str()
        .expect("assistantMessage.id")
        .to_string();

    let mut plain_deltas: Vec<Value> = Vec::new();
    let mut deflate_deltas: Vec<Value> = Vec::new();
    let mut delta_raw_bytes = 0usize;
    let mut delta_wire_bytes = 0usize;
    let mut compressed_delta_frames = 0usize;

    let collect_deltas = |ws: &mut TestWsClient,
                          expect_compressed: bool,
                          out: &mut Vec<Value>,
                          raw_bytes: &mut usize,
                          wire_bytes: &mut usize,
                          comp_frames: &mut usize| {
        ws.stream
            .set_read_timeout(Some(Duration::from_millis(250)))
            .unwrap();
        let deadline = Instant::now() + Duration::from_secs(10);
        while Instant::now() < deadline {
            if let Some(meta) = ws.read_frame_with_meta() {
                if let TestWsFrame::Text(txt) = meta.frame {
                    if let Ok(v) = serde_json::from_str::<Value>(&txt) {
                        match v.get("type").and_then(Value::as_str) {
                            Some("message_delta")
                                if v["messageId"].as_str()
                                    == Some(target_assistant_id.as_str()) =>
                            {
                                if expect_compressed {
                                    assert!(
                                        meta.compressed,
                                        "message_delta ({}B) should have RSV1=1",
                                        txt.len()
                                    );
                                    *comp_frames += 1;
                                } else {
                                    assert!(!meta.compressed);
                                }
                                *raw_bytes += txt.len();
                                *wire_bytes += meta.wire_len;
                                out.push(v);
                            }
                            Some("message_updated")
                                if v["message"]["id"].as_str()
                                    == Some(target_assistant_id.as_str())
                                    && v["message"]["status"].as_str() == Some("complete") =>
                            {
                                return;
                            }
                            _ => {}
                        }
                    }
                }
            }
        }
        panic!("timed out waiting for streaming turn {target_assistant_id} to complete");
    };

    let mut plain_raw_bytes = 0usize;
    let mut plain_wire_bytes = 0usize;
    let mut plain_comp_frames = 0usize;
    collect_deltas(
        &mut plain_ws,
        false,
        &mut plain_deltas,
        &mut plain_raw_bytes,
        &mut plain_wire_bytes,
        &mut plain_comp_frames,
    );
    collect_deltas(
        &mut deflate_ws,
        true,
        &mut deflate_deltas,
        &mut delta_raw_bytes,
        &mut delta_wire_bytes,
        &mut compressed_delta_frames,
    );

    assert!(
        !deflate_deltas.is_empty() && compressed_delta_frames == deflate_deltas.len(),
        "expected compressed message_delta frames, got {compressed_delta_frames}/{}",
        deflate_deltas.len()
    );
    assert_eq!(
        deflate_deltas, plain_deltas,
        "inflated streaming message_delta frames must match uncompressed frames identically"
    );

    let total_raw = deflate_sync_raw.len() + delta_raw_bytes;
    let total_wire = deflate_sync_wire + delta_wire_bytes;
    let total_ratio = total_raw as f64 / total_wire.max(1) as f64;
    let sync_ratio = deflate_sync_raw.len() as f64 / deflate_sync_wire.max(1) as f64;
    let delta_ratio = delta_raw_bytes as f64 / delta_wire_bytes.max(1) as f64;
    eprintln!(
        "permessage-deflate ratios: tab_sync={sync_ratio:.2}x ({}B -> {}B), \
         deltas={delta_ratio:.2}x ({}B -> {}B across {} frames), \
         combined={total_ratio:.2}x ({total_raw}B -> {total_wire}B)",
        deflate_sync_raw.len(),
        deflate_sync_wire,
        delta_raw_bytes,
        delta_wire_bytes,
        deflate_deltas.len(),
    );
    assert!(
        total_ratio > 3.0,
        "expected >3.0x combined wire compression ratio, got {total_ratio:.2}x ({total_raw}B -> {total_wire}B)"
    );

    drop(deflate_ws);
    drop(plain_ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn ws_permessage_deflate_rejects_decompression_bomb_and_malformed_deflate() {
    let home = make_temp_dir("agentsterm-rs-ws-deflate-sec");
    let daemon = TestDaemon::start(&home, None);

    // 1. Decompression bomb: ~18 MiB of zeroes compresses to <25 KiB on the wire but exceeds
    //    WS_MAX_MESSAGE_BYTES (16 MiB). Server must close with 1009 (Message Too Big) cleanly.
    let mut bomb_ws = TestWsClient::connect_with_deflate(daemon.port, "/ws", Some(&daemon.token))
        .expect("connect deflate /ws for bomb test");
    let _ = bomb_ws.read_frame_with_meta().expect("initial snapshot");

    let bomb_compressed = raw_deflate_message(&vec![b'A'; 18 * 1024 * 1024]);
    assert!(
        bomb_compressed.len() < 256 * 1024,
        "expected compact compressed bomb (<256 KiB on wire), got {}B",
        bomb_compressed.len()
    );
    // FIN (0x80) | RSV1 (0x40) | OpCode::Text (0x1)
    bomb_ws.send_raw_frame(0xC1, &bomb_compressed);

    let mut close_code: Option<u16> = None;
    let mut closed = false;
    for _ in 0..8 {
        match bomb_ws.read_frame_with_meta() {
            Some(meta) if matches!(meta.frame, TestWsFrame::Close) => {
                close_code = meta.close_code;
                closed = true;
                break;
            }
            None => {
                closed = true;
                break;
            }
            Some(_) => {}
        }
    }
    assert!(closed, "decompression bomb must close the socket");
    assert_eq!(
        close_code,
        Some(1009),
        "decompression bomb should return WebSocket Close 1009 (Message Too Big)"
    );
    drop(bomb_ws);

    // Daemon must remain healthy after rejecting the bomb.
    let (st, _) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200, "daemon must stay healthy after decompression bomb");

    // 2. Malformed raw-deflate payload with RSV1 = 1 must close cleanly without crashing daemon.
    let mut bad_ws = TestWsClient::connect_with_deflate(daemon.port, "/ws", Some(&daemon.token))
        .expect("connect deflate /ws for malformed test");
    let _ = bad_ws.read_frame_with_meta().expect("initial snapshot");
    // Corrupt deflate block header (invalid BTYPE = 11 -> 0x07, followed by garbage bytes).
    bad_ws.send_raw_frame(0xC1, &[0x07, 0xff, 0xfe, 0xaa, 0x55]);

    let mut bad_closed = false;
    for _ in 0..8 {
        match bad_ws.read_frame_with_meta() {
            Some(meta) if matches!(meta.frame, TestWsFrame::Close) => {
                bad_closed = true;
                break;
            }
            None => {
                bad_closed = true;
                break;
            }
            Some(_) => {}
        }
    }
    assert!(bad_closed, "malformed deflate frame must close the socket");
    drop(bad_ws);

    let (st, _) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200, "daemon must stay healthy after malformed deflate");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
