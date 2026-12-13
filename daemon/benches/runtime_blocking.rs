// Benchmark harness; panic/unwrap and long scenario runners are expected.
#![allow(
    clippy::expect_used,
    clippy::panic,
    clippy::too_many_lines,
    clippy::unwrap_used
)]

use std::fs;
use std::hint::black_box;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use agentsterm_daemon::bench_support::runtime_blocking::{
    shell_spawn_run_cleanup, stage_sample_attachments, start_sighup_ignoring_job,
    validate_resolve_remove_cycle, BenchCounterState, BenchPtyManager,
};

struct ProbeStats {
    ticks: usize,
    max_jitter_ms: f64,
    p99_jitter_ms: f64,
    ping_max_ms: f64,
}

/// Runs `op` as a spawned Tokio task on the 1-worker runtime alongside a 1ms heartbeat timer
/// and a 2ms async ping task sharing that same worker thread. Any synchronous blocking on the
/// worker thread directly shows up as dropped heartbeat ticks, heartbeat jitter, and ping latency.
async fn measure_with_worker_probes<F, Fut>(op: F) -> (Duration, ProbeStats)
where
    F: FnOnce() -> Fut + Send + 'static,
    Fut: std::future::Future<Output = ()> + Send + 'static,
{
    let stop = Arc::new(AtomicBool::new(false));
    let ticks = Arc::new(AtomicUsize::new(0));
    let jitters_us = Arc::new(Mutex::new(Vec::<u64>::new()));
    let ping_latencies_us = Arc::new(Mutex::new(Vec::<u64>::new()));

    let stop_hb = Arc::clone(&stop);
    let ticks_hb = Arc::clone(&ticks);
    let jitters_hb = Arc::clone(&jitters_us);
    let hb_task = tokio::spawn(async move {
        let interval = Duration::from_millis(1);
        let mut last = Instant::now();
        while !stop_hb.load(Ordering::Relaxed) {
            tokio::time::sleep(interval).await;
            let now = Instant::now();
            let elapsed_us = now.duration_since(last).as_micros() as u64;
            let jitter_us = elapsed_us.saturating_sub(1_000);
            jitters_hb.lock().unwrap().push(jitter_us);
            ticks_hb.fetch_add(1, Ordering::Relaxed);
            last = now;
        }
    });

    let stop_ping = Arc::clone(&stop);
    let pings_out = Arc::clone(&ping_latencies_us);
    let handle = tokio::runtime::Handle::current();
    // Drive concurrent requests from an external OS thread (like incoming TCP/HTTP traffic)
    // so queueing delay on a blocked Tokio worker thread is measured accurately.
    let ping_thread = std::thread::spawn(move || {
        while !stop_ping.load(Ordering::Relaxed) {
            let t0 = Instant::now();
            let (tx, rx) = std::sync::mpsc::sync_channel::<()>(1);
            handle.spawn(async move {
                let _ = tx.send(());
            });
            if rx.recv().is_ok() {
                pings_out
                    .lock()
                    .unwrap()
                    .push(t0.elapsed().as_micros() as u64);
            }
            std::thread::sleep(Duration::from_millis(2));
        }
    });

    // Let probes warm up before starting the measured operation.
    tokio::time::sleep(Duration::from_millis(5)).await;
    ticks.store(0, Ordering::Relaxed);
    jitters_us.lock().unwrap().clear();
    ping_latencies_us.lock().unwrap().clear();

    let start = Instant::now();
    // Spawn onto the Tokio worker thread (not block_on's main thread), matching Axum handlers.
    tokio::spawn(op()).await.unwrap();
    let wall = start.elapsed();
    let ticks_during_op = ticks.load(Ordering::Relaxed);

    // Allow one final heartbeat tick after `op` completes so a stalled worker's wakeup delay
    // is always recorded in `jitters_us`.
    tokio::time::sleep(Duration::from_millis(3)).await;
    stop.store(true, Ordering::Relaxed);
    let _ = hb_task.await;
    let _ = ping_thread.join();

    let mut j = jitters_us.lock().unwrap().clone();
    j.sort_unstable();
    let max_jitter_ms = j.last().copied().unwrap_or(0) as f64 / 1000.0;
    let p99_idx = ((j.len() as f64) * 0.99).ceil() as usize;
    let p99_jitter_ms = j
        .get(p99_idx.saturating_sub(1).min(j.len().saturating_sub(1)))
        .copied()
        .unwrap_or(0) as f64
        / 1000.0;

    let mut p = ping_latencies_us.lock().unwrap().clone();
    p.sort_unstable();
    let ping_max_ms = p.last().copied().unwrap_or(0) as f64 / 1000.0;

    (
        wall,
        ProbeStats {
            ticks: ticks_during_op,
            max_jitter_ms,
            p99_jitter_ms,
            ping_max_ms,
        },
    )
}

struct TempBenchRoot(PathBuf);

impl std::ops::Deref for TempBenchRoot {
    type Target = std::path::Path;

    fn deref(&self) -> &Self::Target {
        &self.0
    }
}

impl Drop for TempBenchRoot {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn make_temp_dir(prefix: &str) -> TempBenchRoot {
    let dir = std::env::temp_dir().join(format!(
        "{prefix}-{}-{}",
        std::process::id(),
        std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .unwrap()
            .as_nanos()
    ));
    fs::create_dir_all(&dir).unwrap();
    TempBenchRoot(dir)
}

fn main() {
    let smoke = std::env::args().any(|a| a == "--smoke");

    let temp_root = make_temp_dir("agentsterm-bench-328");
    let agentsterm_home = temp_root.0.join("home");
    let work_dir = temp_root.0.join("work");
    fs::create_dir_all(&agentsterm_home).unwrap();
    fs::create_dir_all(&work_dir).unwrap();
    // SAFETY: set once at process startup before constructing the Tokio runtime or spawning threads.
    std::env::set_var("AGENTSTERM_HOME", &agentsterm_home);

    let cwd = work_dir.to_string_lossy().into_owned();

    // 1-worker Tokio runtime makes worker-thread blocking 100% deterministic and reproducible.
    let rt = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()
        .expect("build 1-worker tokio runtime");

    let pty_iters = if smoke { 1 } else { 5 };
    let counter_iters = if smoke { 200 } else { 10_000 };
    let sampler_iters = if smoke { 5 } else { 100 };
    let shell_iters = if smoke { 2 } else { 15 };
    let fs_iters = if smoke { 3 } else { 50 };

    println!("=== Daemon Async Runtime Blocking Benchmark (#328) ===");
    println!("mode: {}", if smoke { "smoke" } else { "full" });
    println!("runtime: Tokio multi_thread(worker_threads=1)\n");

    rt.block_on(async {
        // ------------------------------------------------------------------
        // Bench 1a: PtyManager::kill_and_remove with SIGHUP-ignoring child
        // ------------------------------------------------------------------
        {
            let mgr = Arc::new(BenchPtyManager::new());
            let mut total_ticks = 0usize;
            let mut max_jitter = 0.0f64;
            let mut max_ping = 0.0f64;
            let mut total_wall_ms = 0.0f64;
            for i in 0..pty_iters {
                let tab_id = format!("pty-kill-{i}");
                let sess = mgr.get_or_spawn(&tab_id, &cwd, 80, 24).await.unwrap();
                start_sighup_ignoring_job(&sess).await;
                drop(sess);
                let mgr_cl = Arc::clone(&mgr);
                let tid = tab_id.clone();
                let (wall, stats) = measure_with_worker_probes(move || async move {
                    mgr_cl.kill_and_remove(&tid).await;
                })
                .await;
                total_ticks += stats.ticks;
                max_jitter = max_jitter.max(stats.max_jitter_ms);
                max_ping = max_ping.max(stats.ping_max_ms);
                total_wall_ms += wall.as_secs_f64() * 1000.0;
            }
            println!(
                "[1a] pty_kill_and_remove (n={pty_iters}): wall_avg={:.2}ms | worker_ticks_avg={:.1} | max_hb_jitter={:.2}ms | max_ping={:.2}ms",
                total_wall_ms / pty_iters as f64,
                total_ticks as f64 / pty_iters as f64,
                max_jitter,
                max_ping,
            );
        }

        // ------------------------------------------------------------------
        // Bench 1b: PtyManager::restart with SIGHUP-ignoring child
        // ------------------------------------------------------------------
        {
            let mgr = Arc::new(BenchPtyManager::new());
            let tab_id = "pty-restart";
            let sess = mgr.get_or_spawn(tab_id, &cwd, 80, 24).await.unwrap();
            start_sighup_ignoring_job(&sess).await;
            drop(sess);

            let mut total_ticks = 0usize;
            let mut max_jitter = 0.0f64;
            let mut max_ping = 0.0f64;
            let mut total_wall_ms = 0.0f64;
            for _ in 0..pty_iters {
                let mgr_cl = Arc::clone(&mgr);
                let cwd_cl = cwd.clone();
                let (wall, stats) = measure_with_worker_probes(move || async move {
                    let new_sess = mgr_cl.restart(tab_id, &cwd_cl, 80, 24).await.unwrap();
                    drop(new_sess);
                })
                .await;
                total_ticks += stats.ticks;
                max_jitter = max_jitter.max(stats.max_jitter_ms);
                max_ping = max_ping.max(stats.ping_max_ms);
                total_wall_ms += wall.as_secs_f64() * 1000.0;

                // Re-arm SIGHUP-ignoring job for next iteration.
                let cur = mgr.get_or_spawn(tab_id, &cwd, 80, 24).await.unwrap();
                start_sighup_ignoring_job(&cur).await;
                drop(cur);
            }
            mgr.shutdown_all().await;
            println!(
                "[1b] pty_restart         (n={pty_iters}): wall_avg={:.2}ms | worker_ticks_avg={:.1} | max_hb_jitter={:.2}ms | max_ping={:.2}ms",
                total_wall_ms / pty_iters as f64,
                total_ticks as f64 / pty_iters as f64,
                max_jitter,
                max_ping,
            );
        }

        // ------------------------------------------------------------------
        // Bench 1c: PtyManager::shutdown_all with 2 SIGHUP-ignoring sessions
        // ------------------------------------------------------------------
        {
            let mut total_ticks = 0usize;
            let mut max_jitter = 0.0f64;
            let mut max_ping = 0.0f64;
            let mut total_wall_ms = 0.0f64;
            for i in 0..pty_iters {
                let mgr = Arc::new(BenchPtyManager::new());
                for j in 0..2 {
                    let tid = format!("pty-shut-{i}-{j}");
                    let sess = mgr.get_or_spawn(&tid, &cwd, 80, 24).await.unwrap();
                    start_sighup_ignoring_job(&sess).await;
                    drop(sess);
                }
                let mgr_cl = Arc::clone(&mgr);
                let (wall, stats) = measure_with_worker_probes(move || async move {
                    mgr_cl.shutdown_all().await;
                })
                .await;
                total_ticks += stats.ticks;
                max_jitter = max_jitter.max(stats.max_jitter_ms);
                max_ping = max_ping.max(stats.ping_max_ms);
                total_wall_ms += wall.as_secs_f64() * 1000.0;
            }
            println!(
                "[1c] pty_shutdown_all    (n={pty_iters}): wall_avg={:.2}ms | worker_ticks_avg={:.1} | max_hb_jitter={:.2}ms | max_ping={:.2}ms",
                total_wall_ms / pty_iters as f64,
                total_ticks as f64 / pty_iters as f64,
                max_jitter,
                max_ping,
            );
        }

        // ------------------------------------------------------------------
        // Bench 2: sample_trace_counters & open_tab_count (10 open + 50 closed tabs)
        // ------------------------------------------------------------------
        {
            let store_root = temp_root.join("store");
            fs::create_dir_all(&store_root).unwrap();
            let counter_state = Arc::new(BenchCounterState::populated(store_root, &cwd, 10, 50));

            let t0 = Instant::now();
            let mut sum = 0usize;
            for _ in 0..counter_iters {
                sum += black_box(counter_state.read_open_tab_count());
            }
            let tab_count_elapsed = t0.elapsed();
            black_box(sum);

            let cs = Arc::clone(&counter_state);
            let (sample_wall, sample_stats) = measure_with_worker_probes(move || async move {
                for _ in 0..sampler_iters {
                    let res = cs.sample_counters_once().await;
                    black_box(res);
                }
            })
            .await;

            println!(
                "[2a] open_tab_count      (n={counter_iters}, 10 open + 50 closed): {:.0} ns/op (total {:.2}ms)",
                tab_count_elapsed.as_nanos() as f64 / counter_iters as f64,
                tab_count_elapsed.as_secs_f64() * 1000.0,
            );
            println!(
                "[2b] sample_counters     (n={sampler_iters}): wall={:.2}ms ({:.1} us/sample) | worker_ticks={} | max_hb_jitter={:.2}ms | p99_hb_jitter={:.2}ms | max_ping={:.2}ms",
                sample_wall.as_secs_f64() * 1000.0,
                sample_wall.as_micros() as f64 / sampler_iters as f64,
                sample_stats.ticks,
                sample_stats.max_jitter_ms,
                sample_stats.p99_jitter_ms,
                sample_stats.ping_max_ms,
            );
        }

        // ------------------------------------------------------------------
        // Bench 3: PersistentShell spawn + run_command + kill_and_cleanup
        // ------------------------------------------------------------------
        {
            let cwd_cl = cwd.clone();
            let (wall, stats) = measure_with_worker_probes(move || async move {
                for i in 0..shell_iters {
                    let tid = format!("shell_bench_{i}");
                    shell_spawn_run_cleanup(&tid, &cwd_cl).await.unwrap();
                }
            })
            .await;
            println!(
                "[3]  persistent_shell    (n={shell_iters}): wall_avg={:.2}ms | worker_ticks={} | max_hb_jitter={:.2}ms | p99_hb_jitter={:.2}ms | max_ping={:.2}ms",
                wall.as_secs_f64() * 1000.0 / shell_iters as f64,
                stats.ticks,
                stats.max_jitter_ms,
                stats.p99_jitter_ms,
                stats.ping_max_ms,
            );
        }

        // ------------------------------------------------------------------
        // Bench 4: validate_working_dir + resolve_attachments (8) + remove_attachment_files
        // ------------------------------------------------------------------
        {
            let tab_id = "att_bench_tab".to_string();
            let batches: Vec<Vec<String>> = (0..fs_iters)
                .map(|_| stage_sample_attachments(&tab_id, 8))
                .collect();

            let cwd_cl = cwd.clone();
            let tid_cl = tab_id.clone();
            let (wall, stats) = measure_with_worker_probes(move || async move {
                for ids in &batches {
                    let n = validate_resolve_remove_cycle(&tid_cl, &cwd_cl, ids)
                        .await
                        .unwrap();
                    assert_eq!(n, 8);
                }
            })
            .await;
            println!(
                "[4]  fs_validate_attach  (n={fs_iters} x 8 imgs): wall={:.2}ms ({:.1} us/op) | worker_ticks={} | max_hb_jitter={:.2}ms | max_ping={:.2}ms",
                wall.as_secs_f64() * 1000.0,
                wall.as_micros() as f64 / fs_iters as f64,
                stats.ticks,
                stats.max_jitter_ms,
                stats.ping_max_ms,
            );
        }
    });

    drop(rt);
    drop(temp_root);
}
