#!/usr/bin/env bash
# Builds the official non-debug release APK for a main build, signed with the
# release keystore and pinned to the daemon release of the same commit.
set -euo pipefail

APP_MAJOR_MINOR="$("$(dirname "$0")/read_app_major_minor.sh")"
: "${APP_VERSION_CODE:?APP_VERSION_CODE is required}"
: "${GITHUB_SHA_FULL:?GITHUB_SHA_FULL is required}"
: "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required}"
: "${RUNNER_TEMP:?RUNNER_TEMP is required}"
SECRETS_HINT="add it to the release-signing GitHub Environment; see 'Official Release Builds' in docs/development.md"
: "${RELEASE_KEYSTORE_BASE64:?RELEASE_KEYSTORE_BASE64 is required (${SECRETS_HINT})}"
: "${STORE_PASSWORD:?STORE_PASSWORD is required (${SECRETS_HINT})}"
: "${KEY_PASSWORD:?KEY_PASSWORD is required (${SECRETS_HINT})}"
: "${AGENTSTERM_BASELINE_PROFILE_DIR:?AGENTSTERM_BASELINE_PROFILE_DIR is required (CI-generated baseline-profile artifact)}"

if [ ! -s "${AGENTSTERM_BASELINE_PROFILE_DIR}/baseline-prof.txt" ]; then
  echo "ERROR: Missing or empty ${AGENTSTERM_BASELINE_PROFILE_DIR}/baseline-prof.txt" >&2
  exit 1
fi

export KEYSTORE_PATH="${RUNNER_TEMP}/release-keystore.jks"
(umask 077 && printf '%s' "${RELEASE_KEYSTORE_BASE64}" | base64 -d > "${KEYSTORE_PATH}")
trap 'rm -f "${KEYSTORE_PATH}"' EXIT

SHORT_SHA="${GITHUB_SHA_FULL::7}"
export APP_VERSION_NAME="${APP_MAJOR_MINOR}.${APP_VERSION_CODE}-${SHORT_SHA}"
RELEASE_TAG="v${APP_VERSION_NAME}"
export AGENTSTERM_DAEMON_RELEASE_BASE_URL="https://github.com/${GITHUB_REPOSITORY}/releases/download/${RELEASE_TAG}"
export AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG="${RELEASE_TAG}"

echo "Building official release APK AgentsTerm ${APP_VERSION_NAME} (versionCode=${APP_VERSION_CODE})"
gradle :app:assembleRelease "-Pagentsterm.baselineProfileDir=${AGENTSTERM_BASELINE_PROFILE_DIR}" --stacktrace

APK_PATH="android/app/build/outputs/apk/release/app-release.apk"
python3 - "${APK_PATH}" <<'PY'
import sys
import zipfile

apk_path = sys.argv[1]
with zipfile.ZipFile(apk_path) as zf:
    try:
        info = zf.getinfo("assets/dexopt/baseline.prof")
    except KeyError:
        sys.exit(f"ERROR: {apk_path} is missing assets/dexopt/baseline.prof")
    if info.file_size <= 0:
        sys.exit(f"ERROR: {apk_path} has empty assets/dexopt/baseline.prof")
    print(f"Verified packaged Baseline Profile: assets/dexopt/baseline.prof ({info.file_size} bytes)")
PY
