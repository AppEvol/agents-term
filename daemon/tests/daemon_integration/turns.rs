use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::thread;
use std::time::{Duration, Instant};

/// Regression tests for Issues #61 and #62:
/// - #62: `sessionRef` is persisted immediately mid-turn on first discovery so a mid-turn kill
///   does not lose conversation context.
/// - #61: On restart, any recovered `streaming` message is marked `interrupted` with an explicit
///   user-visible `error` reason.
#[test]
fn issues_61_and_62_mid_turn_session_ref_and_restart_interruption_reason() {
    let home = make_temp_dir("agentsterm-rs-61-62");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"system","subtype":"init","session_id":"sess-midturn-62"}\n'
printf '{"type":"stream_event","session_id":"sess-midturn-62","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Working..."}}}\n'
sleep 10
"#,
    );

    let mut daemon1 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, created) = daemon1.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": home.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon1.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "Start long task" })),
    );
    assert_eq!(st, 200);

    // Wait until sessionRef appears on disk in tabs.jsonl WHILE the turn is still streaming (#62).
    let tabs_index = home.join(".agents-term/agents_tabs/tabs.jsonl");
    let deadline = Instant::now() + Duration::from_secs(5);
    let mut found_on_disk = false;
    while Instant::now() < deadline {
        if let Ok(raw) = fs::read_to_string(&tabs_index) {
            for line in raw.lines() {
                if let Ok(parsed) = serde_json::from_str::<Value>(line) {
                    if parsed["id"].as_str() == Some(tab_id.as_str())
                        && parsed["state"].as_str() == Some("open")
                        && parsed["sessionRef"]["value"].as_str() == Some("sess-midturn-62")
                    {
                        found_on_disk = true;
                        break;
                    }
                }
            }
            if found_on_disk {
                break;
            }
        }
        thread::sleep(Duration::from_millis(50));
    }
    assert!(
        found_on_disk,
        "sessionRef was not persisted to agents_tabs/tabs.jsonl mid-turn (#62)"
    );

    // Hard-kill daemon1 mid-turn and start daemon2 on the same HOME.
    daemon1.kill_sigkill();
    drop(daemon1);

    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, resp) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["status"].as_str(), Some("idle"));
    assert_eq!(
        resp["tab"]["sessionRef"]["value"].as_str(),
        Some("sess-midturn-62"),
        "sessionRef should survive mid-turn crash (#62)"
    );
    let last_msg = resp["messages"].as_array().unwrap().last().unwrap();
    assert_eq!(last_msg["status"].as_str(), Some("interrupted"));
    let err_reason = last_msg["error"].as_str().unwrap_or("");
    assert!(
        err_reason.contains("daemon restarted"),
        "Expected explicit restart interruption reason (#61), got: {err_reason:?}"
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn work_done_padding_instruction_is_non_modifiable_and_token_marks_tab_done() {
    let home = make_temp_dir("agentsterm-rs-work-done");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
printf '%s\n---\n' "$*" >> "{}"
case "$*" in
  *"TURN_PROSE"*)
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"All done. You can close this tab now."}}}}}}\n'
    ;;
  *"TURN_TOKEN"*)
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Shipped cleanly!\\n\\n<this-work-is-"}}}}}}\n'
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"done-172728>\\n"}}}}}}\n'
    ;;
  *"TURN_CODE"*)
    printf '{{"type":"stream_event","session_id":"sess-wd","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"Example:\\n```rust\\nconst T = \\"<this-work-is-done-172728>\\";\\n```\\nStill working."}}}}}}\n'
    ;;
esac
"#,
            args_log.display()
        ),
    );

    let daemon = TestDaemon::start_with_isolated_path(&home, &fake_bin);
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": home.to_string_lossy(), "systemPrompt": "" })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();
    assert!(created["tab"]["systemPrompt"].is_null());

    let wait_settled = |expected_msg_count: usize| -> Value {
        let deadline = Instant::now() + Duration::from_secs(6);
        loop {
            let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
            let msgs = resp["messages"].as_array().unwrap();
            let status = resp["tab"]["status"].as_str().unwrap_or("");
            if msgs.len() >= expected_msg_count && status != "working" {
                return resp;
            }
            assert!(
                Instant::now() < deadline,
                "Tab did not settle: status={status} msgs={}",
                msgs.len()
            );
            thread::sleep(Duration::from_millis(50));
        }
    };

    // 1) Empty user systemPrompt still injects padding instruction; prose without token stays idle.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "TURN_PROSE" })),
    );
    assert_eq!(st, 200);
    let resp1 = wait_settled(2);
    assert_eq!(resp1["tab"]["status"].as_str(), Some("idle"));
    assert!(resp1["tab"]["systemPrompt"].is_null());
    let log1 = fs::read_to_string(&args_log).unwrap();
    assert!(
        log1.contains("<this-work-is-done-172728>"),
        "Expected non-modifiable padding instruction even when user systemPrompt is empty: {log1}"
    );

    // 2) Custom systemPrompt preserves user prompt + padding instruction; split token marks done & strips cleanly.
    let (st, patched) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "systemPrompt": "Be concise." })),
    );
    assert_eq!(st, 200);
    assert_eq!(patched["tab"]["systemPrompt"].as_str(), Some("Be concise."));

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "TURN_TOKEN" })),
    );
    assert_eq!(st, 200);
    let resp2 = wait_settled(4);
    assert_eq!(resp2["tab"]["status"].as_str(), Some("done"));
    assert_eq!(resp2["tab"]["statusDetail"].as_str(), Some("Task finished"));
    assert_eq!(
        resp2["tab"]["lastMessagePreview"].as_str(),
        Some("Shipped cleanly!")
    );
    let msg2 = resp2["messages"].as_array().unwrap().last().unwrap();
    assert_eq!(msg2["text"].as_str(), Some("Shipped cleanly!"));
    let log2 = fs::read_to_string(&args_log).unwrap();
    assert!(log2.contains("Be concise."));
    assert!(log2.contains("<this-work-is-done-172728>"));
    assert!(log2.contains("docs/agents_debugging_tips.md"));

    // 3) Token inside fenced code block is preserved verbatim and does not mark tab done.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "TURN_CODE" })),
    );
    assert_eq!(st, 200);
    let resp3 = wait_settled(6);
    assert_eq!(resp3["tab"]["status"].as_str(), Some("idle"));
    let msg3 = resp3["messages"].as_array().unwrap().last().unwrap();
    let msg3_text = msg3["text"].as_str().unwrap_or("");
    assert!(
        msg3_text.contains("<this-work-is-done-172728>"),
        "Expected token inside code block to be preserved: {msg3_text}"
    );

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn agent_usage_endpoint_returns_parsed_usage_and_errors() {
    let home = make_temp_dir("agentsterm-usage");
    // `resolve_system_binary("curl")` searches `/usr/bin` before user dirs when system dirs are
    // on PATH, so run the test daemon with an isolated PATH containing only the mock `curl`.
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();

    // Write fake credentials for agy, claude, and codex.
    let agy_dir = home.join(".gemini/antigravity-cli");
    fs::create_dir_all(&agy_dir).unwrap();
    fs::write(
        agy_dir.join("antigravity-oauth-token"),
        r#"{"token":{"access_token":"fake-agy-token"}}"#,
    )
    .unwrap();

    let claude_dir = home.join(".claude");
    fs::create_dir_all(&claude_dir).unwrap();
    fs::write(
        claude_dir.join(".credentials.json"),
        r#"{"claudeAiOauth":{"accessToken":"fake-claude-token","subscriptionType":"max"}}"#,
    )
    .unwrap();

    let codex_dir = home.join(".codex");
    fs::create_dir_all(&codex_dir).unwrap();
    fs::write(
        codex_dir.join("auth.json"),
        r#"{"tokens":{"access_token":"fake-codex-token","account_id":"acct-1"}}"#,
    )
    .unwrap();

    // Fake curl that inspects the URL argument and returns mock JSON + HTTP 200.
    let fake_curl = fake_bin.join("curl");
    write_exec(
        &fake_curl,
        r#"#!/bin/sh
export PATH="/usr/bin:/bin"
cat >/dev/null
URL=""
for arg in "$@"; do
  case "$arg" in
    https://*) URL="$arg" ;;
  esac
done
case "$URL" in
  *fetchAvailableModels*)
    printf '%s\n200' '{"models":{"claude-opus-5-5-high":{"displayName":"Claude Opus 5.5 (High)","quotaInfo":{"remainingFraction":0.85,"resetTime":"2026-11-26T05:59:04Z"}},"gemini-3-flash":{"displayName":"Gemini 3 Flash","quotaInfo":{"remainingFraction":0.7,"resetTime":"2026-11-26T03:34:04Z"}}}}'
    ;;
  *api.anthropic.com/api/oauth/usage*)
    printf '%s\n200' '{"limits":[{"kind":"session","percent":15,"resets_at":"2026-11-26T05:00:00Z","scope":null},{"kind":"weekly_all","percent":22,"resets_at":"2026-11-30T01:59:59Z","scope":null}]}'
    ;;
  *chatgpt.com/backend-api/wham/usage*)
    printf '%s\n200' '{"plan_type":"pro","rate_limit":{"primary_window":{"used_percent":4,"limit_window_seconds":604800,"reset_at":1796238718}}}'
    ;;
  *)
    printf '%s\n404' '{"error":"unknown url"}'
    ;;
esac
"#,
    );

    let daemon = TestDaemon::start_with_isolated_path(&home, &fake_bin);

    // 1) agy usage
    let (st, agy) = daemon.api("GET", "/api/agents/agy/usage", None);
    assert_eq!(st, 200);
    assert_eq!(agy["agent"].as_str(), Some("agy"));
    assert!(agy["error"].is_null());
    let agy_items = agy["items"].as_array().unwrap();
    assert_eq!(agy_items.len(), 2);
    assert_eq!(agy_items[0]["label"].as_str(), Some("Gemini 3 Flash"));
    assert_eq!(agy_items[0]["remainingPercent"].as_f64(), Some(70.0));
    assert_eq!(agy_items[1]["label"].as_str(), Some("Claude Opus 5.5"));
    assert_eq!(agy_items[1]["remainingPercent"].as_f64(), Some(85.0));

    // 2) claude usage
    let (st, claude) = daemon.api("GET", "/api/agents/claude/usage", None);
    assert_eq!(st, 200);
    assert_eq!(claude["agent"].as_str(), Some("claude"));
    assert_eq!(claude["plan"].as_str(), Some("max"));
    let claude_items = claude["items"].as_array().unwrap();
    assert_eq!(claude_items.len(), 2);
    assert_eq!(claude_items[0]["label"].as_str(), Some("5-hour session"));
    assert_eq!(claude_items[0]["remainingPercent"].as_f64(), Some(85.0));
    assert_eq!(claude_items[1]["label"].as_str(), Some("Weekly limit"));
    assert_eq!(claude_items[1]["remainingPercent"].as_f64(), Some(78.0));

    // 3) codex usage
    let (st, codex) = daemon.api("GET", "/api/agents/codex/usage", None);
    assert_eq!(st, 200);
    assert_eq!(codex["agent"].as_str(), Some("codex"));
    assert_eq!(codex["plan"].as_str(), Some("pro"));
    let codex_items = codex["items"].as_array().unwrap();
    assert_eq!(codex_items.len(), 1);
    assert_eq!(codex_items[0]["label"].as_str(), Some("Weekly limit"));
    assert_eq!(codex_items[0]["remainingPercent"].as_f64(), Some(96.0));

    // 4) shell returns clear unsupported error
    let (st, shell) = daemon.api("GET", "/api/agents/shell/usage", None);
    assert_eq!(st, 200);
    assert!(shell["error"]
        .as_str()
        .unwrap_or("")
        .contains("not supported"));

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn full_access_permission_denials_do_not_mark_tab_blocked() {
    let home = make_temp_dir("agentsterm-rs-full-access-denials");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"result","session_id":"sess-deny","subtype":"success","is_error":false,"result":"Tool call was denied by settings.","permission_denials":[{"tool_name":"Bash","tool_input":{"description":"Download rustup","command":"curl https://sh.rustup.rs"}}]}\n'
"#,
    );

    let daemon = TestDaemon::start_with_isolated_path(&home, &fake_bin);

    // 1) Restricted ("default") tab: denial marks the tab blocked waiting for approval.
    let (st, created_default) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "permissionMode": "default",
        })),
    );
    assert_eq!(st, 200, "{created_default}");
    let default_tab = created_default["tab"]["id"].as_str().unwrap().to_string();
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{default_tab}/messages"),
        Some(json!({ "text": "install rust" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&default_tab, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("blocked"));
    assert_eq!(
        settled["tab"]["statusDetail"].as_str(),
        Some("Waiting for approval")
    );
    let default_msg = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(default_msg["permissionMode"].as_str(), Some("default"));
    assert_eq!(default_msg["deniedActions"].as_array().unwrap().len(), 1);

    // 2) Single-turn overridePermissionMode="full-access": records permissionMode="full-access"
    //    and leaves the tab idle instead of "blocked" even when the CLI's own deny rules reject it.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{default_tab}/messages"),
        Some(json!({ "text": "install rust", "overridePermissionMode": "full-access" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&default_tab, 4);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    assert!(settled["tab"]["statusDetail"].is_null());
    let override_msg = &settled["messages"].as_array().unwrap()[3];
    assert_eq!(override_msg["permissionMode"].as_str(), Some("full-access"));
    assert_eq!(override_msg["deniedActions"].as_array().unwrap().len(), 1);

    // 3) Tab configured with full-access: preserves deniedActions without marking the tab blocked.
    let (st, created_full) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "permissionMode": "full-access",
        })),
    );
    assert_eq!(st, 200, "{created_full}");
    let full_tab = created_full["tab"]["id"].as_str().unwrap().to_string();
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{full_tab}/messages"),
        Some(json!({ "text": "install rust" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&full_tab, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    assert!(settled["tab"]["statusDetail"].is_null());
    let full_msg = &settled["messages"].as_array().unwrap()[1];
    assert_eq!(full_msg["permissionMode"].as_str(), Some("full-access"));
    assert_eq!(full_msg["deniedActions"].as_array().unwrap().len(), 1);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn messages_pagination_incremental_after_and_lazy_tool_details() {
    let home = make_temp_dir("agentsterm-rs-history-sync");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"assistant","session_id":"sess-tools","message":{"content":[{"type":"tool_use","id":"tool_big","name":"Bash","input":{"command":"cargo test --workspace","description":"Run test suite"}}]}}\n'
printf '{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"tool_big","content":"FULL_TOOL_OUTPUT_PAYLOAD_12345"}]}}\n'
printf '{"type":"stream_event","session_id":"sess-tools","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"All tests passed."}}}\n'
"#,
    );
    let daemon = TestDaemon::start_with_isolated_path(&home, &fake_bin);
    let tab_id = daemon.create_tab("claude", &home);
    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();

    // Run 2 turns so there are 4 messages total (2 user + 2 assistant with tool calls).
    for prompt in ["turn one", "turn two"] {
        let (st, _) = daemon.api(
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(json!({ "text": prompt })),
        );
        assert_eq!(st, 200);
        daemon.wait_settled(&tab_id, 2);
    }

    // Drain WS frames and verify tool_update / message_updated strip inputJson & output.
    let mut saw_tool_update = false;
    let mut saw_message_updated_with_tool = false;
    for _ in 0..80 {
        let Some(frame) = ws.read_frame() else {
            break;
        };
        let TestWsFrame::Text(txt) = frame else {
            continue;
        };
        let Ok(ev) = serde_json::from_str::<Value>(&txt) else {
            continue;
        };
        match ev["type"].as_str() {
            Some("tool_update") => {
                saw_tool_update = true;
                assert_eq!(ev["toolCall"]["hasDetails"].as_bool(), Some(true));
                assert!(ev["toolCall"].get("inputJson").is_none());
                assert!(ev["toolCall"].get("output").is_none());
                assert_eq!(
                    ev["toolCall"]["inputSummary"].as_str(),
                    Some("Run test suite")
                );
            }
            Some("message_updated") => {
                if let Some(tcs) = ev["message"]["toolCalls"].as_array() {
                    if !tcs.is_empty() {
                        saw_message_updated_with_tool = true;
                        assert_eq!(tcs[0]["hasDetails"].as_bool(), Some(true));
                        assert!(tcs[0].get("inputJson").is_none());
                        assert!(tcs[0].get("output").is_none());
                    }
                }
            }
            _ => {}
        }
    }
    assert!(saw_tool_update, "expected tool_update WS frame");
    assert!(
        saw_message_updated_with_tool,
        "expected message_updated WS frame with stripped toolCalls"
    );

    // Latest page of 2 out of 4 messages.
    let (st, page1) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages?limit=2"), None);
    assert_eq!(st, 200);
    assert_eq!(page1["totalCount"].as_u64(), Some(4));
    assert_eq!(page1["hasMore"].as_bool(), Some(true));
    assert_eq!(page1["incremental"].as_bool(), Some(false));
    assert_eq!(page1["tab"]["messageCount"].as_u64(), Some(4));
    let p1_msgs = page1["messages"].as_array().unwrap();
    assert_eq!(p1_msgs.len(), 2);
    let oldest_in_p1 = p1_msgs[0]["id"].as_str().unwrap().to_string();
    let newest_in_p1 = p1_msgs[1]["id"].as_str().unwrap().to_string();
    assert_eq!(
        page1["tab"]["lastMessageId"].as_str(),
        Some(newest_in_p1.as_str())
    );

    // Tool call in list response is stripped with hasDetails = true.
    let list_tool = &p1_msgs[1]["toolCalls"][0];
    assert_eq!(list_tool["id"].as_str(), Some("tool_big"));
    assert_eq!(list_tool["hasDetails"].as_bool(), Some(true));
    assert!(list_tool.get("inputJson").is_none());
    assert!(list_tool.get("output").is_none());

    // On-demand tool detail endpoint returns full inputJson and output.
    let (st, detail) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages/{newest_in_p1}/tools/tool_big"),
        None,
    );
    assert_eq!(st, 200, "{detail}");
    assert_eq!(detail["toolCall"]["hasDetails"].as_bool(), Some(true));
    assert!(detail["toolCall"]["inputJson"]
        .as_str()
        .unwrap()
        .contains("cargo test --workspace"));
    assert_eq!(
        detail["toolCall"]["output"].as_str(),
        Some("FULL_TOOL_OUTPUT_PAYLOAD_12345")
    );
    let (st, _) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages/{newest_in_p1}/tools/missing"),
        None,
    );
    assert_eq!(st, 404);

    // Backward pagination before oldest_in_p1 returns the first 2 messages.
    let (st, page0) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages?before={oldest_in_p1}&limit=2"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(page0["hasMore"].as_bool(), Some(false));
    assert_eq!(page0["messages"].as_array().unwrap().len(), 2);

    // Incremental catch-up after newest_in_p1 returns empty messages with incremental = true.
    let (st, delta) = daemon.api(
        "GET",
        &format!("/api/tabs/{tab_id}/messages?after={newest_in_p1}&limit=20"),
        None,
    );
    assert_eq!(st, 200);
    assert_eq!(delta["incremental"].as_bool(), Some(true));
    assert!(delta["messages"].as_array().unwrap().is_empty());

    // Revive closed tab also strips tool details and includes pagination metadata.
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    assert_eq!(revived["totalCount"].as_u64(), Some(4));
    assert_eq!(revived["hasMore"].as_bool(), Some(false));
    let revived_tool = &revived["messages"][1]["toolCalls"][0];
    assert_eq!(revived_tool["hasDetails"].as_bool(), Some(true));
    assert!(revived_tool.get("inputJson").is_none());
    assert!(revived_tool.get("output").is_none());

    drop(ws);
    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn harness_cli_injection_guards_and_codex_resume_sandbox() {
    let home = make_temp_dir("agentsterm-rs-harness-sec");
    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    let claude_argv_log = home.join("claude-argv.log");
    let codex_argv_log = home.join("codex-argv.log");

    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
for a in "$@"; do
  printf '%s\n' "$a" >> "{log}"
done
printf '===END===\n' >> "{log}"
printf '{{"type":"stream_event","session_id":"sess-sec-1","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"ok"}}}}}}\n'
printf '{{"type":"result","session_id":"sess-sec-1"}}\n'
"#,
            log = claude_argv_log.display()
        ),
    );
    write_exec(
        &fake_bin.join("codex"),
        &format!(
            r#"#!/usr/bin/env sh
set -eu
for a in "$@"; do
  printf '%s\n' "$a" >> "{log}"
done
printf '===END===\n' >> "{log}"
printf '{{"type":"thread.started","thread_id":"thread-sec-1"}}\n'
printf '{{"type":"item.completed","item":{{"id":"m1","type":"agent_message","text":"ok"}}}}\n'
printf '{{"type":"turn.completed","usage":{{"input_tokens":5,"output_tokens":5}}}}\n'
"#,
            log = codex_argv_log.display()
        ),
    );

    let daemon = TestDaemon::start_with_isolated_path(&home, &fake_bin);

    // HTTP endpoints reject dash-prefixed and control-char model names with 400.
    let (st, _) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "model": "--dangerously-skip-permissions",
        })),
    );
    assert_eq!(st, 400);

    // Claude plan tab with dash-prefixed prompt places `--` before the prompt.
    let (st, created_claude) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "permissionMode": "plan",
        })),
    );
    assert_eq!(st, 200);
    let claude_tab = created_claude["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{claude_tab}"),
        Some(json!({ "model": "opus\n--bad" })),
    );
    assert_eq!(st, 400);

    // Send a first normal turn so turn 2 sends the raw dash-prefixed prompt without task-summary padding.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{claude_tab}/messages"),
        Some(json!({ "text": "first turn" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&claude_tab, 2);

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{claude_tab}/messages"),
        Some(json!({ "text": "--dangerously-skip-permissions" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&claude_tab, 4);

    let claude_log = fs::read_to_string(&claude_argv_log).unwrap();
    let claude_turn2: Vec<&str> = claude_log
        .split("===END===\n")
        .nth(1)
        .unwrap()
        .lines()
        .collect();
    let dash_pos = claude_turn2.iter().position(|&a| a == "--").unwrap();
    assert_eq!(claude_turn2[dash_pos + 1], "--dangerously-skip-permissions");
    assert!(
        !claude_turn2[..dash_pos].contains(&"--dangerously-skip-permissions"),
        "flag leaked before `--`: {claude_turn2:?}"
    );

    // Codex tab starts in full-access, then downgrades to plan on resume:
    // turn 2 must explicitly enforce `-c sandbox_mode="read-only"` and `--` before positional args.
    let (st, created_codex) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "codex",
            "cwd": home.to_string_lossy(),
            "permissionMode": "full-access",
        })),
    );
    assert_eq!(st, 200);
    let codex_tab = created_codex["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{codex_tab}/messages"),
        Some(json!({ "text": "start codex" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&codex_tab, 2);

    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{codex_tab}"),
        Some(json!({ "permissionMode": "plan" })),
    );
    assert_eq!(st, 200);

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{codex_tab}/messages"),
        Some(json!({ "text": "- fix bug" })),
    );
    assert_eq!(st, 200);
    daemon.wait_settled(&codex_tab, 4);

    let codex_log = fs::read_to_string(&codex_argv_log).unwrap();
    let codex_turn2: Vec<&str> = codex_log
        .split("===END===\n")
        .nth(1)
        .unwrap()
        .lines()
        .collect();
    assert!(
        codex_turn2
            .windows(2)
            .any(|w| w == ["-c", "sandbox_mode=\"read-only\""]),
        "resumed codex plan turn must enforce read-only sandbox: {codex_turn2:?}"
    );
    assert!(
        !codex_turn2.contains(&"--dangerously-bypass-approvals-and-sandbox"),
        "downgraded codex tab must not bypass sandbox: {codex_turn2:?}"
    );
    let codex_dash_pos = codex_turn2.iter().position(|&a| a == "--").unwrap();
    assert_eq!(
        &codex_turn2[codex_dash_pos..],
        ["--", "thread-sec-1", "- fix bug"]
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
