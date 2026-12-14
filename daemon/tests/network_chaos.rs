//! Network chaos proxy integration tests against the real `agentsterm-daemon` binary.
//!
//! Covers silent half-open TCP blackholes, slow-reader eviction under burst, 2 KB/s throttling,
//! mid-upload & mid-frame TCP RSTs, post-request/pre-response RST deduplication, and seeded
//! fragmentation/jitter across `/ws`, PTY WS, and REST endpoints.

mod common;

use common::chaos_proxy::{ChaosProfile, DirectionFault, TcpChaosProxy};
use common::daemon::DaemonBuilder;
use common::http::{json_request, json_request_try, raw_bytes_request};
use common::ws::{read_pty_until_contains, read_ws_event_of_type, TestWsClient, TestWsFrame};
use common::{make_temp_dir, write_exec};
use serde_json::{json, Value};
use std::fs;
use std::io::Write;
use std::net::TcpStream;
use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

fn wait_until(timeout: Duration, description: &str, mut cond: impl FnMut() -> bool) {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if cond() {
            return;
        }
        thread::sleep(Duration::from_millis(25));
    }
    panic!("Timed out after {timeout:?} waiting for: {description}");
}

fn write_chaos_claude(fake_bin: &Path) {
    fs::create_dir_all(fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
case "${1:-} ${2:-}" in "-p --input-format"|"app-server --stdio") exit 0 ;; esac
case "$*" in
  *"SLOW_TURN"*)
    printf '{"type":"system","subtype":"init","session_id":"sess-chaos"}\n'
    printf '{"type":"stream_event","session_id":"sess-chaos","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Working..."}}}\n'
    sleep 1.5
    printf '{"type":"stream_event","session_id":"sess-chaos","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Done."}}}\n'
    ;;
  *)
    printf '{"type":"system","subtype":"init","session_id":"sess-chaos"}\n'
    printf '{"type":"stream_event","session_id":"sess-chaos","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Chaos reply ok."}}}\n'
    ;;
esac
"#,
    );
}

fn fake_png_bytes(fill: u8, len: usize) -> Vec<u8> {
    let mut bytes = b"\x89PNG\r\n\x1a\n".to_vec();
    bytes.resize(len.max(bytes.len()), fill);
    bytes
}

#[test]
fn ws_silent_blackhole_reaps_dead_client_without_stalling_healthy_peer() {
    let home = make_temp_dir("chaos-ws-blackhole");
    let daemon = DaemonBuilder::new(&home)
        .env("AGENTSTERM_WS_PING_INTERVAL_MS", "200")
        .start();
    let proxy = TcpChaosProxy::start(daemon.port);

    // Client A connects through the chaos proxy; Client B connects directly.
    let mut ws_a = TestWsClient::connect(proxy.port(), "/ws", Some(&daemon.token)).unwrap();
    let _snap_a = read_ws_event_of_type(&mut ws_a, "snapshot");
    ws_a.send_text(r#"{"type":"app_hello","reporter":{"enabled":false}}"#);

    let mut ws_b = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snap_b = read_ws_event_of_type(&mut ws_b, "snapshot");
    ws_b.send_text(r#"{"type":"app_hello","reporter":{"enabled":false}}"#);

    wait_until(
        Duration::from_secs(3),
        "both /ws clients to register",
        || {
            let (st, status_before) = daemon.api("GET", "/api/app/status", None);
            st == 200 && status_before["connectedClients"].as_u64() == Some(2)
        },
    );

    // Inject a silent half-open TCP blackhole on Client A (keep ws_a TcpStream open!).
    proxy.set_blackhole(true);

    // Keep Client B alive (answering daemon pings) while Client A times out.
    ws_b.stream
        .set_read_timeout(Some(Duration::from_millis(50)))
        .unwrap();
    wait_until(
        Duration::from_secs(5),
        "daemon to reap blackholed /ws client via missed pong",
        || {
            let _ = ws_b.read_frame();
            let (code, status) = daemon.api("GET", "/api/app/status", None);
            code == 200
                && status["connectedClients"].as_u64() == Some(1)
                && proxy.stats().upstream_eof >= 1
        },
    );

    // Healthy Client B must remain completely responsive.
    ws_b.stream
        .set_read_timeout(Some(Duration::from_secs(5)))
        .unwrap();
    let tab_id = daemon.create_tab("claude", &home);
    let created_ev = read_ws_event_of_type(&mut ws_b, "tab_created");
    assert_eq!(created_ev["tab"]["id"].as_str(), Some(tab_id.as_str()));

    drop(ws_a);
    drop(ws_b);
}

#[test]
fn pty_ws_silent_blackhole_reaps_subscriber_and_subsequent_attach_replays() {
    let home = make_temp_dir("chaos-pty-blackhole");
    let daemon = DaemonBuilder::new(&home)
        .env("AGENTSTERM_WS_PING_INTERVAL_MS", "200")
        .start();
    let proxy = TcpChaosProxy::start(daemon.port);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "pty", "cwd": home.to_string_lossy() })),
    );
    assert_eq!(st, 200, "{created}");
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let mut ws1 = TestWsClient::connect(
        proxy.port(),
        &format!("/api/tabs/{tab_id}/pty?afterSeq=0&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .expect("connect pty ws through proxy");

    let ready = read_ws_event_of_type(&mut ws1, "ready");
    let session_id = ready["sessionId"].as_str().unwrap().to_string();
    let _ = read_ws_event_of_type(&mut ws1, "replay_end");

    ws1.send_binary(b"echo BEFORE_CHAOS_BLACKHOLE\n");
    let mut seq = 0u64;
    let out1 = read_pty_until_contains(
        &mut ws1,
        &mut seq,
        "BEFORE_CHAOS_BLACKHOLE",
        Duration::from_secs(5),
    );
    assert!(out1.contains("BEFORE_CHAOS_BLACKHOLE"));

    // Silently blackhole ws1 without closing its socket.
    proxy.set_blackhole(true);
    wait_until(
        Duration::from_secs(5),
        "daemon to reap blackholed PTY WS via missed pong",
        || proxy.stats().upstream_eof >= 1,
    );

    proxy.clear_faults();
    drop(ws1);

    let mut ws2 = TestWsClient::connect(
        proxy.port(),
        &format!("/api/tabs/{tab_id}/pty?sessionId={session_id}&afterSeq={seq}&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .expect("reconnect pty ws through proxy");

    let ready2 = read_ws_event_of_type(&mut ws2, "ready");
    assert_eq!(ready2["sessionId"].as_str(), Some(session_id.as_str()));
    let _ = read_ws_event_of_type(&mut ws2, "replay_end");

    ws2.send_binary(b"echo AFTER_CHAOS_RECONNECT\n");
    let out2 = read_pty_until_contains(
        &mut ws2,
        &mut seq,
        "AFTER_CHAOS_RECONNECT",
        Duration::from_secs(5),
    );
    assert!(out2.contains("AFTER_CHAOS_RECONNECT"));
    drop(ws2);
}

#[test]
fn ws_slow_reader_evicted_under_burst_while_healthy_client_stays_live() {
    let home = make_temp_dir("chaos-ws-slow-reader");
    let daemon = DaemonBuilder::new(&home).start();
    let tab_id = daemon.create_tab("claude", &home);

    // Client A reads initial snapshot with a small SO_RCVBUF, then stops reading entirely.
    let mut slow_ws =
        TestWsClient::connect_with_rcvbuf(daemon.port, "/ws", Some(&daemon.token), 4_096).unwrap();
    let _ = read_ws_event_of_type(&mut slow_ws, "snapshot");
    slow_ws.send_text(r#"{"type":"app_hello","reporter":{"enabled":false}}"#);

    // Client B stays healthy and drains frames.
    let mut healthy_ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _ = read_ws_event_of_type(&mut healthy_ws, "snapshot");
    healthy_ws.send_text(r#"{"type":"app_hello","reporter":{"enabled":false}}"#);

    wait_until(
        Duration::from_secs(3),
        "both slow and healthy /ws clients to register",
        || {
            let (st, initial_status) = daemon.api("GET", "/api/app/status", None);
            st == 200 && initial_status["connectedClients"].as_u64() == Some(2)
        },
    );

    // Burst > WS_CLIENT_QUEUE_CAPACITY (256) broadcast events so the stalled reader's
    // kernel send/recv buffers (~4 MiB) fill and its outbound mpsc queue overflows without
    // affecting healthy_ws.
    healthy_ws
        .stream
        .set_read_timeout(Some(Duration::from_millis(20)))
        .unwrap();
    let padding = "x".repeat(65_536);
    for i in 0..500 {
        let (code, _) = daemon.api(
            "PATCH",
            &format!("/api/tabs/{tab_id}"),
            Some(json!({ "title": format!("Burst-{i}-{padding}") })),
        );
        assert_eq!(code, 200);
        if i % 4 == 0 {
            while healthy_ws.read_frame().is_some() {}
        }
        if i >= 280 && i % 40 == 0 {
            let (st_check, status) = daemon.api("GET", "/api/app/status", None);
            if st_check == 200 && status["connectedClients"].as_u64() == Some(1) {
                break;
            }
        }
    }

    // Slow reader must be evicted without affecting the healthy client.
    wait_until(
        Duration::from_secs(5),
        "daemon to evict lagging /ws client",
        || {
            while healthy_ws.read_frame().is_some() {}
            let (code, status) = daemon.api("GET", "/api/app/status", None);
            code == 200 && status["connectedClients"].as_u64() == Some(1)
        },
    );

    // Send one clean post-eviction update and confirm healthy_ws still receives it promptly.
    let (code, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": "HealthyAfterEviction" })),
    );
    assert_eq!(code, 200);

    healthy_ws
        .stream
        .set_read_timeout(Some(Duration::from_secs(3)))
        .unwrap();
    let mut saw_final_title = false;
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline {
        if let Some(TestWsFrame::Text(txt)) = healthy_ws.read_frame() {
            if let Ok(v) = serde_json::from_str::<Value>(&txt) {
                if v.get("type").and_then(Value::as_str) == Some("tab_updated")
                    && v["tab"]["title"].as_str() == Some("HealthyAfterEviction")
                {
                    saw_final_title = true;
                    break;
                }
            }
        }
    }
    assert!(
        saw_final_title,
        "Healthy client should observe post-eviction update HealthyAfterEviction"
    );

    drop(slow_ws);
    drop(healthy_ws);
}

fn arm_pre_response_rst(proxy: &TcpChaosProxy) {
    proxy.set_profile(ChaosProfile {
        client_to_server: DirectionFault::default(),
        server_to_client: DirectionFault {
            reset_after_bytes: Some(0),
            reset_client_only: true,
            one_shot_reset: true,
            ..DirectionFault::default()
        },
        ..ChaosProfile::default()
    });
}

fn post_after_pre_response_rst(
    proxy: &TcpChaosProxy,
    path: &str,
    token: &str,
    body: Value,
    label: &str,
) -> Value {
    arm_pre_response_rst(proxy);
    let first = json_request_try(proxy.port(), "POST", path, Some(token), Some(body.clone()));
    assert!(
        first.is_err(),
        "Expected pre-response RST on {label}, got: {first:?}"
    );
    let (status, resp) = json_request(proxy.port(), "POST", path, Some(token), Some(body));
    assert_eq!(status, 200, "{label} retry failed: {resp}");
    resp
}

#[test]
fn idempotent_send_edit_and_interrupt_deduplicate_after_pre_response_rst() {
    let home = make_temp_dir("chaos-idempotent-rst");
    let fake_bin = home.join("fake-bin");
    write_chaos_claude(&fake_bin);
    let daemon = DaemonBuilder::new(&home).extra_bin(&fake_bin).start();
    let proxy = TcpChaosProxy::start(daemon.port);
    let tab_id = daemon.create_tab("claude", &home);

    // 1. Send message: first attempt gets RST after daemon commits, retry deduplicates.
    let send_resp = post_after_pre_response_rst(
        &proxy,
        &format!("/api/tabs/{tab_id}/messages"),
        &daemon.token,
        json!({ "text": "First prompt", "clientMutationId": "mut_chaos_send_1" }),
        "send",
    );
    assert_eq!(proxy.stats().resets_injected, 1);
    let first_user_msg_id = send_resp["userMessage"]["id"].as_str().unwrap().to_string();
    let settled_after_send = daemon.wait_settled(&tab_id, 2);
    let user_msgs_after_send: Vec<&Value> = settled_after_send["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"].as_str() == Some("user"))
        .collect();
    assert_eq!(user_msgs_after_send.len(), 1);
    assert_eq!(
        user_msgs_after_send[0]["id"].as_str(),
        Some(first_user_msg_id.as_str())
    );

    // 2. Edit message: pre-response RST then retry with same clientMutationId deduplicates.
    let _ = post_after_pre_response_rst(
        &proxy,
        &format!("/api/tabs/{tab_id}/messages/{first_user_msg_id}/edit"),
        &daemon.token,
        json!({ "text": "Edited prompt", "clientMutationId": "mut_chaos_edit_1" }),
        "edit",
    );
    let settled_after_edit = daemon.wait_settled(&tab_id, 2);
    let user_msgs_after_edit: Vec<&Value> = settled_after_edit["messages"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|m| m["role"].as_str() == Some("user"))
        .collect();
    assert_eq!(user_msgs_after_edit.len(), 1);
    assert_eq!(
        user_msgs_after_edit[0]["text"].as_str(),
        Some("Edited prompt")
    );

    // 3. Interrupt-with-prompt while tab is working: pre-response RST then retry deduplicates queue.
    let (st_slow, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "SLOW_TURN keep working" })),
    );
    assert_eq!(st_slow, 200);
    wait_until(Duration::from_secs(3), "tab to enter working state", || {
        let (code, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        code == 200 && resp["tab"]["status"].as_str() == Some("working")
    });

    let int_resp = post_after_pre_response_rst(
        &proxy,
        &format!("/api/tabs/{tab_id}/interrupt"),
        &daemon.token,
        json!({
            "processQueue": false,
            "text": "Queued via interrupt",
            "clientMutationId": "mut_chaos_int_1"
        }),
        "interrupt",
    );
    let queued = int_resp["tab"]["queuedMessages"].as_array().unwrap();
    assert_eq!(
        queued.len(),
        1,
        "Retry after pre-response RST must not duplicate queued prompt: {int_resp}"
    );
    assert_eq!(queued[0]["text"].as_str(), Some("Queued via interrupt"));

    let settled_after_int = daemon.wait_settled(&tab_id, 4);
    assert_eq!(
        settled_after_int["tab"]["queuedMessages"]
            .as_array()
            .map(Vec::len),
        Some(1),
        "processQueue=false queued prompt must remain queued once without duplicates"
    );
}

fn send_aborted_png_upload(port: u16, tab_id: &str, token: &str, payload: &[u8]) {
    let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
    stream
        .set_read_timeout(Some(Duration::from_secs(3)))
        .unwrap();
    let req_head = format!(
        "POST /api/tabs/{tab_id}/attachments HTTP/1.1\r\n\
         Host: 127.0.0.1:{port}\r\n\
         Authorization: Bearer {token}\r\n\
         Content-Type: image/png\r\n\
         Content-Length: {}\r\n\
         Connection: close\r\n\r\n",
        payload.len()
    );
    stream.write_all(req_head.as_bytes()).unwrap();
    for chunk in payload.chunks(512) {
        if stream.write_all(chunk).is_err() {
            break;
        }
        thread::sleep(Duration::from_millis(10));
    }
    let mut resp_buf = Vec::new();
    let _ = std::io::Read::read_to_end(&mut stream, &mut resp_buf);
    assert!(
        resp_buf.is_empty(),
        "Aborted upload should not yield an HTTP 200 response: {:?}",
        String::from_utf8_lossy(&resp_buf)
    );
}

#[test]
fn throttled_attachment_upload_succeeds_and_mid_upload_rst_leaves_no_orphans() {
    let home = make_temp_dir("chaos-attachment-upload");
    let daemon = DaemonBuilder::new(&home).start();
    let proxy = TcpChaosProxy::start(daemon.port);
    let tab_id = daemon.create_tab("claude", &home);

    // 1. Upload ~2.5 KB PNG under 2 KB/s throttling and verify exact round-trip bytes.
    let payload = fake_png_bytes(0x5A, 2_560);
    proxy.set_profile(ChaosProfile {
        client_to_server: DirectionFault {
            bytes_per_sec: Some(2_048),
            ..DirectionFault::default()
        },
        server_to_client: DirectionFault::default(),
        ..ChaosProfile::default()
    });
    let started = Instant::now();
    let (st, _, resp_body) = raw_bytes_request(
        proxy.port(),
        "POST",
        &format!("/api/tabs/{tab_id}/attachments"),
        Some(&daemon.token),
        Some(&payload),
    );
    assert_eq!(
        st,
        200,
        "Throttled upload failed: {}",
        String::from_utf8_lossy(&resp_body)
    );
    assert!(
        started.elapsed() >= Duration::from_millis(800),
        "Expected 2 KB/s throttling to pace ~2.5 KB upload, took {:?}",
        started.elapsed()
    );
    let uploaded: Value = serde_json::from_slice(&resp_body).unwrap();
    let att_id = uploaded["attachment"]["id"].as_str().unwrap();

    proxy.clear_faults();
    let (dl_st, _, dl_bytes) = raw_bytes_request(
        proxy.port(),
        "GET",
        &format!("/api/tabs/{tab_id}/attachments/{att_id}"),
        Some(&daemon.token),
        None,
    );
    assert_eq!(dl_st, 200);
    assert_eq!(dl_bytes, payload);

    let attachments_dir = home
        .join(".agents-term/agents_tabs")
        .join(&tab_id)
        .join("attachments");
    let count_before = fs::read_dir(&attachments_dir).unwrap().count();
    assert_eq!(count_before, 1);

    // 2. Mid-upload TCP RST after 1,024 bytes on a 4 KB Content-Length upload.
    proxy.set_profile(ChaosProfile {
        client_to_server: DirectionFault {
            reset_after_bytes: Some(1_024),
            one_shot_reset: true,
            ..DirectionFault::default()
        },
        server_to_client: DirectionFault::default(),
        ..ChaosProfile::default()
    });
    send_aborted_png_upload(
        proxy.port(),
        &tab_id,
        &daemon.token,
        &fake_png_bytes(0x3C, 4_096),
    );

    thread::sleep(Duration::from_millis(100));
    let count_after_abort = fs::read_dir(&attachments_dir).unwrap().count();
    assert_eq!(
        count_after_abort, count_before,
        "Mid-upload RST must leave zero partial or orphan files"
    );

    // 3. Follow-up upload succeeds cleanly.
    let (st_ok, _, _) = raw_bytes_request(
        proxy.port(),
        "POST",
        &format!("/api/tabs/{tab_id}/attachments"),
        Some(&daemon.token),
        Some(&fake_png_bytes(0x7E, 512)),
    );
    assert_eq!(st_ok, 200);
}

fn verify_fragmented_ws_deflate_catchup(
    daemon: &common::daemon::TestDaemon,
    proxy: &TcpChaosProxy,
    cwd: &Path,
) {
    let tab_id = daemon.create_tab("claude", cwd);
    let mut ws1 =
        TestWsClient::connect_with_deflate(proxy.port(), "/ws", Some(&daemon.token)).unwrap();
    assert!(
        ws1.negotiated_extensions()
            .is_some_and(|e| e.contains("permessage-deflate")),
        "Expected permessage-deflate negotiation through fragmented proxy"
    );
    let snap = read_ws_event_of_type(&mut ws1, "snapshot");
    let stream_epoch = snap["streamEpoch"].as_str().unwrap().to_string();
    let sync1 = ws1.subscribe_tab(&tab_id, 1, Some(&stream_epoch), Some(0));
    let seq = sync1["seq"].as_u64().unwrap_or(0);

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Fragmented prompt" })),
    );
    assert_eq!(st, 200);
    proxy.reset_all_active();
    drop(ws1);

    let settled = daemon.wait_settled(&tab_id, 2);
    let expected_seq = settled["seq"].as_u64().unwrap();

    let mut ws2 =
        TestWsClient::connect_with_deflate(proxy.port(), "/ws", Some(&daemon.token)).unwrap();
    let _ = read_ws_event_of_type(&mut ws2, "snapshot");
    let sync2 = ws2.subscribe_tab(&tab_id, 2, Some(&stream_epoch), Some(seq));
    assert_eq!(sync2["seq"].as_u64(), Some(expected_seq));
    let msgs = sync2["messages"].as_array().unwrap();
    assert_eq!(
        msgs.len(),
        2,
        "Expected delta catch-up of both turn messages"
    );
    assert_eq!(msgs[0]["text"].as_str(), Some("Fragmented prompt"));
    assert_eq!(msgs[1]["text"].as_str(), Some("Chaos reply ok."));
    drop(ws2);
}

fn verify_fragmented_pty_reconnect(
    daemon: &common::daemon::TestDaemon,
    proxy: &TcpChaosProxy,
    cwd: &Path,
) {
    let (st, pty_created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "shellMode": "pty", "cwd": cwd.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let pty_tab_id = pty_created["tab"]["id"].as_str().unwrap().to_string();

    let mut pty1 = TestWsClient::connect(
        proxy.port(),
        &format!("/api/tabs/{pty_tab_id}/pty?afterSeq=0&cols=80&rows=24"),
        Some(&daemon.token),
    )
    .unwrap();
    let pty_ready = read_ws_event_of_type(&mut pty1, "ready");
    let pty_sess = pty_ready["sessionId"].as_str().unwrap().to_string();
    let _ = read_ws_event_of_type(&mut pty1, "replay_end");

    pty1.send_binary(b"echo FRAG_FIRST_LINE\n");
    let mut pty_seq = 0u64;
    let _ = read_pty_until_contains(
        &mut pty1,
        &mut pty_seq,
        "FRAG_FIRST_LINE",
        Duration::from_secs(5),
    );

    proxy.reset_all_active();
    drop(pty1);

    let mut pty2 = TestWsClient::connect(
        proxy.port(),
        &format!(
            "/api/tabs/{pty_tab_id}/pty?sessionId={pty_sess}&afterSeq={pty_seq}&cols=80&rows=24"
        ),
        Some(&daemon.token),
    )
    .unwrap();
    let pty_ready2 = read_ws_event_of_type(&mut pty2, "ready");
    assert_eq!(pty_ready2["sessionId"].as_str(), Some(pty_sess.as_str()));
    let _ = read_ws_event_of_type(&mut pty2, "replay_end");

    pty2.send_binary(b"echo FRAG_SECOND_LINE\n");
    let pty_out2 = read_pty_until_contains(
        &mut pty2,
        &mut pty_seq,
        "FRAG_SECOND_LINE",
        Duration::from_secs(5),
    );
    assert!(pty_out2.contains("FRAG_SECOND_LINE"));
    drop(pty2);
}

#[test]
fn ws_deflate_and_pty_survive_fragmentation_jitter_and_mid_frame_rst() {
    let home = make_temp_dir("chaos-frag-jitter-rst");
    let fake_bin = home.join("fake-bin");
    write_chaos_claude(&fake_bin);
    let daemon = DaemonBuilder::new(&home).extra_bin(&fake_bin).start();
    let proxy = TcpChaosProxy::start(daemon.port);

    proxy.set_profile(ChaosProfile {
        client_to_server: DirectionFault {
            max_chunk_bytes: Some(7),
            jitter_ms: Some((0, 2)),
            ..DirectionFault::default()
        },
        server_to_client: DirectionFault {
            max_chunk_bytes: Some(7),
            jitter_ms: Some((0, 2)),
            ..DirectionFault::default()
        },
        seed: 0xC4A0_5001,
    });

    verify_fragmented_ws_deflate_catchup(&daemon, &proxy, &home);
    verify_fragmented_pty_reconnect(&daemon, &proxy, &home);
}
