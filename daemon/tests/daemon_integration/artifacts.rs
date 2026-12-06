use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

#[test]
fn artifact_preview_relays_a_large_page_to_the_app_and_saves_its_screenshot() {
    let home = make_temp_dir("agentsterm-rs-artifact-preview");
    let daemon = TestDaemon::start(&home, None);

    // Stand in for the phone app: announce the preview command, then answer one request.
    let mut app = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut app, "snapshot");
    app.send_text(
        r#"{"type":"app_hello","reporter":{"enabled":true,"commands":["ping","artifact_preview"]}}"#,
    );

    // Larger than the default 2 MB request body limit once JSON-escaped and wrapped.
    let filler = "<p>\"quoted\" line</p>\n".repeat(95_000);
    let html = format!("<html><body>{filler}</body></html>");
    assert!(html.len() > 1_900_000 && html.len() < 2 * 1024 * 1024);
    let page = home.join("big.html");
    fs::write(&page, &html).unwrap();
    let shot = home.join("preview.png");

    let cli = Command::new(bin_path())
        .args(["artifact", "preview", "--file"])
        .arg(&page)
        .arg("-o")
        .arg(&shot)
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        .spawn()
        .unwrap();

    let request = read_ws_event_of_type(&mut app, "app_state_request");
    assert_eq!(request["command"].as_str(), Some("artifact_preview"));
    assert_eq!(request["args"]["html"].as_str(), Some(html.as_str()));
    let response = json!({
        "type": "app_state_response",
        "requestId": request["requestId"],
        "ok": true,
        "result": {
            "pngBase64": "iVBORw0KGgo=",
            "viewport": { "width": 412, "height": 777, "devicePixelRatio": 2.625, "scrollHeight": 777 },
            "console": [],
        },
    });
    app.send_text(&response.to_string());

    let out = cli.wait_with_output().unwrap();
    assert!(
        out.status.success(),
        "artifact preview failed: {}",
        String::from_utf8_lossy(&out.stderr)
    );
    let printed: Value = serde_json::from_slice(&out.stdout).unwrap();
    assert_eq!(printed["result"]["viewport"]["height"], json!(777));
    assert!(printed["result"].get("pngBase64").is_none());
    assert_eq!(fs::read(&shot).unwrap(), b"\x89PNG\r\n\x1a\n");

    drop(app);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn html_artifacts_rest_security_headers_and_ws_events() {
    let home = make_temp_dir("agentsterm-rs-artifacts-rest");
    let daemon = TestDaemon::start(&home, None);

    // /api/info advertises the artifacts and skills capabilities, and keeps defaultSystemPrompt
    // lean (HTML Artifacts guidance now lives in the per-message Built-in Skill).
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(
        info["artifacts"]["maxBytes"].as_u64(),
        Some(2 * 1024 * 1024)
    );
    assert_eq!(info["artifacts"]["maxPerTab"].as_u64(), Some(50));
    assert_eq!(info["artifacts"]["mimeTypes"], json!(["text/html"]));
    assert!(info["artifacts"]["gistPublishAvailable"].is_boolean());
    assert_eq!(info["skills"]["maxPerMessage"].as_u64(), Some(5));
    assert_eq!(info["skills"]["maxInstructionBytes"].as_u64(), Some(16384));
    assert!(!info["defaultSystemPrompt"]
        .as_str()
        .unwrap_or("")
        .contains("agentsterm-daemon artifact create"));

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");

    let tab_id = daemon.create_tab("claude", &home);
    let _sync = ws.subscribe_tab(&tab_id, 1, None, None);
    let html = "<!DOCTYPE html><html><head><title>Sales &amp; Profit</title></head><body><h1>Hello</h1></body></html>";

    let (st, created) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": html })),
    );
    assert_eq!(st, 200, "create artifact failed: {created}");
    let art = &created["artifact"];
    let art_id = art["id"].as_str().unwrap().to_string();
    assert!(art_id.starts_with("art_"));
    assert_eq!(art["tabId"].as_str(), Some(tab_id.as_str()));
    assert!(art["messageId"].is_null());
    assert_eq!(art["title"].as_str(), Some("Sales & Profit"));
    assert_eq!(art["mimeType"].as_str(), Some("text/html"));
    assert_eq!(art["bytes"].as_u64(), Some(html.len() as u64));
    assert_eq!(art["sha256"].as_str().unwrap().len(), 64);
    assert!(art["gistId"].is_null());
    assert!(art["gistUrl"].is_null());

    // WS broadcasts artifact_created.
    let ws_ev = read_ws_event_of_type(&mut ws, "artifact_created");
    assert_eq!(ws_ev["tabId"].as_str(), Some(tab_id.as_str()));
    assert_eq!(ws_ev["artifact"]["id"].as_str(), Some(art_id.as_str()));

    // Private on-disk layout: 0700 artifacts dir, 0600 .html and .json files.
    let art_dir = home
        .join(".agents-term")
        .join("agents_tabs")
        .join(&tab_id)
        .join("artifacts");
    let html_path = art_dir.join(format!("{art_id}.html"));
    let meta_path = art_dir.join(format!("{art_id}.json"));
    assert_eq!(fs::metadata(&art_dir).unwrap().mode() & 0o777, 0o700);
    assert_eq!(fs::metadata(&html_path).unwrap().mode() & 0o777, 0o600);
    assert_eq!(fs::metadata(&meta_path).unwrap().mode() & 0o777, 0o600);
    assert_eq!(fs::read_to_string(&html_path).unwrap(), html);

    // List, get metadata, and GET /api/tabs/:id/messages top-level artifacts array.
    let (st, listed) = daemon.api("GET", &format!("/api/tabs/{tab_id}/artifacts"), None);
    assert_eq!(st, 200);
    assert_eq!(listed["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(listed["artifacts"][0]["id"].as_str(), Some(art_id.as_str()));

    let (st, fetched) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(
        fetched["artifact"]["title"].as_str(),
        Some("Sales & Profit")
    );

    let (st, msgs_resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(msgs_resp["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(
        msgs_resp["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );

    // Content download carries strict security headers and exact bytes.
    let content_path = format!("/api/tabs/{tab_id}/artifacts/{art_id}/content");
    let (st, head, body) = daemon.api_raw("GET", &content_path, Some(&daemon.token), None);
    assert_eq!(st, 200);
    let head_lower = head.to_ascii_lowercase();
    assert!(
        head_lower.contains("content-type: text/html; charset=utf-8"),
        "{head}"
    );
    assert!(
        head_lower.contains("x-content-type-options: nosniff"),
        "{head}"
    );
    assert!(
        head_lower.contains("content-security-policy: sandbox; default-src 'none'"),
        "{head}"
    );
    assert!(
        head_lower.contains("content-disposition: attachment; filename=\"sales-profit.html\""),
        "{head}"
    );
    assert!(
        head_lower.contains("cache-control: private, no-cache"),
        "{head}"
    );
    assert_eq!(body, html.as_bytes());

    // Auth & validation rejections.
    let (st, _, _) = daemon.api_raw("GET", &content_path, None, None);
    assert_eq!(st, 401);
    for bad in ["art_00", "art_..%2F..%2Fconfig", "config.json"] {
        let (st, _, _) = daemon.api_raw(
            "GET",
            &format!("/api/tabs/{tab_id}/artifacts/{bad}/content"),
            Some(&daemon.token),
            None,
        );
        assert_eq!(st, 404, "{bad}");
    }
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": "   " })),
    );
    assert_eq!(st, 400);
    let huge = "x".repeat(2 * 1024 * 1024 + 1);
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": huge })),
    );
    assert_eq!(st, 413);
    let (st, _) = daemon.api(
        "POST",
        "/api/tabs/tab_missing/artifacts",
        Some(json!({ "html": "<h1>x</h1>" })),
    );
    assert_eq!(st, 404);

    // Closing and reviving the tab retains artifacts.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200, "revive failed: {revived}");
    assert_eq!(revived["artifacts"].as_array().unwrap().len(), 1);
    assert_eq!(
        revived["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn agent_turn_creates_html_artifact_via_cli_and_survives_streaming_and_restart() {
    let home = make_temp_dir("agentsterm-rs-artifacts-turn");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let html_file = home.join("demo.html");
    let daemon_bin = bin_path();

    // Fake claude writes an HTML file, registers it via `agentsterm-daemon artifact create`
    // relying solely on daemon-injected $AGENTSTERM_TAB_ID and $AGENTSTERM_MESSAGE_ID,
    // and then continues streaming a text delta.
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
cat <<'EOF' > "{html}"
<!DOCTYPE html><html><head><title>Ignored Tag</title></head><body><main>Dashboard</main></body></html>
EOF
"{daemon}" artifact create --title "Live Dashboard" --file "{html}" > /dev/null
printf '{{"type":"stream_event","session_id":"sess-art","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Built your dashboard."}}}}}}\n'
printf '{{"type":"result","session_id":"sess-art"}}\n'
"#,
            html = html_file.display(),
            daemon = daemon_bin.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let (st, sent) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Build me a dashboard" })),
    );
    assert_eq!(st, 200, "send message failed: {sent}");
    let assistant_msg_id = sent["assistantMessage"]["id"].as_str().unwrap().to_string();

    // Wait for turn to finish.
    let deadline = Instant::now() + Duration::from_secs(10);
    let mut final_msgs = Value::Null;
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let tab_status = resp["tab"]["status"].as_str().unwrap_or("");
        if tab_status == "idle" || tab_status == "done" {
            final_msgs = resp;
            break;
        }
        thread::sleep(Duration::from_millis(50));
    }
    assert!(
        !final_msgs.is_null(),
        "Timed out waiting for agent turn to complete"
    );

    let assistant_msg = final_msgs["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"].as_str() == Some(assistant_msg_id.as_str()))
        .expect("assistant message present");
    assert_eq!(
        assistant_msg["text"].as_str(),
        Some("Built your dashboard.")
    );
    let msg_artifacts = assistant_msg["artifacts"]
        .as_array()
        .expect("assistant message should keep artifacts after subsequent deltas");
    assert_eq!(msg_artifacts.len(), 1);
    let art_id = msg_artifacts[0]["id"].as_str().unwrap().to_string();
    assert_eq!(msg_artifacts[0]["title"].as_str(), Some("Live Dashboard"));
    assert_eq!(
        msg_artifacts[0]["messageId"].as_str(),
        Some(assistant_msg_id.as_str())
    );
    assert_eq!(final_msgs["artifacts"].as_array().unwrap().len(), 1);

    // Exercise `artifact list` and `artifact get` CLI subcommands.
    let list_out = Command::new(&daemon_bin)
        .args(["artifact", "list", "--tab", &tab_id])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(
        list_out.status.success(),
        "artifact list failed: {}",
        String::from_utf8_lossy(&list_out.stderr)
    );
    let list_json: Value = serde_json::from_slice(&list_out.stdout).unwrap();
    assert_eq!(list_json["ok"], true);
    assert_eq!(
        list_json["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );

    let get_out = Command::new(&daemon_bin)
        .args(["artifact", "get", &art_id, "--tab", &tab_id])
        .env("HOME", &home)
        .env_remove("AGENTSTERM_HOME")
        .output()
        .unwrap();
    assert!(get_out.status.success());
    let get_json: Value = serde_json::from_slice(&get_out.stdout).unwrap();
    assert_eq!(
        get_json["artifact"]["title"].as_str(),
        Some("Live Dashboard")
    );

    // Restart daemon and confirm both message.artifacts[] and content survive restart.
    drop(daemon);
    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, after_restart) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    let restarted_msg = after_restart["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"].as_str() == Some(assistant_msg_id.as_str()))
        .unwrap();
    assert_eq!(
        restarted_msg["artifacts"][0]["id"].as_str(),
        Some(art_id.as_str())
    );
    let (st, _, content) = daemon2.api_raw(
        "GET",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/content"),
        Some(&daemon2.token),
        None,
    );
    assert_eq!(st, 200);
    assert!(String::from_utf8_lossy(&content).contains("<main>Dashboard</main>"));

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

/// Waits until the tab's agent turn has finished and returns the tab's messages response.
fn wait_for_artifact_turn(daemon: &TestDaemon, tab_id: &str) -> Value {
    let deadline = Instant::now() + Duration::from_secs(10);
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let tab_status = resp["tab"]["status"].as_str().unwrap_or("");
        if tab_status == "idle" || tab_status == "done" {
            return resp;
        }
        thread::sleep(Duration::from_millis(50));
    }
    panic!("Timed out waiting for agent turn to complete");
}

#[test]
fn agent_turn_updates_html_artifact_in_place_via_cli() {
    let home = make_temp_dir("agentsterm-rs-artifacts-update");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let html_file = home.join("deck.html");
    let id_file = home.join("artifact-id.txt");
    let daemon_bin = bin_path();

    // The first turn creates the artifact and remembers its ID. The second turn replaces its
    // HTML with `artifact update`, relying on the injected tab and message IDs.
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
if [ -f "{id_file}" ]; then
  printf '<html><body><main>Version two</main></body></html>' > "{html}"
  "{daemon}" artifact update "$(cat "{id_file}")" --file "{html}" > /dev/null
else
  printf '<html><body><main>Version one</main></body></html>' > "{html}"
  "{daemon}" artifact create --title "Deck" --file "{html}" \
    | sed -n 's/.*"id":"\(art_[0-9a-f]*\)".*/\1/p' > "{id_file}"
fi
printf '{{"type":"stream_event","session_id":"sess-upd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Done."}}}}}}\n'
printf '{{"type":"result","session_id":"sess-upd"}}\n'
"#,
            html = html_file.display(),
            id_file = id_file.display(),
            daemon = daemon_bin.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let tab_id = daemon.create_tab("claude", &home);
    let messages_path = format!("/api/tabs/{tab_id}/messages");

    let (st, sent) = daemon.api("POST", &messages_path, Some(json!({ "text": "Build it" })));
    assert_eq!(st, 200, "send message failed: {sent}");
    let first_msg_id = sent["assistantMessage"]["id"].as_str().unwrap().to_string();
    let after_create = wait_for_artifact_turn(&daemon, &tab_id);
    let created = after_create["artifacts"][0].clone();
    let art_id = created["id"].as_str().unwrap().to_string();
    assert!(created.get("updatedAt").is_none(), "{created}");

    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");
    let _sync = ws.subscribe_tab(&tab_id, 1, None, None);

    let (st, sent) = daemon.api("POST", &messages_path, Some(json!({ "text": "Fix it" })));
    assert_eq!(st, 200, "send message failed: {sent}");
    let second_msg_id = sent["assistantMessage"]["id"].as_str().unwrap().to_string();
    let ws_ev = read_ws_event_of_type(&mut ws, "artifact_updated");
    assert_eq!(ws_ev["artifact"]["id"].as_str(), Some(art_id.as_str()));
    let after_update = wait_for_artifact_turn(&daemon, &tab_id);

    // Still one artifact with the same ID, title and owning message, but new content.
    let artifacts = after_update["artifacts"].as_array().unwrap();
    assert_eq!(artifacts.len(), 1, "{artifacts:?}");
    let updated = &artifacts[0];
    assert_eq!(updated["id"].as_str(), Some(art_id.as_str()));
    assert_eq!(updated["title"].as_str(), Some("Deck"));
    assert_eq!(updated["messageId"].as_str(), Some(first_msg_id.as_str()));
    assert_eq!(updated["createdAt"], created["createdAt"]);
    assert_ne!(updated["sha256"], created["sha256"]);
    assert!(updated["updatedAt"].as_i64().is_some(), "{updated}");

    // Both the original reply and the reply that fixed it show the new version.
    for msg_id in [&first_msg_id, &second_msg_id] {
        let msg = after_update["messages"]
            .as_array()
            .unwrap()
            .iter()
            .find(|m| m["id"].as_str() == Some(msg_id.as_str()))
            .expect("assistant message present");
        let shown = msg["artifacts"].as_array().expect("message artifacts");
        assert_eq!(shown.len(), 1, "{msg}");
        assert_eq!(shown[0]["id"].as_str(), Some(art_id.as_str()));
        assert_eq!(shown[0]["sha256"], updated["sha256"]);
    }

    let content_path = format!("/api/tabs/{tab_id}/artifacts/{art_id}/content");
    let (st, _, content) = daemon.api_raw("GET", &content_path, Some(&daemon.token), None);
    assert_eq!(st, 200);
    assert_eq!(
        String::from_utf8_lossy(&content),
        "<html><body><main>Version two</main></body></html>"
    );

    // Validation: unknown artifact, empty HTML, missing auth.
    let artifact_path = format!("/api/tabs/{tab_id}/artifacts/{art_id}");
    let (st, _) = daemon.api(
        "PUT",
        &format!("/api/tabs/{tab_id}/artifacts/art_0000000000000000"),
        Some(json!({ "html": "<h1>x</h1>" })),
    );
    assert_eq!(st, 404);
    let (st, _) = daemon.api("PUT", &artifact_path, Some(json!({ "html": "  " })));
    assert_eq!(st, 400);
    let (st, _, _) = daemon.api_raw(
        "PUT",
        &artifact_path,
        None,
        Some(b"{\"html\":\"<p>x</p>\"}"),
    );
    assert_eq!(st, 401);

    // An explicit title replaces the old one.
    let (st, retitled) = daemon.api(
        "PUT",
        &artifact_path,
        Some(json!({ "html": "<p>three</p>", "title": "Deck v3" })),
    );
    assert_eq!(st, 200, "{retitled}");
    assert_eq!(retitled["artifact"]["title"].as_str(), Some("Deck v3"));

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn html_artifact_publish_gist_handles_auth_secret_gist_idempotency_and_force() {
    let home = make_temp_dir("agentsterm-rs-artifacts-gist");
    // Place mock `gh` in $HOME/.local/bin so enriched_path() resolves it ahead of /usr/bin/gh.
    let local_bin = home.join(".local/bin");
    fs::create_dir_all(&local_bin).unwrap();
    let mode_file = home.join("gh-mode.txt");
    let args_log = home.join("gh-args.log");
    let stdin_dump = home.join("gh-stdin.html");
    let count_file = home.join("gh-count.txt");
    fs::write(&mode_file, "unauth").unwrap();
    fs::write(&count_file, "0").unwrap();

    write_exec(
        &local_bin.join("gh"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
mode=$(cat "{mode}")
if [ "$1" = "auth" ] && [ "$2" = "token" ]; then
  if [ "$mode" = "authed" ]; then
    printf 'fake-test-token\n'
    exit 0
  fi
  exit 1
fi
if [ "$1" = "gist" ] && [ "$2" = "create" ]; then
  if [ "$mode" != "authed" ]; then
    echo "not logged in" >&2
    exit 1
  fi
  printf '%s\n' "$*" >> "{args}"
  cat > "{stdin_out}"
  c=$(cat "{count}")
  c=$((c + 1))
  printf '%s' "$c" > "{count}"
  if [ "$c" -eq 1 ]; then
    printf 'https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90\n'
  else
    printf 'https://gist.github.com/octocat/fedcba9876543210fedcba9876543210\n'
  fi
  exit 0
fi
exit 2
"#,
            mode = mode_file.display(),
            args = args_log.display(),
            stdin_out = stdin_dump.display(),
            count = count_file.display(),
        ),
    );

    let daemon = TestDaemon::start(&home, None);

    // Unauthenticated gh -> /api/info reports false, publish-gist returns 503 gh_not_authenticated.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(info["artifacts"]["gistPublishAvailable"], json!(false));

    let tab_id = daemon.create_tab("claude", &home);
    let html =
        "<!DOCTYPE html><html><head><title>Secret Chart</title></head><body><svg/></body></html>";
    let (st, created) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts"),
        Some(json!({ "html": html })),
    );
    assert_eq!(st, 200);
    let art_id = created["artifact"]["id"].as_str().unwrap().to_string();

    let (st, err) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 503, "{err}");
    assert_eq!(err["code"].as_str(), Some("gh_not_authenticated"));

    // Authenticate mock gh and connect WS to verify artifact_updated.
    fs::write(&mode_file, "authed").unwrap();
    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");
    let _sync = ws.subscribe_tab(&tab_id, 1, None, None);

    let (st, pub1) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 200, "publish-gist failed: {pub1}");
    assert_eq!(pub1["alreadyPublished"], json!(false));
    assert_eq!(
        pub1["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );
    assert_eq!(
        pub1["gistUrl"].as_str(),
        Some("https://gist.github.com/octocat/a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );
    assert_eq!(
        pub1["artifact"]["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );

    // Verify gh was called for a secret gist (never --public) with exact HTML on stdin.
    let logged_args = fs::read_to_string(&args_log).unwrap();
    assert!(
        !logged_args.contains("--public"),
        "must never pass --public: {logged_args}"
    );
    assert!(logged_args.contains("secret-chart.html"), "{logged_args}");
    assert_eq!(fs::read_to_string(&stdin_dump).unwrap(), html);

    let ws_updated = read_ws_event_of_type(&mut ws, "artifact_updated");
    assert_eq!(
        ws_updated["artifact"]["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );

    // Second publish without force returns alreadyPublished=true without invoking gh again.
    let (st, pub2) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({})),
    );
    assert_eq!(st, 200);
    assert_eq!(pub2["alreadyPublished"], json!(true));
    assert_eq!(
        pub2["gistId"].as_str(),
        Some("a1b2c3d4e5f60718293a4b5c6d7e8f90")
    );
    assert_eq!(fs::read_to_string(&count_file).unwrap(), "1");

    // Third publish with force=true re-publishes and updates metadata.
    let (st, pub3) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/artifacts/{art_id}/publish-gist"),
        Some(json!({ "force": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(pub3["alreadyPublished"], json!(false));
    assert_eq!(
        pub3["gistId"].as_str(),
        Some("fedcba9876543210fedcba9876543210")
    );
    assert_eq!(fs::read_to_string(&count_file).unwrap(), "2");

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
