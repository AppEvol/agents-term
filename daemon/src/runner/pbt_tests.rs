//! Property-based tests for the turn and queue state machine and the per-turn stream filters.

use std::collections::HashSet;
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};

use proptest::prelude::*;

use super::lifecycle::TurnOutcome;
use super::turns::ActiveTurn;
use super::*;
use crate::protocol::{
    DeniedAction, MessageRole, MessageSkillInput, MessageStatus, PermissionMode, QueuedMessage,
    TabPatch, TabStatus,
};
use crate::store::MAX_QUEUED_MESSAGES_PER_TAB;
use crate::sys::util::{
    TaskSummaryStreamFilter, WorkDoneStreamFilter, TASK_SUMMARY_CLOSE_TAG, TASK_SUMMARY_OPEN_TAG,
    WORK_DONE_TOKEN,
};

fn pbt_config(cases: u32) -> ProptestConfig {
    ProptestConfig {
        cases,
        failure_persistence: None,
        ..ProptestConfig::default()
    }
}

fn split_utf8_chunks(input: &str, chunk_lens: &[usize]) -> Vec<String> {
    if input.is_empty() {
        return Vec::new();
    }
    let chars: Vec<char> = input.chars().collect();
    let mut chunks = Vec::new();
    let mut pos = 0usize;
    let mut idx = 0usize;
    while pos < chars.len() {
        let step = chunk_lens
            .get(idx % chunk_lens.len().max(1))
            .copied()
            .unwrap_or(1)
            .max(1);
        idx += 1;
        let end = (pos + step).min(chars.len());
        chunks.push(chars[pos..end].iter().collect());
        pos = end;
    }
    chunks
}

fn arb_chunk_lens() -> impl Strategy<Value = Vec<usize>> {
    prop::collection::vec(1usize..12, 1..8)
}

fn arb_stream_text_with_markers() -> impl Strategy<Value = String> {
    let token_pieces = vec![
        "Hello ",
        "world\n",
        "\r\n",
        " ",
        "   ",
        "\n\n",
        TASK_SUMMARY_OPEN_TAG,
        TASK_SUMMARY_CLOSE_TAG,
        "Fix bug",
        WORK_DONE_TOKEN,
        "<THIS-WORK-IS-DONE-172728>",
        "```rust\n",
        "```\n",
        "~~~\n",
        "~~~",
        "`",
        "``",
        "```",
        "• item\n",
        "日本語",
        "🚀",
    ];
    prop::collection::vec(prop::sample::select(token_pieces), 1..18)
        .prop_map(|parts| parts.concat())
}

fn arb_line_stream() -> impl Strategy<Value = String> {
    let pieces = vec![
        "a",
        "bcdef",
        "日本語",
        "🚀",
        "\n",
        "\r\n",
        "\r",
        "   ",
        "0123456789",
    ];
    prop::collection::vec(prop::sample::select(pieces), 1..20).prop_map(|parts| parts.concat())
}

#[derive(Clone, Debug)]
enum RunnerAction {
    Enqueue {
        text: String,
        override_mode: Option<PermissionMode>,
        skill_id: Option<String>,
        mutation_slot: Option<u8>,
    },
    RemoveQueued(usize),
    StartTurn,
    Interrupt {
        process_queue: bool,
        with_text: bool,
        mutation_slot: Option<u8>,
    },
    StopForSignIn,
    FinalizeCurrent {
        interrupted: bool,
        exit_code: Option<i32>,
        work_done: bool,
        denied: bool,
    },
    KillIfRunning,
    DeleteAndRecreateTab,
}

fn arb_runner_action() -> impl Strategy<Value = RunnerAction> {
    prop_oneof![
        4 => (
            prop::sample::select(vec!["msg a", "msg b", "check tests", ""]),
            prop::sample::select(vec![
                None,
                Some(PermissionMode::Plan),
                Some(PermissionMode::FullAccess),
                Some(PermissionMode::AcceptEdits),
            ]),
            prop::sample::select(vec![None, Some("s1"), Some("s2")]),
            prop::sample::select(vec![None, Some(0u8), Some(1u8), Some(2u8), Some(3u8)]),
        )
            .prop_map(|(t, o, s, m)| RunnerAction::Enqueue {
                text: t.to_string(),
                override_mode: o,
                skill_id: s.map(str::to_string),
                mutation_slot: m,
            }),
        2 => (0usize..6).prop_map(RunnerAction::RemoveQueued),
        4 => Just(RunnerAction::StartTurn),
        3 => (
            any::<bool>(),
            any::<bool>(),
            prop::sample::select(vec![None, Some(0u8), Some(1u8), Some(2u8), Some(3u8)]),
        )
            .prop_map(|(process_queue, with_text, mutation_slot)| {
                RunnerAction::Interrupt {
                    process_queue,
                    with_text,
                    mutation_slot,
                }
            }),
        1 => Just(RunnerAction::StopForSignIn),
        4 => (
            any::<bool>(),
            prop::sample::select(vec![Some(0), Some(1), None]),
            any::<bool>(),
            any::<bool>(),
        )
            .prop_map(|(interrupted, exit_code, work_done, denied)| {
                RunnerAction::FinalizeCurrent {
                    interrupted,
                    exit_code,
                    work_done,
                    denied,
                }
            }),
        2 => Just(RunnerAction::KillIfRunning),
        1 => Just(RunnerAction::DeleteAndRecreateTab),
    ]
}

fn run_task_summary_single(input: &str, strip_only: bool) -> (String, Option<String>) {
    let mut f = if strip_only {
        TaskSummaryStreamFilter::strip_only()
    } else {
        TaskSummaryStreamFilter::new()
    };
    let (mut vis, ext) = f.feed(input);
    vis.push_str(&f.flush());
    (vis, ext.or(f.summary))
}

fn run_task_summary_chunked(
    input: &str,
    chunk_lens: &[usize],
    strip_only: bool,
) -> (String, Option<String>) {
    let mut f = if strip_only {
        TaskSummaryStreamFilter::strip_only()
    } else {
        TaskSummaryStreamFilter::new()
    };
    let mut vis = String::new();
    let mut extracted = None;
    for chunk in split_utf8_chunks(input, chunk_lens) {
        let (v, e) = f.feed(&chunk);
        vis.push_str(&v);
        if extracted.is_none() {
            extracted = e;
        }
    }
    vis.push_str(&f.flush());
    (vis, extracted.or(f.summary))
}

fn run_work_done_single(input: &str) -> (String, bool) {
    let mut f = WorkDoneStreamFilter::new();
    let mut vis = f.feed(input);
    vis.push_str(&f.flush());
    (vis, f.detected())
}

fn run_work_done_chunked(input: &str, chunk_lens: &[usize]) -> (String, bool) {
    let mut f = WorkDoneStreamFilter::new();
    let mut vis = String::new();
    for chunk in split_utf8_chunks(input, chunk_lens) {
        vis.push_str(&f.feed(&chunk));
    }
    vis.push_str(&f.flush());
    (vis, f.detected())
}

proptest! {
    #![proptest_config(pbt_config(180))]

    #[test]
    fn task_summary_filter_is_chunk_split_equivalent(
        input in arb_stream_text_with_markers(),
        chunk_lens in arb_chunk_lens(),
        strip_only in any::<bool>(),
    ) {
        let single = run_task_summary_single(&input, strip_only);
        let chunked = run_task_summary_chunked(&input, &chunk_lens, strip_only);
        prop_assert_eq!(chunked, single);
    }

    #[test]
    fn work_done_filter_is_chunk_split_equivalent(
        input in arb_stream_text_with_markers(),
        chunk_lens in arb_chunk_lens(),
    ) {
        let single = run_work_done_single(&input);
        let chunked = run_work_done_chunked(&input, &chunk_lens);
        prop_assert_eq!(chunked, single);
    }

    #[test]
    fn work_done_filter_never_detects_token_inside_fenced_or_inline_code(
        fence in prop::sample::select(vec!["```rust\n", "~~~~\n", "`", "``"]),
        prefix_idx in 0usize..3,
        suffix in prop::sample::select(vec!["", "\nDone.", " ok"]),
        chunk_lens in arb_chunk_lens(),
    ) {
        let is_fenced = fence.ends_with('\n');
        let prefix = if is_fenced {
            ["", "Intro\n\n", "Line 1\n"][prefix_idx]
        } else {
            ["", "Intro\n\n", "Note: "][prefix_idx]
        };
        let close = match fence {
            "```rust\n" => "\n```\n",
            "~~~~\n" => "\n~~~~\n",
            "`" => "`",
            _ => "``",
        };
        let doc = format!("{prefix}{fence}{WORK_DONE_TOKEN}{close}{suffix}");
        let (vis_single, det_single) = run_work_done_single(&doc);
        let (vis_chunked, det_chunked) = run_work_done_chunked(&doc, &chunk_lens);
        prop_assert!(!det_single, "detected inside code: {:?}", doc);
        prop_assert!(!det_chunked, "chunked detected inside code: {:?}", doc);
        prop_assert_eq!(vis_chunked, vis_single);
    }

    #[test]
    fn task_summary_filter_strips_consecutive_leading_tags_equivalently_across_chunks(
        chunk_lens in arb_chunk_lens(),
        strip_only in any::<bool>(),
    ) {
        let doc = format!(
            "{TASK_SUMMARY_OPEN_TAG}First summary{TASK_SUMMARY_CLOSE_TAG}\n\
             {TASK_SUMMARY_OPEN_TAG}Second summary{TASK_SUMMARY_CLOSE_TAG}\n\nVisible reply."
        );
        let single = run_task_summary_single(&doc, strip_only);
        let chunked = run_task_summary_chunked(&doc, &chunk_lens, strip_only);
        prop_assert_eq!(&chunked, &single);
        prop_assert_eq!(single.0, "Visible reply.");
        if strip_only {
            prop_assert_eq!(single.1, None);
        } else {
            prop_assert_eq!(single.1.as_deref(), Some("First summary"));
        }
    }

    #[test]
    fn bounded_line_splitter_respects_cap_and_chunk_equivalence(
        input in arb_line_stream(),
        chunk_lens in arb_chunk_lens(),
        max_bytes in 6usize..40,
    ) {
        let mut single_lines = Vec::new();
        let mut s = BoundedLineSplitter::new(max_bytes);
        s.push_chunk(&input, |line| single_lines.push(line.to_string()));
        s.finish(|line| single_lines.push(line.to_string()));

        let mut chunked_lines = Vec::new();
        let mut c = BoundedLineSplitter::new(max_bytes);
        for chunk in split_utf8_chunks(&input, &chunk_lens) {
            c.push_chunk(&chunk, |line| chunked_lines.push(line.to_string()));
        }
        c.finish(|line| chunked_lines.push(line.to_string()));

        for line in &single_lines {
            prop_assert!(line.len() <= max_bytes, "emitted oversized line: {}", line.len());
        }
        prop_assert_eq!(chunked_lines, single_lines);
        prop_assert_eq!(c.dropped_lines(), s.dropped_lines());
    }

    #[test]
    fn shell_output_tracker_respects_cap_utf8_and_chunk_equivalence(
        input in arb_line_stream(),
        chunk_lens in arb_chunk_lens(),
        max_bytes in 8usize..96,
    ) {
        let mut single = ShellOutputTracker::new(max_bytes);
        let mut single_out = String::new();
        if let Some(d) = single.push_chunk(&input) {
            single_out.push_str(&d);
        }
        if let Some(f) = single.close_fence() {
            single_out.push_str(f);
        }

        let mut chunked = ShellOutputTracker::new(max_bytes);
        let mut chunked_out = String::new();
        for chunk in split_utf8_chunks(&input, &chunk_lens) {
            if let Some(d) = chunked.push_chunk(&chunk) {
                chunked_out.push_str(&d);
            }
        }
        if let Some(f) = chunked.close_fence() {
            chunked_out.push_str(f);
        }

        prop_assert!(single.emitted_bytes <= max_bytes);
        prop_assert!(chunked.emitted_bytes <= max_bytes);
        prop_assert!(!single.fence_open);
        prop_assert!(!chunked.fence_open);
        prop_assert_eq!(chunked_out, single_out);
    }

    #[test]
    fn push_capped_tail_matches_utf8_suffix_of_concatenation(
        chunks in prop::collection::vec(arb_line_stream(), 1..10),
        max_bytes in 0usize..48,
    ) {
        let mut buf = String::new();
        let mut full = String::new();
        for chunk in &chunks {
            push_capped_tail(&mut buf, chunk, max_bytes);
            full.push_str(chunk);
        }
        prop_assert!(buf.len() <= max_bytes);
        if max_bytes == 0 {
            prop_assert!(buf.is_empty());
        } else {
            let mut expected_start = full.len().saturating_sub(max_bytes);
            while expected_start < full.len() && !full.is_char_boundary(expected_start) {
                expected_start += 1;
            }
            prop_assert_eq!(buf, &full[expected_start..]);
        }
    }

    #[test]
    fn combine_queued_messages_preserves_order_and_full_access_dominance(
        items in prop::collection::vec(
            (
                prop::sample::select(vec!["", "   ", "first", "second", "third"]),
                prop::sample::select(vec![
                    None,
                    Some(PermissionMode::Plan),
                    Some(PermissionMode::AcceptEdits),
                    Some(PermissionMode::FullAccess),
                ]),
                prop::sample::select(vec![None, Some(("s1", "S1", "inst1")), Some(("s2", "S2", "inst2"))]),
            ),
            1..8,
        ),
    ) {
        let queued: Vec<(QueuedMessage, Vec<MessageSkillInput>)> = items
            .iter()
            .enumerate()
            .map(|(i, (text, ov, sk))| {
                let skills = sk
                    .map(|(id, name, inst)| {
                        vec![MessageSkillInput {
                            id: id.to_string(),
                            name: name.to_string(),
                            instructions: inst.to_string(),
                        }]
                    })
                    .unwrap_or_default();
                let q = QueuedMessage {
                    id: format!("q_{i}"),
                    text: (*text).to_string(),
                    override_permission_mode: *ov,
                    created_at: i as i64 + 1,
                    attachments: Vec::new(),
                    skills: crate::content::skills::skill_summaries(&skills),
                    reply_to: None,
                    client_mutation_id: None,
                };
                (q, skills)
            })
            .collect();

        let combined = AgentRunner::combine_queued_messages(&queued);
        let expected_texts: Vec<&str> = items
            .iter()
            .map(|(t, _, _)| t.trim())
            .filter(|t| !t.is_empty())
            .collect();
        prop_assert_eq!(combined.text, expected_texts.join("\n\n"));

        let any_full_access = items
            .iter()
            .any(|(_, ov, _)| *ov == Some(PermissionMode::FullAccess));
        if any_full_access {
            prop_assert_eq!(
                combined.override_permission_mode,
                Some(PermissionMode::FullAccess)
            );
        }
        // No duplicate skill IDs after merge.
        let mut seen = HashSet::new();
        for sk in &combined.skills {
            prop_assert!(seen.insert(sk.id.clone()), "duplicate skill {}", sk.id);
        }
    }
}

proptest! {
    #![proptest_config(pbt_config(48))]

    #[test]
    fn stateful_runner_queue_interrupt_and_finalize_invariants(
        actions in prop::collection::vec(arb_runner_action(), 4..20),
    ) {
        let root = crate::sys::util::TempDirGuard::uncreated("agentsterm-runner-pbt");
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .expect("tokio runtime");
        let root_path = root.0.clone();
        rt.block_on(async move {
            let store = StateStore::open_in(root_path);
            let runner = AgentRunner::new(store.clone(), Arc::new(|_| {}));
            let idle_calls = Arc::new(AtomicUsize::new(0));
            let idle_counter = idle_calls.clone();
            runner.set_on_idle(Arc::new(move || {
                idle_counter.fetch_add(1, Ordering::SeqCst);
            }));

            let mut tab_id = store
                .create_tab("claude", None, None, None, Some("claude-test"), None, None)
                .expect("create tab")
                .id;
            let mut active_msg: Option<String> = None;

            for action in actions {
                match action {
                    RunnerAction::Enqueue {
                        text,
                        override_mode,
                        skill_id,
                        mutation_slot,
                    } => {
                        let skills = skill_id
                            .map(|id| {
                                vec![MessageSkillInput {
                                    id: id.clone(),
                                    name: id,
                                    instructions: "run".to_string(),
                                }]
                            })
                            .unwrap_or_default();
                        let mut_id = mutation_slot.map(|slot| format!("pbt-mut-{slot}"));
                        let before_len = store
                            .get_tab(&tab_id)
                            .map_or(0, |t| t.queued_messages.len());
                        let was_known = mut_id
                            .as_deref()
                            .is_some_and(|id| store.lookup_mutation(&tab_id, id).is_some());
                        let _ = runner.enqueue_message(
                            &tab_id,
                            &text,
                            override_mode,
                            &[],
                            &skills,
                            mut_id.as_deref(),
                        );
                        if was_known {
                            let after_len = store
                                .get_tab(&tab_id)
                                .map_or(0, |t| t.queued_messages.len());
                            assert_eq!(
                                after_len, before_len,
                                "duplicate clientMutationId must never grow queued_messages"
                            );
                        }
                    }
                    RunnerAction::RemoveQueued(idx) => {
                        if let Some(tab) = store.get_tab(&tab_id) {
                            if let Some(q) = tab.queued_messages.get(idx % tab.queued_messages.len().max(1)) {
                                runner.remove_queued_message(&tab_id, &q.id).await;
                            }
                        }
                    }
                    RunnerAction::StartTurn => {
                        if !runner.is_running(&tab_id) && store.get_tab(&tab_id).is_some() {
                            let msg = AgentRunner::new_message(
                                &tab_id,
                                MessageRole::Assistant,
                                "hello",
                                MessageStatus::Streaming,
                                now_ms(),
                            );
                            let msg_id = msg.id.clone();
                            store.add_message(&tab_id, msg);
                            let turn = Arc::new(Mutex::new(ActiveTurn::new(
                                msg_id.clone(),
                                "claude".to_string(),
                            )));
                            runner.turns.insert(tab_id.clone(), turn);
                            let _ = store.update_tab(
                                &tab_id,
                                TabPatch {
                                    status: Some(TabStatus::Working),
                                    ..Default::default()
                                },
                            );
                            active_msg = Some(msg_id);
                        }
                    }
                    RunnerAction::Interrupt {
                        process_queue,
                        with_text,
                        mutation_slot,
                    } => {
                        let text = if with_text { Some("steer now") } else { None };
                        let mut_id = mutation_slot.map(|slot| format!("pbt-mut-{slot}"));
                        // Pass process_queue=false when idle so we don't spawn a real claude CLI binary.
                        let safe_pq = process_queue && runner.is_running(&tab_id);
                        let _ = runner.interrupt_request(InterruptRequest {
                            tab_id: &tab_id,
                            process_queue: safe_pq,
                            text,
                            override_permission_mode: None,
                            attachments: &[],
                            skills: &[],
                            reply_to: None,
                            client_mutation_id: mut_id.as_deref(),
                        });
                    }
                    RunnerAction::StopForSignIn => {
                        runner.stop_for_sign_in(&tab_id);
                    }
                    RunnerAction::FinalizeCurrent {
                        interrupted,
                        exit_code,
                        work_done,
                        denied,
                    } => {
                        if let Some(msg_id) = active_msg.take() {
                            if work_done {
                                runner.emit_delta(
                                    &tab_id,
                                    &msg_id,
                                    Some("\n<this-work-is-done-172728>".to_string()),
                                    None,
                                    true,
                                );
                            }
                            let denied_vec = if denied {
                                vec![DeniedAction {
                                    action: "Bash".to_string(),
                                    display_name: "Bash".to_string(),
                                    detail: None,
                                }]
                            } else {
                                Vec::new()
                            };
                            // Avoid spawning real external CLI when draining queue in unit PBT:
                            // pop queue only if we want to verify finalize_turn state directly.
                            let _ = store.pop_queued_messages(&tab_id);
                            let was_running = runner.is_running(&tab_id);
                            let before_idle = idle_calls.load(Ordering::SeqCst);
                            runner
                                .finalize_turn(
                                    &tab_id,
                                    &msg_id,
                                    TurnOutcome {
                                        interrupted,
                                        exit_code,
                                        duration_ms: 25,
                                        denied_actions: denied_vec,
                                        ..Default::default()
                                    },
                                )
                                .await;
                            if was_running && runner.active_tab_ids().is_empty() {
                                assert!(
                                    idle_calls.load(Ordering::SeqCst) > before_idle,
                                    "on_idle must fire when last active turn finalizes (even if tab deleted)"
                                );
                            }
                        }
                    }
                    RunnerAction::KillIfRunning => {
                        let had_active = runner.is_running(&tab_id);
                        let before_idle = idle_calls.load(Ordering::SeqCst);
                        runner.kill_if_running(&tab_id).await;
                        if had_active {
                            assert!(!runner.is_running(&tab_id));
                            if runner.active_tab_ids().is_empty() {
                                assert!(idle_calls.load(Ordering::SeqCst) > before_idle);
                            }
                        }
                    }
                    RunnerAction::DeleteAndRecreateTab => {
                        store.delete_tab(&tab_id);
                        // Intentionally leave any active_msg around to test finalize_turn after tab delete!
                        tab_id = store
                            .create_tab("claude", None, None, None, Some("claude-test"), None, None)
                            .expect("recreate tab")
                            .id;
                    }
                }
                if let Some(tab) = store.get_tab(&tab_id) {
                    assert!(tab.queued_messages.len() <= MAX_QUEUED_MESSAGES_PER_TAB);
                    let mut seen_mut_ids = HashSet::new();
                    for q in &tab.queued_messages {
                        if let Some(ref mid) = q.client_mutation_id {
                            assert!(
                                seen_mut_ids.insert(mid.clone()),
                                "duplicate clientMutationId {mid} in queued_messages"
                            );
                        }
                    }
                }
            }

            // Stale finalize_turn regression check: killing turn 1 and starting turn 2, then
            // letting turn 1's finalize_turn run must NOT remove turn 2 from runner.active!
            runner.kill_if_running(&tab_id).await;
            let m1 = AgentRunner::new_message(
                &tab_id,
                MessageRole::Assistant,
                "old",
                MessageStatus::Streaming,
                now_ms(),
            );
            let m2 = AgentRunner::new_message(
                &tab_id,
                MessageRole::Assistant,
                "new",
                MessageStatus::Streaming,
                now_ms() + 1,
            );
            let m1_id = m1.id.clone();
            let m2_id = m2.id.clone();
            store.add_message(&tab_id, m1);
            store.add_message(&tab_id, m2);
            let turn2 = Arc::new(Mutex::new(ActiveTurn::new(
                m2_id.clone(),
                "claude".to_string(),
            )));
            runner.turns.insert(tab_id.clone(), turn2);
            runner
                .finalize_turn(
                    &tab_id,
                    &m1_id,
                    TurnOutcome {
                        interrupted: true,
                        duration_ms: 10,
                        ..Default::default()
                    },
                )
                .await;
            assert_eq!(
                runner.active_message_id(&tab_id).as_deref(),
                Some(m2_id.as_str()),
                "stale turn finalization must not evict a newer active turn"
            );

            runner.shutdown_active_turns("pbt_end").await;
            assert!(runner.active_tab_ids().is_empty());
        });
    }
}
