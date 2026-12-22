//! Property tests that feed generated CLI event streams to the Claude, Codex and Antigravity turn
//! parsers.

use std::collections::HashSet;

use proptest::prelude::*;
use serde_json::json;

use super::*;
use crate::sys::util::BlockBreaks;

fn pbt_config(cases: u32) -> ProptestConfig {
    ProptestConfig {
        cases,
        failure_persistence: None,
        ..ProptestConfig::default()
    }
}

#[derive(Clone, Debug)]
enum TurnEventSpec {
    TextDelta(String),
    ThinkingDelta(String),
    ToolStart {
        id: u8,
        name_idx: u8,
    },
    ToolResult {
        id: u8,
        is_error: bool,
        output: String,
    },
    SessionId(String),
    Usage {
        input: u64,
        output: u64,
    },
    Malformed(String),
}

fn arb_turn_event() -> impl Strategy<Value = TurnEventSpec> {
    let words = vec!["hello", " world\n", "日本語", "ok", ""];
    prop_oneof![
        4 => prop::sample::select(words.clone()).prop_map(|s| TurnEventSpec::TextDelta(s.to_string())),
        2 => prop::sample::select(words.clone()).prop_map(|s| TurnEventSpec::ThinkingDelta(s.to_string())),
        3 => (0u8..5, 0u8..3).prop_map(|(id, name_idx)| TurnEventSpec::ToolStart { id, name_idx }),
        3 => (0u8..5, any::<bool>(), prop::sample::select(words)).prop_map(|(id, is_error, out)| {
            TurnEventSpec::ToolResult {
                id,
                is_error,
                output: out.to_string(),
            }
        }),
        1 => prop::sample::select(vec!["sess_1", "sess_2", ""]).prop_map(|s| TurnEventSpec::SessionId(s.to_string())),
        1 => (0u64..10_000, 0u64..10_000).prop_map(|(input, output)| TurnEventSpec::Usage { input, output }),
        1 => prop::sample::select(vec!["not json", "{}", "[]", "{\"type\":123}", ""]).prop_map(|s| {
            TurnEventSpec::Malformed(s.to_string())
        }),
    ]
}

fn event_to_claude_line(ev: &TurnEventSpec) -> String {
    let tool_names = ["Bash", "Read", "Edit"];
    match ev {
        TurnEventSpec::TextDelta(t) => json!({
            "type": "stream_event",
            "event": {
                "type": "content_block_delta",
                "delta": { "type": "text_delta", "text": t }
            }
        })
        .to_string(),
        TurnEventSpec::ThinkingDelta(t) => json!({
            "type": "stream_event",
            "event": {
                "type": "content_block_delta",
                "delta": { "type": "thinking_delta", "thinking": t }
            }
        })
        .to_string(),
        TurnEventSpec::ToolStart { id, name_idx } => json!({
            "type": "assistant",
            "message": {
                "content": [{
                    "type": "tool_use",
                    "id": format!("tc_{id}"),
                    "name": tool_names[(*name_idx as usize) % tool_names.len()],
                    "input": { "command": "echo hi" }
                }]
            }
        })
        .to_string(),
        TurnEventSpec::ToolResult {
            id,
            is_error,
            output,
        } => json!({
            "type": "user",
            "message": {
                "content": [{
                    "type": "tool_result",
                    "tool_use_id": format!("tc_{id}"),
                    "is_error": is_error,
                    "content": output
                }]
            }
        })
        .to_string(),
        TurnEventSpec::SessionId(sid) => json!({
            "type": "system",
            "subtype": "init",
            "session_id": sid,
            "model": "claude-test"
        })
        .to_string(),
        TurnEventSpec::Usage { input, output } => json!({
            "type": "result",
            "usage": { "input_tokens": input, "output_tokens": output },
            "duration_ms": 500,
            "duration_api_ms": 400
        })
        .to_string(),
        TurnEventSpec::Malformed(raw) => raw.clone(),
    }
}

fn event_to_codex_line(ev: &TurnEventSpec) -> String {
    match ev {
        TurnEventSpec::TextDelta(t) => json!({
            "type": "item.completed",
            "item": { "type": "agent_message", "text": t }
        })
        .to_string(),
        TurnEventSpec::ThinkingDelta(t) => json!({
            "type": "item.completed",
            "item": { "type": "reasoning", "text": t }
        })
        .to_string(),
        TurnEventSpec::ToolStart { id, .. } => json!({
            "type": "item.started",
            "item": {
                "type": "command_execution",
                "id": format!("tc_{id}"),
                "command": "echo hi",
                "status": "in_progress"
            }
        })
        .to_string(),
        TurnEventSpec::ToolResult {
            id,
            is_error,
            output,
        } => json!({
            "type": "item.completed",
            "item": {
                "type": "command_execution",
                "id": format!("tc_{id}"),
                "command": "echo hi",
                "aggregated_output": output,
                "exit_code": if *is_error { 1 } else { 0 },
                "status": if *is_error { "failed" } else { "completed" }
            }
        })
        .to_string(),
        TurnEventSpec::SessionId(sid) => json!({
            "type": "thread.started",
            "thread_id": sid
        })
        .to_string(),
        TurnEventSpec::Usage { input, output } => json!({
            "type": "turn.completed",
            "usage": { "input_tokens": input, "output_tokens": output }
        })
        .to_string(),
        TurnEventSpec::Malformed(raw) => raw.clone(),
    }
}

fn event_to_agy_line(ev: &TurnEventSpec) -> String {
    let tool_names = ["Bash", "Read", "Edit"];
    match ev {
        TurnEventSpec::TextDelta(t) => json!({
            "type": "content_block_delta",
            "delta": { "type": "text_delta", "text": t }
        })
        .to_string(),
        TurnEventSpec::ThinkingDelta(t) => json!({
            "type": "content_block_delta",
            "delta": { "type": "thinking_delta", "thinking": t }
        })
        .to_string(),
        TurnEventSpec::ToolStart { id, name_idx } => json!({
            "type": "tool_use",
            "id": format!("tc_{id}"),
            "name": tool_names[(*name_idx as usize) % tool_names.len()],
            "input": { "command": "echo hi" }
        })
        .to_string(),
        TurnEventSpec::ToolResult {
            id,
            is_error,
            output,
        } => json!({
            "type": "tool_result",
            "tool_use_id": format!("tc_{id}"),
            "is_error": is_error,
            "content": output
        })
        .to_string(),
        TurnEventSpec::SessionId(sid) => json!({
            "type": "init",
            "session_id": sid
        })
        .to_string(),
        TurnEventSpec::Usage { input, output } => json!({
            "type": "result",
            "usage": { "input_tokens": input, "output_tokens": output }
        })
        .to_string(),
        TurnEventSpec::Malformed(raw) => raw.clone(),
    }
}

proptest! {
    #![proptest_config(pbt_config(200))]

    #[test]
    fn union_interval_ms_matches_discrete_oracle_and_is_permutation_invariant(
        intervals in prop::collection::vec((-50i64..150i64, -50i64..150i64), 0..20),
        w_start in -40i64..100i64,
        w_len in -20i64..120i64,
    ) {
        let w_end = w_start + w_len;
        let actual = union_interval_ms(&intervals, w_start, w_end);

        // Brute-force discrete coverage oracle over integer ticks in [w_start, w_end).
        let expected: u64 = if w_end <= w_start {
            0
        } else {
            (w_start..w_end)
                .filter(|&t| intervals.iter().any(|&(s, e)| s <= t && t < e))
                .count() as u64
        };
        prop_assert_eq!(actual, expected);

        // Reversing and duplicating intervals must yield identical union duration.
        let mut doubled = intervals.clone();
        doubled.reverse();
        doubled.extend(intervals.iter().copied());
        prop_assert_eq!(union_interval_ms(&doubled, w_start, w_end), actual);
    }

    #[test]
    fn union_interval_ms_never_overflows_on_extreme_i64_bounds(
        s1 in prop::sample::select(vec![i64::MIN, i64::MIN / 2, -100, 0, i64::MAX / 2]),
        e1 in prop::sample::select(vec![i64::MIN / 2, 0, 100, i64::MAX / 2, i64::MAX]),
        ws in prop::sample::select(vec![i64::MIN, -1_000_000, 0]),
        we in prop::sample::select(vec![0, 1_000_000, i64::MAX]),
    ) {
        let total = union_interval_ms(&[(s1, e1)], ws, we);
        if we <= ws {
            prop_assert_eq!(total, 0);
        } else {
            prop_assert!(total <= we.abs_diff(ws));
        }
    }

    #[test]
    fn cumulative_delta_and_truncate_chars_invariants(
        raw in prop::option::of(any::<u64>()),
        prev in prop::option::of(any::<u64>()),
        text in prop::collection::vec(prop::sample::select(vec!["a", "é", "日", "🚀", "\n"]), 0..30)
            .prop_map(|v| v.concat()),
        max_chars in 0usize..35,
    ) {
        let delta = cumulative_delta(raw, prev);
        match (raw, prev) {
            (None, _) => prop_assert_eq!(delta, None),
            (Some(r), Some(p)) if r >= p => prop_assert_eq!(delta, Some(r - p)),
            (Some(r), _) => prop_assert_eq!(delta, Some(r)),
        }
        let trunc = truncate_chars(&text, max_chars);
        prop_assert!(trunc.chars().count() <= max_chars);
        prop_assert!(text.starts_with(&trunc));
    }

    #[test]
    fn block_breaks_separators_produce_at_most_double_newline(
        existing in prop::option::of(prop::sample::select(vec!["", "hi", "hi\n", "hi\n\n"])),
        block_type in prop::sample::select(vec![None, Some("text"), Some("thinking"), Some("tool_use")]),
    ) {
        let mut bb = BlockBreaks::default();
        bb.start(block_type);
        let sep_text = bb.take_text(existing);
        let sep_think = bb.take_thinking(existing);
        // Second take without another start must always be empty.
        prop_assert_eq!(bb.take_text(existing), "");
        prop_assert_eq!(bb.take_thinking(existing), "");
        if let Some(ex) = existing {
            if !ex.is_empty() && !sep_text.is_empty() {
                let joined = format!("{ex}{sep_text}");
                prop_assert!(joined.ends_with("\n\n"));
            }
            if !ex.is_empty() && !sep_think.is_empty() {
                let joined = format!("{ex}{sep_think}");
                prop_assert!(joined.ends_with("\n\n"));
            }
        }
    }
}

proptest! {
    #![proptest_config(pbt_config(48))]

    #[test]
    fn harness_turn_parsers_handle_randomized_jsonl_streams_consistently(
        agent_idx in 0usize..3,
        events in prop::collection::vec(arb_turn_event(), 1..25),
    ) {
        let agents = ["claude", "codex", "agy"];
        let agent = agents[agent_idx];
        let env = TestTurnEnv::new(agent);
        let harness = crate::harnesses::get(agent).expect("harness exists");
        let prepared = harness.prepare_turn(test_request(
            test_tab(Some("m1"), None),
            crate::protocol::PermissionMode::Default,
            false,
        ));
        let mut parser = prepared.parser;

        for ev in &events {
            let line = match agent {
                "claude" => event_to_claude_line(ev),
                "codex" => event_to_codex_line(ev),
                _ => event_to_agy_line(ev),
            };
            parser.handle_line(&line, &env.sink);
        }
        let _outcome = parser.finish();

        // Check structural invariants on the accumulated ChatMessage.
        let msg = env.sink.snapshot_message();
        let tool_ids: Vec<&str> = msg.tool_calls.iter().map(|t| t.id.as_str()).collect();
        let tool_id_set: HashSet<&str> = tool_ids.iter().copied().collect();
        prop_assert_eq!(tool_id_set.len(), tool_ids.len(), "duplicate tool call IDs");

        let seg_tool_ids: HashSet<&str> = msg
            .segments
            .iter()
            .filter(|s| s.seg_type == crate::protocol::MessageSegmentType::Tool)
            .filter_map(|s| s.tool_call_id.as_deref())
            .collect();
        prop_assert_eq!(
            seg_tool_ids,
            tool_id_set,
            "tool segments and tool_calls diverged for {}",
            agent
        );
    }
}
