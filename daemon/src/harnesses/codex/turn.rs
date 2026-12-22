//! Turn execution for the Codex harness: CLI arguments and stream-json event parsing.

use serde_json::{json, Value};
use std::collections::HashMap;

use crate::harnesses::turn::{
    cumulative_delta, is_user_stopped_tool_output, prepend_separator, session_ref_value,
    toml_basic_string, truncate_chars, union_interval_ms, validate_model_name, validate_session_id,
    value_as_u64, GenerationSample, PreparedTurn, SessionUsageBaseline, TurnOutcome, TurnParser,
    TurnRequest, TurnSink, MAX_TOOL_OUTPUT,
};
use crate::protocol::{AgentSessionRef, PermissionMode, ToolCallItem, ToolCallStatus, UsageStats};
use crate::sys::util::{
    json_pretty, json_scalar_string, now_ms, rand_hex, summarize_tool_input, truncate,
};

/// Builds the CLI arguments for one turn and the parser for its output.
pub(crate) fn prepare_turn(req: TurnRequest) -> PreparedTurn {
    let TurnRequest {
        tab,
        fallback_model,
        prompt,
        cwd,
        permission_mode,
        system_prompt,
        prior_session_usage,
        ..
    } = req;

    let session = tab.session_ref.clone();
    let resume_id = session
        .as_ref()
        .filter(|s| s.kind == "codex" && validate_session_id(&s.value).is_ok())
        .map(|s| s.value.clone());
    let is_resume = resume_id.is_some();

    let mut args = if is_resume {
        vec![
            "exec".to_string(),
            "resume".to_string(),
            "--json".to_string(),
            "--skip-git-repo-check".to_string(),
        ]
    } else {
        vec![
            "exec".to_string(),
            "--json".to_string(),
            "--skip-git-repo-check".to_string(),
            "-C".to_string(),
            cwd.clone(),
        ]
    };

    if permission_mode == PermissionMode::FullAccess {
        args.push("--dangerously-bypass-approvals-and-sandbox".to_string());
    } else {
        let sandbox_mode = if permission_mode == PermissionMode::Plan {
            "read-only"
        } else {
            "workspace-write"
        };
        if is_resume {
            // `codex exec resume` does not accept `-s/--sandbox`, so override `sandbox_mode`
            // via `-c` so plan/default sandboxing stays enforced on every resumed turn.
            args.push("-c".to_string());
            args.push(format!("sandbox_mode={}", toml_basic_string(sandbox_mode)));
        } else {
            args.push("-s".to_string());
            args.push(sandbox_mode.to_string());
        }
    }
    if let Some(model) = tab
        .model
        .as_deref()
        .or(fallback_model.as_deref())
        .filter(|s| validate_model_name(s).is_ok())
    {
        args.push("-m".to_string());
        args.push(model.to_string());
    }
    args.push("-c".to_string());
    args.push(format!(
        "developer_instructions={}",
        toml_basic_string(&system_prompt)
    ));
    // Terminate CLI options before positional arguments so dash-prefixed prompts
    // are never parsed as Codex options or subcommands.
    args.push("--".to_string());
    if let Some(ref tid) = resume_id {
        args.push(tid.clone());
        args.push(prompt);
    } else {
        args.push(prompt);
    }

    let parser = CodexTurn {
        session_ref: session,
        is_resume,
        prior_session_usage,
        raw_usage: None,
        started_at: now_ms(),
        turn_started_at: None,
        turn_completed_at: None,
        tool_starts: HashMap::new(),
        active_tool_starts: HashMap::new(),
        tool_intervals: Vec::new(),
    };
    PreparedTurn {
        args,
        status: "Codex is working…",
        parser: Box::new(parser),
    }
}

struct CodexRawUsage {
    input_tokens: Option<u64>,
    cached_input_tokens: Option<u64>,
    output_tokens: Option<u64>,
    thinking_tokens: Option<u64>,
}

struct CodexTurn {
    session_ref: Option<AgentSessionRef>,
    is_resume: bool,
    prior_session_usage: Option<SessionUsageBaseline>,
    raw_usage: Option<CodexRawUsage>,
    started_at: i64,
    turn_started_at: Option<i64>,
    turn_completed_at: Option<i64>,
    tool_starts: HashMap<String, i64>,
    active_tool_starts: HashMap<String, i64>,
    tool_intervals: Vec<(i64, i64)>,
}

impl TurnParser for CodexTurn {
    #[allow(clippy::too_many_lines)] // Streaming JSONL event dispatch across Codex events.
    fn handle_line(&mut self, line: &str, sink: &TurnSink) {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            return;
        }
        let Ok(Value::Object(obj)) = serde_json::from_str::<Value>(trimmed) else {
            return;
        };
        let ev_type = obj.get("type").and_then(Value::as_str).unwrap_or("");
        if ev_type == "thread.started" {
            if let Some(thread_id) = obj
                .get("thread_id")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                sink.persist_session_ref(&mut self.session_ref, "codex", thread_id);
            }
        } else if ev_type == "turn.started" {
            self.turn_started_at.get_or_insert_with(now_ms);
        } else if matches!(ev_type, "item.started" | "item.updated" | "item.completed") {
            if let Some(item) = obj.get("item").and_then(Value::as_object) {
                let item_id = item
                    .get("id")
                    .filter(|v| !v.is_null())
                    .map(json_scalar_string)
                    .unwrap_or_else(|| format!("item_{}", rand_hex(4)));
                let item_type = item.get("type").and_then(Value::as_str).unwrap_or("");
                let completed = ev_type == "item.completed";
                if !item_type.is_empty() && !matches!(item_type, "reasoning" | "agent_message") {
                    if ev_type == "item.started" {
                        self.active_tool_starts
                            .entry(item_id.clone())
                            .or_insert_with(now_ms);
                    } else if completed {
                        if let Some(s) = self.active_tool_starts.remove(&item_id) {
                            self.tool_intervals.push((s, now_ms()));
                        }
                    }
                }
                if item_type == "reasoning" && completed {
                    if let Some(t) = item.get("text").and_then(Value::as_str) {
                        let prefix = sink.thinking_block_separator();
                        sink.emit_delta(None, Some(prepend_separator(prefix, t)), false);
                    }
                } else if item_type == "agent_message" && completed {
                    if let Some(t) = item.get("text").and_then(Value::as_str) {
                        let prefix = sink.text_block_separator();
                        sink.emit_delta(Some(prepend_separator(prefix, t)), None, false);
                    }
                } else if item_type == "command_execution" {
                    let cmd = item
                        .get("command")
                        .filter(|v| !v.is_null())
                        .map(json_scalar_string)
                        .unwrap_or_else(|| "command".to_string());
                    let cmd_summary = summarize_tool_input(Some(&json!({ "command": cmd })));
                    if ev_type == "item.started" {
                        self.tool_starts.insert(item_id.clone(), now_ms());
                        sink.set_status_detail(&format!("$ {}", truncate(&cmd_summary, 50)));
                    }
                    let exit_code = item.get("exit_code").and_then(Value::as_i64);
                    let agg = item
                        .get("aggregated_output")
                        .and_then(Value::as_str)
                        .map(|s| truncate_chars(s, MAX_TOOL_OUTPUT));
                    let dur = if completed {
                        self.tool_starts.remove(&item_id).map(|s| now_ms() - s)
                    } else {
                        None
                    };
                    let status = if completed {
                        if exit_code.map(|c| c != 0).unwrap_or(false) {
                            if is_user_stopped_tool_output(agg.as_deref()) {
                                ToolCallStatus::Stopped
                            } else {
                                ToolCallStatus::Error
                            }
                        } else {
                            ToolCallStatus::Done
                        }
                    } else {
                        ToolCallStatus::Running
                    };
                    sink.upsert_tool_call(ToolCallItem {
                        id: item_id,
                        name: "Bash".to_string(),
                        input_summary: cmd_summary,
                        input_json: Some(json_pretty(&json!({ "command": cmd }))),
                        output: agg,
                        status,
                        duration_ms: dur,
                        has_details: false,
                    });
                }
            }
        } else if ev_type == "turn.completed" {
            self.turn_completed_at = Some(now_ms());
            if let Some(u) = obj.get("usage").and_then(Value::as_object) {
                self.raw_usage = Some(CodexRawUsage {
                    input_tokens: value_as_u64(u.get("input_tokens")),
                    cached_input_tokens: value_as_u64(u.get("cached_input_tokens")),
                    output_tokens: value_as_u64(u.get("output_tokens")),
                    thinking_tokens: value_as_u64(u.get("reasoning_output_tokens")),
                });
            }
        } else if ev_type == "error" {
            if let Some(err_msg) = obj.get("message").and_then(Value::as_str) {
                sink.set_error(err_msg.to_string());
            }
        } else if ev_type == "turn.failed" {
            let err_msg = obj
                .get("error")
                .and_then(|e| e.get("message"))
                .and_then(Value::as_str)
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .unwrap_or("Codex turn failed");
            sink.set_error(err_msg.to_string());
        }
    }

    fn finish(mut self: Box<Self>) -> TurnOutcome {
        let finished_at = self.turn_completed_at.unwrap_or_else(now_ms);
        let window_start = self.turn_started_at.unwrap_or(self.started_at);
        for (_, start) in self.active_tool_starts.drain() {
            self.tool_intervals.push((start, finished_at));
        }

        let session_id = session_ref_value(self.session_ref.as_ref());
        let matching_prior = self
            .prior_session_usage
            .as_ref()
            .filter(|b| Some(b.session_id.as_str()) == session_id.as_deref());

        let (usage, throughput, session_usage) = if let Some(raw) = self.raw_usage {
            let turn_in_total = cumulative_delta(
                raw.input_tokens,
                matching_prior.and_then(|p| p.input_tokens),
            );
            let prior_cached = matching_prior.and_then(|p| p.cached_input_tokens);
            let turn_cached = if self.is_resume && prior_cached.is_none() {
                None
            } else {
                cumulative_delta(raw.cached_input_tokens, prior_cached)
            };
            // Codex's `input_tokens` includes `cached_input_tokens`; split them so `UsageStats`
            // holds uncached `input_tokens` + `cached_input_tokens` consistently across harnesses.
            let turn_in = match (turn_in_total, turn_cached) {
                (Some(total), Some(cached)) => Some(total.saturating_sub(cached)),
                (total, _) => total,
            };
            let turn_out = cumulative_delta(
                raw.output_tokens,
                matching_prior.and_then(|p| p.output_tokens),
            );
            let turn_think = cumulative_delta(
                raw.thinking_tokens,
                matching_prior.and_then(|p| p.thinking_tokens),
            );
            let baseline_clean = match matching_prior {
                Some(p) => p.valid,
                None => !self.is_resume,
            };
            let usage = Some(UsageStats {
                input_tokens: turn_in,
                cached_input_tokens: turn_cached,
                output_tokens: turn_out,
                thinking_tokens: turn_think,
                cost_usd: None,
                session_cost_usd: None,
                duration_ms: None,
            });
            let throughput = if baseline_clean {
                turn_out
                    .filter(|&tokens| tokens > 0)
                    .and_then(|output_tokens| {
                        let elapsed_ms = (finished_at - window_start).max(0) as u64;
                        let tool_ms =
                            union_interval_ms(&self.tool_intervals, window_start, finished_at);
                        let active_ms = elapsed_ms.saturating_sub(tool_ms);
                        (active_ms > 0).then_some(GenerationSample {
                            output_tokens,
                            duration_ms: active_ms,
                        })
                    })
            } else {
                None
            };
            let updated_baseline = session_id.map(|sid| SessionUsageBaseline {
                session_id: sid,
                input_tokens: raw.input_tokens,
                output_tokens: raw.output_tokens,
                thinking_tokens: raw.thinking_tokens,
                cached_input_tokens: raw.cached_input_tokens,
                cost_usd_nanos: None,
                duration_api_ms: None,
                valid: true,
            });
            (usage, throughput, updated_baseline)
        } else {
            let invalidated = session_id.map(|sid| SessionUsageBaseline {
                session_id: sid,
                input_tokens: matching_prior.and_then(|p| p.input_tokens),
                output_tokens: matching_prior.and_then(|p| p.output_tokens),
                thinking_tokens: matching_prior.and_then(|p| p.thinking_tokens),
                cached_input_tokens: matching_prior.and_then(|p| p.cached_input_tokens),
                cost_usd_nanos: matching_prior.and_then(|p| p.cost_usd_nanos),
                duration_api_ms: matching_prior.and_then(|p| p.duration_api_ms),
                valid: false,
            });
            (None, None, invalidated)
        };

        TurnOutcome {
            session_ref: self.session_ref,
            usage,
            denied: Vec::new(),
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
                .position(|a| a == "-m")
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
            PermissionMode::Plan,
            false,
        ));
        assert_eq!(
            turn.args,
            [
                "exec",
                "--json",
                "--skip-git-repo-check",
                "-C",
                "/work",
                "-s",
                "read-only",
                "-c",
                "developer_instructions=\"SYS\"",
                "--",
                "hello",
            ]
        );
    }

    #[test]
    fn resume_arguments() {
        let tab = test_tab(Some("gpt-x"), Some(("codex", "thread-1")));
        let turn = prepare_turn(test_request(tab, PermissionMode::Default, false));
        assert_eq!(
            turn.args,
            [
                "exec",
                "resume",
                "--json",
                "--skip-git-repo-check",
                "-c",
                "sandbox_mode=\"workspace-write\"",
                "-m",
                "gpt-x",
                "-c",
                "developer_instructions=\"SYS\"",
                "--",
                "thread-1",
                "hello",
            ]
        );
    }

    #[test]
    fn resume_enforces_sandbox_for_plan_default_and_full_access_modes() {
        let tab = test_tab(Some("gpt-x"), Some(("codex", "thread-1")));

        let plan_turn = prepare_turn(test_request(tab.clone(), PermissionMode::Plan, false));
        assert!(
            plan_turn
                .args
                .windows(2)
                .any(|w| w == ["-c", "sandbox_mode=\"read-only\""]),
            "plan resume must enforce read-only sandbox: {:?}",
            plan_turn.args
        );
        assert!(!plan_turn
            .args
            .iter()
            .any(|a| a == "--dangerously-bypass-approvals-and-sandbox"));

        let default_turn = prepare_turn(test_request(tab.clone(), PermissionMode::Default, false));
        assert!(
            default_turn
                .args
                .windows(2)
                .any(|w| w == ["-c", "sandbox_mode=\"workspace-write\""]),
            "default resume must enforce workspace-write sandbox: {:?}",
            default_turn.args
        );

        let accept_edits_turn = prepare_turn(test_request(
            tab.clone(),
            PermissionMode::AcceptEdits,
            false,
        ));
        assert!(
            accept_edits_turn
                .args
                .windows(2)
                .any(|w| w == ["-c", "sandbox_mode=\"workspace-write\""]),
            "accept-edits resume must enforce workspace-write sandbox: {:?}",
            accept_edits_turn.args
        );

        let full_turn = prepare_turn(test_request(tab, PermissionMode::FullAccess, false));
        assert!(full_turn
            .args
            .iter()
            .any(|a| a == "--dangerously-bypass-approvals-and-sandbox"));
        assert!(!full_turn
            .args
            .iter()
            .any(|a| a.starts_with("sandbox_mode=")));
    }

    #[test]
    fn dash_prefixed_prompts_follow_end_of_options_marker() {
        for prompt in ["- fix bug", "--dangerously-bypass-approvals-and-sandbox"] {
            let mut new_req = test_request(test_tab(None, None), PermissionMode::Plan, false);
            new_req.prompt = prompt.to_string();
            let new_turn = prepare_turn(new_req);
            assert_eq!(&new_turn.args[new_turn.args.len() - 2..], ["--", prompt]);

            let mut resume_req = test_request(
                test_tab(None, Some(("codex", "thread-1"))),
                PermissionMode::Plan,
                false,
            );
            resume_req.prompt = prompt.to_string();
            let resume_turn = prepare_turn(resume_req);
            assert_eq!(
                &resume_turn.args[resume_turn.args.len() - 3..],
                ["--", "thread-1", prompt]
            );
        }
    }

    #[test]
    fn invalid_model_and_session_id_are_never_forwarded_to_cli() {
        let tab = test_tab(
            Some("--dangerously-bypass-approvals-and-sandbox"),
            Some(("codex", "--last")),
        );
        let turn = prepare_turn(test_request(tab, PermissionMode::Plan, false));
        assert!(!turn.args.iter().any(|a| a == "resume"));
        assert!(!turn.args.iter().any(|a| a == "-m"));
        assert!(!turn
            .args
            .iter()
            .any(|a| a == "--dangerously-bypass-approvals-and-sandbox" || a == "--last"));
    }

    #[test]
    fn subtracts_cumulative_baseline_and_parallel_tool_intervals() {
        let env = TestTurnEnv::new("codex");
        let mut parser = CodexTurn {
            session_ref: Some(AgentSessionRef {
                kind: "codex".to_string(),
                value: "thread-1".to_string(),
            }),
            is_resume: true,
            prior_session_usage: Some(SessionUsageBaseline {
                session_id: "thread-1".to_string(),
                input_tokens: Some(10_000),
                output_tokens: Some(1_000),
                thinking_tokens: Some(200),
                cached_input_tokens: Some(8_000),
                cost_usd_nanos: None,
                duration_api_ms: None,
                valid: true,
            }),
            raw_usage: None,
            started_at: 1000,
            turn_started_at: Some(2000),
            turn_completed_at: None,
            tool_starts: HashMap::new(),
            active_tool_starts: HashMap::new(),
            // Overlapping parallel tools covering [3000, 11000] = 8000ms union.
            tool_intervals: vec![(3000, 9000), (6000, 11000)],
        };
        parser.handle_line(
            r#"{"type":"turn.completed","usage":{"input_tokens":15000,"cached_input_tokens":12500,"output_tokens":1400,"reasoning_output_tokens":350}}"#,
            &env.sink,
        );
        parser.turn_completed_at = Some(15_000);
        let outcome = Box::new(parser).finish();
        let usage = outcome.usage.expect("usage");
        // Total input delta = 5_000, cached delta = 4_500 -> 500 uncached + 4_500 cached.
        assert_eq!(usage.input_tokens, Some(500));
        assert_eq!(usage.cached_input_tokens, Some(4_500));
        assert_eq!(usage.output_tokens, Some(400));
        assert_eq!(usage.thinking_tokens, Some(150));
        // Window [2000, 15000] = 13000ms minus 8000ms tool union = 5000ms active LLM time.
        assert_eq!(
            outcome.throughput,
            Some(GenerationSample {
                output_tokens: 400,
                duration_ms: 5000,
            })
        );
        let baseline = outcome.session_usage.expect("baseline");
        assert_eq!(baseline.input_tokens, Some(15_000));
        assert_eq!(baseline.cached_input_tokens, Some(12_500));
        assert_eq!(baseline.output_tokens, Some(1400));
        assert!(baseline.valid);
    }

    #[test]
    fn skips_throughput_when_resumed_baseline_was_invalidated_or_missing() {
        let env = TestTurnEnv::new("codex");
        // Resumed turn after an interrupted turn (valid=false).
        let mut parser = CodexTurn {
            session_ref: Some(AgentSessionRef {
                kind: "codex".to_string(),
                value: "thread-1".to_string(),
            }),
            is_resume: true,
            prior_session_usage: Some(SessionUsageBaseline {
                session_id: "thread-1".to_string(),
                input_tokens: Some(1_000),
                output_tokens: Some(500),
                thinking_tokens: None,
                cached_input_tokens: None,
                cost_usd_nanos: None,
                duration_api_ms: None,
                valid: false,
            }),
            raw_usage: None,
            started_at: 1000,
            turn_started_at: Some(2000),
            turn_completed_at: None,
            tool_starts: HashMap::new(),
            active_tool_starts: HashMap::new(),
            tool_intervals: Vec::new(),
        };
        parser.handle_line(
            r#"{"type":"turn.completed","usage":{"input_tokens":9000,"output_tokens":2000}}"#,
            &env.sink,
        );
        parser.turn_completed_at = Some(10_000);
        let outcome = Box::new(parser).finish();
        assert_eq!(outcome.throughput, None);
        // Baseline recovers for subsequent turns.
        let baseline = outcome.session_usage.expect("baseline");
        assert_eq!(baseline.output_tokens, Some(2000));
        assert!(baseline.valid);

        // Interrupted turn without turn.completed invalidates baseline.
        let aborted = CodexTurn {
            session_ref: Some(AgentSessionRef {
                kind: "codex".to_string(),
                value: "thread-1".to_string(),
            }),
            is_resume: true,
            prior_session_usage: Some(baseline),
            raw_usage: None,
            started_at: 10_000,
            turn_started_at: Some(11_000),
            turn_completed_at: None,
            tool_starts: HashMap::new(),
            active_tool_starts: HashMap::new(),
            tool_intervals: Vec::new(),
        };
        let aborted_outcome = Box::new(aborted).finish();
        assert_eq!(aborted_outcome.throughput, None);
        let invalidated = aborted_outcome.session_usage.expect("invalidated baseline");
        assert_eq!(invalidated.output_tokens, Some(2000));
        assert!(!invalidated.valid);
    }

    #[test]
    fn resumed_codex_without_prior_cached_baseline_does_not_dump_cumulative_cached_tokens() {
        let env = TestTurnEnv::new("codex");
        let mut req = test_request(
            test_tab(None, Some(("codex", "thread-legacy"))),
            PermissionMode::Default,
            false,
        );
        req.prior_session_usage = Some(SessionUsageBaseline {
            session_id: "thread-legacy".to_string(),
            input_tokens: Some(10_000),
            output_tokens: Some(500),
            thinking_tokens: None,
            cached_input_tokens: None,
            cost_usd_nanos: None,
            duration_api_ms: None,
            valid: true,
        });
        let mut turn = prepare_turn(req);
        turn.parser.handle_line(
            r#"{"type":"turn.completed","usage":{"input_tokens":15000,"cached_input_tokens":12000,"output_tokens":700}}"#,
            &env.sink,
        );
        let outcome = turn.parser.finish();
        let usage = outcome.usage.expect("usage");
        assert_eq!(usage.input_tokens, Some(5_000));
        assert_eq!(usage.cached_input_tokens, None);
        let baseline = outcome.session_usage.expect("baseline");
        assert_eq!(baseline.cached_input_tokens, Some(12_000));
    }

    #[test]
    fn turn_failed_sets_or_replaces_error_message() {
        let env = TestTurnEnv::new("codex");
        let mut turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::Default,
            false,
        ));
        turn.parser.handle_line(
            r#"{"type":"turn.failed","error":{"message":"Rate limit exceeded"}}"#,
            &env.sink,
        );
        assert_eq!(
            env.sink.snapshot_message().error.as_deref(),
            Some("Rate limit exceeded")
        );

        turn.parser.handle_line(
            r#"{"type":"error","message":"Reconnecting... 1/5"}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"type":"turn.failed","error":{"message":"Auth expired"}}"#,
            &env.sink,
        );
        assert_eq!(
            env.sink.snapshot_message().error.as_deref(),
            Some("Auth expired")
        );

        turn.parser
            .handle_line(r#"{"type":"turn.failed","error":{}}"#, &env.sink);
        assert_eq!(
            env.sink.snapshot_message().error.as_deref(),
            Some("Codex turn failed")
        );
    }

    #[test]
    fn block_separators_avoid_extra_newlines_and_completed_commands_clear_tool_starts() {
        let env = TestTurnEnv::new("codex");
        let mut parser = CodexTurn {
            session_ref: None,
            is_resume: false,
            prior_session_usage: None,
            raw_usage: None,
            started_at: 1000,
            turn_started_at: None,
            turn_completed_at: None,
            tool_starts: HashMap::new(),
            active_tool_starts: HashMap::new(),
            tool_intervals: Vec::new(),
        };
        parser.handle_line(
            r#"{"type":"item.completed","item":{"id":"r1","type":"reasoning","text":"think 1\n"}}"#,
            &env.sink,
        );
        parser.handle_line(
            r#"{"type":"item.completed","item":{"id":"r2","type":"reasoning","text":"think 2"}}"#,
            &env.sink,
        );
        parser.handle_line(
            r#"{"type":"item.completed","item":{"id":"m1","type":"agent_message","text":"first\n\n"}}"#,
            &env.sink,
        );
        parser.handle_line(
            r#"{"type":"item.completed","item":{"id":"m2","type":"agent_message","text":"second"}}"#,
            &env.sink,
        );
        parser.handle_line(
            r#"{"type":"item.started","item":{"id":"c1","type":"command_execution","command":"echo hi"}}"#,
            &env.sink,
        );
        assert!(parser.tool_starts.contains_key("c1"));
        parser.handle_line(
            r#"{"type":"item.completed","item":{"id":"c1","type":"command_execution","command":"echo hi","exit_code":0,"aggregated_output":"hi"}}"#,
            &env.sink,
        );
        assert!(!parser.tool_starts.contains_key("c1"));

        let msg = env.sink.snapshot_message();
        assert_eq!(msg.thinking.as_deref(), Some("think 1\n\nthink 2"));
        assert_eq!(msg.text, "first\n\nsecond");
    }
}
