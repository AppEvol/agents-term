//! Deterministic replay of all committed seed and regression corpora under `daemon-rs/fuzz/corpus/`.
//!
//! Runs under standard stable `cargo test` in CI (`rust-daemon-build-and-test`) with no nightly
//! toolchain required, complementing the time-bounded nightly `cargo-fuzz` job (`rust-daemon-fuzz`).

use std::fs;
use std::path::PathBuf;

use agentsterm_daemon::fuzz_targets::{
    fuzz_artifacts_and_attachments, fuzz_harness_agy_turn, fuzz_harness_claude_turn,
    fuzz_harness_codex_turn, fuzz_protocol_wire, fuzz_pty_ring_and_proc, fuzz_security_boundaries,
    fuzz_stream_filters, fuzz_update_verify_and_http,
};

fn replay_corpus(target: &str, f: fn(&[u8])) {
    let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("fuzz")
        .join("corpus")
        .join(target);
    let entries = fs::read_dir(&dir)
        .unwrap_or_else(|e| panic!("missing corpus directory {}: {e}", dir.display()));
    let mut files: Vec<PathBuf> = entries
        .filter_map(|e| e.ok().map(|e| e.path()))
        .filter(|p| p.is_file())
        .collect();
    files.sort();
    assert!(
        !files.is_empty(),
        "corpus directory {} must contain at least one seed file",
        dir.display()
    );
    for path in files {
        let bytes = fs::read(&path)
            .unwrap_or_else(|e| panic!("failed to read corpus input {}: {e}", path.display()));
        f(&bytes);
    }
    // Also always exercise empty and single-byte boundary inputs.
    f(&[]);
    f(&[0]);
}

#[test]
fn replay_harness_codex_turn_corpus() {
    replay_corpus("harness_codex_turn", fuzz_harness_codex_turn);
}

#[test]
fn replay_harness_agy_turn_corpus() {
    replay_corpus("harness_agy_turn", fuzz_harness_agy_turn);
}

#[test]
fn replay_harness_claude_turn_corpus() {
    replay_corpus("harness_claude_turn", fuzz_harness_claude_turn);
}

#[test]
fn replay_stream_filters_corpus() {
    replay_corpus("stream_filters", fuzz_stream_filters);
}

#[test]
fn replay_update_verify_and_http_corpus() {
    replay_corpus("update_verify_and_http", fuzz_update_verify_and_http);
}

#[test]
fn replay_protocol_wire_corpus() {
    replay_corpus("protocol_wire", fuzz_protocol_wire);
}

#[test]
fn replay_pty_ring_and_proc_corpus() {
    replay_corpus("pty_ring_and_proc", fuzz_pty_ring_and_proc);
}

#[test]
fn replay_artifacts_and_attachments_corpus() {
    replay_corpus("artifacts_and_attachments", fuzz_artifacts_and_attachments);
}

#[test]
fn replay_security_boundaries_corpus() {
    replay_corpus("security_boundaries", fuzz_security_boundaries);
}
