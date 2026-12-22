//! Pure, side-effect-free entrypoints shared between `daemon/fuzz/` (`cargo-fuzz`) and
//! `daemon/tests/fuzz_corpus_replay.rs` (deterministic replay under stable `cargo test`).
//!
//! Every target takes raw `&[u8]` so libFuzzer and stable corpus replay execute the exact same
//! code path byte-for-byte with zero disk I/O, network access, or subprocesses.
// Fuzz harnesses intentionally assert invariants via panic/unwrap/expect.
#![allow(
    clippy::expect_used,
    clippy::panic,
    clippy::too_many_lines,
    clippy::unwrap_used
)]

use axum::http::{HeaderMap, HeaderValue, StatusCode};
use ed25519_dalek::VerifyingKey;
use serde_json::Value;
use std::io::Cursor;
use std::sync::{Arc, Mutex, OnceLock};

use crate::content::artifacts::{
    artifact_filename, extract_html_title, is_safe_artifact_id, is_valid_gist_id, parse_gist_url,
    resolve_artifact_title,
};
use crate::content::attachments::{
    attachment_id_from_filename, is_safe_attachment_id, sanitize_attachment_filename, sniff_image,
};
use crate::content::skills::{
    is_valid_skill_id, normalize_persisted_skills, prompt_with_skills, skill_summaries,
    validate_skills, MAX_SKILLS_PER_MESSAGE,
};
use crate::harnesses::turn::{
    parse_optional_model_name, toml_basic_string, union_interval_ms, validate_model_name,
    validate_session_id, TurnRequest, TurnSink, MAX_CLI_IDENTIFIER_LEN,
};
use crate::harnesses::usage::{
    escape_curl_config_value, parse_http_status_from_stderr, validate_https_inputs,
};
use crate::harnesses::{self, agy, claude, codex, OutputStream};
use crate::protocol::{
    AgentKind, AgentSessionRef, AgentUsageItem, AppCommandRequest, ChatMessage,
    CreateArtifactRequest, CreateTabRequest, DaemonRollbackRequest, DaemonUpdateRequest,
    DebugDumpUploadRequest, DesktopStartRequest, InterruptTabRequest, MessageReplyRef, MessageRole,
    MessageStatus, PermissionMode, PtyClientCommand, PublishArtifactGistRequest, QueuedMessage,
    SendMessageRequest, SendStdinRequest, SessionUsageBaseline, StartTraceRequest, TabRecord,
    TabStatus, UpdateArtifactRequest, UpdateMessageRequest, UpdateQueuedMessageRequest,
    UpdateTabRequest, WsClientMessage,
};
use crate::pty::shell::drain_utf8_pending;
use crate::pty::{
    clamp_cols, clamp_rows, encode_output_frame, parse_proc_stat, PtyRingBuffer, PTY_MAX_COLS,
    PTY_MAX_ROWS, PTY_MIN_COLS, PTY_MIN_ROWS,
};
use crate::runner::{push_capped_tail, BoundedLineSplitter, ShellOutputTracker};
use crate::server::{
    accepts_gzip, check_browser_origin_headers, gunzip_bounded, is_authorized_request,
    is_json_content_type, parse_request_encoding, reject_non_json_content_type,
    sanitize_dump_segment, token_digest,
};
use crate::sys::config::{is_safe_tab_id, is_valid_host};
use crate::sys::http_client::{
    format_http_request_head, parse_http_response, validate_request_parts,
};
use crate::sys::install::{
    build_cron_reboot_entry, build_systemd_unit, cron_escape_arg, is_safe_username,
    systemd_escape_env_line, systemd_escape_exec_arg,
};
use crate::sys::util::{
    is_task_finished_response, summarize_command, summarize_task_prompt, truncate,
    TaskSummaryStreamFilter, WorkDoneStreamFilter,
};
use crate::update::{
    extract_embedded_build_hash_from_bytes, parse_ed25519_public_key, parse_sha256_file_for_asset,
    validate_build_hash, validate_release_base_url, validate_version_tag, verify_sha256_signature,
    WhenBusy,
};

fn fuzz_turn_request(agent: &str, mode_byte: u8) -> TurnRequest {
    let is_resume = (mode_byte & 1) != 0;
    let dirty = (mode_byte & 2) != 0;
    let permission_mode = match (mode_byte >> 2) & 3 {
        0 => PermissionMode::FullAccess,
        1 => PermissionMode::AcceptEdits,
        2 => PermissionMode::Plan,
        _ => PermissionMode::Default,
    };
    let session_ref = is_resume.then(|| AgentSessionRef {
        kind: agent.to_string(),
        value: "fuzz-session-1".to_string(),
    });
    let prior_session_usage = is_resume.then(|| SessionUsageBaseline {
        session_id: "fuzz-session-1".to_string(),
        input_tokens: Some(1_000),
        output_tokens: Some(250),
        thinking_tokens: Some(50),
        cached_input_tokens: Some(400),
        cost_usd_nanos: Some(50_000_000),
        duration_api_ms: Some(5_000),
        valid: (mode_byte & 16) == 0,
    });
    let tab = TabRecord {
        id: "tab_fuzz".to_string(),
        title: "Fuzz".to_string(),
        agent: AgentKind::from(agent),
        cwd: "/work".to_string(),
        permission_mode,
        model: Some("fuzz-model".to_string()),
        system_prompt: None,
        shell_mode: None,
        status: TabStatus::Working,
        status_detail: None,
        session_ref,
        unread: false,
        pinned: false,
        interrupted_by_restart: false,
        last_message_preview: None,
        task_summary: None,
        queued_messages: Vec::new(),
        created_at: 1,
        updated_at: 1,
        closed_at: None,
        session_usage: prior_session_usage.clone(),
        message_count: 0,
        last_message_id: None,
        seq: 0,
        attached_note_ids: Vec::new(),
    };
    TurnRequest {
        tab,
        fallback_model: None,
        prompt: "fuzz prompt".to_string(),
        cwd: "/work".to_string(),
        permission_mode,
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: dirty,
        attachments_dir: None,
        prior_session_usage,
    }
}

fn fuzz_assistant_message() -> Arc<Mutex<ChatMessage>> {
    Arc::new(Mutex::new(ChatMessage {
        id: "msg_fuzz".to_string(),
        tab_id: "tab_fuzz".to_string(),
        role: MessageRole::Assistant,
        text: String::new(),
        thinking: Some(String::new()),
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
    }))
}

fn split_utf8_chunks<'a>(s: &'a str, sizes: &[u8]) -> Vec<&'a str> {
    if s.is_empty() {
        return Vec::new();
    }
    let mut chunks = Vec::new();
    let mut pos = 0usize;
    let mut idx = 0usize;
    while pos < s.len() {
        let step = sizes
            .get(idx)
            .map(|&b| (b as usize % 32) + 1)
            .unwrap_or(s.len() - pos);
        idx += 1;
        let mut end = (pos + step).min(s.len());
        while end < s.len() && !s.is_char_boundary(end) {
            end += 1;
        }
        chunks.push(&s[pos..end]);
        pos = end;
    }
    chunks
}

fn assert_valid_usage_items(items: &[AgentUsageItem]) {
    for item in items {
        assert!(
            item.remaining_percent.is_finite() && (0.0..=100.0).contains(&item.remaining_percent),
            "remaining_percent out of bounds: {}",
            item.remaining_percent
        );
        assert!(
            item.used_percent.is_finite() && (0.0..=100.0).contains(&item.used_percent),
            "used_percent out of bounds: {}",
            item.used_percent
        );
    }
}

fn run_harness_turn_fuzz(agent: &str, data: &[u8]) -> String {
    let mode_byte = data.first().copied().unwrap_or(0);
    let payload = if data.len() > 1 { &data[1..] } else { data };
    let text = String::from_utf8_lossy(payload).into_owned();
    let harness = harnesses::get(agent).expect("known harness");
    let mut prepared = harness.prepare_turn(fuzz_turn_request(agent, mode_byte));
    let msg = fuzz_assistant_message();
    let sink = TurnSink::in_memory(Arc::clone(&msg));

    let mut splitter = BoundedLineSplitter::new(64 * 1024);
    let chunk_sizes = [7u8, 19, 3, 29, 11, 31];
    for chunk in split_utf8_chunks(&text, &chunk_sizes) {
        splitter.push_chunk(chunk, |line| {
            let _ = harness.is_signed_out(OutputStream::Stdout, line);
            let _ = harness.is_signed_out(OutputStream::Stderr, line);
            prepared.parser.handle_line(line, &sink);
        });
    }
    splitter.finish(|line| {
        let _ = harness.is_signed_out(OutputStream::Stdout, line);
        let _ = harness.is_signed_out(OutputStream::Stderr, line);
        prepared.parser.handle_line(line, &sink);
    });

    let outcome = prepared.parser.finish();
    if let Some(ref usage) = outcome.usage {
        if let Some(cost) = usage.cost_usd {
            assert!(cost.is_finite() && cost >= 0.0, "invalid cost_usd: {cost}");
        }
        if let Some(session_cost) = usage.session_cost_usd {
            assert!(
                session_cost.is_finite() && session_cost >= 0.0,
                "invalid session_cost_usd: {session_cost}"
            );
        }
        if let Some(dur) = usage.duration_ms {
            assert!(dur >= 0, "negative usage.duration_ms: {dur}");
        }
    }
    let summary = msg.lock().unwrap().to_wire_summary();
    let _ = serde_json::to_string(&summary);
    text
}

/// Target 1: Codex CLI stream-json parser, sign-in detection, usage HTTP/RPC parsers, and wget stderr parser.
pub fn fuzz_harness_codex_turn(data: &[u8]) {
    let text = run_harness_turn_fuzz("codex", data);
    if let Ok(val) = serde_json::from_str::<Value>(&text) {
        let (_plan, items) = codex::usage::parse_codex_usage(&val);
        assert_valid_usage_items(&items);
        let (_rpc_plan, rpc_items) = codex::usage::parse_codex_rpc_usage(&val);
        assert_valid_usage_items(&rpc_items);
    }
    if let Some(code) = parse_http_status_from_stderr(&text) {
        assert!((100..600).contains(&code));
    }
}

/// Target 2: Antigravity CLI stream-json parser, sign-in detection, `agy models` output parser, and usage parser.
pub fn fuzz_harness_agy_turn(data: &[u8]) {
    let text = run_harness_turn_fuzz("agy", data);
    let models = agy::models::parse_agy_models_output(&text);
    let mut seen = std::collections::HashSet::with_capacity(models.len());
    for m in &models {
        assert!(!m.id.is_empty());
        assert!(!m.name.is_empty());
        assert!(seen.insert(m.id.as_str()), "duplicate model id: {}", m.id);
    }
    if let Ok(val) = serde_json::from_str::<Value>(&text) {
        let items = agy::usage::parse_agy_usage(&val);
        assert_valid_usage_items(&items);
    }
}

/// Target 3: Claude CLI stream-json parser, sign-in detection, usage parser, and `union_interval_ms`.
pub fn fuzz_harness_claude_turn(data: &[u8]) {
    let text = run_harness_turn_fuzz("claude", data);
    if let Ok(val) = serde_json::from_str::<Value>(&text) {
        let items = claude::usage::parse_claude_usage(&val);
        assert_valid_usage_items(&items);
    }
    if data.len() >= 16 {
        let win_start = i64::from_le_bytes(data[0..8].try_into().unwrap());
        let win_end = i64::from_le_bytes(data[8..16].try_into().unwrap());
        let mut intervals = Vec::new();
        for pair in data[16..].as_chunks::<16>().0.iter().take(64) {
            let s = i64::from_le_bytes(pair[0..8].try_into().unwrap());
            let e = i64::from_le_bytes(pair[8..16].try_into().unwrap());
            intervals.push((s, e));
        }
        let total = union_interval_ms(&intervals, win_start, win_end);
        if win_end <= win_start {
            assert_eq!(total, 0);
        } else {
            assert!(total <= win_end.abs_diff(win_start));
        }
    }
}

/// Target 4: Stateful multi-chunk UTF-8 stream filters, bounded line/output splitters, and summarizers.
pub fn fuzz_stream_filters(data: &[u8]) {
    if data.is_empty() {
        return;
    }
    let header_len = (data[0] as usize % 8).min(data.len().saturating_sub(1));
    let sizes = &data[1..1 + header_len];
    let max_bytes = (data[0] as usize % 64) + 1;
    let text = String::from_utf8_lossy(&data[1 + header_len..]);
    let chunks = split_utf8_chunks(&text, sizes);

    let mut summary_filter = TaskSummaryStreamFilter::new();
    let mut strip_filter = TaskSummaryStreamFilter::strip_only();
    let mut done_filter = WorkDoneStreamFilter::new();
    let mut line_splitter = BoundedLineSplitter::new(max_bytes);
    let mut shell_tracker = ShellOutputTracker::new(max_bytes);
    let mut tail_buf = String::new();

    for chunk in &chunks {
        let (_v, extracted) = summary_filter.feed(chunk);
        if let Some(ref s) = extracted {
            assert!(!s.is_empty());
        }
        let (_sv, strip_extracted) = strip_filter.feed(chunk);
        assert!(strip_extracted.is_none());
        let _ = done_filter.feed(chunk);
        line_splitter.push_chunk(chunk, |line| {
            assert!(
                line.len() <= max_bytes,
                "line exceeded max_bytes: {} > {max_bytes}",
                line.len()
            );
        });
        let _ = shell_tracker.push_chunk(chunk);
        push_capped_tail(&mut tail_buf, chunk, max_bytes);
        assert!(
            tail_buf.len() <= max_bytes,
            "tail_buf exceeded max_bytes: {} > {max_bytes}",
            tail_buf.len()
        );
    }

    let _ = summary_filter.flush();
    let _ = strip_filter.flush();
    assert!(strip_filter.summary.is_none());
    let _ = done_filter.flush();
    line_splitter.finish(|line| {
        assert!(line.len() <= max_bytes);
    });
    let _ = shell_tracker.close_fence();

    let _ = is_task_finished_response(Some(&text));
    if let Some(summary) = summarize_task_prompt(&text, max_bytes) {
        assert!(!summary.is_empty());
    }
    let _ = summarize_command(&text);
    let _ = truncate(&text, max_bytes);
}

fn fixed_test_verifying_key() -> &'static VerifyingKey {
    static KEY: OnceLock<VerifyingKey> = OnceLock::new();
    KEY.get_or_init(|| {
        // Ed25519 basepoint-derived public key for deterministic verification fuzzing.
        parse_ed25519_public_key(include_str!("release_signing.pub"))
            .expect("embedded release signing key must parse")
    })
}

/// Target 5: Self-update verification parsers (embedded build hash, SHA-256, Ed25519, URLs) and HTTP/1.1 parser.
pub fn fuzz_update_verify_and_http(data: &[u8]) {
    if let Ok(hash) = extract_embedded_build_hash_from_bytes(data) {
        assert_eq!(hash.len(), 40);
        assert!(hash.bytes().all(|b| b.is_ascii_hexdigit()));
    }

    let text = String::from_utf8_lossy(data);
    if let Ok(sha) = parse_sha256_file_for_asset(&text, None) {
        assert_eq!(sha.len(), 64);
        assert!(sha.bytes().all(|b| b.is_ascii_hexdigit()));
    }
    if let Ok(sha) = parse_sha256_file_for_asset(&text, Some("agentsterm-daemon-linux-x86_64")) {
        assert_eq!(sha.len(), 64);
        assert!(sha.bytes().all(|b| b.is_ascii_hexdigit()));
    }
    let _ = parse_ed25519_public_key(&text);
    let _ = verify_sha256_signature(data, &text, fixed_test_verifying_key());

    if let Ok((url, is_loopback)) = validate_release_base_url(&text, false) {
        assert!(!is_loopback);
        assert!(url.starts_with("https://"));
        assert!(!url.starts_with('-'));
        assert!(!url.contains('?') && !url.contains('#'));
        assert!(!url
            .bytes()
            .any(|b| b.is_ascii_whitespace() || b.is_ascii_control()));
    }
    if let Ok((url, is_loopback)) = validate_release_base_url(&text, true) {
        assert!(!url.starts_with('-'));
        assert!(!url.contains('?') && !url.contains('#'));
        assert!(!url
            .bytes()
            .any(|b| b.is_ascii_whitespace() || b.is_ascii_control()));
        if is_loopback {
            assert!(url.starts_with("http://"));
        } else {
            assert!(url.starts_with("https://"));
        }
    }
    let _ = validate_version_tag(&text);
    if let Ok(hash) = validate_build_hash(&text) {
        assert_eq!(hash.len(), 40);
    }
    let _ = text.trim().parse::<WhenBusy>();
    let _ = serde_json::from_slice::<DaemonUpdateRequest>(data);

    const FUZZ_HTTP_BODY_CAP: usize = 64 * 1024;
    let mut cursor = Cursor::new(data);
    if let Ok(resp) = parse_http_response(&mut cursor, FUZZ_HTTP_BODY_CAP) {
        assert!(
            resp.body.len() <= FUZZ_HTTP_BODY_CAP,
            "HTTP body exceeded cap: {}",
            resp.body.len()
        );
    }

    let mut enc_headers = HeaderMap::new();
    if let Ok(val) = HeaderValue::from_str(text.trim()) {
        enc_headers.insert(axum::http::header::ACCEPT_ENCODING, val.clone());
        enc_headers.insert(axum::http::header::CONTENT_ENCODING, val);
    } else {
        for line in text.lines().take(4) {
            if let Ok(val) = HeaderValue::from_str(line.trim()) {
                enc_headers.append(axum::http::header::ACCEPT_ENCODING, val.clone());
                enc_headers.append(axum::http::header::CONTENT_ENCODING, val);
            }
        }
    }
    let _ = accepts_gzip(&enc_headers);
    let _ = parse_request_encoding(&enc_headers);

    if let Ok(decoded) = gunzip_bounded(data, FUZZ_HTTP_BODY_CAP) {
        assert!(
            decoded.len() <= FUZZ_HTTP_BODY_CAP,
            "gunzip_bounded exceeded cap: {}",
            decoded.len()
        );
    }
}

/// Target 6: Wire protocol deserialization (`protocol.rs`) and skill validation (`skills.rs`).
pub fn fuzz_protocol_wire(data: &[u8]) {
    let _ = serde_json::from_slice::<WsClientMessage>(data);
    let _ = serde_json::from_slice::<PtyClientCommand>(data);
    let _ = serde_json::from_slice::<CreateTabRequest>(data);
    let _ = serde_json::from_slice::<UpdateTabRequest>(data);
    let _ = serde_json::from_slice::<UpdateMessageRequest>(data);
    let _ = serde_json::from_slice::<UpdateQueuedMessageRequest>(data);
    let _ = serde_json::from_slice::<MessageReplyRef>(data);
    let _ = serde_json::from_slice::<SendStdinRequest>(data);
    let _ = serde_json::from_slice::<DaemonUpdateRequest>(data);
    let _ = serde_json::from_slice::<DaemonRollbackRequest>(data);
    let _ = serde_json::from_slice::<CreateArtifactRequest>(data);
    let _ = serde_json::from_slice::<UpdateArtifactRequest>(data);
    let _ = serde_json::from_slice::<PublishArtifactGistRequest>(data);
    let _ = serde_json::from_slice::<DebugDumpUploadRequest>(data);
    let _ = serde_json::from_slice::<AppCommandRequest>(data);
    let _ = serde_json::from_slice::<StartTraceRequest>(data);
    let _ = serde_json::from_slice::<DesktopStartRequest>(data);
    let _ = serde_json::from_slice::<TabRecord>(data);
    let _ = serde_json::from_slice::<QueuedMessage>(data);

    if let Ok(msg) = serde_json::from_slice::<ChatMessage>(data) {
        let summary = msg.to_wire_summary();
        let _ = serde_json::to_string(&summary);
        let reply_ref = crate::content::replies::message_reply_ref(&msg);
        let excerpt = crate::content::replies::message_reply_excerpt(&msg);
        let _ = crate::content::replies::prompt_with_reply(&msg.text, Some((&reply_ref, &excerpt)));
        let _ = crate::content::replies::message_pinned_summary(&msg);
        let _ = crate::content::replies::normalize_persisted_reply_ref(msg.reply_to.clone());
        let normalized = normalize_persisted_skills(msg.skills);
        assert!(normalized.len() <= MAX_SKILLS_PER_MESSAGE);
        for s in &normalized {
            assert!(is_valid_skill_id(&s.id));
        }
    }

    if let Ok(req) = serde_json::from_slice::<SendMessageRequest>(data) {
        let _ = crate::content::replies::normalize_reply_to_message_id(
            req.reply_to_message_id.as_deref(),
        );
        if let Some(ref raw_skills) = req.skills {
            if let Ok(validated) = validate_skills(raw_skills) {
                assert!(validated.len() <= MAX_SKILLS_PER_MESSAGE);
                let summaries = skill_summaries(&validated);
                assert_eq!(summaries.len(), validated.len());
                let _ = prompt_with_skills(req.text.as_deref().unwrap_or(""), &validated);
            }
        }
    }

    if let Ok(req) = serde_json::from_slice::<InterruptTabRequest>(data) {
        let _ = crate::content::replies::normalize_reply_to_message_id(
            req.reply_to_message_id.as_deref(),
        );
        if let Some(ref raw_skills) = req.skills {
            let _ = validate_skills(raw_skills);
        }
    }
}

/// Target 7: PTY ring-buffer state machine, binary frame encoding, `/proc/<pid>/stat` parser, and shell UTF-8 pump.
pub fn fuzz_pty_ring_and_proc(data: &[u8]) {
    if !data.is_empty() {
        let cap = (data[0] as usize) * 2; // 0..=510 bytes to heavily stress wrap-around & eviction
        let mut ring = PtyRingBuffer::new(cap);
        let mut model: Vec<u8> = Vec::new();
        let mut cursor = 1usize;
        let mut steps = 0usize;

        while cursor < data.len() && steps < 64 {
            steps += 1;
            let op = data[cursor];
            cursor += 1;
            match op % 3 {
                0 => {
                    let len = data.get(cursor).copied().unwrap_or(0) as usize;
                    cursor = (cursor + 1).min(data.len());
                    let end = (cursor + len).min(data.len());
                    let chunk = &data[cursor..end];
                    cursor = end;
                    let start_seq = ring.append(chunk);
                    assert_eq!(start_seq, model.len() as u64);
                    model.extend_from_slice(chunk);
                    assert_eq!(ring.next_seq(), model.len() as u64);
                    assert!(ring.len() <= cap);
                    assert_eq!(ring.next_seq() - ring.base_seq(), ring.len() as u64);
                }
                1 => {
                    let session_mismatch = (op & 8) != 0;
                    let after_seq = if cursor + 8 <= data.len() {
                        let v = u64::from_le_bytes(data[cursor..cursor + 8].try_into().unwrap());
                        cursor += 8;
                        // Bias half the time into valid range around base_seq..=next_seq.
                        if (op & 16) != 0 && !model.is_empty() {
                            v % (model.len() as u64 + 1)
                        } else {
                            v
                        }
                    } else {
                        0
                    };
                    let chunk_bytes = data.get(cursor).copied().unwrap_or(16) as usize;
                    cursor = (cursor + 1).min(data.len());

                    let (replay_from, truncated, chunks) =
                        ring.replay(session_mismatch, after_seq, chunk_bytes);
                    assert!(replay_from >= ring.base_seq());
                    assert!(replay_from <= ring.next_seq());
                    if session_mismatch {
                        assert!(truncated);
                        assert_eq!(replay_from, ring.base_seq());
                    }
                    let mut reassembled = Vec::new();
                    let mut expected_seq = replay_from;
                    for (seq, bytes) in chunks {
                        assert_eq!(seq, expected_seq);
                        let frame = encode_output_frame(seq, &bytes);
                        assert_eq!(frame.len(), 8 + bytes.len());
                        expected_seq += bytes.len() as u64;
                        reassembled.extend_from_slice(&bytes);
                    }
                    assert_eq!(expected_seq, ring.next_seq());
                    assert_eq!(reassembled.as_slice(), &model[replay_from as usize..]);
                }
                _ => {
                    let cols_raw = if cursor + 2 <= data.len() {
                        let v = u16::from_le_bytes(data[cursor..cursor + 2].try_into().unwrap());
                        cursor += 2;
                        v
                    } else {
                        0
                    };
                    let rows_raw = if cursor + 2 <= data.len() {
                        let v = u16::from_le_bytes(data[cursor..cursor + 2].try_into().unwrap());
                        cursor += 2;
                        v
                    } else {
                        0
                    };
                    let cols = clamp_cols(cols_raw);
                    let rows = clamp_rows(rows_raw);
                    assert!((PTY_MIN_COLS..=PTY_MAX_COLS).contains(&cols));
                    assert!((PTY_MIN_ROWS..=PTY_MAX_ROWS).contains(&rows));
                }
            }
        }
    }

    let text = String::from_utf8_lossy(data);
    let _ = parse_proc_stat(1234, &text);

    // Incremental UTF-8 decoder must match single-shot `from_utf8_lossy` on arbitrary chunk sizes.
    let mut pending = Vec::new();
    let mut decoded = String::new();
    let mut pos = 0usize;
    let mut step_idx = 0usize;
    while pos < data.len() {
        let step = ((data[step_idx % data.len()] as usize) % 7) + 1;
        step_idx += 1;
        let end = (pos + step).min(data.len());
        pending.extend_from_slice(&data[pos..end]);
        drain_utf8_pending(&mut pending, &mut |s| decoded.push_str(&s));
        pos = end;
    }
    if !pending.is_empty() {
        decoded.push_str(&String::from_utf8_lossy(&pending));
    }
    assert_eq!(decoded, text);
}

/// Target 8: HTML artifact title/filename/Gist URL parsing, image magic-byte sniffing, and path-ID guards.
pub fn fuzz_artifacts_and_attachments(data: &[u8]) {
    if let Some((ext, mime)) = sniff_image(data) {
        assert!(!ext.is_empty());
        assert!(mime.starts_with("image/"));
        assert!(data.len() >= 3);
        assert!(!data.starts_with(b"<svg") && !data.starts_with(b"#!/"));
    }

    let text = String::from_utf8_lossy(data);
    if let Some(title) = extract_html_title(&text) {
        assert!(!title.is_empty());
        assert!(title.chars().count() <= 120);
    }
    let resolved = resolve_artifact_title(Some(&text), &text);
    assert!(!resolved.is_empty());
    assert!(resolved.chars().count() <= 120);

    if let Some(clean) = sanitize_attachment_filename(Some(&text)) {
        assert!(!clean.is_empty());
        assert!(clean.len() <= 96);
        assert!(clean.is_ascii());
        assert!(
            !clean.contains('/')
                && !clean.contains('\\')
                && !clean.contains("..")
                && !clean.contains('\0')
                && !clean.starts_with('.')
                && !clean.bytes().any(|b| b.is_ascii_control())
        );
    }
    if let Some(id) = attachment_id_from_filename(&text) {
        assert!(is_safe_attachment_id(id));
    }

    let filename = artifact_filename(&text, "art_0123abcd");
    assert!(filename.ends_with(".html"));
    assert!(filename.is_ascii());
    assert!(
        !filename.contains('/')
            && !filename.contains('\\')
            && !filename.contains("..")
            && !filename.contains('\0')
            && !filename.bytes().any(|b| b.is_ascii_control())
    );

    if let Some((gist_id, gist_url)) = parse_gist_url(&text) {
        assert!(is_valid_gist_id(&gist_id));
        assert!(gist_url.starts_with("https://gist.github.com/"));
    }

    for safe in [
        is_safe_artifact_id(&text),
        is_safe_attachment_id(&text),
        is_safe_tab_id(&text),
        is_valid_gist_id(&text),
    ] {
        if safe {
            assert!(
                !text.is_empty()
                    && text != "."
                    && text != ".."
                    && !text.contains('/')
                    && !text.contains('\\')
                    && !text.contains('\0')
            );
        }
    }

    let dump_seg = sanitize_dump_segment(Some(&text));
    assert!(!dump_seg.is_empty());
    assert!(dump_seg.chars().count() <= 64);
    assert!(
        !dump_seg.contains('/')
            && !dump_seg.contains('\\')
            && !dump_seg.contains('\0')
            && !dump_seg.chars().any(char::is_whitespace)
    );
}

/// Verifies structural CLI flag-injection and sandbox invariants on `prepare_turn` output across
/// Claude, Codex, and Antigravity. Shared between `proptest` PBT and libFuzzer.
pub(crate) fn assert_prepare_turn_security_invariants(
    agent: &str,
    req: &TurnRequest,
    args: &[String],
) {
    let expected_model = req
        .tab
        .model
        .as_deref()
        .filter(|m| validate_model_name(m).is_ok());
    let expected_session = req
        .tab
        .session_ref
        .as_ref()
        .filter(|s| s.kind == agent && validate_session_id(&s.value).is_ok())
        .map(|s| s.value.as_str());
    let is_full_access = req.permission_mode == PermissionMode::FullAccess;

    match agent {
        "claude" => {
            assert!(args.len() >= 2, "claude args too short: {args:?}");
            let marker_idx = args.len() - 2;
            assert_eq!(args[marker_idx], "--", "missing `--` terminator: {args:?}");
            assert_eq!(
                args[marker_idx + 1],
                req.prompt,
                "prompt must occupy final post-`--` positional slot"
            );

            let mut seen_dangerous = false;
            let mut seen_perm_mode: Option<&str> = None;
            let mut seen_resume: Option<&str> = None;
            let mut seen_model: Option<&str> = None;
            let mut seen_sys_prompt: Option<&str> = None;
            let mut i = 0usize;
            while i < marker_idx {
                let tok = args[i].as_str();
                if tok.starts_with("--dangerously-") {
                    seen_dangerous = true;
                }
                match tok {
                    "-p"
                    | "--verbose"
                    | "--include-partial-messages"
                    | "--dangerously-skip-permissions" => {
                        i += 1;
                    }
                    "--output-format" => {
                        assert!(i + 1 < marker_idx);
                        assert_eq!(args[i + 1], "stream-json");
                        i += 2;
                    }
                    "--permission-mode" => {
                        assert!(i + 1 < marker_idx);
                        seen_perm_mode = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    "--resume" => {
                        assert!(i + 1 < marker_idx);
                        seen_resume = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    "--model" => {
                        assert!(i + 1 < marker_idx);
                        seen_model = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    "--append-system-prompt" => {
                        assert!(i + 1 < marker_idx);
                        seen_sys_prompt = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    _ if tok.starts_with("--add-dir=") => {
                        i += 1;
                    }
                    unexpected => {
                        panic!("unexpected token in claude option position: {unexpected:?} in {args:?}");
                    }
                }
            }

            if is_full_access {
                assert!(seen_dangerous);
                assert_eq!(seen_perm_mode, None);
            } else {
                assert!(
                    !seen_dangerous,
                    "non-full-access claude turn emitted dangerous flag: {args:?}"
                );
                let expected_perm = match req.permission_mode {
                    PermissionMode::AcceptEdits => "acceptEdits",
                    PermissionMode::Plan => "plan",
                    PermissionMode::Default | PermissionMode::FullAccess => "default",
                };
                assert_eq!(seen_perm_mode, Some(expected_perm));
            }
            assert_eq!(seen_model, expected_model);
            assert_eq!(seen_resume, expected_session);
            if let Some(m) = seen_model {
                assert!(!m.starts_with('-'));
            }
            if let Some(s) = seen_resume {
                assert!(!s.starts_with('-'));
            }
            assert_eq!(seen_sys_prompt, Some(req.system_prompt.as_str()));
        }
        "codex" => {
            let (opt_start, marker_idx) = if let Some(sid) = expected_session {
                assert!(args.len() >= 5, "codex resume args too short: {args:?}");
                assert_eq!(args[0], "exec");
                assert_eq!(args[1], "resume");
                let marker = args.len() - 3;
                assert_eq!(args[marker], "--", "missing `--` in codex resume: {args:?}");
                assert_eq!(args[marker + 1], sid);
                assert_eq!(args[marker + 2], req.prompt);
                (2usize, marker)
            } else {
                assert!(args.len() >= 3, "codex fresh args too short: {args:?}");
                assert_eq!(args[0], "exec");
                let marker = args.len() - 2;
                assert_eq!(args[marker], "--", "missing `--` in codex fresh: {args:?}");
                assert_eq!(args[marker + 1], req.prompt);
                (1usize, marker)
            };

            let mut seen_dangerous = false;
            let mut seen_sandbox_flag: Option<&str> = None;
            let mut seen_config_overrides: Vec<&str> = Vec::new();
            let mut seen_model: Option<&str> = None;
            let mut i = opt_start;
            while i < marker_idx {
                let tok = args[i].as_str();
                if tok.starts_with("--dangerously-") {
                    seen_dangerous = true;
                }
                match tok {
                    "--json"
                    | "--skip-git-repo-check"
                    | "--dangerously-bypass-approvals-and-sandbox" => {
                        i += 1;
                    }
                    "-C" => {
                        assert!(i + 1 < marker_idx);
                        assert!(expected_session.is_none());
                        i += 2;
                    }
                    "-s" => {
                        assert!(i + 1 < marker_idx);
                        seen_sandbox_flag = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    "-c" => {
                        assert!(i + 1 < marker_idx);
                        seen_config_overrides.push(args[i + 1].as_str());
                        i += 2;
                    }
                    "-m" => {
                        assert!(i + 1 < marker_idx);
                        seen_model = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    unexpected => {
                        panic!(
                            "unexpected token in codex option position: {unexpected:?} in {args:?}"
                        );
                    }
                }
            }

            if is_full_access {
                assert!(seen_dangerous);
                assert_eq!(seen_sandbox_flag, None);
                assert!(
                    !seen_config_overrides
                        .iter()
                        .any(|c| c.starts_with("sandbox_mode=")),
                    "full-access codex turn should not emit sandbox_mode override"
                );
            } else {
                assert!(
                    !seen_dangerous,
                    "non-full-access codex turn emitted dangerous flag: {args:?}"
                );
                let expected_sandbox = if req.permission_mode == PermissionMode::Plan {
                    "read-only"
                } else {
                    "workspace-write"
                };
                if expected_session.is_some() {
                    let expected_override = format!("sandbox_mode=\"{expected_sandbox}\"");
                    assert!(
                        seen_config_overrides
                            .iter()
                            .any(|c| *c == expected_override),
                        "resumed non-full-access codex turn missing sandbox_mode override: {args:?}"
                    );
                    assert_eq!(seen_sandbox_flag, None);
                } else {
                    assert_eq!(seen_sandbox_flag, Some(expected_sandbox));
                }
            }

            assert_eq!(seen_model, expected_model);
            if let Some(m) = seen_model {
                assert!(!m.starts_with('-'));
            }

            let dev_instr: Vec<&str> = seen_config_overrides
                .iter()
                .filter_map(|c| c.strip_prefix("developer_instructions="))
                .collect();
            assert_eq!(dev_instr.len(), 1);
            let encoded = dev_instr[0];
            assert!(encoded.starts_with('"') && encoded.ends_with('"'));
            assert!(
                !encoded.bytes().any(|b| b <= 0x1f || b == 0x7f),
                "unescaped control byte in codex developer_instructions: {encoded:?}"
            );
            let decoded: String =
                serde_json::from_str(encoded).expect("developer_instructions must be valid string");
            assert_eq!(decoded, req.system_prompt);
        }
        "agy" => {
            assert!(!args.is_empty(), "agy args empty");
            let last = args.last().unwrap();
            let expected_effective_prompt = if expected_session.is_none() || req.system_prompt_dirty
            {
                format!(
                    "<system_instructions>\n{}\n</system_instructions>\n\n{}",
                    req.system_prompt, req.prompt
                )
            } else {
                req.prompt.clone()
            };
            assert_eq!(
                last,
                &format!("--print={expected_effective_prompt}"),
                "agy prompt must be bound inside trailing --print=..."
            );

            let opt_end = args.len() - 1;
            let mut seen_dangerous = false;
            let mut seen_mode: Option<&str> = None;
            let mut seen_conv: Option<&str> = None;
            let mut seen_model: Option<&str> = None;
            let mut i = 0usize;
            while i < opt_end {
                let tok = args[i].as_str();
                if tok.starts_with("--dangerously-") {
                    seen_dangerous = true;
                }
                match tok {
                    "--dangerously-skip-permissions" => {
                        i += 1;
                    }
                    "--output-format" => {
                        assert!(i + 1 < opt_end);
                        assert_eq!(args[i + 1], "stream-json");
                        i += 2;
                    }
                    "--mode" => {
                        assert!(i + 1 < opt_end);
                        seen_mode = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    "--conversation" => {
                        assert!(i + 1 < opt_end);
                        seen_conv = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    "--model" => {
                        assert!(i + 1 < opt_end);
                        seen_model = Some(args[i + 1].as_str());
                        i += 2;
                    }
                    _ if tok.starts_with("--add-dir=") => {
                        i += 1;
                    }
                    unexpected => {
                        panic!(
                            "unexpected token in agy option position: {unexpected:?} in {args:?}"
                        );
                    }
                }
            }

            if is_full_access {
                assert!(seen_dangerous);
                assert_eq!(seen_mode, None);
            } else {
                assert!(
                    !seen_dangerous,
                    "non-full-access agy turn emitted dangerous flag: {args:?}"
                );
                let expected_mode = match req.permission_mode {
                    PermissionMode::AcceptEdits => "accept-edits",
                    PermissionMode::Plan => "plan",
                    PermissionMode::Default | PermissionMode::FullAccess => "auto",
                };
                assert_eq!(seen_mode, Some(expected_mode));
            }
            assert_eq!(seen_model, expected_model);
            assert_eq!(seen_conv, expected_session);
            if let Some(m) = seen_model {
                assert!(!m.starts_with('-'));
            }
            if let Some(c) = seen_conv {
                assert!(!c.starts_with('-'));
            }
        }
        other => panic!("unknown harness kind: {other}"),
    }
}

fn split_fields(data: &[u8], count: usize) -> Vec<String> {
    let mut out = Vec::with_capacity(count);
    let mut parts = data.split(|&b| b == 0xff);
    for _ in 0..count {
        let slice = parts.next().unwrap_or(&[]);
        out.push(String::from_utf8_lossy(slice).into_owned());
    }
    out
}

/// Target 9: Security boundary validators, harness CLI flag-injection/sandbox invariants,
/// HTTP Origin/Auth/Content-Type guards, and path/ID/URL traversal guards.
pub fn fuzz_security_boundaries(data: &[u8]) {
    let flags = data.first().copied().unwrap_or(0);
    let body = if data.len() > 1 { &data[1..] } else { data };
    let full_text = String::from_utf8_lossy(body);
    let fields = split_fields(body, 6);
    let prompt = &fields[0];
    let model = &fields[1];
    let session_id = &fields[2];
    let system_prompt = &fields[3];
    let header_val_a = &fields[4];
    let header_val_b = &fields[5];

    // 1. Model / session ID validators and TOML basic string escaping.
    for candidate in [
        full_text.as_ref(),
        model.as_str(),
        session_id.as_str(),
        prompt.as_str(),
    ] {
        if validate_model_name(candidate).is_ok() {
            assert!(!candidate.is_empty() && candidate.len() <= MAX_CLI_IDENTIFIER_LEN);
            assert!(!candidate.starts_with('-'));
            assert!(candidate != "." && candidate != "..");
            assert!(candidate.is_ascii());
            assert!(!candidate
                .bytes()
                .any(|b| b.is_ascii_control() || b.is_ascii_whitespace()));
        }
        if validate_session_id(candidate).is_ok() {
            assert!(validate_model_name(candidate).is_ok());
            assert!(!candidate.contains('[') && !candidate.contains(']'));
        }
        if let Ok(Some(parsed)) = parse_optional_model_name(candidate) {
            assert!(validate_model_name(&parsed).is_ok());
            assert!(!candidate.bytes().any(|b| b.is_ascii_control()));
        }
    }

    let encoded_toml = toml_basic_string(system_prompt);
    assert!(encoded_toml.starts_with('"') && encoded_toml.ends_with('"'));
    assert!(!encoded_toml.bytes().any(|b| b <= 0x1f || b == 0x7f));
    let decoded_toml: String =
        serde_json::from_str(&encoded_toml).expect("toml_basic_string must round-trip");
    assert_eq!(decoded_toml, *system_prompt);

    // 2. Harness prepare_turn invariants across Claude, Codex, and Antigravity.
    // Also confirm unrecognized strings can never parse into `PermissionMode`.
    let parsed_header_mode = header_val_a.parse::<PermissionMode>();
    assert_eq!(
        parsed_header_mode.is_ok(),
        matches!(
            header_val_a.as_str(),
            "full-access" | "accept-edits" | "plan" | "default"
        )
    );
    let permission_mode = match flags & 0x03 {
        0 => PermissionMode::FullAccess,
        1 => PermissionMode::AcceptEdits,
        2 => PermissionMode::Plan,
        _ => PermissionMode::Default,
    };
    let session_kind_idx = (flags >> 3) & 0x03;
    let dirty = (flags & 0x20) != 0;
    let with_attachments = (flags & 0x40) != 0;
    let with_model = (flags & 0x80) != 0;

    for &harness in harnesses::all() {
        let session_ref = match session_kind_idx {
            0 => None,
            1 => Some(AgentSessionRef {
                kind: harness.kind().to_string(),
                value: session_id.clone(),
            }),
            2 => Some(AgentSessionRef {
                kind: "other".to_string(),
                value: session_id.clone(),
            }),
            _ => Some(AgentSessionRef {
                kind: harness.kind().to_string(),
                value: "sess-valid-1".to_string(),
            }),
        };
        let mut req = fuzz_turn_request(harness.kind(), flags);
        req.tab.model = with_model.then(|| model.clone());
        req.tab.session_ref = session_ref;
        req.tab.permission_mode = permission_mode;
        req.permission_mode = permission_mode;
        req.prompt = prompt.clone();
        req.system_prompt = system_prompt.clone();
        req.system_prompt_dirty = dirty;
        req.attachments_dir = with_attachments.then(|| "/tmp/att/tab_1".to_string());

        let prepared = harness.prepare_turn(req.clone());
        assert_prepare_turn_security_invariants(harness.kind(), &req, &prepared.args);

        let sink = TurnSink::in_memory(fuzz_assistant_message());
        let mut cur_ref: Option<AgentSessionRef> = None;
        sink.persist_session_ref(&mut cur_ref, harness.kind(), session_id);
        if validate_session_id(session_id).is_ok() {
            assert_eq!(
                cur_ref.as_ref().map(|r| r.value.as_str()),
                Some(session_id.as_str())
            );
        } else {
            assert!(cur_ref.is_none());
        }
    }

    // 3. HTTP security header guards: Origin, Sec-Fetch-Site, Bearer auth, Content-Type.
    if let Ok(origin_val) = HeaderValue::from_str(header_val_a) {
        let mut h = HeaderMap::new();
        h.insert(axum::http::header::ORIGIN, origin_val);
        let resp = check_browser_origin_headers(&h).expect("any Origin header must be rejected");
        assert_eq!(resp.status(), StatusCode::FORBIDDEN);
    }
    if let Ok(site_val) = HeaderValue::from_str(header_val_b) {
        let mut h = HeaderMap::new();
        h.insert("sec-fetch-site", site_val);
        let trimmed = header_val_b.trim();
        let blocked =
            trimmed.eq_ignore_ascii_case("cross-site") || trimmed.eq_ignore_ascii_case("same-site");
        let resp = check_browser_origin_headers(&h);
        if blocked {
            assert_eq!(
                resp.expect("cross/same-site must 403").status(),
                StatusCode::FORBIDDEN
            );
        } else {
            assert!(resp.is_none());
        }
    }

    let expected_digest = token_digest(header_val_a);
    let mut auth_headers = HeaderMap::new();
    if let Ok(auth_val) = HeaderValue::from_str(header_val_b) {
        auth_headers.insert(axum::http::header::AUTHORIZATION, auth_val);
    }
    assert!(!is_authorized_request(None, &auth_headers));
    let expected_auth = !header_val_a.is_empty()
        && auth_headers
            .get(axum::http::header::AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.strip_prefix("Bearer "))
            == Some(header_val_a.as_str());
    assert_eq!(
        is_authorized_request(expected_digest, &auth_headers),
        expected_auth
    );

    let mut ct_headers = HeaderMap::new();
    if let Ok(ct_val) = HeaderValue::from_str(header_val_a) {
        ct_headers.insert(axum::http::header::CONTENT_TYPE, ct_val);
    }
    let has_body = (flags & 1) != 0;
    let is_json = is_json_content_type(&ct_headers);
    let ct_check = reject_non_json_content_type(&ct_headers, has_body);
    if is_json {
        assert!(ct_check.is_ok());
    } else if has_body || ct_headers.contains_key(axum::http::header::CONTENT_TYPE) {
        assert_eq!(
            ct_check
                .expect_err("non-JSON Content-Type must 415")
                .status(),
            StatusCode::UNSUPPORTED_MEDIA_TYPE
        );
    } else {
        assert!(ct_check.is_ok());
    }

    // 4. Path/ID/URL traversal guards.
    for id in [full_text.as_ref(), prompt.as_str(), header_val_a.as_str()] {
        for safe in [
            is_safe_tab_id(id),
            is_safe_artifact_id(id),
            is_safe_attachment_id(id),
        ] {
            if safe {
                assert!(
                    !id.is_empty()
                        && id != "."
                        && id != ".."
                        && !id.contains('/')
                        && !id.contains('\\')
                        && !id.contains('\0')
                        && !id.bytes().any(|b| b.is_ascii_control())
                );
            }
        }
        if is_safe_tab_id(id) {
            assert!(id.len() <= 128 && !id.starts_with('.') && !id.contains(".."));
        }
        let seg = sanitize_dump_segment(Some(id));
        assert!(!seg.is_empty() && seg.chars().count() <= 64);
        assert!(
            !seg.contains('/')
                && !seg.contains('\\')
                && !seg.contains('\0')
                && !seg.chars().any(char::is_whitespace)
        );
        if let Ok((url, is_loopback)) = validate_release_base_url(id, false) {
            assert!(!is_loopback);
            assert!(url.starts_with("https://"));
            assert!(!url.starts_with('-'));
            assert!(!url.contains('?') && !url.contains('#'));
        }
    }

    // 5. #211/#212 host/username validation, systemd/crontab generators, curl -K escaping,
    //    and HTTP client request formatting.
    let host = header_val_a;
    let exe_str = prompt;
    let custom_home_opt = ((flags & 2) != 0).then_some(system_prompt.as_str());
    let port = (u16::from(flags).saturating_mul(257)).max(1);

    if is_valid_host(host) {
        assert!(!host.is_empty() && host.len() <= 253);
        assert!(!host.bytes().any(|b| b <= 0x20 || b == 0x7f || b == b'%'));
    }
    if is_safe_username(header_val_b) {
        assert!(!header_val_b.is_empty() && header_val_b.len() <= 256);
        assert!(!header_val_b.starts_with('-'));
        assert!(!header_val_b.contains(['/', '\\', '\0']));
        assert!(!header_val_b
            .chars()
            .any(|c| c.is_whitespace() || c.is_control()));
    }

    if let Ok(unit) = build_systemd_unit(std::path::Path::new(exe_str), host, port, custom_home_opt)
    {
        assert_systemd_unit_invariants(&unit, exe_str, host, port, custom_home_opt);
    }
    if let Ok(cron_entry) =
        build_cron_reboot_entry(std::path::Path::new(exe_str), host, port, custom_home_opt)
    {
        assert_cron_entry_invariants(&cron_entry);
    }
    if !exe_str.bytes().any(|b| b < 0x20 || b == 0x7f) {
        let _ = systemd_escape_exec_arg(exe_str);
        let _ = systemd_escape_env_line("AGENTSTERM_HOME", exe_str);
        let _ = cron_escape_arg(exe_str);
    }

    let curl_escaped = escape_curl_config_value(full_text.as_ref());
    assert_curl_escaped_invariants(&curl_escaped);
    let _ = validate_https_inputs(
        model,
        header_val_a,
        &[(session_id.as_str(), header_val_b.clone())],
    );

    let token_opt = ((flags & 4) != 0).then_some(header_val_b.as_str());
    let body_len = ((flags & 8) != 0).then_some(body.len());
    let valid_http = validate_request_parts(model, host, session_id, token_opt);
    let built_http = format_http_request_head(model, host, port, session_id, token_opt, body_len);
    assert_eq!(valid_http.is_ok(), built_http.is_ok());
    if let Ok(head) = built_http {
        assert_http_request_head_invariants(
            &head, model, host, port, session_id, token_opt, body_len,
        );
    }
}

pub(crate) fn assert_systemd_unit_invariants(
    unit: &str,
    exe: &str,
    host: &str,
    port: u16,
    custom_home: Option<&str>,
) {
    assert!(!unit
        .bytes()
        .any(|b| b == b'\r' || b == 0 || (b < 0x20 && b != b'\n') || b == 0x7f));
    let mut sections = Vec::new();
    let mut exec_starts = Vec::new();
    let mut env_lines = Vec::new();
    for line in unit.lines() {
        if line.is_empty() {
            continue;
        }
        if line.starts_with('[') && line.ends_with(']') {
            sections.push(line);
            continue;
        }
        let (key, val) = line
            .split_once('=')
            .unwrap_or_else(|| panic!("non-directive line in systemd unit: {line:?}"));
        assert!(
            matches!(
                key,
                "Description"
                    | "After"
                    | "Wants"
                    | "Type"
                    | "ExecStart"
                    | "Restart"
                    | "RestartSec"
                    | "Environment"
                    | "WantedBy"
            ),
            "unexpected injected systemd directive {key:?} in:\n{unit}"
        );
        if key == "ExecStart" {
            exec_starts.push(val);
        } else if key == "Environment" {
            env_lines.push(val);
        }
    }
    assert_eq!(sections, ["[Unit]", "[Service]", "[Install]"]);
    assert_eq!(exec_starts.len(), 1);
    let exec_val = exec_starts[0];
    assert!(exec_val.ends_with(&format!(" serve --host {host} --port {port}")));
    let mut chars = exec_val.chars();
    while let Some(c) = chars.next() {
        if c == '%' {
            assert_eq!(
                chars.next(),
                Some('%'),
                "unescaped % in ExecStart: {exec_val:?}"
            );
        } else if c == '$' {
            assert_eq!(
                chars.next(),
                Some('$'),
                "unescaped $ in ExecStart: {exec_val:?}"
            );
        }
    }
    let expected_envs = if custom_home.is_some() { 2 } else { 1 };
    assert_eq!(env_lines.len(), expected_envs);
    if let Some(home) = custom_home {
        let custom_env = env_lines[1];
        assert!(custom_env.starts_with("\"AGENTSTERM_HOME=") && custom_env.ends_with('"'));
        let inner = &custom_env["\"AGENTSTERM_HOME=".len()..custom_env.len() - 1];
        let mut chars = inner.chars();
        while let Some(c) = chars.next() {
            if c == '%' {
                assert_eq!(
                    chars.next(),
                    Some('%'),
                    "unescaped % in AGENTSTERM_HOME env: {custom_env:?}"
                );
            }
        }
        assert!(!home.is_empty());
    }
    assert!(!exe.is_empty());
}

pub(crate) fn assert_cron_entry_invariants(entry: &str) {
    assert!(
        !entry.bytes().any(|b| b < 0x20 || b == 0x7f),
        "crontab entry contains control char/newline: {entry:?}"
    );
    assert!(entry.starts_with("@reboot "));
    assert!(entry.ends_with(" # agentsterm-daemon-reboot"));
    let mut prev = '\0';
    for ch in entry.chars() {
        if ch == '%' {
            assert_eq!(prev, '\\', "unescaped % in crontab entry: {entry:?}");
        }
        prev = ch;
    }
}

pub(crate) fn assert_curl_escaped_invariants(escaped: &str) {
    assert!(
        !escaped.chars().any(char::is_control),
        "curl escaped value contains control char: {escaped:?}"
    );
    assert!(!escaped.contains(['\r', '\n', '\0', '\t']));
    let mut escaping = false;
    for ch in escaped.chars() {
        if escaping {
            escaping = false;
        } else if ch == '\\' {
            escaping = true;
        } else {
            assert_ne!(
                ch, '"',
                "unescaped double quote in curl -K value: {escaped:?}"
            );
        }
    }
    assert!(
        !escaping,
        "dangling trailing backslash in curl -K value: {escaped:?}"
    );
}

pub(crate) fn assert_http_request_head_invariants(
    head: &str,
    method: &str,
    host: &str,
    port: u16,
    path: &str,
    token: Option<&str>,
    body_len: Option<usize>,
) {
    assert!(
        head.ends_with("\r\n\r\n"),
        "HTTP head must terminate with CRLFCRLF"
    );
    assert!(!head.contains('\0'), "HTTP head contains NUL");
    let header_block = &head[..head.len() - 4];
    let lines: Vec<&str> = header_block.split("\r\n").collect();
    for line in &lines {
        assert!(
            !line.contains('\r') && !line.contains('\n') && !line.contains('\0'),
            "raw CR/LF/NUL inside HTTP line: {line:?}"
        );
    }
    assert_eq!(lines[0], format!("{method} {path} HTTP/1.1"));
    let expected_host_port = if host.contains(':') && !host.starts_with('[') {
        format!("[{host}]:{port}")
    } else {
        format!("{host}:{port}")
    };
    assert_eq!(lines[1], format!("Host: {expected_host_port}"));
    assert_eq!(lines[2], "Accept: application/json");
    assert_eq!(lines[3], "Connection: close");

    let mut expected_lines = 4usize;
    if let Some(tok) = token.filter(|t| !t.is_empty()) {
        assert_eq!(
            lines[expected_lines],
            format!("Authorization: Bearer {tok}")
        );
        expected_lines += 1;
    }
    if let Some(len) = body_len {
        assert_eq!(lines[expected_lines], "Content-Type: application/json");
        assert_eq!(lines[expected_lines + 1], format!("Content-Length: {len}"));
        expected_lines += 2;
    }
    assert_eq!(
        lines.len(),
        expected_lines,
        "unexpected extra/injected HTTP header lines: {lines:?}"
    );
}
