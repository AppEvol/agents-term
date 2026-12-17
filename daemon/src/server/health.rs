//! Host CPU and RAM health sampling with a rolling 6-hour 3-minute history ring buffer.

use std::collections::{HashMap, VecDeque};
use std::ffi::CString;
use std::fs;
use std::os::unix::ffi::OsStrExt;
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use tokio::sync::Notify;

use crate::protocol::{
    HostHealth, HostHealthDetailsResponse, HostHealthLevel, HostHealthSample, HostProcessInfo,
    WsServerEvent,
};
use crate::sys::config::home_dir;
use crate::sys::util::{lock_or_recover, now_ms};

use super::AppState;

/// Cadence for recording historical 3-state buckets in the daemon (3 minutes).
pub const HEALTH_HISTORY_INTERVAL_SECS: u32 = 180;
/// Rolling history window length in seconds (6 hours).
pub const HEALTH_HISTORY_WINDOW_SECS: u32 = 6 * 3600;
/// Maximum number of 3-minute buckets kept in the 6-hour window.
pub const MAX_HEALTH_HISTORY_SAMPLES: usize =
    (HEALTH_HISTORY_WINDOW_SECS / HEALTH_HISTORY_INTERVAL_SECS) as usize;
/// Live update cadence while at least one client has the drawer subscribed.
pub const HEALTH_LIVE_INTERVAL: Duration = Duration::from_secs(3);
/// Short initial warm-up delay after daemon start so the first CPU delta is non-zero and real.
pub const HEALTH_WARMUP_DELAY: Duration = Duration::from_millis(500);
/// Short delta window for on-demand per-process CPU measurement (`GET /api/system/health`).
const PROCESS_CPU_SAMPLE_WINDOW: Duration = Duration::from_millis(250);
const TOP_PROCESSES_LIMIT: usize = 5;
const MAX_COMMAND_DISPLAY_CHARS: usize = 160;

pub const CPU_ELEVATED_PERCENT: f64 = 70.0;
pub const CPU_CRITICAL_PERCENT: f64 = 90.0;
pub const MEMORY_ELEVATED_PERCENT: f64 = 75.0;
pub const MEMORY_CRITICAL_PERCENT: f64 = 90.0;

const MIN_INTERVAL_MS: u64 = 20;
const MAX_HISTORY_INTERVAL_MS: u64 = 3_600_000;
const MAX_LIVE_INTERVAL_MS: u64 = 60_000;

pub fn health_history_interval() -> Duration {
    std::env::var("AGENTSTERM_HEALTH_HISTORY_INTERVAL_MS")
        .ok()
        .and_then(|raw| raw.trim().parse::<u64>().ok())
        .map(|ms| Duration::from_millis(ms.clamp(MIN_INTERVAL_MS, MAX_HISTORY_INTERVAL_MS)))
        .unwrap_or_else(|| Duration::from_secs(u64::from(HEALTH_HISTORY_INTERVAL_SECS)))
}

pub fn health_live_interval() -> Duration {
    std::env::var("AGENTSTERM_HEALTH_LIVE_INTERVAL_MS")
        .ok()
        .and_then(|raw| raw.trim().parse::<u64>().ok())
        .map(|ms| Duration::from_millis(ms.clamp(MIN_INTERVAL_MS, MAX_LIVE_INTERVAL_MS)))
        .unwrap_or(HEALTH_LIVE_INTERVAL)
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CpuTotals {
    pub idle: u64,
    pub total: u64,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub struct ProcSample {
    pub cpu: CpuTotals,
    pub cpu_cores: u32,
    pub load_avg_1m: f64,
    pub memory_used_bytes: u64,
    pub memory_total_bytes: u64,
}

pub fn classify_cpu_level(cpu_percent: f64) -> HostHealthLevel {
    if cpu_percent >= CPU_CRITICAL_PERCENT {
        HostHealthLevel::Critical
    } else if cpu_percent >= CPU_ELEVATED_PERCENT {
        HostHealthLevel::Elevated
    } else {
        HostHealthLevel::Normal
    }
}

pub fn classify_memory_level(memory_percent: f64) -> HostHealthLevel {
    if memory_percent >= MEMORY_CRITICAL_PERCENT {
        HostHealthLevel::Critical
    } else if memory_percent >= MEMORY_ELEVATED_PERCENT {
        HostHealthLevel::Elevated
    } else {
        HostHealthLevel::Normal
    }
}

fn round_tenth(value: f64) -> f64 {
    if !value.is_finite() {
        return 0.0;
    }
    (value * 10.0).round() / 10.0
}

pub fn compute_cpu_percent(prev: CpuTotals, curr: CpuTotals) -> Option<f64> {
    let total_delta = curr.total.checked_sub(prev.total)?;
    if total_delta == 0 {
        return None;
    }
    let idle_delta = curr.idle.saturating_sub(prev.idle).min(total_delta);
    let busy_delta = total_delta - idle_delta;
    let pct = (busy_delta as f64 / total_delta as f64) * 100.0;
    Some(round_tenth(pct.clamp(0.0, 100.0)))
}

pub fn compute_memory_percent(used_bytes: u64, total_bytes: u64) -> f64 {
    if total_bytes == 0 {
        return 0.0;
    }
    let pct = (used_bytes as f64 / total_bytes as f64) * 100.0;
    round_tenth(pct.clamp(0.0, 100.0))
}

/// Parses aggregate CPU jiffies and logical core count from `/proc/stat`.
pub fn parse_proc_stat(raw: &str) -> Option<(CpuTotals, u32)> {
    let mut aggregate: Option<CpuTotals> = None;
    let mut cores: u32 = 0;

    for line in raw.lines() {
        let mut parts = line.split_whitespace();
        let Some(label) = parts.next() else {
            continue;
        };
        if label == "cpu" {
            let mut vals = [0u64; 8];
            let mut count = 0usize;
            for slot in &mut vals {
                let Some(tok) = parts.next() else {
                    break;
                };
                *slot = tok.parse::<u64>().ok()?;
                count += 1;
            }
            // Need at least user, nice, system, idle.
            if count < 4 {
                return None;
            }
            let idle = vals[3].saturating_add(vals[4]); // idle + iowait
            let total = vals.iter().copied().fold(0u64, u64::saturating_add);
            aggregate = Some(CpuTotals { idle, total });
        } else if let Some(rest) = label.strip_prefix("cpu") {
            if !rest.is_empty() && rest.bytes().all(|b| b.is_ascii_digit()) {
                cores = cores.saturating_add(1);
            }
        }
    }

    let totals = aggregate?;
    Some((totals, cores.max(1)))
}

/// Parses `(used_bytes, total_bytes)` from `/proc/meminfo`.
///
/// Uses `MemTotal - MemAvailable` so reclaimable page cache is not counted as used memory,
/// falling back to `MemTotal - (MemFree + Buffers + Cached)` when `MemAvailable` is absent.
pub fn parse_proc_meminfo(raw: &str) -> Option<(u64, u64)> {
    let mut total_kb: Option<u64> = None;
    let mut available_kb: Option<u64> = None;
    let mut free_kb: u64 = 0;
    let mut buffers_kb: u64 = 0;
    let mut cached_kb: u64 = 0;

    for line in raw.lines() {
        let Some((key, rest)) = line.split_once(':') else {
            continue;
        };
        let Some(val) = rest
            .split_whitespace()
            .next()
            .and_then(|s| s.parse::<u64>().ok())
        else {
            continue;
        };
        match key {
            "MemTotal" => total_kb = Some(val),
            "MemAvailable" => available_kb = Some(val),
            "MemFree" => free_kb = val,
            "Buffers" => buffers_kb = val,
            "Cached" => cached_kb = val,
            _ => {}
        }
    }

    let total = total_kb?.saturating_mul(1024);
    let avail_kb = available_kb
        .unwrap_or_else(|| free_kb.saturating_add(buffers_kb).saturating_add(cached_kb));
    let available = avail_kb.saturating_mul(1024).min(total);
    let used = total.saturating_sub(available);
    Some((used, total))
}

/// Parses 1-minute load average from `/proc/loadavg`.
pub fn parse_proc_loadavg(raw: &str) -> Option<f64> {
    let first = raw.split_whitespace().next()?;
    let val = first.parse::<f64>().ok()?;
    if !val.is_finite() || val < 0.0 {
        return None;
    }
    Some((val * 100.0).round() / 100.0)
}

/// Reads `(used_bytes, available_bytes, total_bytes)` for the filesystem holding `path`.
pub fn read_disk_usage_bytes(path: &Path) -> Option<(u64, u64, u64)> {
    let c_path = CString::new(path.as_os_str().as_bytes()).ok()?;
    let mut stat: libc::statvfs = unsafe { std::mem::zeroed() };
    // SAFETY: `c_path` is a valid NUL-terminated path and `stat` is a valid writable `statvfs`.
    let rc = unsafe { libc::statvfs(c_path.as_ptr(), &mut stat) };
    if rc != 0 {
        return None;
    }
    #[allow(clippy::unnecessary_cast)] // Field widths vary across Linux targets/musl.
    let block_size = if stat.f_frsize > 0 {
        stat.f_frsize as u64
    } else {
        stat.f_bsize as u64
    };
    #[allow(clippy::unnecessary_cast)]
    let total = (stat.f_blocks as u64).saturating_mul(block_size);
    #[allow(clippy::unnecessary_cast)]
    let free = (stat.f_bfree as u64).saturating_mul(block_size).min(total);
    #[allow(clippy::unnecessary_cast)]
    let available = (stat.f_bavail as u64).saturating_mul(block_size).min(total);
    let used = total.saturating_sub(free);
    Some((used, available, total))
}

/// Parses `(swap_used_bytes, swap_total_bytes)` from `/proc/meminfo`.
pub fn parse_proc_swap(raw: &str) -> (u64, u64) {
    let mut swap_total_kb: u64 = 0;
    let mut swap_free_kb: u64 = 0;
    for line in raw.lines() {
        let Some((key, rest)) = line.split_once(':') else {
            continue;
        };
        let Some(val) = rest
            .split_whitespace()
            .next()
            .and_then(|s| s.parse::<u64>().ok())
        else {
            continue;
        };
        match key {
            "SwapTotal" => swap_total_kb = val,
            "SwapFree" => swap_free_kb = val,
            _ => {}
        }
    }
    let total = swap_total_kb.saturating_mul(1024);
    let free = swap_free_kb.saturating_mul(1024).min(total);
    (total.saturating_sub(free), total)
}

/// Parses uptime in whole seconds from `/proc/uptime`.
pub fn parse_proc_uptime(raw: &str) -> Option<u64> {
    let first = raw.split_whitespace().next()?;
    let secs = first.parse::<f64>().ok()?;
    if !secs.is_finite() || secs < 0.0 {
        return None;
    }
    Some(secs.floor() as u64)
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct ParsedPidStat {
    comm: String,
    cpu_jiffies: u64,
    rss_pages: u64,
}

/// Parses `(comm, utime + stime, rss_pages)` from `/proc/<pid>/stat`.
fn parse_proc_pid_stat(raw: &str) -> Option<ParsedPidStat> {
    let open = raw.find('(')?;
    let close = raw.rfind(')')?;
    if close <= open {
        return None;
    }
    let comm = raw[open + 1..close].to_string();
    let after = raw.get(close + 1..)?;
    let fields: Vec<&str> = after.split_whitespace().collect();
    // Fields after ')': 0=state, ..., 11=utime, 12=stime, ..., 21=rss.
    if fields.len() <= 21 {
        return None;
    }
    let utime = fields[11].parse::<u64>().ok()?;
    let stime = fields[12].parse::<u64>().ok()?;
    let rss_pages = fields[21].parse::<i64>().ok()?.max(0) as u64;
    Some(ParsedPidStat {
        comm,
        cpu_jiffies: utime.saturating_add(stime),
        rss_pages,
    })
}

fn page_size_bytes() -> u64 {
    static PAGE_SIZE: OnceLock<u64> = OnceLock::new();
    *PAGE_SIZE.get_or_init(|| {
        // SAFETY: sysconf has no preconditions.
        let raw = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
        if raw > 0 {
            raw as u64
        } else {
            4096
        }
    })
}

fn format_cmdline(raw: &[u8], fallback_name: &str) -> String {
    let joined: String = raw
        .split(|&b| b == 0)
        .filter(|part| !part.is_empty())
        .map(|part| String::from_utf8_lossy(part).trim().to_string())
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(" ");
    let base = if joined.is_empty() {
        fallback_name.to_string()
    } else {
        joined
    };
    let sanitized: String = base
        .chars()
        .map(|c| if c.is_control() { ' ' } else { c })
        .collect();
    if sanitized.chars().count() <= MAX_COMMAND_DISPLAY_CHARS {
        sanitized
    } else {
        let truncated: String = sanitized
            .chars()
            .take(MAX_COMMAND_DISPLAY_CHARS.saturating_sub(1))
            .collect();
        format!("{truncated}…")
    }
}

fn scan_proc_pid_stats() -> HashMap<u32, ParsedPidStat> {
    let mut map = HashMap::new();
    let Ok(entries) = fs::read_dir("/proc") else {
        return map;
    };
    for entry in entries.flatten() {
        let Some(pid) = entry
            .file_name()
            .to_str()
            .and_then(|name| name.parse::<u32>().ok())
        else {
            continue;
        };
        let stat_path = entry.path().join("stat");
        let Ok(raw) = fs::read_to_string(stat_path) else {
            continue;
        };
        if let Some(parsed) = parse_proc_pid_stat(&raw) {
            map.insert(pid, parsed);
        }
    }
    map
}

fn build_top_processes(
    before: &HashMap<u32, ParsedPidStat>,
    after: &HashMap<u32, ParsedPidStat>,
    total_cpu_delta: u64,
    cpu_cores: u32,
    memory_total_bytes: u64,
) -> (Vec<HostProcessInfo>, Vec<HostProcessInfo>) {
    let page_bytes = page_size_bytes();
    let max_cpu_pct = f64::from(cpu_cores.max(1)) * 100.0;

    let mut all: Vec<HostProcessInfo> = Vec::with_capacity(after.len());
    for (&pid, curr) in after {
        let proc_delta = before.get(&pid).map_or(0u64, |prev| {
            curr.cpu_jiffies.saturating_sub(prev.cpu_jiffies)
        });
        let cpu_percent = if total_cpu_delta > 0 && proc_delta > 0 {
            let pct = (proc_delta as f64 / total_cpu_delta as f64) * max_cpu_pct;
            round_tenth(pct.clamp(0.0, max_cpu_pct))
        } else {
            0.0
        };
        let memory_bytes = curr.rss_pages.saturating_mul(page_bytes);
        if cpu_percent == 0.0 && memory_bytes == 0 {
            continue;
        }
        let memory_percent = compute_memory_percent(memory_bytes, memory_total_bytes);
        all.push(HostProcessInfo {
            pid,
            name: curr.comm.clone(),
            command: String::new(),
            cpu_percent,
            memory_bytes,
            memory_percent,
        });
    }

    let mut by_cpu = all.clone();
    by_cpu.sort_by(|a, b| {
        b.cpu_percent
            .total_cmp(&a.cpu_percent)
            .then_with(|| b.memory_bytes.cmp(&a.memory_bytes))
            .then_with(|| a.pid.cmp(&b.pid))
    });
    by_cpu.truncate(TOP_PROCESSES_LIMIT);

    let mut by_mem = all;
    by_mem.sort_by(|a, b| {
        b.memory_bytes
            .cmp(&a.memory_bytes)
            .then_with(|| b.cpu_percent.total_cmp(&a.cpu_percent))
            .then_with(|| a.pid.cmp(&b.pid))
    });
    by_mem.truncate(TOP_PROCESSES_LIMIT);

    // Only read `/proc/<pid>/cmdline` for the handful of winning top processes.
    let mut cmdline_cache: HashMap<u32, String> = HashMap::new();
    for item in by_cpu.iter_mut().chain(by_mem.iter_mut()) {
        let cmd = cmdline_cache
            .entry(item.pid)
            .or_insert_with(|| {
                let raw = fs::read(format!("/proc/{}/cmdline", item.pid)).unwrap_or_default();
                format_cmdline(&raw, &item.name)
            })
            .clone();
        item.command = cmd;
    }

    (by_cpu, by_mem)
}

/// Reads current `/proc` host stats asynchronously without blocking the Tokio runtime.
pub async fn read_proc_sample_async() -> Option<ProcSample> {
    let (stat_res, mem_res, load_res) = tokio::join!(
        tokio::fs::read_to_string("/proc/stat"),
        tokio::fs::read_to_string("/proc/meminfo"),
        tokio::fs::read_to_string("/proc/loadavg"),
    );
    let (cpu, cpu_cores) = parse_proc_stat(&stat_res.ok()?)?;
    let (memory_used_bytes, memory_total_bytes) = parse_proc_meminfo(&mem_res.ok()?)?;
    let load_avg_1m = load_res
        .ok()
        .and_then(|raw| parse_proc_loadavg(&raw))
        .unwrap_or(0.0);
    Some(ProcSample {
        cpu,
        cpu_cores,
        load_avg_1m,
        memory_used_bytes,
        memory_total_bytes,
    })
}

struct MonitorInner {
    last_bucket_cpu: Option<CpuTotals>,
    last_live_cpu: Option<CpuTotals>,
    history: VecDeque<HostHealthSample>,
    cpu_level: HostHealthLevel,
    cpu_level_since: Option<i64>,
    memory_level: HostHealthLevel,
    memory_level_since: Option<i64>,
    latest: Option<HostHealth>,
}

impl Default for MonitorInner {
    fn default() -> Self {
        Self {
            last_bucket_cpu: None,
            last_live_cpu: None,
            history: VecDeque::with_capacity(MAX_HEALTH_HISTORY_SAMPLES),
            cpu_level: HostHealthLevel::Normal,
            cpu_level_since: None,
            memory_level: HostHealthLevel::Normal,
            memory_level_since: None,
            latest: None,
        }
    }
}

/// Thread-safe host health monitor keeping a rolling 6-hour 3-minute history and current state.
#[derive(Clone)]
pub struct HostHealthMonitor {
    inner: Arc<Mutex<MonitorInner>>,
    subscriber_notify: Arc<Notify>,
}

impl Default for HostHealthMonitor {
    fn default() -> Self {
        Self::new()
    }
}

impl HostHealthMonitor {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(Mutex::new(MonitorInner::default())),
            subscriber_notify: Arc::new(Notify::new()),
        }
    }

    pub fn notify_subscriber_change(&self) {
        self.subscriber_notify.notify_one();
    }

    pub fn subscriber_notify(&self) -> Arc<Notify> {
        Arc::clone(&self.subscriber_notify)
    }

    /// Seeds the initial CPU jiffies baseline without emitting a history point yet.
    pub fn seed_baseline(&self, sample: ProcSample) {
        let mut inner = lock_or_recover(&self.inner);
        if inner.last_bucket_cpu.is_none() {
            inner.last_bucket_cpu = Some(sample.cpu);
        }
        if inner.last_live_cpu.is_none() {
            inner.last_live_cpu = Some(sample.cpu);
        }
    }

    /// Returns the most recent health reading with full 6-hour history attached.
    pub fn snapshot_with_history(&self) -> Option<HostHealth> {
        let inner = lock_or_recover(&self.inner);
        let mut health = inner.latest.clone()?;
        health.history = Some(inner.history.iter().cloned().collect());
        Some(health)
    }

    /// Records a 3-minute history bucket (measuring CPU delta over the full 3-minute interval)
    /// and returns the updated `HostHealth` with full history attached.
    pub fn record_bucket(&self, sample: ProcSample, ts_ms: i64) -> HostHealth {
        let mut inner = lock_or_recover(&self.inner);
        let cpu_percent = inner
            .last_bucket_cpu
            .and_then(|prev| compute_cpu_percent(prev, sample.cpu))
            .or_else(|| inner.latest.as_ref().map(|h| h.cpu_percent))
            .unwrap_or(0.0);
        inner.last_bucket_cpu = Some(sample.cpu);
        inner.last_live_cpu = Some(sample.cpu);

        let health = update_state_locked(&mut inner, sample, cpu_percent, ts_ms);

        inner.history.push_back(HostHealthSample {
            ts: ts_ms,
            cpu_level: health.cpu_level,
            memory_level: health.memory_level,
        });
        prune_history_locked(&mut inner.history, ts_ms);

        let mut with_history = health;
        with_history.history = Some(inner.history.iter().cloned().collect());
        with_history
    }

    /// Takes a live reading (measuring CPU delta since the previous live/bucket read without
    /// disturbing the 3-minute bucket baseline).
    pub fn sample_live(&self, sample: ProcSample, ts_ms: i64, include_history: bool) -> HostHealth {
        let mut inner = lock_or_recover(&self.inner);
        let cpu_percent = inner
            .last_live_cpu
            .and_then(|prev| compute_cpu_percent(prev, sample.cpu))
            .or_else(|| inner.latest.as_ref().map(|h| h.cpu_percent))
            .unwrap_or(0.0);
        inner.last_live_cpu = Some(sample.cpu);
        if inner.last_bucket_cpu.is_none() {
            inner.last_bucket_cpu = Some(sample.cpu);
        }

        let mut health = update_state_locked(&mut inner, sample, cpu_percent, ts_ms);
        if include_history {
            health.history = Some(inner.history.iter().cloned().collect());
        }
        health
    }

    pub async fn record_bucket_now(&self) -> Option<HostHealth> {
        let sample = read_proc_sample_async().await?;
        Some(self.record_bucket(sample, now_ms()))
    }

    pub async fn sample_live_now(&self, include_history: bool) -> Option<HostHealth> {
        let sample = read_proc_sample_async().await?;
        Some(self.sample_live(sample, now_ms(), include_history))
    }

    /// Collects detailed host health (load averages, swap, uptime, and top CPU/RAM processes)
    /// strictly on demand for `GET /api/system/health`.
    pub async fn collect_details_async(&self) -> Option<HostHealthDetailsResponse> {
        let (before_stat_raw, before_procs) = tokio::task::spawn_blocking(|| {
            let stat = fs::read_to_string("/proc/stat").ok();
            let procs = scan_proc_pid_stats();
            (stat, procs)
        })
        .await
        .ok()?;
        let (before_cpu, _) = parse_proc_stat(&before_stat_raw?)?;

        tokio::time::sleep(PROCESS_CPU_SAMPLE_WINDOW).await;

        let after_data = tokio::task::spawn_blocking(move || {
            let stat_raw = fs::read_to_string("/proc/stat").ok()?;
            let mem_raw = fs::read_to_string("/proc/meminfo").ok()?;
            let load_raw = fs::read_to_string("/proc/loadavg").unwrap_or_default();
            let uptime_raw = fs::read_to_string("/proc/uptime").unwrap_or_default();
            let after_procs = scan_proc_pid_stats();

            let (after_cpu, cpu_cores) = parse_proc_stat(&stat_raw)?;
            let (memory_used_bytes, memory_total_bytes) = parse_proc_meminfo(&mem_raw)?;
            let (swap_used_bytes, swap_total_bytes) = parse_proc_swap(&mem_raw);
            let load_1m = parse_proc_loadavg(&load_raw).unwrap_or(0.0);
            let uptime_secs = parse_proc_uptime(&uptime_raw).unwrap_or(0);
            let (disk_used_bytes, disk_available_bytes, disk_total_bytes) =
                read_disk_usage_bytes(&home_dir())
                    .or_else(|| read_disk_usage_bytes(Path::new("/")))
                    .unwrap_or((0, 0, 0));

            let total_cpu_delta = after_cpu.total.saturating_sub(before_cpu.total);
            let (top_cpu_processes, top_memory_processes) = build_top_processes(
                &before_procs,
                &after_procs,
                total_cpu_delta,
                cpu_cores,
                memory_total_bytes,
            );

            Some((
                ProcSample {
                    cpu: after_cpu,
                    cpu_cores,
                    load_avg_1m: load_1m,
                    memory_used_bytes,
                    memory_total_bytes,
                },
                swap_used_bytes,
                swap_total_bytes,
                disk_used_bytes,
                disk_available_bytes,
                disk_total_bytes,
                uptime_secs,
                top_cpu_processes,
                top_memory_processes,
            ))
        })
        .await
        .ok()??;

        let (
            proc_sample,
            swap_used_bytes,
            swap_total_bytes,
            disk_used_bytes,
            disk_available_bytes,
            disk_total_bytes,
            uptime_secs,
            top_cpu_processes,
            top_memory_processes,
        ) = after_data;

        let health = self.sample_live(proc_sample, now_ms(), true);
        Some(HostHealthDetailsResponse {
            health,
            swap_used_bytes,
            swap_total_bytes,
            disk_used_bytes,
            disk_available_bytes,
            disk_total_bytes,
            uptime_secs,
            top_cpu_processes,
            top_memory_processes,
        })
    }
}

fn update_state_locked(
    inner: &mut MonitorInner,
    sample: ProcSample,
    cpu_percent: f64,
    ts_ms: i64,
) -> HostHealth {
    let memory_percent =
        compute_memory_percent(sample.memory_used_bytes, sample.memory_total_bytes);
    let cpu_level = classify_cpu_level(cpu_percent);
    let memory_level = classify_memory_level(memory_percent);

    let cpu_level_since = match inner.cpu_level_since {
        Some(since) if inner.cpu_level == cpu_level => since,
        _ => {
            inner.cpu_level = cpu_level;
            inner.cpu_level_since = Some(ts_ms);
            ts_ms
        }
    };
    let memory_level_since = match inner.memory_level_since {
        Some(since) if inner.memory_level == memory_level => since,
        _ => {
            inner.memory_level = memory_level;
            inner.memory_level_since = Some(ts_ms);
            ts_ms
        }
    };

    let health = HostHealth {
        cpu_percent,
        cpu_cores: sample.cpu_cores,
        load_avg_1m: sample.load_avg_1m,
        cpu_level,
        cpu_level_since,
        memory_used_bytes: sample.memory_used_bytes,
        memory_total_bytes: sample.memory_total_bytes,
        memory_percent,
        memory_level,
        memory_level_since,
        history_interval_secs: HEALTH_HISTORY_INTERVAL_SECS,
        history_window_secs: HEALTH_HISTORY_WINDOW_SECS,
        sampled_at: ts_ms,
        history: None,
    };
    inner.latest = Some(health.clone());
    health
}

fn prune_history_locked(history: &mut VecDeque<HostHealthSample>, now_ts: i64) {
    let cutoff = now_ts.saturating_sub(i64::from(HEALTH_HISTORY_WINDOW_SECS) * 1000);
    while history.len() > MAX_HEALTH_HISTORY_SAMPLES {
        history.pop_front();
    }
    while let Some(front) = history.front() {
        if front.ts < cutoff {
            history.pop_front();
        } else {
            break;
        }
    }
}

/// Samples host CPU/RAM every 3 minutes into a rolling 6-hour history, and pushes live
/// updates every few seconds while at least one WebSocket client has the drawer subscribed.
pub(super) fn spawn_host_health_sampler(st: Arc<AppState>) {
    tokio::spawn(async move {
        let mut ws_shutdown = st.ws_shutdown.clone();
        if let Some(baseline) = read_proc_sample_async().await {
            st.host_health.seed_baseline(baseline);
        }
        tokio::select! {
            _ = ws_shutdown.changed() => {
                if *ws_shutdown.borrow() {
                    return;
                }
            }
            _ = tokio::time::sleep(HEALTH_WARMUP_DELAY) => {}
        }
        if let Some(health) = st.host_health.record_bucket_now().await {
            st.broadcast_event(&WsServerEvent::HostHealth {
                health,
                ts: now_ms(),
            });
        }

        let mut history_tick = tokio::time::interval(health_history_interval());
        history_tick.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
        history_tick.tick().await; // skip immediate tick; initial sample was just recorded

        let live_interval = health_live_interval();
        let notify = st.host_health.subscriber_notify();

        loop {
            if *ws_shutdown.borrow() {
                break;
            }
            if st.has_host_health_subscribers() {
                tokio::select! {
                    changed = ws_shutdown.changed() => {
                        if changed.is_err() || *ws_shutdown.borrow() {
                            break;
                        }
                    }
                    _ = history_tick.tick() => {
                        if let Some(health) = st.host_health.record_bucket_now().await {
                            st.broadcast_event(&WsServerEvent::HostHealth {
                                health,
                                ts: now_ms(),
                            });
                        }
                    }
                    _ = tokio::time::sleep(live_interval) => {
                        if st.has_host_health_subscribers() {
                            if let Some(health) = st.host_health.sample_live_now(false).await {
                                st.broadcast_event(&WsServerEvent::HostHealth {
                                    health,
                                    ts: now_ms(),
                                });
                            }
                        }
                    }
                    _ = notify.notified() => {}
                }
            } else {
                tokio::select! {
                    changed = ws_shutdown.changed() => {
                        if changed.is_err() || *ws_shutdown.borrow() {
                            break;
                        }
                    }
                    _ = history_tick.tick() => {
                        let _ = st.host_health.record_bucket_now().await;
                    }
                    _ = notify.notified() => {}
                }
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn proc_sample(idle: u64, total: u64, used_gb: u64, total_gb: u64) -> ProcSample {
        let gb = 1024 * 1024 * 1024;
        ProcSample {
            cpu: CpuTotals { idle, total },
            cpu_cores: 8,
            load_avg_1m: 1.25,
            memory_used_bytes: used_gb * gb,
            memory_total_bytes: total_gb * gb,
        }
    }

    #[test]
    fn parses_proc_stat_aggregate_and_core_count() {
        let raw = "\
cpu  1000 50 400 8000 200 10 40 0 0 0
cpu0 250 10 100 2000 50 2 10 0 0 0
cpu1 250 10 100 2000 50 2 10 0 0 0
cpu2 250 15 100 2000 50 3 10 0 0 0
cpu3 250 15 100 2000 50 3 10 0 0 0
intr 123456
";
        let (totals, cores) = parse_proc_stat(raw).expect("valid /proc/stat");
        assert_eq!(cores, 4);
        assert_eq!(totals.idle, 8200);
        assert_eq!(totals.total, 9700);
    }

    #[test]
    fn parses_proc_meminfo_using_mem_available_and_fallback() {
        let modern = "\
MemTotal:       32768000 kB
MemFree:         2000000 kB
MemAvailable:   16384000 kB
Buffers:          500000 kB
Cached:         13000000 kB
";
        let (used, total) = parse_proc_meminfo(modern).expect("modern meminfo");
        assert_eq!(total, 32_768_000 * 1024);
        assert_eq!(used, 16_384_000 * 1024);

        let legacy = "\
MemTotal:       10000000 kB
MemFree:         2000000 kB
Buffers:         1000000 kB
Cached:          3000000 kB
";
        let (used_legacy, total_legacy) = parse_proc_meminfo(legacy).expect("legacy meminfo");
        assert_eq!(total_legacy, 10_000_000 * 1024);
        assert_eq!(used_legacy, 4_000_000 * 1024);
    }

    #[test]
    fn parses_proc_loadavg_and_reads_disk_usage() {
        assert_eq!(
            parse_proc_loadavg("2.34 1.80 1.50 3/842 12345\n"),
            Some(2.34)
        );
        assert_eq!(parse_proc_loadavg("bad"), None);

        let (used, available, total) =
            read_disk_usage_bytes(Path::new("/")).expect("statvfs on root");
        assert!(total > 0);
        assert!(used <= total);
        assert!(available <= total);
    }

    #[test]
    fn parses_proc_swap_uptime_and_pid_stat_with_parens_in_comm() {
        let mem = "SwapTotal:       8388608 kB\nSwapFree:        6291456 kB\n";
        assert_eq!(parse_proc_swap(mem), (2_097_152 * 1024, 8_388_608 * 1024));
        assert_eq!(parse_proc_uptime("36612.45 140000.12\n"), Some(36_612));

        // Process name with spaces and nested parentheses must parse fields after last ')'.
        let stat = "4242 (cargo (build) worker) R 1 4242 4242 0 -1 4194304 100 0 0 0 350 150 0 0 20 0 4 0 1000 5000000 2048 18446744073709551615\n";
        let parsed = parse_proc_pid_stat(stat).expect("valid pid stat");
        assert_eq!(parsed.comm, "cargo (build) worker");
        assert_eq!(parsed.cpu_jiffies, 500);
        assert_eq!(parsed.rss_pages, 2048);
    }

    #[test]
    fn tracks_level_since_across_bucket_and_live_samples() {
        let mon = HostHealthMonitor::new();
        mon.seed_baseline(proc_sample(0, 0, 8, 32));

        // t=1000: 20% CPU (Normal), 25% RAM (Normal)
        let h1 = mon.record_bucket(proc_sample(800, 1000, 8, 32), 1_000);
        assert_eq!(h1.cpu_percent, 20.0);
        assert_eq!(h1.cpu_level, HostHealthLevel::Normal);
        assert_eq!(h1.cpu_level_since, 1_000);
        assert_eq!(h1.memory_level, HostHealthLevel::Normal);
        assert_eq!(h1.memory_level_since, 1_000);
        assert_eq!(h1.history.as_ref().map(Vec::len), Some(1));

        // t=181_000: 80% CPU (Elevated), 80% RAM (Elevated)
        let h2 = mon.record_bucket(proc_sample(1000, 2000, 26, 32), 181_000);
        assert_eq!(h2.cpu_percent, 80.0);
        assert_eq!(h2.cpu_level, HostHealthLevel::Elevated);
        assert_eq!(h2.cpu_level_since, 181_000);
        assert_eq!(h2.memory_level, HostHealthLevel::Elevated);
        assert_eq!(h2.memory_level_since, 181_000);

        // Live sample staying Elevated preserves cpu_level_since and omits history when not asked.
        let h3 = mon.sample_live(proc_sample(1025, 2100, 26, 32), 184_000, false);
        assert_eq!(h3.cpu_percent, 75.0);
        assert_eq!(h3.cpu_level, HostHealthLevel::Elevated);
        assert_eq!(h3.cpu_level_since, 181_000);
        assert!(h3.history.is_none());

        // Next 3-minute bucket still computes delta from last_bucket_cpu (1000/2000), not live (1025/2100).
        // Delta from 2000->3000 is 1000 total, 50 idle => 95% CPU (Critical).
        let h4 = mon.record_bucket(proc_sample(1050, 3000, 30, 32), 361_000);
        assert_eq!(h4.cpu_percent, 95.0);
        assert_eq!(h4.cpu_level, HostHealthLevel::Critical);
        assert_eq!(h4.cpu_level_since, 361_000);
        assert_eq!(h4.memory_level, HostHealthLevel::Critical);
        assert_eq!(h4.memory_level_since, 361_000);
        assert_eq!(h4.history.as_ref().map(Vec::len), Some(3));
    }

    #[test]
    fn prunes_history_beyond_six_hours_and_120_samples() {
        let mon = HostHealthMonitor::new();
        mon.seed_baseline(proc_sample(0, 0, 8, 32));

        let step_ms = i64::from(HEALTH_HISTORY_INTERVAL_SECS) * 1000;
        let mut idle = 0u64;
        let mut total = 0u64;
        let mut last = None;
        for i in 0..135 {
            idle += 80;
            total += 100;
            let ts = 1_000_000 + i * step_ms;
            last = Some(mon.record_bucket(proc_sample(idle, total, 8, 32), ts));
        }

        let health = last.expect("recorded samples");
        let history = health.history.expect("history present");
        assert_eq!(history.len(), MAX_HEALTH_HISTORY_SAMPLES);
        let newest = history.last().expect("newest").ts;
        let oldest = history.first().expect("oldest").ts;
        assert!(newest - oldest <= i64::from(HEALTH_HISTORY_WINDOW_SECS) * 1000);
    }
}
