#!/usr/bin/env bash
# Publishes a versioned release on green main (APK + static Rust daemon
# binaries) and updates the rolling `latest` tag and release alias when this
# run has the highest run number. When the version is the official release
# series (see is_official_release_build.sh), the release also carries the
# non-debug release APK and the rolling `official` release is moved to it
# whenever this run has the highest run number among official releases.
set -euo pipefail

APP_MAJOR_MINOR="$("$(dirname "$0")/read_app_major_minor.sh")"
IS_OFFICIAL="$("$(dirname "$0")/is_official_release_build.sh")"
: "${GITHUB_SHA:?GITHUB_SHA is required}"
: "${GITHUB_RUN_ID:?GITHUB_RUN_ID is required}"
: "${GITHUB_RUN_NUMBER:?GITHUB_RUN_NUMBER is required}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"
: "${DAEMON_RELEASE_SIGNING_KEY:?DAEMON_RELEASE_SIGNING_KEY is required (configure in main-only release-signing GitHub Environment)}"

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
RELEASE_SIGNING_SCRIPT="${RELEASE_SIGNING_SCRIPT:-${REPO_ROOT}/scripts/release_signing.py}"
RELEASE_SIGNING_PUBKEY_FILE="${RELEASE_SIGNING_PUBKEY_FILE:-${REPO_ROOT}/daemon/src/release_signing.pub}"

python3 "${RELEASE_SIGNING_SCRIPT}" sign \
  --key-env DAEMON_RELEASE_SIGNING_KEY \
  --expect-pubkey-file "${RELEASE_SIGNING_PUBKEY_FILE}" \
  dist/agentsterm-daemon-linux-x86_64.sha256 \
  dist/agentsterm-daemon-linux-aarch64.sha256

SHORT_SHA="${GITHUB_SHA::7}"
VERSION="${APP_MAJOR_MINOR}.${GITHUB_RUN_NUMBER}-${SHORT_SHA}"
TAG="v${VERSION}"
STABLE_APK="dist/AgentsTerm-debug.apk"
VERSIONED_APK="dist/AgentsTerm-${TAG}-debug.apk"
cp dist/app-debug.apk "$STABLE_APK"
cp dist/app-debug.apk "$VERSIONED_APK"

OFFICIAL_APK="dist/AgentsTerm-release.apk"
OFFICIAL_VERSIONED_APK="dist/AgentsTerm-${TAG}-release.apk"
OFFICIAL_MAPPING="dist/AgentsTerm-${TAG}-mapping.txt"
OFFICIAL_TAG_FILE="dist/official-release-tag.txt"
OFFICIAL_ASSETS=()
if [ "$IS_OFFICIAL" = "true" ]; then
  if [ ! -f dist/app-release.apk ]; then
    echo "ERROR: ${APP_MAJOR_MINOR} is the official release series but dist/app-release.apk is missing" >&2
    exit 1
  fi
  if [ ! -s dist/mapping.txt ]; then
    echo "ERROR: ${APP_MAJOR_MINOR} is the official release series but dist/mapping.txt is missing or empty" >&2
    exit 1
  fi
  cp dist/app-release.apk "$OFFICIAL_APK"
  cp dist/app-release.apk "$OFFICIAL_VERSIONED_APK"
  cp dist/mapping.txt "$OFFICIAL_MAPPING"
  OFFICIAL_ASSETS=("$OFFICIAL_APK" "$OFFICIAL_VERSIONED_APK" "$OFFICIAL_MAPPING")
fi

ASSETS=(
  "$STABLE_APK"
  "$VERSIONED_APK"
  "${OFFICIAL_ASSETS[@]}"
  dist/agentsterm-daemon-linux-x86_64
  dist/agentsterm-daemon-linux-x86_64.sha256
  dist/agentsterm-daemon-linux-x86_64.sha256.sig
  dist/agentsterm-daemon-linux-aarch64
  dist/agentsterm-daemon-linux-aarch64.sha256
  dist/agentsterm-daemon-linux-aarch64.sha256.sig
)

EXISTING_RELEASES=$(gh api "repos/${GITHUB_REPOSITORY}/releases?per_page=100" \
  --jq '.[] | select(.draft | not) | "\(.tag_name)\t\(any(.assets[]?; .name == "AgentsTerm-release.apk"))"')

EXISTING_TAGS=$(printf '%s\n' "$EXISTING_RELEASES" \
  | cut -f1 \
  | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+-[0-9a-f]+$' || true)

EXISTING_OFFICIAL_TAGS=$(printf '%s\n' "$EXISTING_RELEASES" \
  | awk -F'\t' '$2 == "true" { print $1 }' \
  | grep -E '^v[0-9]+\.[0-9]+\.[0-9]+-[0-9a-f]+$' || true)

IS_NEWEST="true"
EXISTING_MAX=$(printf '%s\n' "$EXISTING_TAGS" \
  | sed -n 's/^v[0-9][0-9]*\.[0-9][0-9]*\.\([0-9][0-9]*\)-.*$/\1/p' \
  | sort -nr | head -n 1 || true)
if [ -n "${EXISTING_MAX:-}" ] && [ "$EXISTING_MAX" -gt "$GITHUB_RUN_NUMBER" ]; then
  IS_NEWEST="false"
fi

IS_NEWEST_OFFICIAL="true"
EXISTING_OFFICIAL_MAX=$(printf '%s\n' "$EXISTING_OFFICIAL_TAGS" \
  | sed -n 's/^v[0-9][0-9]*\.[0-9][0-9]*\.\([0-9][0-9]*\)-.*$/\1/p' \
  | sort -nr | head -n 1 || true)
if [ -n "${EXISTING_OFFICIAL_MAX:-}" ] && [ "$EXISTING_OFFICIAL_MAX" -gt "$GITHUB_RUN_NUMBER" ]; then
  IS_NEWEST_OFFICIAL="false"
fi

LATEST_FLAG="--latest"
if [ "$IS_NEWEST" != "true" ]; then
  LATEST_FLAG="--latest=false"
fi

PREV_TAG=$(printf '%s\n' "$EXISTING_TAGS" \
  | awk -F'[.-]' -v cur="$GITHUB_RUN_NUMBER" 'NF >= 3 && $3 < cur { print $3, $0 }' \
  | sort -nr | head -n 1 | awk '{print $2}' || true)

if [ "$IS_OFFICIAL" = "true" ]; then
  # shellcheck disable=SC2016  # backticks are literal Markdown
  NOTES=$(printf 'Verified Android official release & debug APKs and static Linux Rust VM daemon binaries automatically built and tested on green `main` commit `%s`.\n\n- **Version:** `%s` (`versionCode=%s`)\n- **Official release build:** `AgentsTerm-release.apk` (non-debug, profileable, signed with the release key)\n- **Static Rust VM daemon:** `agentsterm-daemon-linux-x86_64` & `agentsterm-daemon-linux-aarch64` (+ `.sha256` & `.sha256.sig`)\n- **Build & unit tests:** passed\n- **Android Emulator, Release APK & Docker VM E2E tests:** passed\n- **CI run:** https://github.com/%s/actions/runs/%s\n\n### Install on Android\n1. Download `AgentsTerm-release.apk` directly on your Android phone (always the newest official build: https://github.com/%s/releases/download/official/AgentsTerm-release.apk).\n2. Open the downloaded APK and allow installing from your browser/files app if prompted.\n\n`AgentsTerm-debug.apk` is the debug build of the same commit. It installs as a separate app next to the official one.\n' \
    "$SHORT_SHA" "$VERSION" "$GITHUB_RUN_NUMBER" "$GITHUB_REPOSITORY" "$GITHUB_RUN_ID" "$GITHUB_REPOSITORY")
else
  # shellcheck disable=SC2016  # backticks are literal Markdown
  NOTES=$(printf 'Verified Android debug APK and static Linux Rust VM daemon binaries automatically built and tested on green `main` commit `%s`.\n\n- **Version:** `%s` (`versionCode=%s`)\n- **Static Rust VM daemon:** `agentsterm-daemon-linux-x86_64` & `agentsterm-daemon-linux-aarch64` (+ `.sha256` & `.sha256.sig`)\n- **Build & unit tests:** passed\n- **Android Emulator, Release APK & Docker VM E2E tests:** passed\n- **CI run:** https://github.com/%s/actions/runs/%s\n\n### Install on Android\n1. Download `AgentsTerm-debug.apk` directly on your Android phone (always-latest link: https://github.com/%s/releases/latest/download/AgentsTerm-debug.apk).\n2. Open the downloaded APK and allow installing from your browser/files app if prompted.\n' \
    "$SHORT_SHA" "$VERSION" "$GITHUB_RUN_NUMBER" "$GITHUB_REPOSITORY" "$GITHUB_RUN_ID" "$GITHUB_REPOSITORY")
fi

if gh release view "$TAG" --repo "${GITHUB_REPOSITORY}" >/dev/null 2>&1; then
  gh release upload "$TAG" "${ASSETS[@]}" --clobber --repo "${GITHUB_REPOSITORY}"
  gh release edit "$TAG" \
    --title "AgentsTerm ${TAG}" \
    --notes "$NOTES" \
    "$LATEST_FLAG" \
    --repo "${GITHUB_REPOSITORY}"
else
  NOTES_ARGS=(--generate-notes --notes "$NOTES")
  if [ -n "${PREV_TAG:-}" ]; then
    NOTES_ARGS+=(--notes-start-tag "$PREV_TAG")
  fi
  gh release create "$TAG" "${ASSETS[@]}" \
    --target "$GITHUB_SHA" \
    --title "AgentsTerm ${TAG}" \
    "${NOTES_ARGS[@]}" \
    "$LATEST_FLAG" \
    --repo "${GITHUB_REPOSITORY}"
fi

if [ "$IS_NEWEST" = "true" ]; then
  if gh api "repos/${GITHUB_REPOSITORY}/git/ref/tags/latest" >/dev/null 2>&1; then
    gh api "repos/${GITHUB_REPOSITORY}/git/refs/tags/latest" -X PATCH \
      -f sha="${GITHUB_SHA}" -F force=true >/dev/null
  fi
  if gh release view latest --repo "${GITHUB_REPOSITORY}" >/dev/null 2>&1; then
    # shellcheck disable=SC2016  # backticks are literal Markdown
    ROLLING_NOTES=$(printf 'Rolling alias pointing to verified release [`%s`](https://github.com/%s/releases/tag/%s).\n\n%s\n' \
      "$TAG" "$GITHUB_REPOSITORY" "$TAG" "$NOTES")
    gh release upload latest \
      "$STABLE_APK" \
      dist/agentsterm-daemon-linux-x86_64 \
      dist/agentsterm-daemon-linux-x86_64.sha256 \
      dist/agentsterm-daemon-linux-x86_64.sha256.sig \
      dist/agentsterm-daemon-linux-aarch64 \
      dist/agentsterm-daemon-linux-aarch64.sha256 \
      dist/agentsterm-daemon-linux-aarch64.sha256.sig \
      --clobber --repo "${GITHUB_REPOSITORY}"
    gh release edit latest \
      --title "AgentsTerm Rolling Latest (${TAG})" \
      --notes "$ROLLING_NOTES" \
      --latest=false \
      --repo "${GITHUB_REPOSITORY}"
  fi
fi

if [ "$IS_NEWEST_OFFICIAL" = "true" ] && [ "$IS_OFFICIAL" = "true" ]; then
  # The official app reads this file to find the newest official build.
  printf '%s\n' "$TAG" > "$OFFICIAL_TAG_FILE"
  # shellcheck disable=SC2016  # backticks are literal Markdown
  OFFICIAL_NOTES=$(printf 'Rolling alias pointing to the newest official release build [`%s`](https://github.com/%s/releases/tag/%s).\n\nVerified signed non-debug Android release APK automatically built and tested on green `main` commit `%s`.\n\n- **Version:** `%s` (`versionCode=%s`)\n- **Assets:** `AgentsTerm-release.apk` (non-debug, profileable, signed with the release key) & `official-release-tag.txt` (in-app update pointer)\n- **Pinned VM daemon:** bootstraps and verifies signed `agentsterm-daemon-linux-x86_64` / `agentsterm-daemon-linux-aarch64` (+ `.sha256` & `.sha256.sig`) from [`%s`](https://github.com/%s/releases/tag/%s)\n- **Verification:** build & unit tests, Android Emulator E2E, Release APK E2E, and Docker VM E2E passed\n- **CI run:** https://github.com/%s/actions/runs/%s\n\n### Install on Android\n1. Download `AgentsTerm-release.apk` directly on your Android phone (always the newest official build: https://github.com/%s/releases/download/official/AgentsTerm-release.apk).\n2. Open the downloaded APK and allow installing from your browser/files app if prompted.\n' \
    "$TAG" "$GITHUB_REPOSITORY" "$TAG" \
    "$SHORT_SHA" "$VERSION" "$GITHUB_RUN_NUMBER" \
    "$TAG" "$GITHUB_REPOSITORY" "$TAG" \
    "$GITHUB_REPOSITORY" "$GITHUB_RUN_ID" \
    "$GITHUB_REPOSITORY")
  if gh release view official --repo "${GITHUB_REPOSITORY}" >/dev/null 2>&1; then
    if gh api "repos/${GITHUB_REPOSITORY}/git/ref/tags/official" >/dev/null 2>&1; then
      gh api "repos/${GITHUB_REPOSITORY}/git/refs/tags/official" -X PATCH \
        -f sha="${GITHUB_SHA}" -F force=true >/dev/null
    else
      gh api "repos/${GITHUB_REPOSITORY}/git/refs" -X POST \
        -f ref="refs/tags/official" -f sha="${GITHUB_SHA}" >/dev/null
    fi
    gh release upload official "$OFFICIAL_APK" "$OFFICIAL_TAG_FILE" \
      --clobber --repo "${GITHUB_REPOSITORY}"
    gh release edit official \
      --title "AgentsTerm Official Release (${TAG})" \
      --notes "$OFFICIAL_NOTES" \
      --latest=false \
      --repo "${GITHUB_REPOSITORY}"
  else
    if gh api "repos/${GITHUB_REPOSITORY}/git/ref/tags/official" >/dev/null 2>&1; then
      gh api "repos/${GITHUB_REPOSITORY}/git/refs/tags/official" -X PATCH \
        -f sha="${GITHUB_SHA}" -F force=true >/dev/null
    fi
    gh release create official "$OFFICIAL_APK" "$OFFICIAL_TAG_FILE" \
      --target "$GITHUB_SHA" \
      --title "AgentsTerm Official Release (${TAG})" \
      --notes "$OFFICIAL_NOTES" \
      --latest=false \
      --repo "${GITHUB_REPOSITORY}"
  fi
fi
