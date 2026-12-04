#!/usr/bin/env bash
# Builds and runs all coverage-guided daemon-rs fuzz targets under pinned nightly
# Rust + libFuzzer/ASan for a bounded time budget per target.
#
# Seed corpora are copied to a scratch directory so fuzzing never dirties the
# committed corpus tree under daemon-rs/fuzz/corpus/. Crash reproducers (if any)
# are written to daemon-rs/fuzz/artifacts/<target>/ for CI upload.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
DAEMON_DIR="${REPO_ROOT}/daemon-rs"
FUZZ_DIR="${DAEMON_DIR}/fuzz"

RUST_FUZZ_NIGHTLY="${RUST_FUZZ_NIGHTLY:-nightly-2026-11-20}"
FUZZ_SECONDS_PER_TARGET="${FUZZ_SECONDS_PER_TARGET:-15}"
FUZZ_RSS_LIMIT_MB="${FUZZ_RSS_LIMIT_MB:-2048}"
FUZZ_TIMEOUT_SECS="${FUZZ_TIMEOUT_SECS:-10}"

ALL_TARGETS=(
  harness_codex_turn
  harness_agy_turn
  harness_claude_turn
  stream_filters
  update_verify_and_http
  protocol_wire
  pty_ring_and_proc
  artifacts_and_attachments
  security_boundaries
)

if [ $# -gt 0 ]; then
  TARGETS=("$@")
else
  TARGETS=("${ALL_TARGETS[@]}")
fi

echo "==> Clippy on daemon-rs/fuzz (${RUST_FUZZ_NIGHTLY})"
cargo +"${RUST_FUZZ_NIGHTLY}" clippy \
  --manifest-path "${FUZZ_DIR}/Cargo.toml" \
  --all-targets \
  -- -D warnings

echo "==> Building all fuzz targets with AddressSanitizer (${RUST_FUZZ_NIGHTLY})"
(
  cd "${DAEMON_DIR}"
  cargo +"${RUST_FUZZ_NIGHTLY}" fuzz build
)

scratch_root="$(mktemp -d)"
trap 'rm -rf "${scratch_root}"' EXIT

for target in "${TARGETS[@]}"; do
  seed_dir="${FUZZ_DIR}/corpus/${target}"
  if [ ! -d "${seed_dir}" ]; then
    echo "ERROR: missing seed corpus directory ${seed_dir}" >&2
    exit 1
  fi
  work_corpus="${scratch_root}/${target}"
  mkdir -p "${work_corpus}"
  cp -a "${seed_dir}/." "${work_corpus}/"

  echo "==> Fuzzing ${target} for ${FUZZ_SECONDS_PER_TARGET}s"
  (
    cd "${DAEMON_DIR}"
    cargo +"${RUST_FUZZ_NIGHTLY}" fuzz run "${target}" "${work_corpus}" -- \
      -max_total_time="${FUZZ_SECONDS_PER_TARGET}" \
      -rss_limit_mb="${FUZZ_RSS_LIMIT_MB}" \
      -timeout="${FUZZ_TIMEOUT_SECS}" \
      -verbosity=0 \
      -print_final_stats=1
  )
done

echo "All ${#TARGETS[@]} fuzz targets completed cleanly (${FUZZ_SECONDS_PER_TARGET}s/target)."
