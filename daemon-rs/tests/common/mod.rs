//! Helpers shared by the daemon integration test files.

use std::ffi::OsString;
use std::path::PathBuf;

/// Arguments that make a test daemon record a Perfetto trace from startup.
///
/// Empty unless `AGENTSTERM_TEST_TRACE_DIR` names a folder, as it does in CI. Each test
/// gets its own subfolder, named after the test, so a trace is easy to match to its test.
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
