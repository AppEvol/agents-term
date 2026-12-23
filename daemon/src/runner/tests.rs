//! Scenario tests for [`AgentRunner`] and its submodules.

use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use super::harness_process::{
    poll_parser_idle_file, SpawnHarnessRequest, StartTurnRequest, StdoutIdlePoll,
};
use super::lifecycle::TurnOutcome;
use super::status::StatusCoalescer;
use super::turns::{ActiveTurn, TakeTurnResult, TurnRegistry, TurnStreamFilters};
use super::*;
use crate::harnesses;
use crate::harnesses::turn::{GenerationSample, TurnRequest, TurnSink};
use crate::protocol::{
    AgentSessionRef, ChatMessage, MessageRole, MessageSegment, MessageStatus, PermissionMode,
    SendMessageResponse, ShellMode, TabPatch, TabStatus, UsageStats, WsServerEvent,
};
use crate::store::StateStore;
use crate::sys::util::{MutexExt, TempDirGuard};

struct ScratchRunner {
    root: PathBuf,
    store: StateStore,
    runner: AgentRunner,
    // Dropped last so `runner` and `store` stop the writer thread before cleanup.
    _cleanup: TempDirGuard,
}

impl ScratchRunner {
    fn new() -> Self {
        let cleanup = TempDirGuard::uncreated("agentsterm-runner-test");
        let root = cleanup.0.clone();
        let store = StateStore::open_in(root.clone());
        let runner = AgentRunner::new(store.clone(), Arc::new(|_| {}));
        Self {
            _cleanup: cleanup,
            root,
            store,
            runner,
        }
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
        role: MessageRole::Assistant,
        text: "done".to_string(),
        thinking: Some(String::new()),
        tool_calls: Vec::new(),
        segments: vec![MessageSegment::text("done")],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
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
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);

    // 20 minutes wall time, but only 10 seconds pure LLM generation for 800 tokens = 80 tok/s.
    env.runner
        .finalize_turn(
            &tab_id,
            &msg_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 1_200_000,
                usage: Some(UsageStats {
                    input_tokens: Some(10),
                    output_tokens: Some(800),
                    cost_usd: Some(0.1),
                    duration_ms: Some(1_200_000),
                    ..Default::default()
                }),
                throughput: Some(GenerationSample {
                    output_tokens: 800,
                    duration_ms: 10_000,
                }),
                ..Default::default()
            },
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
        role: MessageRole::Assistant,
        text: "ok".to_string(),
        thinking: Some(String::new()),
        tool_calls: Vec::new(),
        segments: vec![MessageSegment::text("ok")],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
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
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };

    // Turn 1: fresh Claude session, cumulative cost $0.01.
    let msg1 = make_msg("m1");
    let msg1_id = msg1.id.clone();
    env.store.add_message(&tab_id, msg1);
    let tab1 = env.store.get_tab(&tab_id).unwrap();
    let mut prepared1 = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        prior_session_usage: tab1.session_usage.clone(),
        tab: tab1,
        prompt: "hi".to_string(),
        cwd: "/work".to_string(),
        permission_mode: PermissionMode::FullAccess,
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
    });
    let sink1 = TurnSink::new(env.runner.clone(), tab_id.clone(), msg1_id.clone());
    prepared1.parser.handle_line(
        r#"{"type":"result","session_id":"sess-claude-1","duration_ms":1000,"total_cost_usd":0.01,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":20}}"#,
        &sink1,
    );
    let out1 = prepared1.parser.finish();
    env.runner
        .finalize_turn(
            &tab_id,
            &msg1_id,
            TurnOutcome::from_harness(false, Some(0), String::new(), 1000, out1),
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
    let msg2_id = msg2.id.clone();
    env.store.add_message(&tab_id, msg2);
    let mut prepared2 = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        prior_session_usage: tab_after_1.session_usage.clone(),
        tab: tab_after_1,
        prompt: "next".to_string(),
        cwd: "/work".to_string(),
        permission_mode: PermissionMode::FullAccess,
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
    });
    let sink2 = TurnSink::new(env.runner.clone(), tab_id.clone(), msg2_id.clone());
    prepared2.parser.handle_line(
        r#"{"type":"result","session_id":"sess-claude-1","duration_ms":1500,"total_cost_usd":0.03,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":30}}"#,
        &sink2,
    );
    let out2 = prepared2.parser.finish();
    env.runner
        .finalize_turn(
            &tab_id,
            &msg2_id,
            TurnOutcome::from_harness(false, Some(0), String::new(), 1500, out2),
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
    let msg3_id = msg3.id.clone();
    env.store.add_message(&tab_id, msg3);
    let tab_after_2 = env.store.get_tab(&tab_id).unwrap();
    let prepared3 = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        prior_session_usage: tab_after_2.session_usage.clone(),
        tab: tab_after_2,
        prompt: "abort".to_string(),
        cwd: "/work".to_string(),
        permission_mode: PermissionMode::FullAccess,
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
    });
    let out3 = prepared3.parser.finish();
    env.runner
        .finalize_turn(
            &tab_id,
            &msg3_id,
            TurnOutcome::from_harness(true, None, String::new(), 400, out3),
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
    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);
    let turn = Arc::new(Mutex::new(ActiveTurn::new(
        msg_id.clone(),
        "agy".to_string(),
    )));
    env.runner.turns.insert(tab_id.clone(), turn.clone());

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
            &msg_id,
            TurnOutcome {
                stderr_text: stderr.to_string(),
                duration_ms: 500,
                ..Default::default()
            },
        )
        .await;

    let stored = env.store.get_messages(&tab_id);
    let last = stored.last().unwrap();
    assert_eq!(last.status, MessageStatus::Error);
    assert!(last.error.is_some());
    assert_eq!(last.sign_in_command.as_deref(), Some("agy"));
    let tab = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(tab.status, TabStatus::Blocked);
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
        let mut msg = AgentRunner::new_message(
            &tab_id,
            MessageRole::Assistant,
            "",
            MessageStatus::Streaming,
            1,
        );
        msg.error = parser_error.map(str::to_string);
        let msg_id = msg.id.clone();
        env.store.add_message(&tab_id, msg);
        env.runner
            .finalize_turn(
                &tab_id,
                &msg_id,
                TurnOutcome {
                    exit_code: Some(1),
                    stderr_text: stderr.to_string(),
                    duration_ms: 500,
                    ..Default::default()
                },
            )
            .await;
        let stored = env.store.get_messages(&tab_id);
        let last = stored.iter().find(|m| m.id == msg_id).unwrap();
        assert_eq!(last.status, MessageStatus::Error);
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
    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);
    env.runner.run_harness_turn(StartTurnRequest {
        harness: harnesses::get("claude").unwrap(),
        tab: bad_model_tab,
        msg_id: msg_id.clone(),
        prompt: "hi".to_string(),
        cwd: env.root.to_string_lossy().into_owned(),
        permission_mode: PermissionMode::Plan,
        filters: TurnStreamFilters::new(true),
    });
    let stored_msg = env.store.get_message(&tab_id, &msg_id).unwrap();
    assert_eq!(stored_msg.status, MessageStatus::Error);
    assert!(stored_msg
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
    let msg2 = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        2,
    );
    let msg2_id = msg2.id.clone();
    env.store.add_message(&tab_id, msg2);
    env.runner.run_harness_turn(StartTurnRequest {
        harness: harnesses::get("claude").unwrap(),
        tab: bad_session_tab,
        msg_id: msg2_id.clone(),
        prompt: "hi".to_string(),
        cwd: env.root.to_string_lossy().into_owned(),
        permission_mode: PermissionMode::Plan,
        filters: TurnStreamFilters::new(false),
    });
    let stored_msg2 = env.store.get_message(&tab_id, &msg2_id).unwrap();
    assert_eq!(stored_msg2.status, MessageStatus::Error);
    assert!(stored_msg2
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
    let msg = AgentRunner::new_message(
        &tab.id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let turn = Arc::new(Mutex::new(ActiveTurn::new(msg.id, "claude".to_string())));
    env.runner.turns.insert(tab.id.clone(), turn);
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

    let root = TempDirGuard::new("agentsterm-status-test");
    let index_writes = Arc::new(AtomicUsize::new(0));
    let iw = Arc::clone(&index_writes);
    let store = StateStore::open_with_writer(root.0.clone(), move |path, _bytes, _mode| {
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
            Some(PermissionMode::FullAccess),
            Some("gemini-4-neon-high"),
            Some(&long_prompt),
            None,
        )
        .unwrap();
    let _ = store.update_tab(
        &tab.id,
        TabPatch {
            status: Some(TabStatus::Working),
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
                assert_eq!(*status, TabStatus::Working);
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
                status: Some(TabStatus::Idle),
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
            WsServerEvent::TabUpdated { tab } if tab.status == TabStatus::Idle && tab.status_detail.is_none()
        ));
    }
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
    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);

    let escalation_fired = Arc::new(AtomicBool::new(false));
    let fired_bg = Arc::clone(&escalation_fired);
    let mut active_turn = ActiveTurn::new(msg_id.clone(), "claude".to_string());
    // Simulate an active interrupt escalation timer scheduled to fire in 250ms.
    active_turn.escalation_handle = Some(tokio::spawn(async move {
        tokio::time::sleep(Duration::from_millis(250)).await;
        fired_bg.store(true, Ordering::SeqCst);
    }));
    let active_arc = Arc::new(Mutex::new(active_turn));
    env.runner.turns.insert(tab_id.clone(), active_arc.clone());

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
    let msg_bg = msg_id.clone();
    let cwd_bg = env.root.to_string_lossy().into_owned();
    let started = Instant::now();
    let proc_task = tokio::spawn(async move {
        runner_bg
            .run_spawned_process(
                SpawnHarnessRequest {
                    tab_id: tid_bg,
                    active_arc: active_bg,
                    msg_id: msg_bg,
                    argv,
                    env: &[],
                    cwd: cwd_bg,
                    label: "test".to_string(),
                },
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

#[tokio::test]
async fn submit_message_deduplicates_active_turn_and_model_command() {
    let env = ScratchRunner::new();
    let claude_tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();

    // 1. `/model` command retry returns identical Immediate response without duplicating messages.
    let first = env
        .runner
        .submit_message(
            &claude_tab,
            "/model opus",
            None,
            &[],
            &[],
            None,
            Some("mut-model-1"),
        )
        .unwrap();
    let retry = env
        .runner
        .submit_message(
            &claude_tab,
            "/model opus",
            None,
            &[],
            &[],
            None,
            Some("mut-model-1"),
        )
        .unwrap();
    match (first, retry) {
        (
            SendMessageResponse::Immediate {
                user_message: u1,
                assistant_message: a1,
            },
            SendMessageResponse::Immediate {
                user_message: u2,
                assistant_message: a2,
            },
        ) => {
            assert_eq!(u1.id, u2.id);
            assert_eq!(a1.id, a2.id);
            assert_eq!(u1.client_mutation_id.as_deref(), Some("mut-model-1"));
        }
        other => panic!("expected Immediate for /model command and retry, got {other:?}"),
    }
    assert_eq!(env.store.get_messages(&claude_tab.id).len(), 2);

    // 2. Active shell turn retry returns identical Immediate response without spawning a second turn.
    let shell_tab = env
        .store
        .create_tab(
            "shell",
            None,
            None,
            None,
            None,
            None,
            Some(ShellMode::Command),
        )
        .unwrap();
    let idle_notify = Arc::new(tokio::sync::Notify::new());
    let idle_notify_cb = Arc::clone(&idle_notify);
    env.runner.set_on_idle(Arc::new(move || {
        idle_notify_cb.notify_one();
    }));
    let r1 = env
        .runner
        .submit_message(
            &shell_tab,
            "echo hi_dedup",
            None,
            &[],
            &[],
            None,
            Some("mut-shell-1"),
        )
        .unwrap();
    let r2 = env
        .runner
        .submit_message(
            &shell_tab,
            "echo hi_dedup",
            None,
            &[],
            &[],
            None,
            Some("mut-shell-1"),
        )
        .unwrap();
    match (r1, r2) {
        (
            SendMessageResponse::Immediate {
                user_message: u1,
                assistant_message: a1,
            },
            SendMessageResponse::Immediate {
                user_message: u2,
                assistant_message: a2,
            },
        ) => {
            assert_eq!(u1.id, u2.id);
            assert_eq!(a1.id, a2.id);
            assert_eq!(u1.client_mutation_id.as_deref(), Some("mut-shell-1"));
            assert_eq!(u2.client_mutation_id.as_deref(), Some("mut-shell-1"));
        }
        other => panic!("expected Immediate for active turn and retry, got {other:?}"),
    }
    assert_eq!(env.store.get_messages(&shell_tab.id).len(), 2);
    // Wait until the short shell turn finishes `finalize_turn` (including `save_now_async`)
    // and drops its spawned task's `AgentRunner`/`StateStore` clone before cleanup.
    let _ = tokio::time::timeout(Duration::from_secs(2), idle_notify.notified()).await;
    env.runner.shutdown_active_turns("test_end").await;
    tokio::task::yield_now().await;
}

#[tokio::test]
async fn submit_message_deduplicates_queued_drained_and_removed_mutations() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    // Mark tab as having an active turn so submit_message queues.
    let active_msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let active_msg_id = active_msg.id.clone();
    env.store.add_message(&tab_id, active_msg);
    let active_arc = Arc::new(Mutex::new(ActiveTurn::new(
        active_msg_id,
        "claude".to_string(),
    )));
    env.runner.turns.insert(tab_id.clone(), active_arc);

    // Enqueue mut-q-1, then fill remaining 31 slots to reach MAX_QUEUED_MESSAGES_PER_TAB (32).
    let q1 = env
        .runner
        .submit_message(&tab, "first queued", None, &[], &[], None, Some("mut-q-1"))
        .unwrap();
    let q1_id = match &q1 {
        SendMessageResponse::Queued {
            queued: true,
            queued_message,
            ..
        } => {
            assert_eq!(
                queued_message.client_mutation_id.as_deref(),
                Some("mut-q-1")
            );
            queued_message.id.clone()
        }
        other => panic!("expected Queued, got {other:?}"),
    };

    let q2 = env
        .runner
        .submit_message(&tab, "second queued", None, &[], &[], None, Some("mut-q-2"))
        .unwrap();
    let q2_id = match &q2 {
        SendMessageResponse::Queued { queued_message, .. } => queued_message.id.clone(),
        other => panic!("expected Queued for q2, got {other:?}"),
    };

    for i in 2..crate::store::MAX_QUEUED_MESSAGES_PER_TAB {
        let mut_id = format!("mut-fill-{i}");
        env.runner
            .submit_message(
                &tab,
                &format!("fill {i}"),
                None,
                &[],
                &[],
                None,
                Some(&mut_id),
            )
            .unwrap();
    }
    assert_eq!(
        env.store.get_tab(&tab_id).unwrap().queued_messages.len(),
        crate::store::MAX_QUEUED_MESSAGES_PER_TAB
    );

    // Retrying mut-q-1 while queue is FULL must still succeed with the original Queued response.
    let retry_q1 = env
        .runner
        .submit_message(&tab, "first queued", None, &[], &[], None, Some("mut-q-1"))
        .unwrap();
    match retry_q1 {
        SendMessageResponse::Queued {
            queued: true,
            queued_message,
            ..
        } => assert_eq!(queued_message.id, q1_id),
        other => panic!("expected deduplicated Queued at full cap, got {other:?}"),
    }

    // A brand-new mutation ID still fails with QueueFull and is NOT recorded.
    assert_eq!(
        env.runner
            .submit_message(&tab, "overflow", None, &[], &[], None, Some("mut-overflow"),)
            .unwrap_err(),
        crate::store::EnqueueMessageError::QueueFull
    );
    assert!(env.store.lookup_mutation(&tab_id, "mut-overflow").is_none());

    // Remove q2 explicitly -> late retry must return NotQueued { queued: false } and NOT re-enqueue.
    env.runner.remove_queued_message(&tab_id, &q2_id).await;
    let retry_removed = env
        .runner
        .submit_message(&tab, "second queued", None, &[], &[], None, Some("mut-q-2"))
        .unwrap();
    assert_eq!(
        retry_removed,
        SendMessageResponse::NotQueued { queued: false }
    );
    assert!(env
        .store
        .get_tab(&tab_id)
        .unwrap()
        .queued_messages
        .iter()
        .all(|q| q.id != q2_id));

    // Clear active turn and drain remaining queued messages via /model command? Use shell tab to
    // test real drain_and_start_queued promotion without invoking an external LLM CLI, plus test
    // multi-item promotion directly on an agent tab with `/model` text!
    let combine_tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let active_m2 = AgentRunner::new_message(
        &combine_tab.id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let active_m2_id = active_m2.id.clone();
    env.store.add_message(&combine_tab.id, active_m2);
    env.runner.turns.insert(
        combine_tab.id.clone(),
        Arc::new(Mutex::new(ActiveTurn::new(
            active_m2_id,
            "claude".to_string(),
        ))),
    );
    env.runner
        .submit_message(&combine_tab, "/model", None, &[], &[], None, Some("comb-1"))
        .unwrap();
    env.runner
        .submit_message(&combine_tab, "opus", None, &[], &[], None, Some("comb-2"))
        .unwrap();
    env.runner.turns.clear_tab(&combine_tab.id);

    // Draining combines comb-1 and comb-2 into a single user message; both IDs promote to Turn!
    let drained = env
        .runner
        .drain_and_start_queued(&combine_tab.id)
        .expect("drain queued");
    let (dispatched_user_id, dispatched_asst_id) = match drained {
        SendMessageResponse::Immediate {
            user_message,
            assistant_message,
        } => {
            assert_eq!(user_message.client_mutation_id.as_deref(), Some("comb-1"));
            assert_eq!(user_message.merged_client_mutation_ids, vec!["comb-2"]);
            (user_message.id, assistant_message.id)
        }
        other => panic!("expected Immediate after drain, got {other:?}"),
    };
    for id in ["comb-1", "comb-2"] {
        match env
            .runner
            .submit_message(&combine_tab, "retry", None, &[], &[], None, Some(id))
            .unwrap()
        {
            SendMessageResponse::Immediate {
                user_message,
                assistant_message,
            } => {
                assert_eq!(user_message.id, dispatched_user_id);
                assert_eq!(assistant_message.id, dispatched_asst_id);
            }
            other => panic!("expected Immediate retry for promoted {id}, got {other:?}"),
        }
    }
    env.runner.shutdown_active_turns("test_end").await;
}

#[tokio::test]
async fn interrupt_with_prompt_deduplicates_queued_and_never_kills_dispatched_turn() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    // Seed running turn 1.
    let turn1_msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let turn1_msg_id = turn1_msg.id.clone();
    env.store.add_message(&tab_id, turn1_msg);
    let turn1_arc = Arc::new(Mutex::new(ActiveTurn::new(
        turn1_msg_id,
        "claude".to_string(),
    )));
    env.runner.turns.insert(tab_id.clone(), turn1_arc.clone());

    // First interrupt with prompt queues mut-int-1 and marks turn 1 interrupted + drain_queue_on_exit.
    env.runner
        .interrupt_request(InterruptRequest {
            tab_id: &tab_id,
            process_queue: true,
            text: Some("urgent steer"),
            override_permission_mode: None,
            attachments: &[],
            skills: &[],
            reply_to: None,
            client_mutation_id: Some("mut-int-1"),
        })
        .unwrap();
    assert_eq!(env.store.get_tab(&tab_id).unwrap().queued_messages.len(), 1);
    assert!(turn1_arc.lock_recovered().interrupted);
    assert!(turn1_arc.lock_recovered().drain_queue_on_exit);

    // Retry while mut-int-1 is still queued must NOT double-enqueue it.
    env.runner
        .interrupt_request(InterruptRequest {
            tab_id: &tab_id,
            process_queue: true,
            text: Some("urgent steer"),
            override_permission_mode: None,
            attachments: &[],
            skills: &[],
            reply_to: None,
            client_mutation_id: Some("mut-int-1"),
        })
        .unwrap();
    assert_eq!(env.store.get_tab(&tab_id).unwrap().queued_messages.len(), 1);

    // Simulate turn 1 exiting and mut-int-1 being dispatched as running turn 2.
    let _ = env.store.pop_queued_messages(&tab_id);
    let user2 = AgentRunner::new_message(
        &tab_id,
        MessageRole::User,
        "urgent steer",
        MessageStatus::Complete,
        2,
    );
    let turn2_msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        3,
    );
    let turn2_msg_id = turn2_msg.id.clone();
    env.store.add_message(&tab_id, user2.clone());
    env.store.add_message(&tab_id, turn2_msg);
    env.store.record_turn_mutations(
        &tab_id,
        &["mut-int-1".to_string()],
        &user2.id,
        &turn2_msg_id,
    );
    let turn2_arc = Arc::new(Mutex::new(ActiveTurn::new(
        turn2_msg_id,
        "claude".to_string(),
    )));
    env.runner.turns.insert(tab_id.clone(), turn2_arc.clone());

    // Late retry of the SAME interrupt-with-prompt must NOT kill turn 2 or re-enqueue!
    let res = env
        .runner
        .interrupt_request(InterruptRequest {
            tab_id: &tab_id,
            process_queue: true,
            text: Some("urgent steer"),
            override_permission_mode: None,
            attachments: &[],
            skills: &[],
            reply_to: None,
            client_mutation_id: Some("mut-int-1"),
        })
        .unwrap();
    assert!(!res);
    assert!(
        !turn2_arc.lock_recovered().interrupted,
        "duplicate interrupt retry must never kill the dispatched turn"
    );
    assert!(env
        .store
        .get_tab(&tab_id)
        .unwrap()
        .queued_messages
        .is_empty());

    env.runner.shutdown_active_turns("test_end").await;
}

#[tokio::test]
async fn concurrent_submit_message_retries_create_single_turn() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let barrier = Arc::new(std::sync::Barrier::new(8));
    let mut handles = Vec::new();
    for _ in 0..8 {
        let runner = env.runner.clone();
        let tab_c = tab.clone();
        let b = Arc::clone(&barrier);
        handles.push(std::thread::spawn(move || {
            b.wait();
            runner
                .submit_message(
                    &tab_c,
                    "/model opus",
                    None,
                    &[],
                    &[],
                    None,
                    Some("mut-race-1"),
                )
                .unwrap()
        }));
    }
    let mut seen_pairs = Vec::new();
    for h in handles {
        match h.join().unwrap() {
            SendMessageResponse::Immediate {
                user_message,
                assistant_message,
            } => seen_pairs.push((user_message.id, assistant_message.id)),
            other => panic!("expected Immediate from concurrent submit, got {other:?}"),
        }
    }
    assert_eq!(seen_pairs.len(), 8);
    for pair in &seen_pairs[1..] {
        assert_eq!(pair, &seen_pairs[0]);
    }
    assert_eq!(env.store.get_messages(&tab.id).len(), 2);
}

#[tokio::test]
async fn finalize_turn_strips_uncaught_work_done_token_from_text_segments_and_preview() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    // Populate assistant message directly with a raw work-done token (bypassing streaming
    // done_filters) to verify finalize_turn strips it from text, segments, and preview.
    let msg = ChatMessage {
        id: "m-fallback-done".to_string(),
        tab_id: tab_id.clone(),
        role: MessageRole::Assistant,
        text: "All fixed!\n\n<this-work-is-done-172728>\n".to_string(),
        thinking: None,
        tool_calls: Vec::new(),
        segments: vec![
            MessageSegment::text("All fixed!\n\n<this-work-is-done-172728>"),
            MessageSegment::tool("tc1"),
            MessageSegment::text("<this-work-is-done-172728>"),
        ],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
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
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);

    env.runner
        .finalize_turn(
            &tab_id,
            &msg_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 120,
                ..Default::default()
            },
        )
        .await;

    let updated_tab = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(updated_tab.status, TabStatus::Done);
    assert_eq!(updated_tab.status_detail.as_deref(), Some("Task finished"));
    assert_eq!(
        updated_tab.last_message_preview.as_deref(),
        Some("All fixed!")
    );

    let saved = env.store.get_messages(&tab_id);
    assert_eq!(saved.len(), 1);
    assert_eq!(saved[0].text, "All fixed!");
    assert_eq!(
        saved[0].segments,
        vec![
            MessageSegment::text("All fixed!"),
            MessageSegment::tool("tc1")
        ]
    );

    // A work-done token inside a fenced code block must NOT be stripped or mark the tab done.
    let code_text = "```rust\nconst T: &str = \"<this-work-is-done-172728>\";\n```\nStill working.";
    let msg2 = ChatMessage {
        id: "m-code-only".to_string(),
        tab_id: tab_id.clone(),
        role: MessageRole::Assistant,
        text: code_text.to_string(),
        thinking: None,
        tool_calls: Vec::new(),
        segments: vec![MessageSegment::text(code_text)],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
        error: None,
        usage: None,
        created_at: 2,
        updated_at: 2,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: Some("sonnet".to_string()),
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };
    let msg2_id = msg2.id.clone();
    env.store.add_message(&tab_id, msg2);
    env.runner
        .finalize_turn(
            &tab_id,
            &msg2_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 50,
                ..Default::default()
            },
        )
        .await;

    let tab_after_code = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(tab_after_code.status, TabStatus::Idle);
    let saved2 = env.store.get_messages(&tab_id);
    assert_eq!(saved2[1].text, code_text);
}

#[tokio::test]
async fn shutdown_marks_only_active_agent_tabs_interrupted_by_restart() {
    let env = ScratchRunner::new();
    let active_agent = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let user_stopped = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let idle_waiting = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let active_shell = env
        .store
        .create_tab("shell", None, None, None, None, None, None)
        .unwrap();

    // Mark active_agent, user_stopped, and active_shell as running turns.
    for (tab, agent, msg_id) in [
        (&active_agent, "claude", "m_active_agent"),
        (&user_stopped, "claude", "m_user_stopped"),
        (&active_shell, "shell", "m_active_shell"),
    ] {
        let mut msg = ChatMessage {
            id: msg_id.to_string(),
            tab_id: tab.id.clone(),
            role: MessageRole::Assistant,
            text: String::new(),
            thinking: None,
            tool_calls: Vec::new(),
            segments: Vec::new(),
            denied_actions: Vec::new(),
            permission_mode: None,
            status: MessageStatus::Streaming,
            error: None,
            usage: None,
            created_at: 1,
            updated_at: 1,
            attachments: Vec::new(),
            skills: Vec::new(),
            artifacts: Vec::new(),
            exit_code: None,
            model: None,
            sign_in_command: None,
            client_mutation_id: None,
            merged_client_mutation_ids: Vec::new(),
            pinned: false,
            pinned_at: None,
            reply_to: None,
        };
        if agent == "claude" {
            msg.model = Some("sonnet".to_string());
        }
        env.store.add_message(&tab.id, msg);
        let _ = env.store.update_tab(
            &tab.id,
            TabPatch {
                status: Some(TabStatus::Working),
                ..Default::default()
            },
        );
        env.runner.turns.insert(
            tab.id.clone(),
            Arc::new(Mutex::new(ActiveTurn::new(
                msg_id.to_string(),
                agent.to_string(),
            ))),
        );
    }

    // User manually stops user_stopped tab -> must NOT be marked interrupted_by_restart.
    let stopped_msg_id = env
        .store
        .get_messages(&user_stopped.id)
        .into_iter()
        .next()
        .unwrap()
        .id;
    let _ = env.runner.interrupt_request(InterruptRequest {
        tab_id: &user_stopped.id,
        process_queue: false,
        text: None,
        override_permission_mode: None,
        attachments: &[],
        skills: &[],
        reply_to: None,
        client_mutation_id: None,
    });
    env.runner
        .finalize_turn(
            &user_stopped.id,
            &stopped_msg_id,
            TurnOutcome {
                interrupted: true,
                duration_ms: 25,
                ..Default::default()
            },
        )
        .await;
    assert!(
        !env.store
            .get_tab(&user_stopped.id)
            .unwrap()
            .interrupted_by_restart,
        "user-stopped tab must never be marked interrupted_by_restart"
    );

    // Daemon shuts down while active_agent and active_shell are still running.
    env.runner
        .shutdown_active_turns("daemon update restart")
        .await;
    env.store.save_now().unwrap();

    let after_active = env.store.get_tab(&active_agent.id).unwrap();
    assert!(after_active.interrupted_by_restart);
    assert_eq!(after_active.status, TabStatus::Idle);
    assert!(
        !env.store
            .get_tab(&user_stopped.id)
            .unwrap()
            .interrupted_by_restart,
        "user-stopped tab must stay false across daemon shutdown"
    );
    assert!(
        !env.store
            .get_tab(&idle_waiting.id)
            .unwrap()
            .interrupted_by_restart,
        "idle tab waiting for user input must stay false across daemon shutdown"
    );
    assert!(
        !env.store
            .get_tab(&active_shell.id)
            .unwrap()
            .interrupted_by_restart,
        "shell tab must never be marked interrupted_by_restart"
    );

    // Reloading the store from disk preserves the flag accurately.
    let reloaded = StateStore::open_in(env.root.clone());
    assert!(
        reloaded
            .get_tab(&active_agent.id)
            .unwrap()
            .interrupted_by_restart
    );
    assert!(
        !reloaded
            .get_tab(&user_stopped.id)
            .unwrap()
            .interrupted_by_restart
    );
    assert!(
        !reloaded
            .get_tab(&idle_waiting.id)
            .unwrap()
            .interrupted_by_restart
    );
    assert!(
        !reloaded
            .get_tab(&active_shell.id)
            .unwrap()
            .interrupted_by_restart
    );

    // Enqueueing a message clears interrupted_by_restart.
    let (enqueued_tab, _) = reloaded
        .enqueue_message(
            &active_agent.id,
            "continue",
            None,
            &[],
            &[],
            None,
            Some("mut-1"),
        )
        .unwrap();
    assert!(!enqueued_tab.interrupted_by_restart);
}

#[tokio::test]
async fn status_coalescer_isolates_tabs_and_cancels_trailing_timer_on_clear() {
    use crate::store::TabStatusUpdate;

    let events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let ev_sink = Arc::clone(&events);
    let coalescer = StatusCoalescer::new(
        Arc::new(move |ev| ev_sink.lock_recovered().push(ev)),
        Duration::from_millis(60),
    );

    let make_update = |tab_id: &str, detail: &str| TabStatusUpdate {
        tab_id: tab_id.to_string(),
        status: TabStatus::Working,
        status_detail: Some(detail.to_string()),
        updated_at: 1,
    };

    // Leading edge for both tabs emits immediately and independently.
    coalescer.emit_status_detail(make_update("tab-a", "A1"));
    coalescer.emit_status_detail(make_update("tab-b", "B1"));
    assert_eq!(events.lock_recovered().len(), 2);

    // Queue pending updates on both tabs within the throttle window.
    coalescer.emit_status_detail(make_update("tab-a", "A2"));
    coalescer.emit_status_detail(make_update("tab-b", "B2"));
    coalescer.emit_status_detail(make_update("tab-b", "B3"));
    assert!(coalescer.has_pending("tab-a"));
    assert!(coalescer.has_pending("tab-b"));

    // Removing tab-a's slot cancels tab-a's timer without affecting tab-b.
    coalescer.clear_pending("tab-a", true);
    assert!(!coalescer.has_slot("tab-a"));
    assert!(coalescer.has_pending("tab-b"));

    tokio::time::sleep(Duration::from_millis(120)).await;
    let captured = events.lock_recovered();
    assert_eq!(
        captured.len(),
        3,
        "only tab-b's coalesced trailing update should fire: {captured:?}"
    );
    assert!(matches!(
        &captured[2],
        WsServerEvent::TabStatus {
            tab_id,
            status_detail: Some(detail),
            ..
        } if tab_id == "tab-b" && detail == "B3"
    ));
}

#[test]
fn status_coalescer_delivers_immediately_when_zero_throttle_or_no_runtime() {
    use crate::store::TabStatusUpdate;

    let make_update = |detail: &str| TabStatusUpdate {
        tab_id: "tab-sync".to_string(),
        status: TabStatus::Working,
        status_detail: Some(detail.to_string()),
        updated_at: 1,
    };

    // Zero throttle bypasses slots completely.
    let zero_events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let zero_sink = Arc::clone(&zero_events);
    let zero = StatusCoalescer::new(
        Arc::new(move |ev| zero_sink.lock_recovered().push(ev)),
        Duration::ZERO,
    );
    zero.emit_status_detail(make_update("step 1"));
    zero.emit_status_detail(make_update("step 2"));
    assert_eq!(zero_events.lock_recovered().len(), 2);
    assert!(!zero.has_slot("tab-sync"));

    // Non-zero throttle outside a Tokio runtime falls back to immediate delivery.
    let sync_events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let sync_sink = Arc::clone(&sync_events);
    let sync = StatusCoalescer::new(
        Arc::new(move |ev| sync_sink.lock_recovered().push(ev)),
        Duration::from_secs(5),
    );
    sync.emit_status_detail(make_update("step 1"));
    sync.emit_status_detail(make_update("step 2"));
    assert_eq!(sync_events.lock_recovered().len(), 2);
    assert!(!sync.has_pending("tab-sync"));
}

#[test]
fn turn_registry_owns_stream_filters_and_isolates_replacement_turns() {
    use crate::sys::util::{TASK_SUMMARY_CLOSE_TAG, TASK_SUMMARY_OPEN_TAG};

    let registry = TurnRegistry::new();
    let tab_id = "tab-1";
    registry.mark_system_prompt_dirty(tab_id);
    assert!(registry.is_system_prompt_dirty(tab_id));

    let msg1 = AgentRunner::new_message(
        tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg1_id = msg1.id.clone();
    let turn1 = Arc::new(Mutex::new(ActiveTurn::with_filters(
        msg1_id.clone(),
        "claude".to_string(),
        Some(TurnStreamFilters::new(true)),
    )));
    registry.insert(tab_id.to_string(), turn1.clone());

    // Partial leading summary tag buffers inside turn1's filter.
    let partial_open = &TASK_SUMMARY_OPEN_TAG[..8];
    let (vis, summary) = registry.filter_text_delta(tab_id, &msg1_id, partial_open);
    assert_eq!(vis, None);
    assert_eq!(summary, None);

    // Replacing turn1 with turn2 atomically evicts turn1 (and its buffered filter state).
    let msg2 = AgentRunner::new_message(
        tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        2,
    );
    let msg2_id = msg2.id.clone();
    let turn2 = Arc::new(Mutex::new(ActiveTurn::with_filters(
        msg2_id.clone(),
        "claude".to_string(),
        Some(TurnStreamFilters::new(false)),
    )));
    registry.insert(tab_id.to_string(), turn2.clone());

    // Stale turn1 cannot evict turn2 and cannot corrupt turn2's filters.
    assert!(matches!(
        registry.take_if_message_matches(tab_id, &msg1_id),
        TakeTurnResult::NewerTurnRunning
    ));
    assert!(!registry.remove_if_same(tab_id, &turn1));
    assert_eq!(
        registry.active_message_id(tab_id).as_deref(),
        Some(msg2_id.as_str())
    );

    // turn2's strip-only filter operates cleanly on fresh state.
    let turn2_chunk =
        format!("{TASK_SUMMARY_OPEN_TAG}Ignored on turn 2{TASK_SUMMARY_CLOSE_TAG}\nFresh reply");
    let (vis2, summary2) = registry.filter_text_delta(tab_id, &msg2_id, &turn2_chunk);
    assert_eq!(vis2.as_deref(), Some("Fresh reply"));
    assert_eq!(summary2, None);

    // clear_tab atomically removes both the active turn and system_prompt_dirty.
    let cleared = registry.clear_tab(tab_id).expect("expected active turn2");
    assert!(Arc::ptr_eq(&cleared, &turn2));
    assert!(!registry.is_running(tab_id));
    assert!(!registry.is_system_prompt_dirty(tab_id));
}

#[tokio::test]
async fn emit_delta_and_finalize_turn_extract_summary_and_flush_work_done_via_active_turn() {
    use crate::sys::util::{TASK_SUMMARY_CLOSE_TAG, TASK_SUMMARY_OPEN_TAG, WORK_DONE_TOKEN};

    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);
    let turn = Arc::new(Mutex::new(ActiveTurn::with_filters(
        msg_id.clone(),
        "claude".to_string(),
        Some(TurnStreamFilters::new(true)),
    )));
    env.runner.turns.insert(tab_id.clone(), turn);

    let (done_head, done_tail) = WORK_DONE_TOKEN.split_at(14);
    // Stream chunked task summary + text + chunked work-done token across deltas.
    env.runner.emit_delta(
        &tab_id,
        &msg_id,
        Some(format!("{TASK_SUMMARY_OPEN_TAG}Refactor runner")),
        None,
        false,
    );
    env.runner.emit_delta(
        &tab_id,
        &msg_id,
        Some(format!(
            "{TASK_SUMMARY_CLOSE_TAG}\nDone refactoring.\n{done_head}"
        )),
        None,
        false,
    );
    env.runner
        .emit_delta(&tab_id, &msg_id, Some(done_tail.to_string()), None, false);

    assert_eq!(
        env.store.get_tab(&tab_id).unwrap().task_summary.as_deref(),
        Some("Refactor runner")
    );

    env.runner
        .finalize_turn(
            &tab_id,
            &msg_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 42,
                ..Default::default()
            },
        )
        .await;

    let final_tab = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(final_tab.status, TabStatus::Done);
    assert_eq!(final_tab.status_detail.as_deref(), Some("Task finished"));
    let saved = env.store.get_messages(&tab_id);
    assert_eq!(saved[0].text, "Done refactoring.");
    assert!(!env.runner.is_running(&tab_id));
}

#[tokio::test]
async fn finalize_turn_uses_last_text_segment_for_preview_and_never_marks_done_with_queued_work() {
    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("agy", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    // 1. Multi-segment finished turn should preview its final segment, not the opening dispatch.
    let msg = ChatMessage {
        id: "m-multi-done".to_string(),
        tab_id: tab_id.clone(),
        role: MessageRole::Assistant,
        text: "Dispatched worker...\n\nPR #526 merged into main!\n\n<this-work-is-done-172728>"
            .to_string(),
        thinking: None,
        tool_calls: Vec::new(),
        segments: vec![
            MessageSegment::text("Dispatched worker..."),
            MessageSegment::tool("tc1"),
            MessageSegment::text("PR #526 merged into main!\n\n<this-work-is-done-172728>"),
        ],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
        error: None,
        usage: None,
        created_at: 1,
        updated_at: 1,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: None,
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);

    env.runner
        .finalize_turn(
            &tab_id,
            &msg_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 50,
                ..Default::default()
            },
        )
        .await;

    let done_tab = env.store.get_tab(&tab_id).unwrap();
    assert_eq!(done_tab.status, TabStatus::Done);
    assert_eq!(
        done_tab.last_message_preview.as_deref(),
        Some("PR #526 merged into main!")
    );

    // 2. If a queued follow-up exists when a turn finishes with the done token, finalize_turn
    //    must NOT broadcast TabStatus::Done before draining the queue.
    let events: Arc<Mutex<Vec<WsServerEvent>>> = Arc::new(Mutex::new(Vec::new()));
    let events_sink = Arc::clone(&events);
    let runner_with_events = AgentRunner::new(
        env.store.clone(),
        Arc::new(move |ev| {
            events_sink.lock().unwrap().push(ev);
        }),
    );
    let tab2 = env
        .store
        .create_tab("agy", None, None, None, None, None, None)
        .unwrap();
    let tab2_id = tab2.id.clone();
    env.store
        .enqueue_message(
            &tab2_id,
            "Follow-up task",
            None,
            &[],
            &[],
            None,
            Some("mut-q-1"),
        )
        .unwrap();
    let msg2 = ChatMessage {
        id: "m-queued-done".to_string(),
        tab_id: tab2_id.clone(),
        role: MessageRole::Assistant,
        text: "Step 1 complete.\n\n<this-work-is-done-172728>".to_string(),
        thinking: None,
        tool_calls: Vec::new(),
        segments: vec![MessageSegment::text(
            "Step 1 complete.\n\n<this-work-is-done-172728>",
        )],
        denied_actions: Vec::new(),
        permission_mode: None,
        status: MessageStatus::Streaming,
        error: None,
        usage: None,
        created_at: 2,
        updated_at: 2,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: None,
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    };
    let msg2_id = msg2.id.clone();
    env.store.add_message(&tab2_id, msg2);

    runner_with_events
        .finalize_turn(
            &tab2_id,
            &msg2_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 50,
                ..Default::default()
            },
        )
        .await;

    let saw_done_event = events.lock().unwrap().iter().any(|ev| {
        matches!(
            ev,
            WsServerEvent::TabUpdated { tab } if tab.id == tab2_id && tab.status == TabStatus::Done
        )
    });
    assert!(
        !saw_done_event,
        "daemon must never broadcast TabStatus::Done while queued follow-up work is pending"
    );
    runner_with_events.shutdown_active_turns("test").await;
}

#[tokio::test]
async fn per_tab_publish_locks_isolate_concurrent_tabs_and_workspace_snapshots() {
    let env = ScratchRunner::new();
    let tab_a = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let tab_b = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let msg_b = AgentRunner::new_message(
        &tab_b.id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_b_id = msg_b.id.clone();
    env.store.add_message(&tab_b.id, msg_b);

    // Hold tab A's publish lock on this thread.
    let pub_a = env.store.tab_publish_lock(&tab_a.id).expect("tab A lock");
    let _guard_a = pub_a.lock();

    // Another thread must be able to stream on tab B AND acquire the workspace publish lock
    // without blocking on tab A.
    let runner_b = env.runner.clone();
    let store_b = env.store.clone();
    let tab_b_id = tab_b.id.clone();
    let msg_b_id_bg = msg_b_id.clone();
    let handle = std::thread::spawn(move || {
        let _ws_guard = store_b.lock_workspace_publish();
        drop(_ws_guard);
        runner_b.emit_delta(
            &tab_b_id,
            &msg_b_id_bg,
            Some("hello B".to_string()),
            None,
            true,
        );
    });
    handle.join().expect("tab B thread should not deadlock");

    let stored_b = env.store.get_message(&tab_b.id, &msg_b_id).unwrap();
    assert_eq!(stored_b.text, "hello B");
}

#[tokio::test]
async fn active_turn_preserves_pins_and_artifacts_across_streaming_and_finalization() {
    use crate::protocol::HtmlArtifact;

    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, Some("sonnet"), None, None)
        .unwrap();
    let tab_id = tab.id.clone();

    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);
    env.runner.turns.insert(
        tab_id.clone(),
        Arc::new(Mutex::new(ActiveTurn::with_filters(
            msg_id.clone(),
            "claude".to_string(),
            Some(TurnStreamFilters::new(false)),
        ))),
    );

    env.runner
        .emit_delta(&tab_id, &msg_id, Some("Part 1".to_string()), None, false);

    // Mutate pin and attach + refresh an artifact out-of-band while the turn is streaming.
    let pinned = env
        .runner
        .set_message_pinned(&tab_id, &msg_id, true)
        .expect("pin active message");
    assert!(pinned.pinned);

    let artifact_v1 = HtmlArtifact {
        id: "art_1".to_string(),
        tab_id: tab_id.clone(),
        title: "Report v1".to_string(),
        mime_type: "text/html".to_string(),
        bytes: 128,
        sha256: Some("abc1".to_string()),
        created_at: 10,
        updated_at: Some(10),
        message_id: Some(msg_id.clone()),
        gist_id: None,
        gist_url: None,
    };
    env.runner
        .attach_artifact_to_message(&tab_id, &msg_id, artifact_v1);

    let artifact_v2 = HtmlArtifact {
        id: "art_1".to_string(),
        tab_id: tab_id.clone(),
        title: "Report v2".to_string(),
        mime_type: "text/html".to_string(),
        bytes: 256,
        sha256: Some("abc2".to_string()),
        created_at: 10,
        updated_at: Some(20),
        message_id: Some(msg_id.clone()),
        gist_id: Some("gist123".to_string()),
        gist_url: Some("https://gist.github.com/gist123".to_string()),
    };
    env.runner
        .refresh_artifact_in_messages(&tab_id, &artifact_v2);

    env.runner
        .emit_delta(&tab_id, &msg_id, Some(" Part 2".to_string()), None, false);

    env.runner
        .finalize_turn(
            &tab_id,
            &msg_id,
            TurnOutcome {
                exit_code: Some(0),
                duration_ms: 50,
                ..Default::default()
            },
        )
        .await;

    let saved = env.store.get_message(&tab_id, &msg_id).unwrap();
    assert_eq!(saved.status, MessageStatus::Complete);
    assert_eq!(saved.text, "Part 1 Part 2");
    assert!(saved.pinned);
    assert!(saved.pinned_at.is_some());
    assert_eq!(saved.artifacts.len(), 1);
    assert_eq!(saved.artifacts[0].title, "Report v2");
    assert_eq!(saved.artifacts[0].gist_id.as_deref(), Some("gist123"));

    // Also verify finish_turn_with_error preserves pin and artifact on canonical message.
    let err_msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "partial",
        MessageStatus::Streaming,
        30,
    );
    let err_msg_id = err_msg.id.clone();
    env.store.add_message(&tab_id, err_msg);
    env.runner.set_message_pinned(&tab_id, &err_msg_id, true);
    env.runner.attach_artifact_to_message(
        &tab_id,
        &err_msg_id,
        HtmlArtifact {
            id: "art_2".to_string(),
            tab_id: tab_id.clone(),
            title: "Error artifact".to_string(),
            mime_type: "text/html".to_string(),
            bytes: 64,
            sha256: Some("def2".to_string()),
            created_at: 31,
            updated_at: Some(31),
            message_id: Some(err_msg_id.clone()),
            gist_id: None,
            gist_url: None,
        },
    );
    env.runner
        .finish_turn_with_error(&tab_id, &err_msg_id, "boom");

    let saved_err = env.store.get_message(&tab_id, &err_msg_id).unwrap();
    assert_eq!(saved_err.status, MessageStatus::Error);
    assert_eq!(saved_err.error.as_deref(), Some("boom"));
    assert!(saved_err.pinned);
    assert_eq!(saved_err.artifacts.len(), 1);
    assert_eq!(saved_err.artifacts[0].id, "art_2");
}

#[tokio::test]
async fn interrupted_turn_marks_post_interrupt_errors_and_running_tools_as_stopped() {
    use crate::protocol::{ToolCallItem, ToolCallStatus};

    let env = ScratchRunner::new();
    let tab = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        10,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);
    let turn_arc = Arc::new(Mutex::new(ActiveTurn::new(
        msg_id.clone(),
        "claude".to_string(),
    )));
    env.runner
        .turns
        .insert(tab_id.clone(), Arc::clone(&turn_arc));

    // A real error before interrupt stays Error.
    env.runner.upsert_tool_call(
        &tab_id,
        &msg_id,
        ToolCallItem {
            id: "t_real_err".to_string(),
            name: "Bash".to_string(),
            input_summary: "false".to_string(),
            input_json: None,
            output: Some("exit code 1".to_string()),
            status: ToolCallStatus::Error,
            duration_ms: Some(20),
            has_details: false,
        },
    );
    // Two tools running when the user stops the turn.
    for id in ["t_killed_err", "t_still_running"] {
        env.runner.upsert_tool_call(
            &tab_id,
            &msg_id,
            ToolCallItem {
                id: id.to_string(),
                name: "Bash".to_string(),
                input_summary: "sleep 60".to_string(),
                input_json: None,
                output: None,
                status: ToolCallStatus::Running,
                duration_ms: None,
                has_details: false,
            },
        );
    }

    // User interrupts the turn.
    turn_arc.lock_recovered().interrupted = true;

    // CLI reports the killed tool as Error (e.g. exit code 130/143) after interrupt -> Stopped.
    env.runner.upsert_tool_call(
        &tab_id,
        &msg_id,
        ToolCallItem {
            id: "t_killed_err".to_string(),
            name: "Bash".to_string(),
            input_summary: "sleep 60".to_string(),
            input_json: None,
            output: Some("exit code 130".to_string()),
            status: ToolCallStatus::Error,
            duration_ms: Some(50),
            has_details: false,
        },
    );

    // Finalizing the interrupted turn converts any remaining Running tool to Stopped.
    env.runner
        .finalize_turn(
            &tab_id,
            &msg_id,
            TurnOutcome {
                interrupted: true,
                duration_ms: 80,
                ..Default::default()
            },
        )
        .await;

    let saved = env.store.get_message(&tab_id, &msg_id).unwrap();
    assert_eq!(saved.status, MessageStatus::Interrupted);
    let by_id = |id: &str| saved.tool_calls.iter().find(|t| t.id == id).unwrap().status;
    assert_eq!(by_id("t_real_err"), ToolCallStatus::Error);
    assert_eq!(by_id("t_killed_err"), ToolCallStatus::Stopped);
    assert_eq!(by_id("t_still_running"), ToolCallStatus::Stopped);
}

#[tokio::test]
async fn run_json_lines_idle_poll_surfaces_agy_reply_while_background_tool_blocks_stdout() {
    use crate::harnesses::agy::turn::prepare_turn_with_agy_home;
    use crate::harnesses::turn::TurnParser;
    use std::time::Instant;

    let env = ScratchRunner::new();
    fs::create_dir_all(&env.root).unwrap();
    let agy_home = TempDirGuard::uncreated("agy-runner-hol-e2e");
    let conv_id = "conv-hol-e2e";
    let logs_dir = agy_home
        .0
        .join("brain")
        .join(conv_id)
        .join(".system_generated")
        .join("logs");
    fs::create_dir_all(&logs_dir).unwrap();
    let transcript_path = logs_dir.join("transcript_full.jsonl");
    let unblock_sentinel = agy_home.0.join("unblock");

    let tab = env
        .store
        .create_tab("agy", None, None, None, None, None, None)
        .unwrap();
    let tab_id = tab.id.clone();
    let msg = AgentRunner::new_message(
        &tab_id,
        MessageRole::Assistant,
        "",
        MessageStatus::Streaming,
        1,
    );
    let msg_id = msg.id.clone();
    env.store.add_message(&tab_id, msg);

    let active_arc = Arc::new(Mutex::new(ActiveTurn::new(
        msg_id.clone(),
        "agy".to_string(),
    )));
    env.runner.turns.insert(tab_id.clone(), active_arc.clone());

    let prepared = prepare_turn_with_agy_home(
        TurnRequest {
            tab: tab.clone(),
            fallback_model: None,
            prompt: "install tailscale".to_string(),
            cwd: env.root.to_string_lossy().into_owned(),
            permission_mode: PermissionMode::FullAccess,
            system_prompt: "SYS".to_string(),
            system_prompt_dirty: false,
            attachments_dir: None,
            prior_session_usage: None,
        },
        agy_home.0.clone(),
    );

    let parser = Arc::new(Mutex::new(Some(prepared.parser)));
    let sink = Arc::new(TurnSink::new(
        env.runner.clone(),
        tab_id.clone(),
        msg_id.clone(),
    ));

    let sh_bin =
        crate::sys::config::resolve_system_binary("sh").unwrap_or_else(|| "/bin/sh".to_string());
    let script = r#"
transcript="$1"
sentinel="$2"
printf '%s\n' '{"event":"init","init":{"conversation_id":"conv-hol-e2e"}}'
printf '%s\n' '{"event":"step_update","conversation_id":"conv-hol-e2e","step_update":{"step_index":10,"step_type":"tool","state":"RUNNING","tool_name":"run_command","tool_info":{"args":{"CommandLine":"sudo tailscale up --ssh"}}}}'
printf '%s\n' '{"step_index":11,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"Tap https://example.test/auth"}' >> "$transcript"
i=0
while [ ! -f "$sentinel" ] && [ "$i" -lt 100 ]; do
  sleep 0.05
  i=$((i + 1))
done
printf '%s\n' '{"event":"step_update","conversation_id":"conv-hol-e2e","step_update":{"step_index":10,"step_type":"tool","state":"DONE","tool_name":"run_command","tool_info":{"output":"ok"}}}'
printf '%s\n' '{"event":"step_update","conversation_id":"conv-hol-e2e","step_update":{"step_index":11,"step_type":"agent_response","state":"DONE","text_delta":"Tap https://example.test/auth","duration_seconds":1.0,"usage":{"input_tokens":100,"output_tokens":12}}}'
printf '%s\n' '{"event":"step_update","conversation_id":"conv-hol-e2e","step_update":{"step_index":12,"step_type":"agent_response","state":"DONE","text_delta":"All done!","duration_seconds":1.0,"usage":{"input_tokens":120,"output_tokens":8}}}'
"#;
    let argv = vec![
        sh_bin,
        "-c".to_string(),
        script.to_string(),
        "sh".to_string(),
        transcript_path.to_string_lossy().into_owned(),
        unblock_sentinel.to_string_lossy().into_owned(),
    ];

    let parser_line = Arc::clone(&parser);
    let sink_line = Arc::clone(&sink);
    let runner_idle = env.runner.clone();
    let tid_idle = tab_id.clone();
    let active_idle = Arc::clone(&active_arc);
    let parser_idle = Arc::clone(&parser);
    let sink_idle = Arc::clone(&sink);
    let runner_fin = env.runner.clone();
    let tid_fin = tab_id.clone();
    let msg_fin = msg_id.clone();
    let parser_fin = Arc::clone(&parser);

    let runner_bg = env.runner.clone();
    let tid_bg = tab_id.clone();
    let active_bg = Arc::clone(&active_arc);
    let msg_bg = msg_id.clone();
    let cwd_bg = env.root.to_string_lossy().into_owned();
    let proc_task = tokio::spawn(async move {
        runner_bg
            .run_json_lines(
                SpawnHarnessRequest {
                    tab_id: tid_bg,
                    active_arc: active_bg,
                    msg_id: msg_bg,
                    argv,
                    env: &[],
                    cwd: cwd_bg,
                    label: "agy".to_string(),
                },
                move |line| {
                    if let Some(p) = parser_line.lock_recovered().as_mut() {
                        p.handle_line(line, &sink_line);
                    }
                },
                |_| {},
                Some(StdoutIdlePoll {
                    interval: Duration::from_millis(50),
                    on_idle: move || {
                        let runner_idle = runner_idle.clone();
                        let tid_idle = tid_idle.clone();
                        let active_idle = Arc::clone(&active_idle);
                        let parser_idle = Arc::clone(&parser_idle);
                        let sink_idle = Arc::clone(&sink_idle);
                        async move {
                            poll_parser_idle_file(
                                &runner_idle,
                                &tid_idle,
                                &active_idle,
                                &parser_idle,
                                &sink_idle,
                            )
                            .await;
                        }
                    },
                }),
                move |code, interrupted, stderr, duration| {
                    let parsed = parser_fin.lock_recovered().take().map(TurnParser::finish);
                    async move {
                        let outcome = match parsed {
                            Some(p) => {
                                TurnOutcome::from_harness(interrupted, code, stderr, duration, p)
                            }
                            None => TurnOutcome {
                                exit_code: code,
                                interrupted,
                                stderr_text: stderr,
                                duration_ms: duration,
                                ..Default::default()
                            },
                        };
                        runner_fin.finalize_turn(&tid_fin, &msg_fin, outcome).await;
                    }
                },
            )
            .await;
    });

    // While stdout is still head-of-line blocked (before `unblock_sentinel` exists),
    // the idle poll must surface the blocked login link and update statusDetail.
    let deadline = Instant::now() + Duration::from_secs(3);
    let mut surfaced_before_unblock = false;
    while Instant::now() < deadline {
        if let Some(m) = env.store.get_message(&tab_id, &msg_id) {
            if m.text.contains("Tap https://example.test/auth") {
                surfaced_before_unblock = true;
                break;
            }
        }
        tokio::time::sleep(Duration::from_millis(20)).await;
    }
    assert!(
        surfaced_before_unblock,
        "expected blocked reply to surface via transcript_full.jsonl before child unblocked"
    );
    assert_eq!(
        env.store
            .get_tab(&tab_id)
            .and_then(|t| t.status_detail)
            .as_deref(),
        Some("Waiting on background task…")
    );

    // Unblock the mock CLI so it flushes the withheld stream-json steps and exits.
    fs::write(&unblock_sentinel, "go").unwrap();
    proc_task.await.unwrap();

    let saved = env.store.get_message(&tab_id, &msg_id).unwrap();
    assert_eq!(saved.status, MessageStatus::Complete);
    assert_eq!(saved.text, "Tap https://example.test/auth\n\nAll done!");
    let usage = saved.usage.expect("usage recorded");
    assert_eq!(usage.input_tokens, Some(220));
    assert_eq!(usage.output_tokens, Some(20));
}

#[test]
fn effective_system_prompt_appends_background_task_guardrail_only_for_agy() {
    use super::prompt::{effective_system_prompt, AGY_BACKGROUND_TASK_INSTRUCTION};

    let env = ScratchRunner::new();
    let agy_tab = env
        .store
        .create_tab("agy", None, None, None, None, None, None)
        .unwrap();
    let claude_tab = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();

    assert!(effective_system_prompt(&agy_tab).contains(AGY_BACKGROUND_TASK_INSTRUCTION));
    assert!(!effective_system_prompt(&claude_tab).contains(AGY_BACKGROUND_TASK_INSTRUCTION));
}

#[tokio::test]
async fn shutdown_active_turns_updates_streaming_and_skips_complete_without_bumping_seq() {
    let env = ScratchRunner::new();
    let tab_streaming = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();
    let tab_done = env
        .store
        .create_tab("claude", None, None, None, None, None, None)
        .unwrap();

    let streaming_msg = AgentRunner::new_message(
        &tab_streaming.id,
        MessageRole::Assistant,
        "partial",
        MessageStatus::Streaming,
        1,
    );
    let streaming_id = streaming_msg.id.clone();
    env.store.add_message(&tab_streaming.id, streaming_msg);
    env.runner.turns.insert(
        tab_streaming.id.clone(),
        Arc::new(Mutex::new(ActiveTurn::new(
            streaming_id.clone(),
            "claude".to_string(),
        ))),
    );

    let done_msg = AgentRunner::new_message(
        &tab_done.id,
        MessageRole::Assistant,
        "finished",
        MessageStatus::Complete,
        1,
    );
    let done_id = done_msg.id.clone();
    env.store.add_message(&tab_done.id, done_msg);
    let seq_before = env.store.get_tab(&tab_done.id).unwrap().seq;
    env.runner.turns.insert(
        tab_done.id.clone(),
        Arc::new(Mutex::new(ActiveTurn::new(
            done_id.clone(),
            "claude".to_string(),
        ))),
    );

    env.runner.shutdown_active_turns("unit_test").await;

    let saved_streaming = env
        .store
        .get_message(&tab_streaming.id, &streaming_id)
        .unwrap();
    assert_eq!(saved_streaming.status, MessageStatus::Interrupted);
    assert_eq!(
        saved_streaming.error.as_deref(),
        Some(crate::store::RESTART_INTERRUPTED_REASON)
    );

    let saved_done = env.store.get_message(&tab_done.id, &done_id).unwrap();
    assert_eq!(saved_done.status, MessageStatus::Complete);
    assert!(saved_done.error.is_none());
    assert_eq!(env.store.get_tab(&tab_done.id).unwrap().seq, seq_before);
}

#[tokio::test]
async fn shell_pool_remove_if_same_reports_match_and_preserves_replacement() {
    let tmp = TempDirGuard::new("agentsterm-shell-pool-remove");
    let pool = super::shell::ShellSessionPool::default();
    let entry_a = pool
        .get_or_spawn("tab-a", tmp.to_str().unwrap())
        .await
        .unwrap();
    let entry_b = super::shell::ShellSessionEntry {
        pid: entry_a.pid,
        session_dir: entry_a.session_dir.clone(),
        shell: Arc::new(tokio::sync::Mutex::new(
            crate::pty::shell::PersistentShell::spawn_async(
                "tab-b".to_string(),
                tmp.to_str().unwrap().to_string(),
            )
            .await
            .unwrap(),
        )),
    };
    assert!(!pool.remove_if_same("tab-a", &entry_b));
    assert!(pool.remove_if_same("tab-a", &entry_a));
    assert!(!pool.remove_if_same("tab-a", &entry_a));
    entry_a.shell.lock().await.kill_and_cleanup_async().await;
    entry_b.shell.lock().await.kill_and_cleanup_async().await;
}
