//! Helpers shared by the daemon integration test files.

use std::ffi::OsString;
use std::os::unix::fs::PermissionsExt;
use std::path::{Path, PathBuf};

/// Arguments that make a test daemon record a Perfetto trace from startup.
///
/// Empty unless `AGENTSTERM_TEST_TRACE_DIR` names a folder, as it does in CI. Each test
/// gets its own subfolder, named after the test, so a trace is easy to match to its test.
// Not every integration test binary records traces (for example, resource_leak_soak skips
// `--trace-dir` so in-memory Perfetto buffers do not skew VmRSS measurements).
#[allow(dead_code)]
pub fn trace_args() -> Vec<OsString> {
    let Some(base) = std::env::var_os("AGENTSTERM_TEST_TRACE_DIR").filter(|v| !v.is_empty()) else {
        return Vec::new();
    };
    let test = std::thread::current()
        .name()
        .unwrap_or("unnamed")
        .replace("::", ".");
    vec!["--trace-dir".into(), PathBuf::from(base).join(test).into()]
}

/// Gives a test daemon's home a `gh` that reports "not signed in", unless the test has put its
/// own there. `~/.local/bin` comes before the system folders in the daemon's `PATH`.
///
/// Without it the daemon runs the host's `gh auth token` with the temporary home, which on some
/// machines waits a long time for a credential store and holds up `/api/info` and snapshots.
pub fn stub_gh(home: &Path) {
    let gh = home.join(".local/bin/gh");
    if gh.exists() {
        return;
    }
    std::fs::create_dir_all(gh.parent().unwrap()).unwrap();
    std::fs::write(&gh, "#!/bin/sh\nexit 1\n").unwrap();
    std::fs::set_permissions(&gh, std::fs::Permissions::from_mode(0o755)).unwrap();
}
