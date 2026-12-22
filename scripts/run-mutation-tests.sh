#!/usr/bin/env bash
# Targeted Rust mutation testing for the AgentsTerm daemon via cargo-mutants.
#
# Usage:
#   scripts/run-mutation-tests.sh [--profile security|parsers|queue-sync|all] [--list] [--jobs N] [--out-dir DIR]
#   scripts/run-mutation-tests.sh --ensure-tool
#
# Profiles target pure / high-risk daemon modules with fast `--lib` unit tests:
#   security    src/server/auth.rs, src/update/verify.rs
#   parsers     src/runner/stream.rs, src/runner/prompt.rs, src/content/skills.rs, src/content/replies.rs, src/protocol/http.rs
#   queue-sync  src/runner/queue.rs, src/runner/control.rs, src/store/tab_messages.rs
#   all         union of security, parsers, and queue-sync
set -euo pipefail

CARGO_MUTANTS_VERSION="27.1.0"
CARGO_MUTANTS_SHA256_LINUX_X86_64="dfe6dc37d0342c891d2829b5a695aa57c2d0edecef7e7d0399a30cc6e206411e"
CARGO_MUTANTS_SHA256_DARWIN_X86_64="7109a9e9673fe0b977f622e6f32383b6d1cbbf3fbb63b7c30db3267462c74670"

repo_root="$(cd "$(dirname "$0")/.." && pwd)"
cache_dir="${CARGO_MUTANTS_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/agentsterm-cargo-mutants}"
bin_path="${cache_dir}/bin/cargo-mutants-${CARGO_MUTANTS_VERSION}"

profile="security"
list_only=false
ensure_only=false
jobs=""
out_dir="${repo_root}/daemon"
extra_args=()

while [ $# -gt 0 ]; do
  case "$1" in
    --profile)
      if [ $# -lt 2 ]; then
        echo "error: --profile requires a value (security|parsers|queue-sync|all)" >&2
        exit 2
      fi
      profile="$2"
      shift 2
      ;;
    --list)
      list_only=true
      shift
      ;;
    --ensure-tool)
      ensure_only=true
      shift
      ;;
    --jobs|-j)
      if [ $# -lt 2 ]; then
        echo "error: $1 requires a numeric value" >&2
        exit 2
      fi
      jobs="$2"
      shift 2
      ;;
    --out-dir)
      if [ $# -lt 2 ]; then
        echo "error: --out-dir requires a path" >&2
        exit 2
      fi
      out_dir="$2"
      shift 2
      ;;
    --)
      shift
      extra_args+=("$@")
      break
      ;;
    -h|--help)
      sed -n '2,12p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    *)
      echo "error: unknown option '$1'" >&2
      exit 2
      ;;
  esac
done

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

ensure_tool() {
  if [ -x "$bin_path" ]; then
    return 0
  fi
  mkdir -p "$(dirname "$bin_path")"
  local target="" expected_sha=""
  case "$(uname -s)-$(uname -m)" in
    Linux-x86_64)
      target="x86_64-unknown-linux-gnu"
      expected_sha="$CARGO_MUTANTS_SHA256_LINUX_X86_64"
      ;;
    Darwin-x86_64)
      target="x86_64-apple-darwin"
      expected_sha="$CARGO_MUTANTS_SHA256_DARWIN_X86_64"
      ;;
  esac

  if [ -n "$target" ]; then
    local url="https://github.com/sourcefrog/cargo-mutants/releases/download/v${CARGO_MUTANTS_VERSION}/cargo-mutants-${target}.tar.gz"
    (
      tmp_dir="$(mktemp -d)"
      trap 'rm -rf "$tmp_dir"' EXIT
      archive="${tmp_dir}/cargo-mutants.tar.gz"
      echo "Downloading cargo-mutants v${CARGO_MUTANTS_VERSION} (${target})..." >&2
      curl -fsSL --retry 3 -o "$archive" "$url"
      actual_sha="$(compute_sha256 "$archive")"
      if [ "$actual_sha" != "$expected_sha" ]; then
        echo "error: cargo-mutants SHA-256 mismatch: expected ${expected_sha}, got ${actual_sha}" >&2
        exit 1
      fi
      tar -xzf "$archive" -C "$tmp_dir"
      extracted="$(find "$tmp_dir" -type f -name cargo-mutants | head -n 1)"
      if [ -z "$extracted" ]; then
        echo "error: cargo-mutants binary not found inside archive" >&2
        exit 1
      fi
      mv "$extracted" "$bin_path"
      chmod +x "$bin_path"
    )
  else
    echo "Installing cargo-mutants v${CARGO_MUTANTS_VERSION} from crates.io..." >&2
    local install_root="${cache_dir}/cargo-root-${CARGO_MUTANTS_VERSION}"
    cargo install --locked cargo-mutants --version "$CARGO_MUTANTS_VERSION" --root "$install_root"
    cp "${install_root}/bin/cargo-mutants" "$bin_path"
    chmod +x "$bin_path"
  fi
}

ensure_tool
if [ "$ensure_only" = true ]; then
  echo "$bin_path"
  exit 0
fi

files=()
case "$profile" in
  security)
    files=(
      "src/server/auth.rs"
      "src/update/verify.rs"
    )
    ;;
  parsers)
    files=(
      "src/runner/stream.rs"
      "src/runner/prompt.rs"
      "src/content/skills.rs"
      "src/content/replies.rs"
      "src/protocol/http.rs"
    )
    ;;
  queue-sync)
    files=(
      "src/runner/queue.rs"
      "src/runner/control.rs"
      "src/store/tab_messages.rs"
    )
    ;;
  all)
    files=(
      "src/server/auth.rs"
      "src/update/verify.rs"
      "src/runner/stream.rs"
      "src/runner/prompt.rs"
      "src/content/skills.rs"
      "src/content/replies.rs"
      "src/protocol/http.rs"
      "src/runner/queue.rs"
      "src/runner/control.rs"
      "src/store/tab_messages.rs"
    )
    ;;
  *)
    echo "error: unknown profile '$profile' (expected security|parsers|queue-sync|all)" >&2
    exit 2
    ;;
esac

cmd=(
  "$bin_path" "mutants"
  "--dir" "${repo_root}/daemon"
  "--config" "${repo_root}/daemon/.config/mutants.toml"
)
for f in "${files[@]}"; do
  cmd+=("--file" "$f")
done

if [ "$list_only" = true ]; then
  cmd+=("--list")
  exec "${cmd[@]}"
fi

mkdir -p "$(dirname "$out_dir")"
cmd+=("--output" "$out_dir")
if [ -n "$jobs" ]; then
  cmd+=("--jobs" "$jobs")
fi
if [ "${#extra_args[@]}" -gt 0 ]; then
  cmd+=("${extra_args[@]}")
fi

# daemon/build.rs and daemon/src/sys/config.rs read sibling repo-root files (../VERSION,
# ../rust-toolchain.toml, ../docs/*, ../infra/release/build_daemon.py). Stage a temporary
# TMPDIR containing symlinks to those sibling paths so cargo-mutants' isolated copy of
# daemon/ resolves ../ paths cleanly without copying the entire repository.
staging_tmp="$(mktemp -d)"
trap 'rm -rf "${staging_tmp:-}"' INT TERM EXIT
for sibling in VERSION rust-toolchain.toml docs infra contracts android scripts daemon; do
  if [ -e "${repo_root}/${sibling}" ]; then
    ln -s "${repo_root}/${sibling}" "${staging_tmp}/${sibling}"
  fi
done

echo "Running cargo-mutants profile='${profile}' (${#files[@]} file(s))..."
status=0
TMPDIR="$staging_tmp" "${cmd[@]}" || status=$?

count_lines() {
  if [ -f "$1" ]; then
    awk 'NF { c++ } END { print c + 0 }' "$1"
  else
    echo 0
  fi
}

report_dir="$out_dir"
if [ -d "${out_dir}/mutants.out" ]; then
  report_dir="${out_dir}/mutants.out"
fi

caught="$(count_lines "${report_dir}/caught.txt")"
missed="$(count_lines "${report_dir}/missed.txt")"
timeout="$(count_lines "${report_dir}/timeout.txt")"
unviable="$(count_lines "${report_dir}/unviable.txt")"
tested=$((caught + missed + timeout))

summary=$(
  cat <<EOF
## Rust Mutation Testing (\`profile=${profile}\`)

- **Caught:** ${caught}
- **Missed:** ${missed}
- **Timeout:** ${timeout}
- **Unviable:** ${unviable}
- **Tested (viable):** ${tested}
EOF
)
echo ""
echo "$summary"

if [ -n "${GITHUB_STEP_SUMMARY:-}" ]; then
  {
    echo "$summary"
    if [ "$missed" -gt 0 ] && [ -f "${report_dir}/missed.txt" ]; then
      echo ""
      echo "### Surviving (missed) mutants"
      echo '```text'
      head -n 50 "${report_dir}/missed.txt"
      echo '```'
    fi
  } >> "$GITHUB_STEP_SUMMARY"
fi

exit "$status"
