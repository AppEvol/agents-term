#!/usr/bin/env bash
# Dumps the tail of the CI Docker VM container logs, removes the container,
# and cleans up its temporary snapshot directory if set. With E2E_TRACE_DIR set,
# it first copies the daemon's Perfetto traces out of the container.
set -euo pipefail

CONTAINER_NAME="${CONTAINER_NAME:-agentsterm-ci-vm}"
docker logs "$CONTAINER_NAME" 2>&1 | tail -n 50 || true
if [ -n "${E2E_TRACE_DIR:-}" ]; then
  bash e2e/docker-vm/collect_traces.sh "$CONTAINER_NAME" "$E2E_TRACE_DIR" || true
fi
docker rm -f "$CONTAINER_NAME" || true
if [ -n "${SNAPSHOT_DIR:-}" ]; then
  rm -rf "$SNAPSHOT_DIR"
fi
