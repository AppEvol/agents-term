#!/usr/bin/env bash
# Installs the pinned Rust nightly toolchain (with clippy) and cargo-fuzz binary
# used by the rust-daemon-fuzz CI job. Keep versions in step with install_deps.sh.
set -euo pipefail

RUST_FUZZ_NIGHTLY="${RUST_FUZZ_NIGHTLY:-nightly-2026-11-20}"
CARGO_FUZZ_VERSION="${CARGO_FUZZ_VERSION:-0.13.2}"

rustup toolchain install "${RUST_FUZZ_NIGHTLY}" --profile minimal --component clippy --no-self-update

installed_version=""
if command -v cargo-fuzz >/dev/null 2>&1; then
  installed_version="$(cargo-fuzz --version 2>/dev/null | awk '{print $2}' || true)"
fi

if [ "${installed_version}" != "${CARGO_FUZZ_VERSION}" ]; then
  cargo +"${RUST_FUZZ_NIGHTLY}" install cargo-fuzz --version "${CARGO_FUZZ_VERSION}" --locked --force
fi

echo "Using ${RUST_FUZZ_NIGHTLY} and $(cargo-fuzz --version)"
