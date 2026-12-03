#![no_main]

use libfuzzer_sys::fuzz_target;

fuzz_target!(|data: &[u8]| {
    agentsterm_daemon::fuzz_targets::fuzz_artifacts_and_attachments(data);
});
