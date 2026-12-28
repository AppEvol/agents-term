use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::time::Duration;

#[test]
fn patch_message_pin_unpin_ws_pagination_and_persistence() {
    let home = make_temp_dir("pin-actions");
    let work_dir = home.join("work");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    fs::create_dir_all(&work_dir).unwrap();
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": work_dir.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    // Run 3 turns so we have 6 messages total (enabling pagination with limit=2).
    for idx in 1..=3 {
        let (st, _) = daemon.api(
            "POST",
            &format!("/api/tabs/{tab_id}/messages"),
            Some(json!({ "text": format!("Turn {idx} prompt") })),
        );
        assert_eq!(st, 200);
        wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));
    }

    let (st, all_resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
    assert_eq!(st, 200);
    let messages = all_resp["messages"].as_array().unwrap();
    assert_eq!(messages.len(), 6);
    let oldest_id = messages[0]["id"].as_str().unwrap().to_string();
    let newest_id = messages[5]["id"].as_str().unwrap().to_string();
    assert_eq!(all_resp["pinnedMessages"].as_array().map_or(0, Vec::len), 0);

    // Subscribe over WebSocket with limit=2 so oldest_id lives on an older unloaded page.
    let mut ws = TestWsClient::connect(daemon.port, "/ws", Some(&daemon.token)).unwrap();
    let _snapshot = read_ws_event_of_type(&mut ws, "snapshot");
    ws.send_text(
        &json!({
            "type": "tab_subscribe",
            "tabId": tab_id,
            "syncId": 1,
            "limit": 2,
        })
        .to_string(),
    );
    let sync1 = read_ws_event_of_type(&mut ws, "tab_sync");
    assert_eq!(sync1["messages"].as_array().unwrap().len(), 2);
    assert_eq!(sync1["hasMore"], json!(true));
    assert_eq!(sync1["pinnedMessages"].as_array().map_or(0, Vec::len), 0);

    // Validation: empty PATCH body returns 400; unknown message returns 404.
    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/{oldest_id}"),
        Some(json!({})),
    );
    assert_eq!(st, 400);
    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/msg_missing"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 404);

    // Pin the oldest (unloaded) message -> returns SingleMessageResponse and emits message_updated.
    let (st, pinned_old) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/{oldest_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(pinned_old["message"]["id"], json!(oldest_id));
    assert_eq!(pinned_old["message"]["pinned"], json!(true));
    let pinned_old_at = pinned_old["message"]["pinnedAt"].as_i64().unwrap();
    assert!(pinned_old_at > 0);

    let ws_upd = read_ws_event_of_type(&mut ws, "message_updated");
    assert_eq!(ws_upd["message"]["id"], json!(oldest_id));
    assert_eq!(ws_upd["message"]["pinned"], json!(true));
    let seq_after_pin = ws_upd["seq"].as_u64().unwrap();

    // Idempotent re-pin keeps the same pinnedAt and does not bump tab seq.
    let (st, repinned_old) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/{oldest_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(repinned_old["message"]["pinnedAt"], json!(pinned_old_at));

    // Pin newest_id after a tiny pause so newest_id sorts first in pinnedMessages.
    std::thread::sleep(Duration::from_millis(5));
    let (st, pinned_new) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/{newest_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(pinned_new["message"]["pinned"], json!(true));
    let ws_upd2 = read_ws_event_of_type(&mut ws, "message_updated");
    assert_eq!(ws_upd2["message"]["id"], json!(newest_id));
    assert_eq!(ws_upd2["seq"].as_u64().unwrap(), seq_after_pin + 1);

    // GET /messages?limit=2 returns only 2 latest messages, yet pinnedMessages contains BOTH
    // pinned messages (including oldest_id on the unloaded page), newest-pinned first.
    let (st, page_resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages?limit=2"), None);
    assert_eq!(st, 200);
    assert_eq!(page_resp["messages"].as_array().unwrap().len(), 2);
    let pinned_list = page_resp["pinnedMessages"].as_array().unwrap();
    assert_eq!(pinned_list.len(), 2);
    assert_eq!(pinned_list[0]["id"], json!(newest_id));
    assert_eq!(pinned_list[1]["id"], json!(oldest_id));
    assert_eq!(pinned_list[1]["preview"], json!("Turn 1 prompt"));

    // Unpin oldest_id and verify persistence across daemon restart.
    let (st, unpinned_old) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/{oldest_id}"),
        Some(json!({ "pinned": false })),
    );
    assert_eq!(st, 200);
    assert!(!unpinned_old["message"]["pinned"].as_bool().unwrap_or(false));
    assert!(unpinned_old["message"]["pinnedAt"].is_null());

    drop(ws);
    drop(daemon);

    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, reloaded) = daemon2.api("GET", &format!("/api/tabs/{tab_id}/messages?limit=2"), None);
    assert_eq!(st, 200);
    let pinned_after_reload = reloaded["pinnedMessages"].as_array().unwrap();
    assert_eq!(pinned_after_reload.len(), 1);
    assert_eq!(pinned_after_reload[0]["id"], json!(newest_id));
    let newest_msg = reloaded["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"] == json!(newest_id))
        .unwrap();
    assert_eq!(newest_msg["pinned"], json!(true));

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn reply_to_message_injects_prompt_context_persists_queues_and_rejects_shell_or_invalid() {
    let home = make_temp_dir("reply-actions");
    let work_dir = home.join("work");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    fs::create_dir_all(&work_dir).unwrap();
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, agent_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": work_dir.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let agent_tab_id = agent_tab["tab"]["id"].as_str().unwrap().to_string();

    let (st, other_agent_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": work_dir.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let other_agent_tab_id = other_agent_tab["tab"]["id"].as_str().unwrap().to_string();

    let (st, shell_tab) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "shell", "cwd": work_dir.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let shell_tab_id = shell_tab["tab"]["id"].as_str().unwrap().to_string();

    // Seed initial message on both agent tabs.
    let (st, first_send) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({ "text": "Explain the architecture" })),
    );
    assert_eq!(st, 200);
    let first_assistant_id = first_send["assistantMessage"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    wait_for_tab_idle(&daemon, &agent_tab_id, Duration::from_secs(10));

    let (st, other_first) = daemon.api(
        "POST",
        &format!("/api/tabs/{other_agent_tab_id}/messages"),
        Some(json!({ "text": "Other tab prompt" })),
    );
    assert_eq!(st, 200);
    let other_msg_id = other_first["userMessage"]["id"]
        .as_str()
        .unwrap()
        .to_string();
    wait_for_tab_idle(&daemon, &other_agent_tab_id, Duration::from_secs(10));

    // Shell tabs reject chat messages/replies with 400 (they use the PTY WebSocket).
    let (st, err_shell) = daemon.api(
        "POST",
        &format!("/api/tabs/{shell_tab_id}/messages"),
        Some(json!({ "text": "pwd", "replyToMessageId": first_assistant_id })),
    );
    assert_eq!(st, 400, "shell tab message should be rejected: {err_shell}");

    // Unknown or cross-tab replyToMessageId must be rejected with 400.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({ "text": "Follow up", "replyToMessageId": other_msg_id })),
    );
    assert_eq!(st, 400);
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({ "text": "Follow up", "replyToMessageId": "msg_does_not_exist" })),
    );
    assert_eq!(st, 400);

    // Valid reply on agent tab: visible user text stays clean, replyTo snapshot is stored,
    // and the agent CLI receives `<reply_to ...>` context.
    let (st, reply_send) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({
            "text": "Can you expand on that?",
            "replyToMessageId": first_assistant_id,
        })),
    );
    assert_eq!(st, 200);
    let reply_user_msg = &reply_send["userMessage"];
    assert_eq!(reply_user_msg["text"], json!("Can you expand on that?"));
    assert_eq!(
        reply_user_msg["replyTo"]["messageId"],
        json!(first_assistant_id)
    );
    assert_eq!(reply_user_msg["replyTo"]["role"], json!("assistant"));
    assert_eq!(reply_user_msg["replyTo"]["preview"], json!("I see it."));
    let reply_user_id = reply_user_msg["id"].as_str().unwrap().to_string();
    wait_for_tab_idle(&daemon, &agent_tab_id, Duration::from_secs(10));

    let logged_args = fs::read_to_string(&args_log).unwrap();
    assert!(
        logged_args.contains(&format!(
            "<reply_to role=\"assistant\" message_id=\"{first_assistant_id}\">"
        )),
        "expected <reply_to> tag in CLI prompt, got:\n{logged_args}"
    );
    assert!(logged_args.contains("I see it."));
    assert!(logged_args.contains("Can you expand on that?"));

    // Queued reply during a SLOW_TURN preserves replyTo on QueuedMessage and drained turn.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({ "text": "SLOW_TURN hold open" })),
    );
    assert_eq!(st, 200);
    let (st, queued_resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({
            "text": "Queued reply body",
            "replyToMessageId": reply_user_id,
        })),
    );
    assert_eq!(st, 200);
    assert_eq!(queued_resp["queued"], json!(true));
    assert_eq!(
        queued_resp["queuedMessage"]["replyTo"]["messageId"],
        json!(reply_user_id)
    );
    assert_eq!(
        queued_resp["queuedMessage"]["replyTo"]["role"],
        json!("user")
    );
    let settled = daemon.wait_settled(&agent_tab_id, 8);
    let drained_msg = settled["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["text"] == json!("Queued reply body"))
        .expect("queued reply should drain into a user message");
    assert_eq!(drained_msg["replyTo"]["messageId"], json!(reply_user_id));

    // Verify replyTo persists across daemon restart.
    drop(daemon);
    let daemon2 = TestDaemon::start(&home, Some(&fake_bin));
    let (st, reloaded) = daemon2.api("GET", &format!("/api/tabs/{agent_tab_id}/messages"), None);
    assert_eq!(st, 200);
    let reloaded_reply: &Value = reloaded["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"] == json!(reply_user_id))
        .expect("reloaded reply message");
    assert_eq!(
        reloaded_reply["replyTo"]["messageId"],
        json!(first_assistant_id)
    );
    assert_eq!(reloaded_reply["replyTo"]["preview"], json!("I see it."));

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn pinning_streaming_assistant_message_survives_turn_finalization() {
    let home = make_temp_dir("pin-midstream");
    let work_dir = home.join("work");
    let fake_bin = home.join("fake-bin");
    let args_log = home.join("claude-args.log");
    fs::create_dir_all(&work_dir).unwrap();
    write_fake_claude(&fake_bin, &args_log);

    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": work_dir.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let (st, send_resp) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "SLOW_TURN streaming pin test" })),
    );
    assert_eq!(st, 200);
    let assistant_id = send_resp["assistantMessage"]["id"]
        .as_str()
        .unwrap()
        .to_string();

    // Pin while the assistant message is still streaming.
    let (st, pinned) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}/messages/{assistant_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(pinned["message"]["pinned"], json!(true));
    let pinned_at = pinned["message"]["pinnedAt"].as_i64().unwrap();

    // Wait for SLOW_TURN to finish and finalize the assistant message.
    let settled = wait_for_tab_idle(&daemon, &tab_id, Duration::from_secs(10));
    let finalized = settled["messages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|m| m["id"] == json!(assistant_id))
        .expect("finalized assistant message");
    assert_eq!(finalized["status"], json!("complete"));
    assert_eq!(finalized["text"], json!("I see it."));
    assert_eq!(finalized["pinned"], json!(true));
    assert_eq!(finalized["pinnedAt"], json!(pinned_at));
    assert_eq!(settled["pinnedMessages"][0]["id"], json!(assistant_id));

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
