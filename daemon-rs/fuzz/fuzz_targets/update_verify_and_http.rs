#![no_main]

use libfuzzer_sys::fuzz_target;

fuzz_target!(|data: &[u8]| {
    agentsterm_daemon::fuzz_targets::fuzz_update_verify_and_http(data);
});
