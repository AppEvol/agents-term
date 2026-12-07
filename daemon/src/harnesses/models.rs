//! Shared model-list cache and the `/api/agents/{agent}/models` entry points.
//! Each harness discovers its own models (see `crate::harnesses`).

use serde_json::Value;
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

use crate::harnesses::{self, BoxFuture, ModelList};
use crate::protocol::{AgentKind, AgentModelOption, AgentModelsResponse};
use crate::sys::log::log_warn;
use crate::sys::util::{now_ms, MutexExt};

/// Reads a harness's default model and model list from its local files (`None` = real home).
pub(crate) type DiskModelReader = fn(Option<&Path>) -> (Option<String>, Vec<AgentModelOption>);

#[derive(Clone)]
pub(crate) struct CachedModels {
    pub(crate) fetched_at: i64,
    pub(crate) default_model: Option<String>,
    pub(crate) models: Vec<AgentModelOption>,
}

fn cache() -> &'static Mutex<HashMap<String, CachedModels>> {
    static CACHE: OnceLock<Mutex<HashMap<String, CachedModels>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

pub(crate) fn cached(kind: &str) -> Option<CachedModels> {
    cache().lock().ok().and_then(|c| c.get(kind).cloned())
}

pub(crate) fn store(kind: &str, entry: CachedModels) {
    if let Ok(mut guard) = cache().lock() {
        guard.insert(kind.to_string(), entry);
    }
}

pub(crate) fn nonblank(v: Option<&Value>) -> Option<String> {
    v.and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(str::to_string)
}

pub(crate) fn read_json_safe(path: &Path) -> Option<serde_json::Map<String, Value>> {
    let raw = fs::read_to_string(path).ok()?;
    match serde_json::from_str::<Value>(&raw).ok()? {
        Value::Object(map) => Some(map),
        _ => None,
    }
}

/// How long a model list reported by a harness's CLI is reused before asking it again.
const LIVE_CACHE_TTL_MS: i64 = 5 * 60_000;
/// How long a failed CLI query falls back to the local files before the CLI is asked again.
const LIVE_RETRY_AFTER_FAILURE_MS: i64 = 60_000;
/// How long to wait for a CLI to report its models.
const LIVE_FETCH_TIMEOUT: Duration = Duration::from_secs(30);

/// Asks a harness's CLI which models the signed-in account can use.
pub(crate) type LiveModelFetch = fn() -> BoxFuture<'static, Result<ModelList, String>>;

/// A harness whose CLI reports the models the signed-in account can use. The answer is
/// cached; when the CLI cannot answer, the model list comes from the CLI's local files.
#[derive(Clone, Copy)]
pub(crate) struct LiveModelSource {
    pub(crate) kind: &'static str,
    pub(crate) fetch: LiveModelFetch,
    pub(crate) disk: DiskModelReader,
}

struct LiveEntry {
    /// Counts stored lists, so a caller can tell whether a query finished while it waited.
    generation: u64,
    expires_at: i64,
    list: ModelList,
    /// Whether `list` was reported by the CLI rather than read from its local files.
    live: bool,
}

fn live_cache() -> &'static Mutex<HashMap<&'static str, LiveEntry>> {
    static CACHE: OnceLock<Mutex<HashMap<&'static str, LiveEntry>>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(HashMap::new()))
}

/// One lock per harness, so concurrent refreshes share a single CLI query.
type RefreshLock = Arc<tokio::sync::Mutex<()>>;

fn refresh_lock(kind: &'static str) -> RefreshLock {
    static LOCKS: OnceLock<Mutex<HashMap<&'static str, RefreshLock>>> = OnceLock::new();
    LOCKS
        .get_or_init(|| Mutex::new(HashMap::new()))
        .lock_recovered()
        .entry(kind)
        .or_default()
        .clone()
}

fn disk_list(read: DiskModelReader) -> ModelList {
    let (default_model, models) = read(None);
    ModelList {
        default_model,
        models,
        fallback_model: None,
    }
}

impl LiveModelSource {
    /// The last known model list, without blocking. Starts a background query when it is
    /// stale, and reads the local files until the first query finishes.
    pub(crate) fn cached(self) -> ModelList {
        let (list, fresh) = match live_cache().lock_recovered().get(self.kind) {
            Some(e) => (Some(e.list.clone()), now_ms() < e.expires_at),
            None => (None, false),
        };
        if !fresh && refresh_lock(self.kind).try_lock().is_ok() {
            if let Ok(handle) = tokio::runtime::Handle::try_current() {
                handle.spawn(self.refresh(false));
            }
        }
        list.unwrap_or_else(|| disk_list(self.disk))
    }

    /// The model list, asking the CLI again when `force` is set or the cache is stale.
    pub(crate) async fn refresh(self, force: bool) -> ModelList {
        let seen_generation = {
            let cache = live_cache().lock_recovered();
            let entry = cache.get(self.kind);
            if let Some(e) = entry.filter(|e| !force && now_ms() < e.expires_at) {
                return e.list.clone();
            }
            entry.map(|e| e.generation)
        };
        let lock = refresh_lock(self.kind);
        let _guard = lock.lock().await;
        // A query that finished while this one waited for the lock already has the answer.
        if let Some(e) = live_cache().lock_recovered().get(self.kind) {
            if Some(e.generation) != seen_generation {
                return e.list.clone();
            }
        }
        let fetched = match tokio::time::timeout(LIVE_FETCH_TIMEOUT, (self.fetch)()).await {
            Ok(Ok(list)) if !list.models.is_empty() => Ok(list),
            Ok(Ok(_)) => Err("no models reported".to_string()),
            Ok(Err(e)) => Err(e),
            Err(_) => Err("timed out".to_string()),
        };
        let generation = seen_generation.map_or(0, |g| g + 1);
        let entry = match fetched {
            Ok(list) => LiveEntry {
                generation,
                expires_at: now_ms() + LIVE_CACHE_TTL_MS,
                list,
                live: true,
            },
            Err(e) => {
                log_warn(&format!(
                    "Listing {} models failed, using local files: {e}",
                    self.kind
                ));
                let previous = live_cache()
                    .lock_recovered()
                    .get(self.kind)
                    .filter(|e| e.live)
                    .map(|e| e.list.clone());
                LiveEntry {
                    generation,
                    expires_at: now_ms() + LIVE_RETRY_AFTER_FAILURE_MS,
                    live: previous.is_some(),
                    list: previous.unwrap_or_else(|| disk_list(self.disk)),
                }
            }
        };
        let list = entry.list.clone();
        live_cache().lock_recovered().insert(self.kind, entry);
        list
    }
}

pub fn get_cached_agent_models(agent: &str) -> ModelList {
    harnesses::get(agent)
        .map(|h| h.cached_models())
        .unwrap_or_default()
}

pub async fn get_agent_models(agent: &str, force_refresh: bool) -> AgentModelsResponse {
    let list = match harnesses::get(agent) {
        Some(h) => h.models(force_refresh).await,
        None => ModelList::default(),
    };
    AgentModelsResponse {
        agent: AgentKind::from(agent),
        default_model: list.default_model,
        models: list.models,
    }
}

pub fn warm_agent_models_cache() {
    for harness in harnesses::all() {
        let _ = harness.cached_models();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    fn option(id: &str) -> AgentModelOption {
        AgentModelOption {
            id: id.to_string(),
            name: id.to_string(),
            description: None,
            is_default: false,
        }
    }

    fn list(id: &str) -> ModelList {
        ModelList {
            default_model: Some(id.to_string()),
            models: vec![option(id)],
            fallback_model: None,
        }
    }

    fn disk(_: Option<&Path>) -> (Option<String>, Vec<AgentModelOption>) {
        (None, vec![option("from-disk")])
    }

    static SHARED_CALLS: AtomicUsize = AtomicUsize::new(0);
    fn slow_fetch() -> BoxFuture<'static, Result<ModelList, String>> {
        Box::pin(async {
            SHARED_CALLS.fetch_add(1, Ordering::SeqCst);
            tokio::time::sleep(Duration::from_millis(50)).await;
            Ok(list("live"))
        })
    }

    #[tokio::test]
    async fn concurrent_refreshes_share_one_query_and_reuse_it_until_forced() {
        let source = LiveModelSource {
            kind: "test-live-shared",
            fetch: slow_fetch,
            disk,
        };
        let results = futures_join_all((0..5).map(|_| source.refresh(false))).await;
        assert!(results.iter().all(|l| l.models[0].id == "live"));
        assert_eq!(SHARED_CALLS.load(Ordering::SeqCst), 1);

        assert_eq!(source.cached().models[0].id, "live");
        assert_eq!(source.refresh(false).await.models[0].id, "live");
        assert_eq!(SHARED_CALLS.load(Ordering::SeqCst), 1);

        source.refresh(true).await;
        assert_eq!(SHARED_CALLS.load(Ordering::SeqCst), 2);
    }

    static FLAKY_FAILS: AtomicBool = AtomicBool::new(true);
    fn flaky_fetch() -> BoxFuture<'static, Result<ModelList, String>> {
        Box::pin(async {
            if FLAKY_FAILS.load(Ordering::SeqCst) {
                Err("not signed in".to_string())
            } else {
                Ok(list("live"))
            }
        })
    }

    #[tokio::test]
    async fn failed_query_uses_local_files_then_keeps_the_last_live_list() {
        let source = LiveModelSource {
            kind: "test-live-flaky",
            fetch: flaky_fetch,
            disk,
        };
        assert_eq!(source.refresh(true).await.models[0].id, "from-disk");

        FLAKY_FAILS.store(false, Ordering::SeqCst);
        assert_eq!(source.refresh(true).await.models[0].id, "live");

        FLAKY_FAILS.store(true, Ordering::SeqCst);
        assert_eq!(source.refresh(true).await.models[0].id, "live");
        assert_eq!(source.refresh(true).await.models[0].id, "live");
    }

    async fn futures_join_all<F>(futs: impl Iterator<Item = F>) -> Vec<F::Output>
    where
        F: std::future::Future + Send + 'static,
        F::Output: Send + 'static,
    {
        let handles: Vec<_> = futs.map(tokio::spawn).collect();
        let mut out = Vec::new();
        for h in handles {
            out.push(h.await.unwrap());
        }
        out
    }
}
