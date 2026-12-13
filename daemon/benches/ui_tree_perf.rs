// Benchmark harness; panic/unwrap and long scenario runners are expected.
#![allow(
    clippy::expect_used,
    clippy::panic,
    clippy::too_many_lines,
    clippy::unwrap_used
)]

use std::alloc::{GlobalAlloc, Layout, System};
use std::hint::black_box;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::time::Instant;

use agentsterm_daemon::bench_support::ui_tree::{
    bench_collect_tree_nodes, bench_format_ui_brief, bench_format_ui_diff, bench_parse_json,
    build_deeply_nested_tree, build_huge_chat_feed, build_large_ui_diff_response,
    build_wide_drawer_list, BenchUiFormatOptions,
};

struct CountingAlloc;

static COUNTING_ENABLED: AtomicBool = AtomicBool::new(false);
static ALLOC_CALLS: AtomicUsize = AtomicUsize::new(0);
static ALLOC_BYTES: AtomicUsize = AtomicUsize::new(0);

#[global_allocator]
static GLOBAL: CountingAlloc = CountingAlloc;

unsafe impl GlobalAlloc for CountingAlloc {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        if COUNTING_ENABLED.load(Ordering::Relaxed) {
            ALLOC_CALLS.fetch_add(1, Ordering::Relaxed);
            ALLOC_BYTES.fetch_add(layout.size(), Ordering::Relaxed);
        }
        unsafe { System.alloc(layout) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        unsafe { System.dealloc(ptr, layout) }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        if COUNTING_ENABLED.load(Ordering::Relaxed) {
            ALLOC_CALLS.fetch_add(1, Ordering::Relaxed);
            ALLOC_BYTES.fetch_add(new_size, Ordering::Relaxed);
        }
        unsafe { System.realloc(ptr, layout, new_size) }
    }
}

struct AllocSnapshot {
    calls: usize,
    bytes: usize,
}

fn measure_allocs<T>(f: impl FnOnce() -> T) -> (T, AllocSnapshot) {
    ALLOC_CALLS.store(0, Ordering::SeqCst);
    ALLOC_BYTES.store(0, Ordering::SeqCst);
    COUNTING_ENABLED.store(true, Ordering::SeqCst);
    let out = f();
    COUNTING_ENABLED.store(false, Ordering::SeqCst);
    (
        out,
        AllocSnapshot {
            calls: ALLOC_CALLS.load(Ordering::SeqCst),
            bytes: ALLOC_BYTES.load(Ordering::SeqCst),
        },
    )
}

struct TimingStats {
    median_us: u64,
    p95_us: u64,
    alloc_calls: usize,
    alloc_bytes: usize,
}

fn run_timed<T>(iters: usize, mut f: impl FnMut() -> T) -> (T, TimingStats) {
    // Warmup
    let mut last = black_box(f());
    let mut samples = Vec::with_capacity(iters);
    let mut alloc_calls = 0usize;
    let mut alloc_bytes = 0usize;
    for i in 0..iters {
        let t0 = Instant::now();
        let (out, allocs) = measure_allocs(|| black_box(f()));
        samples.push(t0.elapsed().as_micros() as u64);
        last = out;
        if i == iters / 2 {
            alloc_calls = allocs.calls;
            alloc_bytes = allocs.bytes;
        }
    }
    samples.sort_unstable();
    let median_us = samples[samples.len() / 2];
    let p95_idx = ((samples.len() * 95) / 100).min(samples.len().saturating_sub(1));
    let p95_us = samples[p95_idx];
    (
        last,
        TimingStats {
            median_us,
            p95_us,
            alloc_calls,
            alloc_bytes,
        },
    )
}

fn fmt_us(us: u64) -> String {
    if us >= 1_000 {
        format!("{:.2} ms", us as f64 / 1_000.0)
    } else {
        format!("{us} us")
    }
}

fn main() {
    let smoke = std::env::args().any(|a| a == "--smoke");
    let iters = if smoke { 3 } else { 15 };
    println!(
        "=== daemon ui_tree_perf benchmark (mode: {}, iters: {}) ===",
        if smoke { "smoke" } else { "full" },
        iters
    );

    // 1. Huge chat feed (5,000 nodes across 500 messages): JSON parse + `format_ui_brief` tree render.
    let num_msgs = if smoke { 50 } else { 500 };
    let chat_val = build_huge_chat_feed(num_msgs, 10);
    let chat_json = serde_json::to_string(&chat_val).unwrap();
    let (parsed, parse_stats) = run_timed(iters, || bench_parse_json(&chat_json));
    assert!(parsed.get("roots").is_some());
    println!(
        "[1a] huge_chat_feed_json_parse ({} msgs, {} nodes, {} KiB json): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        num_msgs,
        num_msgs * 10,
        chat_json.len() / 1024,
        fmt_us(parse_stats.median_us),
        fmt_us(parse_stats.p95_us),
        parse_stats.alloc_calls,
        parse_stats.alloc_bytes / 1024,
    );

    let (rendered_chat, chat_fmt_stats) = run_timed(iters, || {
        bench_format_ui_brief(&chat_val, BenchUiFormatOptions::default())
    });
    assert!(!rendered_chat.is_empty());
    println!(
        "[1b] huge_chat_feed_format_tree ({} nodes -> {} KiB text): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        num_msgs * 10,
        rendered_chat.len() / 1024,
        fmt_us(chat_fmt_stats.median_us),
        fmt_us(chat_fmt_stats.p95_us),
        chat_fmt_stats.alloc_calls,
        chat_fmt_stats.alloc_bytes / 1024,
    );

    // 2. Deeply nested tree (150 levels deep, 2,000 nodes): tree formatting & `collect_tree_nodes`.
    let (depth, deep_nodes) = if smoke { (40, 200) } else { (150, 2_000) };
    let deep_val = build_deeply_nested_tree(depth, deep_nodes);
    let (rendered_deep, deep_fmt_stats) = run_timed(iters, || {
        bench_format_ui_brief(&deep_val, BenchUiFormatOptions::default())
    });
    assert!(!rendered_deep.is_empty());
    println!(
        "[2a] deep_nested_format_tree (depth={}, nodes={} -> {} KiB text): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        depth,
        deep_nodes,
        rendered_deep.len() / 1024,
        fmt_us(deep_fmt_stats.median_us),
        fmt_us(deep_fmt_stats.p95_us),
        deep_fmt_stats.alloc_calls,
        deep_fmt_stats.alloc_bytes / 1024,
    );

    let (collected_count, deep_collect_stats) =
        run_timed(iters, || bench_collect_tree_nodes(&deep_val));
    assert_eq!(collected_count, deep_nodes);
    println!(
        "[2b] deep_nested_collect_nodes (depth={}, nodes={}): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        depth,
        collected_count,
        fmt_us(deep_collect_stats.median_us),
        fmt_us(deep_collect_stats.p95_us),
        deep_collect_stats.alloc_calls,
        deep_collect_stats.alloc_bytes / 1024,
    );

    // 3. Wide drawer/list (10,000 nodes): `--max-depth 1` and `--flat`.
    let drawer_rows = if smoke { 200 } else { 2_000 };
    let drawer_val = build_wide_drawer_list(drawer_rows, 5);
    let (rendered_depth, depth_stats) = run_timed(iters, || {
        bench_format_ui_brief(
            &drawer_val,
            BenchUiFormatOptions {
                include_bounds: false,
                flat: false,
                max_depth: Some(1),
            },
        )
    });
    assert!(!rendered_depth.is_empty());
    println!(
        "[3a] wide_drawer_max_depth_1 ({} nodes -> {} KiB text): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        drawer_rows * 5,
        rendered_depth.len() / 1024,
        fmt_us(depth_stats.median_us),
        fmt_us(depth_stats.p95_us),
        depth_stats.alloc_calls,
        depth_stats.alloc_bytes / 1024,
    );

    let (rendered_flat, flat_stats) = run_timed(iters, || {
        bench_format_ui_brief(
            &drawer_val,
            BenchUiFormatOptions {
                include_bounds: true,
                flat: true,
                max_depth: None,
            },
        )
    });
    assert!(!rendered_flat.is_empty());
    println!(
        "[3b] wide_drawer_flat_with_bounds ({} nodes -> {} KiB text): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        drawer_rows * 5,
        rendered_flat.len() / 1024,
        fmt_us(flat_stats.median_us),
        fmt_us(flat_stats.p95_us),
        flat_stats.alloc_calls,
        flat_stats.alloc_bytes / 1024,
    );

    // 4. Large `uiDiff` rendering (500 added + 500 removed + 500 mutated).
    let diff_each = if smoke { 50 } else { 500 };
    let diff_resp = build_large_ui_diff_response(diff_each, diff_each, diff_each);
    let (rendered_diff, diff_stats) = run_timed(iters, || bench_format_ui_diff("tap", &diff_resp));
    assert!(!rendered_diff.is_empty());
    println!(
        "[4]  large_ui_diff_format (+{}/-{}/~{} -> {} KiB text): median={}, p95={}, alloc_calls={}, alloc_bytes={} KiB",
        diff_each,
        diff_each,
        diff_each,
        rendered_diff.len() / 1024,
        fmt_us(diff_stats.median_us),
        fmt_us(diff_stats.p95_us),
        diff_stats.alloc_calls,
        diff_stats.alloc_bytes / 1024,
    );
}
