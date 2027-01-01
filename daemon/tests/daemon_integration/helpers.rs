pub(crate) use crate::common::daemon::{DaemonBuilder, TestDaemon};
pub(crate) use crate::common::http::send_http_with_headers;
pub(crate) use crate::common::ws::{
    raw_deflate_message, read_pty_until_contains, read_ws_event_of_type, TestWsClient, TestWsFrame,
};
pub(crate) use crate::common::{bin_path, free_port, make_temp_dir};

use crate::common;
use serde_json::{json, Value};
use std::fs;
use std::path::Path;
use std::thread;
use std::time::{Duration, Instant};

/// Exits a fake `claude` or `codex` when the daemon asks it for its models
/// (`claude -p --input-format ...` or `codex app-server ...`), so tests that log every launch
/// only see turns. The daemon then uses the models from local files.
pub(crate) const MODEL_QUERY_EXIT: &str =
    "case \"${1:-} ${2:-}\" in \"-p --input-format\"|\"app-server --stdio\") exit 0 ;; esac\n";

/// Writes an executable script. Fake `claude` and `codex` CLIs ignore model queries (see
/// [`MODEL_QUERY_EXIT`]).
pub(crate) fn write_exec(path: &Path, body: &str) {
    let is_agent_cli = matches!(
        path.file_name().and_then(|n| n.to_str()),
        Some("claude" | "codex")
    );
    let body = match body.split_once('\n') {
        Some((shebang, rest)) if is_agent_cli && shebang.starts_with("#!") => {
            format!("{shebang}\n{MODEL_QUERY_EXIT}{rest}")
        }
        _ => body.to_string(),
    };
    common::write_exec(path, &body);
}

pub(crate) fn seed_split_workspace(
    app_home: &Path,
    active_tab_id: Option<&str>,
    open_tabs: &[Value],
    closed_tabs: &[Value],
    messages_by_tab: &serde_json::Map<String, Value>,
) {
    let tabs_root = app_home.join("agents_tabs");
    fs::create_dir_all(&tabs_root).unwrap();
    fs::write(
        tabs_root.join("workspace.json"),
        json!({ "schemaVersion": 2, "activeTabId": active_tab_id }).to_string(),
    )
    .unwrap();
    let mut lines = String::new();
    for tab in open_tabs {
        let mut t = tab.clone();
        if let Some(obj) = t.as_object_mut() {
            obj.insert("state".into(), json!("open"));
        }
        lines.push_str(&t.to_string());
        lines.push('\n');
    }
    for tab in closed_tabs {
        let mut t = tab.clone();
        if let Some(obj) = t.as_object_mut() {
            obj.insert("state".into(), json!("closed"));
        }
        lines.push_str(&t.to_string());
        lines.push('\n');
    }
    fs::write(tabs_root.join("tabs.jsonl"), lines).unwrap();
    for (tab_id, msgs) in messages_by_tab {
        let tdir = tabs_root.join(tab_id);
        fs::create_dir_all(&tdir).unwrap();
        let mut jsonl = String::new();
        if let Some(arr) = msgs.as_array() {
            for msg in arr {
                jsonl.push_str(&msg.to_string());
                jsonl.push('\n');
            }
        }
        fs::write(tdir.join("messages.jsonl"), jsonl).unwrap();
    }
}

/// A minimal valid-looking PNG: the signature followed by filler bytes.
pub(crate) fn fake_png(fill: u8, len: usize) -> Vec<u8> {
    let mut bytes = b"\x89PNG\r\n\x1a\n".to_vec();
    bytes.resize(len.max(bytes.len()), fill);
    bytes
}

/// A fake `claude` that records its arguments and answers with one line of text. A prompt
/// containing `SLOW_TURN` keeps the turn running long enough to queue messages behind it.
pub(crate) fn write_fake_claude(fake_bin: &Path, args_log: &Path) {
    fs::create_dir_all(fake_bin).unwrap();
    write_exec(
        &fake_bin.join("claude"),
        &format!(
            r#"#!/usr/bin/env sh
printf '%s\n---\n' "$*" >> "{}"
case "$*" in
  *"SLOW_TURN"*) sleep 2 ;;
esac
printf '{{"type":"stream_event","session_id":"sess-att","event":{{"type":"content_block_delta","index":0,"delta":{{"type":"text_delta","text":"I see it."}}}}}}\n'
"#,
            args_log.display()
        ),
    );
}

pub(crate) fn wait_for_tab_idle(daemon: &TestDaemon, tab_id: &str, timeout: Duration) -> Value {
    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        let (st, resp) = daemon.api("GET", &format!("/api/tabs/{tab_id}/messages"), None);
        assert_eq!(st, 200);
        let status = resp["tab"]["status"].as_str().unwrap_or("");
        if status == "idle" || status == "done" || status == "error" {
            return resp;
        }
        thread::sleep(Duration::from_millis(40));
    }
    panic!("Timed out waiting for tab {tab_id} to become idle");
}
