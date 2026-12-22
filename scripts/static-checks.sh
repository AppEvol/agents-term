#!/usr/bin/env bash
# Static checks for the whole repo. CI runs exactly this script; run it
# locally before pushing.
#
#   scripts/static-checks.sh                 check everything, exit non-zero on findings
#   scripts/static-checks.sh --fix           apply the automatic fixes (formatting,
#                                            import order, safe lint fixes) first
#   scripts/static-checks.sh --ensure-tools  download/verify cached tools only
#
# Checks:
#   Python   ruff (lint, import order, formatting), ty (type checking),
#            vulture (dead code)
#   Kotlin   ktfmt (formatting, import order, unused imports),
#            detekt (code smells, unused private code)
#   Rust     rustfmt (formatting), clippy (lints, -D warnings),
#            cargo-deny (licenses, bans, sources)
#   Arch     check_dependencies.py (Rust, Android, Python layering rules),
#            check_file_sizes.py (production file-size ratchets)
#   Docs     check_doc_links.py (links and repository paths in Markdown)
#   Shell    shellcheck
#   CI       actionlint (workflow syntax + embedded shell)
#
# Android Lint is the one static check not in here: it needs the Android SDK
# and a compiled app, so it runs as `gradle :app:lintDebug`.
#
# Tools are pinned below and downloaded into a cache directory on first use.
# Requirements: bash, curl, tar, a JDK on PATH (for ktfmt and detekt),
# cargo/rustup on PATH (for rustfmt and clippy, pinned in rust-toolchain.toml),
# and either uv or python3 with the venv module.
set -euo pipefail

RUFF_VERSION=0.17.6
TY_VERSION=1.0.0
VULTURE_VERSION=2.16
KTFMT_VERSION=0.65.1
KTFMT_SHA256=97caf2a7f78fe4d129e96b53d6df238d00540c2fc35cb930a86548ebfeb36da1
DETEKT_VERSION=1.23.8
DETEKT_SHA256=2ce2ff952e150baf28a29cda70a363b0340b3e81a55f43e51ec5edffc3d066c1
SHELLCHECK_VERSION=0.11.0
SHELLCHECK_SHA256_LINUX_X86_64=8c3be12b05d5c177a04c29e3c78ce89ac86f1595681cab149b65b97c4e227198
SHELLCHECK_SHA256_LINUX_AARCH64=12b331c1d2db6b9eb13cfca64306b1b157a86eb69db83023e261eaa7e7c14588
SHELLCHECK_SHA256_DARWIN_X86_64=3c89db4edcab7cf1c27bff178882e0f6f27f7afdf54e859fa041fca10febe4c6
SHELLCHECK_SHA256_DARWIN_AARCH64=56affdd8de5527894dca6dc3d7e0a99a873b0f004d7aabc30ae407d3f48b0a79
ACTIONLINT_VERSION=1.7.12
ACTIONLINT_SHA256_LINUX_AMD64=8aca8db96f1b94770f1b0d72b6dddcb1ebb8123cb3712530b08cc387b349a3d8
ACTIONLINT_SHA256_LINUX_ARM64=325e971b6ba9bfa504672e29be93c24981eeb1c07576d730e9f7c8805afff0c6
ACTIONLINT_SHA256_DARWIN_AMD64=5b44c3bc2255115c9b69e30efc0fecdf498fdb63c5d58e17084fd5f16324c644
ACTIONLINT_SHA256_DARWIN_ARM64=aba9ced2dee8d27fecca3dc7feb1a7f9a52caefa1eb46f3271ea66b6e0e6953f
CARGO_DENY_VERSION=0.22.3
CARGO_DENY_SHA256_LINUX_X86_64=f035cdae94653ba549241b4ef9e442b35649e9f7f5c1ee462381571763a9ff8c
CARGO_DENY_SHA256_LINUX_AARCH64=7058ed596d0c395c793f8b9da2a5f9c1701bcf80988bead0e3774b30fc15b68d
CARGO_DENY_SHA256_DARWIN_ARM64=be9bf38764d7b87998a27cd1897e507161bd6ac18fca12609cb292b6853ba4c9

fix=false
ensure_tools_only=false
case "${1:-}" in
  "") ;;
  --fix) fix=true ;;
  --ensure-tools) ensure_tools_only=true ;;
  *)
    echo "usage: $0 [--fix|--ensure-tools]" >&2
    exit 2
    ;;
esac

cd "$(dirname "$0")/.."
cache="${STATIC_CHECKS_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/agentsterm-static-checks}"
bin="$cache/bin"
mkdir -p "$bin"

case "$(uname -s)-$(uname -m)" in
  Linux-x86_64)
    sc_platform=linux.x86_64
    sc_sha256="$SHELLCHECK_SHA256_LINUX_X86_64"
    al_platform=linux_amd64
    al_sha256="$ACTIONLINT_SHA256_LINUX_AMD64"
    cd_target=x86_64-unknown-linux-musl
    cd_sha256="$CARGO_DENY_SHA256_LINUX_X86_64"
    ;;
  Linux-aarch64)
    sc_platform=linux.aarch64
    sc_sha256="$SHELLCHECK_SHA256_LINUX_AARCH64"
    al_platform=linux_arm64
    al_sha256="$ACTIONLINT_SHA256_LINUX_ARM64"
    cd_target=aarch64-unknown-linux-musl
    cd_sha256="$CARGO_DENY_SHA256_LINUX_AARCH64"
    ;;
  Darwin-x86_64)
    sc_platform=darwin.x86_64
    sc_sha256="$SHELLCHECK_SHA256_DARWIN_X86_64"
    al_platform=darwin_amd64
    al_sha256="$ACTIONLINT_SHA256_DARWIN_AMD64"
    cd_target=""
    cd_sha256=""
    ;;
  Darwin-arm64)
    sc_platform=darwin.aarch64
    sc_sha256="$SHELLCHECK_SHA256_DARWIN_AARCH64"
    al_platform=darwin_arm64
    al_sha256="$ACTIONLINT_SHA256_DARWIN_ARM64"
    cd_target=aarch64-apple-darwin
    cd_sha256="$CARGO_DENY_SHA256_DARWIN_ARM64"
    ;;
  *)
    echo "unsupported platform: $(uname -s)-$(uname -m)" >&2
    exit 2
    ;;
esac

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

with_cache_lock() {
  local lock_file="$cache/.lock"
  if command -v flock >/dev/null 2>&1; then
    (
      flock -x 9
      "$@"
    ) 9>"$lock_file"
  else
    "$@"
  fi
}

fetch_verified() { # fetch_verified <url> <destination> <expected_sha256>
  local url="$1"
  local dest="$2"
  local expected_sha="$3"
  local tmp="${dest}.tmp.$$"
  echo "  downloading $url" >&2
  curl -fsSL --retry 3 -o "$tmp" "$url"
  local actual_sha
  actual_sha="$(compute_sha256 "$tmp")"
  if [ "$actual_sha" != "$expected_sha" ]; then
    rm -f "$tmp"
    echo "error: SHA-256 mismatch for $url (expected $expected_sha, got $actual_sha)" >&2
    exit 1
  fi
  mv "$tmp" "$dest"
}

ensure_verified_file() { # ensure_verified_file <url> <destination> <expected_sha256>
  local url="$1"
  local dest="$2"
  local expected_sha="$3"
  if [ -f "$dest" ]; then
    local actual_sha
    actual_sha="$(compute_sha256 "$dest")"
    if [ "$actual_sha" = "$expected_sha" ]; then
      return 0
    fi
    echo "warning: cached $dest checksum mismatch ($actual_sha); re-downloading" >&2
    rm -f "$dest"
  fi
  fetch_verified "$url" "$dest" "$expected_sha"
}

# Python tools live in a private virtualenv so they never touch the daemon's
# standard-library-only runtime.
venv="$cache/venv-ruff$RUFF_VERSION-ty$TY_VERSION-vulture$VULTURE_VERSION"
ktfmt="$bin/ktfmt-$KTFMT_VERSION-with-dependencies.jar"
detekt="$bin/detekt-cli-$DETEKT_VERSION-all.jar"
shellcheck="$bin/shellcheck-$SHELLCHECK_VERSION"
actionlint="$bin/actionlint-$ACTIONLINT_VERSION"
cargo_deny="$bin/cargo-deny-$CARGO_DENY_VERSION"

ensure_tools_locked() {
  if [ ! -x "$venv/bin/ruff" ] || [ ! -x "$venv/bin/ty" ] || [ ! -x "$venv/bin/vulture" ]; then
    rm -rf "$venv"
    if command -v uv >/dev/null; then
      uv venv --quiet "$venv"
      uv pip install --quiet --python "$venv/bin/python" \
        "ruff==$RUFF_VERSION" "ty==$TY_VERSION" "vulture==$VULTURE_VERSION"
    else
      python3 -m venv "$venv"
      "$venv/bin/pip" install --quiet --disable-pip-version-check \
        "ruff==$RUFF_VERSION" "ty==$TY_VERSION" "vulture==$VULTURE_VERSION"
    fi
  fi

  ensure_verified_file \
    "https://github.com/Kotlin/ktfmt/releases/download/v$KTFMT_VERSION/ktfmt-$KTFMT_VERSION-with-dependencies.jar" \
    "$ktfmt" \
    "$KTFMT_SHA256"

  ensure_verified_file \
    "https://github.com/detekt/detekt/releases/download/v$DETEKT_VERSION/detekt-cli-$DETEKT_VERSION-all.jar" \
    "$detekt" \
    "$DETEKT_SHA256"

  if [ ! -x "$shellcheck" ]; then
    local sc_archive="$bin/shellcheck-$SHELLCHECK_VERSION.tar.xz.$$"
    local sc_stage="$bin/.extract-sc.$$"
    fetch_verified \
      "https://github.com/koalaman/shellcheck/releases/download/v$SHELLCHECK_VERSION/shellcheck-v$SHELLCHECK_VERSION.$sc_platform.tar.xz" \
      "$sc_archive" \
      "$sc_sha256"
    rm -rf "$sc_stage"
    mkdir -p "$sc_stage"
    tar -xJf "$sc_archive" -C "$sc_stage" --strip-components=1 "shellcheck-v$SHELLCHECK_VERSION/shellcheck"
    mv "$sc_stage/shellcheck" "$shellcheck"
    rm -rf "$sc_stage" "$sc_archive"
  fi

  if [ ! -x "$actionlint" ]; then
    local al_archive="$bin/actionlint-$ACTIONLINT_VERSION.tar.gz.$$"
    local al_stage="$bin/.extract-al.$$"
    fetch_verified \
      "https://github.com/rhysd/actionlint/releases/download/v$ACTIONLINT_VERSION/actionlint_${ACTIONLINT_VERSION}_$al_platform.tar.gz" \
      "$al_archive" \
      "$al_sha256"
    rm -rf "$al_stage"
    mkdir -p "$al_stage"
    tar -xzf "$al_archive" -C "$al_stage" actionlint
    mv "$al_stage/actionlint" "$actionlint"
    rm -rf "$al_stage" "$al_archive"
  fi

  if [ -n "$cd_target" ] && [ ! -x "$cargo_deny" ]; then
    local cd_archive="$bin/cargo-deny-$CARGO_DENY_VERSION.tar.gz.$$"
    local cd_stage="$bin/.extract-cd.$$"
    local cd_dir="cargo-deny-$CARGO_DENY_VERSION-$cd_target"
    fetch_verified \
      "https://github.com/EmbarkStudios/cargo-deny/releases/download/$CARGO_DENY_VERSION/${cd_dir}.tar.gz" \
      "$cd_archive" \
      "$cd_sha256"
    rm -rf "$cd_stage"
    mkdir -p "$cd_stage"
    tar -xzf "$cd_archive" -C "$cd_stage" --strip-components=1 "$cd_dir/cargo-deny"
    mv "$cd_stage/cargo-deny" "$cargo_deny"
    chmod +x "$cargo_deny"
    rm -rf "$cd_stage" "$cd_archive"
  fi
}

with_cache_lock ensure_tools_locked

if $ensure_tools_only; then
  exit 0
fi

failed=()
run() { # run <name> <command...>
  local name="$1"
  shift
  echo "==> $name"
  if ! "$@"; then
    failed+=("$name")
  fi
}

mapfile -t kotlin_src_dirs < <(
  find android -type d \( -name build -o -name .gradle \) -prune -o -type d -name src -print | LC_ALL=C sort
)
mapfile -t kotlin_scripts < <(git ls-files '*.kts' | LC_ALL=C sort)
kotlin_sources=("${kotlin_src_dirs[@]}" "${kotlin_scripts[@]}")
detekt_input="$(
  IFS=,
  printf '%s' "${kotlin_src_dirs[*]}"
)"
detekt_args=(
  --input "$detekt_input"
  --build-upon-default-config
  --config config/detekt/detekt.yml
)
mapfile -t shell_scripts < <(git ls-files '*.sh')

if $fix; then
  run "ruff check --fix" "$venv/bin/ruff" check --fix .
  run "ruff format" "$venv/bin/ruff" format .
  run "ktfmt (Kotlin formatting)" java -jar "$ktfmt" --kotlinlang-style --quiet "${kotlin_sources[@]}"
  run "cargo fmt (Rust formatting)" cargo fmt --manifest-path daemon/Cargo.toml
  run "cargo fmt (Rust fuzz formatting)" cargo fmt --manifest-path daemon/fuzz/Cargo.toml
fi

run "ruff check (Python lint, import order)" "$venv/bin/ruff" check .
run "ruff format (Python formatting)" "$venv/bin/ruff" format --check .
run "ty (Python type checking)" "$venv/bin/ty" check --error-on-warning
run "vulture (Python dead code)" "$venv/bin/vulture"
run "ktfmt (Kotlin formatting, import order)" java -jar "$ktfmt" \
  --kotlinlang-style --dry-run --set-exit-if-changed "${kotlin_sources[@]}"
run "detekt (Kotlin code smells, unused code)" java -jar "$detekt" "${detekt_args[@]}"
run "cargo fmt (Rust formatting)" cargo fmt --manifest-path daemon/Cargo.toml --check
run "cargo fmt (Rust fuzz formatting)" cargo fmt --manifest-path daemon/fuzz/Cargo.toml --check
run "cargo clippy (Rust lints, default features)" cargo clippy --manifest-path daemon/Cargo.toml --all-targets -- -D warnings
run "cargo clippy (Rust lints, all features)" cargo clippy --manifest-path daemon/Cargo.toml --all-targets --all-features -- -D warnings
if [ -x "$cargo_deny" ]; then
  run "cargo-deny (Rust licenses, bans, sources)" "$cargo_deny" --manifest-path daemon/Cargo.toml --locked --config daemon/deny.toml check licenses bans sources
elif command -v cargo-deny >/dev/null 2>&1; then
  run "cargo-deny (Rust licenses, bans, sources)" cargo-deny --manifest-path daemon/Cargo.toml --locked --config daemon/deny.toml check licenses bans sources
else
  echo "error: cargo-deny binary unavailable for $(uname -s)-$(uname -m); install cargo-deny on PATH" >&2
  failed+=("cargo-deny (Rust licenses, bans, sources)")
fi
run "dependency rules (Rust, Android, Python)" python3 scripts/check_dependencies.py
run "unit test I/O sandbox (Kotlin, Gradle inputs)" python3 scripts/check_unit_test_io.py
run "file-size ratchets (Kotlin, Rust)" python3 scripts/check_file_sizes.py
run "doc links (Markdown)" python3 scripts/check_doc_links.py
run "shellcheck (shell scripts)" "$shellcheck" "${shell_scripts[@]}"
run "actionlint (GitHub workflows)" "$actionlint" -shellcheck "$shellcheck"

echo
if [ ${#failed[@]} -gt 0 ]; then
  echo "Static checks FAILED:"
  printf '  - %s\n' "${failed[@]}"
  echo "Formatting and import-order findings can be fixed with: scripts/static-checks.sh --fix"
  exit 1
fi
echo "All static checks passed."
