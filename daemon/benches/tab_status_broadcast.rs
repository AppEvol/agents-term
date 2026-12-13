//! Zero-dependency benchmark for #186 (daemon `statusDetail` WebSocket broadcast & store overhead).
//!
//! Run full measurements:
//!   cargo bench --manifest-path daemon/Cargo.toml --features bench-support --bench tab_status_broadcast
//! Run quick CI smoke check:
//!   cargo bench --manifest-path daemon/Cargo.toml --features bench-support --bench tab_status_broadcast -- --smoke
// Benchmark harness; panic/unwrap and long scenario runners are expected.
#![allow(
    clippy::expect_used,
    clippy::panic,
    clippy::too_many_lines,
    clippy::unwrap_used
)]

use agentsterm_daemon::bench_support::tab_status::{
    run_realistic_burst_7_tabs, run_steady_updates_7_tabs, BroadcastBenchStats,
};

fn median_u64(values: &mut [u64]) -> u64 {
    values.sort_unstable();
    values[values.len() / 2]
}

fn print_stats(name: &str, stats: BroadcastBenchStats, median_cpu_us: u64, ops: usize) {
    let avg_frame_bytes = if stats.ws_frames > 0 {
        stats.ws_bytes as f64 / stats.ws_frames as f64
    } else {
        0.0
    };
    let ns_per_op = if ops > 0 {
        (median_cpu_us as f64 * 1000.0) / ops as f64
    } else {
        0.0
    };
    println!(
        "{name}: ws_frames={} ws_bytes={} avg_frame_bytes={:.1} index_writes={} index_bytes={} median_cpu_us={} ns_per_op={:.0}",
        stats.ws_frames,
        stats.ws_bytes,
        avg_frame_bytes,
        stats.index_writes,
        stats.index_bytes_written,
        median_cpu_us,
        ns_per_op
    );
}

fn main() {
    let smoke = std::env::args().any(|arg| arg == "--smoke");
    let realistic_iters = if smoke { 1 } else { 5 };
    let steady_iters = if smoke { 1 } else { 7 };
    let steady_count = if smoke { 60 } else { 1_000 };

    let rt = tokio::runtime::Builder::new_current_thread()
        .enable_time()
        .build()
        .expect("build tokio runtime");

    rt.block_on(async move {
        let mut realistic_times = Vec::with_capacity(realistic_iters);
        let mut realistic_last = None;
        for _ in 0..realistic_iters {
            let stats = run_realistic_burst_7_tabs().await;
            realistic_times.push(stats.cpu_us);
            realistic_last = Some(stats);
        }
        let realistic_median = median_u64(&mut realistic_times);
        print_stats(
            "realistic_burst_7_tabs_200_calls",
            realistic_last.expect("at least 1 run"),
            realistic_median,
            200,
        );

        let mut steady_times = Vec::with_capacity(steady_iters);
        let mut steady_last = None;
        for _ in 0..steady_iters {
            let stats = run_steady_updates_7_tabs(steady_count).await;
            steady_times.push(stats.cpu_us);
            steady_last = Some(stats);
        }
        let steady_median = median_u64(&mut steady_times);
        print_stats(
            &format!("steady_7_tabs_{steady_count}_calls"),
            steady_last.expect("at least 1 run"),
            steady_median,
            steady_count,
        );
    });
}
