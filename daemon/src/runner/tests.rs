use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::*;
use crate::harnesses;
use crate::harnesses::turn::{GenerationSample, TurnRequest, TurnSink};
use crate::protocol::{
    AgentSessionRef, ChatMessage, MessageSegment, SendMessageResponse, TabPatch, UsageStats,
    WsServerEvent,
};
use crate::store::StateStore;
use crate::sys::util::{rand_hex, MutexExt};

struct ScratchRunner {
    root: PathBuf,
    store: StateStore,
    runner: AgentRunner,
}

impl ScratchRunner {
    fn new() -> Self {
        let root = std::env::temp_dir().join(format!("agentsterm-runner-test-{}", rand_hex(12)));
        let store = StateStore::open_in(root.clone());
        let runner = AgentRunner::new(store.clone(), Arc::new(|_| {}));
        Self {
            root,
            store,
            runner,
        }
    }
}

impl Drop for ScratchRunner {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.root);
    }
}

#[tokio::test]
async fn finalize_turn_records_pure_generation_throughput_not_wall_time() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("claude-test"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let msg = ChatMessage {
        id: "m1".to_string(),
        tab_id: tab_id.clone(),
        role: "assistant".to_string(),
        text: "done".to_string(),
        thinking: Some(String::new()),
        tool_calls: Vec::new(),
        segments: vec![MessageSegment::text("done")],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: "streaming".to_string(),
        error: None,
        usage: None,
        created_at: 1,
        updated_at: 1,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: Some("claude-test".to_string()),
        sign_in_command: None,
    };
    env.store.add_message(&tab_id, msg.clone());
    let msg_arc = Arc::new(Mutex::new(msg));

    // 20 minutes wall time, but only 10 seconds pure LLM generation for 800 tokens = 80 tok/s.
    env.runner
        .finalize_turn(
            &tab_id,
            &msg_arc,
            false,
            Some(0),
            "",
            1_200_000,
            None,
            None,
            Some(UsageStats {
                input_tokens: Some(10),
                output_tokens: Some(800),
                cost_usd: Some(0.1),
                duration_ms: Some(1_200_000),
                ..Default::default()
            }),
            Vec::new(),
            Some(GenerationSample {
                output_tokens: 800,
                duration_ms: 10_000,
            }),
            None,
        )
        .await;

    let rates = env.store.throughput_rates();
    assert_eq!(rates.len(), 1);
    assert_eq!(rates[0].tokens_per_second, 80.0);
}

#[tokio::test]
async fn claude_session_usage_baseline_persists_across_turns_and_invalidates_on_interrupt() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let harness = harnesses::get("claude").expect("claude harness");

    let make_msg = |id: &str| ChatMessage {
        id: id.to_string(),
        tab_id: tab_id.clone(),
        role: "assistant".to_string(),
        text: "ok".to_string(),
        thinking: Some(String::new()),
        tool_calls: Vec::new(),
        segments: vec![MessageSegment::text("ok")],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: "streaming".to_string(),
        error: None,
        usage: None,
        created_at: 1,
        updated_at: 1,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: Some("sonnet".to_string()),
        sign_in_command: None,
    };

    // Turn 1: fresh Claude session, cumulative cost $0.01.
    let msg1 = make_msg("m1");
    env.store.add_message(&tab_id, msg1.clone());
    let msg1_arc = Arc::new(Mutex::new(msg1));
    let tab1 = env.store.get_tab(&tab_id).unwrap();
    let mut prepared1 = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        prior_session_usage: tab1.session_usage.clone(),
        tab: tab1,
        prompt: "hi".to_string(),
        cwd: "/work".to_string(),
        permission_mode: "full-access".to_string(),
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
    });
    let sink1 = TurnSink::new(env.runner.clone(), tab_id.clone(), msg1_arc.clone());
    prepared1.parser.handle_line(
        r#"{"type":"result","session_id":"sess-claude-1","duration_ms":1000,"total_cost_usd":0.01,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":20}}"#,
        &sink1,
    );
    let out1 = prepared1.parser.finish();
    env.runner
        .finalize_turn(
            &tab_id,
            &msg1_arc,
            false,
            Some(0),
            "",
            1000,
            out1.session_ref,
            None,
            out1.usage,
            out1.denied,
            out1.throughput,
            out1.session_usage,
        )
        .await;

    let tab_after_1 = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(
        tab_after_1
            .session_usage
            .as_ref()
            .and_then(|s| s.cost_usd_nanos),
        Some(10_000_000)
    );
    assert!(tab_after_1.session_usage.as_ref().is_some_and(|s| s.valid));

    // Turn 2: resumed Claude session, cumulative cost $0.03 -> per-message $0.02.
    let msg2 = make_msg("m2");
    env.store.add_message(&tab_id, msg2.clone());
    let msg2_arc = Arc::new(Mutex::new(msg2));
    let mut prepared2 = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        prior_session_usage: tab_after_1.session_usage.clone(),
        tab: tab_after_1,
        prompt: "next".to_string(),
        cwd: "/work".to_string(),
        permission_mode: "full-access".to_string(),
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
    });
    let sink2 = TurnSink::new(env.runner.clone(), tab_id.clone(), msg2_arc.clone());
    prepared2.parser.handle_line(
        r#"{"type":"result","session_id":"sess-claude-1","duration_ms":1500,"total_cost_usd":0.03,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":30}}"#,
        &sink2,
    );
    let out2 = prepared2.parser.finish();
    env.runner
        .finalize_turn(
            &tab_id,
            &msg2_arc,
            false,
            Some(0),
            "",
            1500,
            out2.session_ref,
            None,
            out2.usage,
            out2.denied,
            out2.throughput,
            out2.session_usage,
        )
        .await;

    let messages = env.store.get_messages(&tab_id);
    let u1 = messages[0].usage.as_ref().expect("msg1 usage");
    let u2 = messages[1].usage.as_ref().expect("msg2 usage");
    assert_eq!(u1.cost_usd, Some(0.01));
    assert_eq!(u1.session_cost_usd, Some(0.01));
    assert_eq!(u1.cached_input_tokens, Some(110));
    assert_eq!(u2.cost_usd, Some(0.02));
    assert_eq!(u2.session_cost_usd, Some(0.03));
    assert_eq!(u2.cached_input_tokens, Some(110));

    // Turn 3: interrupted mid-turn invalidates the stored baseline.
    let msg3 = make_msg("m3");
    env.store.add_message(&tab_id, msg3.clone());
    let msg3_arc = Arc::new(Mutex::new(msg3));
    let tab_after_2 = env.store.get_tab(&tab_id).unwrap();
    let prepared3 = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        prior_session_usage: tab_after_2.session_usage.clone(),
        tab: tab_after_2,
        prompt: "abort".to_string(),
        cwd: "/work".to_string(),
        permission_mode: "full-access".to_string(),
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
    });
    let out3 = prepared3.parser.finish();
    env.runner
        .finalize_turn(
            &tab_id,
            &msg3_arc,
            true,
            None,
            "",
            400,
            out3.session_ref,
            None,
            out3.usage,
            out3.denied,
            out3.throughput,
            out3.session_usage,
        )
        .await;
    let tab_after_3 = env.store.get_tab(&tab_id).unwrap();
    assert!(!tab_after_3.session_usage.as_ref().expect("baseline").valid);
}

#[tokio::test]
async fn signed_out_turn_is_stopped_and_offers_the_sign_in_command() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("agy", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
    env.store.add_message(&tab_id, msg.clone());
    let msg_arc = Arc::new(Mutex::new(msg.clone()));
    let turn = Arc::new(Mutex::new(ActiveTurn::new(
        msg.id.clone(),
        msg_arc.clone(),
        "agy".to_string(),
    )));
    env.runner
        .active
        .lock_recovered()
        .insert(tab_id.clone(), turn.clone());

    env.runner.stop_for_sign_in(&tab_id);
    {
        let t = turn.lock_recovered();
        assert!(t.sign_in_required);
        // No process yet: the stop is delivered as soon as it spawns.
        assert_eq!(t.signal_on_spawn, Some(libc::SIGTERM));
    }

    let stderr = "Authentication required. Please visit the URL to log in:\n  https://accounts.google.com/o/oauth2/auth?long";
    env.runner
        .finalize_turn(
            &tab_id,
            &msg_arc,
            false,
            None,
            stderr,
            500,
            None,
            None,
            None,
            Vec::new(),
            None,
            None,
        )
        .await;

    let stored = env.store.get_messages(&tab_id);
    let last = stored.last().unwrap();
    assert_eq!(last.status, "error");
    assert!(last.error.is_some());
    assert_eq!(last.sign_in_command.as_deref(), Some("agy"));
    let tab = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(tab.status, "blocked");
    assert_eq!(tab.status_detail.as_deref(), Some("Sign-in required"));
}

#[tokio::test]
async fn failed_turn_keeps_cli_reported_error_over_stderr_and_exit_code() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("codex", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let stderr = "Reading additional input from stdin...";
    let reported =
        "The 'gpt-retired' model is not supported when using Codex with a ChatGPT account.";
    for (parser_error, expected) in [(Some(reported), reported), (None, stderr)] {
        let mut msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
        msg.error = parser_error.map(str::to_string);
        env.store.add_message(&tab_id, msg.clone());
        let msg_arc = Arc::new(Mutex::new(msg.clone()));
        env.runner
            .finalize_turn(
                &tab_id,
                &msg_arc,
                false,
                Some(1),
                stderr,
                500,
                None,
                None,
                None,
                Vec::new(),
                None,
                None,
            )
            .await;
        let stored = env.store.get_messages(&tab_id);
        let last = stored.iter().find(|m| m.id == msg.id).unwrap();
        assert_eq!(last.status, "error");
        assert_eq!(last.error.as_deref(), Some(expected));
    }
}

#[test]
fn push_capped_tail_bounds_bytes_and_preserves_utf8_boundaries() {
    let mut buf = String::new();
    push_capped_tail(&mut buf, "abcdef", 4);
    assert_eq!(buf, "cdef");

    push_capped_tail(&mut buf, "gh", 4);
    assert_eq!(buf, "efgh");

    // Multi-byte UTF-8: each 'é' is 2 bytes; cap of 3 bytes must keep only the last 'é' (2 bytes).
    buf.clear();
    push_capped_tail(&mut buf, "ééé", 3);
    assert_eq!(buf, "é");

    // Appending across boundary also keeps valid UTF-8.
    buf = "aé".to_string(); // 3 bytes
    push_capped_tail(&mut buf, "bc", 3); // total 5 bytes -> drop >= 2 bytes (drops 'a' + 'é')
    assert_eq!(buf, "bc");
}

#[test]
fn bounded_line_splitter_discards_oversized_lines_and_resyncs() {
    let mut splitter = BoundedLineSplitter::new(8);
    let mut lines = Vec::new();
    splitter.push_chunk("ok1\r\n0123456789abcdef\nok2\n", |l| {
        lines.push(l.to_string())
    });
    assert_eq!(lines, vec!["ok1", "ok2"]);
    assert_eq!(splitter.dropped_lines(), 1);

    // Oversized line split across chunks should discard until '\n' then recover cleanly.
    lines.clear();
    splitter.push_chunk("12345", |l| lines.push(l.to_string()));
    splitter.push_chunk("67890", |l| lines.push(l.to_string()));
    splitter.push_chunk("still-too-long\nafter\ntail", |l| lines.push(l.to_string()));
    splitter.finish(|l| lines.push(l.to_string()));
    assert_eq!(lines, vec!["after", "tail"]);
    assert_eq!(splitter.dropped_lines(), 2);
}

#[test]
fn shell_output_tracker_truncates_cleanly_with_utf8_boundary_and_notice() {
    let mut tracker = ShellOutputTracker::new(1024);
    let first = tracker.push_chunk("hello\n").unwrap();
    assert_eq!(first, "```text\nhello\n");

    // Push a chunk that crosses the 1024-byte cap with a 3-byte char straddling the cut.
    let mut big = "a".repeat(1017); // 6 + 1017 = 1023 bytes
    big.push('€'); // 3 bytes -> straddles 1024
    big.push_str("trailing");
    let truncated = tracker.push_chunk(&big).unwrap();
    assert!(truncated.starts_with(&"a".repeat(1017)));
    assert!(!truncated.contains('€'));
    assert!(truncated.contains("\n```\n\n*Output truncated at 1 KiB."));

    // Subsequent chunks are ignored and close_fence is a no-op since fence is already closed.
    assert!(tracker.push_chunk("more output").is_none());
    assert!(tracker.close_fence().is_none());
}

#[test]
fn model_command_rejects_invalid_model_names_and_accepts_valid_ones() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    for bad in [
        "/model --dangerously-skip-permissions",
        "/model -m",
        "/model opus --extra",
        "/model opus\0bad",
    ] {
        let current = env.store.get_tab(&tab_id).unwrap();
        let resp = env.runner.start_turn(&current, bad, None, &[], &[]);
        match resp {
            SendMessageResponse::Immediate {
                assistant_message, ..
            } => {
                assert!(
                    assistant_message.text.contains("Invalid model name"),
                    "expected validation error for {bad:?}, got: {}",
                    assistant_message.text
                );
            }
            other => panic!("unexpected response for {bad:?}: {other:?}"),
        }
        assert_eq!(
            env.store.get_tab(&tab_id).unwrap().model.as_deref(),
            Some("sonnet"),
            "invalid /model must not modify tab.model"
        );
    }

    let current = env.store.get_tab(&tab_id).unwrap();
    let _ = env
        .runner
        .start_turn(&current, "/model claude-opus-5-5[1m]", None, &[], &[]);
    assert_eq!(
        env.store.get_tab(&tab_id).unwrap().model.as_deref(),
        Some("claude-opus-5-5[1m]")
    );
}

#[test]
fn persist_session_ref_rejects_invalid_session_ids() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("codex", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let mut current = None;

    for bad in ["", "--last", "-x", "bad id", "bad\nid", "bad\0id"] {
        env.runner
            .persist_session_ref(&tab_id, &mut current, "codex", bad);
        assert!(
            current.is_none(),
            "invalid session ID {bad:?} must not be accepted"
        );
        assert!(env.store.get_tab(&tab_id).unwrap().session_ref.is_none());
    }

    env.runner
        .persist_session_ref(&tab_id, &mut current, "codex", "thread-1234");
    assert_eq!(
        current.as_ref().map(|s| s.value.as_str()),
        Some("thread-1234")
    );
    assert_eq!(
        env.store
            .get_tab(&tab_id)
            .unwrap()
            .session_ref
            .as_ref()
            .map(|s| s.value.as_str()),
        Some("thread-1234")
    );
}

#[test]
fn run_harness_turn_rejects_invalid_persisted_model_and_session_id() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    // Simulate a tampered/legacy persisted tab with a dash-prefixed model name.
    let bad_model_tab = env
        .store
        .update_tab(
            &tab_id,
            TabPatch {
                model: Some(Some("--dangerously-skip-permissions".to_string())),
                ..Default::default()
            },
        )
        .unwrap();
    let msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
    env.store.add_message(&tab_id, msg.clone());
    let msg_arc = Arc::new(Mutex::new(msg));
    env.runner.run_harness_turn(
        harnesses::get("claude").unwrap(),
        bad_model_tab,
        msg_arc.clone(),
        "hi".to_string(),
        env.root.to_string_lossy().into_owned(),
        "plan".to_string(),
    );
    assert_eq!(msg_arc.lock_recovered().status, "error");
    assert!(msg_arc
        .lock_recovered()
        .error
        .as_deref()
        .unwrap_or("")
        .contains("Invalid model name"));
    assert!(!env.runner.is_running(&tab_id));

    // Simulate a tampered/legacy persisted tab with a dash-prefixed session ID.
    let bad_session_tab = env
        .store
        .update_tab(
            &tab_id,
            TabPatch {
                model: Some(None),
                session_ref: Some(Some(AgentSessionRef {
                    kind: "claude".to_string(),
                    value: "--resume-inject".to_string(),
                })),
                ..Default::default()
            },
        )
        .unwrap();
    let msg2 = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 2);
    env.store.add_message(&tab_id, msg2.clone());
    let msg2_arc = Arc::new(Mutex::new(msg2));
    env.runner.run_harness_turn(
        harnesses::get("claude").unwrap(),
        bad_session_tab,
        msg2_arc.clone(),
        "hi".to_string(),
        env.root.to_string_lossy().into_owned(),
        "plan".to_string(),
    );
    assert_eq!(msg2_arc.lock_recovered().status, "error");
    assert!(msg2_arc
        .lock_recovered()
        .error
        .as_deref()
        .unwrap_or("")
        .contains("Invalid session ID"));
    assert!(!env.runner.is_running(&tab_id));
}

#[tokio::test]
async fn active_turn_count_tracks_active_turns() {
    let env = ScratchRunner::new();
    assert_eq!(env.runner.active_turn_count(), 0);
    let tab = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let msg = AgentRunner::new_message(&tab.id, "assistant", "", "streaming", 1);
    let turn = Arc::new(Mutex::new(ActiveTurn::new(
        msg.id.clone(),
        Arc::new(Mutex::new(msg)),
        "claude".to_string(),
    )));
    env.runner
        .active
        .lock_recovered()
        .insert(tab.id.clone(), turn);
    assert_eq!(env.runner.active_turn_count(), 1);
    assert_eq!(
        env.runner.active_turn_count(),
        env.runner.active_tab_ids().len()
    );
    env.runner.kill_if_running(&tab.id).await;
    assert_eq!(env.runner.active_turn_count(), 0);
}

#[tokio::test]
async fn set_status_detail_emits_lightweight_tab_status_dedups_coalesces_and_skips_index_writes() {
    use std::sync::atomic::{AtomicUsize, Ordering};

    let root = std::env::temp_dir().join(format!("agentsterm-status-test-{}", rand_hex(12)));
    fs::create_dir_all(&root).unwrap();
    let index_writes = Arc::new(AtomicUsize::new(0));
    let iw = Arc::clone(&index_writes);
    let store = StateStore::open_with_writer(root.clone(), move |path, _bytes, _mode| {
        if path.file_name().and_then(|n| n.to_str()) == Some("tabs.jsonl") {
            iw.fetch_add(1, Ordering::SeqCst);
        }
        Ok(())
    });

    let events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let ev_sink = Arc::clone(&events);
    let runner = AgentRunner::new_with_status_throttle(
        store.clone(),
        Arc::new(move |ev| ev_sink.lock_recovered().push(ev)),
        Duration::from_millis(60),
    );

    let long_prompt = "x".repeat(1500);
    let tab = store
        .create_tab(
            "agy",
            Some("Busy Tab"),
            Some(&root.to_string_lossy()),
            Some("full-access"),
            Some("gemini-4-neon-high"),
            Some(&long_prompt),
            None,
        )
        .unwrap();
    let _ = store.update_tab(
        &tab.id,
        TabPatch {
            status: Some("working".to_string()),
            ..Default::default()
        },
    );
    store.save_now().unwrap();
    index_writes.store(0, Ordering::SeqCst);
    events.lock_recovered().clear();

    // 1. Leading edge emits immediately as lightweight TabStatus (no systemPrompt).
    runner.set_status_detail(&tab.id, "Running read_file: a.rs");
    {
        let captured = events.lock_recovered();
        assert_eq!(captured.len(), 1);
        let raw = serde_json::to_string(&captured[0]).unwrap();
        assert!(
            raw.contains("\"type\":\"tab_status\""),
            "expected tab_status frame, got {raw}"
        );
        assert!(
            !raw.contains(&long_prompt),
            "tab_status must not serialize systemPrompt"
        );
        assert!(
            raw.len() < 256,
            "tab_status frame too large: {}B",
            raw.len()
        );
    }

    // 2. Duplicate detail is a no-op (0 new frames).
    runner.set_status_detail(&tab.id, "Running read_file: a.rs");
    assert_eq!(events.lock_recovered().len(), 1);

    // 3. Burst within the 60ms throttle window coalesces to a single trailing TabStatus with
    //    the latest detail (in-memory store still reflects the latest detail immediately).
    runner.set_status_detail(&tab.id, "Running edit_file: b.rs");
    runner.set_status_detail(&tab.id, "Running edit_file: c.rs");
    runner.set_status_detail(&tab.id, "Running cargo test");
    assert_eq!(
        store.get_tab(&tab.id).unwrap().status_detail.as_deref(),
        Some("Running cargo test")
    );
    assert_eq!(
        events.lock_recovered().len(),
        1,
        "burst within throttle window should defer trailing emit"
    );

    tokio::time::sleep(Duration::from_millis(120)).await;
    {
        let captured = events.lock_recovered();
        assert_eq!(
            captured.len(),
            2,
            "expected exactly 1 trailing coalesced TabStatus, got {captured:?}"
        );
        match &captured[1] {
            WsServerEvent::TabStatus {
                tab_id,
                status,
                status_detail,
                ..
            } => {
                assert_eq!(tab_id, &tab.id);
                assert_eq!(status, "working");
                assert_eq!(status_detail.as_deref(), Some("Running cargo test"));
            }
            other => panic!("expected TabStatus, got {other:?}"),
        }
    }

    // 4. Ephemeral status_detail updates never dirtied tabs.jsonl on disk.
    store.save_now().unwrap();
    assert_eq!(
        index_writes.load(Ordering::SeqCst),
        0,
        "status_detail-only updates must not rewrite tabs.jsonl"
    );

    // 5. Structural TabUpdated cancels any pending trailing TabStatus so a stale "working"
    //    status can never arrive after the tab transitions to "idle".
    tokio::time::sleep(Duration::from_millis(80)).await;
    events.lock_recovered().clear();
    runner.set_status_detail(&tab.id, "Step 1");
    runner.set_status_detail(&tab.id, "Step 2 (pending trailing)");
    assert_eq!(events.lock_recovered().len(), 1);

    let done_tab = store
        .update_tab(
            &tab.id,
            TabPatch {
                status: Some("idle".to_string()),
                status_detail: Some(None),
                ..Default::default()
            },
        )
        .unwrap();
    runner.broadcast_tab_updated(done_tab, true);

    tokio::time::sleep(Duration::from_millis(120)).await;
    {
        let captured = events.lock_recovered();
        assert_eq!(
            captured.len(),
            2,
            "pending trailing TabStatus must be cancelled by structural TabUpdated: {captured:?}"
        );
        assert!(matches!(
            &captured[1],
            WsServerEvent::TabUpdated { tab } if tab.status == "idle" && tab.status_detail.is_none()
        ));
    }

    let _ = fs::remove_dir_all(&root);
}

#[tokio::test]
async fn run_spawned_process_cancels_escalation_when_child_exits_before_stdio_eof() {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::time::Instant;

    let env = ScratchRunner::new();
    fs::create_dir_all(&env.root).unwrap();
    let tab = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let msg = AgentRunner::new_message(&tab_id, "assistant", "", "streaming", 1);
    env.store.add_message(&tab_id, msg.clone());
    let msg_arc = Arc::new(Mutex::new(msg.clone()));

    let escalation_fired = Arc::new(AtomicBool::new(false));
    let fired_bg = Arc::clone(&escalation_fired);
    let mut active_turn = ActiveTurn::new(msg.id.clone(), msg_arc.clone(), "claude".to_string());
    // Simulate an active interrupt escalation timer scheduled to fire in 250ms.
    active_turn.escalation_handle = Some(tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(250)).await;
        fired_bg.store(true, Ordering::SeqCst);
    }));
    let active_arc = Arc::new(Mutex::new(active_turn));
    env.runner
        .active
        .lock_recovered()
        .insert(tab_id.clone(), active_arc.clone());

    let sh_bin =
        crate::sys::config::resolve_system_binary("sh").unwrap_or_else(|| "/bin/sh".to_string());
    // Child exits immediately while a grandchild keeps stdout open for 600ms (past the 250ms
    // escalation timer). The timer must be cancelled as soon as the child exits, not at EOF.
    let argv = vec![
        sh_bin,
        "-c".to_string(),
        "sleep 0.6 & echo child_exiting; exit 0".to_string(),
    ];
    let saw_stdout = Arc::new(AtomicBool::new(false));
    let saw_stdout_bg = Arc::clone(&saw_stdout);
    let exit_code_seen = Arc::new(Mutex::new(None));
    let exit_code_bg = Arc::clone(&exit_code_seen);
    let active_check = Arc::clone(&active_arc);

    let runner_bg = env.runner.clone();
    let tid_bg = tab_id.clone();
    let active_bg = Arc::clone(&active_arc);
    let msg_bg = Arc::clone(&msg_arc);
    let cwd_bg = env.root.to_string_lossy().into_owned();
    let started = Instant::now();
    let proc_task = tokio::spawn(async move {
        runner_bg
            .run_spawned_process(
                tid_bg,
                active_bg,
                msg_bg,
                argv,
                cwd_bg,
                "test".to_string(),
                move |chunk| {
                    if chunk.contains("child_exiting") {
                        saw_stdout_bg.store(true, Ordering::SeqCst);
                    }
                },
                |_| {},
                move |code, _interrupted| async move {
                    *exit_code_bg.lock_recovered() = code;
                },
            )
            .await;
    });

    let poll_deadline = Instant::now() + Duration::from_secs(2);
    let mut cleared_at = None;
    while Instant::now() < poll_deadline {
        {
            let t = active_check.lock_recovered();
            if t.escalation_handle.is_none() && t.pid.is_none() {
                cleared_at = Some(started.elapsed());
                break;
            }
        }
        tokio::time::sleep(Duration::from_millis(10)).await;
    }
    let cleared_elapsed =
        cleared_at.expect("escalation timer and pid must clear immediately when child exits");
    assert!(
        cleared_elapsed < Duration::from_millis(450),
        "expected escalation to cancel before grandchild's 600ms EOF, took {cleared_elapsed:?}"
    );
    // Wait for the grandchild holding stdout open to finish and close stdout.
    proc_task.await.unwrap();
    assert!(saw_stdout.load(Ordering::SeqCst), "expected child stdout");
    assert_eq!(*exit_code_seen.lock_recovered(), Some(0));
    assert!(
        !escalation_fired.load(Ordering::SeqCst),
        "cancelled escalation timer must never fire while grandchild holds stdio open"
    );
}
