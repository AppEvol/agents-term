// Benchmark harness; panic/unwrap and long scenario runners are expected.
#![allow(
    clippy::expect_used,
    clippy::panic,
    clippy::too_many_lines,
    clippy::unwrap_used
)]

use std::alloc::{GlobalAlloc, Layout, System};
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::time::Instant;

use agentsterm_daemon::bench_support::streaming::{
    build_stream_delta_lines, run_streaming_io_window, run_turn_stream_parse, SaveSnapshotBench,
    ToolUpsertBench,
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

fn median_us(samples: &mut [u64]) -> u64 {
    samples.sort_unstable();
    samples[samples.len() / 2]
}

fn main() {
    let smoke = std::env::args().any(|a| a == "--smoke");
    println!(
        "=== daemon streaming_perf benchmark (mode: {}) ===",
        if smoke { "smoke" } else { "full" }
    );

    // 1a. Real streaming I/O window (~2 MiB tab history, streaming deltas + 2 tab status updates).
    let io_stats = if smoke {
        run_streaming_io_window(10, 4 * 1024, 5, 10)
    } else {
        run_streaming_io_window(100, 20 * 1024, 140, 25)
    };
    println!(
        "[1a] store_streaming_io_window (history={} KiB, window={} ms): \
         mid_stream_msg_writes={} (compactions={}), mid_stream_msg_bytes={} B, mid_stream_index_writes={}, \
         mid_stream_fsyncs={}, total_msg_writes={} (compactions={}), total_msg_bytes={} B, total_fsyncs={}, \
         write_io={} us",
        io_stats.history_json_bytes / 1024,
        io_stats.elapsed_ms,
        io_stats.mid_stream_messages_writes,
        io_stats.mid_stream_compactions,
        io_stats.mid_stream_messages_bytes,
        io_stats.mid_stream_index_writes,
        io_stats.mid_stream_fsyncs,
        io_stats.total_messages_writes,
        io_stats.total_compactions,
        io_stats.total_messages_bytes,
        io_stats.total_fsyncs,
        io_stats.total_write_io_us,
    );

    // 1b. StoreFiles::save snapshot + serialization cost & StoreInner mutex reader stall (~2 MiB tab).
    let (snap_msgs, snap_iters, stall_iters) = if smoke { (20, 2, 3) } else { (100, 7, 15) };
    let snap_bench = SaveSnapshotBench::new(snap_msgs, 20 * 1024);
    // Warmup
    snap_bench.run_one_save();
    let mut save_times_us = Vec::with_capacity(snap_iters);
    let mut save_alloc_calls = 0usize;
    let mut save_alloc_bytes = 0usize;
    let mut last_append_bytes = 0u64;
    for i in 0..snap_iters {
        let t0 = Instant::now();
        let (_, allocs) = measure_allocs(|| snap_bench.run_one_save());
        save_times_us.push(t0.elapsed().as_micros() as u64);
        if i == snap_iters / 2 {
            save_alloc_calls = allocs.calls;
            save_alloc_bytes = allocs.bytes;
            last_append_bytes = snap_bench.messages_json_bytes();
        }
    }
    let (max_reader_stall_us, reader_ops) = snap_bench.measure_reader_stall_us(stall_iters);
    println!(
        "[1b] store_save_snapshot (~{} KiB history, append={} B): median_save={} us, alloc_calls={}, \
         alloc_bytes={} B, max_concurrent_get_tab_stall={} us (reader_ops={})",
        snap_bench.history_bytes() / 1024,
        last_append_bytes,
        median_us(&mut save_times_us),
        save_alloc_calls,
        save_alloc_bytes,
        max_reader_stall_us,
        reader_ops,
    );

    // 2. Claude & Agy stream_event token delta parsing (O(L^2) vs O(L)).
    let (n_deltas, parse_iters) = if smoke { (50, 2) } else { (1500, 5) };
    let lines = build_stream_delta_lines(n_deltas, n_deltas, "hello streaming world ");
    for agent in ["claude", "agy"] {
        // Warmup
        let _ = run_turn_stream_parse(agent, &lines);
        let mut times_us = Vec::with_capacity(parse_iters);
        let mut alloc_calls = 0usize;
        let mut alloc_bytes = 0usize;
        let mut lens = (0usize, 0usize);
        for i in 0..parse_iters {
            let t0 = Instant::now();
            let (out, allocs) = measure_allocs(|| run_turn_stream_parse(agent, &lines));
            times_us.push(t0.elapsed().as_micros() as u64);
            if i == parse_iters / 2 {
                alloc_calls = allocs.calls;
                alloc_bytes = allocs.bytes;
                lens = out;
            }
        }
        assert!(lens.0 > 0 && lens.1 > 0);
        println!(
            "[2]  {agent}_delta_stream_parse ({} text + {} thinking deltas -> {}+{} B): \
             median={} us, alloc_calls={}, alloc_bytes={} KiB",
            n_deltas,
            n_deltas,
            lens.0,
            lens.1,
            median_us(&mut times_us),
            alloc_calls,
            alloc_bytes / 1024,
        );
    }

    // 3. AgentRunner::upsert_tool_call on a large in-flight ChatMessage (~170 KiB).
    let (num_tools, upsert_iters) = if smoke { (3, 2) } else { (25, 5) };
    let mut upsert_times_us = Vec::with_capacity(upsert_iters);
    let mut upsert_alloc_calls = 0usize;
    let mut upsert_alloc_bytes = 0usize;
    for i in 0..upsert_iters {
        let bench = ToolUpsertBench::new(50 * 1024, 20 * 1024, 10, 10 * 1024);
        let t0 = Instant::now();
        let (count, allocs) = measure_allocs(|| bench.run_upserts(num_tools));
        upsert_times_us.push(t0.elapsed().as_micros() as u64);
        assert_eq!(count, 10 + num_tools);
        if i == upsert_iters / 2 {
            upsert_alloc_calls = allocs.calls;
            upsert_alloc_bytes = allocs.bytes;
        }
    }
    println!(
        "[3]  tool_call_upsert_large_message ({} upserts on ~170 KiB msg): \
         median={} us, alloc_calls={}, alloc_bytes={} KiB",
        num_tools * 2,
        median_us(&mut upsert_times_us),
        upsert_alloc_calls,
        upsert_alloc_bytes / 1024,
    );
}
