//! Server capability probing, caching, and `/api/info` / WS `snapshot` assembly.

use std::path::Path;
use std::sync::Mutex;
use std::time::{Duration, Instant};

use crate::content::artifacts::{
    gist_publish_available, ARTIFACT_MIME_TYPE, MAX_ARTIFACTS_PER_TAB, MAX_ARTIFACT_BYTES,
};
use crate::content::attachments::{
    supported_mime_types, MAX_ATTACHMENTS_PER_MESSAGE, MAX_ATTACHMENT_BYTES,
};
use crate::content::skills::{MAX_SKILLS_PER_MESSAGE, MAX_SKILL_INSTRUCTION_BYTES};
use crate::harnesses::models::get_cached_agent_models;
use crate::protocol::{
    AgentKind, ArtifactCapabilities, AttachmentLimits, AvailableAgentInfo, PtyCapabilities,
    RemindersCapabilities, ServerInfo, SkillsCapabilities,
};
use crate::pty::{PTY_BUFFER_BYTES, PTY_MAX_COLS, PTY_MAX_ROWS, PTY_PROTOCOL_VERSION};
use crate::reminders::media::{MAX_MEDIA_PER_NOTE, MAX_NOTE_HTML_BYTES, MAX_NOTE_IMAGE_BYTES};
use crate::reminders::store::MAX_NOTES;
use crate::sys::config::{
    daemon_commit, default_system_prompt, detect_tailscale_ip, enriched_path, home_dir, hostname,
    is_executable_file, is_valid_binary_name, is_wildcard_host, resolve_system_binary, ProbeEnvKey,
    BUILD_HASH, PROTOCOL_VERSION, SERVER_INFO_CACHE_TTL, SERVER_VERSION,
};
use crate::sys::trace;
use crate::sys::util::lock_or_recover;

pub struct AgentSpec {
    pub kind: &'static str,
    pub name: &'static str,
    pub label: &'static str,
    pub description: &'static str,
    pub binary: &'static str,
    pub install_command: Option<&'static str>,
}

/// The shell agent; coding-agent harnesses come from [`crate::harnesses`].
const SHELL_SPEC: AgentSpec = AgentSpec {
    kind: AgentKind::SHELL,
    name: "Shell",
    label: "Shell",
    description: "Persistent bash (keeps directory, env vars, and stdin)",
    binary: "bash",
    install_command: None,
};

/// Every agent the app can open, harnesses first and the shell last.
pub fn agent_specs() -> Vec<AgentSpec> {
    crate::harnesses::all()
        .iter()
        .map(|h| AgentSpec {
            kind: h.kind(),
            name: h.name(),
            label: h.label(),
            description: h.description(),
            binary: h.binary(),
            install_command: Some(h.install_spec().display_command),
        })
        .chain(std::iter::once(SHELL_SPEC))
        .collect()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct ResolvedAgentBinary {
    pub kind: &'static str,
    pub name: &'static str,
    pub label: &'static str,
    pub description: &'static str,
    pub binary: &'static str,
    pub binary_path: Option<String>,
    pub install_command: Option<&'static str>,
}

pub fn probe_agent_binaries() -> Vec<ResolvedAgentBinary> {
    let search_path = enriched_path();
    let dirs: Vec<&Path> = search_path.split(':').map(Path::new).collect();
    let resolve_in = |binary: &str| -> Option<String> {
        if !is_valid_binary_name(binary) {
            return None;
        }
        for d in &dirs {
            let candidate = d.join(binary);
            if is_executable_file(&candidate) {
                return Some(candidate.to_string_lossy().to_string());
            }
        }
        None
    };
    agent_specs()
        .into_iter()
        .map(|spec| {
            let (binary, binary_path) = if spec.kind == AgentKind::SHELL {
                if let Some(p) = resolve_system_binary(spec.binary) {
                    (spec.binary, Some(p))
                } else if let Some(p) = resolve_system_binary("sh") {
                    ("sh", Some(p))
                } else {
                    (spec.binary, None)
                }
            } else {
                (spec.binary, resolve_in(spec.binary))
            };
            ResolvedAgentBinary {
                kind: spec.kind,
                name: spec.name,
                label: spec.label,
                description: spec.description,
                binary,
                binary_path,
                install_command: spec.install_command,
            }
        })
        .collect()
}

fn available_agents_from_binaries(binaries: &[ResolvedAgentBinary]) -> Vec<AvailableAgentInfo> {
    binaries
        .iter()
        .map(|spec| {
            let available = spec.binary_path.is_some();
            let discovered = if available {
                get_cached_agent_models(spec.kind)
            } else {
                crate::harnesses::ModelList::default()
            };
            AvailableAgentInfo {
                agent_type: AgentKind::from(spec.kind),
                name: spec.name.to_string(),
                label: spec.label.to_string(),
                description: spec.description.to_string(),
                binary: spec.binary.to_string(),
                available,
                binary_path: spec.binary_path.clone(),
                install_command: spec.install_command.map(str::to_string),
                default_model: discovered.default_model,
                models: discovered.models,
            }
        })
        .collect()
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct CachedServerProbes {
    pub tailscale_ip: Option<String>,
    pub agent_binaries: Vec<ResolvedAgentBinary>,
    pub gist_publish_available: bool,
}

struct CachedProbesEntry {
    fetched_at: Instant,
    env_key: ProbeEnvKey,
    probes: CachedServerProbes,
}

#[derive(Default)]
struct ProbeCacheInner {
    generation: u64,
    entry: Option<CachedProbesEntry>,
}

/// Short-TTL per-daemon cache for the host/subprocess capability probes used by
/// `GET /api/info` and the WebSocket `snapshot` event.
///
/// Keyed by `(PATH, HOME, AGENTSTERM_HOME)` so environment changes bust the cache immediately.
pub struct ServerInfoProbeCache {
    ttl: Duration,
    inner: Mutex<ProbeCacheInner>,
    probe_lock: Mutex<()>,
}

impl Default for ServerInfoProbeCache {
    fn default() -> Self {
        Self::new(SERVER_INFO_CACHE_TTL)
    }
}

impl ServerInfoProbeCache {
    pub fn new(ttl: Duration) -> Self {
        Self {
            ttl,
            inner: Mutex::new(ProbeCacheInner::default()),
            probe_lock: Mutex::new(()),
        }
    }

    /// Returns cached probes if present, within TTL, and matching the current environment.
    pub fn get_fresh(&self) -> Option<CachedServerProbes> {
        let env_key = ProbeEnvKey::current();
        self.get_fresh_for(&env_key)
    }

    fn get_fresh_for(&self, env_key: &ProbeEnvKey) -> Option<CachedServerProbes> {
        let guard = lock_or_recover(&self.inner);
        guard.entry.as_ref().and_then(|cached| {
            if cached.fetched_at.elapsed() < self.ttl && cached.env_key == *env_key {
                Some(cached.probes.clone())
            } else {
                None
            }
        })
    }

    /// Clears any cached probes and bumps the generation so an in-flight probe cannot overwrite
    /// the invalidation with stale results.
    pub fn invalidate(&self) {
        let mut guard = lock_or_recover(&self.inner);
        guard.generation += 1;
        guard.entry = None;
    }

    /// Returns fresh cached probes, or probes the host once (coalescing concurrent callers).
    pub fn get_or_probe(&self) -> CachedServerProbes {
        self.get_or_probe_with(|| {
            let _span = trace::span("server_info.probe");
            CachedServerProbes {
                tailscale_ip: detect_tailscale_ip(false),
                agent_binaries: probe_agent_binaries(),
                gist_publish_available: gist_publish_available(false),
            }
        })
    }

    /// Re-probes agent binaries immediately without waiting for the cache TTL. Reuses cached
    /// tailscale/gist probes when still fresh, or runs a full probe if the cache is cold.
    pub fn refresh_agent_binaries(&self) -> CachedServerProbes {
        self.refresh_agent_binaries_with(ProbeEnvKey::current(), probe_agent_binaries, || {
            CachedServerProbes {
                tailscale_ip: detect_tailscale_ip(false),
                agent_binaries: probe_agent_binaries(),
                gist_publish_available: gist_publish_available(false),
            }
        })
    }

    fn refresh_agent_binaries_with(
        &self,
        env_key: ProbeEnvKey,
        probe_agents: impl FnOnce() -> Vec<ResolvedAgentBinary>,
        full_probe: impl FnOnce() -> CachedServerProbes,
    ) -> CachedServerProbes {
        let _probe_guard = lock_or_recover(&self.probe_lock);
        let existing = self.get_fresh_for(&env_key);
        if let Some(mut cached) = existing {
            let generation = lock_or_recover(&self.inner).generation;
            let _span = trace::span("server_info.refresh_agents");
            cached.agent_binaries = probe_agents();
            let mut guard = lock_or_recover(&self.inner);
            if guard.generation == generation {
                guard.entry = Some(CachedProbesEntry {
                    fetched_at: Instant::now(),
                    env_key,
                    probes: cached.clone(),
                });
            }
            return cached;
        }
        let generation = lock_or_recover(&self.inner).generation;
        let probes = full_probe();
        let mut guard = lock_or_recover(&self.inner);
        if guard.generation == generation {
            guard.entry = Some(CachedProbesEntry {
                fetched_at: Instant::now(),
                env_key,
                probes: probes.clone(),
            });
        }
        probes
    }

    pub fn get_or_probe_with(
        &self,
        probe: impl FnOnce() -> CachedServerProbes,
    ) -> CachedServerProbes {
        self.get_or_probe_for(ProbeEnvKey::current(), probe)
    }

    fn get_or_probe_for(
        &self,
        env_key: ProbeEnvKey,
        probe: impl FnOnce() -> CachedServerProbes,
    ) -> CachedServerProbes {
        if let Some(cached) = self.get_fresh_for(&env_key) {
            return cached;
        }
        let _probe_guard = lock_or_recover(&self.probe_lock);
        if let Some(cached) = self.get_fresh_for(&env_key) {
            return cached;
        }
        let generation = lock_or_recover(&self.inner).generation;
        let probes = probe();
        let mut guard = lock_or_recover(&self.inner);
        if guard.generation == generation {
            guard.entry = Some(CachedProbesEntry {
                fetched_at: Instant::now(),
                env_key,
                probes: probes.clone(),
            });
        }
        probes
    }
}

pub fn build_server_info_with_probes(
    bind_host: Option<&str>,
    probes: &CachedServerProbes,
) -> ServerInfo {
    let tailscale_ip = probes.tailscale_ip.clone().or_else(|| {
        bind_host
            .filter(|h| !h.is_empty() && !is_wildcard_host(h))
            .map(str::to_string)
    });
    let commit = daemon_commit();
    ServerInfo {
        version: SERVER_VERSION.to_string(),
        protocol_version: PROTOCOL_VERSION,
        commit,
        build_hash: BUILD_HASH.to_string(),
        runtime: "rust".to_string(),
        hostname: hostname(),
        tailscale_ip,
        default_cwd: home_dir().to_string_lossy().into_owned(),
        default_system_prompt: default_system_prompt(false),
        default_system_prompt_full_access: default_system_prompt(true),
        agents: available_agents_from_binaries(&probes.agent_binaries),
        attachments: AttachmentLimits {
            max_bytes: MAX_ATTACHMENT_BYTES as u64,
            max_per_message: MAX_ATTACHMENTS_PER_MESSAGE,
            mime_types: supported_mime_types()
                .into_iter()
                .map(str::to_string)
                .collect(),
            allow_any_file: true,
        },
        artifacts: ArtifactCapabilities {
            max_bytes: MAX_ARTIFACT_BYTES as u64,
            max_per_tab: MAX_ARTIFACTS_PER_TAB,
            mime_types: vec![ARTIFACT_MIME_TYPE.to_string()],
            gist_publish_available: probes.gist_publish_available,
        },
        skills: SkillsCapabilities {
            max_per_message: MAX_SKILLS_PER_MESSAGE,
            max_instruction_bytes: MAX_SKILL_INSTRUCTION_BYTES,
        },
        pty: PtyCapabilities {
            version: PTY_PROTOCOL_VERSION,
            max_cols: PTY_MAX_COLS,
            max_rows: PTY_MAX_ROWS,
            buffer_bytes: PTY_BUFFER_BYTES,
        },
        reminders: RemindersCapabilities {
            max_notes: MAX_NOTES,
            max_media_per_note: MAX_MEDIA_PER_NOTE,
            max_image_bytes: MAX_NOTE_IMAGE_BYTES as u64,
            max_html_bytes: MAX_NOTE_HTML_BYTES as u64,
        },
        self_update: crate::update::self_update_info(),
    }
}

pub fn build_server_info(bind_host: Option<&str>) -> ServerInfo {
    let probes = CachedServerProbes {
        tailscale_ip: detect_tailscale_ip(true),
        agent_binaries: probe_agent_binaries(),
        gist_publish_available: gist_publish_available(true),
    };
    build_server_info_with_probes(bind_host, &probes)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn server_info_probe_cache_hits_expires_invalidates_and_tracks_env_key() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let cache = ServerInfoProbeCache::new(Duration::from_millis(60));
        let calls = AtomicUsize::new(0);
        let calls_ref = &calls;
        let env_a = ProbeEnvKey {
            path: "/bin:/usr/bin".to_string(),
            home: "/tmp/home-a".to_string(),
            agents_term_home: String::new(),
        };
        let env_b = ProbeEnvKey {
            path: "/custom/bin:/bin".to_string(),
            home: "/tmp/home-a".to_string(),
            agents_term_home: String::new(),
        };
        let make_probe = |ip: &str, gist: bool| {
            let ip = ip.to_string();
            move || {
                calls_ref.fetch_add(1, Ordering::SeqCst);
                CachedServerProbes {
                    tailscale_ip: Some(ip),
                    agent_binaries: Vec::new(),
                    gist_publish_available: gist,
                }
            }
        };

        let first = cache.get_or_probe_for(env_a.clone(), make_probe("100.64.0.1", false));
        assert_eq!(first.tailscale_ip.as_deref(), Some("100.64.0.1"));
        assert!(!first.gist_publish_available);
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        // Cache hit within TTL for same env key.
        let second = cache.get_or_probe_for(env_a.clone(), make_probe("100.64.0.99", true));
        assert_eq!(second, first);
        assert_eq!(calls.load(Ordering::SeqCst), 1);

        // Changing PATH busts the cache immediately.
        let env_changed = cache.get_or_probe_for(env_b.clone(), make_probe("100.64.0.2", true));
        assert_eq!(env_changed.tailscale_ip.as_deref(), Some("100.64.0.2"));
        assert!(env_changed.gist_publish_available);
        assert_eq!(calls.load(Ordering::SeqCst), 2);

        // Explicit invalidation forces re-probe.
        cache.invalidate();
        let after_inv = cache.get_or_probe_for(env_b.clone(), make_probe("100.64.0.3", false));
        assert_eq!(after_inv.tailscale_ip.as_deref(), Some("100.64.0.3"));
        assert_eq!(calls.load(Ordering::SeqCst), 3);

        // Waiting past TTL forces re-probe.
        std::thread::sleep(Duration::from_millis(80));
        let after_ttl = cache.get_or_probe_for(env_b, make_probe("100.64.0.4", true));
        assert_eq!(after_ttl.tailscale_ip.as_deref(), Some("100.64.0.4"));
        assert_eq!(calls.load(Ordering::SeqCst), 4);
    }

    #[test]
    fn server_info_probe_cache_discards_in_flight_probe_after_invalidation() {
        use std::sync::{mpsc, Arc};

        let cache = Arc::new(ServerInfoProbeCache::new(Duration::from_secs(30)));
        let env_key = ProbeEnvKey::current();
        let (entered_tx, entered_rx) = mpsc::channel();
        let (release_tx, release_rx) = mpsc::channel();

        let cache_bg = Arc::clone(&cache);
        let env_bg = env_key.clone();
        let handle = std::thread::spawn(move || {
            cache_bg.get_or_probe_for(env_bg, || {
                entered_tx.send(()).unwrap();
                release_rx.recv().unwrap();
                CachedServerProbes {
                    tailscale_ip: Some("100.64.0.10".to_string()),
                    agent_binaries: Vec::new(),
                    gist_publish_available: false,
                }
            })
        });

        entered_rx.recv().unwrap();
        cache.invalidate();
        release_tx.send(()).unwrap();
        let _ = handle.join().unwrap();

        assert!(
            cache.get_fresh_for(&env_key).is_none(),
            "in-flight probe result must not repopulate cache after invalidation"
        );
    }

    #[test]
    fn refresh_agent_binaries_updates_agents_without_rerunning_full_probe_when_warm() {
        use std::sync::atomic::{AtomicUsize, Ordering};

        let cache = ServerInfoProbeCache::new(Duration::from_secs(30));
        let env_key = ProbeEnvKey {
            path: "/usr/bin:/bin".to_string(),
            home: "/tmp/home-refresh".to_string(),
            agents_term_home: String::new(),
        };
        let full_calls = AtomicUsize::new(0);
        let agent_calls = AtomicUsize::new(0);
        let make_agent = |path: Option<&str>| {
            vec![ResolvedAgentBinary {
                kind: "claude",
                name: "Claude Code",
                label: "Claude",
                description: "Claude CLI",
                binary: "claude",
                binary_path: path.map(str::to_string),
                install_command: Some("curl -fsSL https://claude.ai/install.sh | bash"),
            }]
        };

        // Cold cache: refresh runs full probe.
        let cold = cache.refresh_agent_binaries_with(
            env_key.clone(),
            || {
                agent_calls.fetch_add(1, Ordering::SeqCst);
                make_agent(Some("/home/dev/.local/bin/claude"))
            },
            || {
                full_calls.fetch_add(1, Ordering::SeqCst);
                CachedServerProbes {
                    tailscale_ip: Some("100.64.0.7".to_string()),
                    agent_binaries: make_agent(None),
                    gist_publish_available: true,
                }
            },
        );
        assert_eq!(full_calls.load(Ordering::SeqCst), 1);
        assert_eq!(agent_calls.load(Ordering::SeqCst), 0);
        assert_eq!(cold.agent_binaries[0].binary_path, None);

        // Warm cache: refresh re-probes only agent binaries and keeps tailscale/gist probes.
        let warm = cache.refresh_agent_binaries_with(
            env_key.clone(),
            || {
                agent_calls.fetch_add(1, Ordering::SeqCst);
                make_agent(Some("/home/dev/.local/bin/claude"))
            },
            || {
                full_calls.fetch_add(1, Ordering::SeqCst);
                unreachable!("warm refresh should not re-run full probe");
            },
        );
        assert_eq!(full_calls.load(Ordering::SeqCst), 1);
        assert_eq!(agent_calls.load(Ordering::SeqCst), 1);
        assert_eq!(warm.tailscale_ip.as_deref(), Some("100.64.0.7"));
        assert!(warm.gist_publish_available);
        assert_eq!(
            warm.agent_binaries[0].binary_path.as_deref(),
            Some("/home/dev/.local/bin/claude")
        );
        assert_eq!(
            cache.get_fresh_for(&env_key).unwrap().agent_binaries[0]
                .binary_path
                .as_deref(),
            Some("/home/dev/.local/bin/claude")
        );
    }
}
