//! Turn execution for the Claude Code harness: CLI arguments and stream-json event parsing.

use serde_json::Value;
use std::collections::HashMap;

use crate::harnesses::turn::{
    denied_from, json_flag_present, tool_output_text, truncate_chars, union_interval_ms,
    validate_model_name, validate_session_id, value_as_u64, GenerationSample, PreparedTurn,
    TurnOutcome, TurnParser, TurnRequest, TurnSink, MAX_TOOL_OUTPUT,
};
use crate::protocol::{AgentSessionRef, DeniedAction, ToolCallItem, UsageStats};
use crate::util::{block_separator, is_finite_number, now_ms, BlockBreaks};

/// Builds the CLI arguments for one turn and the parser for its output.
pub(crate) fn prepare_turn(req: TurnRequest) -> PreparedTurn {
    let TurnRequest {
        tab,
        prompt,
        permission_mode,
        system_prompt,
        attachments_dir,
        ..
    } = req;

    let mut args = vec![
        "-p".to_string(),
        "--output-format".to_string(),
        "stream-json".to_string(),
        "--verbose".to_string(),
        "--include-partial-messages".to_string(),
    ];
    match permission_mode.as_str() {
        "full-access" => args.push("--dangerously-skip-permissions".to_string()),
        "accept-edits" => {
            args.push("--permission-mode".to_string());
            args.push("acceptEdits".to_string());
        }
        "plan" => {
            args.push("--permission-mode".to_string());
            args.push("plan".to_string());
        }
        _ => {
            args.push("--permission-mode".to_string());
            args.push("default".to_string());
        }
    }
    let session = tab.session_ref.clone();
    if let Some(sid) = session
        .as_ref()
        .filter(|s| s.kind == "claude" && validate_session_id(&s.value).is_ok())
        .map(|s| s.value.as_str())
    {
        args.push("--resume".to_string());
        args.push(sid.to_string());
    }
    if let Some(model) = tab
        .model
        .as_deref()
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
    output_tokens: Option<u64>,
    thinking_tokens: Option<u64>,
    cost_usd: Option<f64>,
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
    usage: ClaudeUsageAccum,
    saw_partial: bool,
    denied: Vec<DeniedAction>,
    started_at: i64,
    tool_starts: HashMap<String, i64>,
    tool_intervals: Vec<(i64, i64)>,
    breaks: BlockBreaks,
}

impl TurnParser for ClaudeTurn {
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
                let mut message = sink.message();
                if message.model.is_none() {
                    message.model = Some(model.to_string());
                }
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
                                    let existing = sink.message().text.clone();
                                    let sep = self.breaks.take_text(Some(existing.as_str()));
                                    sink.emit_delta(Some(format!("{sep}{t}")), None, false);
                                }
                            }
                        } else if dtype == "thinking_delta" {
                            if let Some(t) = d
                                .get("thinking")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                            {
                                let existing = sink.message().thinking.clone();
                                let sep = self.breaks.take_thinking(existing.as_deref());
                                sink.emit_delta(None, Some(format!("{sep}{t}")), false);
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
                                let existing = sink.message().text.clone();
                                let sep = block_separator(Some(existing.as_str()));
                                sink.emit_delta(Some(format!("{sep}{t}")), None, false);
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
                                status: if is_err { "error" } else { "done" }.to_string(),
                                duration_ms: dur,
                                has_details: false,
                            });
                        }
                    }
                }
            }
        } else if ev_type == "result" {
            if let Some(res_val) = obj.get("result").and_then(Value::as_str) {
                let cur_empty = sink.message().text.trim().is_empty();
                if !res_val.is_empty() && cur_empty {
                    sink.emit_delta(Some(res_val.to_string()), None, false);
                }
                if json_flag_present(obj.get("is_error")) {
                    sink.message().error = Some(res_val.to_string());
                }
            }
            if let Some(u) = obj.get("usage").and_then(Value::as_object) {
                self.usage.seen_usage = true;
                add_opt_u64(
                    &mut self.usage.input_tokens,
                    value_as_u64(u.get("input_tokens")),
                );
                add_opt_u64(
                    &mut self.usage.output_tokens,
                    value_as_u64(u.get("output_tokens")),
                );
                let thinking = u
                    .get("output_tokens_details")
                    .and_then(Value::as_object)
                    .and_then(|d| value_as_u64(d.get("thinking_tokens")));
                add_opt_u64(&mut self.usage.thinking_tokens, thinking);
                if let Some(cost) = obj.get("total_cost_usd").and_then(is_finite_number) {
                    // Claude CLI reports cumulative total_cost_usd across multi-result runs.
                    self.usage.cost_usd = Some(match self.usage.cost_usd {
                        Some(prev) => prev.max(cost),
                        None => cost,
                    });
                }
                add_opt_u64(
                    &mut self.usage.duration_ms,
                    value_as_u64(obj.get("duration_ms")),
                );
                add_opt_u64(
                    &mut self.usage.duration_api_ms,
                    value_as_u64(obj.get("duration_api_ms")),
                );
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

        let usage = self.usage.seen_usage.then(|| UsageStats {
            input_tokens: self.usage.input_tokens,
            output_tokens: self.usage.output_tokens,
            thinking_tokens: self.usage.thinking_tokens,
            cost_usd: self.usage.cost_usd,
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
                let api_ms = self.usage.duration_api_ms.filter(|&d| d > 0).or_else(|| {
                    let base_ms = self
                        .usage
                        .duration_ms
                        .unwrap_or_else(|| (finished_at - self.started_at).max(0) as u64);
                    let tool_ms =
                        union_interval_ms(&self.tool_intervals, self.started_at, finished_at);
                    let active_ms = base_ms.saturating_sub(tool_ms);
                    (active_ms > 0).then_some(active_ms)
                })?;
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
            session_usage: None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::harnesses::turn::{test_request, test_tab, TestTurnEnv};

    #[test]
    fn new_session_arguments() {
        let turn = prepare_turn(test_request(test_tab(None, None), "accept-edits", false));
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
        let turn = prepare_turn(test_request(tab, "full-access", false));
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
        let turn = prepare_turn(test_request(other, "default", false));
        assert!(!turn.args.iter().any(|a| a == "--resume"));
    }

    #[test]
    fn dash_prefixed_prompts_follow_end_of_options_marker() {
        for prompt in ["- fix bug", "--dangerously-skip-permissions"] {
            let mut req = test_request(test_tab(None, None), "plan", false);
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
        let turn = prepare_turn(test_request(tab, "plan", false));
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
        let mut turn = prepare_turn(test_request(test_tab(None, None), "full-access", false));
        // First sub-turn: 20 minutes wall time (mostly tools), 25s API time, 2000 output tokens.
        turn.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":1200000,"duration_api_ms":25000,"total_cost_usd":0.75,"usage":{"input_tokens":10,"output_tokens":2000,"output_tokens_details":{"thinking_tokens":400}}}"#,
            &env.sink,
        );
        // Second sub-turn (e.g. after ScheduleWakeup): 4s wall time, 3s API time, 240 output tokens.
        // total_cost_usd in Claude CLI is cumulative for the invocation.
        turn.parser.handle_line(
            r#"{"type":"result","session_id":"s1","duration_ms":4000,"duration_api_ms":3000,"total_cost_usd":0.92,"usage":{"input_tokens":6,"output_tokens":240,"output_tokens_details":{"thinking_tokens":50}}}"#,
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
    }

    #[test]
    fn fallback_without_api_duration_subtracts_tool_intervals() {
        let env = TestTurnEnv::new("claude");
        let mut parser = ClaudeTurn {
            session_ref: None,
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
}
