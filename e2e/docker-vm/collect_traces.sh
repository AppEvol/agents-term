#!/usr/bin/env bash
# Copy the daemon's Perfetto traces out of an E2E VM container started with
# `start_vm.sh --trace-dir`. Run it before removing the container.
#
# Usage: e2e/docker-vm/collect_traces.sh <container-name> <host-folder>
#
# The container is killed first, so no trace file is still being written. `docker cp` then
# gives the copies to the calling user; inside the container they belong to the daemon's
# user and are not readable by anyone else.
set -euo pipefail

NAME="${1:?container name}"
DEST="${2:?host folder}"

mkdir -p "$DEST"
docker kill "$NAME" >/dev/null 2>&1 || true
docker cp "$NAME:/var/tmp/agentsterm-traces/." "$DEST"
