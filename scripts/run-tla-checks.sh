#!/usr/bin/env bash
# Runs TLA+ formal verification (TLC) for specs under specs/tla/.
#
# Usage:
#   scripts/run-tla-checks.sh                                       # exhaustive model check of all specs
#   scripts/run-tla-checks.sh --ensure-jar                          # download/verify tla2tools.jar and print path
#   scripts/run-tla-checks.sh --validate-trace [--spec NAME] DIR    # validate DIR/TraceData.tla against NAME (default: TabHistorySyncTrace)
set -euo pipefail

TLA2TOOLS_VERSION="1.7.4"
TLA2TOOLS_SHA256="936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88"
TLA2TOOLS_URL="https://github.com/tlaplus/tlaplus/releases/download/v${TLA2TOOLS_VERSION}/tla2tools.jar"

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cache_dir="${TLA_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/agentsterm-tla}"
jar_path="${cache_dir}/tla2tools-${TLA2TOOLS_VERSION}.jar"

compute_sha256() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    echo "error: neither sha256sum nor shasum found on PATH" >&2
    exit 1
  fi
}

ensure_jar() {
  mkdir -p "$cache_dir"
  if [ -f "$jar_path" ]; then
    local actual
    actual="$(compute_sha256 "$jar_path")"
    if [ "$actual" = "$TLA2TOOLS_SHA256" ]; then
      return 0
    fi
    echo "warning: cached $jar_path checksum mismatch ($actual); re-downloading" >&2
    rm -f "$jar_path"
  fi
  local tmp="${jar_path}.tmp.$$"
  echo "Downloading tla2tools.jar v${TLA2TOOLS_VERSION}..." >&2
  curl -fsSL --retry 3 -o "$tmp" "$TLA2TOOLS_URL"
  local actual
  actual="$(compute_sha256 "$tmp")"
  if [ "$actual" != "$TLA2TOOLS_SHA256" ]; then
    rm -f "$tmp"
    echo "error: tla2tools.jar SHA-256 mismatch: expected $TLA2TOOLS_SHA256, got $actual" >&2
    exit 1
  fi
  mv "$tmp" "$jar_path"
}

current_metadir=""
cleanup_metadir() {
  if [ -n "${current_metadir:-}" ]; then
    rm -rf "$current_metadir"
    current_metadir=""
  fi
}
trap cleanup_metadir INT TERM EXIT

run_tlc() {
  local spec_file="$1"
  local cfg_file="$2"
  local extra_lib="${3:-}"
  current_metadir="$(mktemp -d)"
  local lib_path="${repo_root}/specs/tla"
  if [ -n "$extra_lib" ]; then
    lib_path="${extra_lib}:${lib_path}"
  fi
  local status=0
  java -XX:+UseParallelGC \
    "-DTLA-Library=${lib_path}" \
    -cp "$jar_path" \
    tlc2.TLC \
    -workers auto \
    -cleanup \
    -metadir "$current_metadir" \
    -config "$cfg_file" \
    "$spec_file" || status=$?
  cleanup_metadir
  return "$status"
}

case "${1:-}" in
  "")
    ensure_jar
    echo "Running TLC model check (single-tab deep protocol)..."
    run_tlc \
      "${repo_root}/specs/tla/TabHistorySync.tla" \
      "${repo_root}/specs/tla/TabHistorySyncSingleTab.cfg"
    echo "Running TLC model check (multi-tab interaction)..."
    run_tlc \
      "${repo_root}/specs/tla/TabHistorySync.tla" \
      "${repo_root}/specs/tla/TabHistorySyncMultiTab.cfg"
    echo "Running TLC model check (optimistic send & turn queue)..."
    run_tlc \
      "${repo_root}/specs/tla/OptimisticSendQueue.tla" \
      "${repo_root}/specs/tla/OptimisticSendQueue.cfg"
    ;;
  --ensure-jar)
    ensure_jar
    echo "$jar_path"
    ;;
  --validate-trace)
    shift
    trace_spec="TabHistorySyncTrace"
    if [ "${1:-}" = "--spec" ]; then
      if [ $# -lt 2 ]; then
        echo "usage: $0 --validate-trace [--spec TabHistorySyncTrace|OptimisticSendQueueTrace] <dir>" >&2
        exit 2
      fi
      trace_spec="$2"
      shift 2
    fi
    if [ $# -ne 1 ] || [ ! -d "$1" ]; then
      echo "usage: $0 --validate-trace [--spec TabHistorySyncTrace|OptimisticSendQueueTrace] <dir-containing-TraceData.tla>" >&2
      exit 2
    fi
    case "$trace_spec" in
      TabHistorySyncTrace|OptimisticSendQueueTrace) ;;
      *)
        echo "error: unsupported trace spec '$trace_spec'" >&2
        exit 2
        ;;
    esac
    ensure_jar
    run_tlc \
      "${repo_root}/specs/tla/${trace_spec}.tla" \
      "${repo_root}/specs/tla/${trace_spec}.cfg" \
      "$1"
    ;;
  *)
    echo "usage: $0 [--ensure-jar | --validate-trace [--spec NAME] <dir>]" >&2
    exit 2
    ;;
esac
