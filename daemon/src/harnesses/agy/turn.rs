//! Turn execution for the Antigravity harness: CLI arguments and stream-json event parsing.

use serde_json::{Map, Value};
use std::collections::{BTreeMap, HashMap, HashSet};
use std::path::PathBuf;

use crate::harnesses::turn::{
    denied_from, is_user_stopped_tool_output, json_flag_present, prepend_separator,
    tool_output_text, truncate_chars, validate_model_name, validate_session_id, value_as_u64,
    GenerationSample, IdleFilePollResult, IdleFilePollTarget, PreparedTurn, TurnOutcome,
    TurnParser, TurnRequest, TurnSink, MAX_TOOL_OUTPUT,
};
use crate::protocol::{
    AgentSessionRef, DeniedAction, PermissionMode, ToolCallItem, ToolCallStatus, UsageStats,
};
use crate::sys::config::home_dir;
use crate::sys::util::{
    is_finite_number, json_pretty, json_scalar_string, now_ms, rand_hex, summarize_tool_input,
    BlockBreaks,
};

fn default_agy_home() -> PathBuf {
    home_dir().join(".gemini").join("antigravity-cli")
}

/// Builds the CLI arguments for one turn and the parser for its output.
pub(crate) fn prepare_turn(req: TurnRequest) -> PreparedTurn {
    prepare_turn_with_agy_home(req, default_agy_home())
}

pub(crate) fn prepare_turn_with_agy_home(req: TurnRequest, agy_home: PathBuf) -> PreparedTurn {
    let TurnRequest {
        tab,
        prompt,
        permission_mode,
        system_prompt,
        system_prompt_dirty,
        attachments_dir,
        ..
    } = req;

    let mut args = vec!["--output-format".to_string(), "stream-json".to_string()];
    match permission_mode {
        PermissionMode::FullAccess => args.push("--dangerously-skip-permissions".to_string()),
        PermissionMode::AcceptEdits => {
            args.push("--mode".to_string());
            args.push("accept-edits".to_string());
        }
        PermissionMode::Plan => {
            args.push("--mode".to_string());
            args.push("plan".to_string());
        }
        PermissionMode::Default => {
            args.push("--mode".to_string());
            args.push("auto".to_string());
        }
    }
    let session = tab.session_ref.clone();
    let resume_val = session
        .as_ref()
        .filter(|s| s.kind == "agy" && validate_session_id(&s.value).is_ok())
        .map(|s| s.value.clone());
    let is_resume = resume_val.is_some();
    if let Some(ref conv) = resume_val {
        args.push("--conversation".to_string());
        args.push(conv.clone());
    }
    if let Some(model) = tab
        .model
        .as_deref()
        .filter(|s| validate_model_name(s).is_ok())
    {
        args.push("--model".to_string());
        args.push(model.to_string());
    }
    let effective_prompt = if !is_resume || system_prompt_dirty {
        format!("<system_instructions>\n{system_prompt}\n</system_instructions>\n\n{prompt}")
    } else {
        prompt
    };
    if let Some(dir) = attachments_dir {
        args.push(format!("--add-dir={dir}"));
    }
    args.push(format!("--print={effective_prompt}"));

    let parser = AgyTurn {
        session_ref: session,
        agy_home,
        step_usages: BTreeMap::new(),
        synthetic_step_seq: 0,
        saw_text: false,
        text_step: None,
        think_step: None,
        denied: Vec::new(),
        tool_starts: HashMap::new(),
        running_tool_steps: HashMap::new(),
        stream_emitted_text_steps: HashSet::new(),
        transcript_emitted_text_steps: HashSet::new(),
        transcript_conv_id: None,
        transcript_byte_offset: 0,
        breaks: BlockBreaks::default(),
    };
    PreparedTurn {
        args,
        status: "Antigravity is thinking…",
        parser: Box::new(parser),
    }
}

#[derive(Clone, Debug, Default)]
struct AgyStepUsage {
    input_tokens: Option<u64>,
    cached_input_tokens: Option<u64>,
    output_tokens: Option<u64>,
    thinking_tokens: Option<u64>,
    cost_usd: Option<f64>,
    duration_ms: Option<u64>,
}

struct AgyTurn {
    session_ref: Option<AgentSessionRef>,
    agy_home: PathBuf,
    step_usages: BTreeMap<String, AgyStepUsage>,
    synthetic_step_seq: u64,
    saw_text: bool,
    text_step: Option<Value>,
    think_step: Option<Value>,
    denied: Vec<DeniedAction>,
    tool_starts: HashMap<String, i64>,
    running_tool_steps: HashMap<String, u64>,
    stream_emitted_text_steps: HashSet<u64>,
    transcript_emitted_text_steps: HashSet<u64>,
    transcript_conv_id: Option<String>,
    transcript_byte_offset: u64,
    breaks: BlockBreaks,
}

fn step_index_u64(v: Option<&Value>) -> Option<u64> {
    let v = v?;
    v.as_u64()
        .or_else(|| v.as_str().and_then(|s| s.parse::<u64>().ok()))
}

fn is_safe_path_segment(value: &str) -> bool {
    !value.is_empty()
        && value != "."
        && value != ".."
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
}

fn parse_agy_usage(
    raw_usage: Option<&Value>,
    duration_seconds: Option<&Value>,
    duration_ms_override: Option<&Value>,
    cost_override: Option<&Value>,
) -> Option<AgyStepUsage> {
    let u = raw_usage.and_then(Value::as_object)?;
    let duration_ms = duration_seconds
        .and_then(is_finite_number)
        .and_then(|d| (d >= 0.0).then(|| (d * 1000.0).round() as u64))
        .or_else(|| value_as_u64(duration_ms_override))
        .or_else(|| value_as_u64(u.get("duration_ms")));
    let cost_usd = cost_override
        .and_then(is_finite_number)
        .or_else(|| u.get("total_cost_usd").and_then(is_finite_number))
        .or_else(|| u.get("cost_usd").and_then(is_finite_number))
        .filter(|&c| c >= 0.0);
    let cached_input_tokens = match (
        value_as_u64(u.get("cached_input_tokens")),
        value_as_u64(u.get("cache_read_input_tokens")),
        value_as_u64(u.get("cache_creation_input_tokens")),
    ) {
        (Some(direct), _, _) => Some(direct),
        (None, Some(r), Some(c)) => Some(r.saturating_add(c)),
        (None, Some(r), None) => Some(r),
        (None, None, Some(c)) => Some(c),
        (None, None, None) => None,
    };
    Some(AgyStepUsage {
        input_tokens: value_as_u64(u.get("input_tokens")),
        cached_input_tokens,
        output_tokens: value_as_u64(u.get("output_tokens")),
        thinking_tokens: value_as_u64(u.get("thinking_tokens")),
        cost_usd,
        duration_ms,
    })
}

fn sum_opt_u64(iter: impl Iterator<Item = Option<u64>>) -> Option<u64> {
    let mut sum: Option<u64> = None;
    for val in iter.flatten() {
        sum = Some(sum.unwrap_or(0).saturating_add(val));
    }
    sum
}

fn sum_opt_f64(iter: impl Iterator<Item = Option<f64>>) -> Option<f64> {
    let mut sum: Option<f64> = None;
    for val in iter.flatten().filter(|v| v.is_finite()) {
        let next = sum.unwrap_or(0.0) + val;
        if next.is_finite() {
            sum = Some(next);
        }
    }
    sum
}

impl TurnParser for AgyTurn {
    #[allow(clippy::too_many_lines)] // Streaming JSONL event dispatch across all AGY turn event types.
    fn handle_line(&mut self, line: &str, sink: &TurnSink) {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            return;
        }
        let ev: Value = match serde_json::from_str(trimmed) {
            Ok(v) => v,
            Err(_) => {
                let has_prev = sink.has_text();
                let delta = if has_prev {
                    format!("\n{trimmed}")
                } else {
                    trimmed.to_string()
                };
                sink.emit_delta(Some(delta), None, false);
                return;
            }
        };
        let Some(obj) = ev.as_object() else {
            return;
        };

        for key in [
            "conversation_id",
            "conversationId",
            "session_id",
            "sessionId",
        ] {
            if let Some(val) = obj
                .get(key)
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                sink.persist_session_ref(&mut self.session_ref, "agy", val);
                break;
            }
        }

        let agy_event = obj.get("event").and_then(Value::as_str).unwrap_or("");
        if agy_event == "init" {
            if let Some(cid) = obj
                .get("init")
                .and_then(Value::as_object)
                .and_then(|i| i.get("conversation_id"))
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                sink.persist_session_ref(&mut self.session_ref, "agy", cid);
            }
            return;
        }
        if agy_event == "step_update" {
            if let Some(step) = obj.get("step_update").and_then(Value::as_object) {
                if let Some(cid) = step
                    .get("conversation_id")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                {
                    sink.persist_session_ref(&mut self.session_ref, "agy", cid);
                }
                let step_type = step.get("step_type").and_then(Value::as_str).unwrap_or("");
                let step_state = step
                    .get("state")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_ascii_uppercase();

                let step_idx = step.get("step_index").filter(|v| !v.is_null()).cloned();
                let step_idx_u64 = step_index_u64(step_idx.as_ref());

                if step_type == "agent_response" {
                    if let Some(td) = step
                        .get("thinking_delta")
                        .and_then(Value::as_str)
                        .filter(|s| !s.is_empty())
                    {
                        let sep = if let Some(ref idx) = step_idx {
                            let prev = self.think_step.replace(idx.clone());
                            if prev.as_ref().map(|p| p != idx).unwrap_or(false) {
                                sink.thinking_block_separator()
                            } else {
                                ""
                            }
                        } else {
                            ""
                        };
                        sink.emit_delta(None, Some(prepend_separator(sep, td)), false);
                    }
                    let already_emitted_via_transcript = step_idx_u64
                        .is_some_and(|i| self.transcript_emitted_text_steps.contains(&i));
                    let maybe_text = if already_emitted_via_transcript {
                        None
                    } else {
                        step.get("text_delta")
                            .and_then(Value::as_str)
                            .filter(|s| !s.is_empty())
                            .or_else(|| {
                                if !self.saw_text {
                                    step.get("text")
                                        .and_then(Value::as_str)
                                        .filter(|s| !s.is_empty())
                                } else {
                                    None
                                }
                            })
                    };
                    if let Some(td) = maybe_text {
                        self.saw_text = true;
                        if let Some(i) = step_idx_u64 {
                            self.stream_emitted_text_steps.insert(i);
                        }
                        let sep = if let Some(ref idx) = step_idx {
                            let prev = self.text_step.replace(idx.clone());
                            if prev.as_ref().map(|p| p != idx).unwrap_or(false) {
                                sink.text_block_separator()
                            } else {
                                ""
                            }
                        } else {
                            ""
                        };
                        sink.emit_delta(Some(prepend_separator(sep, td)), None, false);
                    }
                    if let Some(u) = parse_agy_usage(
                        step.get("usage"),
                        step.get("duration_seconds"),
                        step.get("duration_ms"),
                        None,
                    ) {
                        let key = step_idx
                            .as_ref()
                            .map(json_scalar_string)
                            .unwrap_or_else(|| {
                                self.synthetic_step_seq += 1;
                                format!("__anon_{}", self.synthetic_step_seq)
                            });
                        self.step_usages.insert(key, u);
                    }
                    return;
                }

                if matches!(step_type, "thinking" | "thought" | "reasoning") {
                    let think_text =
                        ["thinking_delta", "text_delta", "text"]
                            .iter()
                            .find_map(|k| {
                                step.get(*k)
                                    .and_then(Value::as_str)
                                    .filter(|s| !s.is_empty())
                            });
                    if let Some(th) = think_text {
                        let sep = if let Some(ref idx) = step_idx {
                            let prev = self.think_step.replace(idx.clone());
                            if prev.as_ref().map(|p| p != idx).unwrap_or(false) {
                                sink.thinking_block_separator()
                            } else {
                                ""
                            }
                        } else {
                            ""
                        };
                        sink.emit_delta(None, Some(prepend_separator(sep, th)), false);
                    }
                    return;
                }

                if step_type == "tool" {
                    let empty_map = Map::new();
                    let tool_info = step
                        .get("tool_info")
                        .and_then(Value::as_object)
                        .unwrap_or(&empty_map);
                    let tool_id = step
                        .get("tool_call_id")
                        .or_else(|| step.get("tool_use_id"))
                        .or_else(|| tool_info.get("id"))
                        .filter(|v| !v.is_null())
                        .map(json_scalar_string)
                        .unwrap_or_else(|| match &step_idx {
                            Some(idx) => format!("agy_step_{}", json_scalar_string(idx)),
                            None => format!("tool_{}", rand_hex(4)),
                        });
                    let name = step
                        .get("tool_name")
                        .or_else(|| tool_info.get("name"))
                        .filter(|v| !v.is_null())
                        .map(json_scalar_string)
                        .unwrap_or_else(|| "Tool".to_string());
                    let params = tool_info
                        .get("parameters")
                        .or_else(|| tool_info.get("input"))
                        .or_else(|| tool_info.get("args"));
                    let summary = summarize_tool_input(params);
                    let existing = sink.find_tool(&tool_id);

                    if matches!(step_state.as_str(), "ACTIVE" | "RUNNING" | "PENDING") {
                        self.tool_starts
                            .entry(tool_id.clone())
                            .or_insert_with(now_ms);
                        if let Some(idx) = step_idx_u64 {
                            self.running_tool_steps.insert(tool_id.clone(), idx);
                        }
                        sink.running_status(&name, &summary);
                        let input_summary = if !summary.is_empty() {
                            summary
                        } else {
                            existing
                                .as_ref()
                                .map(|e| e.input_summary.clone())
                                .unwrap_or_default()
                        };
                        let input_json = params
                            .filter(|v| !v.is_null())
                            .map(json_pretty)
                            .or_else(|| existing.as_ref().and_then(|e| e.input_json.clone()));
                        let output = existing.and_then(|e| e.output);
                        sink.upsert_tool_call(ToolCallItem {
                            id: tool_id,
                            name,
                            input_summary,
                            input_json,
                            output,
                            status: ToolCallStatus::Running,
                            duration_ms: None,
                            has_details: false,
                        });
                    } else {
                        let raw_out = tool_info
                            .get("output")
                            .or_else(|| tool_info.get("result"))
                            .or_else(|| tool_info.get("error"))
                            .or_else(|| step.get("output"))
                            .or_else(|| step.get("error"));
                        let out_text = raw_out.and_then(|v| {
                            if v.is_null() {
                                None
                            } else if let Some(s) = v.as_str() {
                                Some(truncate_chars(s, MAX_TOOL_OUTPUT))
                            } else {
                                Some(truncate_chars(&json_pretty(v), MAX_TOOL_OUTPUT))
                            }
                        });
                        let is_denied =
                            step_state == "DENIED" || json_flag_present(tool_info.get("denied"));
                        let is_err = !is_denied
                            && (matches!(step_state.as_str(), "ERROR" | "FAILED")
                                || json_flag_present(tool_info.get("is_error"))
                                || json_flag_present(tool_info.get("error")));
                        let end = now_ms();
                        let reported_ms = step
                            .get("duration_seconds")
                            .and_then(is_finite_number)
                            .filter(|&d| d >= 0.0)
                            .map(|d| (d * 1000.0).round() as i64);
                        let tracked_start = self.tool_starts.remove(&tool_id);
                        self.running_tool_steps.remove(&tool_id);
                        let dur = reported_ms.or_else(|| tracked_start.map(|s| end - s));
                        if is_denied {
                            self.denied.push(DeniedAction {
                                action: name.clone(),
                                display_name: name.clone(),
                                detail: if summary.is_empty() {
                                    None
                                } else {
                                    Some(summary.clone())
                                },
                            });
                        }
                        let final_name = existing.as_ref().map(|e| e.name.clone()).unwrap_or(name);
                        let final_summary = existing
                            .as_ref()
                            .map(|e| e.input_summary.as_str())
                            .filter(|s| !s.is_empty())
                            .map(str::to_string)
                            .unwrap_or(summary);
                        let final_input_json = existing
                            .and_then(|e| e.input_json)
                            .or_else(|| params.filter(|v| !v.is_null()).map(json_pretty));
                        let status = if is_denied {
                            ToolCallStatus::Denied
                        } else if is_err {
                            if is_user_stopped_tool_output(out_text.as_deref()) {
                                ToolCallStatus::Stopped
                            } else {
                                ToolCallStatus::Error
                            }
                        } else {
                            ToolCallStatus::Done
                        };
                        sink.upsert_tool_call(ToolCallItem {
                            id: tool_id,
                            name: final_name,
                            input_summary: final_summary,
                            input_json: final_input_json,
                            output: out_text,
                            status,
                            duration_ms: dur,
                            has_details: false,
                        });
                        sink.set_status_detail("Antigravity is thinking…");
                    }
                }
            }
            return;
        }
        if agy_event == "result" {
            if let Some(res) = obj.get("result").and_then(Value::as_object) {
                if let Some(cid) = res
                    .get("conversation_id")
                    .and_then(Value::as_str)
                    .filter(|s| !s.is_empty())
                {
                    sink.persist_session_ref(&mut self.session_ref, "agy", cid);
                }
                let response_text = res.get("response").and_then(Value::as_str).unwrap_or("");
                let cur_empty = sink.is_text_empty();
                if !response_text.trim().is_empty() && cur_empty {
                    self.saw_text = true;
                    sink.emit_delta(Some(response_text.to_string()), None, false);
                }
                let res_status = res
                    .get("status")
                    .and_then(Value::as_str)
                    .unwrap_or("")
                    .to_ascii_uppercase();
                if let Some(err_s) = res
                    .get("error")
                    .and_then(Value::as_str)
                    .map(str::trim)
                    .filter(|s| !s.is_empty())
                {
                    sink.set_error(err_s.to_string());
                } else if matches!(res_status.as_str(), "ERROR" | "FAILED") {
                    sink.set_error_if_unset(|| {
                        if !response_text.trim().is_empty() {
                            response_text.trim().to_string()
                        } else {
                            format!(
                                "Antigravity finished with status {}",
                                res.get("status")
                                    .map(json_scalar_string)
                                    .unwrap_or_default()
                            )
                        }
                    });
                }
                if let Some(denials) = res.get("permission_denials").and_then(Value::as_array) {
                    for d in denials {
                        if let Some(dobj) = d.as_object() {
                            self.denied.push(denied_from(
                                dobj,
                                "permission",
                                "Permission Required",
                                true,
                            ));
                        }
                    }
                }
            }
            return;
        }

        let ev_type = obj.get("type").and_then(Value::as_str).unwrap_or("");
        if let Some(delta) = obj
            .get("delta")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            if ev_type.contains("think") || ev_type.contains("reason") {
                sink.emit_delta(None, Some(delta.to_string()), false);
            } else {
                self.saw_text = true;
                sink.emit_delta(Some(delta.to_string()), None, false);
            }
            return;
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
                                self.saw_text = true;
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
            return;
        }

        if ev_type == "assistant" {
            if let Some(content) = obj
                .get("message")
                .and_then(Value::as_object)
                .and_then(|m| m.get("content"))
                .and_then(Value::as_array)
            {
                for block in content {
                    let Some(b) = block.as_object() else { continue };
                    match b.get("type").and_then(Value::as_str) {
                        Some("thinking") => {
                            if let Some(th) = b
                                .get("thinking")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                            {
                                if let Some(sep) = sink.thinking_separator_if_missing(th) {
                                    sink.emit_delta(None, Some(prepend_separator(sep, th)), false);
                                }
                            }
                        }
                        Some("text") if !self.saw_text => {
                            if let Some(t) = b
                                .get("text")
                                .and_then(Value::as_str)
                                .filter(|s| !s.is_empty())
                            {
                                let sep = sink.text_block_separator();
                                sink.emit_delta(Some(prepend_separator(sep, t)), None, false);
                            }
                        }
                        Some("tool_use") => {
                            sink.tool_use_started(
                                &mut self.tool_starts,
                                b.get("id"),
                                b.get("name"),
                                b.get("input"),
                            );
                        }
                        _ => {}
                    }
                }
            }
            return;
        }

        if matches!(ev_type, "tool_use" | "tool_call" | "tool_start") {
            let input_obj = obj
                .get("input")
                .or_else(|| obj.get("args"))
                .or_else(|| obj.get("arguments"));
            sink.tool_use_started(
                &mut self.tool_starts,
                obj.get("id").or_else(|| obj.get("tool_use_id")),
                obj.get("name").or_else(|| obj.get("tool")),
                input_obj,
            );
            return;
        }

        if matches!(ev_type, "tool_result" | "tool_end" | "user") {
            let blocks: Vec<Value> = if ev_type == "user" {
                obj.get("message")
                    .and_then(Value::as_object)
                    .and_then(|m| m.get("content"))
                    .and_then(Value::as_array)
                    .cloned()
                    .unwrap_or_default()
            } else {
                vec![ev.clone()]
            };
            for raw_block in blocks {
                let Some(b) = raw_block.as_object() else {
                    continue;
                };
                let tool_id = b
                    .get("tool_use_id")
                    .or_else(|| b.get("id"))
                    .filter(|v| !v.is_null())
                    .map(json_scalar_string)
                    .unwrap_or_default();
                if tool_id.is_empty() {
                    continue;
                }
                let existing = sink.find_tool(&tool_id);
                let out_text = tool_output_text(
                    b.get("content")
                        .or_else(|| b.get("output"))
                        .or_else(|| b.get("result")),
                )
                .map(|s| truncate_chars(&s, MAX_TOOL_OUTPUT));
                let is_err =
                    json_flag_present(b.get("is_error")) || json_flag_present(b.get("error"));
                let end = now_ms();
                let dur = self.tool_starts.remove(&tool_id).map(|s| end - s);
                let name = existing
                    .as_ref()
                    .map(|e| e.name.clone())
                    .unwrap_or_else(|| {
                        b.get("name")
                            .map(json_scalar_string)
                            .unwrap_or_else(|| "Tool".to_string())
                    });
                let input_summary = existing
                    .as_ref()
                    .map(|e| e.input_summary.clone())
                    .unwrap_or_default();
                let input_json = existing.and_then(|e| e.input_json);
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
                    id: tool_id,
                    name,
                    input_summary,
                    input_json,
                    output: out_text,
                    status,
                    duration_ms: dur,
                    has_details: false,
                });
            }
            return;
        }

        if ev_type == "result" {
            if let Some(res_val) = obj.get("result").and_then(Value::as_str) {
                let cur_empty = sink.is_text_empty();
                if !res_val.is_empty() && cur_empty {
                    sink.emit_delta(Some(res_val.to_string()), None, false);
                }
                if json_flag_present(obj.get("is_error")) {
                    sink.set_error(res_val.to_string());
                }
            }
            if let Some(denials) = obj.get("permission_denials").and_then(Value::as_array) {
                for d in denials {
                    if let Some(dobj) = d.as_object() {
                        self.denied.push(denied_from(
                            dobj,
                            "permission",
                            "Permission Required",
                            true,
                        ));
                    }
                }
            }
            return;
        }

        if let Some(t) = obj
            .get("text")
            .and_then(Value::as_str)
            .filter(|s| !s.is_empty())
        {
            self.saw_text = true;
            sink.emit_delta(Some(t.to_string()), None, false);
        }
    }

    fn idle_file_poll_target(&self) -> Option<IdleFilePollTarget> {
        // Only poll `transcript_full.jsonl` when at least one background tool step is
        // currently `RUNNING` (which can head-of-line block `agy --output-format stream-json`).
        self.running_tool_steps.values().next()?;
        let conv_id = self
            .session_ref
            .as_ref()
            .filter(|s| s.kind == "agy")
            .map(|s| s.value.as_str())
            .filter(|s| is_safe_path_segment(s))?;
        let byte_offset = if self.transcript_conv_id.as_deref() == Some(conv_id) {
            self.transcript_byte_offset
        } else {
            0
        };
        let path = self
            .agy_home
            .join("brain")
            .join(conv_id)
            .join(".system_generated")
            .join("logs")
            .join("transcript_full.jsonl");
        Some(IdleFilePollTarget {
            path,
            byte_offset,
            contains_filter: Some("PLANNER_RESPONSE"),
        })
    }

    fn handle_idle_file_poll(&mut self, result: IdleFilePollResult, sink: &TurnSink) {
        self.transcript_conv_id = self
            .session_ref
            .as_ref()
            .filter(|s| s.kind == "agy")
            .map(|s| s.value.clone());
        self.transcript_byte_offset = result.next_offset;

        let Some(min_running_step) = self.running_tool_steps.values().copied().min() else {
            return;
        };

        for line in result.lines {
            let Ok(ev) = serde_json::from_str::<Value>(&line) else {
                continue;
            };
            let Some(obj) = ev.as_object() else {
                continue;
            };
            if obj.get("source").and_then(Value::as_str) != Some("MODEL")
                || obj.get("type").and_then(Value::as_str) != Some("PLANNER_RESPONSE")
                || obj.get("status").and_then(Value::as_str) != Some("DONE")
            {
                continue;
            }
            let Some(idx) = step_index_u64(obj.get("step_index")) else {
                continue;
            };
            if idx <= min_running_step
                || self.stream_emitted_text_steps.contains(&idx)
                || self.transcript_emitted_text_steps.contains(&idx)
            {
                continue;
            }
            let Some(content) = obj
                .get("content")
                .and_then(Value::as_str)
                .filter(|s| !s.trim().is_empty())
            else {
                continue;
            };
            self.saw_text = true;
            self.transcript_emitted_text_steps.insert(idx);
            let step_val = Value::from(idx);
            let sep = {
                let prev = self.text_step.replace(step_val.clone());
                if prev.as_ref().map(|p| p != &step_val).unwrap_or(false) {
                    sink.text_block_separator()
                } else {
                    ""
                }
            };
            sink.emit_delta(Some(prepend_separator(sep, content)), None, false);
            sink.set_status_detail("Waiting on background task…");
        }
    }

    fn finish(self: Box<Self>) -> TurnOutcome {
        let (usage, throughput) = if !self.step_usages.is_empty() {
            // `agy` CLI emits exact per-LLM-call usage and duration_seconds on each
            // `agent_response` step, excluding tool calls and prior turns in the conversation.
            let turn_in = sum_opt_u64(self.step_usages.values().map(|s| s.input_tokens));
            let turn_cached = sum_opt_u64(self.step_usages.values().map(|s| s.cached_input_tokens));
            let turn_out = sum_opt_u64(self.step_usages.values().map(|s| s.output_tokens));
            let turn_think = sum_opt_u64(self.step_usages.values().map(|s| s.thinking_tokens));
            let turn_cost = sum_opt_f64(self.step_usages.values().map(|s| s.cost_usd));

            let mut gen_tokens: u64 = 0;
            let mut gen_duration_ms: u64 = 0;
            for step in self.step_usages.values() {
                if let (Some(tok), Some(dur)) = (step.output_tokens, step.duration_ms) {
                    if tok > 0 && dur > 0 {
                        gen_tokens = gen_tokens.saturating_add(tok);
                        gen_duration_ms = gen_duration_ms.saturating_add(dur);
                    }
                }
            }
            let throughput = (gen_tokens > 0 && gen_duration_ms > 0).then_some(GenerationSample {
                output_tokens: gen_tokens,
                duration_ms: gen_duration_ms,
            });
            let usage = Some(UsageStats {
                input_tokens: turn_in,
                cached_input_tokens: turn_cached,
                output_tokens: turn_out,
                thinking_tokens: turn_think,
                cost_usd: turn_cost,
                session_cost_usd: None,
                duration_ms: None,
            });
            (usage, throughput)
        } else {
            (None, None)
        };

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
    use crate::harnesses::turn::{read_idle_file_poll_chunk, test_request, test_tab, TestTurnEnv};
    use crate::sys::util::TempDirGuard;
    use std::fs;
    use std::io::Write;

    #[test]
    fn new_session_sends_system_prompt_in_the_print_argument() {
        let turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::Default,
            false,
        ));
        assert_eq!(
            turn.args,
            [
                "--output-format",
                "stream-json",
                "--mode",
                "auto",
                "--print=<system_instructions>\nSYS\n</system_instructions>\n\nhello",
            ]
        );
    }

    #[test]
    fn resume_passes_the_conversation_and_skips_an_unchanged_system_prompt() {
        let tab = test_tab(Some("gemini-x"), Some(("agy", "conv-1")));
        let turn = prepare_turn(test_request(tab.clone(), PermissionMode::Plan, false));
        assert_eq!(
            turn.args,
            [
                "--output-format",
                "stream-json",
                "--mode",
                "plan",
                "--conversation",
                "conv-1",
                "--model",
                "gemini-x",
                "--print=hello",
            ]
        );
        let dirty = prepare_turn(test_request(tab, PermissionMode::FullAccess, true));
        assert_eq!(dirty.args[2], "--dangerously-skip-permissions");
        assert!(dirty
            .args
            .last()
            .unwrap()
            .starts_with("--print=<system_instructions>"));
    }

    #[test]
    fn dash_prefixed_prompts_are_bound_via_print_equals() {
        for prompt in ["- fix bug", "--dangerously-skip-permissions"] {
            let tab = test_tab(None, Some(("agy", "conv-1")));
            let mut req = test_request(tab, PermissionMode::Plan, false);
            req.prompt = prompt.to_string();
            let turn = prepare_turn(req);
            assert_eq!(turn.args.last().unwrap(), &format!("--print={prompt}"));
            assert!(!turn
                .args
                .iter()
                .any(|a| a == "--dangerously-skip-permissions"));
        }
    }

    #[test]
    fn invalid_model_and_session_id_are_never_forwarded_to_cli() {
        let tab = test_tab(
            Some("--dangerously-skip-permissions"),
            Some(("agy", "--continue")),
        );
        let turn = prepare_turn(test_request(tab, PermissionMode::Plan, false));
        assert!(!turn.args.iter().any(|a| a == "--model"));
        assert!(!turn.args.iter().any(|a| a == "--conversation"));
        assert!(!turn
            .args
            .iter()
            .any(|a| a == "--dangerously-skip-permissions" || a == "--continue"));
    }

    #[test]
    fn sums_per_step_agent_response_usage_and_ignores_cumulative_result() {
        let env = TestTurnEnv::new("agy");
        let tab = test_tab(None, Some(("agy", "conv-1")));
        let mut turn = prepare_turn(test_request(tab, PermissionMode::FullAccess, false));
        // Step 6 (first LLM call in resumed turn 2) updates twice with same step_index; deduplicated.
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-1","step_update":{"step_index":6,"step_type":"agent_response","state":"DONE","duration_seconds":4.0,"usage":{"input_tokens":5000,"output_tokens":300,"thinking_tokens":200}}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-1","step_update":{"step_index":6,"step_type":"agent_response","state":"DONE","duration_seconds":4.5,"usage":{"input_tokens":5000,"output_tokens":350,"thinking_tokens":220}}}"#,
            &env.sink,
        );
        // Long tool call step (300s) — must NOT count toward model generation time.
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-1","step_update":{"step_index":7,"step_type":"tool","state":"DONE","tool_call_id":"t1","tool_name":"run_command","duration_seconds":300.0,"tool_info":{"output":"ok"}}}"#,
            &env.sink,
        );
        // Step 8 (second LLM call in this turn).
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-1","step_update":{"step_index":8,"step_type":"agent_response","state":"DONE","duration_seconds":1.5,"usage":{"input_tokens":2000,"output_tokens":150,"thinking_tokens":80}}}"#,
            &env.sink,
        );
        // Cumulative result from conversation start (includes 15,000 tokens from turn 1 & 1 hour duration).
        turn.parser.handle_line(
            r#"{"event":"result","result":{"conversation_id":"conv-1","status":"SUCCESS","response":"done","duration_seconds":3600.0,"usage":{"input_tokens":50000,"output_tokens":15500,"thinking_tokens":9300}}}"#,
            &env.sink,
        );
        let outcome = turn.parser.finish();
        let usage = outcome.usage.expect("usage");
        assert_eq!(usage.input_tokens, Some(7000));
        assert_eq!(usage.output_tokens, Some(500));
        assert_eq!(usage.thinking_tokens, Some(300));
        // durationMs left null so runner fills per-turn wall time instead of 3600s conversation age.
        assert_eq!(usage.duration_ms, None);
        assert_eq!(
            outcome.throughput,
            Some(GenerationSample {
                output_tokens: 500,
                duration_ms: 6000,
            })
        );
        assert_eq!(outcome.session_usage, None);
    }

    #[test]
    fn sums_cached_input_tokens_across_agy_steps() {
        let env = TestTurnEnv::new("agy");
        let mut turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        turn.parser.handle_line(
            r#"{"event":"step_update","step_update":{"step_index":1,"step_type":"agent_response","state":"DONE","usage":{"input_tokens":100,"cache_read_input_tokens":400,"cache_creation_input_tokens":50,"output_tokens":20}}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"event":"step_update","step_update":{"step_index":2,"step_type":"agent_response","state":"DONE","usage":{"input_tokens":50,"cached_input_tokens":300,"output_tokens":15}}}"#,
            &env.sink,
        );
        let outcome = turn.parser.finish();
        let usage = outcome.usage.expect("usage");
        assert_eq!(usage.input_tokens, Some(150));
        assert_eq!(usage.cached_input_tokens, Some(750));
        assert_eq!(usage.output_tokens, Some(35));
    }

    #[test]
    fn multi_block_stream_events_insert_exact_separators() {
        let env = TestTurnEnv::new("agy");
        let mut turn = prepare_turn(test_request(
            test_tab(None, None),
            PermissionMode::FullAccess,
            false,
        ));
        let lines = [
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"thinking"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"thought 1"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"thinking"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"thinking_delta","thinking":"thought 2"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"first\n"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text"}}}"#,
            r#"{"type":"stream_event","event":{"type":"content_block_delta","delta":{"type":"text_delta","text":"second"}}}"#,
        ];
        for line in lines {
            turn.parser.handle_line(line, &env.sink);
        }
        let msg = env.sink.snapshot_message();
        assert_eq!(msg.thinking.as_deref(), Some("thought 1\n\nthought 2"));
        assert_eq!(msg.text, "first\n\nsecond");
    }

    #[test]
    fn transcript_fallback_surfaces_blocked_reply_and_deduplicates_when_stream_flushes() {
        let agy_home = TempDirGuard::uncreated("agy-transcript-fallback");
        let conv_id = "conv-tailscale-1";
        let logs_dir = agy_home
            .0
            .join("brain")
            .join(conv_id)
            .join(".system_generated")
            .join("logs");
        fs::create_dir_all(&logs_dir).unwrap();
        let transcript_path = logs_dir.join("transcript_full.jsonl");

        let env = TestTurnEnv::new("agy");
        let tab = test_tab(None, Some(("agy", conv_id)));
        let mut turn = prepare_turn_with_agy_home(
            test_request(tab, PermissionMode::FullAccess, false),
            agy_home.0.clone(),
        );

        // No running tool yet -> idle poll must stay disabled.
        assert!(turn.parser.idle_file_poll_target().is_none());

        // Step 69 streams normally; step 73 enters RUNNING (head-of-line blocking later steps).
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-tailscale-1","step_update":{"step_index":69,"step_type":"agent_response","state":"DONE","text_delta":"Installing Tailscale...","usage":{"input_tokens":100,"output_tokens":10}}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-tailscale-1","step_update":{"step_index":73,"step_type":"tool","state":"RUNNING","tool_name":"run_command","tool_info":{"args":{"CommandLine":"sudo tailscale up --ssh"}}}}"#,
            &env.sink,
        );

        // Write prior-turn step 58, already-streamed step 69, running step 73, blocked reply step 74,
        // and a half-written step 79 (no trailing newline yet).
        {
            let mut f = fs::File::create(&transcript_path).unwrap();
            writeln!(
                f,
                r#"{{"step_index":58,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"Old turn reply"}}"#
            )
            .unwrap();
            writeln!(
                f,
                r#"{{"step_index":69,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"Installing Tailscale..."}}"#
            )
            .unwrap();
            writeln!(
                f,
                r#"{{"step_index":73,"source":"MODEL","type":"GENERIC","status":"RUNNING","content":"waiting"}}"#
            )
            .unwrap();
            writeln!(
                f,
                r#"{{"step_index":74,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"Tap https://login.tailscale.com/a/test123"}}"#
            )
            .unwrap();
            write!(
                f,
                r#"{{"step_index":79,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"Still waiting..."#
            )
            .unwrap();
        }

        let target = turn
            .parser
            .idle_file_poll_target()
            .expect("poll target active while tool is running");
        assert_eq!(target.path, transcript_path);
        let chunk1 = read_idle_file_poll_chunk(&target).expect("should read step 74");
        turn.parser.handle_idle_file_poll(chunk1, &env.sink);

        // Only step 74 was surfaced (step 58 and 69 ignored, partial step 79 held for next tick).
        assert_eq!(
            env.sink.snapshot_message().text,
            "Installing Tailscale...\n\nTap https://login.tailscale.com/a/test123"
        );

        // Finish writing step 79 and poll again.
        {
            let mut f = fs::OpenOptions::new()
                .append(true)
                .open(&transcript_path)
                .unwrap();
            writeln!(f, r#""}}"#).unwrap();
        }
        let target2 = turn.parser.idle_file_poll_target().unwrap();
        let chunk2 = read_idle_file_poll_chunk(&target2).expect("should read completed step 79");
        turn.parser.handle_idle_file_poll(chunk2, &env.sink);
        assert_eq!(
            env.sink.snapshot_message().text,
            "Installing Tailscale...\n\nTap https://login.tailscale.com/a/test123\n\nStill waiting..."
        );

        // Now simulate step 73 completing and `agy` flushing withheld stream-json steps 74, 79, and new step 82.
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-tailscale-1","step_update":{"step_index":73,"step_type":"tool","state":"DONE","tool_name":"run_command","tool_info":{"output":"Success."}}}"#,
            &env.sink,
        );
        assert!(turn.parser.idle_file_poll_target().is_none());

        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-tailscale-1","step_update":{"step_index":74,"step_type":"agent_response","state":"DONE","text_delta":"Tap https://login.tailscale.com/a/test123","duration_seconds":1.0,"usage":{"input_tokens":200,"output_tokens":20}}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-tailscale-1","step_update":{"step_index":79,"step_type":"agent_response","state":"DONE","text_delta":"Still waiting...","duration_seconds":0.5,"usage":{"input_tokens":300,"output_tokens":15}}}"#,
            &env.sink,
        );
        turn.parser.handle_line(
            r#"{"event":"step_update","conversation_id":"conv-tailscale-1","step_update":{"step_index":82,"step_type":"agent_response","state":"DONE","text_delta":"All done!","duration_seconds":2.0,"usage":{"input_tokens":400,"output_tokens":30}}}"#,
            &env.sink,
        );

        assert_eq!(
            env.sink.snapshot_message().text,
            "Installing Tailscale...\n\nTap https://login.tailscale.com/a/test123\n\nStill waiting...\n\nAll done!"
        );
        let outcome = turn.parser.finish();
        let usage = outcome.usage.expect("usage");
        assert_eq!(usage.input_tokens, Some(1000));
        assert_eq!(usage.output_tokens, Some(75));
    }

    #[test]
    fn transcript_fallback_rejects_unsafe_conversation_id_and_handles_truncation() {
        let agy_home = TempDirGuard::uncreated("agy-transcript-safety");
        let env = TestTurnEnv::new("agy");

        // Path-traversal conversation IDs must never produce a poll target.
        for bad_id in ["../escape", "a/b", "..", "."] {
            let mut turn = prepare_turn_with_agy_home(
                test_request(test_tab(None, None), PermissionMode::FullAccess, false),
                agy_home.0.clone(),
            );
            turn.parser.handle_line(
                &format!(r#"{{"event":"init","init":{{"conversation_id":"{bad_id}"}}}}"#),
                &env.sink,
            );
            turn.parser.handle_line(
                r#"{"event":"step_update","step_update":{"step_index":5,"step_type":"tool","state":"RUNNING","tool_name":"run_command"}}"#,
                &env.sink,
            );
            assert!(
                turn.parser.idle_file_poll_target().is_none(),
                "expected no poll target for unsafe id {bad_id}"
            );
        }

        // File truncation resets offset to 0 without duplicating already-emitted steps.
        let conv_id = "conv-trunc-1";
        let logs_dir = agy_home
            .0
            .join("brain")
            .join(conv_id)
            .join(".system_generated")
            .join("logs");
        fs::create_dir_all(&logs_dir).unwrap();
        let transcript_path = logs_dir.join("transcript_full.jsonl");
        fs::write(
            &transcript_path,
            format!(
                "{}\n{}\n",
                r#"{"step_index":1,"source":"MODEL","type":"GENERIC","status":"RUNNING","content":"xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"}"#,
                r#"{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"First blocked message"}"#,
            ),
        )
        .unwrap();

        let env2 = TestTurnEnv::new("agy");
        let mut turn = prepare_turn_with_agy_home(
            test_request(
                test_tab(None, Some(("agy", conv_id))),
                PermissionMode::FullAccess,
                false,
            ),
            agy_home.0.clone(),
        );
        turn.parser.handle_line(
            r#"{"event":"step_update","step_update":{"step_index":1,"step_type":"tool","state":"RUNNING","tool_name":"run_command"}}"#,
            &env2.sink,
        );
        let t1 = turn.parser.idle_file_poll_target().unwrap();
        let c1 = read_idle_file_poll_chunk(&t1).unwrap();
        turn.parser.handle_idle_file_poll(c1, &env2.sink);
        assert_eq!(env2.sink.snapshot_message().text, "First blocked message");

        // Rewrite shorter file containing step 2 again + new step 3.
        fs::write(
            &transcript_path,
            format!(
                "{}\n{}\n",
                r#"{"step_index":2,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"First blocked message"}"#,
                r#"{"step_index":3,"source":"MODEL","type":"PLANNER_RESPONSE","status":"DONE","content":"Second after truncate"}"#,
            ),
        )
        .unwrap();
        let t2 = turn.parser.idle_file_poll_target().unwrap();
        let c2 = read_idle_file_poll_chunk(&t2).unwrap();
        assert!(c2.reset);
        turn.parser.handle_idle_file_poll(c2, &env2.sink);
        assert_eq!(
            env2.sink.snapshot_message().text,
            "First blocked message\n\nSecond after truncate"
        );
    }
}
