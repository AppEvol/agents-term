//! Pure, side-effect-free entrypoints shared between `daemon-rs/fuzz/` (`cargo-fuzz`) and
//! `daemon-rs/tests/fuzz_corpus_replay.rs` (deterministic replay under stable `cargo test`).
//!
//! Every target takes raw `&[u8]` so libFuzzer and stable corpus replay execute the exact same
//! code path byte-for-byte with zero disk I/O, network access, or subprocesses.

use ed25519_dalek::VerifyingKey;
use serde_json::Value;
use std::io::Cursor;
use std::sync::{Arc, Mutex, OnceLock};

use crate::artifacts::{
    artifact_filename, extract_html_title, is_safe_artifact_id, is_valid_gist_id, parse_gist_url,
    resolve_artifact_title,
};
use crate::attachments::{is_safe_attachment_id, sniff_image};
use crate::config::is_safe_tab_id;
use crate::harnesses::turn::{union_interval_ms, TurnRequest, TurnSink};
use crate::harnesses::{self, agy, claude, codex, OutputStream};
use crate::http_client::parse_http_response;
use crate::protocol::{
    AgentSessionRef, AgentUsageItem, AppCommandRequest, ChatMessage, CreateArtifactRequest,
    CreateTabRequest, DaemonRollbackRequest, DaemonUpdateRequest, DebugDumpUploadRequest,
    InterruptTabRequest, PtyClientCommand, PublishArtifactGistRequest, QueuedMessage,
    SendMessageRequest, SendStdinRequest, SessionUsageBaseline, StartTraceRequest, TabRecord,
    UpdateArtifactRequest, UpdateTabRequest, WsClientMessage,
};
use crate::pty::{
    clamp_cols, clamp_rows, encode_output_frame, parse_proc_stat, PtyRingBuffer, PTY_MAX_COLS,
    PTY_MAX_ROWS, PTY_MIN_COLS, PTY_MIN_ROWS,
};
use crate::runner::{push_capped_tail, BoundedLineSplitter, ShellOutputTracker};
use crate::server::sanitize_dump_segment;
use crate::shell::drain_utf8_pending;
use crate::skills::{
    is_valid_skill_id, normalize_persisted_skills, prompt_with_skills, skill_summaries,
    validate_skills, MAX_SKILLS_PER_MESSAGE,
};
use crate::update::{
    extract_embedded_build_hash_from_bytes, parse_ed25519_public_key, parse_sha256_file_for_asset,
    validate_build_hash, validate_release_base_url, validate_version_tag, verify_sha256_signature,
    WhenBusy,
};
use crate::usage::parse_http_status_from_stderr;
use crate::util::{
    is_task_finished_response, summarize_command, summarize_task_prompt, truncate,
    TaskSummaryStreamFilter, WorkDoneStreamFilter,
};

fn fuzz_turn_request(agent: &str, mode_byte: u8) -> TurnRequest {
    let is_resume = (mode_byte & 1) != 0;
    let dirty = (mode_byte & 2) != 0;
    let permission_mode = match (mode_byte >> 2) & 3 {
        0 => "full-access",
        1 => "accept-edits",
        2 => "plan",
        _ => "default",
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
        valid: (mode_byte & 16) == 0,
    });
    let tab = TabRecord {
        id: "tab_fuzz".to_string(),
        title: "Fuzz".to_string(),
        agent: agent.to_string(),
        cwd: "/work".to_string(),
        permission_mode: permission_mode.to_string(),
        model: Some("fuzz-model".to_string()),
        system_prompt: None,
        shell_mode: None,
        status: "working".to_string(),
        status_detail: None,
        session_ref,
        unread: false,
        last_message_preview: None,
        task_summary: None,
        queued_messages: Vec::new(),
        created_at: 1,
        updated_at: 1,
        closed_at: None,
        session_usage: prior_session_usage.clone(),
        message_count: 0,
        last_message_id: None,
    };
    TurnRequest {
        tab,
        prompt: "fuzz prompt".to_string(),
        cwd: "/work".to_string(),
        permission_mode: permission_mode.to_string(),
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
        role: "assistant".to_string(),
        text: String::new(),
        thinking: Some(String::new()),
        tool_calls: Vec::new(),
        segments: Vec::new(),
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
        model: None,
        sign_in_command: None,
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
    let _ = WhenBusy::parse(Some(&text));

    const FUZZ_HTTP_BODY_CAP: usize = 64 * 1024;
    let mut cursor = Cursor::new(data);
    if let Ok(resp) = parse_http_response(&mut cursor, FUZZ_HTTP_BODY_CAP) {
        assert!(
            resp.body.len() <= FUZZ_HTTP_BODY_CAP,
            "HTTP body exceeded cap: {}",
            resp.body.len()
        );
    }
}

/// Target 6: Wire protocol deserialization (`protocol.rs`) and skill validation (`skills.rs`).
pub fn fuzz_protocol_wire(data: &[u8]) {
    let _ = serde_json::from_slice::<WsClientMessage>(data);
    let _ = serde_json::from_slice::<PtyClientCommand>(data);
    let _ = serde_json::from_slice::<CreateTabRequest>(data);
    let _ = serde_json::from_slice::<UpdateTabRequest>(data);
    let _ = serde_json::from_slice::<SendStdinRequest>(data);
    let _ = serde_json::from_slice::<DaemonUpdateRequest>(data);
    let _ = serde_json::from_slice::<DaemonRollbackRequest>(data);
    let _ = serde_json::from_slice::<CreateArtifactRequest>(data);
    let _ = serde_json::from_slice::<UpdateArtifactRequest>(data);
    let _ = serde_json::from_slice::<PublishArtifactGistRequest>(data);
    let _ = serde_json::from_slice::<DebugDumpUploadRequest>(data);
    let _ = serde_json::from_slice::<AppCommandRequest>(data);
    let _ = serde_json::from_slice::<StartTraceRequest>(data);
    let _ = serde_json::from_slice::<TabRecord>(data);
    let _ = serde_json::from_slice::<QueuedMessage>(data);

    if let Ok(msg) = serde_json::from_slice::<ChatMessage>(data) {
        let summary = msg.to_wire_summary();
        let _ = serde_json::to_string(&summary);
        let normalized = normalize_persisted_skills(msg.skills);
        assert!(normalized.len() <= MAX_SKILLS_PER_MESSAGE);
        for s in &normalized {
            assert!(is_valid_skill_id(&s.id));
        }
    }

    if let Ok(req) = serde_json::from_slice::<SendMessageRequest>(data) {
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
