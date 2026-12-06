#!/usr/bin/env bash
# Installs the toolchains this repository needs to build and test on a fresh
# Debian/Ubuntu VM, or checks that they are present.
#
#   sudo ./install_deps.sh     install whatever is missing (safe to re-run)
#   ./install_deps.sh --check  report what is missing, exit 1 if anything is;
#                              needs no root and changes nothing
#
# What it sets up:
#   apt packages  git, curl, unzip, a C toolchain, python3 + venv, gh, docker,
#                 and JDK 21 unless one is already installed (Gradle needs
#                 JDK >= 17 to run; the app's unit tests run on Java 21)
#   Rust          rustup stable with rustfmt, clippy and the two musl targets
#                 the daemon is released for, installed for the invoking user
#                 and linked into /usr/local/bin
#   Gradle        the version CI uses, in /opt/gradle
#   Android SDK   command-line tools, platform and build-tools. An SDK that
#                 is already there is reused: ANDROID_HOME, then the one an
#                 earlier install recorded, then ~/Android/Sdk (Android
#                 Studio's default). Otherwise it goes in /opt/android-sdk.
#   Emulator      the Android emulator, the system image CI tests on, and a
#                 virtual device for the invoking user. Optional: it is only
#                 installed on x86_64 machines with KVM, and --check does not
#                 fail without it.
#
# The linters used by scripts/static-checks.sh are not installed here: that
# script downloads its own pinned copies on first use.
#
# Keep the versions below in step with .github/workflows/ci.yml.
set -euo pipefail

GRADLE_VERSION=9.3.1
GRADLE_SHA256=b266d5ff6b90eada6dc3b20cb090e3731302e553a27c5d3e4df1f0d76beaff06
ANDROID_PLATFORM="platforms;android-36.1"
ANDROID_BUILD_TOOLS="build-tools;36.0.0"
ANDROID_NDK="ndk;29.0.14206865"
ANDROID_CMDLINE_TOOLS_BUILD=13114758
ANDROID_CMDLINE_TOOLS_SHA256=7ec965280a073311c339e571cd5de778b9975026cfcbe79f2b1cdcb1e15317ee
# The image the emulator job in ci.yml runs (api-level, target, arch).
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
RUST_LINKS=(cargo rustc rustup rustfmt cargo-fmt cargo-clippy clippy-driver)
# Pinned nightly Rust toolchain and cargo-fuzz for daemon/fuzz;
# keep in step with .github/actions/setup-rust-fuzz/action.yml.
RUST_FUZZ_NIGHTLY=nightly-2026-11-20
CARGO_FUZZ_VERSION=0.13.2
DEFAULT_ANDROID_HOME=/opt/android-sdk
PROFILE_SNIPPET=/etc/profile.d/agentsterm-dev.sh

usage() {
  echo "usage: sudo $0        install missing dependencies" >&2
  echo "       $0 --check     report missing dependencies" >&2
  exit 2
}

mode=install
case "${1:-}" in
  "") ;;
  --check) mode=check ;;
  *) usage ;;
esac
[ $# -le 1 ] || usage

script="$(cd "$(dirname "$0")" && pwd)/$(basename "$0")"

# The user the toolchains are for: whoever ran sudo, or the current user.
target_user="${SUDO_USER:-$(id -un)}"
target_home="$(getent passwd "$target_user" | cut -d: -f6)"
target_home="${target_home:-$HOME}"

# Where the Android SDK is, or where to put it. Agent shells and sudo often
# lack ANDROID_HOME, so also look where an earlier install recorded it and in
# Android Studio's default location before settling on the install default.
find_android_home() {
  local recorded
  if [ -n "${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}" ]; then
    printf '%s\n' "${ANDROID_HOME:-$ANDROID_SDK_ROOT}"
    return
  fi
  if [ -r "$PROFILE_SNIPPET" ]; then
    recorded="$(sed -n 's/^export ANDROID_HOME="\(.*\)"$/\1/p' "$PROFILE_SNIPPET")"
    if [ -n "$recorded" ] && [ -d "$recorded" ]; then
      printf '%s\n' "$recorded"
      return
    fi
  fi
  if [ -d "$target_home/Android/Sdk" ]; then
    printf '%s\n' "$target_home/Android/Sdk"
    return
  fi
  printf '%s\n' "$DEFAULT_ANDROID_HOME"
}

android_home="$(find_android_home)"
export PATH="$target_home/.cargo/bin:$PATH"

# --- checks ------------------------------------------------------------------

missing=()
notes=()

ok() { printf '  ok       %s\n' "$1"; }
miss() {
  printf '  MISSING  %s\n' "$1"
  missing+=("$1")
}
note() { notes+=("$1"); }

has() { command -v "$1" >/dev/null 2>&1; }

jdk_major() {
  has javac || return 1
  javac -version 2>&1 | sed -n 's/^javac \([0-9][0-9]*\).*/\1/p'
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
  [ "$(jdk_major)" = "$UNIT_TEST_JDK" ] && return 0
  for release in /usr/lib/jvm/*/release "$target_home"/.gradle/jdks/*/release; do
    [ -f "$release" ] || continue
    grep -q "^JAVA_VERSION=\"${UNIT_TEST_JDK}[.\"]" "$release" && return 0
  done
  return 1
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

gradle_ok() {
  has gradle && gradle --version 2>/dev/null | grep -qx "Gradle $GRADLE_VERSION"
}

android_dir() { # android_dir "platforms;android-36.1" -> <sdk>/platforms/android-36.1
  printf '%s/%s\n' "$android_home" "${1//;//}"
}

# The emulator only runs at a usable speed on x86_64 with hardware virtualization.
emulator_host_ok() { [ "$(uname -m)" = x86_64 ] && [ -e /dev/kvm ]; }

kvm_access_ok() { [ -r /dev/kvm ] && [ -w /dev/kvm ]; }

emulator_avd_ok() {
  [ -f "${ANDROID_AVD_HOME:-$target_home/.android/avd}/$ANDROID_EMULATOR_AVD.ini" ]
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

  echo "Rust fuzzing (optional: coverage-guided daemon/fuzz via libFuzzer + ASan)"
  if rust_fuzz_nightly_ok && cargo_fuzz_ok; then
    ok "Rust $RUST_FUZZ_NIGHTLY + cargo-fuzz $CARGO_FUZZ_VERSION"
  else
    printf '  absent   Rust %s + cargo-fuzz %s\n' "$RUST_FUZZ_NIGHTLY" "$CARGO_FUZZ_VERSION"
    note "Rust fuzzing toolchain is not installed; sudo ./install_deps.sh installs it (stable cargo test still runs deterministic corpus replay)."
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

  echo "Docker (only for the e2e/docker-vm tests)"
  if ! has docker; then
    printf '  absent   docker\n'
    note "docker is not installed; the e2e/docker-vm tests cannot run here."
  elif docker info >/dev/null 2>&1; then
    ok "docker"
  else
    printf '  no access  docker\n'
    note "docker is installed but this user cannot reach it (not in the docker group yet, or the daemon is stopped); the e2e/docker-vm tests cannot run here."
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

if [ "$(id -u)" -ne 0 ]; then
  echo "Installing needs root. Run: sudo $0" >&2
  echo "(To only see what is missing: $0 --check)" >&2
  exit 1
fi
if ! has apt-get; then
  echo "This installer supports Debian/Ubuntu (apt) only." >&2
  echo "On other systems install the tools listed by: $0 --check" >&2
  exit 1
fi

step() { printf '\n==> %s\n' "$1"; }

as_user() {
  if [ "$target_user" = "$(id -un)" ]; then
    "$@"
  else
    sudo -H -u "$target_user" "$@"
  fi
}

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
  curl -fsSL --retry 3 -o "$part" "$url"
  local actual_sha
  actual_sha="$(compute_sha256 "$part")"
  if [ "$actual_sha" != "$expected_sha" ]; then
    rm -f "$part"
    echo "error: SHA-256 mismatch for $url (expected $expected_sha, got $actual_sha)" >&2
    exit 1
  fi
  mv "$part" "$dest"
}

tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT

step "apt packages"
packages=(ca-certificates curl git unzip tar build-essential python3 python3-venv)
has gh || packages+=(gh)
has docker || packages+=(docker.io)
unit_test_jdk_ok || packages+=("openjdk-$UNIT_TEST_JDK-jdk-headless")
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq "${packages[@]}"
if getent group docker >/dev/null && ! id -nG "$target_user" | grep -qw docker; then
  usermod -aG docker "$target_user"
  echo "  added $target_user to the docker group (takes effect at next login)"
fi

step "Rust (rustup $RUSTUP_VERSION / toolchain $RUST_VERSION for $target_user)"
if ! has rustup; then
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
  as_user "$tmp/rustup-init" -y --profile minimal --default-toolchain "$RUST_VERSION"
fi
as_user "$target_home/.cargo/bin/rustup" toolchain install "$RUST_VERSION" --profile minimal --no-self-update
as_user "$target_home/.cargo/bin/rustup" default "$RUST_VERSION"
as_user "$target_home/.cargo/bin/rustup" component add --toolchain "$RUST_VERSION" "${RUST_COMPONENTS[@]}"
as_user "$target_home/.cargo/bin/rustup" target add --toolchain "$RUST_VERSION" "${RUST_TARGETS[@]}"
# Agent shells do not always load ~/.cargo/env, so make the tools visible on
# the default PATH as well.
for tool in "${RUST_LINKS[@]}"; do
  if [ -e "$target_home/.cargo/bin/$tool" ]; then
    ln -sfn "$target_home/.cargo/bin/$tool" "/usr/local/bin/$tool"
  fi
done

step "Rust fuzzing ($RUST_FUZZ_NIGHTLY + cargo-fuzz $CARGO_FUZZ_VERSION for $target_user)"
as_user "$target_home/.cargo/bin/rustup" toolchain install "$RUST_FUZZ_NIGHTLY" --profile minimal --component clippy --no-self-update
installed_cargo_fuzz=""
if [ -x "$target_home/.cargo/bin/cargo-fuzz" ]; then
  installed_cargo_fuzz="$(as_user "$target_home/.cargo/bin/cargo-fuzz" --version 2>/dev/null | awk '{print $2}' || true)"
fi
if [ "$installed_cargo_fuzz" != "$CARGO_FUZZ_VERSION" ]; then
  as_user "$target_home/.cargo/bin/cargo" +"$RUST_FUZZ_NIGHTLY" install cargo-fuzz --version "$CARGO_FUZZ_VERSION" --locked --force
fi
if [ -e "$target_home/.cargo/bin/cargo-fuzz" ]; then
  ln -sfn "$target_home/.cargo/bin/cargo-fuzz" /usr/local/bin/cargo-fuzz
fi

step "Gradle $GRADLE_VERSION"
if ! gradle_ok; then
  fetch_verified \
    "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" \
    "$tmp/gradle.zip" \
    "$GRADLE_SHA256"
  mkdir -p /opt/gradle
  rm -rf "/opt/gradle/gradle-$GRADLE_VERSION"
  unzip -q "$tmp/gradle.zip" -d /opt/gradle
  ln -sfn "/opt/gradle/gradle-$GRADLE_VERSION/bin/gradle" /usr/local/bin/gradle
fi

step "Android SDK ($android_home)"
sdkmanager="$android_home/cmdline-tools/latest/bin/sdkmanager"
if [ ! -x "$sdkmanager" ]; then
  if [ "$(uname -m)" != x86_64 ]; then
    echo "  warning: Google ships Linux Android build-tools for x86_64 only; app builds may not work on $(uname -m)." >&2
  fi
  fetch_verified \
    "https://dl.google.com/android/repository/commandlinetools-linux-${ANDROID_CMDLINE_TOOLS_BUILD}_latest.zip" \
    "$tmp/cmdline-tools.zip" \
    "$ANDROID_CMDLINE_TOOLS_SHA256"
  unzip -q "$tmp/cmdline-tools.zip" -d "$tmp/android"
  mkdir -p "$android_home/cmdline-tools"
  rm -rf "$android_home/cmdline-tools/latest"
  mv "$tmp/android/cmdline-tools" "$android_home/cmdline-tools/latest"
fi
if [ ! -d "$(android_dir "$ANDROID_PLATFORM")" ] || [ ! -d "$(android_dir "$ANDROID_BUILD_TOOLS")" ] || [ ! -d "$(android_dir "$ANDROID_NDK")" ]; then
  # `yes` exits with SIGPIPE once sdkmanager stops reading; that is expected.
  (yes || true) | "$sdkmanager" --sdk_root="$android_home" --licenses >/dev/null
  "$sdkmanager" --sdk_root="$android_home" "platform-tools" "$ANDROID_PLATFORM" "$ANDROID_BUILD_TOOLS" "$ANDROID_NDK"
fi
if emulator_host_ok; then
  if [ ! -x "$android_home/emulator/emulator" ] || [ ! -d "$(android_dir "$ANDROID_EMULATOR_IMAGE")" ]; then
    echo "  installing the emulator and $ANDROID_EMULATOR_IMAGE (a download of about 2 GB)"
    (yes || true) | "$sdkmanager" --sdk_root="$android_home" --licenses >/dev/null
    "$sdkmanager" --sdk_root="$android_home" "platform-tools" "emulator" "$ANDROID_EMULATOR_IMAGE"
  fi
  if ! as_user test -r /dev/kvm -a -w /dev/kvm && getent group kvm >/dev/null; then
    usermod -aG kvm "$target_user"
    echo "  added $target_user to the kvm group (takes effect at next login)"
  fi
else
  echo "  skipping the emulator: it needs an x86_64 machine with KVM (/dev/kvm)"
fi
# Gradle writes licence and component files into the SDK, so the user owns it.
chown -R "$target_user": "$android_home"
# Virtual devices live in the user's home directory, so the user creates it.
if emulator_host_ok && ! emulator_avd_ok; then
  echo "  creating the virtual device $ANDROID_EMULATOR_AVD"
  # avdmanager asks whether to create a custom hardware profile: no.
  echo no | as_user env ANDROID_HOME="$android_home" "$android_home/cmdline-tools/latest/bin/avdmanager" \
    create avd -n "$ANDROID_EMULATOR_AVD" -k "$ANDROID_EMULATOR_IMAGE" -d "$ANDROID_EMULATOR_DEVICE" >/dev/null
fi
cat >"$PROFILE_SNIPPET" <<EOF
# Written by install_deps.sh in the agents-term repository.
export ANDROID_HOME="$android_home"
export PATH="\$PATH:\$ANDROID_HOME/platform-tools:\$ANDROID_HOME/emulator"
EOF
chmod 644 "$PROFILE_SNIPPET"

step "Result"
# Check as the user who will do the work: rustup resolves its toolchain from
# that user's home directory.
if ! as_user env ANDROID_HOME="$android_home" bash "$script" --check; then
  echo "Install finished, but some dependencies are still missing (see above)." >&2
  exit 1
fi
echo "Open a new shell (or run: . $PROFILE_SNIPPET) to pick up ANDROID_HOME."
