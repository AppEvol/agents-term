#!/usr/bin/env bash
# Runs Anneal formal verification (Lean 4 proofs over Rust MIR) for specs/anneal/.
#
# Usage:
#   scripts/run-anneal-checks.sh                     # verify all units in specs/anneal/batch.json
#   scripts/run-anneal-checks.sh --ensure-tools      # install/verify pinned cargo-anneal + toolchain
#   scripts/run-anneal-checks.sh --unit <id>         # verify a single unit (repeatable)
#   scripts/run-anneal-checks.sh --jobs <N>          # override --batch-jobs concurrency (default: 2)
set -euo pipefail

CARGO_ANNEAL_VERSION="0.2.0-alpha.16"
ANNEAL_UNSTABLE_ALLOW="mir_ast,mir_semantics"

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
batch_manifest="${repo_root}/specs/anneal/batch.json"
olean_cache_dir="${ANNEAL_OLEAN_CACHE_DIR:-${XDG_CACHE_HOME:-$HOME/.cache}/agentsterm-anneal-olean}"
batch_jobs="${ANNEAL_BATCH_JOBS:-2}"

usage() {
  cat >&2 <<'EOF'
Usage: scripts/run-anneal-checks.sh [OPTIONS]

Options:
  --ensure-tools     Install/verify pinned cargo-anneal and its omnibus toolchain, then exit
  --unit <id>        Verify only the named unit from specs/anneal/batch.json (repeatable)
  --jobs <N>         Maximum concurrent units inside cargo-anneal --batch (default: 2)
  -h, --help         Show this help message
EOF
}

installed_cargo_anneal_version() {
  if command -v cargo-anneal >/dev/null 2>&1; then
    cargo-anneal --version 2>/dev/null | awk '{print $2}' || true
  fi
}

ensure_tools() {
  local installed
  installed="$(installed_cargo_anneal_version)"
  if [ "$installed" != "$CARGO_ANNEAL_VERSION" ]; then
    if ! command -v cargo >/dev/null 2>&1; then
      echo "error: cargo not found on PATH (install Rust via rustup / install_deps.sh)" >&2
      exit 1
    fi
    echo "Installing cargo-anneal ${CARGO_ANNEAL_VERSION} (found: ${installed:-none})..." >&2
    # Run outside repo_root so rust-toolchain.toml does not force musl target downloads
    # when installing a host-only CLI binary; callers may pin RUSTUP_TOOLCHAIN explicitly.
    (
      cd "${TMPDIR:-/tmp}"
      cargo install cargo-anneal --version "$CARGO_ANNEAL_VERSION" --locked --force
    )
  fi

  echo "Ensuring Anneal omnibus toolchain for cargo-anneal ${CARGO_ANNEAL_VERSION}..." >&2
  cargo-anneal setup --clear-old </dev/null
}

ensure_only=false
selected_units=()

while [ $# -gt 0 ]; do
  case "$1" in
    --ensure-tools)
      ensure_only=true
      shift
      ;;
    --unit)
      if [ $# -lt 2 ] || [ -z "$2" ]; then
        echo "error: --unit requires a non-empty unit id" >&2
        usage
        exit 2
      fi
      selected_units+=("$2")
      shift 2
      ;;
    --jobs)
      if [ $# -lt 2 ] || ! [[ "$2" =~ ^[1-9][0-9]*$ ]]; then
        echo "error: --jobs requires a positive integer" >&2
        usage
        exit 2
      fi
      batch_jobs="$2"
      shift 2
      ;;
    -h | --help)
      usage
      exit 0
      ;;
    *)
      echo "error: unknown option: $1" >&2
      usage
      exit 2
      ;;
  esac
done

ensure_tools

if $ensure_only; then
  echo "Using $(cargo-anneal --version)"
  exit 0
fi

if ! command -v python3 >/dev/null 2>&1; then
  echo "error: python3 is required to prepare the Anneal batch manifest" >&2
  exit 1
fi

if [ ! -f "$batch_manifest" ]; then
  echo "error: missing batch manifest: $batch_manifest" >&2
  exit 1
fi

tmp_dir="$(mktemp -d "${TMPDIR:-/tmp}/agentsterm-anneal-XXXXXX")"
cleanup() {
  rm -rf "$tmp_dir"
}
trap cleanup INT TERM EXIT

mkdir -p "$olean_cache_dir"
receipt_dir="${tmp_dir}/receipts"
mkdir -p "$receipt_dir"
run_manifest="${tmp_dir}/batch.json"
unit_ids_file="${tmp_dir}/units.txt"

python3 - "$batch_manifest" "$run_manifest" "$receipt_dir" "$unit_ids_file" "${selected_units[@]+"${selected_units[@]}"}" <<'PY'
import json
import sys
from pathlib import Path

src_manifest = Path(sys.argv[1]).resolve()
dst_manifest = Path(sys.argv[2])
receipt_dir = Path(sys.argv[3]).resolve()
unit_ids_file = Path(sys.argv[4])
requested_ids = sys.argv[5:]

data = json.loads(src_manifest.read_text(encoding="utf-8"))
if data.get("schema_version") != 1 or not isinstance(data.get("units"), list):
    raise SystemExit(f"error: invalid Anneal batch manifest schema in {src_manifest}")

units = data["units"]
by_id = {u["id"]: u for u in units}
if requested_ids:
    unknown = [uid for uid in requested_ids if uid not in by_id]
    if unknown:
        valid = ", ".join(by_id.keys())
        raise SystemExit(f"error: unknown Anneal unit(s): {', '.join(unknown)} (valid: {valid})")
    seen = set()
    chosen = []
    for uid in requested_ids:
        if uid not in seen:
            seen.add(uid)
            chosen.append(by_id[uid])
else:
    chosen = units

if not chosen:
    raise SystemExit(f"error: no units selected from {src_manifest}")

out_units = []
for unit in chosen:
    uid = unit["id"]
    req_path = (src_manifest.parent / unit["request"]).resolve()
    if not req_path.is_file():
        raise SystemExit(f"error: missing request file for unit '{uid}': {req_path}")
    out_units.append(
        {
            "id": uid,
            "request": str(req_path),
            "receipt_out": str(receipt_dir / f"{uid}.receipt.json"),
        }
    )

dst_manifest.write_text(
    json.dumps({"schema_version": 1, "units": out_units}, indent=2) + "\n",
    encoding="utf-8",
)
unit_ids_file.write_text("\n".join(u["id"] for u in out_units) + "\n", encoding="utf-8")
PY

echo "Running Anneal verification batch (jobs=${batch_jobs})..."
cargo-anneal verify \
  --batch "$run_manifest" \
  --batch-jobs "$batch_jobs" \
  --olean-cache-dir "$olean_cache_dir"

echo "Auditing Receipt Schema v3 outputs..."
while IFS= read -r unit_id; do
  [ -n "$unit_id" ] || continue
  receipt_path="${receipt_dir}/${unit_id}.receipt.json"
  if [ ! -f "$receipt_path" ]; then
    echo "error: missing receipt for unit '${unit_id}': ${receipt_path}" >&2
    exit 1
  fi
  echo "=== Inspecting receipt: ${unit_id} ==="
  cargo-anneal inspect "$receipt_path" \
    --require-untainted \
    --require-containment \
    --allow-anneal-unstable="$ANNEAL_UNSTABLE_ALLOW"
done <"$unit_ids_file"

echo "All Anneal verification units passed untainted audit."
