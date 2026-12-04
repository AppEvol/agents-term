//! Internal test-only fault-injection hooks for crash-consistency testing.
//!
//! Under `#[cfg(not(test))]`, every hook compiles to an inline no-op so release
//! binaries (`opt-level = "s"`) pay zero code-size or runtime overhead.
//! Under `#[cfg(test)]`, rules are scoped by a filesystem path prefix so parallel
//! tests (including background writer/worker threads) never interfere with one another.

#[cfg(not(test))]
use std::io;
#[cfg(not(test))]
use std::path::Path;

#[cfg(not(test))]
#[inline(always)]
pub fn check_io(_point: &str, _path: &Path) -> io::Result<()> {
    Ok(())
}

#[cfg(not(test))]
#[inline(always)]
pub fn check_torn_write(_point: &str, _path: &Path) -> Option<(usize, bool, io::Error)> {
    None
}

#[cfg(not(test))]
#[inline(always)]
pub fn check_crash(_point: &str, _path: &Path) -> Result<(), (bool, io::Error)> {
    Ok(())
}

#[cfg(not(test))]
#[inline(always)]
pub fn check_str(_point: &str, _path: &Path) -> Result<(), String> {
    Ok(())
}

#[cfg(test)]
pub use imp::{
    arm, arm_once_after, check_crash, check_io, check_str, check_torn_write, env_lock, FailAction,
};

#[cfg(test)]
mod imp {
    use std::io;
    use std::path::{Path, PathBuf};
    use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
    use std::sync::{Arc, Mutex, OnceLock};

    pub type FailHook = Arc<dyn Fn(&Path) -> io::Result<()> + Send + Sync>;

    #[derive(Clone)]
    pub enum FailAction {
        /// Return an `io::Error` constructed from a raw POSIX errno (e.g. `libc::ENOSPC`, `libc::EIO`).
        Errno(i32),
        /// Simulate an abrupt crash (`SIGKILL`/power-loss) without running temp-file cleanup.
        CrashNoCleanup,
        /// Write only `keep_bytes` of the buffer, flush, and abort with `errno` (optionally skipping cleanup).
        TornWrite {
            keep_bytes: usize,
            skip_cleanup: bool,
            errno: i32,
        },
        /// Run a custom hook (invoked with the registry lock released so barriers/IO cannot deadlock).
        Hook(FailHook),
    }

    struct Rule {
        id: u64,
        point: &'static str,
        scope: PathBuf,
        skip_hits: usize,
        remaining_fires: Option<usize>,
        action: FailAction,
        hits: Arc<AtomicUsize>,
    }

    static NEXT_ID: AtomicU64 = AtomicU64::new(1);

    fn registry() -> &'static Mutex<Vec<Rule>> {
        static REGISTRY: OnceLock<Mutex<Vec<Rule>>> = OnceLock::new();
        REGISTRY.get_or_init(|| Mutex::new(Vec::new()))
    }

    /// RAII guard that removes its armed failpoint rule(s) on drop (including on panic).
    pub struct FailGuard {
        ids: Vec<u64>,
        hits: Vec<Arc<AtomicUsize>>,
    }

    impl FailGuard {
        /// Total number of times the guarded failpoint(s) fired.
        pub fn hits(&self) -> usize {
            self.hits.iter().map(|c| c.load(Ordering::SeqCst)).sum()
        }
    }

    impl Drop for FailGuard {
        fn drop(&mut self) {
            if let Ok(mut rules) = registry().lock() {
                rules.retain(|r| !self.ids.contains(&r.id));
            }
        }
    }

    fn arm_internal(
        point: &'static str,
        scope: impl Into<PathBuf>,
        skip_hits: usize,
        remaining_fires: Option<usize>,
        action: FailAction,
    ) -> FailGuard {
        let id = NEXT_ID.fetch_add(1, Ordering::Relaxed);
        let hits = Arc::new(AtomicUsize::new(0));
        let rule = Rule {
            id,
            point,
            scope: scope.into(),
            skip_hits,
            remaining_fires,
            action,
            hits: Arc::clone(&hits),
        };
        registry()
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push(rule);
        FailGuard {
            ids: vec![id],
            hits: vec![hits],
        }
    }

    /// Arm a failpoint that fires on every matching hit under `scope` until dropped.
    pub fn arm(point: &'static str, scope: impl Into<PathBuf>, action: FailAction) -> FailGuard {
        arm_internal(point, scope, 0, None, action)
    }

    /// Arm a one-shot failpoint that skips `skip_hits` matches and fires once on the next match.
    pub fn arm_once_after(
        point: &'static str,
        scope: impl Into<PathBuf>,
        skip_hits: usize,
        action: FailAction,
    ) -> FailGuard {
        arm_internal(point, scope, skip_hits, Some(1), action)
    }

    fn take_matching_action(point: &str, path: &Path) -> Option<FailAction> {
        let mut rules = registry().lock().unwrap_or_else(|e| e.into_inner());
        for rule in rules.iter_mut() {
            if rule.point != point || !path.starts_with(&rule.scope) {
                continue;
            }
            if rule.skip_hits > 0 {
                rule.skip_hits -= 1;
                continue;
            }
            if let Some(rem) = rule.remaining_fires.as_mut() {
                if *rem == 0 {
                    continue;
                }
                *rem -= 1;
            }
            rule.hits.fetch_add(1, Ordering::SeqCst);
            return Some(rule.action.clone());
        }
        None
    }

    pub fn check_io(point: &str, path: &Path) -> io::Result<()> {
        let Some(action) = take_matching_action(point, path) else {
            return Ok(());
        };
        match action {
            FailAction::Errno(errno) => Err(io::Error::from_raw_os_error(errno)),
            FailAction::CrashNoCleanup => {
                Err(io::Error::other(format!("simulated crash at {point}")))
            }
            FailAction::TornWrite { errno, .. } => Err(io::Error::from_raw_os_error(errno)),
            FailAction::Hook(cb) => cb(path),
        }
    }

    pub fn check_torn_write(point: &str, path: &Path) -> Option<(usize, bool, io::Error)> {
        let action = take_matching_action(point, path)?;
        match action {
            FailAction::TornWrite {
                keep_bytes,
                skip_cleanup,
                errno,
            } => Some((
                keep_bytes,
                skip_cleanup,
                io::Error::from_raw_os_error(errno),
            )),
            FailAction::Errno(errno) => Some((0, false, io::Error::from_raw_os_error(errno))),
            FailAction::CrashNoCleanup => Some((
                0,
                true,
                io::Error::other(format!("simulated crash at {point}")),
            )),
            FailAction::Hook(cb) => match cb(path) {
                Ok(()) => None,
                Err(err) => Some((0, false, err)),
            },
        }
    }

    pub fn check_crash(point: &str, path: &Path) -> Result<(), (bool, io::Error)> {
        let Some(action) = take_matching_action(point, path) else {
            return Ok(());
        };
        match action {
            FailAction::Errno(errno) => Err((false, io::Error::from_raw_os_error(errno))),
            FailAction::CrashNoCleanup => Err((
                true,
                io::Error::other(format!("simulated crash at {point}")),
            )),
            FailAction::TornWrite {
                skip_cleanup,
                errno,
                ..
            } => Err((skip_cleanup, io::Error::from_raw_os_error(errno))),
            FailAction::Hook(cb) => cb(path).map_err(|e| (false, e)),
        }
    }

    pub fn check_str(point: &str, path: &Path) -> Result<(), String> {
        check_io(point, path).map_err(|e| format!("Injected fault at {point}: {e}"))
    }

    /// Shared lock for unit tests that mutate process-wide environment variables like
    /// `AGENTSTERM_HOME` or `AGENTSTERM_DAEMON_COMMIT`.
    pub fn env_lock() -> std::sync::MutexGuard<'static, ()> {
        static ENV_LOCK: OnceLock<Mutex<()>> = OnceLock::new();
        ENV_LOCK
            .get_or_init(|| Mutex::new(()))
            .lock()
            .unwrap_or_else(|e| e.into_inner())
    }
}
