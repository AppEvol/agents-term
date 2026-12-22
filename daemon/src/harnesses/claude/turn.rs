//! Turn execution for the Claude Code harness: CLI arguments and stream-json event parsing.

use serde_json::Value;
use std::collections::HashMap;

use crate::harnesses::turn::{
    denied_from, is_user_stopped_tool_output, json_flag_present, nanos_to_usd, prepend_separator,
    session_ref_value, tool_output_text, truncate_chars, union_interval_ms, usd_to_nanos,
    validate_model_name, validate_session_id, value_as_u64, GenerationSample, PreparedTurn,
    SessionUsageBaseline, TurnOutcome, TurnParser, TurnRequest, TurnSink, MAX_TOOL_OUTPUT,
};
use crate::protocol::{
    AgentSessionRef, DeniedAction, PermissionMode, ToolCallItem, ToolCallStatus, UsageStats,
};
use crate::sys::util::{is_finite_number, now_ms, BlockBreaks};

/// Builds the CLI arguments for one turn and the parser for its output.
pub(crate) fn prepare_turn(req: TurnRequest) -> PreparedTurn {
    let TurnRequest {
        tab,
        fallback_model,
        prompt,
        permission_mode,
        system_prompt,
        attachments_dir,
        prior_session_usage,
        ..
    } = req;

    let mut args = vec![
        "-p".to_string(),
        "--output-format".to_string(),
        "stream-json".to_string(),
        "--verbose".to_string(),
        "--include-partial-messages".to_string(),
    ];
    match permission_mode {
        PermissionMode::FullAccess => args.push("--dangerously-skip-permissions".to_string()),
        PermissionMode::AcceptEdits => {
            args.push("--permission-mode".to_string());
            args.push("acceptEdits".to_string());
        }
        PermissionMode::Plan => {
            args.push("--permission-mode".to_string());
            args.push("plan".to_string());
        }
        PermissionMode::Default => {
            args.push("--permission-mode".to_string());
            args.push("default".to_string());
        }
    }
    let session = tab.session_ref.clone();
    let resume_id = session
        .as_ref()
        .filter(|s| s.kind == "claude" && validate_session_id(&s.value).is_ok())
        .map(|s| s.value.clone());
    let is_resume = resume_id.is_some();
    if let Some(ref sid) = resume_id {
        args.push("--resume".to_string());
        args.push(sid.clone());
    }
    if let Some(model) = tab
        .model
        .as_deref()
        .or(fallback_model.as_deref())
        .filter(|s| validate_model_name(s).is_ok())
    {
        args.push("--model".to_string());
        args.push(model.to_string());
    }
    args.push("--append-system-prompt".to_string());
    args.push(system_prompt);
    if let Some(dir) = attachments_dir {
        // Lets the agent open attached images when its permission mode limits file access.
        args.push(format!("--add-dir={dir}"));
    }
    // Terminate CLI options before the positional prompt so dash-prefixed prompts
    // (e.g. "- fix bug" or "--dangerously-skip-permissions") are never parsed as flags.
    args.push("--".to_string());
    args.push(prompt);

    let parser = ClaudeTurn {
        session_ref: session,
        is_resume,
        prior_session_usage,
        usage: ClaudeUsageAccum::default(),
        saw_partial: false,
        denied: Vec::new(),
        started_at: now_ms(),
        tool_starts: HashMap::new(),
        tool_intervals: Vec::new(),
        breaks: BlockBreaks::default(),
    };
    PreparedTurn {
        args,
        status: "Claude is thinking…",
        parser: Box::new(parser),
    }
}

#[derive(Default)]
struct ClaudeUsageAccum {
    seen_usage: bool,
    input_tokens: Option<u64>,
    cached_input_tokens: Option<u64>,
    output_tokens: Option<u64>,
    thinking_tokens: Option<u64>,
    total_cost_usd: Option<f64>,
    duration_ms: Option<u64>,
    duration_api_ms: Option<u64>,
}

fn add_opt_u64(acc: &mut Option<u64>, val: Option<u64>) {
    if let Some(v) = val {
        *acc = Some(acc.unwrap_or(0).saturating_add(v));
    }
}

struct ClaudeTurn {
    session_ref: Option<AgentSessionRef>,
    is_resume: bool,
    prior_session_usage: Option<SessionUsageBaseline>,
    usage: ClaudeUsageAccum,
    saw_partial: bool,
    denied: Vec<DeniedAction>,
    started_at: i64,
    tool_starts: HashMap<String, i64>,
    tool_intervals: Vec<(i64, i64)>,
    breaks: BlockBreaks,
}

impl TurnParser for ClaudeTurn {
    #[allow(clippy::too_many_lines)] // Streaming JSONL event dispatch across Claude stream-json events.
    fn handle_line(&mut self, line: &str, sink: &TurnSink) {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            return;
        }
        let Ok(Value::Object(obj)) = serde_json::from_str::<Value>(trimmed) else {
            return;
        };
        if let Some(sid) = obj
            .get("session_id")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            sink.persist_session_ref(&mut self.session_ref, "claude", sid);
        }

        let ev_type = obj.get("type").and_then(Value::as_str).unwrap_or("");
        if ev_type == "system" && obj.get("subtype").and_then(Value::as_str) == Some("init") {
            if let Some(model) = obj
                .get("model")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                sink.set_model_if_unset(model);
            }
        }
        if ev_type == "stream_event" {
            if let Some(inner) = obj.get("event").and_then(Value::as_object) {
                let itype = inner.get("type").and_then(Value::as_str).unwrap_or("");
                if itype == "content_block_start" {
                    let bt = inner
                        .get("content_block")
                        .and_then(Value::as_object)
                        .and_then(|b| b.get("type"))
                        .and_then(Value::as_str);
                    self.breaks.start(bt);
                } else if itype == "content_block_delta" {
                    if let Some(d) = inner.get("delta").and_then(Value::as_object) {
                        let dtype = d.get("type").and_then(Value::as_str).unwrap_or("");
                        if dtype == "text_delta" {
                            if let Some(t) = d.get("text").and_then(Value::as_str) {
                                self.saw_partial = true;
                                if !t.is_empty() {
                                    let sep =
                                        self.breaks.take_text_with(|| sink.text_block_separator());
                                    sink.emit_delta(Some(prepend_separator(sep, t)), None, false);
                                }
                            }
                        } else if dtype == "thinking_delta" {
                            if let Some(t) = d
                                .get("thinking")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                            {
                                let sep = self
                                    .breaks
                                    .take_thinking_with(|| sink.thinking_block_separator());
                                sink.emit_delta(None, Some(prepend_separator(sep, t)), false);
                            }
                        }
                    }
                }
            }
        } else if ev_type == "assistant" {
            if let Some(content) = obj
                .get("message")
                .and_then(Value::as_object)
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            {
                for block in content {
                    let Some(b) = block.as_object() else { continue };
                    match b.get("type").and_then(Value::as_str) {
                        Some("tool_use") => {
                            sink.tool_use_started(
                                &mut self.tool_starts,
                                b.get("id"),
                                b.get("name"),
                                b.get("input"),
                            );
                        }
                        Some("text") if !self.saw_partial => {
                            if let Some(t) = b
                                .get("text")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                            {
                                let sep = sink.text_block_separator();
                                sink.emit_delta(Some(prepend_separator(sep, t)), None, false);
                            }
                        }
                        _ => {}
                    }
                }
            }
        } else if ev_type == "user" {
            if let Some(content) = obj
                .get("message")
                .and_then(Value::as_object)
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            {
                for block in content {
                    let Some(b) = block.as_object() else { continue };
                    if b.get("type").and_then(Value::as_str) == Some("tool_result") {
                        if let Some(tool_id) = b.get("tool_use_id").and_then(Value::as_str) {
                            let existing = sink.find_tool(tool_id);
                            let out_text = tool_output_text(b.get("content"))
                                .map(|s| truncate_chars(&s, MAX_TOOL_OUTPUT));
                            let end = now_ms();
                            let dur = self.tool_starts.remove(tool_id).map(|s| {
                                self.tool_intervals.push((s, end));
                                end - s
                            });
                            let is_err = json_flag_present(b.get("is_error"));
                            let status = if is_err {
                                if is_user_stopped_tool_output(out_text.as_deref()) {
                                    ToolCallStatus::Stopped
                                } else {
                                    ToolCallStatus::Error
                                }
                            } else {
                                ToolCallStatus::Done
                            };
                            sink.upsert_tool_call(ToolCallItem {
                                id: tool_id.to_string(),
                                name: existing
                                    .as_ref()
                                    .map(|e| e.name.clone())
                                    .unwrap_or_else(|| "Tool".to_string()),
                                input_summary: existing
                                    .as_ref()
                                    .map(|e| e.input_summary.clone())
                                    .unwrap_or_default(),
                                input_json: existing.and_then(|e| e.input_json),
                                output: out_text,
                                status,
                                duration_ms: dur,
                                has_details: false,
                            });
                        }
                    }
                }
            }
        } else if ev_type == "result" {
            if let Some(res_val) = obj.get("result").and_then(Value::as_str) {
                let cur_empty = sink.is_text_empty();
                if !res_val.is_empty() && cur_empty {
                    sink.emit_delta(Some(res_val.to_string()), None, false);
                }
                if json_flag_present(obj.get("is_error")) {
                    sink.set_error(res_val.to_string());
                }
            }
            if let Some(u) = obj.get("usage").and_then(Value::as_object) {
                self.usage.seen_usage = true;
                add_opt_u64(
                    &mut self.usage.input_tokens,
                    value_as_u64(u.get("input_tokens")),
                );
                let cached = match (
                    value_as_u64(u.get("cache_read_input_tokens")),
                    value_as_u64(u.get("cache_creation_input_tokens")),
                ) {
                    (Some(r), Some(c)) => Some(r.saturating_add(c)),
                    (Some(r), None) => Some(r),
                    (None, Some(c)) => Some(c),
                    (None, None) => None,
                };
                add_opt_u64(&mut self.usage.cached_input_tokens, cached);
                add_opt_u64(
                    &mut self.usage.output_tokens,
                    value_as_u64(u.get("output_tokens")),
                );
                let thinking = u
                    .get("output_tokens_details")
                    .and_then(Value::as_object)
                    .and_then(|d| value_as_u64(d.get("thinking_tokens")));
                add_opt_u64(&mut self.usage.thinking_tokens, thinking);
                add_opt_u64(
                    &mut self.usage.duration_ms,
                    value_as_u64(obj.get("duration_ms")),
                );
            }
            if let Some(api_ms) = value_as_u64(obj.get("duration_api_ms")) {
                // Claude CLI reports cumulative duration_api_ms across multi-result runs and
                // across resumed sessions (matching cost-state.totalAPIDuration).
                self.usage.duration_api_ms = Some(match self.usage.duration_api_ms {
                    Some(prev) => prev.max(api_ms),
                    None => api_ms,
                });
            }
            if let Some(cost) = obj
                .get("total_cost_usd")
                .and_then(is_finite_number)
                .filter(|&c| c >= 0.0)
            {
                self.usage.seen_usage = true;
                // Claude CLI reports cumulative total_cost_usd across multi-result runs and
                // across resumed sessions.
                self.usage.total_cost_usd = Some(match self.usage.total_cost_usd {
                    Some(prev) => prev.max(cost),
                    None => cost,
                });
            }
            if let Some(denials) = obj.get("permission_denials").and_then(Value::as_array) {
                for d in denials {
                    if let Some(dobj) = d.as_object() {
                        self.denied
                            .push(denied_from(dobj, "tool", "Permission Required", false));
                    }
                }
            }
        }
    }

    fn finish(mut self: Box<Self>) -> TurnOutcome {
        let finished_at = now_ms();
        for (_, start) in self.tool_starts.drain() {
            self.tool_intervals.push((start, finished_at));
        }

        let session_id = session_ref_value(self.session_ref.as_ref());
        let matching_prior = self
            .prior_session_usage
            .as_ref()
            .filter(|b| Some(b.session_id.as_str()) == session_id.as_deref());

        let raw_cost_nanos = self.usage.total_cost_usd.and_then(usd_to_nanos);
        let (per_message_cost, session_cost) = if let Some(raw_cost) = self.usage.total_cost_usd {
            let per_message = match (matching_prior, raw_cost_nanos) {
                (Some(prior), Some(raw_n)) if prior.valid => prior
                    .cost_usd_nanos
                    .filter(|&prior_n| raw_n >= prior_n)
                    .map(|prior_n| nanos_to_usd(raw_n - prior_n)),
                (None, _) if !self.is_resume => Some(raw_cost),
                _ => None,
            };
            (per_message, Some(raw_cost))
        } else {
            (None, None)
        };

        let raw_api_ms = self.usage.duration_api_ms;
        let has_baseline_counters = raw_cost_nanos.is_some() || raw_api_ms.is_some();
        let session_usage = if has_baseline_counters {
            session_id.map(|sid| SessionUsageBaseline {
                session_id: sid,
                input_tokens: None,
                output_tokens: None,
                thinking_tokens: None,
                cached_input_tokens: None,
                cost_usd_nanos: raw_cost_nanos,
                duration_api_ms: raw_api_ms,
                valid: true,
            })
        } else {
            session_id.map(|sid| SessionUsageBaseline {
                session_id: sid,
                input_tokens: matching_prior.and_then(|p| p.input_tokens),
                output_tokens: matching_prior.and_then(|p| p.output_tokens),
                thinking_tokens: matching_prior.and_then(|p| p.thinking_tokens),
                cached_input_tokens: matching_prior.and_then(|p| p.cached_input_tokens),
                cost_usd_nanos: matching_prior.and_then(|p| p.cost_usd_nanos),
                duration_api_ms: matching_prior.and_then(|p| p.duration_api_ms),
                valid: false,
            })
        };

        let usage = self.usage.seen_usage.then(|| UsageStats {
            input_tokens: self.usage.input_tokens,
            cached_input_tokens: self.usage.cached_input_tokens,
            output_tokens: self.usage.output_tokens,
            thinking_tokens: self.usage.thinking_tokens,
            cost_usd: per_message_cost,
            session_cost_usd: session_cost,
            duration_ms: self
                .usage
                .duration_ms
                .map(|d| i64::try_from(d).unwrap_or(i64::MAX)),
        });

        let throughput = self
            .usage
            .output_tokens
            .filter(|&tokens| tokens > 0)
            .and_then(|output_tokens| {
                let api_ms = if let Some(raw_api) = raw_api_ms {
                    let delta = match matching_prior {
                        Some(prior) if prior.valid => prior
                            .duration_api_ms
                            .filter(|&prior_api| raw_api >= prior_api)
                            .map(|prior_api| raw_api - prior_api),
                        None if !self.is_resume => Some(raw_api),
                        _ => None,
                    };
                    delta.filter(|&d| d > 0)?
                } else {
                    let base_ms = self
                        .usage
                        .duration_ms
                        .unwrap_or_else(|| (finished_at - self.started_at).max(0) as u64);
                    let tool_ms =
                        union_interval_ms(&self.tool_intervals, self.started_at, finished_at);
                    let active_ms = base_ms.saturating_sub(tool_ms);
                    (active_ms > 0).then_some(active_ms)?
                };
                Some(GenerationSample {
                    output_tokens,
                    duration_ms: api_ms,
                })
            });

        TurnOutcome {
            session_ref: self.session_ref,
            usage,
            denied: self.denied,
            throughput,
            session_usage,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::harnesses::turn::{test_request, test_tab, TestTurnEnv};

    #[test]
    fn fallback_model_runs_only_when_the_tab_has_no_model() {
        let model_arg = |tab_model: Option<&str>, fallback: Option<&str>| {
            let mut req = test_request(test_tab(tab_model, None), PermissionMode::Plan, false);
            req.fallback_model = fallback.map(str::to_string);
            let args = prepare_turn(req).args;
            args.iter()
                .position(|a| a == "--model")
                .map(|i| args[i + 1].clone())
        };
        assert_eq!(
            model_arg(None, Some("fallback-1")).as_deref(),
            Some("fallback-1")
        );
        assert_eq!(
            model_arg(Some("chosen-1"), Some("fallback-1")).as_deref(),
            Some("chosen-1")
        );
        assert_eq!(model_arg(None, None), None);
        assert_eq!(model_arg(None, Some("--bad flag")), None);
    }

    #[test]
    fn new_session_arguments() {
        let turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::AcceptEdits,
            false,
        ));
        assert_eq!(
            turn.args,
            [
                "-p",
                "--output-format",
                "stream-json",
                "--verbose",
                "--include-partial-messages",
                "--permission-mode",
                "acceptEdits",
                "--append-system-prompt",
                "SYS",
                "--",
                "hello",
            ]
        );
    }

    #[test]
    fn resume_ignores_another_harness_session() {
        let tab = test_tab(Some("opus"), Some(("claude", "sess-1")));
        let turn = prepare_turn(test_request(tab, PermissionMode::FullAccess, false));
        assert_eq!(
            turn.args,
            [
                "-p",
                "--output-format",
                "stream-json",
                "--verbose",
                "--include-partial-messages",
                "--dangerously-skip-permissions",
                "--resume",
                "sess-1",
                "--model",
                "opus",
                "--append-system-prompt",
                "SYS",
                "--",
                "hello",
            ]
        );
        let other = test_tab(None, Some(("codex", "t-1")));
        let turn = prepare_turn(test_request(other, PermissionMode::Default, false));
        assert!(!turn.args.iter().any(|a| a == "--resume"));
    }

    #[test]
    fn dash_prefixed_prompts_follow_end_of_options_marker() {
        for prompt in ["- fix bug", "--dangerously-skip-permissions"] {
            let mut req = test_request(test_tab(None, None), PermissionMode::Plan, false);
            req.prompt = prompt.to_string();
            let turn = prepare_turn(req);
            let tail = &turn.args[turn.args.len() - 2..];
            assert_eq!(tail, ["--", prompt]);
            // Flag injection text must only appear after `--`, never before it.
            let marker_idx = turn.args.iter().position(|a| a == "--").unwrap();
            assert!(
                !turn.args[..marker_idx]
                    .iter()
                    .any(|a| a == "--dangerously-skip-permissions"),
                "unexpected flag before `--`: {:?}",
                turn.args
            );
        }
    }

    #[test]
    fn invalid_model_and_session_id_are_never_forwarded_to_cli() {
        let tab = test_tab(
            Some("--dangerously-skip-permissions"),
            Some(("claude", "--bad-session")),
        );
        let turn = prepare_turn(test_request(tab, PermissionMode::Plan, false));
        assert!(!turn.args.iter().any(|a| a == "--model"));
        assert!(!turn.args.iter().any(|a| a == "--resume"));
        assert!(!turn
            .args
            .iter()
            .any(|a| a == "--dangerously-skip-permissions" || a == "--bad-session"));
    }

    #[test]
    fn accumulates_multiple_results_and_uses_api_duration_for_throughput() {
        let env = TestTurnEnv::new("claude");
        let mut turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        // First sub-turn: 20 minutes wall time (mostly tools), 25s API time, 2000 output tokens.
        turn.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":1200000,"duration_api_ms":25000,"total_cost_usd":0.75,"usage":{"input_tokens":10,"output_tokens":2000,"output_tokens_details":{"thinking_tokens":400}}}"#,
            &env.sink,
        );
        // Second sub-turn (e.g. after ScheduleWakeup): 4s wall time, +3s API time, 240 output tokens.
        // Both total_cost_usd and duration_api_ms in Claude CLI are cumulative for the session.
        turn.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":4000,"duration_api_ms":28000,"total_cost_usd":0.92,"usage":{"input_tokens":6,"output_tokens":240,"output_tokens_details":{"thinking_tokens":50}}}"#,
            &env.sink,
        );
        let outcome = turn.parser.finish();
        let usage = outcome.usage.expect("usage");
        assert_eq!(usage.input_tokens, Some(16));
        assert_eq!(usage.output_tokens, Some(2240));
        assert_eq!(usage.thinking_tokens, Some(450));
        assert_eq!(usage.cost_usd, Some(0.92));
        assert_eq!(usage.duration_ms, Some(1_204_000));
        assert_eq!(
            outcome.throughput,
            Some(GenerationSample {
                output_tokens: 2240,
                duration_ms: 28_000,
            })
        );
        let baseline = outcome.session_usage.expect("baseline");
        assert_eq!(baseline.duration_api_ms, Some(28_000));
        assert!(baseline.valid);
    }

    #[test]
    fn fallback_without_api_duration_subtracts_tool_intervals() {
        let env = TestTurnEnv::new("claude");
        let mut parser = ClaudeTurn {
            session_ref: None,
            is_resume: false,
            prior_session_usage: None,
            usage: ClaudeUsageAccum::default(),
            saw_partial: false,
            denied: Vec::new(),
            started_at: 1000,
            tool_starts: HashMap::new(),
            // Two overlapping tool calls covering [2000, 7000] = 5000ms total union.
            tool_intervals: vec![(2000, 5000), (4000, 7000)],
            breaks: BlockBreaks::default(),
        };
        parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":8000,"usage":{"input_tokens":10,"output_tokens":240}}"#,
            &env.sink,
        );
        let outcome = Box::new(parser).finish();
        assert_eq!(
            outcome.throughput,
            Some(GenerationSample {
                output_tokens: 240,
                duration_ms: 3000,
            })
        );
    }

    #[test]
    fn consecutive_turns_report_per_message_cost_deltas_and_cached_tokens() {
        let env = TestTurnEnv::new("claude");

        // Turn 1: fresh session, cumulative cost $0.01, 2 uncached + 100 cache read + 10 cache creation.
        let mut turn1 = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        turn1.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":1000,"total_cost_usd":0.01,"usage":{"input_tokens":2,"cache_read_input_tokens":100,"cache_creation_input_tokens":10,"output_tokens":50}}"#,
            &env.sink,
        );
        let outcome1 = turn1.parser.finish();
        let usage1 = outcome1.usage.expect("turn 1 usage");
        assert_eq!(usage1.input_tokens, Some(2));
        assert_eq!(usage1.cached_input_tokens, Some(110));
        assert_eq!(usage1.output_tokens, Some(50));
        assert_eq!(usage1.cost_usd, Some(0.01));
        assert_eq!(usage1.session_cost_usd, Some(0.01));
        let baseline1 = outcome1.session_usage.expect("turn 1 baseline");
        assert_eq!(baseline1.session_id, "s1");
        assert_eq!(baseline1.cost_usd_nanos, Some(10_000_000));
        assert!(baseline1.valid);

        // Turn 2: resumed session with prior baseline, cumulative cost $0.03 -> per-message $0.02.
        let mut req2 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req2.prior_session_usage = Some(baseline1);
        let mut turn2 = prepare_turn(req2);
        turn2.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":1200,"total_cost_usd":0.03,"usage":{"input_tokens":2,"cache_read_input_tokens":200,"cache_creation_input_tokens":15,"output_tokens":80}}"#,
            &env.sink,
        );
        let outcome2 = turn2.parser.finish();
        let usage2 = outcome2.usage.expect("turn 2 usage");
        assert_eq!(usage2.input_tokens, Some(2));
        assert_eq!(usage2.cached_input_tokens, Some(215));
        assert_eq!(usage2.cost_usd, Some(0.02));
        assert_eq!(usage2.session_cost_usd, Some(0.03));
        assert!(
            (usage1.cost_usd.unwrap() + usage2.cost_usd.unwrap() - 0.03).abs() < 1e-12,
            "per-message costs must sum to session total"
        );
        let baseline2 = outcome2.session_usage.expect("turn 2 baseline");
        assert_eq!(baseline2.cost_usd_nanos, Some(30_000_000));
        assert!(baseline2.valid);
    }

    #[test]
    fn resumed_turn_without_valid_baseline_reports_session_total_and_recovers() {
        let env = TestTurnEnv::new("claude");

        // Resumed turn with no prior baseline (e.g. upgraded from older daemon state).
        let mut turn1 = prepare_turn(test_request(
            test_tab(None, Some(("claude", "s-old"))),
            PermissionMode::FullAccess,
            false,
        ));
        turn1.parser.handle_line(
            r#"{"type":"result","session_id":"s-old","duration_ms":27700,"total_cost_usd":19.9784,"usage":{"input_tokens":8,"cache_read_input_tokens":412000,"output_tokens":2129}}"#,
            &env.sink,
        );
        let outcome1 = turn1.parser.finish();
        let usage1 = outcome1.usage.expect("usage1");
        assert_eq!(usage1.cost_usd, None);
        assert_eq!(usage1.session_cost_usd, Some(19.9784));
        assert_eq!(usage1.cached_input_tokens, Some(412_000));
        let baseline1 = outcome1.session_usage.expect("recovered baseline");
        assert_eq!(baseline1.cost_usd_nanos, Some(19_978_400_000));
        assert!(baseline1.valid);

        // Following turn now has a valid baseline and reports exact per-message delta.
        let mut req2 = test_request(
            test_tab(None, Some(("claude", "s-old"))),
            PermissionMode::FullAccess,
            false,
        );
        req2.prior_session_usage = Some(baseline1);
        let mut turn2 = prepare_turn(req2);
        turn2.parser.handle_line(
            r#"{"type":"result","session_id":"s-old","duration_ms":3000,"total_cost_usd":19.9984,"usage":{"input_tokens":10,"cache_read_input_tokens":420000,"output_tokens":300}}"#,
            &env.sink,
        );
        let outcome2 = turn2.parser.finish();
        let usage2 = outcome2.usage.expect("usage2");
        assert_eq!(usage2.cost_usd, Some(0.02));
        assert_eq!(usage2.session_cost_usd, Some(19.9984));
        let baseline2 = outcome2.session_usage.expect("baseline2");
        assert!(baseline2.valid);

        // Interrupted turn without a result invalidates the baseline.
        let mut req3 = test_request(
            test_tab(None, Some(("claude", "s-old"))),
            PermissionMode::FullAccess,
            false,
        );
        req3.prior_session_usage = Some(baseline2);
        let aborted = prepare_turn(req3).parser.finish();
        let invalidated = aborted.session_usage.expect("invalidated baseline");
        assert!(!invalidated.valid);
        assert_eq!(invalidated.cost_usd_nanos, Some(19_998_400_000));

        // Next turn after invalidation withholds per-message cost and shows session total.
        let mut req4 = test_request(
            test_tab(None, Some(("claude", "s-old"))),
            PermissionMode::FullAccess,
            false,
        );
        req4.prior_session_usage = Some(invalidated);
        let mut turn4 = prepare_turn(req4);
        turn4.parser.handle_line(
            r#"{"type":"result","session_id":"s-old","duration_ms":2000,"total_cost_usd":20.0500,"usage":{"input_tokens":5,"output_tokens":100}}"#,
            &env.sink,
        );
        let outcome4 = turn4.parser.finish();
        let usage4 = outcome4.usage.expect("usage4");
        assert_eq!(usage4.cost_usd, None);
        assert_eq!(usage4.session_cost_usd, Some(20.05));
        assert!(outcome4.session_usage.expect("recovered").valid);
    }

    #[test]
    fn multi_result_resumed_turn_subtracts_prior_baseline_once_and_sums_cached_tokens() {
        let env = TestTurnEnv::new("claude");
        let mut req = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req.prior_session_usage = Some(SessionUsageBaseline {
            session_id: "s1".to_string(),
            input_tokens: None,
            output_tokens: None,
            thinking_tokens: None,
            cached_input_tokens: None,
            cost_usd_nanos: Some(100_000_000), // $0.10
            duration_api_ms: Some(567_039),
            valid: true,
        });
        let mut turn = prepare_turn(req);
        turn.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":1000,"duration_api_ms":660000,"total_cost_usd":0.15,"usage":{"input_tokens":4,"cache_read_input_tokens":1000,"cache_creation_input_tokens":200,"output_tokens":100}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":1500,"duration_api_ms":681048,"total_cost_usd":0.22,"usage":{"input_tokens":6,"cache_read_input_tokens":1500,"output_tokens":150}}"#,
            &env.sink,
        );
        let outcome = turn.parser.finish();
        let usage = outcome.usage.expect("usage");
        assert_eq!(usage.input_tokens, Some(10));
        assert_eq!(usage.cached_input_tokens, Some(2700));
        assert_eq!(usage.cost_usd, Some(0.12));
        assert_eq!(usage.session_cost_usd, Some(0.22));
        assert_eq!(
            outcome.throughput,
            Some(GenerationSample {
                output_tokens: 250,
                duration_ms: 681_048 - 567_039,
            })
        );
        assert_eq!(
            outcome.session_usage.expect("baseline").duration_api_ms,
            Some(681_048)
        );
    }

    #[test]
    fn consecutive_resumed_turns_subtract_cumulative_api_duration_and_handle_missing_or_invalid_baselines(
    ) {
        let env = TestTurnEnv::new("claude");

        // Turn 1: fresh session with zero initial API duration (e.g. fast non-token result).
        let mut turn1 = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        turn1.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":2700,"duration_api_ms":0,"total_cost_usd":0.01,"usage":{"input_tokens":0,"output_tokens":0}}"#,
            &env.sink,
        );
        let outcome1 = turn1.parser.finish();
        assert_eq!(outcome1.throughput, None);
        let baseline1 = outcome1.session_usage.expect("turn 1 baseline");
        assert_eq!(baseline1.duration_api_ms, Some(0));
        assert!(baseline1.valid);

        // Turn 2: resumed with valid baseline 0 -> delta is full 10_000ms.
        let mut req2 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req2.prior_session_usage = Some(baseline1);
        let mut turn2 = prepare_turn(req2);
        turn2.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":12000,"duration_api_ms":10000,"total_cost_usd":0.10,"usage":{"input_tokens":10,"output_tokens":1000}}"#,
            &env.sink,
        );
        let outcome2 = turn2.parser.finish();
        assert_eq!(
            outcome2.throughput,
            Some(GenerationSample {
                output_tokens: 1000,
                duration_ms: 10_000,
            })
        );
        let baseline2 = outcome2.session_usage.expect("turn 2 baseline");
        assert_eq!(baseline2.duration_api_ms, Some(10_000));

        // Turn 3: resumed with cumulative 19_500ms -> delta is 9_500ms.
        let mut req3 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req3.prior_session_usage = Some(baseline2);
        let mut turn3 = prepare_turn(req3);
        turn3.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":9600,"duration_api_ms":19500,"total_cost_usd":0.19,"usage":{"input_tokens":2,"output_tokens":950}}"#,
            &env.sink,
        );
        let outcome3 = turn3.parser.finish();
        assert_eq!(
            outcome3.throughput,
            Some(GenerationSample {
                output_tokens: 950,
                duration_ms: 9_500,
            })
        );
        let baseline3 = outcome3.session_usage.expect("turn 3 baseline");
        assert_eq!(baseline3.duration_api_ms, Some(19_500));

        // Turn 4: aborted turn invalidates baseline while preserving prior counters.
        let mut req4 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req4.prior_session_usage = Some(baseline3);
        let aborted = prepare_turn(req4).parser.finish();
        assert_eq!(aborted.throughput, None);
        let invalidated = aborted.session_usage.expect("invalidated baseline");
        assert!(!invalidated.valid);
        assert_eq!(invalidated.duration_api_ms, Some(19_500));

        // Turn 5: resumed after invalidation withholds throughput and recovers baseline.
        let mut req5 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req5.prior_session_usage = Some(invalidated);
        let mut turn5 = prepare_turn(req5);
        turn5.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":8000,"duration_api_ms":45000,"total_cost_usd":0.40,"usage":{"input_tokens":5,"output_tokens":800}}"#,
            &env.sink,
        );
        let outcome5 = turn5.parser.finish();
        assert_eq!(outcome5.throughput, None);
        let recovered = outcome5.session_usage.expect("recovered baseline");
        assert!(recovered.valid);
        assert_eq!(recovered.duration_api_ms, Some(45_000));

        // Turn 6: resumed with a legacy baseline that has cost but no duration_api_ms
        // withholds throughput rather than dividing by cumulative session API time.
        let mut req6 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req6.prior_session_usage = Some(SessionUsageBaseline {
            session_id: "s1".to_string(),
            input_tokens: None,
            output_tokens: None,
            thinking_tokens: None,
            cached_input_tokens: None,
            cost_usd_nanos: Some(400_000_000),
            duration_api_ms: None,
            valid: true,
        });
        let mut turn6 = prepare_turn(req6);
        turn6.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":5000,"duration_api_ms":50000,"total_cost_usd":0.45,"usage":{"input_tokens":5,"output_tokens":500}}"#,
            &env.sink,
        );
        let outcome6 = turn6.parser.finish();
        assert_eq!(outcome6.throughput, None);
        assert_eq!(
            outcome6.session_usage.expect("updated").duration_api_ms,
            Some(50_000)
        );

        // Turn 7: counter regression (raw < prior) withholds throughput and updates baseline.
        let mut req7 = test_request(
            test_tab(None, Some(("claude", "s1"))),
            PermissionMode::FullAccess,
            false,
        );
        req7.prior_session_usage = Some(recovered);
        let mut turn7 = prepare_turn(req7);
        turn7.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":5000,"duration_api_ms":40000,"total_cost_usd":0.50,"usage":{"input_tokens":5,"output_tokens":500}}"#,
            &env.sink,
        );
        let outcome7 = turn7.parser.finish();
        assert_eq!(outcome7.throughput, None);
        assert_eq!(
            outcome7
                .session_usage
                .expect("reset baseline")
                .duration_api_ms,
            Some(40_000)
        );
    }

    #[test]
    fn multi_block_stream_events_insert_exact_separators() {
        let env = TestTurnEnv::new("claude");
        let mut turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        let lines = [
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"thinking"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"step 1"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"\n"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"thinking"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"step 2"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"para 1"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":" cont"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"para 2\n\n"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"para 3"}}}"#,
        ];
        for line in lines {
            turn.parser.handle_line(line, &env.sink);
        }
        let msg = env.sink.snapshot_message();
        assert_eq!(msg.thinking.as_deref(), Some("step 1\n\nstep 2"));
        assert_eq!(msg.text, "para 1 cont\n\npara 2\n\npara 3");
    }

    #[test]
    fn user_stopped_tool_result_maps_to_stopped_while_real_error_stays_error() {
        let env = TestTurnEnv::new("claude");
        let mut turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        turn.parser.handle_line(
            r#"{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t_stop","name":"Bash","input":{"command":"sleep 60"}},{"type":"tool_use","id":"t_err","name":"Bash","input":{"command":"false"}}]}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"type":"user","message":{"content":[{"type":"tool_result","tool_use_id":"t_stop","is_error":true,"content":"Request interrupted by user for tool use"},{"type":"tool_result","tool_use_id":"t_err","is_error":true,"content":"Exit code 1: connection aborted"}]}}"#,
            &env.sink,
        );
        let msg = env.sink.snapshot_message();
        let stopped = msg.tool_calls.iter().find(|t| t.id == "t_stop").unwrap();
        let errored = msg.tool_calls.iter().find(|t| t.id == "t_err").unwrap();
        assert_eq!(stopped.status, ToolCallStatus::Stopped);
        assert_eq!(errored.status, ToolCallStatus::Error);
    }
}
