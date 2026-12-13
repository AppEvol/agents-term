//! Internal facade for `daemon/benches/streaming_perf.rs`.
//! Stripped from the release `agentsterm-daemon` binary by LTO (0 bytes release overhead).

use std::fs;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use crate::harnesses;
use crate::harnesses::turn::{TurnRequest, TurnSink};
use crate::protocol::{
    AgentKind, ChatMessage, MessageRole, MessageSegment, MessageStatus, PermissionMode, TabPatch,
    TabRecord, TabStatus, ToolCallItem, ToolCallStatus,
};
use crate::runner::AgentRunner;
use crate::store::{append_to_file, StateStore, WriteOp};
use crate::sys::config::write_atomic_file;
use crate::sys::util::{now_ms, rand_hex};

struct TempBenchDir(PathBuf);

impl TempBenchDir {
    fn new(tag: &str) -> Self {
        let dir = std::env::temp_dir().join(format!("agentsterm-bench-{tag}-{}", rand_hex(8)));
        fs::create_dir_all(&dir).expect("create bench temp dir");
        Self(dir)
    }
}

impl Drop for TempBenchDir {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn make_populated_message(
    id: &str,
    tab_id: &str,
    text_bytes: usize,
    thinking_bytes: usize,
    tool_count: usize,
    tool_output_bytes: usize,
    status: MessageStatus,
) -> ChatMessage {
    let text = "x".repeat(text_bytes);
    let thinking = (thinking_bytes > 0).then(|| "t".repeat(thinking_bytes));
    let mut tool_calls = Vec::with_capacity(tool_count);
    let mut segments = Vec::with_capacity(tool_count + 1);
    for i in 0..tool_count {
        let tid = format!("{id}_tc_{i}");
        tool_calls.push(ToolCallItem {
            id: tid.clone(),
            name: "Bash".to_string(),
            input_summary: format!("cargo test part {i}"),
            input_json: Some(format!(r#"{{"command":"cargo test --part {i}"}}"#)),
            output: Some("o".repeat(tool_output_bytes)),
            status: ToolCallStatus::Done,
            duration_ms: Some(120),
            has_details: true,
        });
        segments.push(MessageSegment::tool(tid));
    }
    if !text.is_empty() {
        segments.push(MessageSegment::text(text.clone()));
    }
    ChatMessage {
        id: id.to_string(),
        tab_id: tab_id.to_string(),
        role: MessageRole::Assistant,
        text,
        thinking,
        tool_calls,
        segments,
        denied_actions: Vec::new(),
        permission_mode: Some(PermissionMode::FullAccess),
        status,
        error: None,
        usage: None,
        created_at: 1,
        updated_at: 1,
        attachments: Vec::new(),
        skills: Vec::new(),
        artifacts: Vec::new(),
        exit_code: None,
        model: Some("claude-sonnet-4-6".to_string()),
        sign_in_command: None,
        client_mutation_id: None,
        merged_client_mutation_ids: Vec::new(),
        pinned: false,
        pinned_at: None,
        reply_to: None,
    }
}

/// Disk I/O counters observed during a streaming window against a real temporary directory.
#[derive(Debug, Clone)]
pub struct StreamingIoStats {
    pub history_json_bytes: u64,
    pub mid_stream_messages_writes: u64,
    pub mid_stream_messages_bytes: u64,
    pub mid_stream_compactions: u64,
    pub mid_stream_index_writes: u64,
    pub mid_stream_fsyncs: u64,
    pub total_messages_writes: u64,
    pub total_messages_bytes: u64,
    pub total_compactions: u64,
    pub total_fsyncs: u64,
    pub total_write_io_us: u64,
    pub elapsed_ms: u64,
}

/// Benchmarks real `StateStore` writes (`messages.jsonl` appends vs compactions) and fsyncs
/// while streaming deltas and periodic `update_tab(status_detail)` updates into a tab with
/// realistic message history.
pub fn run_streaming_io_window(
    history_msgs: usize,
    msg_payload_bytes: usize,
    num_deltas: usize,
    delta_interval_ms: u64,
) -> StreamingIoStats {
    let dir = TempBenchDir::new("stream-io");
    let messages_writes = Arc::new(AtomicU64::new(0));
    let messages_bytes = Arc::new(AtomicU64::new(0));
    let compactions = Arc::new(AtomicU64::new(0));
    let index_writes = Arc::new(AtomicU64::new(0));
    let total_fsyncs = Arc::new(AtomicU64::new(0));
    let write_io_ns = Arc::new(AtomicU64::new(0));

    let mw = Arc::clone(&messages_writes);
    let mb = Arc::clone(&messages_bytes);
    let cmp = Arc::clone(&compactions);
    let iw = Arc::clone(&index_writes);
    let fsyncs = Arc::clone(&total_fsyncs);
    let io_ns = Arc::clone(&write_io_ns);

    let store = StateStore::open_with_hooks(dir.0.clone(), move |op, path, bytes, mode| {
        let t0 = Instant::now();
        let op_fsyncs = match op {
            WriteOp::Atomic => {
                write_atomic_file(path, bytes, mode)?;
                // write_atomic_file calls f.sync_all() + sync_dir(parent) = 2 fsyncs.
                2
            }
            WriteOp::Append => {
                let existed = path.exists();
                append_to_file(path, bytes, mode)?;
                // append_to_file calls f.sync_all(), plus sync_dir only on initial file creation.
                if existed {
                    1
                } else {
                    2
                }
            }
        };
        io_ns.fetch_add(t0.elapsed().as_nanos() as u64, Ordering::Relaxed);
        fsyncs.fetch_add(op_fsyncs, Ordering::Relaxed);
        if path.ends_with("messages.jsonl") {
            mw.fetch_add(1, Ordering::Relaxed);
            mb.fetch_add(bytes.len() as u64, Ordering::Relaxed);
            if op == WriteOp::Atomic {
                cmp.fetch_add(1, Ordering::Relaxed);
            }
        } else if path.ends_with("tabs.jsonl") {
            iw.fetch_add(1, Ordering::Relaxed);
        }
        Ok(())
    });

    let tab = store
        .create_tab("claude", Some("Bench"), None, None, None, None, None)
        .expect("create tab");
    let tab_id = tab.id;
    let text_part = msg_payload_bytes / 2;
    let tool_part = msg_payload_bytes - text_part;
    for i in 0..history_msgs {
        store.add_message(
            &tab_id,
            make_populated_message(
                &format!("hist_{i}"),
                &tab_id,
                text_part,
                0,
                1,
                tool_part,
                MessageStatus::Complete,
            ),
        );
    }
    let active_msg =
        make_populated_message("active_1", &tab_id, 0, 0, 0, 0, MessageStatus::Streaming);
    store.add_message(&tab_id, active_msg);
    store.save_now().expect("seed save_now");

    let history_json_bytes = fs::metadata(
        dir.0
            .join("agents_tabs")
            .join(&tab_id)
            .join("messages.jsonl"),
    )
    .map(|m| m.len())
    .unwrap_or(0);

    // Reset counters before measuring the streaming window.
    messages_writes.store(0, Ordering::SeqCst);
    messages_bytes.store(0, Ordering::SeqCst);
    compactions.store(0, Ordering::SeqCst);
    index_writes.store(0, Ordering::SeqCst);
    total_fsyncs.store(0, Ordering::SeqCst);
    write_io_ns.store(0, Ordering::SeqCst);

    let start = Instant::now();
    let status_tick_1 = num_deltas / 4;
    let status_tick_2 = (num_deltas * 3) / 4;
    for i in 0..num_deltas {
        store.append_message_delta(
            &tab_id,
            "active_1",
            Some("streaming token chunk "),
            None,
            now_ms(),
        );
        if i == status_tick_1 || i == status_tick_2 {
            let _ = store.update_tab(
                &tab_id,
                TabPatch {
                    status_detail: Some(Some(format!("Running step {i}"))),
                    ..Default::default()
                },
            );
        }
        if delta_interval_ms > 0 {
            std::thread::sleep(Duration::from_millis(delta_interval_ms));
        }
    }
    let elapsed_ms = start.elapsed().as_millis() as u64;

    let mid_stream_messages_writes = messages_writes.load(Ordering::SeqCst);
    let mid_stream_messages_bytes = messages_bytes.load(Ordering::SeqCst);
    let mid_stream_compactions = compactions.load(Ordering::SeqCst);
    let mid_stream_index_writes = index_writes.load(Ordering::SeqCst);
    let mid_stream_fsyncs = total_fsyncs.load(Ordering::SeqCst);

    // Turn-end flush (matches finalize_turn -> save_now_async).
    store.save_now().expect("turn-end save_now");

    StreamingIoStats {
        history_json_bytes,
        mid_stream_messages_writes,
        mid_stream_messages_bytes,
        mid_stream_compactions,
        mid_stream_index_writes,
        mid_stream_fsyncs,
        total_messages_writes: messages_writes.load(Ordering::SeqCst),
        total_messages_bytes: messages_bytes.load(Ordering::SeqCst),
        total_compactions: compactions.load(Ordering::SeqCst),
        total_fsyncs: total_fsyncs.load(Ordering::SeqCst),
        total_write_io_us: write_io_ns.load(Ordering::SeqCst) / 1_000,
        elapsed_ms,
    }
}

/// Prepared `StateStore` with a large history and no-op disk writer for measuring in-memory
/// `StoreFiles::save` snapshot + serialization overhead and concurrent `get_tab()` reader stall.
pub struct SaveSnapshotBench {
    store: StateStore,
    tab_id: String,
    history_bytes: u64,
    last_bytes: Arc<AtomicU64>,
    // Dropped last so `store` stops its writer thread before the temp dir is removed.
    _dir: TempBenchDir,
}

impl SaveSnapshotBench {
    pub fn new(history_msgs: usize, msg_payload_bytes: usize) -> Self {
        let dir = TempBenchDir::new("save-snap");
        let last_bytes = Arc::new(AtomicU64::new(0));
        let lb = Arc::clone(&last_bytes);
        let store = StateStore::open_with_hooks(dir.0.clone(), move |_op, path, bytes, _mode| {
            if path.ends_with("messages.jsonl") {
                lb.store(bytes.len() as u64, Ordering::Relaxed);
            }
            Ok(())
        });
        let tab = store
            .create_tab("claude", Some("SnapBench"), None, None, None, None, None)
            .expect("create tab");
        let tab_id = tab.id;
        let text_part = msg_payload_bytes / 2;
        let tool_part = msg_payload_bytes - text_part;
        for i in 0..history_msgs {
            store.add_message(
                &tab_id,
                make_populated_message(
                    &format!("hist_{i}"),
                    &tab_id,
                    text_part,
                    0,
                    1,
                    tool_part,
                    MessageStatus::Complete,
                ),
            );
        }
        store.add_message(
            &tab_id,
            make_populated_message("active_1", &tab_id, 64, 0, 0, 0, MessageStatus::Streaming),
        );
        store.save_now().expect("seed save_now");
        let history_bytes = last_bytes.load(Ordering::Relaxed);
        Self {
            _dir: dir,
            store,
            tab_id,
            history_bytes,
            last_bytes,
        }
    }

    pub fn history_bytes(&self) -> u64 {
        self.history_bytes
    }

    pub fn messages_json_bytes(&self) -> u64 {
        self.last_bytes.load(Ordering::Relaxed)
    }

    /// Marks the active message dirty and runs `save_now()` once (no-op disk write).
    pub fn run_one_save(&self) {
        self.store
            .append_message_delta(&self.tab_id, "active_1", Some("x"), None, now_ms());
        self.store.save_now().expect("save_now");
    }

    /// Measures worst-case `StoreInner` mutex stall seen by a concurrent `get_tab()` reader
    /// while `iterations` `save_now()` calls execute.
    pub fn measure_reader_stall_us(&self, iterations: usize) -> (u64, u64) {
        let stop = Arc::new(AtomicBool::new(false));
        let max_stall_ns = Arc::new(AtomicU64::new(0));
        let reader_ops = Arc::new(AtomicU64::new(0));

        let stop_r = Arc::clone(&stop);
        let max_r = Arc::clone(&max_stall_ns);
        let ops_r = Arc::clone(&reader_ops);
        let store_r = self.store.clone();
        let tab_r = self.tab_id.clone();

        let reader = std::thread::spawn(move || {
            while !stop_r.load(Ordering::Relaxed) {
                let t0 = Instant::now();
                let _ = store_r.get_tab(&tab_r);
                let dt = t0.elapsed().as_nanos() as u64;
                max_r.fetch_max(dt, Ordering::Relaxed);
                ops_r.fetch_add(1, Ordering::Relaxed);
            }
        });

        for _ in 0..iterations {
            self.run_one_save();
        }
        stop.store(true, Ordering::Relaxed);
        reader.join().expect("reader thread");

        (
            max_stall_ns.load(Ordering::Relaxed) / 1_000,
            reader_ops.load(Ordering::Relaxed),
        )
    }
}

/// Pre-generates `stream_event` JSONL lines (`text_delta` and `thinking_delta`) for `claude` or `agy`.
pub fn build_stream_delta_lines(
    text_deltas: usize,
    thinking_deltas: usize,
    chunk_text: &str,
) -> Vec<String> {
    let mut lines = Vec::with_capacity(text_deltas + thinking_deltas + 4);
    lines.push(
        r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"thinking"}}}"#
            .to_string(),
    );
    let thinking_line = serde_json::json!({
        "type": "stream_event",
        "event": {
            "type": "content_block_delta",
            "delta": { "type": "thinking_delta", "thinking": chunk_text }
        }
    })
    .to_string();
    for _ in 0..thinking_deltas {
        lines.push(thinking_line.clone());
    }
    lines.push(
        r#"{"type":"stream_event","event":{"type":"content_block_start","content_block":{"type":"text"}}}"#
            .to_string(),
    );
    let text_line = serde_json::json!({
        "type": "stream_event",
        "event": {
            "type": "content_block_delta",
            "delta": { "type": "text_delta", "text": chunk_text }
        }
    })
    .to_string();
    for _ in 0..text_deltas {
        lines.push(text_line.clone());
    }
    lines
}

/// Runs `TurnParser::handle_line` across all pre-built JSONL lines using `TurnSink::in_memory`.
pub fn run_turn_stream_parse(agent: &str, lines: &[String]) -> (usize, usize) {
    let harness = harnesses::get(agent).expect("known harness");
    let tab = TabRecord {
        id: "tab_bench".to_string(),
        title: "Bench".to_string(),
        agent: AgentKind::from(agent),
        cwd: "/work".to_string(),
        permission_mode: PermissionMode::FullAccess,
        model: Some("bench-model".to_string()),
        system_prompt: None,
        shell_mode: None,
        status: TabStatus::Working,
        status_detail: None,
        session_ref: None,
        unread: false,
        pinned: false,
        interrupted_by_restart: false,
        last_message_preview: None,
        task_summary: None,
        queued_messages: Vec::new(),
        created_at: 1,
        updated_at: 1,
        closed_at: None,
        session_usage: None,
        message_count: 0,
        last_message_id: None,
        seq: 0,
        attached_note_ids: Vec::new(),
    };
    let mut prepared = harness.prepare_turn(TurnRequest {
        fallback_model: None,
        tab,
        prompt: "bench".to_string(),
        cwd: "/work".to_string(),
        permission_mode: PermissionMode::FullAccess,
        system_prompt: "SYS".to_string(),
        system_prompt_dirty: false,
        attachments_dir: None,
        prior_session_usage: None,
    });
    let msg = Arc::new(Mutex::new(make_populated_message(
        "msg_bench",
        "tab_bench",
        0,
        0,
        0,
        0,
        MessageStatus::Streaming,
    )));
    let sink = TurnSink::in_memory(Arc::clone(&msg));
    for line in lines {
        prepared.parser.handle_line(line, &sink);
    }
    let _ = prepared.parser.finish();
    let guard = msg.lock().unwrap();
    (
        guard.text.len(),
        guard.thinking.as_ref().map_or(0, String::len),
    )
}

/// Prepared `AgentRunner` + `StateStore` with a large in-flight `ChatMessage` for benchmarking
/// `AgentRunner::upsert_tool_call`.
pub struct ToolUpsertBench {
    runner: AgentRunner,
    tab_id: String,
    msg_id: String,
    // Dropped last so `runner`'s `StateStore` stops its writer thread before cleanup.
    _dir: TempBenchDir,
}

impl ToolUpsertBench {
    pub fn new(
        base_text_bytes: usize,
        base_thinking_bytes: usize,
        prior_tools: usize,
        prior_tool_output_bytes: usize,
    ) -> Self {
        let dir = TempBenchDir::new("tool-upsert");
        let store = StateStore::open_with_writer(dir.0.clone(), |_path, _bytes, _mode| Ok(()));
        let tab = store
            .create_tab("claude", Some("ToolBench"), None, None, None, None, None)
            .expect("create tab");
        let tab_id = tab.id;
        let msg = make_populated_message(
            "msg_active",
            &tab_id,
            base_text_bytes,
            base_thinking_bytes,
            prior_tools,
            prior_tool_output_bytes,
            MessageStatus::Streaming,
        );
        let msg_id = msg.id.clone();
        store.add_message(&tab_id, msg);
        store.save_now().expect("seed save_now");
        let runner = AgentRunner::new(store, Arc::new(|_| {}));
        Self {
            _dir: dir,
            runner,
            tab_id,
            msg_id,
        }
    }

    /// Runs `num_tools` tool starts followed by `num_tools` tool completions (2 * `num_tools`
    /// `upsert_tool_call` invocations total).
    pub fn run_upserts(&self, num_tools: usize) -> usize {
        for i in 0..num_tools {
            let tool_id = format!("bench_tc_{i}");
            self.runner.upsert_tool_call(
                &self.tab_id,
                &self.msg_id,
                ToolCallItem {
                    id: tool_id.clone(),
                    name: "Bash".to_string(),
                    input_summary: format!("echo step {i}"),
                    input_json: Some(format!(r#"{{"command":"echo step {i}"}}"#)),
                    output: None,
                    status: ToolCallStatus::Running,
                    duration_ms: None,
                    has_details: false,
                },
            );
            self.runner.upsert_tool_call(
                &self.tab_id,
                &self.msg_id,
                ToolCallItem {
                    id: tool_id,
                    name: "Bash".to_string(),
                    input_summary: format!("echo step {i}"),
                    input_json: Some(format!(r#"{{"command":"echo step {i}"}}"#)),
                    output: Some("r".repeat(1024)),
                    status: ToolCallStatus::Done,
                    duration_ms: Some(45),
                    has_details: false,
                },
            );
        }
        self.runner
            .store()
            .inspect_message(&self.tab_id, &self.msg_id, |m| m.tool_calls.len())
            .unwrap_or(0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn streaming_bench_helpers_smoke() {
        let io = run_streaming_io_window(4, 1024, 5, 5);
        assert!(io.history_json_bytes > 0);
        assert_eq!(io.mid_stream_messages_writes, 0);
        assert_eq!(io.total_messages_writes, 1);
        assert_eq!(io.total_compactions, 0);
        assert!(io.total_messages_bytes < io.history_json_bytes);

        let snap = SaveSnapshotBench::new(4, 1024);
        snap.run_one_save();
        assert!(snap.history_bytes() > 0);
        assert!(snap.messages_json_bytes() > 0);
        assert!(snap.messages_json_bytes() < snap.history_bytes());

        let lines = build_stream_delta_lines(20, 20, "chunk ");
        for agent in ["claude", "agy"] {
            let (text_len, think_len) = run_turn_stream_parse(agent, &lines);
            assert_eq!(text_len, 20 * "chunk ".len());
            assert_eq!(think_len, 20 * "chunk ".len());
        }

        let tool_bench = ToolUpsertBench::new(1024, 512, 2, 512);
        assert_eq!(tool_bench.run_upserts(3), 5);
    }
}
