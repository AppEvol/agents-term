#!/usr/bin/env bash
# Starts the zero-dependency Docker E2E VM container using the static Rust
# daemon binary and writes its metadata (including SNAPSHOT_DIR) to
# GITHUB_OUTPUT. With E2E_TRACE_DIR set, the VM's daemon records Perfetto traces
# into that folder.
set -euo pipefail

: "${GITHUB_OUTPUT:?GITHUB_OUTPUT is required}"

BINARY_PATH="${1:-dist-daemon/agentsterm-daemon-linux-x86_64}"
chmod 755 "$BINARY_PATH"
TRACE_ARGS=()
if [ -n "${E2E_TRACE_DIR:-}" ]; then
  TRACE_ARGS=(--trace-dir "$E2E_TRACE_DIR")
fi
META="$(bash e2e/docker-vm/start_vm.sh \
  --name agentsterm-ci-vm \
  --ssh-port 2222 \
  --daemon-port 7591 \
  --target vm-ubuntu-2404 \
  --binary "$BINARY_PATH" \
  "${TRACE_ARGS[@]}")"
printf '%s\n' "$META"
printf '%s\n' "$META" >> "$GITHUB_OUTPUT"
