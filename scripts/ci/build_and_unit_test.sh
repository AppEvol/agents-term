#!/usr/bin/env bash
# Computes the APK version name and optional pinned daemon release URL, then
# runs Android Lint, JVM unit tests, and debug + androidTest APK builds.
set -euo pipefail

APP_MAJOR_MINOR="$("$(dirname "$0")/read_app_major_minor.sh")"
: "${APP_VERSION_CODE:?APP_VERSION_CODE is required}"
: "${GITHUB_SHA_FULL:?GITHUB_SHA_FULL is required}"

PUBLISH_RELEASE="${PUBLISH_RELEASE:-false}"

SHORT_SHA="${GITHUB_SHA_FULL::7}"
export APP_VERSION_NAME="${APP_MAJOR_MINOR}.${APP_VERSION_CODE}-${SHORT_SHA}"

if [ "$PUBLISH_RELEASE" = "true" ]; then
  : "${GITHUB_REPOSITORY:?GITHUB_REPOSITORY is required when PUBLISH_RELEASE=true}"
  RELEASE_TAG="v${APP_VERSION_NAME}"
  export AGENTSTERM_DAEMON_RELEASE_BASE_URL="https://github.com/${GITHUB_REPOSITORY}/releases/download/${RELEASE_TAG}"
  export AGENTSTERM_EXPECTED_DAEMON_RELEASE_TAG="${RELEASE_TAG}"
  echo "Building release APK pinned to daemon release ${AGENTSTERM_DAEMON_RELEASE_BASE_URL}"
fi

REPO_ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
echo "Building AgentsTerm ${APP_VERSION_NAME} (versionCode=${APP_VERSION_CODE})"
gradle :app:lintDebug :core-data:lintDebug :core-markdown:lintDebug :core-terminal:lintDebug :core-trace:lintDebug :microbenchmark:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleBenchmark :microbenchmark:assembleReleaseAndroidTest :macrobenchmark:assembleBenchmark --stacktrace
PYTHONPATH="${REPO_ROOT}${PYTHONPATH:+:${PYTHONPATH}}" python3 -m infra android-retries android-unit
