#!/usr/bin/env bash
# Installs the toolchains this repository needs to build and test on a fresh
# Debian/Ubuntu VM, or checks that they are present.
#
#   sudo ./install_deps.sh                 install missing dependencies (safe to re-run)
#   sudo ./install_deps.sh --with-docker   also install Docker and add the user to
#                                          the docker group (root-equivalent access)
#   ./install_deps.sh --check              report what is missing, exit 1 if anything is;
#                                          needs no root and changes nothing
#
# What it sets up:
#   apt packages  git, curl, unzip, a C toolchain, python3 + venv, gh,
#                 JDK 21 unless one is already installed (Gradle needs
#                 JDK >= 17 to run; the app's unit tests run on Java 21),
#                 and optionally docker.io when --with-docker is passed
#   Rust          rustup stable with rustfmt, clippy and the two musl targets
#                 the daemon is released for, installed strictly as the invoking
#                 user and configured in the user's own shell profile (never
#                 symlinked into /usr/local/bin)
#   Gradle        the version CI uses, in root-owned /opt/gradle and symlinked
#                 into /usr/local/bin/gradle
#   Android SDK   command-line tools, platform, build-tools and NDK installed
#                 strictly as the invoking user (never running sdkmanager as
#                 root). An SDK that is already there is reused: ANDROID_HOME,
#                 then ~/.config/agentsterm/dev-env.sh, then ~/Android/Sdk,
#                 then an existing user-owned /opt/android-sdk. Otherwise it
#                 goes in ~/Android/Sdk. Configured in the user's own shell
#                 profile (never /etc/profile.d).
#   Emulator      the Android emulator, the system image CI tests on, and a
#                 virtual device for the invoking user. Optional: it is only
#                 installed on x86_64 machines with KVM, and --check does not
#                 fail without it.
#
# The linters used by scripts/static-checks.sh are not installed here: that
# script downloads its own pinned copies on first use.
#
# Keep the versions below in step with .github/workflows/batch_submit_queue.yml and main_release.yml.
set -euo pipefail

GRADLE_VERSION=9.9.3
GRADLE_SHA256=4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b
ANDROID_PLATFORM="platforms;android-37.1"
ANDROID_BUILD_TOOLS="build-tools;36.0.0"
ANDROID_NDK="ndk;29.0.14206865"
ANDROID_CMDLINE_TOOLS_BUILD=13114758
ANDROID_CMDLINE_TOOLS_SHA256=7ec965280a073311c339e571cd5de778b9975026cfcbe79f2b1cdcb1e15317ee
# The image the emulator jobs in batch_submit_queue.yml and main_release.yml run (api-level, target, arch).
ANDROID_EMULATOR_IMAGE="system-images;android-35;google_apis;x86_64"
ANDROID_EMULATOR_AVD=agentsterm-api35
ANDROID_EMULATOR_DEVICE=pixel_6
MIN_JDK=17
# Robolectric needs this Java version for the unit tests. android/app/build.gradle.kts
# asks Gradle for it as a toolchain; keep the two in step.
UNIT_TEST_JDK=21
# Pinned rustup-init binary (official checksums from static.rust-lang.org/rustup/archive/).
RUSTUP_VERSION=1.29.3
RUSTUP_INIT_SHA256_X86_64=b1c8cb14e30889e7e2999e6b69e62d9e9b9ffc0f4df8180564d306d9680e6c55
RUSTUP_INIT_SHA256_AARCH64=9f608c142e0e38a78957d0661ba1dfaf0b6fb37184cfaa4b9a0aa57af6184282
# Pinned Rust toolchain; keep in step with rust-toolchain.toml.
RUST_VERSION=1.100.0
RUST_TARGETS=(x86_64-unknown-linux-musl aarch64-unknown-linux-musl)
RUST_COMPONENTS=(rustfmt clippy)
# Legacy Rust symlinks that earlier versions of this script created in /usr/local/bin.
RUST_LINKS=(cargo rustc rustup rustfmt cargo-fmt cargo-clippy clippy-driver cargo-fuzz)
# Pinned nightly Rust toolchain and cargo-fuzz for daemon/fuzz;
# keep in step with .github/actions/setup-rust-fuzz/action.yml.
RUST_FUZZ_NIGHTLY=nightly-2026-11-20
CARGO_FUZZ_VERSION=0.13.2
# Pinned cargo-anneal version for specs/anneal; keep in step with scripts/run-anneal-checks.sh.
CARGO_ANNEAL_VERSION=0.2.0-alpha.16
SYSTEM_PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
LOCAL_BIN_DIR=/usr/local/bin
GRADLE_ROOT=/opt/gradle
LEGACY_ANDROID_HOME=/opt/android-sdk
LEGACY_PROFILE_SNIPPET=/etc/profile.d/agentsterm-dev.sh
USER_ENV_REL=".config/agentsterm/dev-env.sh"

usage() {
  echo "usage: sudo $0 [--with-docker]   install missing dependencies" >&2
  echo "       $0 --check                report missing dependencies" >&2
  exit 2
}

mode=install
with_docker=false
while [ $# -gt 0 ]; do
  case "$1" in
    --check)
      [ "$mode" = install ] || usage
      $with_docker && usage
      mode=check
      ;;
    --with-docker)
      [ "$mode" = install ] || usage
      with_docker=true
      ;;
    *) usage ;;
  esac
  shift
done

# Sanitize PATH before running any external commands in install mode or as root
# (for example under `sudo -E` with an untrusted PATH or CURL_HOME).
if [ "$mode" = install ] || [ "$(/usr/bin/id -u 2>/dev/null || id -u || true)" = "0" ]; then
  umask 022
  export PATH="$SYSTEM_PATH"
  unset CURL_HOME
fi

script="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"

# The user the toolchains are for: whoever ran sudo, or the current user.
target_user="${SUDO_USER:-$(id -un)}"
target_home="$(getent passwd "$target_user" | cut -d: -f6 || true)"
if [ -z "$target_home" ] && [ "$target_user" = "$(id -un)" ]; then
  target_home="$HOME"
fi
if [ "$target_home" != "/" ]; then
  target_home="${target_home%/}"
fi
if [ -z "$target_home" ] || [ ! -d "$target_home" ]; then
  echo "error: could not determine home directory for user '$target_user'" >&2
  exit 1
fi

# Never inspect user-writable toolchains (rustup, cargo, etc.) as root.
if [ "$mode" = check ] && [ "$(id -u)" -eq 0 ] && [ "$target_user" != "$(id -un)" ]; then
  check_env=()
  [ -n "${ANDROID_HOME:-}" ] && check_env+=(ANDROID_HOME="$ANDROID_HOME")
  [ -n "${ANDROID_SDK_ROOT:-}" ] && check_env+=(ANDROID_SDK_ROOT="$ANDROID_SDK_ROOT")
  [ -n "${ANDROID_AVD_HOME:-}" ] && check_env+=(ANDROID_AVD_HOME="$ANDROID_AVD_HOME")
  exec sudo -H -u "$target_user" -- env ${check_env[@]+"${check_env[@]}"} bash "$script" --check
fi

as_user() {
  if [ "$target_user" = "$(id -un)" ]; then
    "$@"
  else
    sudo -H -u "$target_user" -- "$@"
  fi
}

cargo_bin="$target_home/.cargo/bin"
default_android_home="$target_home/Android/Sdk"
user_env_file="$target_home/$USER_ENV_REL"

has() { command -v "$1" >/dev/null 2>&1; }

if [ "$mode" = install ]; then
  if [ "$(id -u)" -ne 0 ]; then
    echo "Installing needs root. Run: sudo $0" >&2
    echo "(To only see what is missing: $0 --check)" >&2
    exit 1
  fi
  # Avoid reading the invoking user's dotfiles (such as ~/.curlrc) as root.
  if [ "$target_user" != "$(id -un)" ]; then
    root_home="$(getent passwd root | cut -d: -f6 || true)"
    export HOME="${root_home:-/root}"
  fi
  if ! has apt-get; then
    echo "This installer supports Debian/Ubuntu (apt) only." >&2
    echo "On other systems install the tools listed by: $0 --check" >&2
    exit 1
  fi
fi

cleanup_legacy_rust_links() {
  local tool link target
  for tool in "${RUST_LINKS[@]}"; do
    link="$LOCAL_BIN_DIR/$tool"
    if [ -L "$link" ]; then
      target="$(readlink "$link" 2>/dev/null || true)"
      case "$target" in
        "$cargo_bin/"* | */.cargo/bin/*)
          rm -f "$link"
          echo "  removed legacy user-writable symlink $link -> $target"
          ;;
      esac
    fi
  done
}

cleanup_legacy_profile_snippet() {
  if [ -f "$LEGACY_PROFILE_SNIPPET" ] && [ ! -L "$LEGACY_PROFILE_SNIPPET" ] &&
    grep -q '^# Written by install_deps\.sh' "$LEGACY_PROFILE_SNIPPET" 2>/dev/null; then
    rm -f "$LEGACY_PROFILE_SNIPPET"
    echo "  removed legacy global profile snippet $LEGACY_PROFILE_SNIPPET"
  fi
}

if [ "$mode" = install ]; then
  cleanup_legacy_rust_links
fi

parse_android_home_from_file() {
  local raw
  raw="$(sed -n \
    -e "s/^export ANDROID_HOME='\(.*\)'$/\1/p" \
    -e 's/^export ANDROID_HOME="\(.*\)"$/\1/p' \
    "$1" 2>/dev/null | head -n 1 || true)"
  raw="${raw//\'\\\'\'/\'}"
  printf '%s\n' "$raw"
}

dir_owned_by_target_or_root_check() {
  local dir="$1"
  if as_user test -O "$dir"; then
    return 0
  fi
  if [ "$mode" = check ] && [ "$(stat -c '%u' "$dir" 2>/dev/null || echo -1)" = 0 ]; then
    return 0
  fi
  return 1
}

# Where the Android SDK is, or where to put it. Agent shells and sudo often
# lack ANDROID_HOME, so also look where an earlier install recorded it, in
# Android Studio's default location (~/Android/Sdk), and in an existing
# user-owned legacy /opt/android-sdk before defaulting to ~/Android/Sdk.
find_android_home() {
  local recorded
  if [ -n "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ]; then
    printf '%s\n' "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
    return
  fi
  if as_user test -f "$user_env_file" && as_user test -r "$user_env_file"; then
    recorded="$(as_user sed -n \
      -e "s/^export ANDROID_HOME='\(.*\)'$/\1/p" \
      -e 's/^export ANDROID_HOME="\(.*\)"$/\1/p' \
      "$user_env_file" 2>/dev/null | head -n 1 || true)"
    recorded="${recorded//\'\\\'\'/\'}"
    if [ -n "$recorded" ] && as_user test -d "$recorded"; then
      printf '%s\n' "$recorded"
      return
    fi
  fi
  if [ -f "$LEGACY_PROFILE_SNIPPET" ] && [ ! -L "$LEGACY_PROFILE_SNIPPET" ] && [ -r "$LEGACY_PROFILE_SNIPPET" ]; then
    recorded="$(parse_android_home_from_file "$LEGACY_PROFILE_SNIPPET")"
    if [ -n "$recorded" ] && [ -d "$recorded" ] && dir_owned_by_target_or_root_check "$recorded"; then
      printf '%s\n' "$recorded"
      return
    fi
  fi
  if as_user test -d "$default_android_home"; then
    printf '%s\n' "$default_android_home"
    return
  fi
  if [ -d "$LEGACY_ANDROID_HOME" ] && dir_owned_by_target_or_root_check "$LEGACY_ANDROID_HOME"; then
    printf '%s\n' "$LEGACY_ANDROID_HOME"
    return
  fi
  printf '%s\n' "$default_android_home"
}

android_home="$(find_android_home)"
case "$android_home" in
  *$'\n'*)
    echo "error: ANDROID_HOME must not contain newlines" >&2
    exit 1
    ;;
esac
if [ "$android_home" != "/" ]; then
  android_home="${android_home%/}"
fi

rust_on_caller_path=false
if [ "$mode" = check ]; then
  if has rustup && has cargo && has rustc; then
    rust_on_caller_path=true
  fi
  case ":$PATH:" in
    *":$cargo_bin:"*) ;;
    *)
      if [ -d "$cargo_bin" ]; then
        export PATH="$cargo_bin:$PATH"
      fi
      ;;
  esac
fi

# --- checks ------------------------------------------------------------------

missing=()
notes=()

ok() { printf '  ok       %s\n' "$1"; }
miss() {
  printf '  MISSING  %s\n' "$1"
  missing+=("$1")
}
note() { notes+=("$1"); }

jdk_major() {
  if [ "$mode" = install ]; then
    as_user env PATH="$SYSTEM_PATH" javac -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p'
  else
    has javac || return 1
    javac -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p'
  fi
}

jdk_ok() {
  local major
  major="$(jdk_major)" || return 1
  [ -n "$major" ] && [ "$major" -ge "$MIN_JDK" ]
}

# A JDK for the unit tests that Gradle can find by itself: the default one, a
# distribution package in /usr/lib/jvm, or one Gradle downloaded earlier.
unit_test_jdk_ok() {
  local release
  [ "$(jdk_major || true)" = "$UNIT_TEST_JDK" ] && return 0
  for release in /usr/lib/jvm/*/release; do
    [ -f "$release" ] || continue
    grep -q "^JAVA_VERSION=\"${UNIT_TEST_JDK}[.\"]" "$release" && return 0
  done
  as_user bash -s -- "$target_home" "$UNIT_TEST_JDK" <<'EOF'
for release in "$1"/.gradle/jdks/*/release; do
  [ -f "$release" ] || continue
  grep -q "^JAVA_VERSION=\"${2}[.\"]" "$release" && exit 0
done
exit 1
EOF
}

python_ok() {
  has python3 || return 1
  has uv || python3 -c 'import ensurepip, venv' >/dev/null 2>&1
}

rust_targets_ok() {
  local installed target
  installed="$(rustup target list --installed 2>/dev/null)" || return 1
  for target in "${RUST_TARGETS[@]}"; do
    grep -qx "$target" <<<"$installed" || return 1
  done
}

rust_fuzz_nightly_ok() {
  rustup toolchain list 2>/dev/null | grep -q "^${RUST_FUZZ_NIGHTLY}"
}

cargo_fuzz_ok() {
  has cargo-fuzz &&
    [ "$(cargo-fuzz --version 2>/dev/null | awk '{print $2}')" = "$CARGO_FUZZ_VERSION" ]
}

cargo_anneal_ok() {
  has cargo-anneal &&
    [ "$(cargo-anneal --version 2>/dev/null | awk '{print $2}')" = "$CARGO_ANNEAL_VERSION" ]
}

gradle_ok() {
  has gradle && gradle --version 2>/dev/null | grep -qx "Gradle $GRADLE_VERSION"
}

gradle_installed_ok() {
  [ -x "$GRADLE_ROOT/gradle-$GRADLE_VERSION/bin/gradle" ] &&
    [ -x "$LOCAL_BIN_DIR/gradle" ] &&
    as_user env PATH="$SYSTEM_PATH" "$LOCAL_BIN_DIR/gradle" --version 2>/dev/null |
      grep -qx "Gradle $GRADLE_VERSION"
}

android_dir() { # android_dir "platforms;android-37.1" -> <sdk>/platforms/android-37.1
  printf '%s/%s\n' "$android_home" "${1//;//}"
}

# The emulator only runs at a usable speed on x86_64 with hardware virtualization.
emulator_host_ok() { [ "$(uname -m)" = x86_64 ] && [ -e /dev/kvm ]; }

kvm_access_ok() { [ -r /dev/kvm ] && [ -w /dev/kvm ]; }

emulator_avd_ok() {
  as_user test -f "${ANDROID_AVD_HOME:-$target_home/.android/avd}/$ANDROID_EMULATOR_AVD.ini"
}

emulator_ok() {
  [ -x "$android_home/emulator/emulator" ] &&
    [ -x "$android_home/platform-tools/adb" ] &&
    [ -d "$(android_dir "$ANDROID_EMULATOR_IMAGE")" ] &&
    emulator_avd_ok
}

check_cmd() { # check_cmd <command> [label]
  if has "$1"; then ok "${2:-$1}"; else miss "${2:-$1}"; fi
}

check_that() { # check_that <label> <command...>
  local label="$1"
  shift
  if "$@" >/dev/null 2>&1; then ok "$label"; else miss "$label"; fi
}

run_checks() {
  missing=()
  notes=()

  echo "Base tools"
  for tool in git curl unzip tar cc gh; do check_cmd "$tool"; done
  check_that "python3 with venv (or uv)" python_ok

  echo "JDK"
  check_that "JDK >= $MIN_JDK (javac)" jdk_ok
  if unit_test_jdk_ok; then
    ok "JDK $UNIT_TEST_JDK for the app unit tests"
  else
    printf '  absent   JDK %s for the app unit tests\n' "$UNIT_TEST_JDK"
    note "no JDK $UNIT_TEST_JDK found; Gradle downloads one into ~/.gradle/jdks the first time the app unit tests run (needs network access)."
  fi

  echo "Rust"
  for tool in rustup cargo rustc; do check_cmd "$tool"; done
  check_that "rustfmt" cargo fmt --version
  check_that "clippy" cargo clippy --version
  check_that "musl targets (${RUST_TARGETS[*]})" rust_targets_ok
  if ! $rust_on_caller_path && [ -x "$cargo_bin/cargo" ]; then
    note "Rust tools are in $cargo_bin, which is not on PATH in this shell. Before running cargo: export PATH=\"$cargo_bin:\$PATH\""
  fi

  echo "Rust fuzzing (optional: coverage-guided daemon/fuzz via libFuzzer + ASan)"
  if rust_fuzz_nightly_ok && cargo_fuzz_ok; then
    ok "Rust $RUST_FUZZ_NIGHTLY + cargo-fuzz $CARGO_FUZZ_VERSION"
  else
    printf '  absent   Rust %s + cargo-fuzz %s\n' "$RUST_FUZZ_NIGHTLY" "$CARGO_FUZZ_VERSION"
    note "Rust fuzzing toolchain is not installed; sudo ./install_deps.sh installs it (stable cargo test still runs deterministic corpus replay)."
  fi

  echo "Anneal formal verification (optional: Rust MIR proofs in specs/anneal/)"
  if cargo_anneal_ok; then
    ok "cargo-anneal $CARGO_ANNEAL_VERSION"
  else
    printf '  absent   cargo-anneal %s\n' "$CARGO_ANNEAL_VERSION"
    note "cargo-anneal $CARGO_ANNEAL_VERSION is not installed; run scripts/run-anneal-checks.sh --ensure-tools to install it on demand."
  fi

  echo "Android"
  check_that "Gradle $GRADLE_VERSION" gradle_ok
  check_that "Android SDK $ANDROID_PLATFORM" test -d "$(android_dir "$ANDROID_PLATFORM")"
  check_that "Android SDK $ANDROID_BUILD_TOOLS" test -d "$(android_dir "$ANDROID_BUILD_TOOLS")"
  check_that "Android SDK $ANDROID_NDK" test -d "$(android_dir "$ANDROID_NDK")"
  if [ -d "$android_home" ] && [ -z "${ANDROID_HOME:-}${ANDROID_SDK_ROOT:-}" ]; then
    note "ANDROID_HOME is not set in this shell. Before running gradle: export ANDROID_HOME=$android_home"
  fi

  echo "Android emulator (optional: instrumented tests and trying the app without a phone)"
  if ! emulator_host_ok; then
    printf '  absent   emulator\n'
    note "the Android emulator needs an x86_64 machine with KVM (/dev/kvm); it cannot run here."
  elif ! emulator_ok; then
    printf '  absent   emulator, %s, virtual device %s\n' "$ANDROID_EMULATOR_IMAGE" "$ANDROID_EMULATOR_AVD"
    note "the Android emulator is not set up; sudo ./install_deps.sh installs it. The instrumented tests cannot run here."
  elif ! kvm_access_ok; then
    printf '  no access  emulator (/dev/kvm)\n'
    note "the emulator is installed but this user cannot open /dev/kvm (not in the kvm group yet; log in again)."
  else
    ok "emulator with virtual device $ANDROID_EMULATOR_AVD"
    if ! has adb || ! has emulator; then
      note "adb and emulator are not on PATH in this shell: export PATH=\"\$PATH:$android_home/platform-tools:$android_home/emulator\""
    fi
  fi

  echo "Docker (optional: only for the e2e/docker-vm tests)"
  if ! has docker; then
    printf '  absent   docker\n'
    note "docker is not installed; the e2e/docker-vm tests cannot run here. Opt in with: sudo ./install_deps.sh --with-docker (grants root-equivalent docker group access)."
  elif docker info >/dev/null 2>&1; then
    ok "docker"
  else
    printf '  no access  docker\n'
    note "docker is installed but this user cannot reach it (not in the docker group yet, or the daemon is stopped); the e2e/docker-vm tests cannot run here. To opt in: sudo ./install_deps.sh --with-docker (grants root-equivalent docker group access)."
  fi
}

print_notes() {
  local n
  for n in "${notes[@]+"${notes[@]}"}"; do
    echo "note: $n"
  done
}

if [ "$mode" = check ]; then
  run_checks
  echo
  print_notes
  if [ ${#missing[@]} -gt 0 ]; then
    echo "${#missing[@]} required dependencies are missing."
    echo "Ask the user to run this from the repository root, then check again:"
    echo "    sudo ./install_deps.sh"
    exit 1
  fi
  echo "All required dependencies are installed."
  exit 0
fi

# --- install -----------------------------------------------------------------

step() { printf '\n==> %s\n' "$1"; }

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

fetch_verified() { # fetch_verified <url> <destination> <expected_sha256>
  local url="$1"
  local dest="$2"
  local expected_sha="$3"
  local part="${dest}.tmp.$$"
  echo "  downloading $url"
  curl -q -fsSL --retry 3 -o "$part" "$url"
  local actual_sha
  actual_sha="$(compute_sha256 "$part")"
  if [ "$actual_sha" != "$expected_sha" ]; then
    rm -f "$part"
    echo "error: SHA-256 mismatch for $url (expected $expected_sha, got $actual_sha)" >&2
    exit 1
  fi
  mv "$part" "$dest"
}

as_user_rust() {
  as_user env PATH="$cargo_bin:$SYSTEM_PATH" "$@"
}

ensure_android_home_writable() {
  if ! as_user mkdir -p "$android_home" 2>/dev/null || ! as_user test -w "$android_home"; then
    echo "error: Android SDK directory '$android_home' is not writable by $target_user." >&2
    echo "Refusing to modify it or run sdkmanager as root. Use a directory owned by $target_user (for example: $default_android_home)." >&2
    exit 1
  fi
}

run_sdkmanager() {
  as_user env PATH="$SYSTEM_PATH" ANDROID_HOME="$android_home" \
    "$sdkmanager" --sdk_root="$android_home" "$@"
}

accept_sdk_licenses() {
  # `yes` exits with SIGPIPE once sdkmanager stops reading; that is expected.
  as_user env PATH="$SYSTEM_PATH" ANDROID_HOME="$android_home" \
    bash -s -- "$sdkmanager" "$android_home" <<'EOF'
(yes || true) | "$1" --sdk_root="$2" --licenses >/dev/null
EOF
}

write_user_env_config() {
  local escaped_sdk_home="${android_home//\'/\'\\\'\'}"
  local source_line="[ -f \"\$HOME/$USER_ENV_REL\" ] && . \"\$HOME/$USER_ENV_REL\""
  as_user env PATH="$SYSTEM_PATH" \
    bash -euo pipefail -s -- "$user_env_file" "$escaped_sdk_home" "$source_line" "$target_home" <<'EOF'
env_file="$1"
escaped_sdk="$2"
source_line="$3"
home_dir="$4"

mkdir -p "$(dirname "$env_file")"
tmp_env="$(mktemp "${env_file}.tmp.XXXXXX")"
trap 'rm -f "$tmp_env"' EXIT
cat >"$tmp_env" <<ENVEOF
# Written by install_deps.sh in the agents-term repository.
export ANDROID_HOME='${escaped_sdk}'
case ":\${PATH:-}:" in
  *":\$HOME/.cargo/bin:"*) ;;
  *) export PATH="\$HOME/.cargo/bin\${PATH:+:\$PATH}" ;;
esac
case ":\${PATH:-}:" in
  *":\$ANDROID_HOME/platform-tools:"*) ;;
  *) export PATH="\${PATH:+\$PATH:}\$ANDROID_HOME/platform-tools" ;;
esac
case ":\${PATH:-}:" in
  *":\$ANDROID_HOME/emulator:"*) ;;
  *) export PATH="\${PATH:+\$PATH:}\$ANDROID_HOME/emulator" ;;
esac
ENVEOF
chmod 644 "$tmp_env"
mv "$tmp_env" "$env_file"
trap - EXIT

ensure_sourced() {
  local rc="$1"
  if [ -f "$rc" ] && grep -Fq "$source_line" "$rc" 2>/dev/null; then
    return 0
  fi
  printf '\n# Added by agents-term install_deps.sh\n%s\n' "$source_line" >>"$rc"
}

ensure_sourced "$home_dir/.profile"
for rc in "$home_dir/.bash_profile" "$home_dir/.bashrc" "$home_dir/.zshenv"; do
  if [ -f "$rc" ]; then
    ensure_sourced "$rc"
  fi
done
EOF
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

cleanup_legacy_profile_snippet

step "apt packages"
packages=(ca-certificates curl git unzip tar build-essential python3 python3-venv)
has gh || packages+=(gh)
if $with_docker; then
  has docker || packages+=(docker.io)
fi
unit_test_jdk_ok || packages+=("openjdk-$UNIT_TEST_JDK-jdk-headless")
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq "${packages[@]}"
if $with_docker; then
  if getent group docker >/dev/null && ! id -nG "$target_user" | grep -qw docker; then
    usermod -aG docker "$target_user"
    echo "  added $target_user to the docker group (--with-docker; grants root-equivalent access, takes effect at next login)"
  fi
else
  echo "  skipping docker setup (pass --with-docker to install docker.io and add $target_user to the docker group)"
fi

step "Rust (rustup $RUSTUP_VERSION / toolchain $RUST_VERSION for $target_user)"
if ! as_user test -x "$cargo_bin/rustup"; then
  case "$(uname -m)" in
    x86_64)
      rustup_target="x86_64-unknown-linux-gnu"
      rustup_sha256="$RUSTUP_INIT_SHA256_X86_64"
      ;;
    aarch64 | arm64)
      rustup_target="aarch64-unknown-linux-gnu"
      rustup_sha256="$RUSTUP_INIT_SHA256_AARCH64"
      ;;
    *)
      echo "error: unsupported architecture for rustup-init: $(uname -m)" >&2
      exit 1
      ;;
  esac
  fetch_verified \
    "https://static.rust-lang.org/rustup/archive/$RUSTUP_VERSION/$rustup_target/rustup-init" \
    "$tmp/rustup-init" \
    "$rustup_sha256"
  chmod 755 "$tmp" "$tmp/rustup-init"
  as_user_rust "$tmp/rustup-init" -y --profile minimal --default-toolchain "$RUST_VERSION"
fi
as_user_rust "$cargo_bin/rustup" toolchain install "$RUST_VERSION" --profile minimal --no-self-update
as_user_rust "$cargo_bin/rustup" default "$RUST_VERSION"
as_user_rust "$cargo_bin/rustup" component add --toolchain "$RUST_VERSION" "${RUST_COMPONENTS[@]}"
as_user_rust "$cargo_bin/rustup" target add --toolchain "$RUST_VERSION" "${RUST_TARGETS[@]}"

step "Rust fuzzing ($RUST_FUZZ_NIGHTLY + cargo-fuzz $CARGO_FUZZ_VERSION for $target_user)"
as_user_rust "$cargo_bin/rustup" toolchain install "$RUST_FUZZ_NIGHTLY" --profile minimal --component clippy --no-self-update
installed_cargo_fuzz=""
if as_user test -x "$cargo_bin/cargo-fuzz"; then
  installed_cargo_fuzz="$(as_user_rust "$cargo_bin/cargo-fuzz" --version 2>/dev/null | awk '{print $2}' || true)"
fi
if [ "$installed_cargo_fuzz" != "$CARGO_FUZZ_VERSION" ]; then
  as_user_rust "$cargo_bin/cargo" +"$RUST_FUZZ_NIGHTLY" install cargo-fuzz --version "$CARGO_FUZZ_VERSION" --locked --force
fi

step "Gradle $GRADLE_VERSION"
if ! gradle_installed_ok; then
  fetch_verified \
    "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" \
    "$tmp/gradle.zip" \
    "$GRADLE_SHA256"
  mkdir -p "$GRADLE_ROOT"
  rm -rf "$GRADLE_ROOT/gradle-$GRADLE_VERSION"
  unzip -q "$tmp/gradle.zip" -d "$GRADLE_ROOT"
  chmod -R go-w "$GRADLE_ROOT/gradle-$GRADLE_VERSION"
  ln -sfn "$GRADLE_ROOT/gradle-$GRADLE_VERSION/bin/gradle" "$LOCAL_BIN_DIR/gradle"
fi

step "Android SDK ($android_home for $target_user)"
sdkmanager="$android_home/cmdline-tools/latest/bin/sdkmanager"
need_core_sdk=false
if ! as_user test -d "$(android_dir "$ANDROID_PLATFORM")" ||
  ! as_user test -d "$(android_dir "$ANDROID_BUILD_TOOLS")" ||
  ! as_user test -d "$(android_dir "$ANDROID_NDK")"; then
  need_core_sdk=true
fi
need_emulator_sdk=false
if emulator_host_ok; then
  if ! as_user test -x "$android_home/emulator/emulator" ||
    ! as_user test -d "$(android_dir "$ANDROID_EMULATOR_IMAGE")"; then
    need_emulator_sdk=true
  fi
fi
if ! as_user test -x "$sdkmanager" || $need_core_sdk || $need_emulator_sdk; then
  ensure_android_home_writable
fi
if ! as_user test -x "$sdkmanager"; then
  if [ "$(uname -m)" != x86_64 ]; then
    echo "  warning: Google ships Linux Android build-tools for x86_64 only; app builds may not work on $(uname -m)." >&2
  fi
  fetch_verified \
    "https://dl.google.com/android/repository/commandlinetools-linux-${ANDROID_CMDLINE_TOOLS_BUILD}_latest.zip" \
    "$tmp/cmdline-tools.zip" \
    "$ANDROID_CMDLINE_TOOLS_SHA256"
  chmod 755 "$tmp"
  chmod 644 "$tmp/cmdline-tools.zip"
  as_user env PATH="$SYSTEM_PATH" \
    bash -euo pipefail -s -- "$tmp/cmdline-tools.zip" "$android_home" <<'EOF'
sdk_zip="$1"
sdk_home="$2"
stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
unzip -q "$sdk_zip" -d "$stage"
mkdir -p "$sdk_home/cmdline-tools"
rm -rf "$sdk_home/cmdline-tools/latest"
mv "$stage/cmdline-tools" "$sdk_home/cmdline-tools/latest"
EOF
fi
if $need_core_sdk; then
  accept_sdk_licenses
  run_sdkmanager "platform-tools" "$ANDROID_PLATFORM" "$ANDROID_BUILD_TOOLS" "$ANDROID_NDK"
fi
if emulator_host_ok; then
  if $need_emulator_sdk; then
    echo "  installing the emulator and $ANDROID_EMULATOR_IMAGE (a download of about 2 GB)"
    accept_sdk_licenses
    run_sdkmanager "platform-tools" "emulator" "$ANDROID_EMULATOR_IMAGE"
  fi
  if ! (as_user test -r /dev/kvm && as_user test -w /dev/kvm) && getent group kvm >/dev/null; then
    usermod -aG kvm "$target_user"
    echo "  added $target_user to the kvm group (takes effect at next login)"
  fi
else
  echo "  skipping the emulator: it needs an x86_64 machine with KVM (/dev/kvm)"
fi
# Virtual devices live in the user's home directory, so the user creates it.
if emulator_host_ok && ! emulator_avd_ok; then
  echo "  creating the virtual device $ANDROID_EMULATOR_AVD"
  avd_env=(PATH="$SYSTEM_PATH" ANDROID_HOME="$android_home")
  [ -n "${ANDROID_AVD_HOME:-}" ] && avd_env+=(ANDROID_AVD_HOME="$ANDROID_AVD_HOME")
  # avdmanager asks whether to create a custom hardware profile: no.
  as_user env "${avd_env[@]}" \
    bash -s -- \
    "$android_home/cmdline-tools/latest/bin/avdmanager" \
    "$ANDROID_EMULATOR_AVD" "$ANDROID_EMULATOR_IMAGE" "$ANDROID_EMULATOR_DEVICE" <<'EOF'
echo no | "$1" create avd -n "$2" -k "$3" -d "$4" >/dev/null
EOF
fi

step "User shell environment ($user_env_file)"
write_user_env_config

step "Result"
# Check as the user who will do the work: rustup resolves its toolchain from
# that user's home directory.
result_env=(PATH="$cargo_bin:$SYSTEM_PATH" ANDROID_HOME="$android_home")
[ -n "${ANDROID_AVD_HOME:-}" ] && result_env+=(ANDROID_AVD_HOME="$ANDROID_AVD_HOME")
if ! as_user env "${result_env[@]}" bash "$script" --check; then
  echo "Install finished, but some dependencies are still missing (see above)." >&2
  exit 1
fi
echo "Open a new shell (or run: . \"$user_env_file\") to pick up ANDROID_HOME and Rust tools."
