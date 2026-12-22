//! Wire types for host CPU, memory and process health. Sampling is in `server/health.rs`.

use serde::{Deserialize, Serialize};

/// Health severity bucket for host CPU or memory utilization.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum HostHealthLevel {
    #[default]
    Normal,
    Elevated,
    Critical,
}

/// One historical health sample recorded on the daemon's 3-minute cadence.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostHealthSample {
    /// Epoch milliseconds when this sample was recorded.
    pub ts: i64,
    pub cpu_level: HostHealthLevel,
    pub memory_level: HostHealthLevel,
}

/// Snapshot of VM CPU and RAM health plus its rolling 6-hour 3-state history.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostHealth {
    /// Current CPU utilization percentage (0.0..=100.0).
    pub cpu_percent: f64,
    /// Logical CPU core count.
    pub cpu_cores: u32,
    /// 1-minute load average from `/proc/loadavg`.
    pub load_avg_1m: f64,
    pub cpu_level: HostHealthLevel,
    /// Epoch milliseconds when CPU entered `cpu_level`.
    pub cpu_level_since: i64,
    /// Used RAM in bytes (`MemTotal - MemAvailable`).
    pub memory_used_bytes: u64,
    /// Total RAM in bytes (`MemTotal`).
    pub memory_total_bytes: u64,
    /// Current RAM utilization percentage (0.0..=100.0).
    pub memory_percent: f64,
    pub memory_level: HostHealthLevel,
    /// Epoch milliseconds when RAM entered `memory_level`.
    pub memory_level_since: i64,
    /// Interval in seconds between recorded history buckets (180 = 3 minutes).
    pub history_interval_secs: u32,
    /// Rolling history window covered by `history` in seconds (21600 = 6 hours).
    pub history_window_secs: u32,
    /// Epoch milliseconds when this reading was taken.
    pub sampled_at: i64,
    /// Rolling 6-hour history of 3-minute health states (oldest to newest).
    /// Included on snapshot, subscribe, and when a new 3-minute bucket is recorded;
    /// omitted on unchanged live ticks so clients retain their cached history.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub history: Option<Vec<HostHealthSample>>,
}

/// Summary of a running process on the VM, returned on demand by `GET /api/system/health`.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostProcessInfo {
    pub pid: u32,
    pub name: String,
    #[serde(default)]
    pub command: String,
    /// Instantaneous CPU utilization percentage (100% = one full core).
    pub cpu_percent: f64,
    /// Resident memory in bytes (RSS).
    pub memory_bytes: u64,
    /// Share of total host RAM (0.0..=100.0).
    pub memory_percent: f64,
}

/// Detailed host health snapshot fetched on demand when tapping the drawer health summary.
#[cfg_attr(test, derive(schemars::JsonSchema))]
#[derive(Clone, Debug, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostHealthDetailsResponse {
    pub health: HostHealth,
    /// Used swap in bytes (`SwapTotal - SwapFree`).
    pub swap_used_bytes: u64,
    /// Total swap in bytes (`SwapTotal`).
    pub swap_total_bytes: u64,
    /// Used bytes on the filesystem containing `$HOME`.
    pub disk_used_bytes: u64,
    /// Bytes available to non-root processes on the filesystem containing `$HOME`.
    pub disk_available_bytes: u64,
    /// Total bytes on the filesystem containing `$HOME`.
    pub disk_total_bytes: u64,
    /// Host uptime in seconds from `/proc/uptime`.
    pub uptime_secs: u64,
    /// Top processes sorted by CPU usage (descending).
    #[serde(default)]
    pub top_cpu_processes: Vec<HostProcessInfo>,
    /// Top processes sorted by resident memory (descending).
    #[serde(default)]
    pub top_memory_processes: Vec<HostProcessInfo>,
}
