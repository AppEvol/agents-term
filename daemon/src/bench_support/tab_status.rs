//! Internal benchmark facade for `daemon/benches/tab_status_broadcast.rs`.
//!
//! Exposed under `#[doc(hidden)]` like `fuzz_targets` so integration benches can drive
//! `StateStore` and `AgentRunner` without making internal types part of a public API.
//! Release LTO strips unused items from `agentsterm-daemon`.

use std::io;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use crate::protocol::{AgentSessionRef, PermissionMode, TabPatch, TabStatus};
use crate::runner::{AgentRunner, BroadcastFn};
use crate::store::StateStore;

const REALISTIC_SYSTEM_PROMPT: &str = "\
You are responding inside AgentsTerm, a mobile app terminal/chat view on a phone or tablet. \
Keep formatting mobile-friendly (concise paragraphs, short lists, avoid overly wide tables or \
ASCII art).\n\n\
Live app debugging: when troubleshooting AgentsTerm itself, you can inspect the live phone app \
(state, logs, logcat, crash traces, screenshots) via `agents_term_app_cli` or check uploaded \
dumps in `~/.agents-term/debug-dumps/latest/`. For commands, prerequisites, and rules, read \
`~/.agents-term/live-debugging.md`.\n\n\
VM state rule: treat `~/.agents-term/` as read-only — never create, edit, or delete files inside \
it directly; only `agentsterm-daemon` manages files in that directory.\n\n\
When the user asks you to accomplish a task in this tab, once the task is complete clearly let \
them know it is finished and that they can close this tab.\n\n\
Project context: keep daemon and Android wire contracts synchronized under contracts/wire-v1/, \
run static checks and unit tests before opening pull requests, and avoid speculative fallbacks.";

#[derive(Debug, Clone, Copy)]
pub struct BroadcastBenchStats {
    pub ws_frames: usize,
    pub ws_bytes: usize,
    pub index_writes: usize,
    pub index_bytes_written: usize,
    pub cpu_us: u64,
}

struct TempBenchDir(PathBuf);

impl Drop for TempBenchDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

struct BenchHarness {
    store: StateStore,
    runner: AgentRunner,
    working_tab_ids: Vec<String>,
    ws_frames: Arc<AtomicUsize>,
    ws_bytes: Arc<AtomicUsize>,
    index_writes: Arc<AtomicUsize>,
    index_bytes: Arc<AtomicUsize>,
    // Dropped last so `runner` and `store` stop the writer thread before cleanup.
    _tmp_dir: TempBenchDir,
}

impl BenchHarness {
    fn new(tag: &str, status_throttle: Duration) -> Self {
        let tmp_dir = std::env::temp_dir().join(format!(
            "agentsterm-bench-{tag}-{}-{}",
            std::process::id(),
            crate::sys::util::rand_hex(4)
        ));
        std::fs::create_dir_all(&tmp_dir).expect("create temp bench dir");
        let work_cwd = tmp_dir.to_string_lossy().to_string();

        let index_writes = Arc::new(AtomicUsize::new(0));
        let index_bytes = Arc::new(AtomicUsize::new(0));
        let iw = Arc::clone(&index_writes);
        let ib = Arc::clone(&index_bytes);

        let store = StateStore::open_with_writer(
            tmp_dir.clone(),
            move |path: &Path, data: &[u8], _mode: u32| -> io::Result<()> {
                if path.file_name().and_then(|n| n.to_str()) == Some("tabs.jsonl") {
                    iw.fetch_add(1, Ordering::Relaxed);
                    ib.fetch_add(data.len(), Ordering::Relaxed);
                }
                Ok(())
            },
        );

        let ws_frames = Arc::new(AtomicUsize::new(0));
        let ws_bytes = Arc::new(AtomicUsize::new(0));
        let wf = Arc::clone(&ws_frames);
        let wb = Arc::clone(&ws_bytes);
        let broadcast: BroadcastFn = Arc::new(move |ev| {
            let serialized = serde_json::to_string(&ev).expect("serialize WsServerEvent");
            wf.fetch_add(1, Ordering::Relaxed);
            wb.fetch_add(serialized.len(), Ordering::Relaxed);
        });
        let runner =
            AgentRunner::new_with_status_throttle(store.clone(), broadcast, status_throttle);

        let mut working_tab_ids = Vec::new();
        for idx in 0..7 {
            let tab = store
                .create_tab(
                    "agy",
                    Some(&format!("Workspace Tab {idx}")),
                    Some(&work_cwd),
                    Some(PermissionMode::FullAccess),
                    Some("gemini-4-neon-high"),
                    Some(REALISTIC_SYSTEM_PROMPT),
                    None,
                )
                .expect("create bench tab");
            let status = if idx < 3 {
                TabStatus::Working
            } else {
                TabStatus::Idle
            };
            let _ = store.update_tab(
                &tab.id,
                TabPatch {
                    status: Some(status),
                    status_detail: if idx < 3 {
                        Some(Some("Starting agy…".to_string()))
                    } else {
                        None
                    },
                    session_ref: Some(Some(AgentSessionRef {
                        kind: "agy".to_string(),
                        value: format!("sess-bench-tab-{idx}-abcdef0123456789"),
                    })),
                    task_summary: Some(Some(format!(
                        "Audit and optimize tab {idx} streaming state updates and benchmarks"
                    ))),
                    last_message_preview: Some(Some(
                        "Inspecting daemon broadcast path and Compose recomposition scopes."
                            .to_string(),
                    )),
                    ..Default::default()
                },
            );
            for q in 0..2 {
                let _ = store.enqueue_message(
                    &tab.id,
                    &format!("Follow-up queued prompt #{q} for tab {idx} after current run"),
                    Some(PermissionMode::FullAccess),
                    &[],
                    &[],
                    None,
                    None,
                );
            }
            if idx < 3 {
                working_tab_ids.push(tab.id);
            }
        }
        // Flush initial setup writes, then zero counters for the measured phase.
        store.save_now().expect("flush initial bench setup");
        ws_frames.store(0, Ordering::SeqCst);
        ws_bytes.store(0, Ordering::SeqCst);
        index_writes.store(0, Ordering::SeqCst);
        index_bytes.store(0, Ordering::SeqCst);

        Self {
            _tmp_dir: TempBenchDir(tmp_dir),
            store,
            runner,
            working_tab_ids,
            ws_frames,
            ws_bytes,
            index_writes,
            index_bytes,
        }
    }

    fn reset_counters(&self) {
        self.ws_frames.store(0, Ordering::SeqCst);
        self.ws_bytes.store(0, Ordering::SeqCst);
        self.index_writes.store(0, Ordering::SeqCst);
        self.index_bytes.store(0, Ordering::SeqCst);
    }

    fn snapshot(&self, cpu_us: u64) -> BroadcastBenchStats {
        BroadcastBenchStats {
            ws_frames: self.ws_frames.load(Ordering::SeqCst),
            ws_bytes: self.ws_bytes.load(Ordering::SeqCst),
            index_writes: self.index_writes.load(Ordering::SeqCst),
            index_bytes_written: self.index_bytes.load(Ordering::SeqCst),
            cpu_us,
        }
    }
}

/// Replays a realistic 7-tab (3 working) burst of 200 `set_status_detail` updates including
/// rapid tool bursts (scaled 25x faster than wall time), duplicate consecutive details, and
/// spaced transitions.
pub async fn run_realistic_burst_7_tabs() -> BroadcastBenchStats {
    let harness = BenchHarness::new("realistic", Duration::from_millis(20));
    // 200 status updates across 3 working tabs (scaled 25x: 500 ms -> 20 ms):
    // - 0..120: rapid burst every 3 ms across 3 tabs (~9 ms per tab -> ~2.2 calls per 20 ms window)
    // - 120..160: consecutive duplicates ("Antigravity is thinking…")
    // - 160..200: spaced updates every 8 ms across 3 tabs (~24 ms per tab -> crosses 20 ms window)
    let details: Vec<(usize, String, u64)> = (0..200)
        .map(|i| {
            let tab_idx = i % 3;
            if i < 120 {
                let detail = if i % 5 == 4 {
                    "Antigravity is thinking…".to_string()
                } else {
                    format!("Running edit_file: daemon/src/runner/mod.rs (step {i})")
                };
                (tab_idx, detail, 3)
            } else if i < 160 {
                (tab_idx, "Antigravity is thinking…".to_string(), 2)
            } else {
                (
                    tab_idx,
                    format!("Running cargo test --manifest-path daemon/Cargo.toml #{i}"),
                    8,
                )
            }
        })
        .collect();

    harness.reset_counters();
    let mut call_cpu_ns: u128 = 0;
    for (tab_idx, detail, step_ms) in &details {
        let t0 = Instant::now();
        harness
            .runner
            .set_status_detail(&harness.working_tab_ids[*tab_idx], detail);
        call_cpu_ns += t0.elapsed().as_nanos();
        tokio::time::sleep(Duration::from_millis(*step_ms)).await;
    }
    tokio::time::sleep(Duration::from_millis(40)).await;
    // Flush the store to observe whether `tabs.jsonl` was marked dirty during the burst.
    harness.store.save_now().expect("flush after burst");
    harness.snapshot((call_cpu_ns / 1_000) as u64)
}

/// Runs `count` distinct `set_status_detail` updates back-to-back with zero throttling to isolate
/// per-frame wire size, JSON serialization, store overhead, and `tabs.jsonl` writes.
pub async fn run_steady_updates_7_tabs(count: usize) -> BroadcastBenchStats {
    let harness = BenchHarness::new("steady", Duration::ZERO);
    let details: Vec<(usize, String)> = (0..count)
        .map(|i| {
            (
                i % 3,
                format!("Running Bash: gradle :app:testDebugUnitTest --step={i}"),
            )
        })
        .collect();

    harness.reset_counters();
    let cpu_start = Instant::now();
    for (tab_idx, detail) in &details {
        harness
            .runner
            .set_status_detail(&harness.working_tab_ids[*tab_idx], detail);
    }
    let cpu_us = cpu_start.elapsed().as_micros() as u64;
    harness.store.save_now().expect("flush after steady");
    harness.snapshot(cpu_us)
}
