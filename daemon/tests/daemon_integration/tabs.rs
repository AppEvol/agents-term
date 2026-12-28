use crate::helpers::*;
use serde_json::{json, Value};
use std::fs;
use std::os::unix::fs::{MetadataExt, PermissionsExt};
use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

#[test]
fn open_tab_limit_preserves_existing_tabs_and_allows_one_create_in_the_last_slot() {
    let home = make_temp_dir("agentsterm-tab-limit");
    let app_home = home.join(".agents-term");
    let tabs: Vec<_> = (1..=11)
        .map(|id| json!({ "id": format!("old_{id}"), "agent": "claude", "status": "done" }))
        .collect();
    let history = json!([{ "id": "msg_1", "role": "user", "text": "Saved conversation" }]);
    let mut messages_by_tab = serde_json::Map::new();
    messages_by_tab.insert("old_11".to_string(), history.clone());
    seed_split_workspace(&app_home, Some("old_11"), &tabs, &[], &messages_by_tab);

    let daemon = TestDaemon::start(&home, None);
    let create = || daemon.api("POST", "/api/tabs", Some(json!({ "agent": "shell" })));
    for (count, close_id) in [(11, "old_1"), (10, "old_2")] {
        let (_, listing) = daemon.api("GET", "/api/tabs", None);
        assert_eq!(listing["tabs"].as_array().unwrap().len(), count);
        assert_eq!(listing["activeTabId"], "old_11");
        let (status, body) = create();
        assert_eq!(status, 409);
        assert!(body["error"].as_str().unwrap().contains("10 open tabs"));
        assert_eq!(daemon.api("GET", "/api/tabs", None).1, listing);
        assert_eq!(
            daemon
                .api("DELETE", &format!("/api/tabs/{close_id}"), None)
                .0,
            200
        );
    }

    let mut statuses = thread::scope(|scope| {
        let other = scope.spawn(create);
        [create().0, other.join().unwrap().0]
    });
    statuses.sort();
    assert_eq!(statuses, [200, 409]);
    let (_, listing) = daemon.api("GET", "/api/tabs", None);
    assert_eq!(listing["tabs"].as_array().unwrap().len(), 10);
    let (_, transcript) = daemon.api("GET", "/api/tabs/old_11/messages", None);
    let msgs = transcript["messages"].as_array().unwrap();
    assert_eq!(msgs.len(), 1);
    assert_eq!(msgs[0]["id"], "msg_1");
    assert_eq!(msgs[0]["role"], "user");
    assert_eq!(msgs[0]["text"], "Saved conversation");
    drop(daemon);
}

#[test]
fn recently_closed_tab_can_be_revived_across_restart_with_history_and_session_ref() {
    let home = make_temp_dir("agentsterm-rs-revive");
    let app_home = home.join(".agents-term");
    let history = json!([
        { "id": "m1", "tabId": "tab_save", "role": "user", "text": "Fix login bug", "status": "complete" },
        { "id": "m2", "tabId": "tab_save", "role": "assistant", "text": "Fixed login bug.", "status": "complete" }
    ]);
    let open_tabs = vec![json!({
        "id": "tab_save",
        "title": "Claude · repo",
        "agent": "claude",
        "cwd": home.to_string_lossy(),
        "permissionMode": "full-access",
        "model": "sonnet",
        "systemPrompt": "Keep it short",
        "status": "idle",
        "sessionRef": { "kind": "claude", "value": "sess-revive-1" },
        "taskSummary": "Fix login bug",
        "lastMessagePreview": "Fixed login bug.",
        "queuedMessages": [],
        "createdAt": 1000,
        "updatedAt": 2000
    })];
    let mut messages_by_tab = serde_json::Map::new();
    messages_by_tab.insert("tab_save".to_string(), history.clone());
    seed_split_workspace(
        &app_home,
        Some("tab_save"),
        &open_tabs,
        &[],
        &messages_by_tab,
    );

    let daemon1 = TestDaemon::start(&home, None);
    let (st, del_body) = daemon1.api("DELETE", "/api/tabs/tab_save", None);
    assert_eq!(st, 200);
    assert_eq!(del_body["closedTab"]["id"].as_str(), Some("tab_save"));
    assert!(del_body["closedTab"]["closedAt"].as_i64().unwrap_or(0) > 0);
    assert!(del_body.get("closedTabs").is_none());
    assert_eq!(del_body["prunedTabIds"], json!([]));
    assert!(del_body["closedTab"].get("sessionRef").is_none());

    let (st, listing) = daemon1.api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert!(listing["tabs"].as_array().unwrap().is_empty());
    assert_eq!(listing["closedTabs"].as_array().unwrap().len(), 1);
    drop(daemon1);

    // Restart daemon and confirm the recently closed tab + history survived on disk.
    let daemon2 = TestDaemon::start(&home, None);
    let (st, closed_resp) = daemon2.api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    assert_eq!(closed_resp["closedTabs"].as_array().unwrap().len(), 1);
    assert_eq!(
        closed_resp["closedTabs"][0]["id"].as_str(),
        Some("tab_save")
    );

    let (st, revived) = daemon2.api("POST", "/api/tabs/closed/tab_save/revive", Some(json!({})));
    assert_eq!(st, 200);
    assert_eq!(revived["tab"]["id"].as_str(), Some("tab_save"));
    assert!(revived["tab"].get("closedAt").is_none());
    assert_eq!(
        revived["tab"]["sessionRef"]["value"].as_str(),
        Some("sess-revive-1")
    );
    assert_eq!(revived["tab"]["model"].as_str(), Some("sonnet"));
    let assert_saved_history = |msgs: &Value| {
        let arr = msgs.as_array().unwrap();
        assert_eq!(arr.len(), 2);
        assert_eq!(arr[0]["id"], "m1");
        assert_eq!(arr[0]["tabId"], "tab_save");
        assert_eq!(arr[0]["role"], "user");
        assert_eq!(arr[0]["text"], "Fix login bug");
        assert_eq!(arr[0]["status"], "complete");
        assert_eq!(arr[1]["id"], "m2");
        assert_eq!(arr[1]["tabId"], "tab_save");
        assert_eq!(arr[1]["role"], "assistant");
        assert_eq!(arr[1]["text"], "Fixed login bug.");
        assert_eq!(arr[1]["status"], "complete");
    };
    assert_saved_history(&revived["messages"]);
    assert!(revived.get("closedTabs").is_none());

    let (st, transcript) = daemon2.api("GET", "/api/tabs/tab_save/messages", None);
    assert_eq!(st, 200);
    assert_saved_history(&transcript["messages"]);

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn closed_tab_retention_discards_after_one_day_and_beyond_last_50() {
    let home = make_temp_dir("agentsterm-rs-retention");
    let app_home = home.join(".agents-term");

    let now_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as i64;
    let one_day_ms: i64 = 24 * 60 * 60 * 1000;

    let mut closed_tabs = Vec::new();
    let mut messages_by_tab = serde_json::Map::new();

    // Two expired tabs: 25 hours old and exactly 24 hours old.
    for (id, age_ms) in [
        ("expired_25h", one_day_ms + 3_600_000),
        ("expired_24h", one_day_ms),
    ] {
        closed_tabs.push(json!({
            "id": id,
            "title": id,
            "agent": "claude",
            "cwd": home.to_string_lossy(),
            "status": "idle",
            "closedAt": now_ms - age_ms,
        }));
        messages_by_tab.insert(
            id.to_string(),
            json!([{ "id": "m", "tabId": id, "role": "user", "text": "old" }]),
        );
    }

    // 55 recent closed tabs (closed 1..=55 minutes ago): only the 50 most recent survive.
    for i in 1..=55i64 {
        let id = format!("recent_{i:02}");
        closed_tabs.push(json!({
            "id": id,
            "title": format!("Recent {i}"),
            "agent": "agy",
            "cwd": home.to_string_lossy(),
            "status": "idle",
            "closedAt": now_ms - i * 60_000,
        }));
        messages_by_tab.insert(
            id.clone(),
            json!([{ "id": "m", "tabId": id, "role": "user", "text": "hi" }]),
        );
    }

    let open_tabs = vec![json!({
        "id": "open_1",
        "title": "Open 1",
        "agent": "shell",
        "cwd": home.to_string_lossy(),
        "status": "idle"
    })];
    seed_split_workspace(
        &app_home,
        Some("open_1"),
        &open_tabs,
        &closed_tabs,
        &messages_by_tab,
    );

    let daemon = TestDaemon::start(&home, None);
    let (st, closed_resp) = daemon.api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    let arr = closed_resp["closedTabs"].as_array().unwrap();
    assert_eq!(arr.len(), 50);
    assert_eq!(arr[0]["id"].as_str(), Some("recent_01"));
    assert_eq!(arr[49]["id"].as_str(), Some("recent_50"));

    // Expired and >50 evicted tabs cannot be revived and had their per-tab folders purged from disk.
    let tabs_root = app_home.join("agents_tabs");
    for discarded in ["expired_25h", "expired_24h", "recent_51", "recent_55"] {
        let (rev_st, _) = daemon.api(
            "POST",
            &format!("/api/tabs/closed/{discarded}/revive"),
            Some(json!({})),
        );
        assert_eq!(rev_st, 404, "expected {discarded} to be discarded forever");
        assert!(
            !tabs_root.join(discarded).exists(),
            "expected per-tab folder for {discarded} to be deleted"
        );
    }
    assert!(tabs_root.join("recent_50/messages.jsonl").is_file());

    // Closing one more open tab pushes recent_50 out beyond the last 50.
    let (st, del) = daemon.api("DELETE", "/api/tabs/open_1", None);
    assert_eq!(st, 200);
    assert!(del.get("closedTabs").is_none());
    assert_eq!(del["prunedTabIds"], json!(["recent_50"]));
    let (_, listing) = daemon.api("GET", "/api/tabs/closed", None);
    let updated_closed = listing["closedTabs"].as_array().unwrap();
    assert_eq!(updated_closed.len(), 50);
    assert_eq!(updated_closed[0]["id"].as_str(), Some("open_1"));
    assert_eq!(updated_closed[49]["id"].as_str(), Some("recent_49"));

    let (rev_st, _) = daemon.api("POST", "/api/tabs/closed/recent_50/revive", Some(json!({})));
    assert_eq!(rev_st, 404);

    // Wait for debounced save and confirm recent_50's per-tab directory was removed.
    let deadline = Instant::now() + Duration::from_secs(3);
    while tabs_root.join("recent_50").exists() && Instant::now() < deadline {
        thread::sleep(Duration::from_millis(50));
    }
    assert!(!tabs_root.join("recent_50").exists());

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn revive_closed_tab_respects_open_tab_limit_without_losing_closed_tab() {
    let home = make_temp_dir("agentsterm-rs-revive-limit");
    let app_home = home.join(".agents-term");

    let now_ms = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap()
        .as_millis() as i64;
    let open_tabs: Vec<_> = (1..=10)
        .map(|i| {
            json!({
                "id": format!("open_{i}"),
                "title": format!("Open {i}"),
                "agent": "shell",
                "cwd": home.to_string_lossy(),
                "status": "idle"
            })
        })
        .collect();
    let closed_tabs = vec![json!({
        "id": "closed_target",
        "title": "Accidental Close",
        "agent": "claude",
        "cwd": home.to_string_lossy(),
        "status": "idle",
        "closedAt": now_ms - 5_000
    })];
    let mut messages_by_tab = serde_json::Map::new();
    messages_by_tab.insert(
        "closed_target".to_string(),
        json!([{ "id": "m1", "tabId": "closed_target", "role": "user", "text": "Keep me" }]),
    );
    seed_split_workspace(
        &app_home,
        Some("open_1"),
        &open_tabs,
        &closed_tabs,
        &messages_by_tab,
    );

    let daemon = TestDaemon::start(&home, None);
    let (st, err_body) = daemon.api(
        "POST",
        "/api/tabs/closed/closed_target/revive",
        Some(json!({})),
    );
    assert_eq!(st, 409);
    assert!(err_body["error"].as_str().unwrap().contains("10 open tabs"));

    // Closed tab must still be preserved after a 409 rejection.
    let (st, closed_resp) = daemon.api("GET", "/api/tabs/closed", None);
    assert_eq!(st, 200);
    assert_eq!(closed_resp["closedTabs"].as_array().unwrap().len(), 1);
    assert_eq!(
        closed_resp["closedTabs"][0]["id"].as_str(),
        Some("closed_target")
    );

    // Close one open tab to make room, then revive succeeds.
    assert_eq!(daemon.api("DELETE", "/api/tabs/open_1", None).0, 200);
    let (st, revived) = daemon.api(
        "POST",
        "/api/tabs/closed/closed_target/revive",
        Some(json!({})),
    );
    assert_eq!(st, 200);
    assert_eq!(revived["tab"]["id"].as_str(), Some("closed_target"));
    assert_eq!(revived["messages"].as_array().unwrap().len(), 1);

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn split_per_tab_storage_rewrites_only_dirty_tab_and_cleans_orphans() {
    let home = make_temp_dir("agentsterm-split-store");
    let custom_app_home = home.join("state-root");
    let orphan_dir = custom_app_home.join("agents_tabs/orphan_stale_tab");
    fs::create_dir_all(&orphan_dir).unwrap();
    fs::write(orphan_dir.join("messages.jsonl"), "").unwrap();
    seed_split_workspace(&custom_app_home, None, &[], &[], &serde_json::Map::new());

    let fake_bin = home.join("fake-bin");
    write_fake_claude(&fake_bin, &home.join("args.log"));
    let daemon = TestDaemon::start_with_app_home(&home, Some(&custom_app_home), Some(&fake_bin));

    // Orphaned per-tab directory should be cleaned up on startup.
    assert!(
        !orphan_dir.exists(),
        "Orphaned tab directory should be pruned during startup recovery"
    );

    assert_eq!(
        fs::read(custom_app_home.join("docs/agents_debugging_tips.md")).unwrap(),
        include_bytes!("../../../docs/agents_debugging_tips.md").as_slice()
    );

    // Verify /api/info exposes protocolVersion/commit/buildHash/runtime and custom system prompt.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200);
    assert_eq!(info["protocolVersion"].as_u64(), Some(1));
    assert_eq!(info["runtime"].as_str(), Some("rust"));
    assert!(!info["commit"].as_str().unwrap_or("").is_empty());
    assert!(!info["buildHash"].as_str().unwrap_or("").is_empty());
    let sp = info["defaultSystemPrompt"].as_str().unwrap_or("");
    assert!(sp.contains(
        &custom_app_home
            .join("live-debugging.md")
            .display()
            .to_string()
    ));
    assert!(sp.contains(
        &custom_app_home
            .join("debug-dumps/latest")
            .display()
            .to_string()
    ));

    // Create two tabs and run a turn in each so both have messages.jsonl on disk.
    let (st, t1) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "title": "Tab A" })),
    );
    assert_eq!(st, 200);
    let tab_a = t1["tab"]["id"].as_str().unwrap().to_string();
    let (st, t2) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "title": "Tab B" })),
    );
    assert_eq!(st, 200);
    let tab_b = t2["tab"]["id"].as_str().unwrap().to_string();

    for (tid, marker) in [(&tab_a, "ALPHA"), (&tab_b, "BETA")] {
        assert_eq!(
            daemon
                .api(
                    "POST",
                    &format!("/api/tabs/{tid}/messages"),
                    Some(json!({ "text": format!("echo {marker}") }))
                )
                .0,
            200
        );
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tid}/messages"), None);
            if resp["tab"]["status"].as_str() == Some("idle")
                && resp["messages"].as_array().map(|a| a.len()).unwrap_or(0) >= 2
            {
                break;
            }
            assert!(Instant::now() < deadline, "Tab {tid} did not settle");
            thread::sleep(Duration::from_millis(50));
        }
    }

    let tabs_root = custom_app_home.join("agents_tabs");
    let tab_a_msgs = tabs_root.join(&tab_a).join("messages.jsonl");
    let tab_b_msgs = tabs_root.join(&tab_b).join("messages.jsonl");
    let ws_file = tabs_root.join("workspace.json");
    let index_file = tabs_root.join("tabs.jsonl");

    // Store writes are debounced asynchronously, so wait for the persisted files to settle on disk.
    let wait_for_persisted_messages = |path: &Path, min_count: usize, expected_text: &str| {
        let deadline = Instant::now() + Duration::from_secs(5);
        loop {
            if let Ok(raw) = fs::read_to_string(path) {
                let mut by_id = std::collections::HashMap::<String, Value>::new();
                let mut order = Vec::<String>::new();
                let mut ok = true;
                for line in raw.lines().filter(|l| !l.trim().is_empty()) {
                    if let Ok(v) = serde_json::from_str::<Value>(line) {
                        if let Some(id) = v.get("id").and_then(Value::as_str) {
                            if !by_id.contains_key(id) {
                                order.push(id.to_string());
                            }
                            by_id.insert(id.to_string(), v);
                        } else {
                            ok = false;
                            break;
                        }
                    } else {
                        ok = false;
                        break;
                    }
                }
                if ok && order.len() >= min_count {
                    let last_complete = order
                        .last()
                        .and_then(|id| by_id.get(id))
                        .and_then(|m| m.get("status"))
                        .and_then(Value::as_str)
                        == Some("complete");
                    if last_complete && raw.contains(expected_text) {
                        return;
                    }
                }
            }
            assert!(
                Instant::now() < deadline,
                "Timed out waiting for {} to flush at least {} messages containing {}",
                path.display(),
                min_count,
                expected_text
            );
            thread::sleep(Duration::from_millis(25));
        }
    };
    wait_for_persisted_messages(&tab_a_msgs, 2, "ALPHA");
    wait_for_persisted_messages(&tab_b_msgs, 2, "BETA");
    let index_deadline = Instant::now() + Duration::from_secs(5);
    while !ws_file.is_file() || !index_file.is_file() {
        assert!(
            Instant::now() < index_deadline,
            "workspace.json or tabs.jsonl did not flush"
        );
        thread::sleep(Duration::from_millis(25));
    }
    assert!(ws_file.is_file());
    assert!(index_file.is_file());
    assert!(tab_a_msgs.is_file());
    assert!(tab_b_msgs.is_file());
    assert!(!custom_app_home.join("state.json").exists());

    // Check permissions: 0700 on agents_tabs & <tab_id>, 0600 on workspace.json, tabs.jsonl, messages.jsonl.
    assert_eq!(
        fs::metadata(&tabs_root).unwrap().permissions().mode() & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(tabs_root.join(&tab_a))
            .unwrap()
            .permissions()
            .mode()
            & 0o777,
        0o700
    );
    assert_eq!(
        fs::metadata(&ws_file).unwrap().permissions().mode() & 0o777,
        0o600
    );
    assert_eq!(
        fs::metadata(&index_file).unwrap().permissions().mode() & 0o777,
        0o600
    );
    assert_eq!(
        fs::metadata(&tab_a_msgs).unwrap().permissions().mode() & 0o777,
        0o600
    );

    let ws_json: Value = serde_json::from_str(&fs::read_to_string(&ws_file).unwrap()).unwrap();
    assert_eq!(ws_json["schemaVersion"].as_u64(), Some(2));
    assert_eq!(ws_json["activeTabId"].as_str(), Some(tab_b.as_str()));

    // Updating Tab B must NOT touch Tab A's messages.jsonl or workspace.json, and should append
    // in place to Tab B's messages.jsonl (same inode, growing length).
    let tab_a_file_before = fs::File::open(&tab_a_msgs).unwrap();
    let tab_b_file_before = fs::File::open(&tab_b_msgs).unwrap();
    let ws_file_before = fs::File::open(&ws_file).unwrap();
    let tab_a_ino_before = tab_a_file_before.metadata().unwrap().ino();
    let tab_a_len_before = tab_a_file_before.metadata().unwrap().len();
    let tab_b_ino_before = tab_b_file_before.metadata().unwrap().ino();
    let tab_b_len_before = tab_b_file_before.metadata().unwrap().len();
    let ws_ino_before = ws_file_before.metadata().unwrap().ino();

    assert_eq!(
        daemon
            .api(
                "POST",
                &format!("/api/tabs/{tab_b}/messages"),
                Some(json!({ "text": "echo BETA_2" }))
            )
            .0,
        200
    );
    let deadline = Instant::now() + Duration::from_secs(5);
    loop {
        let (_, resp) = daemon.api("GET", &format!("/api/tabs/{tab_b}/messages"), None);
        if resp["tab"]["status"].as_str() == Some("idle")
            && resp["messages"].as_array().map(|a| a.len()).unwrap_or(0) >= 4
        {
            break;
        }
        assert!(
            Instant::now() < deadline,
            "Tab B second turn did not settle"
        );
        thread::sleep(Duration::from_millis(50));
    }
    wait_for_persisted_messages(&tab_b_msgs, 4, "BETA_2");

    assert_eq!(
        fs::metadata(&tab_a_msgs).unwrap().ino(),
        tab_a_ino_before,
        "Streaming updates in Tab B must not rewrite Tab A's messages.jsonl"
    );
    assert_eq!(
        fs::metadata(&tab_a_msgs).unwrap().len(),
        tab_a_len_before,
        "Streaming updates in Tab B must not modify Tab A's messages.jsonl"
    );
    assert_eq!(
        fs::metadata(&tab_b_msgs).unwrap().ino(),
        tab_b_ino_before,
        "Tab B's messages.jsonl should have been appended in place"
    );
    assert!(
        fs::metadata(&tab_b_msgs).unwrap().len() > tab_b_len_before,
        "Tab B's messages.jsonl should have grown after appending new messages"
    );
    assert_eq!(
        fs::metadata(&ws_file).unwrap().ino(),
        ws_ino_before,
        "Streaming updates in Tab B must not rewrite workspace.json"
    );
    let raw_b_msgs = fs::read_to_string(&tab_b_msgs).unwrap();
    assert!(
        raw_b_msgs.ends_with('\n') && raw_b_msgs.lines().count() >= 4,
        "messages.jsonl should be written as newline-delimited compact JSON objects, got:\n{raw_b_msgs}"
    );
    for line in raw_b_msgs.lines() {
        assert!(
            serde_json::from_str::<Value>(line).is_ok(),
            "each line in messages.jsonl must be valid compact JSON: {line}"
        );
    }
    drop(tab_a_file_before);
    drop(tab_b_file_before);
    drop(ws_file_before);

    // Closing Tab A marks it state=closed in tabs.jsonl while keeping its messages.jsonl for revive.
    assert_eq!(
        daemon.api("DELETE", &format!("/api/tabs/{tab_a}"), None).0,
        200
    );
    drop(daemon);

    let lines: Vec<Value> = fs::read_to_string(&index_file)
        .unwrap()
        .lines()
        .filter(|l| !l.trim().is_empty())
        .map(|l| serde_json::from_str(l).unwrap())
        .collect();
    let rec_a = lines
        .iter()
        .find(|v| v["id"].as_str() == Some(&tab_a))
        .unwrap();
    let rec_b = lines
        .iter()
        .find(|v| v["id"].as_str() == Some(&tab_b))
        .unwrap();
    assert_eq!(rec_a["state"].as_str(), Some("closed"));
    assert!(rec_a["closedAt"].as_i64().unwrap_or(0) > 0);
    assert_eq!(rec_b["state"].as_str(), Some("open"));
    assert!(rec_b.get("closedAt").is_none());
    assert!(tab_a_msgs.is_file());

    let _ = fs::remove_dir_all(&home);
}

#[test]
fn patch_tab_rejects_non_string_title_and_permission_mode() {
    let home = make_temp_dir("patch-tab-validation");
    let work = home.join("work");
    fs::create_dir_all(&work).unwrap();
    let daemon = TestDaemon::start(&home, None);

    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "agy",
            "title": "Original Title",
            "cwd": work.to_string_lossy(),
            "permissionMode": "full-access",
        })),
    );
    assert_eq!(st, 200, "create tab failed: {created}");
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    // Non-string title must fail with 400 and leave tab untouched.
    let (st, err_body) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": 12345 })),
    );
    assert_eq!(st, 400, "expected 400 for non-string title: {err_body}");

    // Non-string permissionMode must fail with 400 and leave tab untouched.
    let (st, err_body) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "permissionMode": { "bad": true } })),
    );
    assert_eq!(
        st, 400,
        "expected 400 for non-string permissionMode: {err_body}"
    );

    // Unrecognized enum strings must return HTTP 400 (never fall back silently).
    let (st, err_body) = daemon.api(
        "POST",
        "/api/tabs",
        Some(
            json!({ "agent": "claude", "cwd": home.to_string_lossy(), "permissionMode": "bogus" }),
        ),
    );
    assert_eq!(
        st, 400,
        "expected 400 for invalid permissionMode: {err_body}"
    );

    let (st, err_body) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "status": "bogus" })),
    );
    assert_eq!(st, 400, "expected 400 for invalid status: {err_body}");

    let (st, err_body) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "hello", "overridePermissionMode": "bogus" })),
    );
    assert_eq!(
        st, 400,
        "expected 400 for invalid overridePermissionMode: {err_body}"
    );

    // `/api/info` exposes short tab-badge `label` alongside full `name`.
    let (st, info) = daemon.api("GET", "/api/info", None);
    assert_eq!(st, 200, "GET /api/info failed: {info}");
    let agents = info["agents"].as_array().expect("agents array");
    let find_agent = |kind: &str| {
        agents
            .iter()
            .find(|a| a["type"].as_str() == Some(kind))
            .unwrap_or_else(|| panic!("missing agent {kind} in {info}"))
    };
    assert_eq!(find_agent("agy")["label"], "Antigravity");
    assert_eq!(find_agent("claude")["name"], "Claude Code");
    assert_eq!(find_agent("claude")["label"], "Claude");
    assert_eq!(find_agent("codex")["label"], "Codex");
    assert_eq!(find_agent("shell")["label"], "Shell");

    // Valid trimmed strings still succeed.
    let (st, patched) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": "  Renamed Title  ", "permissionMode": "  plan  " })),
    );
    assert_eq!(st, 200, "valid patch failed: {patched}");
    assert_eq!(patched["tab"]["title"], "Renamed Title");
    assert_eq!(patched["tab"]["permissionMode"], "plan");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn patch_tab_pins_unpins_preserves_across_partial_patch_and_clears_on_close() {
    let home = make_temp_dir("agentsterm-rs-pin-tab");
    let daemon = TestDaemon::start(&home, None);
    let tab_id = daemon.create_tab("claude", &home);

    // New tabs start unpinned.
    let (st, list) = daemon.api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert_eq!(list["tabs"][0]["pinned"].as_bool(), Some(false));

    // Pin the tab via PATCH.
    let (st, resp) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["pinned"].as_bool(), Some(true));

    // Partial PATCH (rename only) preserves pinned=true.
    let (st, resp) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "title": "Pinned Agent" })),
    );
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["title"].as_str(), Some("Pinned Agent"));
    assert_eq!(resp["tab"]["pinned"].as_bool(), Some(true));

    // Unpin via PATCH.
    let (st, resp) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "pinned": false })),
    );
    assert_eq!(st, 200);
    assert_eq!(resp["tab"]["pinned"].as_bool(), Some(false));

    // Re-pin, then close & revive: revived tab must be unpinned.
    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "pinned": true })),
    );
    assert_eq!(st, 200);
    let (st, _) = daemon.api("DELETE", &format!("/api/tabs/{tab_id}"), None);
    assert_eq!(st, 200);
    let (st, revived) = daemon.api("POST", &format!("/api/tabs/closed/{tab_id}/revive"), None);
    assert_eq!(st, 200);
    assert_eq!(revived["tab"]["pinned"].as_bool(), Some(false));

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn patch_tab_cannot_forge_interrupted_by_restart_true_and_can_dismiss_false() {
    let home = make_temp_dir("agentsterm-rs-patch-interrupted");
    let daemon = TestDaemon::start(&home, None);
    let tab_id = daemon.create_tab("claude", &home);

    let (st, initial) = daemon.api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert_eq!(
        initial["tabs"][0]["interruptedByRestart"].as_bool(),
        Some(false)
    );

    // Clients must not be able to forge interruptedByRestart=true via PATCH.
    let (st, forged) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "interruptedByRestart": true })),
    );
    assert_eq!(st, 200);
    assert_eq!(forged["tab"]["interruptedByRestart"].as_bool(), Some(false));

    // Wait for debounced store flush, then simulate a restart-interrupted tab on disk.
    let tabs_path = home
        .join(".agents-term")
        .join("agents_tabs")
        .join("tabs.jsonl");
    let deadline = Instant::now() + Duration::from_secs(5);
    while !tabs_path.is_file() {
        assert!(Instant::now() < deadline, "tabs.jsonl did not flush");
        thread::sleep(Duration::from_millis(25));
    }
    drop(daemon);
    let raw = fs::read_to_string(&tabs_path).unwrap();
    let patched = raw.replace(
        "\"interruptedByRestart\":false",
        "\"interruptedByRestart\":true",
    );
    assert_ne!(raw, patched);
    fs::write(&tabs_path, patched).unwrap();

    let daemon2 = TestDaemon::start(&home, None);
    let (st, listed) = daemon2.api("GET", "/api/tabs", None);
    assert_eq!(st, 200);
    assert_eq!(
        listed["tabs"][0]["interruptedByRestart"].as_bool(),
        Some(true)
    );

    // Dismissing via PATCH clears interruptedByRestart=false.
    let (st, dismissed) = daemon2.api(
        "PATCH",
        &format!("/api/tabs/{tab_id}"),
        Some(json!({ "interruptedByRestart": false })),
    );
    assert_eq!(st, 200);
    assert_eq!(
        dismissed["tab"]["interruptedByRestart"].as_bool(),
        Some(false)
    );

    drop(daemon2);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn patch_tab_cwd_allowed_before_first_message_updates_default_title_and_blocks_after_message_or_pty(
) {
    let home = make_temp_dir("agentsterm-rs-patch-cwd");
    let dir_a = home.join("alpha");
    let dir_b = home.join("beta");
    let dir_c = home.join("gamma");
    fs::create_dir_all(&dir_a).unwrap();
    fs::create_dir_all(&dir_b).unwrap();
    fs::create_dir_all(&dir_c).unwrap();
    let missing_dir = home.join("does-not-exist");

    let fake_bin = home.join("fake-bin");
    write_fake_claude(&fake_bin, &home.join("args.log"));
    let daemon = TestDaemon::start(&home, Some(&fake_bin));
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": dir_a.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    let agent_tab_id = created["tab"]["id"].as_str().unwrap().to_string();
    assert_eq!(created["tab"]["title"].as_str(), Some("Claude · alpha"));

    let (st, updated) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        Some(json!({ "cwd": dir_b.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    assert_eq!(
        updated["tab"]["cwd"].as_str(),
        Some(dir_b.to_string_lossy().as_ref())
    );
    assert_eq!(updated["tab"]["title"].as_str(), Some("Claude · beta"));

    // Invalid working directory is rejected with 400 and preserves previous cwd.
    let (st, _) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        Some(json!({ "cwd": missing_dir.to_string_lossy() })),
    );
    assert_eq!(st, 400);

    // Custom title is preserved when changing folder before first message.
    let (st, renamed) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        Some(json!({ "title": "My Custom Tab" })),
    );
    assert_eq!(st, 200);
    assert_eq!(renamed["tab"]["title"].as_str(), Some("My Custom Tab"));

    let (st, moved_custom) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        Some(json!({ "cwd": dir_c.to_string_lossy() })),
    );
    assert_eq!(st, 200);
    assert_eq!(
        moved_custom["tab"]["cwd"].as_str(),
        Some(dir_c.to_string_lossy().as_ref())
    );
    assert_eq!(moved_custom["tab"]["title"].as_str(), Some("My Custom Tab"));

    // 2. After the first message on an agent tab, PATCH cwd returns 409; same cwd is a no-op.
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{agent_tab_id}/messages"),
        Some(json!({ "text": "hello" })),
    );
    assert_eq!(st, 200);
    wait_for_tab_idle(&daemon, &agent_tab_id, Duration::from_secs(10));

    let (st, blocked) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        Some(json!({ "cwd": dir_a.to_string_lossy() })),
    );
    assert_eq!(st, 409, "Expected 409 after first message: {blocked}");

    let (st, noop) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{agent_tab_id}"),
        Some(json!({ "cwd": dir_c.to_string_lossy() })),
    );
    assert_eq!(st, 200, "No-op cwd patch should succeed: {noop}");

    // 3. Shell (PTY) tab always starts in home with default title "Terminal" and rejects PATCH cwd.
    let (st, pty_created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({
            "agent": "shell",
            "cwd": dir_a.to_string_lossy(),
        })),
    );
    assert_eq!(st, 200);
    let pty_tab_id = pty_created["tab"]["id"].as_str().unwrap().to_string();
    assert_eq!(
        pty_created["tab"]["cwd"].as_str(),
        Some(home.to_string_lossy().as_ref())
    );
    assert_eq!(pty_created["tab"]["title"].as_str(), Some("Terminal"));

    let (st, pty_patch) = daemon.api(
        "PATCH",
        &format!("/api/tabs/{pty_tab_id}"),
        Some(json!({ "cwd": dir_b.to_string_lossy() })),
    );
    assert_eq!(st, 400, "Expected 400 when patching PTY cwd: {pty_patch}");

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}

#[test]
fn issue_49_agent_cwd_tilde_expansion_validation_and_no_home_fallback() {
    let home = make_temp_dir("agentsterm-rs-49");
    let project = home.join("project");
    fs::create_dir_all(&project).unwrap();
    let plain_file = home.join("not-a-dir.txt");
    fs::write(&plain_file, "hello").unwrap();

    let fake_bin = home.join("fake-bin");
    fs::create_dir_all(&fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        r#"#!/usr/bin/env sh
printf '{"type":"stream_event","session_id":"sess-49","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"cwd=%s"}}}\n' "$(pwd)"
"#,
    );

    let daemon = TestDaemon::start(&home, Some(&fake_bin));

    // Missing absolute path fails POST /api/tabs with 400.
    let missing_abs = home.join("does-not-exist-49");
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": missing_abs.to_string_lossy() })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(
        err["error"]
            .as_str()
            .unwrap_or("")
            .contains(&missing_abs.display().to_string()),
        "expected missing path in error: {err}"
    );

    // Missing ~/path expands ~ and fails POST /api/tabs with 400.
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": "~/missing-sub" })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(
        err["error"]
            .as_str()
            .unwrap_or("")
            .contains(&home.join("missing-sub").display().to_string()),
        "expected expanded path in error: {err}"
    );

    // Existing file (not a directory) fails POST /api/tabs with 400.
    let (st, err) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": plain_file.to_string_lossy() })),
    );
    assert_eq!(st, 400, "{err}");
    assert!(
        err["error"]
            .as_str()
            .unwrap_or("")
            .contains(&plain_file.display().to_string()),
        "expected file path in error: {err}"
    );

    // Existing ~/project expands against HOME and executes inside <home>/project.
    let (st, created) = daemon.api(
        "POST",
        "/api/tabs",
        Some(json!({ "agent": "claude", "cwd": "~/project" })),
    );
    assert_eq!(st, 200, "{created}");
    assert_eq!(
        created["tab"]["cwd"].as_str(),
        Some(project.to_string_lossy().as_ref())
    );
    let tab_id = created["tab"]["id"].as_str().unwrap().to_string();

    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "check cwd" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&tab_id, 2);
    assert_eq!(settled["tab"]["status"].as_str(), Some("idle"));
    let msg1 = &settled["messages"].as_array().unwrap()[1];
    assert!(
        msg1["text"]
            .as_str()
            .unwrap_or("")
            .contains(project.to_string_lossy().as_ref()),
        "Expected agent cwd output to contain {}, got: {:?}",
        project.display(),
        msg1["text"]
    );

    // Removing the directory after tab creation fails the turn with an actionable error
    // naming the path and never silently falls back to or overwrites cwd with $HOME.
    fs::remove_dir_all(&project).unwrap();
    let (st, _) = daemon.api(
        "POST",
        &format!("/api/tabs/{tab_id}/messages"),
        Some(json!({ "text": "check cwd again" })),
    );
    assert_eq!(st, 200);
    let settled = daemon.wait_settled(&tab_id, 4);
    assert_eq!(settled["tab"]["status"].as_str(), Some("error"));
    assert_eq!(
        settled["tab"]["cwd"].as_str(),
        Some(project.to_string_lossy().as_ref()),
        "tab.cwd must not be overwritten with $HOME on missing cwd"
    );
    let msg2 = &settled["messages"].as_array().unwrap()[3];
    assert_eq!(msg2["status"].as_str(), Some("error"));
    assert!(
        msg2["error"]
            .as_str()
            .unwrap_or("")
            .contains(&project.display().to_string()),
        "expected missing cwd path in turn error: {msg2}"
    );

    drop(daemon);
    let _ = fs::remove_dir_all(&home);
}
